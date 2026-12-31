package com.seibel.distanthorizons.fabric.mixins.client;

import com.seibel.distanthorizons.fabric.rawvk.RawVkDebugDump;
import com.seibel.distanthorizons.fabric.rawvk.RawVkGpuTerrainRenderer;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Debug only: with -Drawvk.lockView, lock player camera after each client tick for parity dumps. */
@Mixin(Minecraft.class)
public class MixinMinecraftRawVkDebug
{
	private long rawvk$tickStartNs;
	@Inject(method = "tick()V", at = @At("HEAD"))
	private void rawvk$tickStart(CallbackInfo ci)
	{
		this.rawvk$tickStartNs = System.nanoTime();
	}
	@Inject(method = "tick()V", at = @At("TAIL"))
	private void rawvk$lockView(CallbackInfo ci)
	{
		RawVkGpuTerrainRenderer.reportClientTickNs(System.nanoTime() - this.rawvk$tickStartNs);
		RawVkDebugDump.lockBeforeRender();
	}
}
