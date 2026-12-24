package com.seibel.distanthorizons.fabric.mixins.client;

import com.seibel.distanthorizons.api.interfaces.override.rendering.IDhApiCullingFrustum;
import com.seibel.distanthorizons.core.render.RenderBufferHandler;
import com.seibel.distanthorizons.fabric.rawvk.RawVkGpuTerrainRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Stage 3: while the raw-VK GPU-driven terrain renderer is active, the CPU frustum test
 * in RenderBufferHandler.buildRenderList is bypassed so all enabled sections reach the
 * renderer; the compute shader performs the frustum culling instead.
 */
@Mixin(RenderBufferHandler.class)
public class MixinRenderBufferHandler
{
	@Redirect(
			method = "buildRenderList",
			at = @At(
					value = "INVOKE",
					target = "Lcom/seibel/distanthorizons/api/interfaces/override/rendering/IDhApiCullingFrustum;intersects(IIII)Z"))
	private boolean rawvk$gpuFrustumCulling(IDhApiCullingFrustum frustum, int blockMinX, int blockMinZ, int blockWidth, int detailLevel)
	{
		if (RawVkGpuTerrainRenderer.gpuCullActive())
		{
			return true;
		}
		return frustum.intersects(blockMinX, blockMinZ, blockWidth, detailLevel);
	}
}
