package com.seibel.distanthorizons.fabric.rawvk;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import java.util.Objects;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkImageViewCreateInfo;

/** Snapshot of RenderPearl texture-view fields needed to build a descriptor-heap image descriptor. */
final class RawVkHeapImage
{
	final long image;
	final int format;
	final int aspectMask;
	final int viewType;
	final int baseMipLevel;
	final int levelCount;
	final int baseArrayLayer;
	final int layerCount;

	private RawVkHeapImage(long image, int format, int aspectMask, int viewType,
			int baseMipLevel, int levelCount, int baseArrayLayer, int layerCount)
	{
		this.image = image;
		this.format = format;
		this.aspectMask = aspectMask;
		this.viewType = viewType;
		this.baseMipLevel = baseMipLevel;
		this.levelCount = levelCount;
		this.baseArrayLayer = baseArrayLayer;
		this.layerCount = layerCount;
	}

	static RawVkHeapImage from(VulkanGpuTextureView view)
	{
		VulkanGpuTexture texture = view.texture();
		GpuFormat gpuFormat = texture.getFormat();
		boolean cubemap = (texture.usage() & 16) != 0;
		return new RawVkHeapImage(
				texture.vkImage(),
				VulkanConst.toVk(gpuFormat),
				VulkanConst.formatAspectMask(gpuFormat),
				cubemap ? VK12.VK_IMAGE_VIEW_TYPE_CUBE : VK12.VK_IMAGE_VIEW_TYPE_2D,
				view.baseMipLevel(),
				view.mipLevels(),
				0,
				cubemap ? 6 : 1);
	}

	/** Allocation-free equality check against the current fields of the given view. */
	boolean matches(VulkanGpuTextureView view)
	{
		VulkanGpuTexture texture = view.texture();
		if (texture == null)
		{
			return false;
		}
		GpuFormat gpuFormat = texture.getFormat();
		boolean cubemap = (texture.usage() & 16) != 0;
		return this.image == texture.vkImage()
				&& this.format == VulkanConst.toVk(gpuFormat)
				&& this.aspectMask == VulkanConst.formatAspectMask(gpuFormat)
				&& this.viewType == (cubemap ? VK12.VK_IMAGE_VIEW_TYPE_CUBE : VK12.VK_IMAGE_VIEW_TYPE_2D)
				&& this.baseMipLevel == view.baseMipLevel()
				&& this.levelCount == view.mipLevels()
				&& this.baseArrayLayer == 0
				&& this.layerCount == (cubemap ? 6 : 1);
	}

	VkImageViewCreateInfo createInfo(MemoryStack stack)
	{
		VkImageViewCreateInfo info = VkImageViewCreateInfo.calloc(stack)
				.sType$Default()
				.image(this.image)
				.viewType(this.viewType)
				.format(this.format);
		info.subresourceRange()
				.aspectMask(this.aspectMask)
				.baseMipLevel(this.baseMipLevel)
				.levelCount(this.levelCount)
				.baseArrayLayer(this.baseArrayLayer)
				.layerCount(this.layerCount);
		return info;
	}

	@Override
	public boolean equals(Object other)
	{
		if (this == other) return true;
		if (!(other instanceof RawVkHeapImage that)) return false;
		return this.image == that.image
				&& this.format == that.format
				&& this.aspectMask == that.aspectMask
				&& this.viewType == that.viewType
				&& this.baseMipLevel == that.baseMipLevel
				&& this.levelCount == that.levelCount
				&& this.baseArrayLayer == that.baseArrayLayer
				&& this.layerCount == that.layerCount;
	}

	@Override
	public int hashCode()
	{
		return Objects.hash(this.image, this.format, this.aspectMask, this.viewType,
				this.baseMipLevel, this.levelCount, this.baseArrayLayer, this.layerCount);
	}
}
