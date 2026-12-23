package com.seibel.distanthorizons.fabric.rawvk;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiTerrainRenderPass;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.IDhApiTerrainRenderer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiTerrainBufferContainer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiVertexBufferWrapper;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiBeforeBufferRenderEvent;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiBeforeRenderPassEvent;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import com.seibel.distanthorizons.api.objects.math.DhApiVec3i;
import com.seibel.distanthorizons.api.objects.util.IDhApiReadOnlyList;
import com.seibel.distanthorizons.common.render.blaze.BlazeDhMetaRenderer;
import com.seibel.distanthorizons.common.render.blaze.wrappers.buffer.BlazeModelQuadTable;
import com.seibel.distanthorizons.common.render.blaze.wrappers.buffer.BlazeVertexBufferWrapper;
import com.seibel.distanthorizons.common.render.blaze.wrappers.texture.BlazeBlockTextureAtlas;
import com.seibel.distanthorizons.common.render.blaze.wrappers.texture.BlazeTextureViewWrapper;
import com.seibel.distanthorizons.common.render.blaze.wrappers.texture.BlazeTextureWrapper;
import com.seibel.distanthorizons.common.render.blaze.wrappers.uniform.BlazeLodUniformBufferWrapper;
import com.seibel.distanthorizons.common.render.blaze.wrappers.uniform.BlazeUniformBufferWrapper;
import com.seibel.distanthorizons.common.wrappers.misc.LightMapWrapper;
import com.seibel.distanthorizons.core.config.Config;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.core.render.DhApiRenderProxy;
import com.seibel.distanthorizons.core.render.RenderParam;
import com.seibel.distanthorizons.core.util.RenderUtil;
import com.seibel.distanthorizons.core.util.math.DhVec3d;
import com.seibel.distanthorizons.core.util.math.DhVec3f;
import com.seibel.distanthorizons.core.wrapperInterfaces.minecraft.IProfilerWrapper;
import com.seibel.distanthorizons.coreapi.DependencyInjection.ApiEventInjector;
import com.seibel.distanthorizons.fabric.mixins.client.MixinVulkanCommandEncoderAccessor;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkAttachmentDescription;
import org.lwjgl.vulkan.VkAttachmentReference;
import org.lwjgl.vulkan.VkBufferViewCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFramebufferCreateInfo;
import org.lwjgl.vulkan.VkGraphicsPipelineCreateInfo;
import org.lwjgl.vulkan.VkMemoryBarrier2;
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
import org.lwjgl.vulkan.VkSubpassDescription;
import org.lwjgl.vulkan.VkViewport;

/**
 * Raw Vulkan implementation of DH's terrain renderer using Slang shaders.
 * Replaces BlazeDhTerrainRenderer's terrain passes (opaque / without-SSAO / transparent)
 * while keeping DH's render target, uniforms, vertex/index data and API events untouched.
 */
public final class RawVkDhTerrainRenderer implements IDhApiTerrainRenderer
{
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	public static final RawVkDhTerrainRenderer INSTANCE = new RawVkDhTerrainRenderer();

	private static final String TERRAIN_SPV = "/assets/distanthorizons/shaders/rawvk/terrain.spv";
	private static final boolean ENABLED = !"false".equals(System.getProperty("rawvk.terrain", "true"));
	private static final int VERTEX_STAGE = 0x00000001;
	private static final int FRAGMENT_STAGE = 0x00000010;

	private static final DhVec3f MODEL_POS = new DhVec3f();
	private static final DhApiBeforeBufferRenderEvent.EventParam BEFORE_BUFFER_RENDER_EVENT_PARAM = new DhApiBeforeBufferRenderEvent.EventParam();

	private BlazeUniformBufferWrapper fragUniformBufferWrapper;
	private BlazeUniformBufferWrapper vertSharedUniformBufferWrapper;

	/** used for TAA jitter, the 8 represents how many jitter points are available */
	private int frameIndexMod8 = 0;
	private int frameCounter = 0;

	private boolean initialised = false;
	private boolean failed = false;
	private VulkanDevice deviceRef = null;
	private RawVkDescriptorRing descriptorRing = null;

	private long pipelineLayout = 0L;
	private long renderPass = 0L;
	private long opaquePipeline = 0L;
	private long transparentPipeline = 0L;
	private int colorFormat = 0;
	private int depthFormat = 0;

	private long framebuffer = 0L;
	private long currentColorView = 0L;
	private long currentDepthView = 0L;
	private int currentWidth = 0;
	private int currentHeight = 0;

	private long modelTableView = 0L;
	private long modelTableBuffer = 0L;

	private RawVkDhTerrainRenderer() { }

	public boolean isUsable()
	{
		return ENABLED && !this.failed && RawVkRuntime.device() != null;
	}

	private void tryInit(VulkanDevice device)
	{
		if (this.initialised && this.deviceRef == device)
		{
			return;
		}
		VkDevice vk = device.vkDevice();
		this.deviceRef = device;
		this.descriptorRing = new RawVkDescriptorRing(vk);
		this.fragUniformBufferWrapper = new BlazeUniformBufferWrapper("fragUniformBlock");
		this.vertSharedUniformBufferWrapper = new BlazeUniformBufferWrapper("vertSharedUniformBlock");
		this.createPipelineLayout(vk);
		this.initialised = true;
		LOGGER.info("[rawvk] raw terrain renderer active (Slang + raw Vulkan)");
	}

	private void createPipelineLayout(VkDevice vk)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkPipelineLayoutCreateInfo info = VkPipelineLayoutCreateInfo.calloc(stack)
					.sType$Default()
					.pSetLayouts(stack.longs(this.descriptorRing.setLayout));
			var handle = stack.callocLong(1);
			check(VK12.vkCreatePipelineLayout(vk, info, null, handle), "vkCreatePipelineLayout");
			this.pipelineLayout = handle.get(0);
		}
	}

	private void ensureTargets(VkDevice vk, int newColorFormat, int newDepthFormat, long colorView, long depthView, int width, int height)
	{
		if (this.renderPass == 0L || this.colorFormat != newColorFormat || this.depthFormat != newDepthFormat)
		{
			this.destroyPipelinesAndPass(vk);
			this.colorFormat = newColorFormat;
			this.depthFormat = newDepthFormat;
			this.createRenderPass(vk);
			this.createPipelines(vk);
			this.currentColorView = 0L;
			this.currentDepthView = 0L;
		}

		if (this.framebuffer == 0L
				|| this.currentColorView != colorView
				|| this.currentDepthView != depthView
				|| this.currentWidth != width
				|| this.currentHeight != height)
		{
			if (this.framebuffer != 0L)
			{
				VK12.vkDestroyFramebuffer(vk, this.framebuffer, null);
				this.framebuffer = 0L;
			}
			this.createFramebuffer(vk, colorView, depthView, width, height);
			this.currentColorView = colorView;
			this.currentDepthView = depthView;
			this.currentWidth = width;
			this.currentHeight = height;
		}
	}

	private void createRenderPass(VkDevice vk)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkAttachmentDescription.Buffer attachments = VkAttachmentDescription.calloc(2, stack);
			attachments.get(0)
					.format(this.colorFormat)
					.samples(VK12.VK_SAMPLE_COUNT_1_BIT)
					.loadOp(VK12.VK_ATTACHMENT_LOAD_OP_LOAD)
					.storeOp(VK12.VK_ATTACHMENT_STORE_OP_STORE)
					.stencilLoadOp(VK12.VK_ATTACHMENT_LOAD_OP_DONT_CARE)
					.stencilStoreOp(VK12.VK_ATTACHMENT_STORE_OP_DONT_CARE)
					.initialLayout(VK12.VK_IMAGE_LAYOUT_GENERAL)
					.finalLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
			attachments.get(1)
					.format(this.depthFormat)
					.samples(VK12.VK_SAMPLE_COUNT_1_BIT)
					.loadOp(VK12.VK_ATTACHMENT_LOAD_OP_LOAD)
					.storeOp(VK12.VK_ATTACHMENT_STORE_OP_STORE)
					.stencilLoadOp(VK12.VK_ATTACHMENT_LOAD_OP_DONT_CARE)
					.stencilStoreOp(VK12.VK_ATTACHMENT_STORE_OP_DONT_CARE)
					.initialLayout(VK12.VK_IMAGE_LAYOUT_GENERAL)
					.finalLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);

			VkAttachmentReference.Buffer colorRef = VkAttachmentReference.calloc(1, stack);
			colorRef.get(0).attachment(0).layout(VK12.VK_IMAGE_LAYOUT_GENERAL);
			VkAttachmentReference.Buffer depthRef = VkAttachmentReference.calloc(1, stack);
			depthRef.get(0).attachment(1).layout(VK12.VK_IMAGE_LAYOUT_GENERAL);

			VkSubpassDescription.Buffer subpass = VkSubpassDescription.calloc(1, stack);
			subpass.get(0)
					.pipelineBindPoint(VK12.VK_PIPELINE_BIND_POINT_GRAPHICS)
					.colorAttachmentCount(1)
					.pColorAttachments(colorRef)
					.pDepthStencilAttachment(depthRef.get(0));

			VkRenderPassCreateInfo info = VkRenderPassCreateInfo.calloc(stack)
					.sType$Default()
					.pAttachments(attachments)
					.pSubpasses(subpass);
			var handle = stack.callocLong(1);
			check(VK12.vkCreateRenderPass(vk, info, null, handle), "vkCreateRenderPass");
			this.renderPass = handle.get(0);
		}
	}

	private void createFramebuffer(VkDevice vk, long colorView, long depthView, int width, int height)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkFramebufferCreateInfo info = VkFramebufferCreateInfo.calloc(stack)
					.sType$Default()
					.renderPass(this.renderPass)
					.attachmentCount(2)
					.pAttachments(stack.longs(colorView, depthView))
					.width(width)
					.height(height)
					.layers(1);
			var handle = stack.callocLong(1);
			check(VK12.vkCreateFramebuffer(vk, info, null, handle), "vkCreateFramebuffer");
			this.framebuffer = handle.get(0);
		}
	}

	private void createPipelines(VkDevice vk)
	{
		ByteBuffer spv = readSpv();
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkShaderModuleCreateInfo moduleInfo = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spv);
			var moduleHandle = stack.callocLong(1);
			check(VK12.vkCreateShaderModule(vk, moduleInfo, null, moduleHandle), "vkCreateShaderModule");
			long module = moduleHandle.get(0);
			try
			{
				this.opaquePipeline = this.createPipeline(vk, module, false);
				this.transparentPipeline = this.createPipeline(vk, module, true);
			}
			finally
			{
				VK12.vkDestroyShaderModule(vk, module, null);
			}
		}
		finally
		{
			MemoryUtil.memFree(spv);
		}
	}

	private long createPipeline(VkDevice vk, long module, boolean transparent)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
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
					.cullMode(VK12.VK_CULL_MODE_BACK_BIT)
					.frontFace(VK12.VK_FRONT_FACE_CLOCKWISE)
					.lineWidth(1.0f);
			var multisample = VkPipelineMultisampleStateCreateInfo.calloc(stack)
					.sType$Default()
					.rasterizationSamples(VK12.VK_SAMPLE_COUNT_1_BIT);
			var depthStencil = VkPipelineDepthStencilStateCreateInfo.calloc(stack)
					.sType$Default()
					.depthTestEnable(true)
					.depthWriteEnable(true)
					// DH renders with reverse-Z (MC 26.4.1 depth direction)
					.depthCompareOp(VK12.VK_COMPARE_OP_GREATER)
					.depthBoundsTestEnable(false)
					.stencilTestEnable(false)
					.minDepthBounds(0.0f)
					.maxDepthBounds(1.0f);
			VkPipelineColorBlendAttachmentState.Buffer blend = VkPipelineColorBlendAttachmentState.calloc(1, stack);
			blend.get(0)
					.blendEnable(transparent)
					.colorWriteMask(0xF)
					.srcColorBlendFactor(VK12.VK_BLEND_FACTOR_SRC_ALPHA)
					.dstColorBlendFactor(VK12.VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
					.colorBlendOp(VK12.VK_BLEND_OP_ADD)
					.srcAlphaBlendFactor(VK12.VK_BLEND_FACTOR_ONE)
					.dstAlphaBlendFactor(VK12.VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
					.alphaBlendOp(VK12.VK_BLEND_OP_ADD);
			var colorBlend = VkPipelineColorBlendStateCreateInfo.calloc(stack)
					.sType$Default()
					.logicOpEnable(false)
					.logicOp(VK12.VK_LOGIC_OP_COPY)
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
					.layout(this.pipelineLayout)
					.renderPass(this.renderPass)
					.subpass(0)
					.basePipelineHandle(VK12.VK_NULL_HANDLE)
					.basePipelineIndex(-1);
			var handle = stack.callocLong(1);
			check(VK12.vkCreateGraphicsPipelines(vk, VK12.VK_NULL_HANDLE, pipelineInfo, null, handle), "vkCreateGraphicsPipelines");
			return handle.get(0);
		}
	}

	private static ByteBuffer readSpv()
	{
		try (InputStream in = RawVkDhTerrainRenderer.class.getResourceAsStream(TERRAIN_SPV))
		{
			if (in == null)
			{
				throw new IllegalStateException("missing Slang SPIR-V resource: " + TERRAIN_SPV);
			}
			byte[] bytes = in.readAllBytes();
			ByteBuffer buffer = MemoryUtil.memAlloc(bytes.length);
			buffer.put(bytes).flip();
			return buffer;
		}
		catch (IOException e)
		{
			throw new IllegalStateException("failed to read Slang SPIR-V resource: " + TERRAIN_SPV, e);
		}
	}

	private long ensureModelTableView(VkDevice vk, long buffer)
	{
		if (this.modelTableView != 0L && this.modelTableBuffer == buffer)
		{
			return this.modelTableView;
		}
		if (this.modelTableView != 0L)
		{
			VK12.vkDestroyBufferView(vk, this.modelTableView, null);
			this.modelTableView = 0L;
		}
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkBufferViewCreateInfo info = VkBufferViewCreateInfo.calloc(stack)
					.sType$Default()
					.buffer(buffer)
					.format(VK12.VK_FORMAT_R32G32B32A32_UINT)
					.offset(0L)
					.range(-1L);
			var handle = stack.callocLong(1);
			check(VK12.vkCreateBufferView(vk, info, null, handle), "vkCreateBufferView");
			this.modelTableView = handle.get(0);
			this.modelTableBuffer = buffer;
		}
		return this.modelTableView;
	}

	@Override
	public void render(
			DhApiRenderParam apiRenderEventParam,
			EDhApiTerrainRenderPass terrainPass,
			IDhApiReadOnlyList<? extends IDhApiTerrainBufferContainer> bufferContainers)
	{
		if (!ENABLED || this.failed)
		{
			return;
		}
		VulkanDevice device = RawVkRuntime.device();
		if (device == null)
		{
			return;
		}
		RenderParam renderEventParam = (RenderParam) apiRenderEventParam;
		boolean opaquePass = (terrainPass != EDhApiTerrainRenderPass.TRANSPARENT);

		try
		{
			this.tryInit(device);

			if (Config.Client.Advanced.Graphics.enableAntiAliasing.get())
			{
				if (terrainPass == EDhApiTerrainRenderPass.OPAQUE)
				{
					this.frameIndexMod8++;
					this.frameIndexMod8 %= 8;
				}
			}
			else
			{
				this.frameIndexMod8 = -1;
			}

			if (terrainPass == EDhApiTerrainRenderPass.OPAQUE)
			{
				this.frameCounter++;
				this.descriptorRing.beginFrame(this.frameCounter);
			}

			IProfilerWrapper profiler = renderEventParam.profiler;
			try (IProfilerWrapper.IProfileBlock terrain_profile = profiler.push("terrain render"))
			{
				profiler.popPush("vert unique uniforms");
				for (int lodIndex = 0; lodIndex < bufferContainers.size(); lodIndex++)
				{
					IDhApiTerrainBufferContainer bufferContainer = bufferContainers.get(lodIndex);
					bufferContainer.getUniformContainer().tryUpload(bufferContainer);
				}

				profiler.popPush("vert share uniforms");
				{
					float earthCurveRatio = Config.Client.Advanced.Graphics.Experimental.earthCurveRatio.get();
					if (earthCurveRatio < -1.0f || earthCurveRatio > 1.0f)
					{
						earthCurveRatio = 6371000.0f / earthCurveRatio;
					}
					else
					{
						earthCurveRatio = 0.0f;
					}

					int whiteWorld = Config.Client.Advanced.Debugging.enableWhiteWorld.get() ? 1 : 0;
					int camFloorX = (int)Math.floor(renderEventParam.exactCameraPosition.x);
					int camFloorY = (int)Math.floor(renderEventParam.exactCameraPosition.y);
					int camFloorZ = (int)Math.floor(renderEventParam.exactCameraPosition.z);

					this.vertSharedUniformBufferWrapper
							.putInt(whiteWorld)
							.putFloat((float) renderEventParam.worldYOffset)
							.putFloat(0.01f)
							.putFloat(earthCurveRatio)
							.putFloat(this.frameIndexMod8)
							.putFloat(BlazeDhMetaRenderer.INSTANCE.dhColorTextureWrapper.getWidth())
							.putFloat(BlazeDhMetaRenderer.INSTANCE.dhColorTextureWrapper.getHeight())
							.putVec3i(camFloorX, camFloorY, camFloorZ)
							.putVec3f(
									(float) (renderEventParam.exactCameraPosition.x - camFloorX),
									(float) (renderEventParam.exactCameraPosition.y - camFloorY),
									(float) (renderEventParam.exactCameraPosition.z - camFloorZ))
							.putMat4f(renderEventParam.dhMvmProjMatrix)
							.finishAndUpload();
				}

				profiler.popPush("set frag uniforms");
				{
					float dhNearClipDistance = RenderUtil.getNearClipPlaneInBlocks();
					if (!Config.Client.Advanced.Debugging.lodOnlyMode.get())
					{
						dhNearClipDistance += 16f;
					}
					this.fragUniformBufferWrapper
							.putFloat(dhNearClipDistance)
							.putFloat(Config.Client.Advanced.Graphics.NoiseTexture.noiseIntensity.get())
							.putInt(Config.Client.Advanced.Graphics.NoiseTexture.noiseSteps.get())
							.putInt(Config.Client.Advanced.Graphics.NoiseTexture.noiseDropoff.get())
							.putInt(Config.Client.Advanced.Graphics.Quality.ditherDhFade.get() ? 1 : 0)
							.putInt(Config.Client.Advanced.Graphics.NoiseTexture.enableNoiseTexture.get() ? 1 : 0)
							.finishAndUpload();
				}

				profiler.popPush("rendering");
				ApiEventInjector.INSTANCE.fireAllEvents(DhApiBeforeRenderPassEvent.class, renderEventParam.apiCopy);

				BlazeTextureWrapper colorWrapper = BlazeDhMetaRenderer.INSTANCE.dhColorTextureWrapper;
				BlazeTextureWrapper depthWrapper = BlazeDhMetaRenderer.INSTANCE.dhDepthTextureWrapper;
				if (colorWrapper == null || colorWrapper.isEmpty() || depthWrapper == null || depthWrapper.isEmpty())
				{
					return;
				}
				if (!(colorWrapper.getTextureView() instanceof VulkanGpuTextureView colorView))
				{
					return;
				}
				if (!(depthWrapper.getTextureView() instanceof VulkanGpuTextureView depthView))
				{
					return;
				}
				if (colorView.texture() == null || depthView.texture() == null
						|| colorView.texture().isClosed() || depthView.texture().isClosed())
				{
					return;
				}
				int width = colorWrapper.getWidth();
				int height = colorWrapper.getHeight();
				if (width <= 0 || height <= 0)
				{
					return;
				}

				if (!(renderEventParam.lightmap instanceof LightMapWrapper lightMapWrapper))
				{
					return;
				}
				BlazeTextureViewWrapper lightmapWrapper = lightMapWrapper.getTextureViewWrapper();
				if (!(lightmapWrapper.getTextureView() instanceof VulkanGpuTextureView lightMapView)
						|| !(lightmapWrapper.getTextureSampler() instanceof VulkanGpuSampler lightMapSampler))
				{
					return;
				}

				BlazeTextureWrapper blockTextureAtlas = BlazeBlockTextureAtlas.INSTANCE.getTextureWrapper();
				if (!(blockTextureAtlas.getTextureView() instanceof VulkanGpuTextureView atlasView)
						|| !(blockTextureAtlas.getTextureSampler() instanceof VulkanGpuSampler atlasSampler))
				{
					return;
				}
				DhApiRenderProxy.activeBlazeDhBlockRatioAtlasTextureWrapper = blockTextureAtlas;

				GpuBuffer modelTableGpuBuffer = BlazeModelQuadTable.INSTANCE.getGpuBuffer();
				if (!(modelTableGpuBuffer instanceof VulkanGpuBuffer modelTableBufferObject) || modelTableGpuBuffer.isClosed())
				{
					return;
				}

				VkDevice vk = device.vkDevice();
				int newColorFormat = VulkanConst.toVk(colorView.texture().getFormat());
				int newDepthFormat = VulkanConst.toVk(depthView.texture().getFormat());
				this.ensureTargets(vk, newColorFormat, newDepthFormat, colorView.vkImageView(), depthView.vkImageView(), width, height);
				long modelTableView = this.ensureModelTableView(vk, modelTableBufferObject.vkBuffer());

				GpuBuffer vertSharedObject = this.vertSharedUniformBufferWrapper.getGpuBuffer();
				GpuBuffer fragObject = this.fragUniformBufferWrapper.getGpuBuffer();
				if (!(vertSharedObject instanceof VulkanGpuBuffer vertSharedBuffer) || vertSharedObject.isClosed()
						|| !(fragObject instanceof VulkanGpuBuffer fragBuffer) || fragObject.isClosed())
				{
					return;
				}

				Object encoder = device.createCommandEncoder();
				MixinVulkanCommandEncoderAccessor commandEncoder = (MixinVulkanCommandEncoderAccessor) encoder;
				VkCommandBuffer cmd = commandEncoder.rawvk$currentCommandBuffer();
				if (cmd == null)
				{
					cmd = commandEncoder.rawvk$commandBuffer();
				}
				if (cmd == null)
				{
					return;
				}

				fullMemoryBarrier(cmd);
				try (MemoryStack stack = MemoryStack.stackPush())
				{
					VkRenderPassBeginInfo begin = VkRenderPassBeginInfo.calloc(stack)
							.sType$Default()
							.renderPass(this.renderPass)
							.framebuffer(this.framebuffer)
							.clearValueCount(0);
					begin.renderArea().offset().set(0, 0);
					begin.renderArea().extent().set(width, height);
					VK12.vkCmdBeginRenderPass(cmd, begin, VK12.VK_SUBPASS_CONTENTS_INLINE);
				}
				try
				{
					try (MemoryStack stack = MemoryStack.stackPush())
					{
						VkViewport.Buffer viewport = VkViewport.calloc(1, stack);
						viewport.get(0).x(0.0f).y(0.0f).width(width).height(height).minDepth(0.0f).maxDepth(1.0f);
						VK12.vkCmdSetViewport(cmd, 0, viewport);
						VkRect2D.Buffer scissor = VkRect2D.calloc(1, stack);
						scissor.get(0).offset().set(0, 0);
						scissor.get(0).extent().set(width, height);
						VK12.vkCmdSetScissor(cmd, 0, scissor);
					}
					VK12.vkCmdBindPipeline(
							cmd,
							VK12.VK_PIPELINE_BIND_POINT_GRAPHICS,
							opaquePass ? this.opaquePipeline : this.transparentPipeline);

					for (int lodIndex = 0; lodIndex < bufferContainers.size(); lodIndex++)
					{
						int containerIndex = opaquePass ? lodIndex : (bufferContainers.size() - 1 - lodIndex);
						IDhApiTerrainBufferContainer apiBufferContainer = bufferContainers.get(containerIndex);
						if (!(apiBufferContainer.getUniformContainer() instanceof BlazeLodUniformBufferWrapper lodUniformWrapper))
						{
							continue;
						}
						GpuBuffer uniqueObject = lodUniformWrapper.getGpuBuffer();
						if (!(uniqueObject instanceof VulkanGpuBuffer uniqueBuffer) || uniqueObject.isClosed())
						{
							continue;
						}

						IDhApiVertexBufferWrapper[] bufferWrapperList;
						if (!opaquePass)
						{
							bufferWrapperList = apiBufferContainer.getVboTransparentWrappers();
						}
						else
						{
							bufferWrapperList = (terrainPass == EDhApiTerrainRenderPass.OPAQUE_WITHOUT_SSAO)
									? apiBufferContainer.getVboWithoutSsaoWrappers()
									: apiBufferContainer.getVboOpaqueWrappers();
						}
						if (bufferWrapperList == null)
						{
							continue;
						}

						for (int i = 0; i < bufferWrapperList.length; i++)
						{
							if (!(bufferWrapperList[i] instanceof BlazeVertexBufferWrapper bufferWrapper))
							{
								continue;
							}
							if (!bufferWrapper.uploaded || bufferWrapper.vertexCount == 0 || bufferWrapper.indexCount <= 0)
							{
								continue;
							}
							BlazeTextureWrapper recordTexture = bufferWrapper.recordTexture;
							if (recordTexture == null || recordTexture.getTexture() == null || recordTexture.getTexture().isClosed())
							{
								continue;
							}
							if (!(recordTexture.getTextureView() instanceof VulkanGpuTextureView recordView)
									|| !(recordTexture.getTextureSampler() instanceof VulkanGpuSampler recordSampler))
							{
								continue;
							}
							GpuBuffer indexObject = bufferWrapper.getIndexGpuBuffer();
							if (!(indexObject instanceof VulkanGpuBuffer indexBuffer) || indexObject.isClosed())
							{
								continue;
							}

							// fire render event
							{
								DhApiVec3i minCornerBlockPos = apiBufferContainer.getMinCornerBlockPos();
								DhVec3d camPos = renderEventParam.exactCameraPosition;
								MODEL_POS.set(
										(float) (minCornerBlockPos.x - camPos.x),
										(float) (minCornerBlockPos.y - camPos.y),
										(float) (minCornerBlockPos.z - camPos.z));
								BEFORE_BUFFER_RENDER_EVENT_PARAM.update(renderEventParam, MODEL_POS);
								ApiEventInjector.INSTANCE.fireAllEvents(DhApiBeforeBufferRenderEvent.class, BEFORE_BUFFER_RENDER_EVENT_PARAM);
								BEFORE_BUFFER_RENDER_EVENT_PARAM.clearLevelReferences();
							}

							long set = this.descriptorRing.allocateSet();
							this.descriptorRing.writeSet(
									set,
									uniqueBuffer.vkBuffer(), vertSharedBuffer.vkBuffer(), fragBuffer.vkBuffer(),
									lightMapView.vkImageView(), lightMapSampler.vkSampler(),
									atlasView.vkImageView(), atlasSampler.vkSampler(),
									recordView.vkImageView(), recordSampler.vkSampler(),
									modelTableView);
							try (MemoryStack stack = MemoryStack.stackPush())
							{
								VK12.vkCmdBindDescriptorSets(
										cmd,
										VK12.VK_PIPELINE_BIND_POINT_GRAPHICS,
										this.pipelineLayout,
										0,
										stack.longs(set),
										null);
							}
							VK12.vkCmdBindIndexBuffer(cmd, indexBuffer.vkBuffer(), 0L, VK12.VK_INDEX_TYPE_UINT32);
							VK12.vkCmdDrawIndexed(cmd, bufferWrapper.indexCount, 1, 0, 0, 0);
						}
					}
				}
				finally
				{
					VK12.vkCmdEndRenderPass(cmd);
				}
				fullMemoryBarrier(cmd);
			}
		}
		catch (Throwable t)
		{
			this.failed = true;
			LOGGER.error("[rawvk] raw terrain renderer failed, falling back to Blaze from next frame", t);
		}
	}

	private void destroyPipelinesAndPass(VkDevice vk)
	{
		if (this.framebuffer != 0L)
		{
			VK12.vkDestroyFramebuffer(vk, this.framebuffer, null);
			this.framebuffer = 0L;
		}
		if (this.opaquePipeline != 0L)
		{
			VK12.vkDestroyPipeline(vk, this.opaquePipeline, null);
			this.opaquePipeline = 0L;
		}
		if (this.transparentPipeline != 0L)
		{
			VK12.vkDestroyPipeline(vk, this.transparentPipeline, null);
			this.transparentPipeline = 0L;
		}
		if (this.renderPass != 0L)
		{
			VK12.vkDestroyRenderPass(vk, this.renderPass, null);
			this.renderPass = 0L;
		}
		this.currentColorView = 0L;
		this.currentDepthView = 0L;
		this.currentWidth = 0;
		this.currentHeight = 0;
	}

	public void release()
	{
		VulkanDevice device = this.deviceRef;
		if (device != null)
		{
			try
			{
				VkDevice vk = device.vkDevice();
				this.destroyPipelinesAndPass(vk);
				if (this.pipelineLayout != 0L)
				{
					VK12.vkDestroyPipelineLayout(vk, this.pipelineLayout, null);
					this.pipelineLayout = 0L;
				}
				if (this.modelTableView != 0L)
				{
					VK12.vkDestroyBufferView(vk, this.modelTableView, null);
					this.modelTableView = 0L;
				}
				this.modelTableBuffer = 0L;
				if (this.descriptorRing != null)
				{
					this.descriptorRing.destroy();
					this.descriptorRing = null;
				}
			}
			catch (Throwable ignored)
			{
				// device may already be partially torn down
			}
		}
		if (this.fragUniformBufferWrapper != null)
		{
			try { this.fragUniformBufferWrapper.close(); } catch (Throwable ignored) { }
			this.fragUniformBufferWrapper = null;
		}
		if (this.vertSharedUniformBufferWrapper != null)
		{
			try { this.vertSharedUniformBufferWrapper.close(); } catch (Throwable ignored) { }
			this.vertSharedUniformBufferWrapper = null;
		}
		this.deviceRef = null;
		this.initialised = false;
		this.failed = false;
		this.frameCounter = 0;
		this.frameIndexMod8 = 0;
		this.colorFormat = 0;
		this.depthFormat = 0;
	}

	private static void fullMemoryBarrier(VkCommandBuffer commandBuffer)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default();
			barrier.srcStageMask(VK12.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
			barrier.srcAccessMask(VK12.VK_ACCESS_MEMORY_WRITE_BIT | VK12.VK_ACCESS_MEMORY_READ_BIT);
			barrier.dstStageMask(VK12.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
			barrier.dstAccessMask(VK12.VK_ACCESS_MEMORY_WRITE_BIT | VK12.VK_ACCESS_MEMORY_READ_BIT);
			VkDependencyInfo dependency = VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(barrier);
			KHRSynchronization2.vkCmdPipelineBarrier2KHR(commandBuffer, dependency);
		}
	}

	private static void check(int result, String what)
	{
		if (result != VK12.VK_SUCCESS)
		{
			throw new IllegalStateException(what + " failed: " + result);
		}
	}
}
