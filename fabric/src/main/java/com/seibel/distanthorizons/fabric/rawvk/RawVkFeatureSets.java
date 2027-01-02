package com.seibel.distanthorizons.fabric.rawvk;

import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import java.util.Set;
import org.lwjgl.vulkan.VkPhysicalDeviceDescriptorHeapFeaturesEXT;
import org.lwjgl.vulkan.VkPhysicalDeviceDynamicRenderingFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.lwjgl.vulkan.VkPhysicalDeviceMaintenance5FeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceMeshShaderFeaturesEXT;
import org.lwjgl.vulkan.VkPhysicalDeviceShaderUntypedPointersFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceSubgroupSizeControlFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features;

/**
 * Raw VK 实验分支的设备能力门槛（v2026）：descriptor heap + mesh shader。
 * 未来若改为卡 VK_EXT_shader_enqueue，只需替换此 FeatureSet 的扩展/特性列表。
 */
public final class RawVkFeatureSets
{
	public static final FeatureSet REQUIRED = new FeatureSet(
			"rawvk required (descriptor heap + mesh shader)",
			Set.of(
					"VK_EXT_descriptor_heap",
					"VK_EXT_mesh_shader",
					"VK_KHR_maintenance5",
					"VK_KHR_dynamic_rendering",
					"VK_KHR_shader_untyped_pointers"),
			Set.of(
					new VulkanFeature(new VulkanPNextStruct(VkPhysicalDeviceVulkan12Features.class), "bufferDeviceAddress"),
					new VulkanFeature(new VulkanPNextStruct(VkPhysicalDeviceDynamicRenderingFeaturesKHR.class), "dynamicRendering"),
					new VulkanFeature(new VulkanPNextStruct(VkPhysicalDeviceMaintenance5FeaturesKHR.class), "maintenance5"),
					new VulkanFeature(new VulkanPNextStruct(VkPhysicalDeviceShaderUntypedPointersFeaturesKHR.class), "shaderUntypedPointers"),
					new VulkanFeature(new VulkanPNextStruct(VkPhysicalDeviceDescriptorHeapFeaturesEXT.class), "descriptorHeap"),
					new VulkanFeature(new VulkanPNextStruct(VkPhysicalDeviceMeshShaderFeaturesEXT.class), "meshShader"),
					new VulkanFeature(new VulkanPNextStruct(VkPhysicalDeviceMeshShaderFeaturesEXT.class), "taskShader")));
	
	/** Mesh shader compaction needs one exact 32-lane subgroup, so the pipeline locks the mesh stage to 32. */
	public static final FeatureSet SUBGROUP_CONTROL = new FeatureSet(
			"rawvk subgroup size control (wave32 lock)",
			Set.of("VK_EXT_subgroup_size_control"),
			Set.of(new VulkanFeature(new VulkanPNextStruct(VkPhysicalDeviceSubgroupSizeControlFeatures.class), "subgroupSizeControl")));
	
	private RawVkFeatureSets() { }
	
	/** Stage 3 GPU-driven terrain: bindless record textures (descriptor indexing) + drawIndirectCount. */
	public static final FeatureSet GPU_CULL = new FeatureSet(
			"rawvk gpu-driven culling (descriptor indexing + drawIndirectCount)",
			Set.of(),
			Set.of(
					new VulkanFeature(new VulkanPNextStruct(VkPhysicalDeviceFeatures2.class), "shaderSampledImageArrayDynamicIndexing"),
					new VulkanFeature(new VulkanPNextStruct(VkPhysicalDeviceVulkan12Features.class), "descriptorIndexing"),
					new VulkanFeature(new VulkanPNextStruct(VkPhysicalDeviceVulkan12Features.class), "shaderSampledImageArrayNonUniformIndexing"),
					new VulkanFeature(new VulkanPNextStruct(VkPhysicalDeviceVulkan12Features.class), "descriptorBindingPartiallyBound"),
					new VulkanFeature(new VulkanPNextStruct(VkPhysicalDeviceVulkan12Features.class), "drawIndirectCount")));
}
