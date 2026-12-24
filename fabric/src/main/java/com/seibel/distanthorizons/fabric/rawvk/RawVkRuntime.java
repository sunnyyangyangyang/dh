package com.seibel.distanthorizons.fabric.rawvk;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.jspecify.annotations.Nullable;

/** 进程内单设备的持有者:由 mixin 在设备创建时写入。 */
public final class RawVkRuntime
{
	private static volatile @Nullable VulkanDevice device;
	private static volatile @Nullable VkPhysicalDevice physicalDevice;
	
	private RawVkRuntime() { }
	
	public static void setDevice(@Nullable VulkanDevice vkDevice) { device = vkDevice; }
	
	public static @Nullable VulkanDevice device() { return device; }
	
	public static void setPhysicalDevice(@Nullable VkPhysicalDevice vkPhysicalDevice) { physicalDevice = vkPhysicalDevice; }
	
	public static @Nullable VkPhysicalDevice physicalDevice() { return physicalDevice; }
}
