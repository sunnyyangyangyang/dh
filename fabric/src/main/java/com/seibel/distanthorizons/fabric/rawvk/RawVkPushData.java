package com.seibel.distanthorizons.fabric.rawvk;

import java.nio.ByteBuffer;
import org.lwjgl.vulkan.EXTDescriptorHeap;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkHostAddressRangeConstEXT;
import org.lwjgl.vulkan.VkPushDataInfoEXT;

/** vkCmdPushDataEXT helpers: descriptor-heap pipelines have no pipeline layout / push constants. */
final class RawVkPushData
{
	private static final ThreadLocal<VkPushDataInfoEXT> PUSH_INFO = ThreadLocal.withInitial(() ->
	{
		VkPushDataInfoEXT info = VkPushDataInfoEXT.calloc();
		info.sType$Default();
		info.offset(0);
		return info;
	});

	private RawVkPushData() { }

	static void push(VkCommandBuffer commandBuffer, ByteBuffer data)
	{
		VkPushDataInfoEXT info = PUSH_INFO.get();
		info.data().address$(data);
		VkHostAddressRangeConstEXT.nsize(info.data().address(), data.remaining());
		EXTDescriptorHeap.vkCmdPushDataEXT(commandBuffer, info);
	}

	static void putHandle(ByteBuffer buffer, int offset, int handle)
	{
		buffer.putInt(offset, handle);
		buffer.putInt(offset + 4, 0);
	}
}
