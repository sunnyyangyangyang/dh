package com.seibel.distanthorizons.fabric.rawvk;

import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkSamplerCreateInfo;

/** Rebuilds the exact VkSamplerCreateInfo RenderPearl used for a GpuSampler descriptor-heap entry. */
final class RawVkHeapSampler
{
	private RawVkHeapSampler() { }

	static VkSamplerCreateInfo createInfo(VulkanGpuSampler sampler, MemoryStack stack)
	{
		double maxLod = sampler.getMaxLod().orElse(1000.0);
		VkSamplerCreateInfo info = VkSamplerCreateInfo.calloc(stack)
				.sType$Default()
				.magFilter(VulkanConst.toVk(sampler.getMagFilter()))
				.minFilter(VulkanConst.toVk(sampler.getMinFilter()))
				.mipmapMode(maxLod > 0.25 ? VK12.VK_SAMPLER_MIPMAP_MODE_LINEAR : VK12.VK_SAMPLER_MIPMAP_MODE_NEAREST)
				.addressModeU(VulkanConst.toVk(sampler.getAddressModeU()))
				.addressModeV(VulkanConst.toVk(sampler.getAddressModeV()))
				.mipLodBias(0.0f)
				.maxLod(Math.max(0.25f, (float) maxLod))
				.anisotropyEnable(sampler.getMaxAnisotropy() > 1)
				.maxAnisotropy((float) sampler.getMaxAnisotropy());
		return info;
	}

	static int write(DescriptorHeap heap, VkDevice vk, VulkanGpuSampler sampler, MemoryStack stack)
	{
		return heap.writeSampler(vk, createInfo(sampler, stack));
	}
}
