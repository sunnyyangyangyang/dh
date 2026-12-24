package com.seibel.distanthorizons.fabric.rawvk;

import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.EXTDescriptorHeap;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkHostAddressRangeConstEXT;
import org.lwjgl.vulkan.VkPushDataInfoEXT;

/** vkCmdPushDataEXT helpers: descriptor-heap pipelines have no pipeline layout / push constants. */
final class RawVkPushData
{
	private RawVkPushData() { }

	static void push(VkCommandBuffer commandBuffer, ByteBuffer data, MemoryStack stack)
	{
		VkPushDataInfoEXT info = VkPushDataInfoEXT.calloc(stack).sType$Default().offset(0);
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
