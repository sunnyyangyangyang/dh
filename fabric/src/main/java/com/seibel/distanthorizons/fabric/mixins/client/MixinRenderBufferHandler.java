package com.seibel.distanthorizons.fabric.mixins.client;

import com.seibel.distanthorizons.api.interfaces.override.rendering.IDhApiCullingFrustum;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.AbstractDhApiRenderDefinition;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodBufferContainer;
import com.seibel.distanthorizons.core.render.RenderBufferHandler;
import com.seibel.distanthorizons.core.render.RenderParam;
import com.seibel.distanthorizons.core.util.objects.SortedArraySet;
import com.seibel.distanthorizons.fabric.rawvk.RawVkGpuTerrainRenderer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Stage 3: while the raw-VK GPU-driven terrain renderer is active, the CPU frustum test
 * in RenderBufferHandler.buildRenderList is bypassed so all enabled sections reach the
 * renderer; the compute shader performs the frustum culling instead.
 * Stage 4: while GPU LOD selection is active, the CPU render list is skipped entirely;
 * the compute selection pass walks the uploaded render-section tree instead.
 */
@Mixin(RenderBufferHandler.class)
public class MixinRenderBufferHandler
{
	@Shadow private AbstractDhApiRenderDefinition currentRenderDefinition;
	@Shadow @Final private SortedArraySet<LodBufferContainer> loadedNearToFarBuffers;
	@Shadow private long visibleBufferCount;
	@Shadow private long culledBufferCount;
	@Shadow private long shadowVisibleBufferCount;
	@Shadow private long shadowCulledBufferCount;
	@Shadow private double sortCameraBlockX;
	@Shadow private double sortCameraBlockZ;

	@Inject(method = "buildRenderList", at = @At("HEAD"), cancellable = true)
	private void rawvk$gpuLodSelection(RenderParam renderParams, CallbackInfo ci)
	{
		if (RawVkGpuTerrainRenderer.gpuLodSelectionActive())
		{
			// GPU LOD selection walks the uploaded render-section tree itself; only keep the
			// minimal bookkeeping other RenderBufferHandler consumers rely on.
			this.currentRenderDefinition = renderParams.renderDefinition;
			this.loadedNearToFarBuffers.clear();
			this.sortCameraBlockX = renderParams.exactCameraPosition.x;
			this.sortCameraBlockZ = renderParams.exactCameraPosition.z;
			this.visibleBufferCount = 0;
			this.culledBufferCount = 0;
			this.shadowVisibleBufferCount = 0;
			this.shadowCulledBufferCount = 0;
			ci.cancel();
		}
	}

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