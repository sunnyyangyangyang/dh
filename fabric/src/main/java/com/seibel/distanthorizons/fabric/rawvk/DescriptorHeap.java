package com.seibel.distanthorizons.fabric.rawvk;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTDescriptorHeap;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBindHeapInfoEXT;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkDeviceAddressRangeEXT;
import org.lwjgl.vulkan.VkHostAddressRangeEXT;
import org.lwjgl.vulkan.VkImageDescriptorInfoEXT;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateFlagsInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceDescriptorHeapPropertiesEXT;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkResourceDescriptorInfoEXT;
import org.lwjgl.vulkan.VkSamplerCreateInfo;

/**
 * VK_EXT_descriptor_heap carrier. One heap is a GPU buffer holding opaque descriptor
 * payloads; the shader accesses resources through DescriptorHandle<T> heap indices
 * (there are no descriptor sets). Resource heaps hold buffers/images, sampler heaps
 * hold VkSamplerCreateInfo descriptors.
 *
 * <p>Descriptors are laid out in type-specific regions so the SPIR-V heap index
 * arithmetic (index * descriptorSize(type)) addresses the right bytes. The index
 * returned by the write* methods is exactly the uint2.x handle value the shader
 * needs (uint2.y stays 0).
 */
public final class DescriptorHeap
{
	private static final class Region
	{
		final long baseOffset;
		final long arrayStride;
		final long writeSize;
		final int capacity;
		int next;

		Region(long baseOffset, long arrayStride, long writeSize, int capacity)
		{
			this.baseOffset = baseOffset;
			this.arrayStride = arrayStride;
			this.writeSize = writeSize;
			this.capacity = capacity;
		}
	}

	private final boolean samplerHeap;
	private final long buffer;
	private final long memory;
	private final long deviceAddress;
	private final long size;
	private final long reservedOffset;
	private final long reservedSize;
	private final long mappedPointer;
	private final Map<Integer, Region> regions = new HashMap<>();

	private DescriptorHeap(final VkDevice device, final VkPhysicalDevice physicalDevice,
			final boolean samplerHeap, final int[] descriptorTypes, final int[] capacities)
	{
		this.samplerHeap = samplerHeap;
		HeapProperties heapProperties = queryProperties(physicalDevice);
		long alignment = samplerHeap ? heapProperties.samplerHeapAlignment : heapProperties.resourceHeapAlignment;
		long minReserved = samplerHeap ? heapProperties.minSamplerReserved : heapProperties.minResourceReserved;
		long cursor = 0L;
		for (int i = 0; i < descriptorTypes.length; i++)
		{
			int type = descriptorTypes[i];
			int capacity = capacities[i];
			if (capacity <= 0)
			{
				continue;
			}
			long writeSize = EXTDescriptorHeap.vkGetPhysicalDeviceDescriptorSizeEXT(physicalDevice, type);
			if (writeSize <= 0L)
			{
				throw new IllegalStateException("descriptor size is zero for type " + type);
			}
			// Shared GPU descriptor arrays are strided by the category worst-case size
			// (buffer/image/samplerDescriptorSize), not by the exact per-type write size.
			long arrayStride = categoryDescriptorSize(heapProperties, type);
			long descAlignment = descriptorAlignment(heapProperties, type);
			long step = lcm(arrayStride, Math.max(descAlignment, 1L));
			cursor = align(cursor, step);
			this.regions.put(Integer.valueOf(type), new Region(cursor, arrayStride, writeSize, capacity));
			cursor += arrayStride * (long) capacity;
		}
		long contentBytes = align(cursor, Math.max(alignment, 1L));
		this.reservedOffset = contentBytes;
		this.reservedSize = minReserved;
		this.size = contentBytes + minReserved;
		if (samplerHeap ? this.size > heapProperties.maxSamplerHeapSize : this.size > heapProperties.maxResourceHeapSize)
		{
			throw new IllegalStateException("descriptor heap too large: " + this.size + " bytes");
		}

		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkBufferCreateInfo bufferInfo = VkBufferCreateInfo.calloc(stack)
					.sType$Default()
					.size(this.size)
					.usage(VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
							| VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT
							| EXTDescriptorHeap.VK_BUFFER_USAGE_DESCRIPTOR_HEAP_BIT_EXT)
					.sharingMode(VK12.VK_SHARING_MODE_EXCLUSIVE);
			var bufferHandle = stack.callocLong(1);
			check(VK12.vkCreateBuffer(device, bufferInfo, null, bufferHandle), "vkCreateBuffer(heap)");
			this.buffer = bufferHandle.get(0);

			VkMemoryRequirements requirements = VkMemoryRequirements.calloc(stack);
			VK12.vkGetBufferMemoryRequirements(device, this.buffer, requirements);
			VkPhysicalDeviceMemoryProperties memoryProperties = VkPhysicalDeviceMemoryProperties.calloc(stack);
			VK12.vkGetPhysicalDeviceMemoryProperties(physicalDevice, memoryProperties);
			int memoryType = findMemoryType(memoryProperties, requirements.memoryTypeBits(),
					VK12.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK12.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
			VkMemoryAllocateInfo allocateInfo = VkMemoryAllocateInfo.calloc(stack)
					.sType$Default()
					.allocationSize(requirements.size())
					.memoryTypeIndex(memoryType);
			allocateInfo.pNext(VkMemoryAllocateFlagsInfo.calloc(stack).sType$Default()
					.flags(0x2 /* VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT */));
			var memoryHandle = stack.callocLong(1);
			check(VK12.vkAllocateMemory(device, allocateInfo, null, memoryHandle), "vkAllocateMemory(heap)");
			this.memory = memoryHandle.get(0);
			check(VK12.vkBindBufferMemory(device, this.buffer, this.memory, 0L), "vkBindBufferMemory(heap)");

			var info = org.lwjgl.vulkan.VkBufferDeviceAddressInfo.calloc(stack).sType$Default().buffer(this.buffer);
			this.deviceAddress = VK12.vkGetBufferDeviceAddress(device, info);

			var mappedPointerPointer = stack.callocPointer(1);
			check(VK12.vkMapMemory(device, this.memory, 0L, this.size, 0, mappedPointerPointer), "vkMapMemory(heap)");
			this.mappedPointer = mappedPointerPointer.get(0);
		}
	}

	public static DescriptorHeap createResource(final VkDevice device, final VkPhysicalDevice physicalDevice,
			final int uniformBuffers, final int storageBuffers, final int sampledImages)
	{
		return new DescriptorHeap(device, physicalDevice, false,
				new int[] { VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
						VK12.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE },
				new int[] { uniformBuffers, storageBuffers, sampledImages });
	}

	public static DescriptorHeap createSampler(final VkDevice device, final VkPhysicalDevice physicalDevice,
			final int samplers)
	{
		return new DescriptorHeap(device, physicalDevice, true,
				new int[] { VK12.VK_DESCRIPTOR_TYPE_SAMPLER }, new int[] { samplers });
	}

	public int writeStorageBuffer(final VkDevice device, final long bufferAddress, final long range)
	{
		return writeResource(device, VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, (stack, info) ->
				info.data().pAddressRange(VkDeviceAddressRangeEXT.calloc(stack).address$(bufferAddress).size(range)));
	}

	public int writeUniformBuffer(final VkDevice device, final long bufferAddress, final long range)
	{
		return writeResource(device, VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, (stack, info) ->
				info.data().pAddressRange(VkDeviceAddressRangeEXT.calloc(stack).address$(bufferAddress).size(range)));
	}

	public int writeSampledImage(final VkDevice device, final VkImageViewCreateInfo view, final int layout)
	{
		return writeResource(device, VK12.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, (stack, info) ->
				info.data().pImage(VkImageDescriptorInfoEXT.calloc(stack).sType$Default().pView(view).layout(layout)));
	}

	private interface DescriptorConfigurer
	{
		void configure(MemoryStack stack, VkResourceDescriptorInfoEXT info);
	}

	private int writeResource(final VkDevice device, final int descriptorType, final DescriptorConfigurer configurer)
	{
		Region region = this.regions.get(Integer.valueOf(descriptorType));
		if (region == null)
		{
			throw new IllegalStateException("no descriptor region for type " + descriptorType);
		}
		int slot = region.next++;
		if (slot >= region.capacity)
		{
			throw new IllegalStateException("descriptor heap region exhausted for type " + descriptorType);
		}
		long byteOffset = region.baseOffset + (long) slot * region.arrayStride;
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkResourceDescriptorInfoEXT.Buffer infos = VkResourceDescriptorInfoEXT.calloc(1, stack);
			infos.get(0).sType$Default().type(descriptorType);
			configurer.configure(stack, infos.get(0));
			VkHostAddressRangeEXT.Buffer hosts = VkHostAddressRangeEXT.calloc(1, stack);
			hosts.get(0).address$(MemoryUtil.memByteBuffer(this.mappedPointer + byteOffset, (int) region.writeSize));
			VkHostAddressRangeEXT.nsize(hosts.get(0).address(), region.writeSize);
			int result = EXTDescriptorHeap.vkWriteResourceDescriptorsEXT(device, infos, hosts);
			check(result, "vkWriteResourceDescriptorsEXT");
		}
		return (int) (byteOffset / region.arrayStride);
	}

	public int writeSampler(final VkDevice device, final VkSamplerCreateInfo samplerInfo)
	{
		Region region = this.regions.get(Integer.valueOf(VK12.VK_DESCRIPTOR_TYPE_SAMPLER));
		if (region == null)
		{
			throw new IllegalStateException("no descriptor region for samplers");
		}
		int slot = region.next++;
		if (slot >= region.capacity)
		{
			throw new IllegalStateException("descriptor heap sampler region exhausted");
		}
		long byteOffset = region.baseOffset + (long) slot * region.arrayStride;
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkSamplerCreateInfo.Buffer samplers = VkSamplerCreateInfo.calloc(1, stack);
			samplers.get(0).set(samplerInfo);
			VkHostAddressRangeEXT.Buffer hosts = VkHostAddressRangeEXT.calloc(1, stack);
			hosts.get(0).address$(MemoryUtil.memByteBuffer(this.mappedPointer + byteOffset, (int) region.writeSize));
			VkHostAddressRangeEXT.nsize(hosts.get(0).address(), region.writeSize);
			int result = EXTDescriptorHeap.vkWriteSamplerDescriptorsEXT(device, samplers, hosts);
			check(result, "vkWriteSamplerDescriptorsEXT");
		}
		return (int) (byteOffset / region.arrayStride);
	}

	/** Rewinds all descriptor regions so a per-frame heap slot can be rewritten. */
	public void reset()
	{
		for (Region region : this.regions.values())
		{
			region.next = 0;
		}
	}

	public void bindResource(final VkCommandBuffer commandBuffer, final MemoryStack stack)
	{
		if (this.samplerHeap)
		{
			throw new IllegalStateException("not a resource heap");
		}
		VkBindHeapInfoEXT info = createBindInfo(stack);
		EXTDescriptorHeap.vkCmdBindResourceHeapEXT(commandBuffer, info);
	}

	public void bindSampler(final VkCommandBuffer commandBuffer, final MemoryStack stack)
	{
		if (!this.samplerHeap)
		{
			throw new IllegalStateException("not a sampler heap");
		}
		VkBindHeapInfoEXT info = createBindInfo(stack);
		EXTDescriptorHeap.vkCmdBindSamplerHeapEXT(commandBuffer, info);
	}

	private VkBindHeapInfoEXT createBindInfo(final MemoryStack stack)
	{
		VkBindHeapInfoEXT info = VkBindHeapInfoEXT.calloc(stack).sType$Default();
		info.heapRange().address$(this.deviceAddress).size(this.size);
		info.reservedRangeOffset(this.reservedOffset).reservedRangeSize(this.reservedSize);
		return info;
	}

	public void destroy(final VkDevice device)
	{
		VK12.vkUnmapMemory(device, this.memory);
		VK12.vkDestroyBuffer(device, this.buffer, null);
		VK12.vkFreeMemory(device, this.memory, null);
	}

	private static final class HeapProperties
	{
		long resourceHeapAlignment;
		long minResourceReserved;
		long maxResourceHeapSize;
		long bufferDescriptorSize;
		long imageDescriptorSize;
		long samplerDescriptorSize;
		long bufferDescriptorAlignment;
		long imageDescriptorAlignment;
		long samplerHeapAlignment;
		long samplerDescriptorAlignment;
		long minSamplerReserved;
		long maxSamplerHeapSize;
	}

	private static HeapProperties queryProperties(final VkPhysicalDevice physicalDevice)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			var properties = VkPhysicalDeviceDescriptorHeapPropertiesEXT.calloc(stack).sType$Default();
			var properties2 = VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(properties);
			VK12.vkGetPhysicalDeviceProperties2(physicalDevice, properties2);
			HeapProperties out = new HeapProperties();
			out.resourceHeapAlignment = Math.max(properties.resourceHeapAlignment(), 1L);
			out.minResourceReserved = Math.max(properties.minResourceHeapReservedRange(), 0L);
			out.maxResourceHeapSize = properties.maxResourceHeapSize();
			out.bufferDescriptorSize = Math.max(properties.bufferDescriptorSize(), 1L);
			out.imageDescriptorSize = Math.max(properties.imageDescriptorSize(), 1L);
			out.samplerDescriptorSize = Math.max(properties.samplerDescriptorSize(), 1L);
			out.bufferDescriptorAlignment = Math.max(properties.bufferDescriptorAlignment(), 1L);
			out.imageDescriptorAlignment = Math.max(properties.imageDescriptorAlignment(), 1L);
			out.samplerHeapAlignment = Math.max(properties.samplerHeapAlignment(), 1L);
			out.samplerDescriptorAlignment = Math.max(properties.samplerDescriptorAlignment(), 1L);
			out.minSamplerReserved = Math.max(properties.minSamplerHeapReservedRange(), 0L);
			out.maxSamplerHeapSize = properties.maxSamplerHeapSize();
			return out;
		}
	}

	private static long categoryDescriptorSize(final HeapProperties properties, final int descriptorType)
	{
		if (descriptorType == VK12.VK_DESCRIPTOR_TYPE_SAMPLER)
		{
			return properties.samplerDescriptorSize;
		}
		if (descriptorType == VK12.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE
				|| descriptorType == VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
				|| descriptorType == VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
		{
			return properties.imageDescriptorSize;
		}
		return properties.bufferDescriptorSize;
	}

	private static long descriptorAlignment(final HeapProperties properties, final int descriptorType)
	{
		if (descriptorType == VK12.VK_DESCRIPTOR_TYPE_SAMPLER)
		{
			return properties.samplerDescriptorAlignment;
		}
		if (descriptorType == VK12.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE
				|| descriptorType == VK12.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
				|| descriptorType == VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
		{
			return properties.imageDescriptorAlignment;
		}
		return properties.bufferDescriptorAlignment;
	}

	private static long align(final long value, final long alignment)
	{
		long a = Math.max(alignment, 1L);
		return (value + a - 1L) / a * a;
	}

	private static long gcd(long a, long b)
	{
		while (b != 0L)
		{
			long t = a % b;
			a = b;
			b = t;
		}
		return a;
	}

	private static long lcm(final long a, final long b)
	{
		return a / gcd(a, b) * b;
	}

	private static int findMemoryType(final VkPhysicalDeviceMemoryProperties properties, final int typeBits, final int required)
	{
		for (int i = 0; i < properties.memoryTypeCount(); i++)
		{
			if ((typeBits & (1 << i)) != 0 && (properties.memoryTypes(i).propertyFlags() & required) == required)
			{
				return i;
			}
		}
		throw new IllegalStateException("no memory type for flags 0x" + Integer.toHexString(required));
	}

	private static void check(final int result, final String what)
	{
		if (result != VK12.VK_SUCCESS)
		{
			throw new IllegalStateException(what + " failed: " + result);
		}
	}
}
