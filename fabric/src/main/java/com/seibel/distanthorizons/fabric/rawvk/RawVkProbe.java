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
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkAttachmentDescription;
import org.lwjgl.vulkan.VkAttachmentReference;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFramebufferCreateInfo;
import org.lwjgl.vulkan.VkGraphicsPipelineCreateInfo;
import org.lwjgl.vulkan.VkPipelineColorBlendAttachmentState;
import org.lwjgl.vulkan.VkPipelineColorBlendStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDepthStencilStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDynamicStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineInputAssemblyStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineMultisampleStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRasterizationStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPipelineVertexInputStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineViewportStateCreateInfo;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkRenderPassBeginInfo;
import org.lwjgl.vulkan.VkRenderPassCreateInfo;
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
	private static final String PROBE_SPV = "/assets/distanthorizons/shaders/rawvk/probe.spv";
	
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
			var layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default();
			var layoutHandle = stack.callocLong(1);
			check(VK12.vkCreatePipelineLayout(vk, layoutInfo, null, layoutHandle), "vkCreatePipelineLayout");
			pipelineLayout = layoutHandle.get(0);
			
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
				destroySceneObjects(device.vkDevice());
			}
			catch (Throwable ignored)
			{
				// device may already be partially torn down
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
