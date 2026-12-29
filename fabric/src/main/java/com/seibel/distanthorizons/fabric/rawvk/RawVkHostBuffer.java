package com.seibel.distanthorizons.fabric.rawvk;

import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkBufferDeviceAddressInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkMemoryAllocateFlagsInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;

/**
 * Small persistently-mapped, host-visible coherent buffer allocated directly on the
 * RenderPearl VulkanDevice. Used for Stage 3 per-frame GPU-driven terrain data
 * (draw items, indirect commands, visible counts) where RenderPearl's GpuBuffer
 * API intentionally lacks storage-buffer/indirect support.
 */
public final class RawVkHostBuffer
{
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	private static boolean memoryTypesLogged = false;
	private final VkDevice vk;
	private final long buffer;
	private final long memory;
	private final long mappedPointer;
	private final long size;
	private final int usage;
	private final long deviceAddress;

	private RawVkHostBuffer(VkDevice vk, VkPhysicalDevice physicalDevice, long size, int usage)
	{
		this.vk = vk;
		this.size = size;
		this.usage = usage;
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkBufferCreateInfo bufferInfo = VkBufferCreateInfo.calloc(stack)
					.sType$Default()
					.size(size)
					.usage(usage | VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT)
					.sharingMode(VK12.VK_SHARING_MODE_EXCLUSIVE);
			var handle = stack.callocLong(1);
			check(VK12.vkCreateBuffer(vk, bufferInfo, null, handle), "vkCreateBuffer(host)");
			this.buffer = handle.get(0);

			VkMemoryRequirements requirements = VkMemoryRequirements.calloc(stack);
			VK12.vkGetBufferMemoryRequirements(vk, this.buffer, requirements);
			VkPhysicalDeviceMemoryProperties memoryProperties = VkPhysicalDeviceMemoryProperties.calloc(stack);
			VK12.vkGetPhysicalDeviceMemoryProperties(physicalDevice, memoryProperties);
			int memoryType = findMemoryType(memoryProperties, requirements.memoryTypeBits(),
					VK12.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK12.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
					VK12.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
			if (Boolean.getBoolean("rawvk.logMemoryTypes") && !memoryTypesLogged)
			{
				memoryTypesLogged = true;
				StringBuilder sb = new StringBuilder("[rawvk] Vulkan memory types for host buffers (chosen=" + memoryType + "):");
				for (int i = 0; i < memoryProperties.memoryTypeCount(); i++)
				{
					sb.append(" type").append(i).append("=0x").append(Integer.toHexString(memoryProperties.memoryTypes(i).propertyFlags()))
							.append("/heap").append(memoryProperties.memoryTypes(i).heapIndex());
				}
				LOGGER.info(sb.toString());
			}
			VkMemoryAllocateInfo allocateInfo = VkMemoryAllocateInfo.calloc(stack)
					.sType$Default()
					.allocationSize(requirements.size())
					.memoryTypeIndex(memoryType);
			allocateInfo.pNext(VkMemoryAllocateFlagsInfo.calloc(stack).sType$Default().flags(0x2 /* DEVICE_ADDRESS */));
			var memoryHandle = stack.callocLong(1);
			check(VK12.vkAllocateMemory(vk, allocateInfo, null, memoryHandle), "vkAllocateMemory(host)");
			this.memory = memoryHandle.get(0);
			check(VK12.vkBindBufferMemory(vk, this.buffer, this.memory, 0L), "vkBindBufferMemory(host)");
			VkBufferDeviceAddressInfo addressInfo = VkBufferDeviceAddressInfo.calloc(stack).sType$Default().buffer(this.buffer);
			this.deviceAddress = VK12.vkGetBufferDeviceAddress(vk, addressInfo);

			var mapped = stack.callocPointer(1);
			check(VK12.vkMapMemory(vk, this.memory, 0L, size, 0, mapped), "vkMapMemory(host)");
			this.mappedPointer = mapped.get(0);
		}
	}

	public static RawVkHostBuffer create(VkDevice vk, VkPhysicalDevice physicalDevice, long size, int usage)
	{
		return new RawVkHostBuffer(vk, physicalDevice, size, usage);
	}

	public long vkBuffer() { return this.buffer; }
	public long mappedPointer() { return this.mappedPointer; }
	public long size() { return this.size; }
	public long deviceAddress() { return this.deviceAddress; }
	public int usage() { return this.usage; }

	public void destroy()
	{
		VK12.vkUnmapMemory(this.vk, this.memory);
		VK12.vkDestroyBuffer(this.vk, this.buffer, null);
		VK12.vkFreeMemory(this.vk, this.memory, null);
	}

	private static int findMemoryType(VkPhysicalDeviceMemoryProperties properties, int typeBits, int required, int preferred)
	{
		if (preferred != 0)
		{
			for (int i = 0; i < properties.memoryTypeCount(); i++)
			{
				int flags = properties.memoryTypes(i).propertyFlags();
				if ((typeBits & (1 << i)) != 0 && (flags & required) == required && (flags & preferred) == preferred)
				{
					return i;
				}
			}
		}
		for (int i = 0; i < properties.memoryTypeCount(); i++)
		{
			if ((typeBits & (1 << i)) != 0 && (properties.memoryTypes(i).propertyFlags() & required) == required)
			{
				return i;
			}
		}
		throw new IllegalStateException("no host-visible coherent memory type for flags 0x" + Integer.toHexString(required));
	}

	private static void check(int result, String what)
	{
		if (result != VK12.VK_SUCCESS)
		{
			throw new IllegalStateException(what + " failed: " + result);
		}
	}
}
