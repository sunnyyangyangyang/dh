package com.seibel.distanthorizons.fabric.mixins.client;

import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanInstance;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.checkpoints.CheckpointExtension;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.seibel.distanthorizons.fabric.rawvk.RawVkRuntime;
import org.lwjgl.util.vma.VmaAllocatorCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** 捕获 Mojang 创建的 VulkanDevice，并把 VMA 的 vulkanApiVersion 抬到 1.4。 */
@Mixin(VulkanBackend.class)
public abstract class MixinVulkanBackend
{
	private static final int VK_API_VERSION_1_4 = 0x00400000;
	
	@Redirect(
			method = "createVma(Lorg/lwjgl/vulkan/VkDevice;)J",
			at = @At(
					value = "INVOKE",
					target = "Lorg/lwjgl/util/vma/VmaAllocatorCreateInfo;vulkanApiVersion(I)Lorg/lwjgl/util/vma/VmaAllocatorCreateInfo;"))
	private static VmaAllocatorCreateInfo rawvk$raiseVmaApiVersion(VmaAllocatorCreateInfo createInfo, int requested)
	{
		return createInfo.vulkanApiVersion(VK_API_VERSION_1_4);
	}
	
	@Redirect(
			method = "createDevice(Ljava/lang/String;ILcom/mojang/renderpearl/api/device/GpuDebugOptions;)Lcom/mojang/renderpearl/api/device/GpuDevice;",
			at = @At(value = "NEW", target = "com/mojang/renderpearl/backend/vulkan/VulkanDevice"))
	private static VulkanDevice rawvk$captureDevice(
			final VulkanInstance instance,
			final VulkanPhysicalDevice physicalDevice,
			final FeatureSet enabledFeatureSet,
			final VkDevice vkDevice,
			final long vma,
			final CheckpointExtension checkpointExtension)
	{
		org.lwjgl.vulkan.VkPhysicalDevice vkPhysicalDevice = physicalDevice.vkPhysicalDevice();
		VulkanDevice device = new VulkanDevice(instance, physicalDevice, enabledFeatureSet, vkDevice, vma, checkpointExtension);
		RawVkRuntime.setDevice(device);
		RawVkRuntime.setPhysicalDevice(vkPhysicalDevice);
		return device;
	}
}
