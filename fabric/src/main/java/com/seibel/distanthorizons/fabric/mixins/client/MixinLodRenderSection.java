package com.seibel.distanthorizons.fabric.mixins.client;

import com.seibel.distanthorizons.api.enums.rendering.EDhApiTerrainVertexFormat;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodBufferContainer;
import com.seibel.distanthorizons.core.render.QuadTree.LodRenderSection;
import com.seibel.distanthorizons.fabric.rawvk.RawVkGpuTerrainRenderer;
import com.seibel.distanthorizons.fabric.rawvk.RawVkGpuMesher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;

/** Stage 4: tells the raw-VK GPU LOD scene to rebuild whenever a render section's uploaded buffers appear, change, or are closed. */
@Mixin(LodRenderSection.class)
public class MixinLodRenderSection
{
	@Inject(method = "uploadToGpuAsync", at = @At("RETURN"))
	private void rawvk$onUploadFinished(
			CompletableFuture<Void> parentFuture,
			ArrayList<ByteBuffer> opaqueBuffers,
			ArrayList<ByteBuffer> transparentBuffers,
			ArrayList<ByteBuffer> withoutSsaoBuffers,
			EDhApiTerrainVertexFormat vertexFormat,
			CallbackInfoReturnable<CompletableFuture<LodBufferContainer>> cir)
	{
		CompletableFuture<LodBufferContainer> future = cir.getReturnValue();
		if (future != null)
		{
			long pos = ((LodRenderSection) (Object) this).pos;
			future.whenComplete((container, error) -> RawVkGpuTerrainRenderer.markSectionChanged(pos));
		}
	}

	@Inject(method = "close", at = @At("HEAD"))
	private void rawvk$onClose(CallbackInfo ci)
	{
		LodRenderSection self = (LodRenderSection) (Object) this;
		RawVkGpuMesher.onSectionClosed(self.pos);
		RawVkGpuTerrainRenderer.markSectionChanged(self.pos);
	}
}
