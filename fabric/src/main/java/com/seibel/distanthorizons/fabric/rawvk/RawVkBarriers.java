package com.seibel.distanthorizons.fabric.rawvk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkMemoryBarrier2;

/** Narrow synchronization helpers replacing the old ALL_COMMANDS full pipeline flushes. */
final class RawVkBarriers
{
	private RawVkBarriers() { }

	/** Makes this renderer's color/depth attachment writes visible to later attachment work. */
	static void attachmentHandoff(VkCommandBuffer cmd)
	{
		long depthStages = VK12.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK12.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
		memoryBarrier(cmd,
				VK12.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | depthStages,
				VK12.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK12.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
				VK12.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | depthStages,
				VK12.VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK12.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
						| VK12.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK12.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
	}

	/** Opaque depth attachment writes -> HZB compute sampled reads. */
	static void depthWriteToComputeRead(VkCommandBuffer cmd)
	{
		memoryBarrier(cmd,
				VK12.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK12.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
				VK12.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
				VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK12.VK_ACCESS_SHADER_READ_BIT);
	}

	private static void memoryBarrier(VkCommandBuffer cmd, long srcStage, long srcAccess, long dstStage, long dstAccess)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default();
			barrier.srcStageMask(srcStage);
			barrier.srcAccessMask(srcAccess);
			barrier.dstStageMask(dstStage);
			barrier.dstAccessMask(dstAccess);
			VkDependencyInfo dependency = VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(barrier);
			KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dependency);
		}
	}
}
