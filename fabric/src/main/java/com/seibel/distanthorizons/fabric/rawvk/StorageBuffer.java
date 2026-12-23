package com.seibel.distanthorizons.fabric.rawvk;

import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;

/** 带设备地址的 storage buffer（M2：arena 的临时形态；M1 正式版会换成 VMA + 上传环）。 */
public final class StorageBuffer {
    private final long buffer;
    private final long memory;
    private final long mappedPointer;
    private final long deviceAddress;
    private final long size;

    private StorageBuffer(final VkDevice device, final VkPhysicalDevice physicalDevice, final long size, final ByteBuffer initialData) {
        this.size = size;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCreateInfo bufferInfo = VkBufferCreateInfo.calloc(stack)
                    .sType$Default()
                    .size(size)
                    .usage(VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT)
                    .sharingMode(VK12.VK_SHARING_MODE_EXCLUSIVE);
            var handle = stack.callocLong(1);
            check(VK12.vkCreateBuffer(device, bufferInfo, null, handle), "vkCreateBuffer(storage)");
            this.buffer = handle.get(0);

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
            allocateInfo.pNext(org.lwjgl.vulkan.VkMemoryAllocateFlagsInfo.calloc(stack).sType$Default()
                    .flags(0x2 /* VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT */));
            var memoryHandle = stack.callocLong(1);
            check(VK12.vkAllocateMemory(device, allocateInfo, null, memoryHandle), "vkAllocateMemory(storage)");
            this.memory = memoryHandle.get(0);
            check(VK12.vkBindBufferMemory(device, this.buffer, this.memory, 0L), "vkBindBufferMemory(storage)");

            var addressInfo = org.lwjgl.vulkan.VkBufferDeviceAddressInfo.calloc(stack).sType$Default().buffer(this.buffer);
            this.deviceAddress = VK12.vkGetBufferDeviceAddress(device, addressInfo);

            var mapped = stack.callocPointer(1);
            check(VK12.vkMapMemory(device, this.memory, 0L, size, 0, mapped), "vkMapMemory(storage)");
            this.mappedPointer = mapped.get(0);

            if (initialData != null) {
                MemoryUtil.memCopy(MemoryUtil.memAddress(initialData), this.mappedPointer, initialData.remaining());
            }
        }
    }

    public static StorageBuffer create(final VkDevice device, final VkPhysicalDevice physicalDevice, final long size, final ByteBuffer initialData) {
        return new StorageBuffer(device, physicalDevice, size, initialData);
    }

    /** 直接写已映射内存（每帧小更新用）。 */
    public void upload(final long offset, final java.nio.ByteBuffer data) {
        MemoryUtil.memCopy(MemoryUtil.memAddress(data), this.mappedPointer + offset, data.remaining());
    }

    public long deviceAddress() {
        return this.deviceAddress;
    }

    public long size() {
        return this.size;
    }

    public void destroy(final VkDevice device) {
        VK12.vkUnmapMemory(device, this.memory);
        VK12.vkDestroyBuffer(device, this.buffer, null);
        VK12.vkFreeMemory(device, this.memory, null);
    }

    private static int findMemoryType(final VkPhysicalDeviceMemoryProperties properties, final int typeBits, final int required) {
        for (int i = 0; i < properties.memoryTypeCount(); i++) {
            if ((typeBits & (1 << i)) != 0 && (properties.memoryTypes(i).propertyFlags() & required) == required) {
                return i;
            }
        }
        throw new IllegalStateException("no memory type for flags 0x" + Integer.toHexString(required));
    }

    private static void check(final int result, final String what) {
        if (result != VK12.VK_SUCCESS) {
            throw new IllegalStateException(what + " failed: " + result);
        }
    }
}