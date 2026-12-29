package com.seibel.distanthorizons.fabric.mixins.client;

import com.seibel.distanthorizons.api.enums.rendering.EDhApiTerrainVertexFormat;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiTransparency;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.AbstractDhApiRenderDefinition;
import com.seibel.distanthorizons.core.config.Config;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodBufferContainer;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodQuadBuilder;
import com.seibel.distanthorizons.core.level.IDhClientLevel;
import com.seibel.distanthorizons.core.render.QuadTree.LodRenderSection;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IClientLevelWrapper;
import com.seibel.distanthorizons.coreapi.DependencyInjection.OverrideInjector;
import com.seibel.distanthorizons.fabric.rawvk.RawVkGpuRenderLoader;
import com.seibel.distanthorizons.fabric.rawvk.RawVkGpuTerrainRenderer;
import com.seibel.distanthorizons.fabric.rawvk.RawVkGpuMesher;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodSectionStore;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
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
	@Shadow private IDhClientLevel clientLevel;
	@Shadow private IClientLevelWrapper clientLevelWrapper;
	@Shadow private volatile int[] loadingTerrainColumnCounts;
	@Shadow private volatile boolean loadingHasPlaceholders;

	/** Stage 4c: GLS1-backed GPU render load; skips the FullData -> ColumnRenderSource transform entirely. */
	@Inject(method = "getAndBuildRenderData", at = @At("HEAD"), cancellable = true)
	private void rawvk$gpuRenderLoad(CallbackInfoReturnable<LodQuadBuilder> cir)
	{
		if (!RawVkGpuRenderLoader.isEnabled())
		{
			return;
		}
		LodRenderSection self = (LodRenderSection) (Object) this;
		try
		{
			AbstractDhApiRenderDefinition renderDefinition = OverrideInjector.INSTANCE.get(AbstractDhApiRenderDefinition.class);
			if (renderDefinition == null)
			{
				return;
			}
			if (!RawVkGpuRenderLoader.tryHandle(this.clientLevel, this.clientLevelWrapper, self.pos, renderDefinition))
			{
				return;
			}
			int[] center = GpuLodSectionStore.forLevel(this.clientLevel).get(self.pos);
			if (center != null)
			{
				this.loadingTerrainColumnCounts = RawVkGpuRenderLoader.countTerrainColumns(center);
				this.loadingHasPlaceholders = RawVkGpuRenderLoader.hasPlaceholders(center);
			}
			boolean enableTransparency = Config.Client.Advanced.Graphics.Quality.transparency.get() == EDhApiTransparency.COMPLETE;
			LodQuadBuilder builder = LodQuadBuilder.getBuilder(enableTransparency, this.clientLevelWrapper, renderDefinition);
			cir.setReturnValue(builder);
		}
		catch (Throwable t)
		{
			com.seibel.distanthorizons.core.logging.DhLogger logger = new com.seibel.distanthorizons.core.logging.DhLoggerBuilder().build();
			logger.warn("[rawvk] GPU render load hook failed for " + com.seibel.distanthorizons.core.pos.DhSectionPos.toString(self.pos) + ": " + t, t);
		}
	}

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
		RawVkGpuRenderLoader.onSectionClosed(self.pos);
		RawVkGpuMesher.onSectionClosed(self.pos);
		RawVkGpuTerrainRenderer.markSectionChanged(self.pos);
	}
}
