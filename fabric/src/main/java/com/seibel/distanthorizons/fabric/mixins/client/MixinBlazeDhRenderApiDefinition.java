package com.seibel.distanthorizons.fabric.mixins.client;

import com.seibel.distanthorizons.api.interfaces.render.renderDef.IDhApiTerrainRenderer;
import com.seibel.distanthorizons.common.render.blaze.BlazeDhRenderApiDefinition;
import com.seibel.distanthorizons.fabric.rawvk.RawVkDhTerrainRenderer;
import com.seibel.distanthorizons.fabric.rawvk.RawVkGpuTerrainRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** 让 Blaze 渲染定义在 raw VK 可用时，把地形渲染器换成 raw VK 版本（失败时自动逐级回退）。 */
@Mixin(BlazeDhRenderApiDefinition.class)
public class MixinBlazeDhRenderApiDefinition
{
	@Inject(method = "getTerrainRenderer", at = @At("RETURN"), cancellable = true)
	private void rawvk$getTerrainRenderer(CallbackInfoReturnable<IDhApiTerrainRenderer> cir)
	{
		if (RawVkGpuTerrainRenderer.INSTANCE.isUsable())
		{
			cir.setReturnValue(RawVkGpuTerrainRenderer.INSTANCE);
			return;
		}
		if (RawVkDhTerrainRenderer.INSTANCE.isUsable())
		{
			cir.setReturnValue(RawVkDhTerrainRenderer.INSTANCE);
		}
	}
}
