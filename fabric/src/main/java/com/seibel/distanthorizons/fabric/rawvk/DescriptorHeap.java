package com.seibel.distanthorizons.fabric.rawvk;

import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTDescriptorHeap;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkResourceDescriptorInfoEXT;

/**
 * 持久 descriptor heap 载体（spec §5）：一段持有描述符 payload 的 GPU 内存。
 *
 * <p>每帧只 {@link #bind(VkCommandBuffer)} 一次；资源访问全部靠 shader 里的
 * {@code DescriptorHandle<T>}（堆内索引），没有 descriptor set。
 */
public final class DescriptorHeap {
    /** 堆内一个槽位的字节跨距（按 buffer 描述符大小对齐）。 */
    private final long slotStride;

    private final long buffer;
    private final long memory;
    private final long deviceAddress;
    private final long size;
    private final long reservedOffset;
    private final long reservedSize;
    private final long mappedPointer;
    private final ByteBuffer mapped;

    private int nextSlot;

    private DescriptorHeap(final VkDevice device, final VkPhysicalDevice physicalDevice, final int capacity) {
        this.slotStride = slotSize(physicalDevice);
        HeapProperties heapProperties = queryProperties(physicalDevice);
        long contentBytes = align(this.slotStride * capacity, heapProperties.alignment());
        this.reservedOffset = contentBytes;
        this.reservedSize = heapProperties.minReservedRange();
        this.size = contentBytes + this.reservedSize;

        try (MemoryStack stack = MemoryStack.stackPush()) {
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
            allocateInfo.pNext(org.lwjgl.vulkan.VkMemoryAllocateFlagsInfo.calloc(stack).sType$Default()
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
            this.mapped = MemoryUtil.memByteBuffer(this.mappedPointer, (int) this.size);
        }
    }

    public static DescriptorHeap create(final VkDevice device, final VkPhysicalDevice physicalDevice, final int capacity) {
        return new DescriptorHeap(device, physicalDevice, capacity);
    }

    private static long slotSize(final VkPhysicalDevice physicalDevice) {
        return EXTDescriptorHeap.vkGetPhysicalDeviceDescriptorSizeEXT(physicalDevice, VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
    }

    /** 写一条 storage buffer 描述符到指定槽位，返回槽位索引。 */
    public int writeStorageBuffer(final VkDevice device, final long bufferAddress, final long range) {
        int slot = this.nextSlot++;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkResourceDescriptorInfoEXT.Buffer infos = VkResourceDescriptorInfoEXT.calloc(1, stack);
            infos.get(0).sType$Default().type(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
            infos.get(0).data().pAddressRange(
                    org.lwjgl.vulkan.VkDeviceAddressRangeEXT.calloc(stack).address$(bufferAddress).size(range));

            org.lwjgl.vulkan.VkHostAddressRangeEXT.Buffer hosts = org.lwjgl.vulkan.VkHostAddressRangeEXT.calloc(1, stack);
            hosts.get(0).address$(MemoryUtil.memByteBuffer(this.mappedPointer + (long) slot * this.slotStride, (int) this.slotStride));
            org.lwjgl.vulkan.VkHostAddressRangeEXT.nsize(hosts.get(0).address(), this.slotStride);

            int result = EXTDescriptorHeap.vkWriteResourceDescriptorsEXT(device, infos, hosts);
            check(result, "vkWriteResourceDescriptorsEXT");
        }
        return slot;
    }

    private static long align(final long value, final long alignment) {
        long a = Math.max(alignment, 1L);
        return (value + a - 1L) / a * a;
    }

    private record HeapProperties(long alignment, long minReservedRange) {
    }

    private static HeapProperties queryProperties(final VkPhysicalDevice physicalDevice) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var properties = org.lwjgl.vulkan.VkPhysicalDeviceDescriptorHeapPropertiesEXT.calloc(stack).sType$Default();
            var properties2 = org.lwjgl.vulkan.VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(properties);
            VK12.vkGetPhysicalDeviceProperties2(physicalDevice, properties2);
            long alignment = Math.max(properties.resourceHeapAlignment(), 1L);
            long minReserved = Math.max(properties.minResourceHeapReservedRange(), 0L);
            return new HeapProperties(alignment, minReserved);
        }
    }

    /** 每帧一次，把整张堆绑进命令流。 */
    public void bind(final VkCommandBuffer commandBuffer, final MemoryStack stack) {
        var info = org.lwjgl.vulkan.VkBindHeapInfoEXT.calloc(stack).sType$Default();
        info.heapRange().address$(this.deviceAddress).size(this.size);
        info.reservedRangeOffset(this.reservedOffset).reservedRangeSize(this.reservedSize);
        EXTDescriptorHeap.vkCmdBindResourceHeapEXT(commandBuffer, info);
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