package com.seibel.distanthorizons.fabric.mixins.client;

import com.seibel.distanthorizons.api.interfaces.render.renderDef.AbstractDhApiRenderDefinition;
import com.seibel.distanthorizons.core.dataObjects.render.ColumnRenderSource;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.ColumnRenderBufferBuilder;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodQuadBuilder;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IClientLevelWrapper;
import com.seibel.distanthorizons.fabric.rawvk.RawVkGpuMesher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Stage 4b: redirects section mesh building to the raw-VK GPU mesh compute job builder when available. */
@Mixin(ColumnRenderBufferBuilder.class)
public class MixinColumnRenderBufferBuilder
{
	@Inject(method = "makeLodRenderData", at = @At("HEAD"), cancellable = true)
	private static void rawvk$gpuMesh(
			LodQuadBuilder quadBuilder, ColumnRenderSource renderSource, IClientLevelWrapper clientLevelWrapper,
			AbstractDhApiRenderDefinition renderDefinition, ColumnRenderSource[] adjRegions,
			ColumnRenderSource[][] diagonalRegions, boolean[] isSameDetailLevel,
			CallbackInfo ci)
	{
		if (RawVkGpuMesher.tryHandle(quadBuilder, renderSource, clientLevelWrapper, renderDefinition,
				adjRegions, diagonalRegions, isSameDetailLevel))
		{
			ci.cancel();
		}
	}
}
