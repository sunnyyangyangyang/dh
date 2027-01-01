package com.seibel.distanthorizons.fabric.rawvk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRDynamicRendering;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkRenderingAttachmentInfoKHR;
import org.lwjgl.vulkan.VkRenderingInfo;
import org.lwjgl.vulkan.VkRenderingInfoKHR;

/** Shared VK_KHR_dynamic_rendering helpers for the RawVK terrain/probe passes. */
final class RawVkDynamicRendering
{
	private RawVkDynamicRendering() { }

	static void begin(VkCommandBuffer cmd, long colorView, long depthView, int width, int height)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkRenderingAttachmentInfoKHR.Buffer color = VkRenderingAttachmentInfoKHR.calloc(1, stack);
			color.get(0)
					.sType$Default()
					.imageView(colorView)
					.imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL)
					.loadOp(VK12.VK_ATTACHMENT_LOAD_OP_LOAD)
					.storeOp(VK12.VK_ATTACHMENT_STORE_OP_STORE);
			VkRenderingAttachmentInfoKHR depth = VkRenderingAttachmentInfoKHR.calloc(stack);
			depth
					.sType$Default()
					.imageView(depthView)
					.imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL)
					.loadOp(VK12.VK_ATTACHMENT_LOAD_OP_LOAD)
					.storeOp(VK12.VK_ATTACHMENT_STORE_OP_STORE);
			VkRenderingInfoKHR info = VkRenderingInfoKHR.calloc(stack);
			info.sType$Default();
			info.renderArea().offset().set(0, 0);
			info.renderArea().extent().set(width, height);
			info.layerCount(1);
			info.pColorAttachments(color);
			VkRenderingInfo.ncolorAttachmentCount(info.address(), 1);
			info.pDepthAttachment(depth);
			KHRDynamicRendering.vkCmdBeginRenderingKHR(cmd, info);
		}
	}

	static void end(VkCommandBuffer cmd)
	{
		KHRDynamicRendering.vkCmdEndRenderingKHR(cmd);
	}
}
