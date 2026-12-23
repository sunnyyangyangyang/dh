package com.seibel.distanthorizons.fabric.mixins.client;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/** 取当前帧正在录制的 raw 命令缓冲（RenderPearl 不公开暴露它）。 */
@Mixin(VulkanCommandEncoder.class)
public interface MixinVulkanCommandEncoderAccessor
{
	@Accessor("currentCommandBuffer")
	VkCommandBuffer rawvk$currentCommandBuffer();
	
	/** 取当前帧的命令缓冲；若 RenderPearl 尚未懒创建，则触发生成一个。 */
	@Invoker("commandBuffer")
	VkCommandBuffer rawvk$commandBuffer();
}
