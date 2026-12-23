package com.seibel.distanthorizons.fabric.mixins.client;

import com.seibel.distanthorizons.fabric.rawvk.RawVkDebugDump;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Debug only: with -Drawvk.lockView, lock player camera after each client tick for parity dumps. */
@Mixin(Minecraft.class)
public class MixinMinecraftRawVkDebug
{
	@Inject(method = "tick()V", at = @At("TAIL"))
	private void rawvk$lockView(CallbackInfo ci)
	{
		RawVkDebugDump.lockBeforeRender();
	}
}
