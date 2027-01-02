package com.seibel.distanthorizons.fabric.rawvk;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTDescriptorHeap;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBindHeapInfoEXT;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkDeviceAddressRangeEXT;
import org.lwjgl.vulkan.VkHostAddressRangeEXT;
import org.lwjgl.vulkan.VkImageDescriptorInfoEXT;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateFlagsInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceDescriptorHeapPropertiesEXT;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkResourceDescriptorInfoEXT;
import org.lwjgl.vulkan.VkSamplerCreateInfo;

/**
 * VK_EXT_descriptor_heap carrier. One heap is a device-local GPU buffer holding opaque
 * descriptor payloads; the shader accesses resources through DescriptorHandle<T> heap
 * indices (there are no descriptor sets). Resource heaps hold buffers/images, sampler
 * heaps hold VkSamplerCreateInfo descriptors.
 *
 * <p>Descriptors are written via vkWriteResourceDescriptorsEXT into a persistently mapped
 * host-visible staging shadow buffer. Only descriptors written since the last upload are
 * copied to the device-local heap by {@link #flushUploads(VkCommandBuffer)}. Descriptor
 * slots are allocated persistently and recycled through a free list (with deferred reuse
 * handled by callers via {@link #retire(int, int, long)}/{@link #reclaim(long)}), so a
 * descriptor that did not change is never rewritten or re-uploaded.
 *
 * <p>Descriptors are laid out in type-specific regions so the SPIR-V heap index arithmetic
 * (index * descriptorSize(type)) addresses the right bytes. The index returned by the
 * allocate/write methods is exactly the uint2.x handle value the shader needs (uint2.y stays 0).
 */
public final class DescriptorHeap
{
	private static final class Region
	{
		final long baseOffset;
		final long arrayStride;
		final long writeSize;
		final int capacity;
		final int baseIndex;
		int next;
		final ArrayDeque<Integer> freeSlots = new ArrayDeque<>();

		Region(long baseOffset, long arrayStride, long writeSize, int capacity)
		{
			this.baseOffset = baseOffset;
			this.arrayStride = arrayStride;
			this.writeSize = writeSize;
			this.capacity = capacity;
			this.baseIndex = (int) (baseOffset / arrayStride);
		}
	}

	private static final class RetiredDescriptor
	{
		final int descriptorType;
		final int handle;
		final long freeAtFrame;

		RetiredDescriptor(int descriptorType, int handle, long freeAtFrame)
		{
			this.descriptorType = descriptorType;
			this.handle = handle;
			this.freeAtFrame = freeAtFrame;
		}
	}

	private final boolean samplerHeap;
	private final long buffer;
	private final long memory;
	private final long deviceAddress;
	private final long bufferBaseOffset;
	private final long size;
	private final long reservedOffset;
	private final long reservedSize;
	private final long stagingBuffer;
	private final long stagingMemory;
	private final long stagingPointer;
	private final Map<Integer, Region> regions = new HashMap<>();
	private final ArrayList<long[]> dirtyRanges = new ArrayList<>();
	private final ArrayList<RetiredDescriptor> retired = new ArrayList<>();
	private boolean destroyed = false;

	private DescriptorHeap(final VkDevice device, final VkPhysicalDevice physicalDevice,
			final boolean samplerHeap, final int[] descriptorTypes, final int[] capacities)
	{
		this.samplerHeap = samplerHeap;
		HeapProperties heapProperties = queryProperties(physicalDevice);
		long alignment = samplerHeap ? heapProperties.samplerHeapAlignment : heapProperties.resourceHeapAlignment;
		long minReserved = Math.max(samplerHeap ? heapProperties.minSamplerReserved : heapProperties.minResourceReserved, 0L);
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
		long totalSize = contentBytes + minReserved;
		long maxHeapSize = samplerHeap ? heapProperties.maxSamplerHeapSize : heapProperties.maxResourceHeapSize;
		// VkDeviceSize is unsigned: RADV reports UINT64_MAX (unlimited), which is -1 as a signed long.
		if (Long.compareUnsigned(totalSize, maxHeapSize) > 0)
		{
			throw new IllegalStateException("descriptor heap too large: " + totalSize + " bytes (device max "
					+ Long.toUnsignedString(maxHeapSize) + ")");
		}
		this.size = totalSize;
		long heapAlignment = Math.max(alignment, 1L);
		long bufferAllocSize = totalSize + heapAlignment - 1L;
		if (totalSize <= 0L)
		{
			throw new IllegalArgumentException("descriptor heap size must be positive: " + totalSize);
		}

		long heapBuffer = 0L;
		long heapMemory = 0L;
		long heapAddress = 0L;
		long bufferBaseOffset = 0L;
		long hostStagingBuffer = 0L;
		long hostStagingMemory = 0L;
		long hostStagingPointer = 0L;
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkPhysicalDeviceMemoryProperties memoryProperties = VkPhysicalDeviceMemoryProperties.calloc(stack);
			VK12.vkGetPhysicalDeviceMemoryProperties(physicalDevice, memoryProperties);

			// device-local descriptor heap; GPU reads descriptors straight from VRAM
			VkBufferCreateInfo bufferInfo = VkBufferCreateInfo.calloc(stack)
					.sType$Default()
					.size(bufferAllocSize)
					.usage(VK12.VK_BUFFER_USAGE_TRANSFER_DST_BIT
							| VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT
							| EXTDescriptorHeap.VK_BUFFER_USAGE_DESCRIPTOR_HEAP_BIT_EXT)
					.sharingMode(VK12.VK_SHARING_MODE_EXCLUSIVE);
			var bufferHandle = stack.callocLong(1);
			check(VK12.vkCreateBuffer(device, bufferInfo, null, bufferHandle), "vkCreateBuffer(heap)");
			heapBuffer = bufferHandle.get(0);

			VkMemoryRequirements requirements = VkMemoryRequirements.calloc(stack);
			VK12.vkGetBufferMemoryRequirements(device, heapBuffer, requirements);
			int memoryType = findMemoryType(memoryProperties, requirements.memoryTypeBits(),
					VK12.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
			VkMemoryAllocateInfo allocateInfo = VkMemoryAllocateInfo.calloc(stack)
					.sType$Default()
					.allocationSize(requirements.size())
					.memoryTypeIndex(memoryType);
			allocateInfo.pNext(VkMemoryAllocateFlagsInfo.calloc(stack).sType$Default()
					.flags(0x2 /* VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT */));
			var memoryHandle = stack.callocLong(1);
			check(VK12.vkAllocateMemory(device, allocateInfo, null, memoryHandle), "vkAllocateMemory(heap)");
			heapMemory = memoryHandle.get(0);
			check(VK12.vkBindBufferMemory(device, heapBuffer, heapMemory, 0L), "vkBindBufferMemory(heap)");

			var info = org.lwjgl.vulkan.VkBufferDeviceAddressInfo.calloc(stack).sType$Default().buffer(heapBuffer);
			long rawAddress = VK12.vkGetBufferDeviceAddress(device, info);
			heapAddress = align(rawAddress, heapAlignment);
			bufferBaseOffset = heapAddress - rawAddress;

			// host-visible coherent staging shadow: descriptor writes land here and are
			// copied into the device-local heap only when something actually changed
			VkBufferCreateInfo stagingInfo = VkBufferCreateInfo.calloc(stack)
					.sType$Default()
					.size(totalSize)
					.usage(VK12.VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
					.sharingMode(VK12.VK_SHARING_MODE_EXCLUSIVE);
			var stagingHandle = stack.callocLong(1);
			check(VK12.vkCreateBuffer(device, stagingInfo, null, stagingHandle), "vkCreateBuffer(heap staging)");
			hostStagingBuffer = stagingHandle.get(0);

			VkMemoryRequirements stagingRequirements = VkMemoryRequirements.calloc(stack);
			VK12.vkGetBufferMemoryRequirements(device, hostStagingBuffer, stagingRequirements);
			int stagingMemoryType = findMemoryType(memoryProperties, stagingRequirements.memoryTypeBits(),
					VK12.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK12.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
			VkMemoryAllocateInfo stagingAllocInfo = VkMemoryAllocateInfo.calloc(stack)
					.sType$Default()
					.allocationSize(stagingRequirements.size())
					.memoryTypeIndex(stagingMemoryType);
			var stagingMemoryHandle = stack.callocLong(1);
			check(VK12.vkAllocateMemory(device, stagingAllocInfo, null, stagingMemoryHandle), "vkAllocateMemory(heap staging)");
			hostStagingMemory = stagingMemoryHandle.get(0);
			check(VK12.vkBindBufferMemory(device, hostStagingBuffer, hostStagingMemory, 0L), "vkBindBufferMemory(heap staging)");

			var mappedPointerPointer = stack.callocPointer(1);
			check(VK12.vkMapMemory(device, hostStagingMemory, 0L, totalSize, 0, mappedPointerPointer), "vkMapMemory(heap staging)");
			hostStagingPointer = mappedPointerPointer.get(0);
		}
		catch (RuntimeException | Error t)
		{
			if (hostStagingPointer != 0L)
			{
				try { VK12.vkUnmapMemory(device, hostStagingMemory); } catch (Throwable ignored) { }
			}
			if (hostStagingBuffer != 0L) { try { VK12.vkDestroyBuffer(device, hostStagingBuffer, null); } catch (Throwable ignored) { } }
			if (hostStagingMemory != 0L) { try { VK12.vkFreeMemory(device, hostStagingMemory, null); } catch (Throwable ignored) { } }
			if (heapBuffer != 0L) { try { VK12.vkDestroyBuffer(device, heapBuffer, null); } catch (Throwable ignored) { } }
			if (heapMemory != 0L) { try { VK12.vkFreeMemory(device, heapMemory, null); } catch (Throwable ignored) { } }
			throw t;
		}
		this.buffer = heapBuffer;
		this.memory = heapMemory;
		this.deviceAddress = heapAddress;
		this.bufferBaseOffset = bufferBaseOffset;
		this.stagingBuffer = hostStagingBuffer;
		this.stagingMemory = hostStagingMemory;
		this.stagingPointer = hostStagingPointer;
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

	public int createStorageBuffer(final VkDevice device, final long bufferAddress, final long range)
	{
		int handle = allocate(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
		writeStorageBufferAt(device, handle, bufferAddress, range);
		return handle;
	}

	public int createUniformBuffer(final VkDevice device, final long bufferAddress, final long range)
	{
		int handle = allocate(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER);
		writeUniformBufferAt(device, handle, bufferAddress, range);
		return handle;
	}

	public int createSampledImage(final VkDevice device, final VkImageViewCreateInfo view, final int layout)
	{
		int handle = allocate(VK12.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE);
		writeSampledImageAt(device, handle, view, layout);
		return handle;
	}

	public int createSampler(final VkDevice device, final VkSamplerCreateInfo samplerInfo)
	{
		int handle = allocate(VK12.VK_DESCRIPTOR_TYPE_SAMPLER);
		writeSamplerAt(device, handle, samplerInfo);
		return handle;
	}

	public void writeStorageBufferAt(final VkDevice device, final int handle, final long bufferAddress, final long range)
	{
		writeResourceAt(device, VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, handle, (stack, info) ->
				info.data().pAddressRange(VkDeviceAddressRangeEXT.calloc(stack).address$(bufferAddress).size(range)));
	}

	public void writeUniformBufferAt(final VkDevice device, final int handle, final long bufferAddress, final long range)
	{
		writeResourceAt(device, VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, handle, (stack, info) ->
				info.data().pAddressRange(VkDeviceAddressRangeEXT.calloc(stack).address$(bufferAddress).size(range)));
	}

	public void writeSampledImageAt(final VkDevice device, final int handle, final VkImageViewCreateInfo view, final int layout)
	{
		writeResourceAt(device, VK12.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, handle, (stack, info) ->
				info.data().pImage(VkImageDescriptorInfoEXT.calloc(stack).sType$Default().pView(view).layout(layout)));
	}

	public void writeSamplerAt(final VkDevice device, final int handle, final VkSamplerCreateInfo samplerInfo)
	{
		Region region = regionFor(VK12.VK_DESCRIPTOR_TYPE_SAMPLER);
		long byteOffset = byteOffsetFor(region, handle);
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkSamplerCreateInfo.Buffer samplers = VkSamplerCreateInfo.calloc(1, stack);
			samplers.get(0).set(samplerInfo);
			VkHostAddressRangeEXT.Buffer hosts = VkHostAddressRangeEXT.calloc(1, stack);
			hosts.get(0).address$(MemoryUtil.memByteBuffer(this.stagingPointer + byteOffset, (int) region.writeSize));
			VkHostAddressRangeEXT.nsize(hosts.get(0).address(), region.writeSize);
			int result = EXTDescriptorHeap.vkWriteSamplerDescriptorsEXT(device, samplers, hosts);
			check(result, "vkWriteSamplerDescriptorsEXT");
		}
		markDirty(byteOffset, region.writeSize);
	}

	private interface DescriptorConfigurer
	{
		void configure(MemoryStack stack, VkResourceDescriptorInfoEXT info);
	}

	private void writeResourceAt(final VkDevice device, final int descriptorType, final int handle,
			final DescriptorConfigurer configurer)
	{
		Region region = regionFor(descriptorType);
		long byteOffset = byteOffsetFor(region, handle);
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkResourceDescriptorInfoEXT.Buffer infos = VkResourceDescriptorInfoEXT.calloc(1, stack);
			infos.get(0).sType$Default().type(descriptorType);
			configurer.configure(stack, infos.get(0));
			VkHostAddressRangeEXT.Buffer hosts = VkHostAddressRangeEXT.calloc(1, stack);
			hosts.get(0).address$(MemoryUtil.memByteBuffer(this.stagingPointer + byteOffset, (int) region.writeSize));
			VkHostAddressRangeEXT.nsize(hosts.get(0).address(), region.writeSize);
			int result = EXTDescriptorHeap.vkWriteResourceDescriptorsEXT(device, infos, hosts);
			check(result, "vkWriteResourceDescriptorsEXT");
		}
		markDirty(byteOffset, region.writeSize);
	}

	private int allocate(final int descriptorType)
	{
		Region region = regionFor(descriptorType);
		Integer recycled = region.freeSlots.pollFirst();
		int slot;
		if (recycled != null)
		{
			slot = recycled.intValue();
		}
		else
		{
			if (region.next >= region.capacity)
			{
				throw new IllegalStateException("descriptor heap region exhausted for type " + descriptorType
						+ " (capacity " + region.capacity + ")");
			}
			slot = region.next++;
		}
		return region.baseIndex + slot;
	}

	/** Schedules a descriptor slot for reuse once no in-flight frame can still reference it. */
	public void retire(final int descriptorType, final int handle, final long freeAtFrame)
	{
		this.retired.add(new RetiredDescriptor(descriptorType, handle, freeAtFrame));
	}

	/** Number of descriptor slots of the given type that can still be allocated. */
	public int remainingCapacity(final int descriptorType)
	{
		Region region = this.regions.get(Integer.valueOf(descriptorType));
		if (region == null)
		{
			return 0;
		}
		return (region.capacity - region.next) + region.freeSlots.size();
	}

	/** Moves retired descriptor slots whose deferral window has passed back to the free lists. */
	public void reclaim(final long frame)
	{
		for (int i = this.retired.size() - 1; i >= 0; i--)
		{
			RetiredDescriptor entry = this.retired.get(i);
			if (entry.freeAtFrame <= frame)
			{
				Region region = regionFor(entry.descriptorType);
				int slot = entry.handle - region.baseIndex;
				if (slot >= 0 && slot < region.capacity)
				{
					region.freeSlots.addLast(Integer.valueOf(slot));
				}
				int last = this.retired.size() - 1;
				if (i != last)
				{
					this.retired.set(i, this.retired.get(last));
				}
				this.retired.remove(last);
			}
		}
	}

	private void markDirty(final long offset, final long length)
	{
		this.dirtyRanges.add(new long[] { offset, length });
	}

	private static final class ByteRange
	{
		final long offset;
		long length;
		ByteRange(long offset, long length) { this.offset = offset; this.length = length; }
	}

	/**
	 * Copies all descriptor slots written since the last flush from the staging shadow into
	 * the device-local heap and makes the heap reads visible to subsequent GPU work.
	 */
	public void flushUploads(final VkCommandBuffer commandBuffer)
	{
		if (this.dirtyRanges.isEmpty())
		{
			return;
		}
		ArrayList<ByteRange> ranges = new ArrayList<>(this.dirtyRanges.size());
		for (long[] dirty : this.dirtyRanges)
		{
			ranges.add(new ByteRange(dirty[0], dirty[1]));
		}
		this.dirtyRanges.clear();
		ranges.sort(Comparator.comparingLong(r -> r.offset));
		ArrayList<ByteRange> merged = new ArrayList<>(ranges.size());
		for (ByteRange range : ranges)
		{
			if (!merged.isEmpty())
			{
				ByteRange last = merged.get(merged.size() - 1);
				if (range.offset <= last.offset + last.length)
				{
					long end = Math.max(last.offset + last.length, range.offset + range.length);
					last.length = end - last.offset;
					continue;
				}
			}
			merged.add(range);
		}
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkBufferCopy.Buffer copies = VkBufferCopy.calloc(merged.size(), stack);
			for (int i = 0; i < merged.size(); i++)
			{
				ByteRange range = merged.get(i);
				copies.get(i).srcOffset(range.offset).dstOffset(this.bufferBaseOffset + range.offset).size(range.length);
			}
			VK12.vkCmdCopyBuffer(commandBuffer, this.stagingBuffer, this.buffer, copies);

			VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default();
			barrier.srcStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR);
			barrier.srcAccessMask(VK12.VK_ACCESS_TRANSFER_WRITE_BIT);
			long dstStageMask = VK12.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT
					| VK12.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT
					| VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
					| KHRSynchronization2.VK_PIPELINE_STAGE_2_TASK_SHADER_BIT_EXT
					| KHRSynchronization2.VK_PIPELINE_STAGE_2_MESH_SHADER_BIT_EXT;
			barrier.dstStageMask(dstStageMask);
			long heapReadAccess = this.samplerHeap
					? EXTDescriptorHeap.VK_ACCESS_2_SAMPLER_HEAP_READ_BIT_EXT
					: EXTDescriptorHeap.VK_ACCESS_2_RESOURCE_HEAP_READ_BIT_EXT;
			barrier.dstAccessMask(heapReadAccess | VK12.VK_ACCESS_MEMORY_READ_BIT);
			VkDependencyInfo dependency = VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(barrier);
			KHRSynchronization2.vkCmdPipelineBarrier2KHR(commandBuffer, dependency);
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

	private Region regionFor(final int descriptorType)
	{
		Region region = this.regions.get(Integer.valueOf(descriptorType));
		if (region == null)
		{
			throw new IllegalStateException("no descriptor region for type " + descriptorType);
		}
		return region;
	}

	private static long byteOffsetFor(final Region region, final int handle)
	{
		int slot = handle - region.baseIndex;
		if (slot < 0 || slot >= region.capacity)
		{
			throw new IllegalStateException("invalid descriptor handle " + handle);
		}
		return region.baseOffset + (long) slot * region.arrayStride;
	}

	public void destroy(final VkDevice device)
	{
		if (this.destroyed) { return; }
		this.destroyed = true;
		VK12.vkUnmapMemory(device, this.stagingMemory);
		VK12.vkDestroyBuffer(device, this.stagingBuffer, null);
		VK12.vkFreeMemory(device, this.stagingMemory, null);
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
