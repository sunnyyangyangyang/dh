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
import com.seibel.distanthorizons.core.dependencyInjection.SingletonInjector;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import com.seibel.distanthorizons.core.pos.blockPos.DhBlockPos2D;
import com.seibel.distanthorizons.core.render.CameraZoom;
import com.seibel.distanthorizons.core.render.DhApiRenderProxy;
import com.seibel.distanthorizons.core.render.QuadTree.LodQuadTree;
import com.seibel.distanthorizons.core.render.QuadTree.LodRenderSection;
import com.seibel.distanthorizons.core.render.RenderParam;
import com.seibel.distanthorizons.core.util.RenderUtil;
import com.seibel.distanthorizons.core.util.math.DhVec3d;
import com.seibel.distanthorizons.core.util.math.DhVec3f;
import com.seibel.distanthorizons.core.util.objects.quadTree.QuadNode;
import com.seibel.distanthorizons.core.wrapperInterfaces.minecraft.IMinecraftClientWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.minecraft.IMinecraftRenderWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.minecraft.IProfilerWrapper;
import com.seibel.distanthorizons.coreapi.DependencyInjection.ApiEventInjector;
import com.seibel.distanthorizons.fabric.mixins.client.MixinVulkanCommandEncoderAccessor;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.HashMap;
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
import org.lwjgl.vulkan.VkBufferCopy;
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
 * Stage 3/4 GPU-driven terrain renderer (raw Vulkan + Slang).
 * <p>
 * Stage 3: the CPU builds a flat list of draw items (one per LOD buffer wrapper) with
 * section AABBs and bindless record-texture slots; a compute shader frustum-culls them
 * and emits indirect draw commands/visible counts; one indirect draw per terrain pass
 * renders everything. Vertex data is decoded in the shader from the per-item record slot;
 * per-item model offsets come from the item SSBO addressed via firstInstance/BaseInstance.
 * <p>
 * Stage 4: GPU LOD selection. The CPU only maintains a GPU scene (the uploaded render-section
 * tree with per-pass wrapper ranges) when render sections appear/disappear; a single-thread
 * compute shader walks that tree each frame, picks the expected detail level by distance
 * (same formula as LodQuadTree.calcExpectedDetailLevel, non-zoomed), and emits the per-pass
 * draw items itself. The cull compute then reads the GPU-produced item count. The CPU render
 * list / per-frame item building is bypassed while this path is active.
 * Falls back to RawVkDhTerrainRenderer / Blaze on failure, and to the Stage 3 per-frame CPU
 * item list when GPU LOD selection is disabled or not usable.
 */
public final class RawVkGpuTerrainRenderer implements IDhApiTerrainRenderer
{
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	public static final RawVkGpuTerrainRenderer INSTANCE = new RawVkGpuTerrainRenderer();

	private static final String GPU_SPV = "/assets/distanthorizons/shaders/rawvk/terrain_gpu.spv";
	private static final String CULL_SPV = "/assets/distanthorizons/shaders/rawvk/terrain_cull.spv";
	private static final String SELECT_SPV = "/assets/distanthorizons/shaders/rawvk/terrain_select.spv";
	private static final String CULL_GPU_SPV = "/assets/distanthorizons/shaders/rawvk/terrain_cull_gpu.spv";
	private static final String MESH_SPV = "/assets/distanthorizons/shaders/rawvk/terrain_mesh.spv";
	private static final boolean ENABLED = !"false".equals(System.getProperty("rawvk.terrain", "true"));
	/** GPU-driven culling is enabled by default on capable hardware; -Drawvk.gpuCull=false disables it. */
	private static final boolean GPU_CULL_ENABLED = !"false".equals(System.getProperty("rawvk.gpuCull", "true"));
	/** GPU LOD selection (compute quad-tree traversal) is on by default; -Drawvk.gpuLodSelect=false falls back to the CPU render list. */
	private static final boolean LOD_SELECTION_ENABLED = !"false".equals(System.getProperty("rawvk.gpuLodSelect", "true"));
	/** GPU meshing (compute quad generation) is on by default; -Drawvk.gpuMesh=false falls back to CPU ColumnRenderBufferBuilder. */
	private static final boolean GPU_MESH_ENABLED = !"false".equals(System.getProperty("rawvk.gpuMesh", "true"));
	private static final int VERTEX_STAGE = 0x00000001;
	private static final int FRAGMENT_STAGE = 0x00000010;
	private static final int MAX_ITEMS = 65536;
	private static final int GPU_MAX_ITEMS_PER_PASS = 16384;
	private static final int MAX_SCENE_NODES = 16384;
	private static final int SCENE_SLOTS = 4;
	private static final int SCENE_NODE_BYTES = 96;
	private static final int SCENE_WRAPPER_BYTES = 16;
	private static final int SELECT_PUSH_CONSTANT_BYTES = 128;
	private static final int MESH_PUSH_CONSTANT_BYTES = 16;
	private static final int MESH_THREADS_PER_JOB = 4096;
	private static final int MESH_GROUPS_PER_JOB = MESH_THREADS_PER_JOB / 64;
	private static final int MESH_SLOT_RECORDS = RawVkGpuMesher.SLOT_RECORDS;
	private static final int MESH_RECORD_BYTES = 32;
	private static final int MESH_ARENA_USAGE = VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
			| VK12.VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK12.VK_BUFFER_USAGE_TRANSFER_DST_BIT;
	private static final int MESH_COUNTS_WORDS = RawVkGpuMesher.MAX_SLOTS * 4;
	private static final int MESH_INPUT_BYTES = 16 * 1024 * 1024;
	private static final int MESH_MAX_JOBS_PER_FRAME = 256;
	private static final int MESH_RETIRE_FRAMES = 5; // FRAME_SLOTS (4) + 1
	private static final int DRAW_ITEM_BYTES = 48;
	private static final int INDIRECT_STRIDE = 20;
	private static final int FRAME_SLOTS = 4;
	/** pipeline layout push constant range (cull pushes 112 bytes, LOD select pushes 128) */
	private static final int PUSH_CONSTANT_BYTES = 128;
	private static final int MAX_RECORD_SLOTS = RawVkGpuDescriptorRing.MAX_RECORD_SLOTS;

	private static final IMinecraftClientWrapper MC_CLIENT = SingletonInjector.INSTANCE.get(IMinecraftClientWrapper.class);
	private static final IMinecraftRenderWrapper MC_RENDER = SingletonInjector.INSTANCE.get(IMinecraftRenderWrapper.class);

	private static final DhVec3f MODEL_POS = new DhVec3f();
	private static final DhApiBeforeBufferRenderEvent.EventParam BEFORE_BUFFER_RENDER_EVENT_PARAM = new DhApiBeforeBufferRenderEvent.EventParam();

	private static final float[] JOML_TRANSPOSE_ARRAY = new float[16];
	private static final Matrix4f WORLD_VIEW_MATRIX = new Matrix4f();
	private static final Matrix4f WORLD_VIEW_PROJ_MATRIX = new Matrix4f();
	private static final FrustumIntersection FRUSTUM = new FrustumIntersection();
	private static final float[] FRUSTUM_PLANES = new float[24];
	private static final Field FRUSTUM_PLANES_FIELD;
	private static final Field DETAIL_DROP_OFF_UNIT_FIELD;
	private static final Field DETAIL_DROP_OFF_LOG_BASE_FIELD;
	private static final Field MAX_LEAF_RENDER_DETAIL_FIELD;
	private static final Field MIN_ROOT_RENDER_DETAIL_FIELD;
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

		DETAIL_DROP_OFF_UNIT_FIELD = findTreeField("detailDropOffDistanceUnit");
		DETAIL_DROP_OFF_LOG_BASE_FIELD = findTreeField("detailDropOffLogBase");
		MAX_LEAF_RENDER_DETAIL_FIELD = findTreeField("maxLeafRenderDetailLevel");
		MIN_ROOT_RENDER_DETAIL_FIELD = findTreeField("minRootRenderDetailLevel");
	}

	private static Field findTreeField(String name)
	{
		try
		{
			Field field = LodQuadTree.class.getDeclaredField(name);
			field.setAccessible(true);
			return field;
		}
		catch (Throwable t)
		{
			return null;
		}
	}

	/** true while the GPU-driven renderer is the active terrain renderer (used by the CPU culling bypass mixin). */
	private static volatile boolean GPU_CULL_ACTIVE = false;
	public static boolean gpuCullActive() { return GPU_CULL_ACTIVE; }

	/** true while the GPU LOD selection path rendered the last OPAQUE pass (used by the CPU render-list bypass mixin). */
	private static volatile boolean GPU_LOD_ACTIVE = false;
	public static boolean gpuLodSelectionActive() { return GPU_LOD_ACTIVE; }

	/** set by LodRenderSection mixins whenever a section's uploaded buffers appear, change, or are closed. */
	private static volatile boolean SCENE_DIRTY = true;
	public static void markSceneDirty() { SCENE_DIRTY = true; }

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
	private long selectPipeline = 0L;
	private long cullGpuPipeline = 0L;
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

	// Stage 4 GPU LOD selection scene (built on the render thread when uploads change)
	private final RawVkHostBuffer[] sceneNodeBuffers = new RawVkHostBuffer[SCENE_SLOTS];
	private final RawVkHostBuffer[][] sceneWrapperBuffers = new RawVkHostBuffer[SCENE_SLOTS][3];
	private int sceneVersion = 0;
	private int currentSceneSlot = 0;
	private boolean sceneUsable = false;
	private boolean sceneRebuiltOnce = false;
	private int sceneNodeCount = 0;
	private int sceneRootCount = 0;
	private final int[] sceneRoots = new int[16];
	private final long[][] scenePassViews = { new long[0], new long[0], new long[0] };
	private final long[][] scenePassSamplers = { new long[0], new long[0], new long[0] };
	private final int[] scenePassWrapperCounts = new int[3];
	private long sceneIndexBuffer = 0L;
	private boolean useGpuLodThisFrame = false;

	// Stage 4b GPU meshing state (render thread only)
	private long meshPipeline = 0L;
	private RawVkDeviceBuffer meshArena = null;
	private int meshArenaSlots = 0;
	private RawVkHostBuffer meshCountsBuffer = null;
	private final RawVkHostBuffer[] meshInputBuffers = new RawVkHostBuffer[FRAME_SLOTS];
	private final int[] meshFreeSlots = new int[RawVkGpuMesher.MAX_SLOTS];
	private int meshFreeSlotCount = 0;
	private int meshNextSlot = 0;
	private final ArrayList<RetiredSlot> retiredMeshSlots = new ArrayList<>();
	private final ArrayList<RetiredArena> retiredMeshArenas = new ArrayList<>();
	private final ArrayList<ArenaCopy> pendingArenaCopies = new ArrayList<>();
	private final HashMap<Long, SectionMeshEntry> meshSections = new HashMap<>();
	private final RawVkGpuMesher.GpuMeshJob[] frameJobRefs = new RawVkGpuMesher.GpuMeshJob[MESH_MAX_JOBS_PER_FRAME];
	private final int[] frameJobSlots = new int[MESH_MAX_JOBS_PER_FRAME];
	private final int[] frameJobBaseWords = new int[MESH_MAX_JOBS_PER_FRAME];
	private int frameJobCount = 0;
	private boolean frameDispatched = true;
	private final ArrayList<RawVkGpuMesher.GpuMeshJob> carryJobs = new ArrayList<>();
	private final ArrayList<Integer> carryJobSlots = new ArrayList<>();

	private static final class SectionMeshEntry
	{
		final long pos;
		final int slot;
		final boolean hasNoSsao;
		final long sequence;
		SectionMeshEntry(long pos, int slot, boolean hasNoSsao, long sequence)
		{ this.pos = pos; this.slot = slot; this.hasNoSsao = hasNoSsao; this.sequence = sequence; }
	}
	private static final class RetiredSlot
	{
		final int slot;
		final int freeFrame;
		RetiredSlot(int slot, int freeFrame) { this.slot = slot; this.freeFrame = freeFrame; }
	}
	private static final class RetiredArena
	{
		final RawVkDeviceBuffer buffer;
		final int freeFrame;
		RetiredArena(RawVkDeviceBuffer buffer, int freeFrame) { this.buffer = buffer; this.freeFrame = freeFrame; }
	}
	private static final class ArenaCopy
	{
		final RawVkDeviceBuffer src;
		final RawVkDeviceBuffer dst;
		ArenaCopy(RawVkDeviceBuffer src, RawVkDeviceBuffer dst) { this.src = src; this.dst = dst; }
	}
	private int selectionPosX = 0;
	private int selectionPosZ = 0;
	private double sceneDropOffUnit = 128.0;
	private double sceneDropOffLogBase = 1.0;
	private int sceneMaxLeafDetail = 0;
	private int sceneMinRootDetail = 0;

	private RawVkGpuTerrainRenderer() { }

	public boolean isUsable()
	{
		boolean usable = ENABLED && GPU_CULL_ENABLED && !this.failed
				&& RawVkRuntime.device() != null && this.featuresSupported();
		GPU_CULL_ACTIVE = usable;
		return usable;
	}

	/** True when sections built on loading threads should be handed to GPU meshing. */
	public boolean gpuMeshWanted()
	{
		return GPU_MESH_ENABLED && ENABLED && GPU_CULL_ENABLED && LOD_SELECTION_ENABLED
				&& !this.failed && RawVkRuntime.device() != null && this.featuresSupported();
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
		for (int i = 0; i < SCENE_SLOTS; i++)
		{
			this.sceneNodeBuffers[i] = RawVkHostBuffer.create(vk, physicalDevice,
					(long)MAX_SCENE_NODES * SCENE_NODE_BYTES, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			for (int pass = 0; pass < 3; pass++)
			{
				this.sceneWrapperBuffers[i][pass] = RawVkHostBuffer.create(vk, physicalDevice,
						(long)GPU_MAX_ITEMS_PER_PASS * SCENE_WRAPPER_BYTES, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			}
		}
		SCENE_DIRTY = true;
		this.sceneUsable = false;
		this.sceneRebuiltOnce = false;
		this.useGpuLodThisFrame = false;
		GPU_LOD_ACTIVE = false;
		this.meshCountsBuffer = RawVkHostBuffer.create(vk, physicalDevice,
				(long) MESH_COUNTS_WORDS * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK12.VK_BUFFER_USAGE_TRANSFER_DST_BIT);
		for (int i = 0; i < FRAME_SLOTS; i++)
		{
			this.meshInputBuffers[i] = RawVkHostBuffer.create(vk, physicalDevice,
					MESH_INPUT_BYTES, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		}
		this.meshArenaSlots = 16;
		this.meshArena = RawVkDeviceBuffer.create(vk, physicalDevice,
				(long) this.meshArenaSlots * MESH_SLOT_RECORDS * MESH_RECORD_BYTES, MESH_ARENA_USAGE);
		this.meshNextSlot = 0;
		this.meshFreeSlotCount = 0;
		this.frameJobCount = 0;
		this.frameDispatched = true;
		this.carryJobs.clear();
		this.carryJobSlots.clear();
		this.meshSections.clear();
		this.retiredMeshSlots.clear();
		this.pendingArenaCopies.clear();
		this.createPipelineLayout(vk);
		// GPU-meshed sections still draw with DH's shared quad index buffer; make sure Blaze has
		// queued the creation of its global IBO (we never hand it any vertex buffers to trigger it).
		try { Class.forName("com.seibel.distanthorizons.common.render.blaze.wrappers.buffer.BlazeVertexBufferWrapper"); }
		catch (Throwable ignored) { }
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

		this.computePipeline = this.createComputePipeline(vk, CULL_SPV);
		this.selectPipeline = this.createComputePipeline(vk, SELECT_SPV);
		this.cullGpuPipeline = this.createComputePipeline(vk, CULL_GPU_SPV);
		this.meshPipeline = this.createComputePipeline(vk, MESH_SPV);
	}

	private long createComputePipeline(VkDevice vk, String resource)
	{
		ByteBuffer spv = readSpv(resource);
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkShaderModuleCreateInfo moduleInfo = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spv);
			var moduleHandle = stack.callocLong(1);
			check(VK12.vkCreateShaderModule(vk, moduleInfo, null, moduleHandle), "vkCreateShaderModule(" + resource + ")");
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
				check(VK12.vkCreateComputePipelines(vk, VK12.VK_NULL_HANDLE, info, null, handle), "vkCreateComputePipelines(" + resource + ")");
				return handle.get(0);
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
				this.prepareGpuLodSelection(renderEventParam);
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

				// Stage 4b: arena growth copies, then this frame's mesh compute jobs
				this.applyPendingArenaCopies(cmd);
				this.dispatchMeshJobs(cmd,
						vertSharedBuffer.vkBuffer(), fragBuffer.vkBuffer(),
						lightMapView.vkImageView(), lightMapSampler.vkSampler(),
						atlasView.vkImageView(), atlasSampler.vkSampler(),
						modelTableView,
						itemBuf.vkBuffer(), indirectBuf.vkBuffer(), countBuf.vkBuffer());

				boolean gpuLod = this.useGpuLodThisFrame;
				int passIndex = (terrainPass == EDhApiTerrainRenderPass.OPAQUE) ? 0
						: (terrainPass == EDhApiTerrainRenderPass.OPAQUE_WITHOUT_SSAO ? 1 : 2);
				int countIndex = passIndex;
				boolean compact = (passIndex < 2);
				int worldMinY = renderEventParam.clientLevelWrapper.getMinHeight();
				int worldMaxY = renderEventParam.clientLevelWrapper.getMaxHeight();
				int passBase;
				int passCount;
				long drawIndexBuffer;

				if (gpuLod)
				{
					profiler.popPush("gpu lod select");
					passBase = passIndex * GPU_MAX_ITEMS_PER_PASS;
					passCount = GPU_MAX_ITEMS_PER_PASS;
					drawIndexBuffer = this.sceneIndexBuffer;
					if (drawIndexBuffer == 0L)
					{
						return;
					}

					this.frameDescriptorSet = this.descriptorRing.allocateSet();
					this.descriptorRing.writeRecordSlots(this.frameDescriptorSet, 0,
							this.scenePassViews[passIndex], this.scenePassSamplers[passIndex], this.scenePassWrapperCounts[passIndex]);
					this.descriptorRing.writeFrameBindings(this.frameDescriptorSet,
							vertSharedBuffer.vkBuffer(), fragBuffer.vkBuffer(),
							lightMapView.vkImageView(), lightMapSampler.vkSampler(),
							atlasView.vkImageView(), atlasSampler.vkSampler(),
							modelTableView,
							itemBuf.vkBuffer(), indirectBuf.vkBuffer(), countBuf.vkBuffer(),
							this.sceneNodeBuffers[this.currentSceneSlot].vkBuffer(),
							this.sceneWrapperBuffers[this.currentSceneSlot][passIndex].vkBuffer(),
							this.meshArena.vkBuffer(), this.meshCountsBuffer.vkBuffer(),
							this.meshInputBuffers[this.frameSlotIndex].vkBuffer());

					// CPU zeroes the header item count and the compacted visible counter (slot is not in flight)
					MemoryUtil.memPutInt(countBuf.mappedPointer() + (long)countIndex * 4L, 0);
					MemoryUtil.memPutInt(countBuf.mappedPointer() + (long)(3 + passIndex) * 4L, 0);

					fullMemoryBarrier(cmd);

					VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, this.selectPipeline);
					try (MemoryStack stack = MemoryStack.stackPush())
					{
						VK12.vkCmdBindDescriptorSets(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE,
								this.pipelineLayout, 0, stack.longs(this.frameDescriptorSet), null);
						ByteBuffer pushConstants = stack.malloc(SELECT_PUSH_CONSTANT_BYTES).order(ByteOrder.nativeOrder());
						pushConstants.putInt(this.selectionPosX);
						pushConstants.putInt(this.selectionPosZ);
						pushConstants.putInt(worldMinY);
						pushConstants.putInt(worldMaxY);
						pushConstants.putInt(this.sceneNodeCount);
						pushConstants.putInt(passBase);
						pushConstants.putInt(countIndex);
						pushConstants.putInt(passIndex);
						pushConstants.putInt(this.sceneMaxLeafDetail);
						pushConstants.putInt(this.sceneMinRootDetail);
						pushConstants.putInt(DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL);
						pushConstants.putInt(this.sceneRootCount);
						pushConstants.putFloat((float) this.sceneDropOffUnit);
						pushConstants.putFloat((float) this.sceneDropOffLogBase);
						pushConstants.putInt(0);
						pushConstants.putInt(0);
						for (int i = 0; i < 16; i++)
						{
							pushConstants.putInt(i < this.sceneRootCount ? this.sceneRoots[i] : 0);
						}
						pushConstants.flip();
						VK12.vkCmdPushConstants(cmd, this.pipelineLayout, VK12.VK_SHADER_STAGE_COMPUTE_BIT, 0, pushConstants);
					}
					VK12.vkCmdDispatch(cmd, 1, 1, 1);
					computeToComputeBarrier(cmd);

					profiler.popPush("gpu cull dispatch");
					VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, this.cullGpuPipeline);
					try (MemoryStack stack = MemoryStack.stackPush())
					{
						VK12.vkCmdBindDescriptorSets(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE,
								this.pipelineLayout, 0, stack.longs(this.frameDescriptorSet), null);
						this.pushCullConstants(cmd, passBase, passCount, countIndex, compact, stack);
					}
					VK12.vkCmdDispatch(cmd, (passCount + 63) / 64, 1, 1);
					computeToDrawBarrier(cmd);
				}
				else
				{
					// Stage 3 CPU path: build candidate draw items for this pass
					passBase = this.frameItemCount;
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
					passCount = this.frameItemCount - passBase;
					if (passCount <= 0 || this.frameIndexBuffer == 0L)
					{
						return;
					}
					drawIndexBuffer = this.frameIndexBuffer;

					this.frameDescriptorSet = this.descriptorRing.allocateSet();
					this.descriptorRing.writeRecordSlots(this.frameDescriptorSet, 0,
							this.recordSlotViews, this.recordSlotSamplers, this.recordSlotCount);
					this.descriptorRing.writeFrameBindings(this.frameDescriptorSet,
							vertSharedBuffer.vkBuffer(), fragBuffer.vkBuffer(),
							lightMapView.vkImageView(), lightMapSampler.vkSampler(),
							atlasView.vkImageView(), atlasSampler.vkSampler(),
							modelTableView,
							itemBuf.vkBuffer(), indirectBuf.vkBuffer(), countBuf.vkBuffer(),
							this.sceneNodeBuffers[this.currentSceneSlot].vkBuffer(),
							this.sceneWrapperBuffers[this.currentSceneSlot][0].vkBuffer(),
							this.meshArena.vkBuffer(), this.meshCountsBuffer.vkBuffer(),
							this.meshInputBuffers[this.frameSlotIndex].vkBuffer());

					// CPU zeroes the visible counter for compacted passes (slot is not in flight)
					MemoryUtil.memPutInt(countBuf.mappedPointer() + (long)countIndex * 4L, 0);

					fullMemoryBarrier(cmd);

					profiler.popPush("gpu cull dispatch");
					VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, this.computePipeline);
					try (MemoryStack stack = MemoryStack.stackPush())
					{
						VK12.vkCmdBindDescriptorSets(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE,
								this.pipelineLayout, 0, stack.longs(this.frameDescriptorSet), null);
						this.pushCullConstants(cmd, passBase, passCount, countIndex, compact, stack);
					}
					VK12.vkCmdDispatch(cmd, (passCount + 63) / 64, 1, 1);
					computeToDrawBarrier(cmd);
				}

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
					VK12.vkCmdBindIndexBuffer(cmd, drawIndexBuffer, 0L, VK12.VK_INDEX_TYPE_UINT32);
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
			GPU_LOD_ACTIVE = false;
			LOGGER.error("[rawvk] GPU-driven terrain renderer failed, falling back to per-draw raw path", t);
		}
	}

	// ==================== Stage 4b GPU meshing ====================

	/** Processes section close events, queued mesh jobs and arena growth for this frame. */
	private void prepareGpuMesh()
	{
		if (!GPU_MESH_ENABLED || this.failed || !this.initialised)
		{
			return;
		}
		// release retired slots / arena buffers once no in-flight frame can reference them
		for (int i = this.retiredMeshSlots.size() - 1; i >= 0; i--)
		{
			RetiredSlot rs = this.retiredMeshSlots.get(i);
			if (rs.freeFrame <= this.frameCounter)
			{
				if (this.meshFreeSlotCount < this.meshFreeSlots.length)
				{
					this.meshFreeSlots[this.meshFreeSlotCount++] = rs.slot;
				}
				this.retiredMeshSlots.remove(i);
			}
		}
		for (int i = this.retiredMeshArenas.size() - 1; i >= 0; i--)
		{
			RetiredArena ra = this.retiredMeshArenas.get(i);
			if (ra.freeFrame <= this.frameCounter)
			{
				try { ra.buffer.destroy(); } catch (Throwable ignored) { }
				this.retiredMeshArenas.remove(i);
			}
		}
		boolean dirty = false;
		RawVkGpuMesher.CloseEvent closeEvent;
		while ((closeEvent = RawVkGpuMesher.CLOSED.poll()) != null)
		{
			RawVkGpuMesher.removeLatest(closeEvent.pos, closeEvent.sequence);
			SectionMeshEntry entry = this.meshSections.get(closeEvent.pos);
			if (entry != null && entry.sequence <= closeEvent.sequence)
			{
				this.meshSections.remove(closeEvent.pos);
				this.retireMeshSlot(entry.slot);
				dirty = true;
			}
		}
		if (this.frameJobCount > 0 && !this.frameDispatched)
		{
			// the previous frame returned early before dispatching; keep its slots and retry
			for (int i = 0; i < this.frameJobCount; i++)
			{
				this.carryJobs.add(this.frameJobRefs[i]);
				this.carryJobSlots.add(Integer.valueOf(this.frameJobSlots[i]));
			}
		}
		this.frameJobCount = 0;
		this.frameDispatched = false;
		RawVkHostBuffer inputBuf = this.meshInputBuffers[this.frameSlotIndex];
		IntBuffer inputView = MemoryUtil.memByteBuffer(inputBuf.mappedPointer(), (int) inputBuf.size())
				.order(ByteOrder.nativeOrder()).asIntBuffer();
		int capWords = (int) (inputBuf.size() / 4L);
		int usedWords = 0;
		int ci = 0;
		while (ci < this.carryJobs.size() && this.frameJobCount < MESH_MAX_JOBS_PER_FRAME)
		{
			RawVkGpuMesher.GpuMeshJob job = this.carryJobs.get(ci);
			int slot = this.carryJobSlots.get(ci).intValue();
			int words = job.words.length;
			if (usedWords + words > capWords)
			{
				break;
			}
			inputView.position(usedWords);
			inputView.put(job.words);
			this.addFrameJob(job, slot, usedWords);
			usedWords += words;
			ci++;
			dirty = true;
		}
		if (ci > 0)
		{
			this.carryJobs.subList(0, ci).clear();
			this.carryJobSlots.subList(0, ci).clear();
		}
		while (this.frameJobCount < MESH_MAX_JOBS_PER_FRAME)
		{
			RawVkGpuMesher.GpuMeshJob job = RawVkGpuMesher.PENDING.peek();
			if (job == null)
			{
				break;
			}
			if (RawVkGpuMesher.latest(job.pos) != job)
			{
				RawVkGpuMesher.PENDING.poll();
				continue;
			}
			int words = job.words.length;
			if (usedWords + words > capWords)
			{
				break;
			}
			RawVkGpuMesher.PENDING.poll();
			int slot = this.allocMeshSlot();
			long countPtr = this.meshCountsBuffer.mappedPointer() + (long) slot * 16L;
			for (int k = 0; k < 4; k++)
			{
				MemoryUtil.memPutInt(countPtr + k * 4L, 0);
			}
			inputView.position(usedWords);
			inputView.put(job.words);
			SectionMeshEntry old = this.meshSections.put(job.pos, new SectionMeshEntry(job.pos, slot, job.hasNoSsao, job.sequence));
			if (old != null)
			{
				this.retireMeshSlot(old.slot);
			}
			this.addFrameJob(job, slot, usedWords);
			usedWords += words;
			dirty = true;
		}
		if (dirty)
		{
			markSceneDirty();
		}
	}

	private void addFrameJob(RawVkGpuMesher.GpuMeshJob job, int slot, int baseWord)
	{
		this.frameJobRefs[this.frameJobCount] = job;
		this.frameJobSlots[this.frameJobCount] = slot;
		this.frameJobBaseWords[this.frameJobCount] = baseWord;
		this.frameJobCount++;
	}

	private int allocMeshSlot()
	{
		int slot;
		if (this.meshFreeSlotCount > 0)
		{
			slot = this.meshFreeSlots[--this.meshFreeSlotCount];
		}
		else
		{
			slot = this.meshNextSlot++;
			if (slot >= RawVkGpuMesher.MAX_SLOTS)
			{
				throw new IllegalStateException("too many GPU mesh slots (>" + RawVkGpuMesher.MAX_SLOTS + ")");
			}
			this.ensureArenaForSlot(slot);
		}
		return slot;
	}

	private void ensureArenaForSlot(int slot)
	{
		if (slot < this.meshArenaSlots)
		{
			return;
		}
		int newSlots = Math.max(this.meshArenaSlots * 2, slot + 1);
		RawVkDeviceBuffer old = this.meshArena;
		this.meshArena = RawVkDeviceBuffer.create(this.deviceRef.vkDevice(), RawVkRuntime.physicalDevice(),
				(long) newSlots * MESH_SLOT_RECORDS * MESH_RECORD_BYTES, MESH_ARENA_USAGE);
		this.pendingArenaCopies.add(new ArenaCopy(old, this.meshArena));
		this.meshArenaSlots = newSlots;
		LOGGER.info("[rawvk] GPU mesh record arena grown to " + newSlots + " slots ("
				+ (newSlots * MESH_SLOT_RECORDS * MESH_RECORD_BYTES / (1024 * 1024)) + " MiB)");
	}

	private void retireMeshSlot(int slot)
	{
		this.retiredMeshSlots.add(new RetiredSlot(slot, this.frameCounter + MESH_RETIRE_FRAMES));
	}

	/** Copies old arena contents into grown arenas; runs inside the frame's command buffer. */
	private void applyPendingArenaCopies(VkCommandBuffer cmd)
	{
		if (this.pendingArenaCopies.isEmpty())
		{
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			for (ArenaCopy copy : this.pendingArenaCopies)
			{
				VkBufferCopy.Buffer region = VkBufferCopy.calloc(1, stack);
				region.get(0).srcOffset(0L).dstOffset(0L).size(Math.min(copy.src.size(), copy.dst.size()));
				VK12.vkCmdCopyBuffer(cmd, copy.src.vkBuffer(), copy.dst.vkBuffer(), region);
				// chained arena growth copies (A->B, B->C, ...) need a transfer barrier so the
				// next copy reads the freshly written destination region, not stale memory
				transferToTransferBarrier(cmd);
				this.retiredMeshArenas.add(new RetiredArena(copy.src, this.frameCounter + MESH_RETIRE_FRAMES));
			}
		}
		this.pendingArenaCopies.clear();
		fullMemoryBarrier(cmd);
	}

	/** Dispatches this frame's GPU mesh jobs into allocated slots. */
	private void dispatchMeshJobs(VkCommandBuffer cmd,
			long vertShared, long frag,
			long lightMapView, long lightMapSampler, long atlasView, long atlasSampler,
			long modelTableView, long itemBuffer, long indirectBuffer, long countBuffer)
	{
		if (this.frameJobCount <= 0 || this.meshPipeline == 0L)
		{
			return;
		}
		long set = this.descriptorRing.allocateSet();
		this.descriptorRing.writeFrameBindings(set,
				vertShared, frag, lightMapView, lightMapSampler, atlasView, atlasSampler, modelTableView,
				itemBuffer, indirectBuffer, countBuffer,
				this.sceneNodeBuffers[this.currentSceneSlot].vkBuffer(),
				this.sceneWrapperBuffers[this.currentSceneSlot][0].vkBuffer(),
				this.meshArena.vkBuffer(), this.meshCountsBuffer.vkBuffer(),
				this.meshInputBuffers[this.frameSlotIndex].vkBuffer());
		VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, this.meshPipeline);
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VK12.vkCmdBindDescriptorSets(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE,
					this.pipelineLayout, 0, stack.longs(set), null);
			for (int i = 0; i < this.frameJobCount; i++)
			{
				ByteBuffer push = stack.malloc(MESH_PUSH_CONSTANT_BYTES).order(ByteOrder.nativeOrder());
				push.putInt(this.frameJobBaseWords[i]);
				push.putInt(this.frameJobSlots[i]);
				push.putInt(0);
				push.putInt(0);
				push.flip();
				VK12.vkCmdPushConstants(cmd, this.pipelineLayout, VK12.VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
				VK12.vkCmdDispatch(cmd, MESH_GROUPS_PER_JOB, 1, 1);
			}
		}
		computeToComputeBarrier(cmd);
		this.frameJobCount = 0;
		this.frameDispatched = true;
	}

	private void prepareGpuLodSelection(RenderParam renderParams)
	{
		this.useGpuLodThisFrame = false;
		GPU_LOD_ACTIVE = false;
		if (!LOD_SELECTION_ENABLED || this.failed || !this.initialised)
		{
			return;
		}
		this.prepareGpuMesh();
		if (CameraZoom.INSTANCE.magnification > CameraZoom.NOT_ZOOMED_MAGNIFICATION)
		{
			// zoomed cameras use a directional detail cone in the CPU quad tree; keep using that path
			return;
		}
		if (renderParams.renderBufferHandler == null)
		{
			return;
		}
		LodQuadTree tree = renderParams.renderBufferHandler.lodQuadTree;
		if (tree == null)
		{
			return;
		}
		if (SCENE_DIRTY)
		{
			SCENE_DIRTY = false;
			this.sceneUsable = false;
			try
			{
				this.rebuildGpuScene(renderParams, tree);
			}
			catch (Throwable t)
			{
				this.sceneUsable = false;
				LOGGER.warn("[rawvk] GPU LOD scene rebuild failed, falling back to CPU render list: " + t.getMessage());
			}
		}
		if (!this.sceneUsable)
		{
			return;
		}
		if (this.sceneIndexBuffer == 0L)
		{
			this.sceneIndexBuffer = blazeGlobalIndexBuffer();
		}
		if (DETAIL_DROP_OFF_UNIT_FIELD == null || DETAIL_DROP_OFF_LOG_BASE_FIELD == null
				|| MAX_LEAF_RENDER_DETAIL_FIELD == null || MIN_ROOT_RENDER_DETAIL_FIELD == null)
		{
			this.sceneUsable = false;
			return;
		}
		try
		{
			this.sceneDropOffUnit = DETAIL_DROP_OFF_UNIT_FIELD.getDouble(tree);
			this.sceneDropOffLogBase = DETAIL_DROP_OFF_LOG_BASE_FIELD.getDouble(tree);
			this.sceneMaxLeafDetail = MAX_LEAF_RENDER_DETAIL_FIELD.getByte(tree);
			this.sceneMinRootDetail = MIN_ROOT_RENDER_DETAIL_FIELD.getByte(tree);
		}
		catch (Throwable t)
		{
			this.sceneUsable = false;
			return;
		}
		if (Config.Client.Advanced.Graphics.Quality.useCameraPositionForQualityDropOff.get())
		{
			DhVec3d cameraPos = MC_RENDER.getCameraExactPosition();
			this.selectionPosX = (int) cameraPos.x;
			this.selectionPosZ = (int) cameraPos.z;
		}
		else
		{
			DhBlockPos2D playerBlockPos = new DhBlockPos2D(MC_CLIENT.getPlayerBlockPos());
			this.selectionPosX = playerBlockPos.x;
			this.selectionPosZ = playerBlockPos.z;
		}
		this.useGpuLodThisFrame = true;
		GPU_LOD_ACTIVE = true;
	}

	private void rebuildGpuScene(RenderParam renderParams, LodQuadTree tree)
	{
		SceneCollector collector = new SceneCollector(tree, this.meshSections);
		int rootCount = 0;
		var rootPositions = tree.rootNodePosIterator();
		while (rootPositions.hasNext())
		{
			long rootPos = rootPositions.nextLong();
			QuadNode<LodRenderSection> root = tree.tryGetNode(rootPos);
			if (root == null)
			{
				continue;
			}
			int rootIndex = collector.collect(root);
			if (collector.overflow)
			{
				throw new IllegalStateException(collector.overflowReason);
			}
			if (rootIndex >= 0)
			{
				if (rootCount >= 16)
				{
					throw new IllegalStateException("too many GPU LOD scene roots (>16)");
				}
				this.sceneRoots[rootCount++] = rootIndex;
			}
		}
		if (collector.overflow)
		{
			throw new IllegalStateException(collector.overflowReason);
		}

		this.sceneVersion++;
		int slot = Math.floorMod(this.sceneVersion, SCENE_SLOTS);
		writeInts(this.sceneNodeBuffers[slot], collector.nodeInts, collector.nodeCount * 24);
		for (int pass = 0; pass < 3; pass++)
		{
			int count = collector.wrapperCount[pass];
			writeInts(this.sceneWrapperBuffers[slot][pass], collector.wrapperInts[pass], count * 4);
			this.scenePassViews[pass] = Arrays.copyOf(collector.views[pass], count);
			this.scenePassSamplers[pass] = Arrays.copyOf(collector.samplers[pass], count);
			this.scenePassWrapperCounts[pass] = count;
		}
		this.currentSceneSlot = slot;
		this.sceneNodeCount = collector.nodeCount;
		this.sceneRootCount = rootCount;
		this.sceneIndexBuffer = collector.indexBuffer != 0L ? collector.indexBuffer : blazeGlobalIndexBuffer();
		this.sceneUsable = true;
		if (!this.sceneRebuiltOnce && collector.nodeCount > 0)
		{
			this.sceneRebuiltOnce = true;
			LOGGER.info("[rawvk] GPU LOD selection active (scene nodes=" + collector.nodeCount + ", roots=" + rootCount
					+ ", wrappers=" + collector.wrapperCount[0] + "/" + collector.wrapperCount[1] + "/" + collector.wrapperCount[2] + ")");
		}
	}

	private static void writeInts(RawVkHostBuffer buffer, int[] values, int count)
	{
		if (count <= 0)
		{
			return;
		}
		IntBuffer view = MemoryUtil.memByteBuffer(buffer.mappedPointer(), (int) buffer.size()).order(ByteOrder.nativeOrder()).asIntBuffer();
		view.put(values, 0, count);
	}

	/** The shared DH index buffer (one repeating 0,1,2,2,3,0 quad pattern); null until Blaze created it. */
	private static long blazeGlobalIndexBuffer()
	{
		try
		{
			Field field = BlazeVertexBufferWrapper.class.getDeclaredField("GLOBAL_INDEX_GPU_BUFFER");
			field.setAccessible(true);
			Object value = field.get(null);
			if (value instanceof VulkanGpuBuffer vkBuffer && !vkBuffer.isClosed())
			{
				return vkBuffer.vkBuffer();
			}
		}
		catch (Throwable ignored) { }
		return 0L;
	}

	private static final class SceneCollector
	{
		final LodQuadTree tree;
		final HashMap<Long, SectionMeshEntry> meshSections;
		final int[] nodeInts = new int[MAX_SCENE_NODES * 24];
		int nodeCount = 0;
		final int[][] wrapperInts = {
				new int[MAX_RECORD_SLOTS * 4], new int[MAX_RECORD_SLOTS * 4], new int[MAX_RECORD_SLOTS * 4] };
		final int[] wrapperCount = new int[3];
		final long[][] views = { new long[MAX_RECORD_SLOTS], new long[MAX_RECORD_SLOTS], new long[MAX_RECORD_SLOTS] };
		final long[][] samplers = { new long[MAX_RECORD_SLOTS], new long[MAX_RECORD_SLOTS], new long[MAX_RECORD_SLOTS] };
		final boolean[] coverable = new boolean[MAX_SCENE_NODES];
		long indexBuffer = 0L;
		boolean overflow = false;
		String overflowReason = "";

		SceneCollector(LodQuadTree tree, HashMap<Long, SectionMeshEntry> meshSections)
		{
			this.tree = tree;
			this.meshSections = meshSections;
		}

		/**
		 * Collects this node (if it has uploaded buffers or a renderable descendant) and its
		 * children. The returned index is -1 for nodes without any renderable content.
		 * Node flags (stored in minCorner.w): bit0 = has uploaded container, bit1 = all 4 children
		 * exist and are coverable (same "all children can render" rule LodQuadTree uses).
		 */
		int collect(QuadNode<LodRenderSection> quadNode)
		{
			LodRenderSection section = quadNode.value;
			if (section == null)
			{
				return -1;
			}
			LodBufferContainer container = section.renderBufferContainer;
			boolean hasContainer = container != null && container.buffersUploaded;

			int[] childIndices = { -1, -1, -1, -1 };
			for (int i = 0; i < 4; i++)
			{
				QuadNode<LodRenderSection> child = quadNode.getChildByIndex(i);
				if (child != null)
				{
					childIndices[i] = this.collect(child);
					if (this.overflow)
					{
						return -1;
					}
				}
			}
			boolean childrenCover = true;
			for (int i = 0; i < 4; i++)
			{
				int ci = childIndices[i];
				if (ci >= 0)
				{
					if (!this.coverable[ci]) { childrenCover = false; }
				}
				else
				{
					// LodQuadTree returns true (coverable) for out-of-bounds children
					long childPos = DhSectionPos.getChildByIndex(quadNode.sectionPos, i);
					if (!this.tree.isSectionPosInBounds(childPos)) { continue; }
					childrenCover = false;
				}
			}
			boolean hasAnyChild = childIndices[0] >= 0 || childIndices[1] >= 0 || childIndices[2] >= 0 || childIndices[3] >= 0;
			if (!hasContainer && !hasAnyChild)
			{
				return -1;
			}
			if (this.nodeCount >= MAX_SCENE_NODES)
			{
				this.overflow = true;
				this.overflowReason = "too many GPU LOD scene nodes (>" + MAX_SCENE_NODES + ")";
				return -1;
			}
			int nodeIndex = this.nodeCount++;
			long pos = quadNode.sectionPos;
			int out = nodeIndex * 24;
			this.nodeInts[out] = DhSectionPos.getCenterBlockPosX(pos);
			this.nodeInts[out + 1] = DhSectionPos.getCenterBlockPosZ(pos);
			this.nodeInts[out + 2] = DhSectionPos.getBlockWidth(pos);
			this.nodeInts[out + 3] = DhSectionPos.getDetailLevel(pos);
			this.nodeInts[out + 4] = DhSectionPos.getMinCornerBlockX(pos);
			this.nodeInts[out + 5] = DhSectionPos.getMinCornerBlockZ(pos);
			this.nodeInts[out + 6] = 0;
			this.nodeInts[out + 7] = (hasContainer ? 1 : 0) | (childrenCover ? 2 : 0);
			this.nodeInts[out + 8] = childIndices[0];
			this.nodeInts[out + 9] = childIndices[1];
			this.nodeInts[out + 10] = childIndices[2];
			this.nodeInts[out + 11] = childIndices[3];
			this.coverable[nodeIndex] = hasContainer || childrenCover;

			for (int pass = 0; pass < 3; pass++)
			{
				int first = this.wrapperCount[pass];
				int count = 0;
				if (hasContainer)
				{
					SectionMeshEntry meshEntry = this.meshSections.get(pos);
					if (meshEntry != null)
					{
						boolean passActive = pass == 0 || (pass == 1 ? meshEntry.hasNoSsao : true);
						if (passActive)
						{
							if (first + count >= MAX_RECORD_SLOTS || first + count >= GPU_MAX_ITEMS_PER_PASS)
							{
								this.overflow = true;
								this.overflowReason = "too many terrain wrappers for one pass (>" + MAX_RECORD_SLOTS + ")";
								return -1;
							}
							int slot = first + count;
							int passOffset = pass == 0 ? RawVkGpuMesher.OPAQUE_OFFSET
									: (pass == 1 ? RawVkGpuMesher.NOSSAO_OFFSET : RawVkGpuMesher.TRANSPARENT_OFFSET);
							this.wrapperInts[pass][slot * 4] = 0x80000000 | meshEntry.slot;
							this.wrapperInts[pass][slot * 4 + 1] = meshEntry.slot * MESH_SLOT_RECORDS + passOffset;
							this.wrapperInts[pass][slot * 4 + 2] = 0;
							this.wrapperInts[pass][slot * 4 + 3] = 0;
							count++;
						}
					}
					else
					{
					IDhApiVertexBufferWrapper[] wrapperList = pass == 0
							? container.getVboOpaqueWrappers()
							: (pass == 1 ? container.getVboWithoutSsaoWrappers() : container.getVboTransparentWrappers());
					if (wrapperList != null)
					{
						for (int i = 0; i < wrapperList.length; i++)
						{
							if (!(wrapperList[i] instanceof BlazeVertexBufferWrapper wrapper))
							{
								continue;
							}
							if (!wrapper.uploaded || wrapper.vertexCount == 0 || wrapper.indexCount <= 0)
							{
								continue;
							}
							BlazeTextureWrapper recordTexture = wrapper.recordTexture;
							if (recordTexture == null || recordTexture.getTexture() == null || recordTexture.getTexture().isClosed())
							{
								continue;
							}
							if (!(recordTexture.getTextureView() instanceof VulkanGpuTextureView recordView)
									|| !(recordTexture.getTextureSampler() instanceof VulkanGpuSampler recordSampler))
							{
								continue;
							}
							GpuBuffer indexObject = wrapper.getIndexGpuBuffer();
							if (!(indexObject instanceof VulkanGpuBuffer indexBuffer) || indexObject.isClosed())
							{
								continue;
							}
							if (this.indexBuffer == 0L)
							{
								this.indexBuffer = indexBuffer.vkBuffer();
							}
							else if (this.indexBuffer != indexBuffer.vkBuffer())
							{
								this.overflow = true;
								this.overflowReason = "terrain buffers use different index buffers (single IBO expected)";
								return -1;
							}
							if (first + count >= MAX_RECORD_SLOTS || first + count >= GPU_MAX_ITEMS_PER_PASS)
							{
								this.overflow = true;
								this.overflowReason = "too many terrain wrappers for one pass (>" + MAX_RECORD_SLOTS + ")";
								return -1;
							}
							int slot = first + count;
							this.wrapperInts[pass][slot * 4] = wrapper.indexCount;
							this.views[pass][slot] = recordView.vkImageView();
							this.samplers[pass][slot] = recordSampler.vkSampler();
							count++;
						}
					}
					}
				}
				this.wrapperCount[pass] += count;
				this.nodeInts[out + 12 + pass * 4] = first;
				this.nodeInts[out + 13 + pass * 4] = count;
				this.nodeInts[out + 14 + pass * 4] = 0;
				this.nodeInts[out + 15 + pass * 4] = 0;
			}
			return nodeIndex;
		}
	}

	private void pushCullConstants(VkCommandBuffer cmd, int passBase, int passCount, int countIndex, boolean compact, MemoryStack stack)
	{
		ByteBuffer pushConstants = stack.malloc(112).order(ByteOrder.nativeOrder());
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

	private static void computeToComputeBarrier(VkCommandBuffer commandBuffer)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default();
			barrier.srcStageMask(VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
			barrier.srcAccessMask(VK12.VK_ACCESS_SHADER_WRITE_BIT);
			barrier.dstStageMask(VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
			barrier.dstAccessMask(VK12.VK_ACCESS_SHADER_READ_BIT);
			VkDependencyInfo dependency = VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(barrier);
			KHRSynchronization2.vkCmdPipelineBarrier2KHR(commandBuffer, dependency);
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

	private static void transferToTransferBarrier(VkCommandBuffer commandBuffer)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default();
			barrier.srcStageMask(VK12.VK_PIPELINE_STAGE_TRANSFER_BIT);
			barrier.srcAccessMask(VK12.VK_ACCESS_TRANSFER_WRITE_BIT);
			barrier.dstStageMask(VK12.VK_PIPELINE_STAGE_TRANSFER_BIT);
			barrier.dstAccessMask(VK12.VK_ACCESS_TRANSFER_READ_BIT);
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
			barrier.dstStageMask(VK12.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK12.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT);
			barrier.dstAccessMask(VK12.VK_ACCESS_INDIRECT_COMMAND_READ_BIT | VK12.VK_ACCESS_SHADER_READ_BIT);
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
		if (this.selectPipeline != 0L) { VK12.vkDestroyPipeline(vk, this.selectPipeline, null); this.selectPipeline = 0L; }
		if (this.cullGpuPipeline != 0L) { VK12.vkDestroyPipeline(vk, this.cullGpuPipeline, null); this.cullGpuPipeline = 0L; }
		if (this.meshPipeline != 0L) { VK12.vkDestroyPipeline(vk, this.meshPipeline, null); this.meshPipeline = 0L; }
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
				for (int i = 0; i < SCENE_SLOTS; i++)
				{
					if (this.sceneNodeBuffers[i] != null) { this.sceneNodeBuffers[i].destroy(); this.sceneNodeBuffers[i] = null; }
					for (int pass = 0; pass < 3; pass++)
					{
						if (this.sceneWrapperBuffers[i][pass] != null) { this.sceneWrapperBuffers[i][pass].destroy(); this.sceneWrapperBuffers[i][pass] = null; }
					}
				}
				// Stage 4b GPU mesh resources
				if (this.meshCountsBuffer != null) { this.meshCountsBuffer.destroy(); this.meshCountsBuffer = null; }
				for (int i = 0; i < FRAME_SLOTS; i++)
				{
					if (this.meshInputBuffers[i] != null) { this.meshInputBuffers[i].destroy(); this.meshInputBuffers[i] = null; }
				}
				if (this.meshArena != null) { this.meshArena.destroy(); this.meshArena = null; }
				for (RetiredArena ra : this.retiredMeshArenas) { try { ra.buffer.destroy(); } catch (Throwable ignored) { } }
				this.retiredMeshArenas.clear();
				for (ArenaCopy copy : this.pendingArenaCopies)
				{
					try { copy.src.destroy(); } catch (Throwable ignored) { }
					try { copy.dst.destroy(); } catch (Throwable ignored) { }
				}
				this.pendingArenaCopies.clear();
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
		GPU_LOD_ACTIVE = false;
		this.useGpuLodThisFrame = false;
		this.sceneUsable = false;
		this.sceneRebuiltOnce = false;
		this.sceneNodeCount = 0;
		this.sceneRootCount = 0;
		this.sceneIndexBuffer = 0L;
		this.meshArenaSlots = 0;
		this.meshNextSlot = 0;
		this.meshFreeSlotCount = 0;
		this.frameJobCount = 0;
		this.frameDispatched = true;
		this.carryJobs.clear();
		this.carryJobSlots.clear();
		this.meshSections.clear();
		this.retiredMeshSlots.clear();
		RawVkGpuMesher.clearAll();
		this.sceneVersion = 0;
		this.currentSceneSlot = 0;
		for (int pass = 0; pass < 3; pass++)
		{
			this.scenePassViews[pass] = new long[0];
			this.scenePassSamplers[pass] = new long[0];
			this.scenePassWrapperCounts[pass] = 0;
		}
		SCENE_DIRTY = true;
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
