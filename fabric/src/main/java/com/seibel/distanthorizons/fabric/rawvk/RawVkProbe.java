package com.seibel.distanthorizons.fabric.rawvk;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.seibel.distanthorizons.common.render.blaze.BlazeDhMetaRenderer;
import com.seibel.distanthorizons.common.render.blaze.wrappers.texture.BlazeTextureWrapper;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.fabric.mixins.client.MixinVulkanCommandEncoderAccessor;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTDescriptorHeap;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkAttachmentDescription;
import org.lwjgl.vulkan.VkAttachmentReference;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkClearColorValue;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFramebufferCreateInfo;
import org.lwjgl.vulkan.VkGraphicsPipelineCreateInfo;
import org.lwjgl.vulkan.VkHostAddressRangeConstEXT;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageSubresourceRange;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateFlagsInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPipelineColorBlendAttachmentState;
import org.lwjgl.vulkan.VkPipelineColorBlendStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineCreateFlags2CreateInfo;
import org.lwjgl.vulkan.VkPipelineDepthStencilStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDynamicStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineInputAssemblyStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineMultisampleStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRasterizationStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPipelineVertexInputStateCreateInfo;
import org.lwjgl.vulkan.VkPushDataInfoEXT;
import org.lwjgl.vulkan.VkPipelineViewportStateCreateInfo;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkRenderPassBeginInfo;
import org.lwjgl.vulkan.VkRenderPassCreateInfo;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkSubpassDependency;
import org.lwjgl.vulkan.VkSubpassDescription;
import org.lwjgl.vulkan.VkViewport;

/**
 * Raw VK 最小探针（MC 26.4.1 + RenderPearl Vulkan 后端）。
 * 在 DH 自己的颜色纹理上画一个半透明全屏三角形，验证：
 * VulkanDevice 捕获、FeatureSet 注入、当前 VkCommandBuffer 访问、RenderPearl 纹理 VkImageView 互操作。
 */
public final class RawVkProbe
{
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	
	private static final boolean ENABLED = "true".equals(System.getProperty("rawvk.probe", "false"));
	private static final int VERTEX_STAGE = 0x00000001;
	private static final int FRAGMENT_STAGE = 0x00000010;
	private static final String PROBE_SPV = "/assets/rawvk/shaders/rawvk/probe.spv";
	
	private static boolean failed = false;
	private static boolean announced = false;
	private static long pipeline = 0L;
	private static long pipelineLayout = 0L;
	private static long renderPass = 0L;
	private static long framebuffer = 0L;
	private static int currentFormat = 0;
	private static int currentDepthFormat = 0;
	private static long currentColorView = 0L;
	private static long currentDepthView = 0L;
	private static int currentWidth = 0;
	private static int currentHeight = 0;

	// Phase 0 spike: descriptor-heap probe resources (resource heap + sampler heap).
	private static DescriptorHeap resourceHeap = null;
	private static DescriptorHeap samplerHeap = null;
	private static long probeImage = 0L;
	private static long probeImageMemory = 0L;
	private static long probeBuffer = 0L;
	private static long probeBufferMemory = 0L;
	private static int probeTexIndex = -1;
	private static int probeSampIndex = -1;
	private static int probeBufIndex = -1;
	private static boolean probeImageCleared = false;
	
	
	private RawVkProbe() { }
	
	
	public static void render()
	{
		if (!ENABLED || failed)
		{
			return;
		}
		
		try
		{
			VulkanDevice device = RawVkRuntime.device();
			if (device == null)
			{
				return;
			}
			
			BlazeTextureWrapper colorWrapper = BlazeDhMetaRenderer.INSTANCE.dhColorTextureWrapper;
			if (colorWrapper == null || colorWrapper.isEmpty())
			{
				return;
			}
			BlazeTextureWrapper depthWrapper = BlazeDhMetaRenderer.INSTANCE.dhDepthTextureWrapper;
			if (depthWrapper == null || depthWrapper.isEmpty())
			{
				return;
			}
			GpuTextureView textureView = colorWrapper.getTextureView();
			if (!(textureView instanceof VulkanGpuTextureView colorView))
			{
				return;
			}
			GpuTextureView depthTextureView = depthWrapper.getTextureView();
			if (!(depthTextureView instanceof VulkanGpuTextureView depthView))
			{
				return;
			}
			VulkanGpuTexture colorTexture = colorView.texture();
			if (colorTexture == null || colorTexture.isClosed())
			{
				return;
			}
			VulkanGpuTexture depthTexture = depthView.texture();
			if (depthTexture == null || depthTexture.isClosed())
			{
				return;
			}
			int width = colorWrapper.getWidth();
			int height = colorWrapper.getHeight();
			if (width <= 0 || height <= 0)
			{
				return;
			}
			
			Object encoder = device.createCommandEncoder();
			VkCommandBuffer commandBuffer = ((MixinVulkanCommandEncoderAccessor) encoder).rawvk$currentCommandBuffer();
			if (commandBuffer == null)
			{
				return;
			}
			
			VkDevice vk = device.vkDevice();
			ensureHeapResources(vk);
			int colorFormat = VulkanConst.toVk(colorTexture.getFormat());
			int depthFormat = VulkanConst.toVk(depthTexture.getFormat());
			ensure(vk, colorFormat, colorView.vkImageView(), depthFormat, depthView.vkImageView(), width, height);
			record(commandBuffer, width, height);
			
			if (!announced)
			{
				announced = true;
				LOGGER.info("[rawvk] probe pass active: " + width + "x" + height + " format=" + colorFormat + " depthFormat=" + depthFormat);
			}
		}
		catch (Throwable t)
		{
			failed = true;
			LOGGER.error("[rawvk] probe pass disabled after failure", t);
		}
	}
	
	private static void ensure(VkDevice vk, int colorFormat, long colorView, int depthFormat, long depthView, int width, int height)
	{
		if (pipeline == 0L || currentFormat != colorFormat || currentDepthFormat != depthFormat)
		{
			VK12.vkDeviceWaitIdle(vk);
			destroySceneObjects(vk);
			createRenderPass(vk, colorFormat, depthFormat);
			createPipeline(vk);
			currentFormat = colorFormat;
			currentDepthFormat = depthFormat;
			currentColorView = 0L;
			currentDepthView = 0L;
		}
		
		if (framebuffer == 0L
				|| currentColorView != colorView
				|| currentDepthView != depthView
				|| currentWidth != width
				|| currentHeight != height)
		{
			if (framebuffer != 0L)
			{
				VK12.vkDeviceWaitIdle(vk);
				VK12.vkDestroyFramebuffer(vk, framebuffer, null);
				framebuffer = 0L;
			}
			createFramebuffer(vk, colorView, depthView, width, height);
			currentColorView = colorView;
			currentDepthView = depthView;
			currentWidth = width;
			currentHeight = height;
		}
	}
	
	private static void ensureHeapResources(VkDevice vk)
	{
		if (resourceHeap != null)
		{
			return;
		}
		VkPhysicalDevice physicalDevice = RawVkRuntime.physicalDevice();
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			DescriptorHeap res = DescriptorHeap.createResource(vk, physicalDevice, 4, 8, 8);
			DescriptorHeap samp = DescriptorHeap.createSampler(vk, physicalDevice, 4);
			try
			{
				VkImageCreateInfo imageInfo = VkImageCreateInfo.calloc(stack)
						.sType$Default()
						.imageType(VK12.VK_IMAGE_TYPE_2D)
						.format(VK12.VK_FORMAT_R8G8B8A8_UNORM);
				imageInfo.extent().width(4).height(4).depth(1);
				imageInfo.mipLevels(1).arrayLayers(1).samples(VK12.VK_SAMPLE_COUNT_1_BIT)
						.tiling(VK12.VK_IMAGE_TILING_OPTIMAL)
						.usage(VK12.VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK12.VK_IMAGE_USAGE_SAMPLED_BIT)
						.sharingMode(VK12.VK_SHARING_MODE_EXCLUSIVE)
						.initialLayout(VK12.VK_IMAGE_LAYOUT_UNDEFINED);
				var imageHandle = stack.callocLong(1);
				check(VK12.vkCreateImage(vk, imageInfo, null, imageHandle), "vkCreateImage(probe)");
				probeImage = imageHandle.get(0);
				VkMemoryRequirements req = VkMemoryRequirements.calloc(stack);
				VK12.vkGetImageMemoryRequirements(vk, probeImage, req);
				VkPhysicalDeviceMemoryProperties props = VkPhysicalDeviceMemoryProperties.calloc(stack);
				VK12.vkGetPhysicalDeviceMemoryProperties(physicalDevice, props);
				int memType = findMemoryType(props, req.memoryTypeBits(), VK12.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
				VkMemoryAllocateInfo alloc = VkMemoryAllocateInfo.calloc(stack).sType$Default()
						.allocationSize(req.size()).memoryTypeIndex(memType);
				var memHandle = stack.callocLong(1);
				check(VK12.vkAllocateMemory(vk, alloc, null, memHandle), "vkAllocateMemory(probe image)");
				probeImageMemory = memHandle.get(0);
				check(VK12.vkBindImageMemory(vk, probeImage, probeImageMemory, 0L), "vkBindImageMemory(probe)");

				VkImageViewCreateInfo viewInfo = VkImageViewCreateInfo.calloc(stack)
						.sType$Default().image(probeImage).viewType(VK12.VK_IMAGE_VIEW_TYPE_2D)
						.format(VK12.VK_FORMAT_R8G8B8A8_UNORM);
				viewInfo.subresourceRange().aspectMask(VK12.VK_IMAGE_ASPECT_COLOR_BIT)
						.baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
				probeTexIndex = res.createSampledImage(vk, viewInfo, VK12.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);

				VkSamplerCreateInfo samplerInfo = VkSamplerCreateInfo.calloc(stack)
						.sType$Default()
						.magFilter(VK12.VK_FILTER_NEAREST).minFilter(VK12.VK_FILTER_NEAREST)
						.mipmapMode(VK12.VK_SAMPLER_MIPMAP_MODE_NEAREST)
						.addressModeU(VK12.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
						.addressModeV(VK12.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
						.addressModeW(VK12.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
						.mipLodBias(0.0f).anisotropyEnable(false).maxAnisotropy(1.0f)
						.compareEnable(false).minLod(0.0f).maxLod(0.0f)
						.borderColor(VK12.VK_BORDER_COLOR_INT_OPAQUE_BLACK)
						.unnormalizedCoordinates(false);
				probeSampIndex = samp.createSampler(vk, samplerInfo);

				VkBufferCreateInfo bufferInfo = VkBufferCreateInfo.calloc(stack).sType$Default()
						.size(256L).usage(VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT)
						.sharingMode(VK12.VK_SHARING_MODE_EXCLUSIVE);
				var bufferHandle = stack.callocLong(1);
				check(VK12.vkCreateBuffer(vk, bufferInfo, null, bufferHandle), "vkCreateBuffer(probe ssbo)");
				probeBuffer = bufferHandle.get(0);
				VkMemoryRequirements breq = VkMemoryRequirements.calloc(stack);
				VK12.vkGetBufferMemoryRequirements(vk, probeBuffer, breq);
				int bmemType = findMemoryType(props, breq.memoryTypeBits(),
						VK12.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK12.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
				VkMemoryAllocateInfo balloc = VkMemoryAllocateInfo.calloc(stack).sType$Default()
						.allocationSize(breq.size()).memoryTypeIndex(bmemType);
				balloc.pNext(VkMemoryAllocateFlagsInfo.calloc(stack).sType$Default().flags(0x2));
				var bmemHandle = stack.callocLong(1);
				check(VK12.vkAllocateMemory(vk, balloc, null, bmemHandle), "vkAllocateMemory(probe ssbo)");
				probeBufferMemory = bmemHandle.get(0);
				check(VK12.vkBindBufferMemory(vk, probeBuffer, probeBufferMemory, 0L), "vkBindBufferMemory(probe ssbo)");
				var mapped = stack.callocPointer(1);
				check(VK12.vkMapMemory(vk, probeBufferMemory, 0L, 256L, 0, mapped), "vkMapMemory(probe ssbo)");
				long ptr = mapped.get(0);
				MemoryUtil.memPutFloat(ptr, 1.0f);
				MemoryUtil.memPutFloat(ptr + 4L, 1.0f);
				MemoryUtil.memPutFloat(ptr + 8L, 0.5f);
				MemoryUtil.memPutFloat(ptr + 12L, 1.0f);
				VK12.vkUnmapMemory(vk, probeBufferMemory);

				var addrInfo = org.lwjgl.vulkan.VkBufferDeviceAddressInfo.calloc(stack).sType$Default().buffer(probeBuffer);
				long address = VK12.vkGetBufferDeviceAddress(vk, addrInfo);
				probeBufIndex = res.createStorageBuffer(vk, address, 256L);

				resourceHeap = res;
				samplerHeap = samp;
				probeImageCleared = false;
				LOGGER.info("[rawvk] probe descriptor heaps ready: tex=" + probeTexIndex + " samp=" + probeSampIndex + " buf=" + probeBufIndex);
			}
			catch (Throwable t)
			{
				try { res.destroy(vk); } catch (Throwable ignored) { }
				try { samp.destroy(vk); } catch (Throwable ignored) { }
				destroyProbeHeapResources(vk);
				throw t;
			}
		}
	}

	private static void ensureProbeImageInitialized(VkCommandBuffer commandBuffer)
	{
		if (probeImageCleared)
		{
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkImageMemoryBarrier.Buffer barriers = VkImageMemoryBarrier.calloc(1, stack);
			barriers.get(0).sType$Default()
					.srcAccessMask(0)
					.dstAccessMask(VK12.VK_ACCESS_TRANSFER_WRITE_BIT)
					.oldLayout(VK12.VK_IMAGE_LAYOUT_UNDEFINED)
					.newLayout(VK12.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
					.image(probeImage)
					.srcQueueFamilyIndex(VK12.VK_QUEUE_FAMILY_IGNORED)
					.dstQueueFamilyIndex(VK12.VK_QUEUE_FAMILY_IGNORED);
			barriers.get(0).subresourceRange().aspectMask(VK12.VK_IMAGE_ASPECT_COLOR_BIT)
					.baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
			VK12.vkCmdPipelineBarrier(commandBuffer, VK12.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
					VK12.VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, barriers);

			VkClearColorValue color = VkClearColorValue.calloc(stack);
			color.float32(0, 1.0f);
			color.float32(1, 0.5f);
			color.float32(2, 0.0f);
			color.float32(3, 1.0f);
			VkImageSubresourceRange range = VkImageSubresourceRange.calloc(stack)
					.aspectMask(VK12.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1)
					.baseArrayLayer(0).layerCount(1);
			VK12.vkCmdClearColorImage(commandBuffer, probeImage, VK12.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, color, range);

			barriers.get(0).srcAccessMask(VK12.VK_ACCESS_TRANSFER_WRITE_BIT)
					.dstAccessMask(VK12.VK_ACCESS_SHADER_READ_BIT)
					.oldLayout(VK12.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
					.newLayout(VK12.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
			VK12.vkCmdPipelineBarrier(commandBuffer, VK12.VK_PIPELINE_STAGE_TRANSFER_BIT,
					VK12.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, 0, null, null, barriers);
			probeImageCleared = true;
		}
	}

	private static void destroyProbeHeapResources(VkDevice vk)
	{
		if (vk != null)
		{
			if (probeBuffer != 0L)
			{
				try { VK12.vkDestroyBuffer(vk, probeBuffer, null); } catch (Throwable ignored) { }
				probeBuffer = 0L;
			}
			if (probeBufferMemory != 0L)
			{
				try { VK12.vkFreeMemory(vk, probeBufferMemory, null); } catch (Throwable ignored) { }
				probeBufferMemory = 0L;
			}
			if (probeImage != 0L)
			{
				try { VK12.vkDestroyImage(vk, probeImage, null); } catch (Throwable ignored) { }
				probeImage = 0L;
			}
			if (probeImageMemory != 0L)
			{
				try { VK12.vkFreeMemory(vk, probeImageMemory, null); } catch (Throwable ignored) { }
				probeImageMemory = 0L;
			}
		}
		probeTexIndex = -1;
		probeSampIndex = -1;
		probeBufIndex = -1;
		probeImageCleared = false;
	}

	private static int findMemoryType(VkPhysicalDeviceMemoryProperties properties, int typeBits, int required)
	{
		for (int i = 0; i < properties.memoryTypeCount(); i++)
		{
			if ((typeBits & (1 << i)) != 0 && (properties.memoryTypes(i).propertyFlags() & required) == required)
			{
				return i;
			}
		}
		throw new IllegalStateException("no memory type for flags 0x" + Integer.toHexString(required));
	}

	private static void createRenderPass(VkDevice vk, int colorFormat, int depthFormat)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkAttachmentDescription.Buffer attachments = VkAttachmentDescription.calloc(2, stack);
			attachments.get(0)
					.format(colorFormat)
					.samples(VK12.VK_SAMPLE_COUNT_1_BIT)
					.loadOp(VK12.VK_ATTACHMENT_LOAD_OP_LOAD)
					.storeOp(VK12.VK_ATTACHMENT_STORE_OP_STORE)
					.stencilLoadOp(VK12.VK_ATTACHMENT_LOAD_OP_DONT_CARE)
					.stencilStoreOp(VK12.VK_ATTACHMENT_STORE_OP_DONT_CARE)
					.initialLayout(VK12.VK_IMAGE_LAYOUT_GENERAL)
					.finalLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
			attachments.get(1)
					.format(depthFormat)
					.samples(VK12.VK_SAMPLE_COUNT_1_BIT)
					.loadOp(VK12.VK_ATTACHMENT_LOAD_OP_LOAD)
					.storeOp(VK12.VK_ATTACHMENT_STORE_OP_STORE)
					.stencilLoadOp(VK12.VK_ATTACHMENT_LOAD_OP_DONT_CARE)
					.stencilStoreOp(VK12.VK_ATTACHMENT_STORE_OP_DONT_CARE)
					.initialLayout(VK12.VK_IMAGE_LAYOUT_GENERAL)
					.finalLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
			
			VkAttachmentReference.Buffer colorRef = VkAttachmentReference.calloc(1, stack);
			colorRef.get(0).attachment(0).layout(VK12.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
			VkAttachmentReference.Buffer depthRef = VkAttachmentReference.calloc(1, stack);
			depthRef.get(0).attachment(1).layout(VK12.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
			
			VkSubpassDescription.Buffer subpass = VkSubpassDescription.calloc(1, stack);
			subpass.get(0)
					.pipelineBindPoint(VK12.VK_PIPELINE_BIND_POINT_GRAPHICS)
					.colorAttachmentCount(1)
					.pColorAttachments(colorRef)
					.pDepthStencilAttachment(depthRef.get(0));
			
			VkSubpassDependency.Buffer dependency = VkSubpassDependency.calloc(1, stack);
			dependency.get(0)
					.srcSubpass(VK12.VK_SUBPASS_EXTERNAL)
					.dstSubpass(0)
					.srcStageMask(VK12.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK12.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT)
					.dstStageMask(VK12.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK12.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK12.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT)
					.srcAccessMask(VK12.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK12.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT)
					.dstAccessMask(VK12.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK12.VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK12.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT | VK12.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT);
			
			VkRenderPassCreateInfo info = VkRenderPassCreateInfo.calloc(stack)
					.sType$Default()
					.pAttachments(attachments)
					.pSubpasses(subpass)
					.pDependencies(dependency);
			var handle = stack.callocLong(1);
			check(VK12.vkCreateRenderPass(vk, info, null, handle), "vkCreateRenderPass");
			renderPass = handle.get(0);
		}
	}
	
	private static void createFramebuffer(VkDevice vk, long colorView, long depthView, int width, int height)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkFramebufferCreateInfo info = VkFramebufferCreateInfo.calloc(stack)
					.sType$Default()
					.renderPass(renderPass)
					.attachmentCount(2)
					.pAttachments(stack.longs(colorView, depthView))
					.width(width)
					.height(height)
					.layers(1);
			var handle = stack.callocLong(1);
			check(VK12.vkCreateFramebuffer(vk, info, null, handle), "vkCreateFramebuffer");
			framebuffer = handle.get(0);
		}
	}
	
	private static void createPipeline(VkDevice vk)
	{
		ByteBuffer spv = readSpv();
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkPipelineCreateFlags2CreateInfo flags2 = VkPipelineCreateFlags2CreateInfo.calloc(stack)
					.sType$Default()
					.flags(EXTDescriptorHeap.VK_PIPELINE_CREATE_2_DESCRIPTOR_HEAP_BIT_EXT);
			// Descriptor-heap pipelines must have VK_NULL_HANDLE layout; per-draw data uses vkCmdPushDataEXT.
			pipelineLayout = 0L;
			
			var moduleInfo = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spv);
			var moduleHandle = stack.callocLong(1);
			check(VK12.vkCreateShaderModule(vk, moduleInfo, null, moduleHandle), "vkCreateShaderModule");
			long module = moduleHandle.get(0);
			
			VkPipelineShaderStageCreateInfo.Buffer stages = VkPipelineShaderStageCreateInfo.calloc(2, stack);
			stages.get(0).sType$Default().stage(VERTEX_STAGE).module(module).pName(stack.UTF8("vertMain"));
			stages.get(1).sType$Default().stage(FRAGMENT_STAGE).module(module).pName(stack.UTF8("fragMain"));
			
			var vertexInput = VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default();
			var inputAssembly = VkPipelineInputAssemblyStateCreateInfo.calloc(stack)
					.sType$Default()
					.topology(VK12.VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST);
			var viewportState = VkPipelineViewportStateCreateInfo.calloc(stack)
					.sType$Default()
					.viewportCount(1)
					.scissorCount(1);
			var raster = VkPipelineRasterizationStateCreateInfo.calloc(stack)
					.sType$Default()
					.polygonMode(VK12.VK_POLYGON_MODE_FILL)
					.cullMode(VK12.VK_CULL_MODE_NONE)
					.frontFace(VK12.VK_FRONT_FACE_COUNTER_CLOCKWISE)
					.lineWidth(1.0f);
			var multisample = VkPipelineMultisampleStateCreateInfo.calloc(stack)
					.sType$Default()
					.rasterizationSamples(VK12.VK_SAMPLE_COUNT_1_BIT);
			var depthStencil = VkPipelineDepthStencilStateCreateInfo.calloc(stack)
					.sType$Default()
					.depthTestEnable(true)
					.depthWriteEnable(true)
					.depthCompareOp(VK12.VK_COMPARE_OP_ALWAYS)
					.stencilTestEnable(false);
			VkPipelineColorBlendAttachmentState.Buffer blend = VkPipelineColorBlendAttachmentState.calloc(1, stack);
			blend.get(0)
					.blendEnable(false)
					.colorWriteMask(0xF);
			var colorBlend = VkPipelineColorBlendStateCreateInfo.calloc(stack)
					.sType$Default()
					.attachmentCount(1)
					.pAttachments(blend);
			var dynamicStates = stack.ints(VK12.VK_DYNAMIC_STATE_VIEWPORT, VK12.VK_DYNAMIC_STATE_SCISSOR);
			var dynamicState = VkPipelineDynamicStateCreateInfo.calloc(stack)
					.sType$Default()
					.pDynamicStates(dynamicStates);
			
			VkGraphicsPipelineCreateInfo.Buffer pipelineInfo = VkGraphicsPipelineCreateInfo.calloc(1, stack);
			pipelineInfo.get(0)
					.sType$Default()
					.pNext(flags2.address())
					.pStages(stages)
					.pVertexInputState(vertexInput)
					.pInputAssemblyState(inputAssembly)
					.pViewportState(viewportState)
					.pRasterizationState(raster)
					.pMultisampleState(multisample)
					.pDepthStencilState(depthStencil)
					.pColorBlendState(colorBlend)
					.pDynamicState(dynamicState)
					.layout(pipelineLayout)
					.renderPass(renderPass)
					.subpass(0);
			var pipelineHandle = stack.callocLong(1);
			check(VK12.vkCreateGraphicsPipelines(vk, VK12.VK_NULL_HANDLE, pipelineInfo, null, pipelineHandle), "vkCreateGraphicsPipelines");
			pipeline = pipelineHandle.get(0);
			VK12.vkDestroyShaderModule(vk, module, null);
		}
		finally
		{
			MemoryUtil.memFree(spv);
		}
	}
	
	private static void record(VkCommandBuffer commandBuffer, int width, int height)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			ensureProbeImageInitialized(commandBuffer);
			resourceHeap.flushUploads(commandBuffer);
			samplerHeap.flushUploads(commandBuffer);
			resourceHeap.bindResource(commandBuffer, stack);
			samplerHeap.bindSampler(commandBuffer, stack);
			var begin = VkRenderPassBeginInfo.calloc(stack)
					.sType$Default()
					.renderPass(renderPass)
					.framebuffer(framebuffer)
					.clearValueCount(0);
			begin.renderArea().offset().set(0, 0);
			begin.renderArea().extent().set(width, height);
			VK12.vkCmdBeginRenderPass(commandBuffer, begin, VK12.VK_SUBPASS_CONTENTS_INLINE);
			
			var viewport = VkViewport.calloc(1, stack);
			viewport.get(0).x(0.0f).y(0.0f).width(width).height(height).minDepth(0.0f).maxDepth(1.0f);
			VK12.vkCmdSetViewport(commandBuffer, 0, viewport);
			var scissor = VkRect2D.calloc(1, stack);
			scissor.get(0).offset().set(0, 0);
			scissor.get(0).extent().set(width, height);
			VK12.vkCmdSetScissor(commandBuffer, 0, scissor);
			
			VK12.vkCmdBindPipeline(commandBuffer, VK12.VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
			ByteBuffer push = stack.malloc(24).order(ByteOrder.nativeOrder());
			push.putInt(probeTexIndex).putInt(0);
			push.putInt(probeSampIndex).putInt(0);
			push.putInt(probeBufIndex).putInt(0);
			push.flip();
			VkPushDataInfoEXT pushInfo = VkPushDataInfoEXT.calloc(stack).sType$Default().offset(0);
			pushInfo.data().address$(push);
			VkHostAddressRangeConstEXT.nsize(pushInfo.data().address(), 24L);
			EXTDescriptorHeap.vkCmdPushDataEXT(commandBuffer, pushInfo);
			VK12.vkCmdDraw(commandBuffer, 3, 1, 0, 0);
			VK12.vkCmdEndRenderPass(commandBuffer);
		}
	}
	
	private static ByteBuffer readSpv()
	{
		try (InputStream in = RawVkProbe.class.getResourceAsStream(PROBE_SPV))
		{
			if (in == null)
			{
				throw new IllegalStateException("missing Slang SPIR-V resource: " + PROBE_SPV);
			}
			byte[] bytes = in.readAllBytes();
			ByteBuffer buffer = MemoryUtil.memAlloc(bytes.length);
			buffer.put(bytes).flip();
			return buffer;
		}
		catch (IOException e)
		{
			throw new IllegalStateException("failed to read Slang SPIR-V resource: " + PROBE_SPV, e);
		}
	}
	
	private static void destroySceneObjects(VkDevice vk)
	{
		if (framebuffer != 0L)
		{
			VK12.vkDestroyFramebuffer(vk, framebuffer, null);
			framebuffer = 0L;
		}
		if (pipeline != 0L)
		{
			VK12.vkDestroyPipeline(vk, pipeline, null);
			pipeline = 0L;
		}
		if (pipelineLayout != 0L)
		{
			VK12.vkDestroyPipelineLayout(vk, pipelineLayout, null);
			pipelineLayout = 0L;
		}
		if (renderPass != 0L)
		{
			VK12.vkDestroyRenderPass(vk, renderPass, null);
			renderPass = 0L;
		}
		currentFormat = 0;
		currentDepthFormat = 0;
		currentColorView = 0L;
		currentDepthView = 0L;
		currentWidth = 0;
		currentHeight = 0;
	}
	
	public static void release()
	{
		VulkanDevice device = RawVkRuntime.device();
		if (device != null)
		{
			try
			{
				VK12.vkDeviceWaitIdle(device.vkDevice());
				destroySceneObjects(device.vkDevice());
			}
			catch (Throwable ignored)
			{
				// device may already be partially torn down
			}
			try
			{
				VkDevice vk = device.vkDevice();
				if (resourceHeap != null) { resourceHeap.destroy(vk); resourceHeap = null; }
				if (samplerHeap != null) { samplerHeap.destroy(vk); samplerHeap = null; }
				destroyProbeHeapResources(vk);
			}
			catch (Throwable ignored)
			{
				resourceHeap = null;
				samplerHeap = null;
			}
		}
		failed = false;
		announced = false;
	}
	
	private static void check(int result, String what)
	{
		if (result != VK12.VK_SUCCESS)
		{
			throw new IllegalStateException(what + " failed: " + result);
		}
	}
}
