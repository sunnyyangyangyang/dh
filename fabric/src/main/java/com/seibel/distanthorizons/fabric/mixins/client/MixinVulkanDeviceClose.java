package com.seibel.distanthorizons.fabric.mixins.client;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.seibel.distanthorizons.fabric.rawvk.RawVkProbe;
import com.seibel.distanthorizons.fabric.rawvk.RawVkDhTerrainRenderer;
import com.seibel.distanthorizons.fabric.rawvk.RawVkGpuRenderLoader;
import com.seibel.distanthorizons.fabric.rawvk.RawVkGpuTerrainRenderer;
import com.seibel.distanthorizons.fabric.rawvk.RawVkRuntime;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 设备关闭前释放 raw VK 实验资源。 */
@Mixin(VulkanDevice.class)
public abstract class MixinVulkanDeviceClose
{
	@Inject(method = "close", at = @At("HEAD"))
	private void rawvk$release(CallbackInfo ci)
	{
		RawVkProbe.release();
		RawVkDhTerrainRenderer.INSTANCE.release();
		RawVkGpuRenderLoader.release();
		com.seibel.distanthorizons.fabric.rawvk.RawVkGpuWorldgen.release();
		RawVkGpuTerrainRenderer.INSTANCE.release();
		RawVkRuntime.setDevice(null);
		RawVkRuntime.setPhysicalDevice(null);
	}
}
