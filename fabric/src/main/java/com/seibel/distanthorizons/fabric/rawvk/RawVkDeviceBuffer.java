package com.seibel.distanthorizons.fabric.rawvk;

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
 * Device-local raw Vulkan buffer used for the Stage 4b GPU mesh record arena and
 * other GPU-written / GPU-read storage that CPU code never maps.
 */
public final class RawVkDeviceBuffer
{
	private final VkDevice vk;
	private final long buffer;
	private final long memory;
	private final long size;
	private final int usage;
	private final long deviceAddress;
	private boolean destroyed = false;

	private RawVkDeviceBuffer(VkDevice vk, VkPhysicalDevice physicalDevice, long size, int usage)
	{
		if (size <= 0L)
		{
			throw new IllegalArgumentException("buffer size must be positive: " + size);
		}
		this.vk = vk;
		this.size = size;
		this.usage = usage;
		long createdBuffer = 0L;
		long createdMemory = 0L;
		long createdAddress = 0L;
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkBufferCreateInfo bufferInfo = VkBufferCreateInfo.calloc(stack)
					.sType$Default()
					.size(size)
					.usage(usage | VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT)
					.sharingMode(VK12.VK_SHARING_MODE_EXCLUSIVE);
			var handle = stack.callocLong(1);
			check(VK12.vkCreateBuffer(vk, bufferInfo, null, handle), "vkCreateBuffer(device)");
			createdBuffer = handle.get(0);

			VkMemoryRequirements requirements = VkMemoryRequirements.calloc(stack);
			VK12.vkGetBufferMemoryRequirements(vk, createdBuffer, requirements);
			VkPhysicalDeviceMemoryProperties memoryProperties = VkPhysicalDeviceMemoryProperties.calloc(stack);
			VK12.vkGetPhysicalDeviceMemoryProperties(physicalDevice, memoryProperties);
			int memoryType = findMemoryType(memoryProperties, requirements.memoryTypeBits(),
					VK12.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
			VkMemoryAllocateInfo allocateInfo = VkMemoryAllocateInfo.calloc(stack)
					.sType$Default()
					.allocationSize(requirements.size())
					.memoryTypeIndex(memoryType);
			allocateInfo.pNext(VkMemoryAllocateFlagsInfo.calloc(stack).sType$Default().flags(0x2 /* DEVICE_ADDRESS */));
			var memoryHandle = stack.callocLong(1);
			check(VK12.vkAllocateMemory(vk, allocateInfo, null, memoryHandle), "vkAllocateMemory(device)");
			createdMemory = memoryHandle.get(0);
			check(VK12.vkBindBufferMemory(vk, createdBuffer, createdMemory, 0L), "vkBindBufferMemory(device)");
			VkBufferDeviceAddressInfo addressInfo = VkBufferDeviceAddressInfo.calloc(stack).sType$Default().buffer(createdBuffer);
			createdAddress = VK12.vkGetBufferDeviceAddress(vk, addressInfo);
		}
		catch (RuntimeException | Error t)
		{
			if (createdBuffer != 0L) { try { VK12.vkDestroyBuffer(vk, createdBuffer, null); } catch (Throwable ignored) { } }
			if (createdMemory != 0L) { try { VK12.vkFreeMemory(vk, createdMemory, null); } catch (Throwable ignored) { } }
			throw t;
		}
		this.buffer = createdBuffer;
		this.memory = createdMemory;
		this.deviceAddress = createdAddress;
	}

	public static RawVkDeviceBuffer create(VkDevice vk, VkPhysicalDevice physicalDevice, long size, int usage)
	{
		return new RawVkDeviceBuffer(vk, physicalDevice, size, usage);
	}

	public long vkBuffer() { return this.buffer; }
	public long size() { return this.size; }
	public long deviceAddress() { return this.deviceAddress; }
	public int usage() { return this.usage; }

	public void destroy()
	{
		if (this.destroyed) { return; }
		this.destroyed = true;
		VK12.vkDestroyBuffer(this.vk, this.buffer, null);
		VK12.vkFreeMemory(this.vk, this.memory, null);
	}

	private static int findMemoryType(VkPhysicalDeviceMemoryProperties properties, int typeBits, int required)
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

	private static void check(int result, String what)
	{
		if (result != VK12.VK_SUCCESS)
		{
			throw new IllegalStateException(what + " failed: " + result);
		}
	}
}
