package com.seibel.distanthorizons.fabric.mixins.client;

import com.seibel.distanthorizons.core.level.AbstractDhLevel;
import com.seibel.distanthorizons.core.wrapperInterfaces.chunk.IChunkWrapper;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuWorldgenManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Stage 4c: routes client chunk updates into the GPU worldgen pipeline (GLS1 DB). */
@Mixin(AbstractDhLevel.class)
public class MixinAbstractDhLevel
{
	@Inject(method = "updateChunkAsync", at = @At("HEAD"), cancellable = true)
	private void rawvk$gpuWorldgen(IChunkWrapper chunkWrapper, int chunkHash, CallbackInfo ci)
	{
		AbstractDhLevel self = (AbstractDhLevel) (Object) this;
		if (GpuWorldgenManager.tryHandleChunkUpdate(self, chunkWrapper, chunkHash))
		{
			ci.cancel();
		}
	}
}
