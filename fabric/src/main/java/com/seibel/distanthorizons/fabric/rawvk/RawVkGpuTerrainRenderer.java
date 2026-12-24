package com.seibel.distanthorizons.fabric.rawvk;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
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
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodBufferContainer;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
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
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.IdentityHashMap;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkAttachmentDescription;
import org.lwjgl.vulkan.VkAttachmentReference;
import org.lwjgl.vulkan.VkBufferViewCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFramebufferCreateInfo;
import org.lwjgl.vulkan.VkGraphicsPipelineCreateInfo;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkPhysicalDevice;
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
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkRenderPassBeginInfo;
import org.lwjgl.vulkan.VkRenderPassCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkSubpassDescription;
import org.lwjgl.vulkan.VkViewport;

/**
 * Stage 3 GPU-driven terrain renderer (raw Vulkan + Slang).
 * CPU only builds a flat list of candidate draw items (one per LOD buffer wrapper) with
 * section AABBs and bindless record-texture slots. A compute shader frustum-culls them
 * and emits indirect draw commands/visible counts; one indirect draw per terrain pass
 * renders everything. Vertex data is decoded in the shader from the per-item record slot;
 * per-item model offsets come from the item SSBO addressed via firstInstance/BaseInstance.
 * Falls back to RawVkDhTerrainRenderer / Blaze on failure.
 */
public final class RawVkGpuTerrainRenderer implements IDhApiTerrainRenderer
{
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	public static final RawVkGpuTerrainRenderer INSTANCE = new RawVkGpuTerrainRenderer();

	private static final String GPU_SPV = "/assets/distanthorizons/shaders/rawvk/terrain_gpu.spv";
	private static final String CULL_SPV = "/assets/distanthorizons/shaders/rawvk/terrain_cull.spv";
	private static final boolean ENABLED = !"false".equals(System.getProperty("rawvk.terrain", "true"));
	/** GPU-driven culling is enabled by default on capable hardware; -Drawvk.gpuCull=false disables it. */
	private static final boolean GPU_CULL_ENABLED = !"false".equals(System.getProperty("rawvk.gpuCull", "true"));
	private static final int VERTEX_STAGE = 0x00000001;
	private static final int FRAGMENT_STAGE = 0x00000010;
	private static final int MAX_ITEMS = 65536;
	private static final int DRAW_ITEM_BYTES = 48;
	private static final int INDIRECT_STRIDE = 20;
	private static final int FRAME_SLOTS = 4;
	private static final int PUSH_CONSTANT_BYTES = 112;
	private static final int MAX_RECORD_SLOTS = RawVkGpuDescriptorRing.MAX_RECORD_SLOTS;

	private static final DhVec3f MODEL_POS = new DhVec3f();
	private static final DhApiBeforeBufferRenderEvent.EventParam BEFORE_BUFFER_RENDER_EVENT_PARAM = new DhApiBeforeBufferRenderEvent.EventParam();

	private static final float[] JOML_TRANSPOSE_ARRAY = new float[16];
	private static final Matrix4f WORLD_VIEW_MATRIX = new Matrix4f();
	private static final Matrix4f WORLD_VIEW_PROJ_MATRIX = new Matrix4f();
	private static final FrustumIntersection FRUSTUM = new FrustumIntersection();
	private static final float[] FRUSTUM_PLANES = new float[24];
	private static final Field FRUSTUM_PLANES_FIELD;
	static
	{
		Field field = null;
		try
		{
			field = FrustumIntersection.class.getDeclaredField("planes");
			field.setAccessible(true);
		}
		catch (Throwable t)
		{
			LOGGER.warn("[rawvk] JOML FrustumIntersection.planes field unavailable, GPU culling will fall back to CPU culling");
		}
		FRUSTUM_PLANES_FIELD = field;
	}

	/** true while the GPU-driven renderer is the active terrain renderer (used by the CPU culling bypass mixin). */
	private static volatile boolean GPU_CULL_ACTIVE = false;
	public static boolean gpuCullActive() { return GPU_CULL_ACTIVE; }

	private BlazeUniformBufferWrapper fragUniformBufferWrapper;
	private BlazeUniformBufferWrapper vertSharedUniformBufferWrapper;

	private int frameIndexMod8 = 0;
	private int frameCounter = 0;
	private int gpuFeatureCheck = 0;

	private boolean initialised = false;
	private boolean failed = false;
	private VulkanDevice deviceRef = null;
	private RawVkGpuDescriptorRing descriptorRing = null;
	private final RawVkHostBuffer[] itemBuffers = new RawVkHostBuffer[FRAME_SLOTS];
	private final RawVkHostBuffer[] indirectBuffers = new RawVkHostBuffer[FRAME_SLOTS];
	private final RawVkHostBuffer[] countBuffers = new RawVkHostBuffer[FRAME_SLOTS];

	private long pipelineLayout = 0L;
	private long renderPass = 0L;
	private long opaquePipeline = 0L;
	private long transparentPipeline = 0L;
	private long computePipeline = 0L;
	private int colorFormat = 0;
	private int depthFormat = 0;

	private long framebuffer = 0L;
	private long currentColorView = 0L;
	private long currentDepthView = 0L;
	private int currentWidth = 0;
	private int currentHeight = 0;

	private long modelTableView = 0L;
	private long modelTableBuffer = 0L;

	// per-frame CPU build state
	private int frameSlotIndex = 0;
	private long frameDescriptorSet = 0L;
	private int frameItemCount = 0;
	private int recordSlotCount = 0;
	private final long[] recordSlotViews = new long[MAX_RECORD_SLOTS];
	private final long[] recordSlotSamplers = new long[MAX_RECORD_SLOTS];
	private final IdentityHashMap<BlazeTextureWrapper, Integer> recordSlotByTexture = new IdentityHashMap<>();
	private long frameIndexBuffer = 0L;
	private boolean frameIndexBufferValid = true;

	private RawVkGpuTerrainRenderer() { }

	public boolean isUsable()
	{
		boolean usable = ENABLED && GPU_CULL_ENABLED && !this.failed
				&& RawVkRuntime.device() != null && this.featuresSupported();
		GPU_CULL_ACTIVE = usable;
		return usable;
	}

	private boolean featuresSupported()
	{
		if (this.gpuFeatureCheck == 0)
		{
			VkPhysicalDevice physicalDevice = RawVkRuntime.physicalDevice();
			try
			{
				this.gpuFeatureCheck = (physicalDevice != null && RawVkFeatureSets.GPU_CULL.isSupported(physicalDevice)) ? 1 : -1;
			}
			catch (Throwable t)
			{
				this.gpuFeatureCheck = -1;
			}
			if (this.gpuFeatureCheck == 1)
			{
				LOGGER.info("[rawvk] GPU-driven terrain features available (bindless record textures + drawIndirectCount)");
			}
			else
			{
				LOGGER.warn("[rawvk] GPU-driven terrain features unavailable, using per-draw raw terrain path");
			}
		}
		return this.gpuFeatureCheck == 1;
	}

	private void tryInit(VulkanDevice device)
	{
		if (this.initialised && this.deviceRef == device)
		{
			return;
		}
		VkDevice vk = device.vkDevice();
		VkPhysicalDevice physicalDevice = RawVkRuntime.physicalDevice();
		if (physicalDevice == null)
		{
			throw new IllegalStateException("rawvk physical device not captured");
		}
		this.deviceRef = device;
		this.descriptorRing = new RawVkGpuDescriptorRing(vk);
		this.fragUniformBufferWrapper = new BlazeUniformBufferWrapper("fragUniformBlock");
		this.vertSharedUniformBufferWrapper = new BlazeUniformBufferWrapper("vertSharedUniformBlock");
		for (int i = 0; i < FRAME_SLOTS; i++)
		{
			this.itemBuffers[i] = RawVkHostBuffer.create(vk, physicalDevice,
					(long)MAX_ITEMS * DRAW_ITEM_BYTES, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			this.indirectBuffers[i] = RawVkHostBuffer.create(vk, physicalDevice,
					(long)MAX_ITEMS * INDIRECT_STRIDE, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK12.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT);
			this.countBuffers[i] = RawVkHostBuffer.create(vk, physicalDevice,
					64L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK12.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT);
		}
		this.createPipelineLayout(vk);
		this.initialised = true;
		LOGGER.info("[rawvk] GPU-driven terrain renderer active (compute culling + indirect draws)");
	}

	private void createPipelineLayout(VkDevice vk)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkPushConstantRange.Buffer range = VkPushConstantRange.calloc(1, stack);
			range.get(0).stageFlags(VK12.VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(PUSH_CONSTANT_BYTES);
			VkPipelineLayoutCreateInfo info = VkPipelineLayoutCreateInfo.calloc(stack)
					.sType$Default()
					.pSetLayouts(stack.longs(this.descriptorRing.setLayout))
					.pPushConstantRanges(range);
			var handle = stack.callocLong(1);
			check(VK12.vkCreatePipelineLayout(vk, info, null, handle), "vkCreatePipelineLayout(gpu)");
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
			check(VK12.vkCreateRenderPass(vk, info, null, handle), "vkCreateRenderPass(gpu)");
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
			check(VK12.vkCreateFramebuffer(vk, info, null, handle), "vkCreateFramebuffer(gpu)");
			this.framebuffer = handle.get(0);
		}
	}

	private void createPipelines(VkDevice vk)
	{
		ByteBuffer gpuSpv = readSpv(GPU_SPV);
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkShaderModuleCreateInfo moduleInfo = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(gpuSpv);
			var moduleHandle = stack.callocLong(1);
			check(VK12.vkCreateShaderModule(vk, moduleInfo, null, moduleHandle), "vkCreateShaderModule(gpu)");
			long module = moduleHandle.get(0);
			try
			{
				this.opaquePipeline = this.createGraphicsPipeline(vk, module, false);
				this.transparentPipeline = this.createGraphicsPipeline(vk, module, true);
			}
			finally
			{
				VK12.vkDestroyShaderModule(vk, module, null);
			}
		}
		finally
		{
			MemoryUtil.memFree(gpuSpv);
		}

		ByteBuffer cullSpv = readSpv(CULL_SPV);
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkShaderModuleCreateInfo moduleInfo = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(cullSpv);
			var moduleHandle = stack.callocLong(1);
			check(VK12.vkCreateShaderModule(vk, moduleInfo, null, moduleHandle), "vkCreateShaderModule(cull)");
			long module = moduleHandle.get(0);
			try
			{
				VkPipelineShaderStageCreateInfo.Buffer stage = VkPipelineShaderStageCreateInfo.calloc(1, stack);
				// Slang names the entry point "main" in single-entry SPIR-V modules
				stage.get(0).sType$Default().stage(VK12.VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
				VkComputePipelineCreateInfo.Buffer info = VkComputePipelineCreateInfo.calloc(1, stack);
				info.get(0).sType$Default()
						.stage(stage.get(0))
						.layout(this.pipelineLayout)
						.basePipelineHandle(VK12.VK_NULL_HANDLE)
						.basePipelineIndex(-1);
				var handle = stack.callocLong(1);
				check(VK12.vkCreateComputePipelines(vk, VK12.VK_NULL_HANDLE, info, null, handle), "vkCreateComputePipelines");
				this.computePipeline = handle.get(0);
			}
			finally
			{
				VK12.vkDestroyShaderModule(vk, module, null);
			}
		}
		finally
		{
			MemoryUtil.memFree(cullSpv);
		}
	}

	private long createGraphicsPipeline(VkDevice vk, long module, boolean transparent)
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
			check(VK12.vkCreateGraphicsPipelines(vk, VK12.VK_NULL_HANDLE, pipelineInfo, null, handle), "vkCreateGraphicsPipelines(gpu)");
			return handle.get(0);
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
			check(VK12.vkCreateBufferView(vk, info, null, handle), "vkCreateBufferView(gpu)");
			this.modelTableView = handle.get(0);
			this.modelTableBuffer = buffer;
		}
		return this.modelTableView;
	}

	private static void computeFrustumPlanes(RenderParam renderParams)
	{
		renderParams.mcModelViewMatrix.putValuesInArray(JOML_TRANSPOSE_ARRAY);
		WORLD_VIEW_MATRIX
				.setTransposed(JOML_TRANSPOSE_ARRAY)
				.translate(
						-(float) renderParams.exactCameraPosition.x,
						-(float) renderParams.exactCameraPosition.y,
						-(float) renderParams.exactCameraPosition.z);
		renderParams.dhProjectionMatrix.putValuesInArray(JOML_TRANSPOSE_ARRAY);
		WORLD_VIEW_PROJ_MATRIX.setTransposed(JOML_TRANSPOSE_ARRAY).mul(WORLD_VIEW_MATRIX);
		FRUSTUM.set(WORLD_VIEW_PROJ_MATRIX);
		try
		{
			Vector4f[] planes = (Vector4f[]) FRUSTUM_PLANES_FIELD.get(FRUSTUM);
			for (int i = 0; i < 6; i++)
			{
				Vector4f plane = planes[i];
				FRUSTUM_PLANES[i * 4] = plane.x;
				FRUSTUM_PLANES[i * 4 + 1] = plane.y;
				FRUSTUM_PLANES[i * 4 + 2] = plane.z;
				FRUSTUM_PLANES[i * 4 + 3] = plane.w;
			}
		}
		catch (Throwable t)
		{
			throw new IllegalStateException("failed to read JOML frustum planes", t);
		}
	}

	@Override
	public void render(
			DhApiRenderParam apiRenderEventParam,
			EDhApiTerrainRenderPass terrainPass,
			IDhApiReadOnlyList<? extends IDhApiTerrainBufferContainer> bufferContainers)
	{
		if (!ENABLED || !GPU_CULL_ENABLED || this.failed)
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
				this.frameSlotIndex = Math.floorMod(this.frameCounter, FRAME_SLOTS);
				this.frameItemCount = 0;
				this.frameIndexBuffer = 0L;
				this.frameIndexBufferValid = true;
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
				if (!(colorWrapper.getTextureView() instanceof VulkanGpuTextureView colorView)
						|| !(depthWrapper.getTextureView() instanceof VulkanGpuTextureView depthView))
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

				RawVkHostBuffer itemBuf = this.itemBuffers[this.frameSlotIndex];
				RawVkHostBuffer indirectBuf = this.indirectBuffers[this.frameSlotIndex];
				RawVkHostBuffer countBuf = this.countBuffers[this.frameSlotIndex];

				computeFrustumPlanes(renderEventParam);

				// build candidate draw items for this pass
				int passBase = this.frameItemCount;
				int worldMinY = renderEventParam.clientLevelWrapper.getMinHeight();
				int worldMaxY = renderEventParam.clientLevelWrapper.getMaxHeight();
				profiler.popPush("gpu cull items");
				// each pass gets its own descriptor set + bindless slot table (descriptor sets
				// must not be updated after being bound in this command buffer)
				this.recordSlotCount = 0;
				this.recordSlotByTexture.clear();
				for (int lodIndex = 0; lodIndex < bufferContainers.size(); lodIndex++)
				{
					int containerIndex = opaquePass ? lodIndex : (bufferContainers.size() - 1 - lodIndex);
					IDhApiTerrainBufferContainer apiBufferContainer = bufferContainers.get(containerIndex);
					if (!(apiBufferContainer instanceof LodBufferContainer bufferContainer))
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
					if (bufferWrapperList == null || bufferWrapperList.length == 0)
					{
						continue;
					}
					int blockMinX = DhSectionPos.getMinCornerBlockX(bufferContainer.pos);
					int blockMinZ = DhSectionPos.getMinCornerBlockZ(bufferContainer.pos);
					int blockWidth = DhSectionPos.getBlockWidth(bufferContainer.pos);
					DhApiVec3i minCorner = apiBufferContainer.getMinCornerBlockPos();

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
						if (this.frameIndexBuffer == 0L)
						{
							this.frameIndexBuffer = indexBuffer.vkBuffer();
						}
						else if (this.frameIndexBuffer != indexBuffer.vkBuffer())
						{
							this.frameIndexBufferValid = false;
						}
						if (this.frameItemCount >= MAX_ITEMS)
						{
							throw new IllegalStateException("too many terrain draw items (" + MAX_ITEMS + ")");
						}
						Integer slotObj = this.recordSlotByTexture.get(recordTexture);
						int slot;
						if (slotObj == null)
						{
							slot = this.recordSlotCount++;
							if (slot >= MAX_RECORD_SLOTS)
							{
								throw new IllegalStateException("too many record textures in one frame (" + MAX_RECORD_SLOTS + ")");
							}
							this.recordSlotByTexture.put(recordTexture, slot);
							this.recordSlotViews[slot] = recordView.vkImageView();
							this.recordSlotSamplers[slot] = recordSampler.vkSampler();
						}
						else
						{
							slot = slotObj;
						}

						// fire the same per-buffer API event as the Blaze/raw per-draw path
						{
							DhVec3d camPos = renderEventParam.exactCameraPosition;
							MODEL_POS.set(
									(float) (minCorner.x - camPos.x),
									(float) (minCorner.y - camPos.y),
									(float) (minCorner.z - camPos.z));
							BEFORE_BUFFER_RENDER_EVENT_PARAM.update(renderEventParam, MODEL_POS);
							ApiEventInjector.INSTANCE.fireAllEvents(DhApiBeforeBufferRenderEvent.class, BEFORE_BUFFER_RENDER_EVENT_PARAM);
							BEFORE_BUFFER_RENDER_EVENT_PARAM.clearLevelReferences();
						}

						int itemIndex = this.frameItemCount++;
						long itemAddr = itemBuf.mappedPointer() + (long)itemIndex * DRAW_ITEM_BYTES;
						MemoryUtil.memPutInt(itemAddr + 0L, minCorner.x);
						MemoryUtil.memPutInt(itemAddr + 4L, minCorner.y);
						MemoryUtil.memPutInt(itemAddr + 8L, minCorner.z);
						MemoryUtil.memPutInt(itemAddr + 12L, slot);
						MemoryUtil.memPutInt(itemAddr + 16L, blockMinX);
						MemoryUtil.memPutInt(itemAddr + 20L, worldMinY);
						MemoryUtil.memPutInt(itemAddr + 24L, blockMinZ);
						MemoryUtil.memPutInt(itemAddr + 28L, bufferWrapper.indexCount);
						MemoryUtil.memPutInt(itemAddr + 32L, blockMinX + blockWidth);
						MemoryUtil.memPutInt(itemAddr + 36L, worldMaxY);
						MemoryUtil.memPutInt(itemAddr + 40L, blockMinZ + blockWidth);
						MemoryUtil.memPutInt(itemAddr + 44L, 0);
					}
				}

				if (!this.frameIndexBufferValid)
				{
					throw new IllegalStateException("terrain buffers use different index buffers (single IBO expected)");
				}
				int passCount = this.frameItemCount - passBase;
				int countIndex;
				boolean compact;
				if (terrainPass == EDhApiTerrainRenderPass.OPAQUE)
				{
					countIndex = 0;
					compact = true;
				}
				else if (terrainPass == EDhApiTerrainRenderPass.OPAQUE_WITHOUT_SSAO)
				{
					countIndex = 1;
					compact = true;
				}
				else
				{
					countIndex = 2;
					compact = false;
				}
				if (passCount <= 0 || this.frameIndexBuffer == 0L)
				{
					return;
				}

				this.frameDescriptorSet = this.descriptorRing.allocateSet();
				this.descriptorRing.writeRecordSlots(this.frameDescriptorSet, 0,
						this.recordSlotViews, this.recordSlotSamplers, this.recordSlotCount);
				this.descriptorRing.writeFrameBindings(this.frameDescriptorSet,
						vertSharedBuffer.vkBuffer(), fragBuffer.vkBuffer(),
						lightMapView.vkImageView(), lightMapSampler.vkSampler(),
						atlasView.vkImageView(), atlasSampler.vkSampler(),
						modelTableView,
						itemBuf.vkBuffer(), indirectBuf.vkBuffer(), countBuf.vkBuffer());

				// CPU zeroes the visible counter for compacted passes (slot is not in flight)
				MemoryUtil.memPutInt(countBuf.mappedPointer() + (long)countIndex * 4L, 0);

				fullMemoryBarrier(cmd);

				profiler.popPush("gpu cull dispatch");
				VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, this.computePipeline);
				try (MemoryStack stack = MemoryStack.stackPush())
				{
					VK12.vkCmdBindDescriptorSets(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE,
							this.pipelineLayout, 0, stack.longs(this.frameDescriptorSet), null);
					ByteBuffer pushConstants = stack.malloc(PUSH_CONSTANT_BYTES).order(ByteOrder.nativeOrder());
					for (int i = 0; i < 24; i++)
					{
						pushConstants.putFloat(FRUSTUM_PLANES[i]);
					}
					pushConstants.putInt(passBase);
					pushConstants.putInt(passCount);
					pushConstants.putInt(countIndex);
					pushConstants.putInt(compact ? 1 : 0);
					pushConstants.flip();
					VK12.vkCmdPushConstants(cmd, this.pipelineLayout, VK12.VK_SHADER_STAGE_COMPUTE_BIT, 0, pushConstants);
				}
				VK12.vkCmdDispatch(cmd, (passCount + 63) / 64, 1, 1);
				computeToDrawBarrier(cmd);

				profiler.popPush("indirect draw");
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
					VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_GRAPHICS,
							opaquePass ? this.opaquePipeline : this.transparentPipeline);
					try (MemoryStack stack = MemoryStack.stackPush())
					{
						VK12.vkCmdBindDescriptorSets(cmd, VK12.VK_PIPELINE_BIND_POINT_GRAPHICS,
								this.pipelineLayout, 0, stack.longs(this.frameDescriptorSet), null);
					}
					VK12.vkCmdBindIndexBuffer(cmd, this.frameIndexBuffer, 0L, VK12.VK_INDEX_TYPE_UINT32);
					long indirectOffset = (long)passBase * INDIRECT_STRIDE;
					if (compact)
					{
						VK12.vkCmdDrawIndexedIndirectCount(cmd, indirectBuf.vkBuffer(), indirectOffset,
								countBuf.vkBuffer(), (long)countIndex * 4L, passCount, INDIRECT_STRIDE);
					}
					else
					{
						VK12.vkCmdDrawIndexedIndirect(cmd, indirectBuf.vkBuffer(), indirectOffset,
								passCount, INDIRECT_STRIDE);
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
			GPU_CULL_ACTIVE = false;
			LOGGER.error("[rawvk] GPU-driven terrain renderer failed, falling back to per-draw raw path", t);
		}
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

	private static void computeToDrawBarrier(VkCommandBuffer commandBuffer)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default();
			barrier.srcStageMask(VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
			barrier.srcAccessMask(VK12.VK_ACCESS_SHADER_WRITE_BIT);
			barrier.dstStageMask(VK12.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT);
			barrier.dstAccessMask(VK12.VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
			VkDependencyInfo dependency = VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(barrier);
			KHRSynchronization2.vkCmdPipelineBarrier2KHR(commandBuffer, dependency);
		}
	}

	private static ByteBuffer readSpv(String resource)
	{
		try (InputStream in = RawVkGpuTerrainRenderer.class.getResourceAsStream(resource))
		{
			if (in == null)
			{
				throw new IllegalStateException("missing Slang SPIR-V resource: " + resource);
			}
			byte[] bytes = in.readAllBytes();
			ByteBuffer buffer = MemoryUtil.memAlloc(bytes.length);
			buffer.put(bytes).flip();
			return buffer;
		}
		catch (IOException e)
		{
			throw new IllegalStateException("failed to read Slang SPIR-V resource: " + resource, e);
		}
	}

	private void destroyPipelinesAndPass(VkDevice vk)
	{
		if (this.framebuffer != 0L) { VK12.vkDestroyFramebuffer(vk, this.framebuffer, null); this.framebuffer = 0L; }
		if (this.opaquePipeline != 0L) { VK12.vkDestroyPipeline(vk, this.opaquePipeline, null); this.opaquePipeline = 0L; }
		if (this.transparentPipeline != 0L) { VK12.vkDestroyPipeline(vk, this.transparentPipeline, null); this.transparentPipeline = 0L; }
		if (this.computePipeline != 0L) { VK12.vkDestroyPipeline(vk, this.computePipeline, null); this.computePipeline = 0L; }
		if (this.renderPass != 0L) { VK12.vkDestroyRenderPass(vk, this.renderPass, null); this.renderPass = 0L; }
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
				if (this.pipelineLayout != 0L) { VK12.vkDestroyPipelineLayout(vk, this.pipelineLayout, null); this.pipelineLayout = 0L; }
				if (this.modelTableView != 0L) { VK12.vkDestroyBufferView(vk, this.modelTableView, null); this.modelTableView = 0L; }
				this.modelTableBuffer = 0L;
				if (this.descriptorRing != null) { this.descriptorRing.destroy(); this.descriptorRing = null; }
				for (int i = 0; i < FRAME_SLOTS; i++)
				{
					if (this.itemBuffers[i] != null) { this.itemBuffers[i].destroy(); this.itemBuffers[i] = null; }
					if (this.indirectBuffers[i] != null) { this.indirectBuffers[i].destroy(); this.indirectBuffers[i] = null; }
					if (this.countBuffers[i] != null) { this.countBuffers[i].destroy(); this.countBuffers[i] = null; }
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
		GPU_CULL_ACTIVE = false;
		this.frameCounter = 0;
		this.frameIndexMod8 = 0;
		this.colorFormat = 0;
		this.depthFormat = 0;
		this.gpuFeatureCheck = 0;
	}

	private static void check(int result, String what)
	{
		if (result != VK12.VK_SUCCESS)
		{
			throw new IllegalStateException(what + " failed: " + result);
		}
	}
}
