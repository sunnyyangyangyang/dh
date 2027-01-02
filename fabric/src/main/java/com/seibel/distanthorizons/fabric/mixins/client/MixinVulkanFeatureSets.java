package com.seibel.distanthorizons.fabric.mixins.client;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.seibel.distanthorizons.fabric.rawvk.RawVkFeatureSets;
import java.util.HashSet;
import java.util.Set;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** 把 rawvk 的 FeatureSet 挂进“扩展可用即启用”那一档。 */
@Mixin(VulkanFeatureSets.class)
public abstract class MixinVulkanFeatureSets
{
	@Inject(method = "requiredIfExtensionsAvailableFeatureSets", at = @At("RETURN"), cancellable = true)
	private static void rawvk$addRequiredFeatureSet(CallbackInfoReturnable<Set<FeatureSet>> cir)
	{
		Set<FeatureSet> base = cir.getReturnValue();
		Set<FeatureSet> merged = new HashSet<>(base);
		merged.add(RawVkFeatureSets.REQUIRED);
		merged.add(RawVkFeatureSets.SUBGROUP_CONTROL);
		merged.add(RawVkFeatureSets.GPU_CULL);
		cir.setReturnValue(merged);
	}
}
