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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.concurrent.ConcurrentLinkedQueue;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTDescriptorHeap;
import org.lwjgl.vulkan.EXTMeshShader;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkBufferViewCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkGraphicsPipelineCreateInfo;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceMeshShaderPropertiesEXT;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkPhysicalDeviceSubgroupSizeControlProperties;
import org.lwjgl.vulkan.VkPipelineColorBlendAttachmentState;
import org.lwjgl.vulkan.VkPipelineColorBlendStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineCreateFlags2CreateInfo;
import org.lwjgl.vulkan.VkPipelineDepthStencilStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDynamicStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineInputAssemblyStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineMultisampleStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRenderingCreateInfoKHR;
import org.lwjgl.vulkan.VkPipelineRasterizationStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageRequiredSubgroupSizeCreateInfo;
import org.lwjgl.vulkan.VkPipelineVertexInputStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineViewportStateCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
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
 * (same formula as LodQuadTree.calcExpectedDetailLevel, including the zoom detail cone), and emits the per-pass
 * draw items itself. The cull compute then reads the GPU-produced item count. The CPU render
 * list / per-frame item building is bypassed while this path is active.
 * Falls back to RawVkDhTerrainRenderer / Blaze on failure, and to the Stage 3 per-frame CPU
 * item list when GPU LOD selection is disabled or not usable.
 */
public final class RawVkGpuTerrainRenderer implements IDhApiTerrainRenderer
{
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	public static final RawVkGpuTerrainRenderer INSTANCE = new RawVkGpuTerrainRenderer();

	private static final String GPU_SPV = "/assets/rawvk/shaders/rawvk/terrain_gpu.spv";
	private static final String GPU_NODISCARD_SPV = "/assets/rawvk/shaders/rawvk/terrain_gpu_nodiscard.spv";
	private static final String MESH_SHADER_SPV = "/assets/rawvk/shaders/rawvk/terrain_meshlet.spv";
	private static final String CULL_SPV = "/assets/rawvk/shaders/rawvk/terrain_cull.spv";
	private static final String SELECT_SPV = "/assets/rawvk/shaders/rawvk/terrain_select.spv";
	private static final String TRANS_SORT_SPV = "/assets/rawvk/shaders/rawvk/terrain_trans_sort.spv";
	private static final String CULL_GPU_SPV = "/assets/rawvk/shaders/rawvk/terrain_cull_gpu.spv";
	private static final String MESH_SPV = "/assets/rawvk/shaders/rawvk/terrain_mesh.spv";
	private static final String MESH_BOX_SPV = "/assets/rawvk/shaders/rawvk/terrain_mesh_box.spv";
	private static final String MESH_MODEL_SPV = "/assets/rawvk/shaders/rawvk/terrain_mesh_model.spv";
	private static final String HZB_SPV = "/assets/rawvk/shaders/rawvk/terrain_hzb.spv";
	private static final boolean ENABLED = !"false".equals(System.getProperty("rawvk.terrain", "true"));
	/** Measurement-only: bind a no-discard opaque fragment pipeline (-Drawvk.noDiscardOpaque=true) to gauge early-Z headroom. */
	private static final boolean NO_DISCARD_OPAQUE = Boolean.getBoolean("rawvk.noDiscardOpaque");
	/** GPU-driven culling is enabled by default on capable hardware; -Drawvk.gpuCull=false disables it. */
	private static final boolean GPU_CULL_ENABLED = !"false".equals(System.getProperty("rawvk.gpuCull", "true"));
	/** Hierarchical-Z occlusion culling (previous-frame opaque depth pyramid); -Drawvk.hzb=false disables it. */
	private static final boolean HZB_ENABLED = !"false".equals(System.getProperty("rawvk.hzb", "true"));
	/** Max per-frame camera translation/rotation while reusing the previous frame's HZB on OPAQUE. */
	private static final float HZB_REPROJ_MAX_TRANSLATION = 1.0f;
	private static final float HZB_REPROJ_MIN_COS = (float) Math.cos(Math.toRadians(3.0));
	/** GPU LOD selection (compute quad-tree traversal) is on by default; -Drawvk.gpuLodSelect=false falls back to the CPU render list. */
	private static final boolean LOD_SELECTION_ENABLED = !"false".equals(System.getProperty("rawvk.gpuLodSelect", "true"));
	/** GPU meshing (compute quad generation) is on by default; -Drawvk.gpuMesh=false falls back to CPU ColumnRenderBufferBuilder. */
	private static final boolean GPU_MESH_ENABLED = !"false".equals(System.getProperty("rawvk.gpuMesh", "true"));
	/** VK_EXT_mesh_shader terrain draw path (default on; -Drawvk.meshShader=false falls back to the indexed vertex path). */
	private static final boolean MESH_SHADER_ENABLED = !"false".equalsIgnoreCase(System.getProperty("rawvk.meshShader", "true"));
	/** Incremental GPU scene updates; -Drawvk.incrementalScene=false rebuilds the full scene on every change. */
	private static final boolean INCREMENTAL_SCENE_ENABLED = !"false".equals(System.getProperty("rawvk.incrementalScene", "true"));
	private static final boolean VALIDATE_SCENE = Boolean.getBoolean("rawvk.validateScene");
	/** Optional HZB cull statistics (atomic counters in count buffer words 6..14); -Drawvk.hzbStats=true. */
	private static final boolean HZB_STATS = Boolean.getBoolean("rawvk.hzbStats");
	private static final boolean MESH_CULL_STATS = Boolean.getBoolean("rawvk.meshStats");
	/** Log client frame gaps above the threshold with DH context (-Drawvk.frameSpikes=true). */
	private static final boolean FRAME_SPIKE_LOG = Boolean.getBoolean("rawvk.frameSpikes");
	private static final double FRAME_SPIKE_MS = Double.parseDouble(System.getProperty("rawvk.frameSpikeMs", "25"));
	private long lastOpaqueFrameNs = 0L;
	private long lastOpaqueRenderNs = 0L;
	private long frameOtherPassesNs = 0L;
	private long lastGcCount = 0L;
	private long lastGcTimeMs = 0L;
	private static final java.util.concurrent.atomic.AtomicLong GC_PAUSE_COUNT = new java.util.concurrent.atomic.AtomicLong();
	private static final java.util.concurrent.atomic.AtomicLong GC_PAUSE_MS = new java.util.concurrent.atomic.AtomicLong();
	private static volatile long lastClientTickNs = 0L;
	static
	{
		if (FRAME_SPIKE_LOG) { initGcPauseListener(); }
	}
	public static void reportClientTickNs(long ns) { lastClientTickNs = ns; }
	private static void initGcPauseListener()
	{
		try
		{
			for (java.lang.management.GarbageCollectorMXBean bean : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans())
			{
				String name = bean.getName();
				if (name != null && name.toLowerCase(java.util.Locale.ROOT).contains("concurrent")) { continue; }
				if (!(bean instanceof javax.management.NotificationEmitter)) { continue; }
				((javax.management.NotificationEmitter) bean).addNotificationListener((notification, handback) -> {
					if (!com.sun.management.GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION.equals(notification.getType())) { return; }
					try
					{
						com.sun.management.GarbageCollectionNotificationInfo info = com.sun.management.GarbageCollectionNotificationInfo.from(
								(javax.management.openmbean.CompositeData) notification.getUserData());
						GC_PAUSE_COUNT.incrementAndGet();
						GC_PAUSE_MS.addAndGet(Math.max(0L, info.getGcInfo().getDuration()));
					}
					catch (Throwable ignored) { }
				}, null, null);
			}
		}
		catch (Throwable ignored) { }
	}
	/** Long-flight investigation debug dumps; -Drawvk.flightDebug=true. */
	private static final boolean FLIGHT_DEBUG = Boolean.getBoolean("rawvk.flightDebug");
	/** Bound the GPU transparent indirect draw by the select count instead of zeroing trailing commands; -Drawvk.transIndirectCount=false restores the old path. */
	private static final boolean TRANS_INDIRECT_COUNT = !"false".equals(System.getProperty("rawvk.transIndirectCount", "true"));
	/** Bitonic-sort transparent draw items far->near after the parallel select; -Drawvk.transSelectSort=false skips the sort. */
	private static final boolean TRANS_SELECT_SORT = !"false".equals(System.getProperty("rawvk.transSelectSort", "true"));
	private static final int VERTEX_STAGE = 0x00000001;
	private static final int FRAGMENT_STAGE = 0x00000010;
	private static final int MAX_ITEMS = 65536;
	private static final int GPU_MAX_ITEMS_PER_PASS = 16384;
	private static final int MAX_SCENE_NODES = 16384;
	// Root list is CPU-side validation metadata (terrain_select walks parent links, not roots);
	// world load can transiently produce many roots before the quad tree settles.
	private static final int MAX_SCENE_ROOTS = 64;
	private static final int SCENE_SLOTS = 4;
	private static final int SCENE_NODE_BYTES = 96;
	private static final int SCENE_WRAPPER_BYTES = 16;
	private static final int SCENE_NODE_WORDS = 24;
	private static final int SCENE_WRAPPER_WORDS = 4;
	private static final int SELECT_PUSH_DATA_BYTES = 184;
	private static final int CULL_PUSH_DATA_BYTES = 232;
	private static final int HZB_PUSH_DATA_BYTES = 48;
	private static final int MESH_PUSH_DATA_BYTES = 40;
	private static final int TERRAIN_ROOT_BYTES = 232;
	private static final int MESH_THREADS_PER_JOB = 4096;
	private static final int MESH_GROUPS_PER_JOB = MESH_THREADS_PER_JOB / 64;
	private static final int MESH_RECORD_BYTES = 32;
	private static final int MESH_ARENA_USAGE = VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
			| VK12.VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK12.VK_BUFFER_USAGE_TRANSFER_DST_BIT;
	private static final int MESH_COUNTS_WORDS = RawVkGpuMesher.MESH_COUNTS_WORDS;
	private static final int MESH_INPUT_ARENA_BYTES = RawVkGpuMesher.INPUT_ARENA_BYTES;
	private static final int MESH_MAX_JOBS_PER_FRAME = 16;
	/** Per-frame GPU mesh job dispatch cap; lower values smooth load bursts (-Drawvk.meshJobsPerFrame=N). */
	private static final int MESH_JOBS_PER_FRAME = Math.max(1, Math.min(MESH_MAX_JOBS_PER_FRAME, Integer.getInteger("rawvk.meshJobsPerFrame", 16)));
	private static final int MESH_RETIRE_FRAMES = 5; // FRAME_SLOTS (4) + 1
	private static final int MESH_STATS_DELAY = 3; // settled after two submissions in flight
	private static final int MESH_PAGE_RECORDS = RawVkGpuMesher.PAGE_RECORDS;
	private static final int MESH_SLOT_PAGES = RawVkGpuMesher.SLOT_PAGES;
	private static final int MESH_SLAB_PAGES = RawVkGpuMesher.SLAB_PAGES;
	private static final int MESH_PAGE_TABLE_BASE_WORD = RawVkGpuMesher.PAGE_TABLE_BASE_WORD;
	private static final int MESH_JOB_TABLE_BASE_WORD = RawVkGpuMesher.JOB_TABLE_BASE_WORD;
	private static final int[] MESH_PASS_PAGES = {
			RawVkGpuMesher.OPAQUE_PAGES, RawVkGpuMesher.NOSSAO_PAGES, RawVkGpuMesher.TRANSPARENT_PAGES };
	private static final int[] MESH_PASS_PAGE_OFFSET = {
			0, RawVkGpuMesher.OPAQUE_PAGES, RawVkGpuMesher.OPAQUE_PAGES + RawVkGpuMesher.NOSSAO_PAGES };
	private static final int[] MESH_PASS_MAX_RECORDS = {
			RawVkGpuMesher.OPAQUE_MAX_RECORDS, RawVkGpuMesher.NOSSAO_MAX_RECORDS, RawVkGpuMesher.TRANSPARENT_MAX_RECORDS };
	private static final int DRAW_ITEM_BYTES = 48;
	private static final int INDIRECT_STRIDE = 20;
	private static final int FRAME_SLOTS = 4;
	private static final int MAX_RECORD_SLOTS = 8192;
	// Static storage descriptors (~33) + one per mesh slab (MAX_SLABS) + retired-slab/model-table churn headroom.
	private static final int HEAP_STORAGE_BUFFERS = RawVkGpuMesher.MAX_SLABS + 128;
	// CPU fallback record textures only (GPU meshing uses storage-buffer records); keep the
	// static reservation under a possible 1 MiB maxResourceHeapSize on RADV.
	private static final int HEAP_SAMPLED_IMAGES = 3 * 4096 + 8;
	private static final int HEAP_SAMPLERS = 16;

	private static final IMinecraftClientWrapper MC_CLIENT = SingletonInjector.INSTANCE.get(IMinecraftClientWrapper.class);
	private static final IMinecraftRenderWrapper MC_RENDER = SingletonInjector.INSTANCE.get(IMinecraftRenderWrapper.class);

	private static final DhVec3f MODEL_POS = new DhVec3f();
	private static final DhApiBeforeBufferRenderEvent.EventParam BEFORE_BUFFER_RENDER_EVENT_PARAM = new DhApiBeforeBufferRenderEvent.EventParam();

	private static final float[] JOML_TRANSPOSE_ARRAY = new float[16];
	private static final Matrix4f WORLD_VIEW_MATRIX = new Matrix4f();
	private static final Matrix4f WORLD_VIEW_PROJ_MATRIX = new Matrix4f();
	private static final float[] FRUSTUM_PLANES = new float[24];
	private static final Vector4f FRUSTUM_PLANE_SCRATCH = new Vector4f();
	private static final Field DETAIL_DROP_OFF_UNIT_FIELD;
	private static final Field DETAIL_DROP_OFF_LOG_BASE_FIELD;
	private static final Field MAX_LEAF_RENDER_DETAIL_FIELD;
	private static final Field MIN_ROOT_RENDER_DETAIL_FIELD;
	static
	{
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
	/** queues one section pos for an incremental GPU scene update (called from any thread). */
	public static void markSectionChanged(long pos) { SCENE_EVENTS.add(Long.valueOf(pos)); }

	private int frameIndexMod8 = 0;
	private int frameCounter = 0;
	private int gpuFeatureCheck = 0;

	private boolean initialised = false;
	private boolean failed = false;
	private VulkanDevice deviceRef = null;
	private DescriptorHeap resourceHeap = null;
	private DescriptorHeap samplerHeap = null;
	private final RawVkHostBuffer[] itemBuffers = new RawVkHostBuffer[FRAME_SLOTS];
	private final RawVkHostBuffer[] indirectBuffers = new RawVkHostBuffer[FRAME_SLOTS];
	private final RawVkHostBuffer[] countBuffers = new RawVkHostBuffer[FRAME_SLOTS];
	private RawVkHostBuffer meshInputArenaBuffer = null;
	private int meshInputArenaHandle = -1;

	private long opaquePipeline = 0L;
	private long noDiscardOpaquePipeline = 0L;
	private long transparentPipeline = 0L;
	private long meshOpaquePipeline = 0L;
	private long meshTransparentPipeline = 0L;
	private boolean meshShaderUsable = false;
	private long computePipeline = 0L;
	private long selectPipeline = 0L;
	private long transSortPipeline = 0L;
	private long cullGpuPipeline = 0L;
	private int colorFormat = 0;
	private int depthFormat = 0;

	private int currentWidth = 0;
	private int currentHeight = 0;

	private final RawVkModelTableMirror modelTableMirror = new RawVkModelTableMirror();

	// per-frame CPU build state
	private int frameSlotIndex = 0;
	private int frameItemCount = 0;
	private long frameIndexBuffer = 0L;
	private boolean frameIndexBufferValid = true;

	// Stage 4 GPU LOD selection scene (built on the render thread when uploads change)
	private final RawVkHostBuffer[] sceneNodeBuffers = new RawVkHostBuffer[SCENE_SLOTS];
	private final RawVkHostBuffer[][] sceneWrapperBuffers = new RawVkHostBuffer[SCENE_SLOTS][3];
	private int sceneVersion = 0;
	private int currentSceneSlot = 0;
	private boolean sceneUsable = false;
	private final HashSet<String> sceneLimitWarnings = new HashSet<>();

	private void warnSceneLimit(String key, String message)
	{
		if (this.sceneLimitWarnings.add(key))
		{
			LOGGER.warn("[rawvk] GPU LOD scene limit exceeded (" + message + "); rendering partial scene");
		}
	}
	private boolean sceneRebuiltOnce = false;
	private int sceneNodeCount = 0;
	private int sceneRootCount = 0;
	private final int[] sceneRoots = new int[MAX_SCENE_ROOTS];
	private long sceneIndexBuffer = 0L;
	private boolean useGpuLodThisFrame = false;
	// canonical host scene state for incremental updates (stable node slots + wrapper ranges)
	private static final ConcurrentLinkedQueue<Long> SCENE_EVENTS = new ConcurrentLinkedQueue<>();
	private final int[] sceneNodeWords = new int[MAX_SCENE_NODES * SCENE_NODE_WORDS];
	/** Reused across scene rebuilds to avoid repeated ~2.2 MiB humongous allocations. */
	private final SceneCollector sceneCollector = new SceneCollector();
	private final long[] sceneNodePositions = new long[MAX_SCENE_NODES];
	private final boolean[] sceneNodeAllocated = new boolean[MAX_SCENE_NODES];
	private final Long2IntOpenHashMap sceneNodeByPos = new Long2IntOpenHashMap();
	private final int[] sceneNodeFree = new int[MAX_SCENE_NODES];
	private int sceneNodeFreeCount = 0;
	private int sceneNodeHighWater = 0;
	private int sceneNodeUsedCount = 0;
	private final int[][] sceneWrapperWords = {
			new int[MAX_RECORD_SLOTS * SCENE_WRAPPER_WORDS],
			new int[MAX_RECORD_SLOTS * SCENE_WRAPPER_WORDS],
			new int[MAX_RECORD_SLOTS * SCENE_WRAPPER_WORDS] };
	private final int[] sceneWrapperBump = new int[3];
	@SuppressWarnings("unchecked")
	private final ArrayList<int[]>[] sceneWrapperFree = new ArrayList[] { new ArrayList<>(), new ArrayList<>(), new ArrayList<>() };
	private final int[] sceneNodeScratch = new int[SCENE_NODE_WORDS];
	private long sceneFullRebuilds = 0L;
	private long sceneRebuildsInWindow = 0L;
	private long sceneRebuildNsInWindow = 0L;
	private long sceneRebuildMaxNsInWindow = 0L;
	private long sceneIncrementalUpdates = 0L;
	private long sceneEventsApplied = 0L;
	private int sceneHzbFrames = 0;
	private final long[] hzbStatsTotals = new long[17];
	private final long[] hzbQuadTotals = new long[3];
	private long meshCulledQuads = 0L;
	private int hzbStatsFrames = 0;
	private int sceneTreeCenterX = Integer.MIN_VALUE;
	private int sceneTreeCenterZ = Integer.MIN_VALUE;
	private int sceneTreeDiameter = -1;
	private int sceneTreeRootDetail = -1;
	private int flightGpuCaptureFrame = -1;
	private int flightGpuCaptureSlot = -1;
	private String flightGpuDumpPath = null;

	// persistent descriptor caches (device-local descriptor heap)
	private RawVkDescriptorCache.StorageSlot modelTableSlot = null;
	private RawVkDescriptorCache.ImageSlot lightMapSlot = null;
	private RawVkDescriptorCache.ImageSlot atlasSlot = null;
	private RawVkDescriptorCache.SamplerSlot lightMapSamplerSlot = null;
	private RawVkDescriptorCache.SamplerSlot atlasSamplerSlot = null;
	private RawVkDescriptorCache.ImageSlot depthSlot = null;
	private RawVkDescriptorCache.RecordTextureCache recordTextureCache = null;
	private int[] itemHandles = null;
	private int[] indirectHandles = null;
	private int[] countHandles = null;
	private int[] sceneNodeHandles = null;
	private int[][] sceneWrapperHandles = null;
	private int meshCountsHandle = -1;
	private RawVkGpuTimestamps timestamps = null;
	private int timestampSlot = -1;
	private boolean timestampSlotReset = false;

	// HZB occlusion culling state (render thread only)
	private RawVkDeviceBuffer hzbBuffer = null;
	private int hzbHandle = -1;
	private int hzbWidth = 0;
	private int hzbHeight = 0;
	private int hzbLevelCount = 0;
	private int hzbBuiltFrame = -1;
	private int cullPassIndex = 0;
	private final float[] hzbPrevViewProj = new float[16];
	private final float[] hzbCurrentViewProj = new float[16];
	private final float[] hzbPrevView = new float[16];
	private final float[] hzbCurrentView = new float[16];
	private float frameCamX = 0f;
	private float frameCamY = 0f;
	private float frameCamZ = 0f;
	private float hzbPrevCamX = 0f;
	private float hzbPrevCamY = 0f;
	private float hzbPrevCamZ = 0f;
	private boolean hzbPrevViewProjValid = false;
	private final int[] hzbLevelW = new int[32];
	private final int[] hzbLevelH = new int[32];
	private final int[] hzbLevelOffset = new int[32];
	private final ArrayList<RetiredHzb> retiredHzb = new ArrayList<>();

	// Stage 4b GPU meshing state (render thread only)
	private long meshPipeline = 0L;
	private long meshBoxPipeline = 0L;
	private long meshModelPipeline = 0L;
	private long hzbPipeline = 0L;
	private final RawVkDeviceBuffer[] meshSlabs = new RawVkDeviceBuffer[RawVkGpuMesher.MAX_SLABS];
	private final int[] meshSlabHandles = new int[RawVkGpuMesher.MAX_SLABS];
	private final int[] meshSlabUsedPages = new int[RawVkGpuMesher.MAX_SLABS];
	private final int[] meshSlabFreeFrame = new int[RawVkGpuMesher.MAX_SLABS];
	private int meshSlabCount = 0;
	private RawVkHostBuffer meshSlabHandleBuffer = null;
	private int meshSlabTableHandle = -1;
	/** Free page runs (sorted by start, coalesced within each slab) for the mesh record arena. */
	private final int[] meshFreeRunStart = new int[RawVkGpuMesher.MAX_PAGES];
	private final int[] meshFreeRunLen = new int[RawVkGpuMesher.MAX_PAGES];
	private final boolean[] meshPageAllocated = new boolean[RawVkGpuMesher.MAX_PAGES];
	private int meshFreeRunCount = 0;
	private int meshFreePageCount = 0;
	private int meshPageAssigned = 0;
	private int meshPagePeakAssigned = 0;
	private final int[] meshSlotScratchPages = new int[MESH_SLOT_PAGES];
	private final int[] slotPageAlloc = new int[RawVkGpuMesher.MAX_SLOTS * 3];
	private boolean meshAllocFailLogged = false;
	private boolean meshSlotFailLogged = false;
	private boolean drawItemLimitWarned = false;
	private RawVkHostBuffer meshCountsBuffer = null;
	private final int[] meshFreeSlots = new int[RawVkGpuMesher.MAX_SLOTS];
	private int meshFreeSlotCount = 0;
	private int meshNextSlot = 0;
	private final ArrayList<RetiredSlot> retiredMeshSlots = new ArrayList<>();
	private final ArrayList<RetiredSlab> retiredMeshSlabs = new ArrayList<>();
	private final Long2ObjectOpenHashMap<SectionMeshEntry> meshSections = new Long2ObjectOpenHashMap<>();
	private final RawVkGpuMesher.GpuMeshJob[] frameJobRefs = new RawVkGpuMesher.GpuMeshJob[MESH_MAX_JOBS_PER_FRAME];
	private final int[] frameJobSlots = new int[MESH_MAX_JOBS_PER_FRAME];
	private final int[] frameJobBaseWords = new int[MESH_MAX_JOBS_PER_FRAME];
	private int frameJobCount = 0;
	private boolean frameDispatched = true;
	private final ArrayList<RawVkGpuMesher.GpuMeshJob> carryJobs = new ArrayList<>();
	private final ArrayList<Integer> carryJobSlots = new ArrayList<>();
	// GPU mesh record statistics (read from the host-visible counts buffer once a job is settled)
	private final int[] slotDispatchFrame = new int[RawVkGpuMesher.MAX_SLOTS];
	private final boolean[] slotStatsRead = new boolean[RawVkGpuMesher.MAX_SLOTS];
	/** Slots dispatched recently whose live record stats have not been read yet (at most a few frames' worth). */
	private final java.util.ArrayDeque<Integer> pendingStatsSlots = new java.util.ArrayDeque<>();
	private final long[] meshCountPeaks = new long[3];
	private final long[] meshCountTotals = new long[3];
	private long meshSlotsCounted = 0L;
	private long meshCapHits = 0L;
	private long meshOverflowRecords = 0L;
	private int meshLostReported = 0;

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
	private static final class RetiredSlab
	{
		final int slabIndex;
		final RawVkDeviceBuffer buffer;
		final long freeFrame;
		RetiredSlab(int slabIndex, RawVkDeviceBuffer buffer, long freeFrame)
		{ this.slabIndex = slabIndex; this.buffer = buffer; this.freeFrame = freeFrame; }
	}
	private static final class RetiredHzb
	{
		final RawVkDeviceBuffer buffer;
		final int freeFrame;
		RetiredHzb(RawVkDeviceBuffer buffer, int freeFrame) { this.buffer = buffer; this.freeFrame = freeFrame; }
	}
	private int selectionPosX = 0;
	private int selectionPosZ = 0;
	private double sceneDropOffUnit = 128.0;
	private double sceneDropOffLogBase = 1.0;
	private int sceneMaxLeafDetail = 0;
	private int sceneMinRootDetail = 0;
	// zoom detail cone (CameraZoom), mirrored by terrain_select.slang's expectedDetailFor
	private float sceneZoomMagnification = 1.0f;
	private float sceneZoomConeTanHalfAngle = 0.0f;
	private float sceneZoomLookDirX = 0.0f;
	private float sceneZoomLookDirZ = 0.0f;
	private float sceneZoomMaxViewDistance = Float.MAX_VALUE;
	private LodQuadTree flightDebugTree;
	private int lastWorldMinY = 0;
	private int lastWorldMaxY = 0;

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
		if (this.deviceRef != null && this.deviceRef != device)
		{
			this.release();
		}
		VkDevice vk = device.vkDevice();
		VkPhysicalDevice physicalDevice = RawVkRuntime.physicalDevice();
		if (physicalDevice == null)
		{
			throw new IllegalStateException("rawvk physical device not captured");
		}
		this.deviceRef = device;
		this.resourceHeap = DescriptorHeap.createResource(vk, physicalDevice, 0,
				HEAP_STORAGE_BUFFERS, HEAP_SAMPLED_IMAGES);
		this.samplerHeap = DescriptorHeap.createSampler(vk, physicalDevice, HEAP_SAMPLERS);
		this.modelTableSlot = new RawVkDescriptorCache.StorageSlot();
		this.lightMapSlot = new RawVkDescriptorCache.ImageSlot(VK12.VK_IMAGE_LAYOUT_GENERAL);
		this.atlasSlot = new RawVkDescriptorCache.ImageSlot(VK12.VK_IMAGE_LAYOUT_GENERAL);
		this.lightMapSamplerSlot = new RawVkDescriptorCache.SamplerSlot();
		this.atlasSamplerSlot = new RawVkDescriptorCache.SamplerSlot();
		this.depthSlot = new RawVkDescriptorCache.ImageSlot(VK12.VK_IMAGE_LAYOUT_GENERAL);
		this.recordTextureCache = new RawVkDescriptorCache.RecordTextureCache();
		this.itemHandles = new int[FRAME_SLOTS];
		this.indirectHandles = new int[FRAME_SLOTS];
		this.countHandles = new int[FRAME_SLOTS];
		this.sceneNodeHandles = new int[SCENE_SLOTS];
		this.sceneWrapperHandles = new int[SCENE_SLOTS][3];
		for (int i = 0; i < FRAME_SLOTS; i++)
		{
			this.itemBuffers[i] = RawVkHostBuffer.create(vk, physicalDevice,
					(long)MAX_ITEMS * DRAW_ITEM_BYTES, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			this.indirectBuffers[i] = RawVkHostBuffer.create(vk, physicalDevice,
					(long)MAX_ITEMS * INDIRECT_STRIDE, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK12.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT);
			this.countBuffers[i] = RawVkHostBuffer.create(vk, physicalDevice,
					128L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK12.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT);
			MemoryUtil.memSet(this.countBuffers[i].mappedPointer(), 0, this.countBuffers[i].size());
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
		SCENE_EVENTS.clear();
		this.resetSceneCanonical();
		this.sceneUsable = false;
		this.sceneRebuiltOnce = false;
		this.useGpuLodThisFrame = false;
		GPU_LOD_ACTIVE = false;
		this.meshCountsBuffer = RawVkHostBuffer.create(vk, physicalDevice,
				(long) MESH_COUNTS_WORDS * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK12.VK_BUFFER_USAGE_TRANSFER_DST_BIT);
		MemoryUtil.memSet(this.meshCountsBuffer.mappedPointer(), 0, (long) MESH_COUNTS_WORDS * 4L);
		this.meshSlabHandleBuffer = RawVkHostBuffer.create(vk, physicalDevice,
				(long) RawVkGpuMesher.MAX_SLABS * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		MemoryUtil.memSet(this.meshSlabHandleBuffer.mappedPointer(), 0, (long) RawVkGpuMesher.MAX_SLABS * 4L);
		this.meshSlabTableHandle = this.resourceHeap.createStorageBuffer(vk,
				this.meshSlabHandleBuffer.deviceAddress(), this.meshSlabHandleBuffer.size());
		java.util.Arrays.fill(this.meshSlabs, null);
		java.util.Arrays.fill(this.meshSlabHandles, -1);
		java.util.Arrays.fill(this.meshSlabUsedPages, 0);
		java.util.Arrays.fill(this.meshSlabFreeFrame, 0);
		java.util.Arrays.fill(this.slotPageAlloc, 0);
		this.retiredMeshSlabs.clear();
		this.meshSlabCount = 0;
		this.meshFreeRunCount = 0;
		this.meshFreePageCount = 0;
		java.util.Arrays.fill(this.meshPageAllocated, false);
		this.meshPageAssigned = 0;
		this.meshPagePeakAssigned = 0;
		this.meshAllocFailLogged = false;
		this.meshSlotFailLogged = false;
		this.drawItemLimitWarned = false;
		this.meshInputArenaBuffer = RawVkHostBuffer.create(vk, physicalDevice,
				MESH_INPUT_ARENA_BYTES, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		this.meshInputArenaHandle = this.resourceHeap.createStorageBuffer(vk,
				this.meshInputArenaBuffer.deviceAddress(), this.meshInputArenaBuffer.size());
		RawVkGpuMesher.initInputArena(this.meshInputArenaBuffer.mappedPointer(), MESH_INPUT_ARENA_BYTES);
		for (int i = 0; i < FRAME_SLOTS; i++)
		{
			this.itemHandles[i] = this.resourceHeap.createStorageBuffer(vk,
					this.itemBuffers[i].deviceAddress(), this.itemBuffers[i].size());
			this.indirectHandles[i] = this.resourceHeap.createStorageBuffer(vk,
					this.indirectBuffers[i].deviceAddress(), this.indirectBuffers[i].size());
			this.countHandles[i] = this.resourceHeap.createStorageBuffer(vk,
					this.countBuffers[i].deviceAddress(), this.countBuffers[i].size());
		}
		for (int i = 0; i < SCENE_SLOTS; i++)
		{
			this.sceneNodeHandles[i] = this.resourceHeap.createStorageBuffer(vk,
					this.sceneNodeBuffers[i].deviceAddress(), this.sceneNodeBuffers[i].size());
			for (int pass = 0; pass < 3; pass++)
			{
				this.sceneWrapperHandles[i][pass] = this.resourceHeap.createStorageBuffer(vk,
						this.sceneWrapperBuffers[i][pass].deviceAddress(), this.sceneWrapperBuffers[i][pass].size());
			}
		}
		this.meshCountsHandle = this.resourceHeap.createStorageBuffer(vk,
				this.meshCountsBuffer.deviceAddress(), this.meshCountsBuffer.size());
		this.timestamps = new RawVkGpuTimestamps(vk, device.getDeviceInfo().timestampPeriod());
		this.timestampSlot = -1;
		java.util.Arrays.fill(this.slotDispatchFrame, 0);
		java.util.Arrays.fill(this.slotStatsRead, false);
		this.pendingStatsSlots.clear();
		this.meshNextSlot = 0;
		this.meshFreeSlotCount = 0;
		this.frameJobCount = 0;
		this.frameDispatched = true;
		this.carryJobs.clear();
		this.carryJobSlots.clear();
		this.meshSections.clear();
		this.retiredMeshSlots.clear();
		this.meshSlotsCounted = 0L;
		this.meshCapHits = 0L;
		this.meshOverflowRecords = 0L;
		this.meshLostReported = 0;
		this.hzbBuffer = null;
		this.hzbHandle = -1;
		this.hzbWidth = 0;
		this.hzbHeight = 0;
		this.hzbLevelCount = 0;
		this.hzbBuiltFrame = -1;
		this.hzbPrevViewProjValid = false;
		this.retiredHzb.clear();
		// GPU-meshed sections still draw with DH's shared quad index buffer; make sure Blaze has
		// queued the creation of its global IBO (we never hand it any vertex buffers to trigger it).
		try { Class.forName("com.seibel.distanthorizons.common.render.blaze.wrappers.buffer.BlazeVertexBufferWrapper"); }
		catch (Throwable ignored) { }
		this.initialised = true;
		LOGGER.info("[rawvk] GPU-driven terrain renderer active (compute culling + indirect draws)");
	}

	private void ensureTargets(VkDevice vk, int newColorFormat, int newDepthFormat, int width, int height)
	{
		if (this.opaquePipeline == 0L || this.colorFormat != newColorFormat || this.depthFormat != newDepthFormat)
		{
			VK12.vkDeviceWaitIdle(vk);
			this.destroyGraphicsPipelines(vk);
			this.colorFormat = newColorFormat;
			this.depthFormat = newDepthFormat;
			this.createGraphicsPipelines(vk);
			if (this.computePipeline == 0L)
			{
				this.createComputePipelines(vk);
			}
		}
		this.currentWidth = width;
		this.currentHeight = height;
	}

	private void createGraphicsPipelines(VkDevice vk)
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

		if (NO_DISCARD_OPAQUE)
		{
			try
			{
				ByteBuffer ndSpv = readSpv(GPU_NODISCARD_SPV);
				try (MemoryStack stack = MemoryStack.stackPush())
				{
					VkShaderModuleCreateInfo moduleInfo = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(ndSpv);
					var moduleHandle = stack.callocLong(1);
					check(VK12.vkCreateShaderModule(vk, moduleInfo, null, moduleHandle), "vkCreateShaderModule(gpu nodiscard)");
					long ndModule = moduleHandle.get(0);
					try
					{
						this.noDiscardOpaquePipeline = this.createGraphicsPipeline(vk, ndModule, false);
					}
					finally
					{
						VK12.vkDestroyShaderModule(vk, ndModule, null);
					}
				}
				finally
				{
					MemoryUtil.memFree(ndSpv);
				}
				LOGGER.info("[rawvk] no-discard opaque experiment pipeline active");
			}
			catch (Throwable t)
			{
				LOGGER.warn("[rawvk] no-discard opaque pipeline creation failed; using normal pipeline", t);
				if (this.noDiscardOpaquePipeline != 0L) { VK12.vkDestroyPipeline(vk, this.noDiscardOpaquePipeline, null); this.noDiscardOpaquePipeline = 0L; }
			}
		}

		this.meshShaderUsable = false;
		if (MESH_SHADER_ENABLED)
		{
			try
			{
				VkPhysicalDevice physicalDevice = RawVkRuntime.physicalDevice();
				int maxVerts;
				int maxPrims;
				int minSubgroup;
				int maxSubgroup;
				int subgroupStages;
				boolean subgroupControl;
				try (MemoryStack stack = MemoryStack.stackPush())
				{
					VkPhysicalDeviceMeshShaderPropertiesEXT props = VkPhysicalDeviceMeshShaderPropertiesEXT.calloc(stack).sType$Default();
					VkPhysicalDeviceProperties2 props2 = VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(props.address());
					VK12.vkGetPhysicalDeviceProperties2(physicalDevice, props2);
					maxVerts = props.maxMeshOutputVertices();
					maxPrims = props.maxMeshOutputPrimitives();
					VkPhysicalDeviceSubgroupSizeControlProperties subgroupProps = VkPhysicalDeviceSubgroupSizeControlProperties.calloc(stack).sType$Default();
					VkPhysicalDeviceProperties2 subgroupQuery = VkPhysicalDeviceProperties2.calloc(stack).sType$Default()
							.pNext(subgroupProps.address());
					VK12.vkGetPhysicalDeviceProperties2(physicalDevice, subgroupQuery);
					minSubgroup = subgroupProps.minSubgroupSize();
					maxSubgroup = subgroupProps.maxSubgroupSize();
					subgroupStages = subgroupProps.requiredSubgroupSizeStages();
					subgroupControl = RawVkFeatureSets.SUBGROUP_CONTROL.isSupported(physicalDevice);
				}
				boolean subgroupLockable = subgroupControl && minSubgroup <= 32 && 32 <= maxSubgroup
						&& (subgroupStages & EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT) != 0;
				if (maxVerts < 128 || maxPrims < 64 || !subgroupLockable)
				{
					LOGGER.warn("[rawvk] mesh shader path unavailable (maxMeshOutputVertices=" + maxVerts
							+ ", maxMeshOutputPrimitives=" + maxPrims + ", subgroupSizeControl=" + subgroupControl
							+ ", minSubgroup=" + minSubgroup + ", maxSubgroup=" + maxSubgroup
							+ ", meshStageSubgroupSize=" + ((subgroupStages & EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT) != 0)
							+ ") using indexed path");
				}
				else
				{
					ByteBuffer meshSpv = readSpv(MESH_SHADER_SPV);
					try (MemoryStack stack = MemoryStack.stackPush())
					{
						VkShaderModuleCreateInfo moduleInfo = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(meshSpv);
						var moduleHandle = stack.callocLong(1);
						check(VK12.vkCreateShaderModule(vk, moduleInfo, null, moduleHandle), "vkCreateShaderModule(meshlet)");
						long module = moduleHandle.get(0);
						try
						{
							this.meshOpaquePipeline = this.createMeshGraphicsPipeline(vk, module, false);
							this.meshTransparentPipeline = this.createMeshGraphicsPipeline(vk, module, true);
							this.meshShaderUsable = true;
						}
						finally
						{
							VK12.vkDestroyShaderModule(vk, module, null);
						}
					}
					finally
					{
						MemoryUtil.memFree(meshSpv);
					}
					LOGGER.info("[rawvk] mesh shader terrain draw active (maxMeshOutputVertices=" + maxVerts
							+ ", maxMeshOutputPrimitives=" + maxPrims + ", requiredSubgroupSize=32)");
				}
			}
			catch (Throwable t)
			{
				LOGGER.warn("[rawvk] mesh shader pipeline creation failed, using indexed path", t);
				if (this.meshOpaquePipeline != 0L) { VK12.vkDestroyPipeline(vk, this.meshOpaquePipeline, null); this.meshOpaquePipeline = 0L; }
				if (this.meshTransparentPipeline != 0L) { VK12.vkDestroyPipeline(vk, this.meshTransparentPipeline, null); this.meshTransparentPipeline = 0L; }
				this.meshShaderUsable = false;
			}
		}

	}

	private void createComputePipelines(VkDevice vk)
	{
		this.computePipeline = this.createComputePipeline(vk, CULL_SPV);
		this.selectPipeline = this.createComputePipeline(vk, SELECT_SPV);
		this.transSortPipeline = this.createComputePipeline(vk, TRANS_SORT_SPV);
		this.cullGpuPipeline = this.createComputePipeline(vk, CULL_GPU_SPV);
		this.meshPipeline = this.createComputePipeline(vk, MESH_SPV);
		try
		{
			this.meshBoxPipeline = this.createComputePipeline(vk, MESH_BOX_SPV);
			this.meshModelPipeline = this.createComputePipeline(vk, MESH_MODEL_SPV);
		}
		catch (Throwable t)
		{
			LOGGER.warn("[rawvk] split mesh pipelines unavailable; using combined mesh kernel", t);
			if (this.meshBoxPipeline != 0L) { VK12.vkDestroyPipeline(vk, this.meshBoxPipeline, null); this.meshBoxPipeline = 0L; }
			if (this.meshModelPipeline != 0L) { VK12.vkDestroyPipeline(vk, this.meshModelPipeline, null); this.meshModelPipeline = 0L; }
		}
		this.hzbPipeline = this.createComputePipeline(vk, HZB_SPV);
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
				VkPipelineCreateFlags2CreateInfo flags2 = VkPipelineCreateFlags2CreateInfo.calloc(stack)
						.sType$Default()
						.flags(EXTDescriptorHeap.VK_PIPELINE_CREATE_2_DESCRIPTOR_HEAP_BIT_EXT);
				VkComputePipelineCreateInfo.Buffer info = VkComputePipelineCreateInfo.calloc(1, stack);
				info.get(0).sType$Default()
						.pNext(flags2.address())
						.stage(stage.get(0))
						.layout(VK12.VK_NULL_HANDLE)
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
					.depthWriteEnable(!transparent)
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
			VkPipelineCreateFlags2CreateInfo flags2 = VkPipelineCreateFlags2CreateInfo.calloc(stack)
					.sType$Default()
					.flags(EXTDescriptorHeap.VK_PIPELINE_CREATE_2_DESCRIPTOR_HEAP_BIT_EXT);
			VkPipelineRenderingCreateInfoKHR renderingInfo = VkPipelineRenderingCreateInfoKHR.calloc(stack).sType$Default();
			renderingInfo.pNext(flags2.address());
			renderingInfo.colorAttachmentCount(1);
			renderingInfo.pColorAttachmentFormats(stack.ints(this.colorFormat));
			renderingInfo.depthAttachmentFormat(this.depthFormat);
			renderingInfo.stencilAttachmentFormat(VK12.VK_FORMAT_UNDEFINED);
			VkGraphicsPipelineCreateInfo.Buffer pipelineInfo = VkGraphicsPipelineCreateInfo.calloc(1, stack);
			pipelineInfo.get(0)
					.sType$Default()
					.pNext(renderingInfo.address())
					.pStages(stages)
					.pVertexInputState(vertexInput)
					.pInputAssemblyState(inputAssembly)
					.pViewportState(viewportState)
					.pRasterizationState(raster)
					.pMultisampleState(multisample)
					.pDepthStencilState(depthStencil)
					.pColorBlendState(colorBlend)
					.pDynamicState(dynamicState)
					.layout(VK12.VK_NULL_HANDLE)
					.renderPass(VK12.VK_NULL_HANDLE)
					.subpass(0)
					.basePipelineHandle(VK12.VK_NULL_HANDLE)
					.basePipelineIndex(-1);
			var handle = stack.callocLong(1);
			check(VK12.vkCreateGraphicsPipelines(vk, VK12.VK_NULL_HANDLE, pipelineInfo, null, handle), "vkCreateGraphicsPipelines(gpu)");
			return handle.get(0);
		}
	}

	private long createMeshGraphicsPipeline(VkDevice vk, long module, boolean transparent)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkPipelineShaderStageRequiredSubgroupSizeCreateInfo requiredSubgroup = VkPipelineShaderStageRequiredSubgroupSizeCreateInfo.calloc(stack)
					.sType$Default()
					.requiredSubgroupSize(32);
			VkPipelineShaderStageCreateInfo.Buffer stages = VkPipelineShaderStageCreateInfo.calloc(2, stack);
			stages.get(0).sType$Default().stage(EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT).module(module).pName(stack.UTF8("meshMain"))
					.pNext(requiredSubgroup.address());
			stages.get(1).sType$Default().stage(FRAGMENT_STAGE).module(module).pName(stack.UTF8("fragMain"));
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
					.depthWriteEnable(!transparent)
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
			VkPipelineCreateFlags2CreateInfo flags2 = VkPipelineCreateFlags2CreateInfo.calloc(stack)
					.sType$Default()
					.flags(EXTDescriptorHeap.VK_PIPELINE_CREATE_2_DESCRIPTOR_HEAP_BIT_EXT);
			VkPipelineRenderingCreateInfoKHR renderingInfo = VkPipelineRenderingCreateInfoKHR.calloc(stack).sType$Default();
			renderingInfo.pNext(flags2.address());
			renderingInfo.colorAttachmentCount(1);
			renderingInfo.pColorAttachmentFormats(stack.ints(this.colorFormat));
			renderingInfo.depthAttachmentFormat(this.depthFormat);
			renderingInfo.stencilAttachmentFormat(VK12.VK_FORMAT_UNDEFINED);
			VkGraphicsPipelineCreateInfo.Buffer pipelineInfo = VkGraphicsPipelineCreateInfo.calloc(1, stack);
			pipelineInfo.get(0)
					.sType$Default()
					.pNext(renderingInfo.address())
					.pStages(stages)
					.pViewportState(viewportState)
					.pRasterizationState(raster)
					.pMultisampleState(multisample)
					.pDepthStencilState(depthStencil)
					.pColorBlendState(colorBlend)
					.pDynamicState(dynamicState)
					.layout(VK12.VK_NULL_HANDLE)
					.renderPass(VK12.VK_NULL_HANDLE)
					.subpass(0)
					.basePipelineHandle(VK12.VK_NULL_HANDLE)
					.basePipelineIndex(-1);
			var handle = stack.callocLong(1);
			check(VK12.vkCreateGraphicsPipelines(vk, VK12.VK_NULL_HANDLE, pipelineInfo, null, handle), "vkCreateGraphicsPipelines(meshlet)");
			return handle.get(0);
		}
	}


	private void computeFrustumPlanes(RenderParam renderParams)
	{
		this.frameCamX = (float) renderParams.exactCameraPosition.x;
		this.frameCamY = (float) renderParams.exactCameraPosition.y;
		this.frameCamZ = (float) renderParams.exactCameraPosition.z;
		renderParams.mcModelViewMatrix.putValuesInArray(JOML_TRANSPOSE_ARRAY);
		WORLD_VIEW_MATRIX
				.setTransposed(JOML_TRANSPOSE_ARRAY)
				.translate(
						-(float) renderParams.exactCameraPosition.x,
						-(float) renderParams.exactCameraPosition.y,
						-(float) renderParams.exactCameraPosition.z);
		renderParams.dhProjectionMatrix.putValuesInArray(JOML_TRANSPOSE_ARRAY);
		WORLD_VIEW_PROJ_MATRIX.setTransposed(JOML_TRANSPOSE_ARRAY).mul(WORLD_VIEW_MATRIX);
		for (int i = 0; i < 6; i++)
		{
			WORLD_VIEW_PROJ_MATRIX.frustumPlane(i, FRUSTUM_PLANE_SCRATCH);
			FRUSTUM_PLANES[i * 4] = FRUSTUM_PLANE_SCRATCH.x;
			FRUSTUM_PLANES[i * 4 + 1] = FRUSTUM_PLANE_SCRATCH.y;
			FRUSTUM_PLANES[i * 4 + 2] = FRUSTUM_PLANE_SCRATCH.z;
			FRUSTUM_PLANES[i * 4 + 3] = FRUSTUM_PLANE_SCRATCH.w;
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
		long renderStartNs = FRAME_SPIKE_LOG ? System.nanoTime() : 0L;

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
				this.frameSlotIndex = Math.floorMod(this.frameCounter, FRAME_SLOTS);
				if (FRAME_SPIKE_LOG)
				{
					long nowNs = System.nanoTime();
					long gcCount = GC_PAUSE_COUNT.get();
					long gcTimeMs = GC_PAUSE_MS.get();
					long tickMs = lastClientTickNs / 1_000_000L;
					if (this.lastOpaqueFrameNs != 0L)
					{
						double dtMs = (nowNs - this.lastOpaqueFrameNs) / 1e6;
						double opaqueRenderMs = this.lastOpaqueRenderNs / 1e6;
						double otherPassesMs = this.frameOtherPassesNs / 1e6;
						if (dtMs >= FRAME_SPIKE_MS)
						{
							LOGGER.info("[rawvk] frame spike: dtMs=" + String.format(java.util.Locale.ROOT, "%.1f", dtMs)
									+ " opaqueRenderMs=" + String.format(java.util.Locale.ROOT, "%.2f", opaqueRenderMs)
									+ " otherPassesMs=" + String.format(java.util.Locale.ROOT, "%.2f", otherPassesMs)
									+ " outsideMs=" + String.format(java.util.Locale.ROOT, "%.1f", dtMs - opaqueRenderMs - otherPassesMs)
									+ " gcPauseCount=" + (gcCount - this.lastGcCount)
									+ " gcPauseMs=" + (gcTimeMs - this.lastGcTimeMs)
									+ " tickMs=" + tickMs
									+ " frame=" + this.frameCounter
									+ " sceneEvents=" + SCENE_EVENTS.size()
									+ " fullRebuilds=" + this.sceneFullRebuilds
									+ " incremental=" + this.sceneIncrementalUpdates
									+ " rebuildsWindow=" + this.sceneRebuildsInWindow
									+ " meshPending=" + RawVkGpuMesher.PENDING.size()
									+ " slabs=" + this.meshSlabCount);
						}
					}
					this.lastOpaqueFrameNs = nowNs;
					this.lastGcCount = gcCount;
					this.lastGcTimeMs = gcTimeMs;
					this.frameOtherPassesNs = 0L;
				}
				if (FLIGHT_DEBUG && this.flightGpuCaptureFrame >= 0 && this.frameCounter >= this.flightGpuCaptureFrame + 3)
				{
					this.dumpFlightGpuFrame(this.flightGpuCaptureSlot, this.flightGpuCaptureFrame, this.flightGpuDumpPath);
					this.flightGpuCaptureFrame = -1;
					this.flightGpuDumpPath = null;
				}
				if (HZB_STATS)
				{
					long countPtr = this.countBuffers[this.frameSlotIndex].mappedPointer();
					for (int i = 0; i < 9; i++)
					{
						this.hzbStatsTotals[i] += MemoryUtil.memGetInt(countPtr + (long) (6 + i) * 4L) & 0xFFFFFFFFL;
						MemoryUtil.memPutInt(countPtr + (long) (6 + i) * 4L, 0);
					}
					for (int i = 0; i < 8; i++)
					{
						this.hzbStatsTotals[9 + i] += MemoryUtil.memGetInt(countPtr + (long) (16 + i) * 4L) & 0xFFFFFFFFL;
						MemoryUtil.memPutInt(countPtr + (long) (16 + i) * 4L, 0);
					}
					for (int i = 0; i < 3; i++)
					{
						this.hzbQuadTotals[i] += MemoryUtil.memGetInt(countPtr + (long) (24 + i) * 4L) & 0xFFFFFFFFL;
						MemoryUtil.memPutInt(countPtr + (long) (24 + i) * 4L, 0);
					}
					this.meshCulledQuads += MemoryUtil.memGetInt(countPtr + 27L * 4L) & 0xFFFFFFFFL;
					MemoryUtil.memPutInt(countPtr + 27L * 4L, 0);
					this.hzbStatsFrames++;
				}
				this.resourceHeap.reclaim(this.frameCounter);
				this.samplerHeap.reclaim(this.frameCounter);
				for (int i = this.retiredHzb.size() - 1; i >= 0; i--)
				{
					RetiredHzb retired = this.retiredHzb.get(i);
					if (retired.freeFrame <= this.frameCounter)
					{
						try { retired.buffer.destroy(); } catch (Throwable ignored) { }
						this.retiredHzb.remove(i);
					}
				}
				if (this.frameCounter % 30L == 0L)
				{
					this.recordTextureCache.markUsed(this.collectSceneRecordHandles(), this.frameCounter);
					this.recordTextureCache.prune(this.resourceHeap, this.frameCounter);
				}
				this.frameItemCount = 0;
				this.frameIndexBuffer = 0L;
				this.frameIndexBufferValid = true;
				this.timestampSlot = this.timestamps != null ? this.timestamps.beginFrame(this.frameCounter) : -1;
				this.timestampSlotReset = false;
				this.prepareGpuLodSelection(renderEventParam);
				if (VALIDATE_SCENE && this.frameCounter > 0 && this.frameCounter % 60L == 0L && this.sceneUsable)
				{
					this.validateSceneCanonical(((RenderParam) (apiRenderEventParam)).renderBufferHandler.lodQuadTree);
				}
				this.logSceneStatsIfDue();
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

				VkDevice vk = device.vkDevice();
				int newColorFormat = VulkanConst.toVk(colorView.texture().getFormat());
				int newDepthFormat = VulkanConst.toVk(depthView.texture().getFormat());
				this.ensureTargets(vk, newColorFormat, newDepthFormat, width, height);
				RawVkHostBuffer modelTableBuffer = this.modelTableMirror.sync(vk, RawVkRuntime.physicalDevice(), this.frameCounter);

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

				boolean gpuLod = this.useGpuLodThisFrame;
				int passIndex = (terrainPass == EDhApiTerrainRenderPass.OPAQUE) ? 0
						: (terrainPass == EDhApiTerrainRenderPass.OPAQUE_WITHOUT_SSAO ? 1 : 2);
				this.cullPassIndex = passIndex;
				int countIndex = passIndex;
				boolean compact = (passIndex < 2);
				DescriptorHeap heap = this.resourceHeap;
				DescriptorHeap sampHeap = this.samplerHeap;
				long frame = this.frameCounter;
				int hLightMapImage = this.lightMapSlot.handle(heap, vk, lightMapView, frame);
				int hLightMapSampler = this.lightMapSamplerSlot.handle(sampHeap, vk, lightMapSampler, frame);
				int hAtlasImage = this.atlasSlot.handle(heap, vk, atlasView, frame);
				int hAtlasSampler = this.atlasSamplerSlot.handle(sampHeap, vk, atlasSampler, frame);
				int hModelTable = this.modelTableSlot.handle(heap, vk,
						modelTableBuffer.deviceAddress(), modelTableBuffer.size(), frame);
				int hItems = this.itemHandles[this.frameSlotIndex];
				int hIndirect = this.indirectHandles[this.frameSlotIndex];
				int hVisibleCount = this.countHandles[this.frameSlotIndex];
				int hSceneNodes = this.sceneNodeHandles[this.currentSceneSlot];
				int hSceneWrappers = this.sceneWrapperHandles[this.currentSceneSlot][passIndex];
				int hSlabTable = this.meshSlabTableHandle;
				int hMeshCounts = this.meshCountsHandle;
				int hMeshInput = this.meshInputArenaHandle;
				int hDepth = HZB_ENABLED ? this.depthSlot.handle(heap, vk, depthView, frame) : -1;
				try (MemoryStack stack = MemoryStack.stackPush())
				{
					heap.bindResource(cmd, stack);
					sampHeap.bindSampler(cmd, stack);
				}

				computeFrustumPlanes(renderEventParam);
				heap.flushUploads(cmd);
				sampHeap.flushUploads(cmd);
				if (terrainPass == EDhApiTerrainRenderPass.OPAQUE)
				{
					this.timestampMark(cmd, RawVkGpuTimestamps.MARK_START, RawVkGpuTimestamps.STAGE_START);
				}

				// Stage 4b: this frame's mesh compute jobs
				this.dispatchMeshJobs(cmd, hSlabTable, hMeshCounts, hMeshInput);
				if (terrainPass == EDhApiTerrainRenderPass.OPAQUE)
				{
					this.timestampMark(cmd, RawVkGpuTimestamps.MARK_MESH, RawVkGpuTimestamps.STAGE_COMPUTE);
				}

				int worldMinY = renderEventParam.clientLevelWrapper.getMinHeight();
				int worldMaxY = renderEventParam.clientLevelWrapper.getMaxHeight();
				this.lastWorldMinY = worldMinY;
				this.lastWorldMaxY = worldMaxY;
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

					// CPU zeroes the header item count and the compacted visible counter (slot is not in flight)
					MemoryUtil.memPutInt(countBuf.mappedPointer() + (long)countIndex * 4L, 0);
					MemoryUtil.memPutInt(countBuf.mappedPointer() + (long)(3 + passIndex) * 4L, 0);

					// countBuf is host-visible coherent memory; the queue submission orders these
					// host writes before the dispatches that read them (a HOST_BIT pipeline barrier
					// here would also drag compute behind unrelated in-flight graphics work).

					VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, this.selectPipeline);
					try (MemoryStack stack = MemoryStack.stackPush())
					{
						ByteBuffer push = stack.malloc(SELECT_PUSH_DATA_BYTES).order(ByteOrder.nativeOrder());
						push.putInt(this.selectionPosX);
						push.putInt(this.selectionPosZ);
						push.putInt(worldMinY);
						push.putInt(worldMaxY);
						push.putInt(this.sceneNodeHighWater);
						push.putInt(passBase);
						push.putInt(countIndex);
						push.putInt(passIndex);
						push.putInt(this.sceneMaxLeafDetail);
						push.putInt(this.sceneMinRootDetail);
						push.putInt(DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL);
						push.putInt(this.sceneRootCount);
						push.putFloat((float) this.sceneDropOffUnit);
						push.putFloat((float) this.sceneDropOffLogBase);
						push.putFloat(this.sceneZoomMaxViewDistance);
						push.putFloat(0.0f);
						push.putFloat(this.sceneZoomMagnification);
						push.putFloat(this.sceneZoomConeTanHalfAngle);
						push.putFloat(this.sceneZoomLookDirX);
						push.putFloat(this.sceneZoomLookDirZ);
						// terrain_select ignores the root list (ancestors come from parent links);
						// the 16 push slots are kept so the push-constant layout stays unchanged.
						for (int i = 0; i < 16; i++)
						{
							push.putInt(i < this.sceneRootCount ? this.sceneRoots[i] : 0);
						}
						RawVkPushData.putHandle(push, 144, hItems);
						RawVkPushData.putHandle(push, 152, hVisibleCount);
						RawVkPushData.putHandle(push, 160, hSceneNodes);
						RawVkPushData.putHandle(push, 168, hSceneWrappers);
						RawVkPushData.putHandle(push, 176, hMeshCounts);
						push.position(SELECT_PUSH_DATA_BYTES);
						push.flip();
						RawVkPushData.push(cmd, push);
					}
					VK12.vkCmdDispatch(cmd, Math.max(1, (this.sceneNodeHighWater + 63) / 64), 1, 1);
					if (passIndex == 2 && TRANS_SELECT_SORT && this.transSortPipeline != 0L)
					{
						// Select writes the compacted items/counts that transSort reads and reorders.
						computeToComputeWriteBarrier(cmd);
						VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, this.transSortPipeline);
						try (MemoryStack stack = MemoryStack.stackPush())
						{
							ByteBuffer push = stack.malloc(24).order(ByteOrder.nativeOrder());
							RawVkPushData.putHandle(push, 0, hItems);
							RawVkPushData.putHandle(push, 8, hVisibleCount);
							push.putInt(16, passBase);
							push.putInt(20, 3 + countIndex);
							push.position(24);
							push.flip();
							RawVkPushData.push(cmd, push);
						}
						VK12.vkCmdDispatch(cmd, 1, 1, 1);
					}
					if (terrainPass == EDhApiTerrainRenderPass.OPAQUE)
					{
						this.timestampMark(cmd, RawVkGpuTimestamps.MARK_SELECT, RawVkGpuTimestamps.STAGE_COMPUTE);
					}
					computeToComputeBarrier(cmd);

					profiler.popPush("gpu cull dispatch");
					VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, this.cullGpuPipeline);
					try (MemoryStack stack = MemoryStack.stackPush())
					{
						this.pushCullData(cmd, passBase, passCount, countIndex, compact ? 1 : (TRANS_INDIRECT_COUNT ? 2 : 0), hItems, hIndirect, hVisibleCount, stack);
					}
					VK12.vkCmdDispatch(cmd, (passCount + 63) / 64, 1, 1);
					if (terrainPass == EDhApiTerrainRenderPass.OPAQUE)
					{
						this.timestampMark(cmd, RawVkGpuTimestamps.MARK_CULL, RawVkGpuTimestamps.STAGE_COMPUTE);
					}
					computeToDrawBarrier(cmd);
				}
				else
				{
					// Stage 3 CPU path: build candidate draw items for this pass
					passBase = this.frameItemCount;
					profiler.popPush("gpu cull items");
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
							if (!(recordTexture.getTextureView() instanceof VulkanGpuTextureView recordView))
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
								if (!this.drawItemLimitWarned)
								{
									this.drawItemLimitWarned = true;
									LOGGER.warn("[rawvk] terrain draw item limit reached (>" + MAX_ITEMS + "); skipping remaining items");
								}
								break;
							}
							int recordHandle = this.recordTextureCache.handle(heap, vk, recordTexture, recordView, frame);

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
							int aabbMinY = bufferWrapper.hasBlockYBounds() ? minCorner.y + bufferWrapper.minBlockY : worldMinY;
							int aabbMaxY = bufferWrapper.hasBlockYBounds() ? minCorner.y + bufferWrapper.maxBlockY : worldMaxY;
							MemoryUtil.memPutInt(itemAddr + 0L, minCorner.x);
							MemoryUtil.memPutInt(itemAddr + 4L, minCorner.y);
							MemoryUtil.memPutInt(itemAddr + 8L, minCorner.z);
							MemoryUtil.memPutInt(itemAddr + 12L, recordHandle);
							MemoryUtil.memPutInt(itemAddr + 16L, blockMinX);
							MemoryUtil.memPutInt(itemAddr + 20L, aabbMinY);
							MemoryUtil.memPutInt(itemAddr + 24L, blockMinZ);
							MemoryUtil.memPutInt(itemAddr + 28L, bufferWrapper.indexCount);
							MemoryUtil.memPutInt(itemAddr + 32L, blockMinX + blockWidth);
							MemoryUtil.memPutInt(itemAddr + 36L, aabbMaxY);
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

					// CPU zeroes the visible counter for compacted passes (slot is not in flight)
					MemoryUtil.memPutInt(countBuf.mappedPointer() + (long)countIndex * 4L, 0);

					heap.flushUploads(cmd);
					sampHeap.flushUploads(cmd);

					profiler.popPush("gpu cull dispatch");
					VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, this.computePipeline);
					try (MemoryStack stack = MemoryStack.stackPush())
					{
						this.pushCullData(cmd, passBase, passCount, countIndex, compact ? 1 : 0, hItems, hIndirect, hVisibleCount, stack);
					}
					VK12.vkCmdDispatch(cmd, (passCount + 63) / 64, 1, 1);
					if (terrainPass == EDhApiTerrainRenderPass.OPAQUE)
					{
						this.timestampMark(cmd, RawVkGpuTimestamps.MARK_CULL, RawVkGpuTimestamps.STAGE_COMPUTE);
					}
					computeToDrawBarrier(cmd);
				}

				profiler.popPush("indirect draw");
				RawVkDynamicRendering.begin(cmd, colorView.vkImageView(), depthView.vkImageView(), width, height);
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
					boolean useMesh = this.meshShaderUsable;
					long graphicsPipeline;
					if (opaquePass)
					{
						graphicsPipeline = useMesh ? this.meshOpaquePipeline
								: (this.noDiscardOpaquePipeline != 0L ? this.noDiscardOpaquePipeline : this.opaquePipeline);
					}
					else
					{
						graphicsPipeline = useMesh ? this.meshTransparentPipeline : this.transparentPipeline;
					}
					VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_GRAPHICS, graphicsPipeline);
					try (MemoryStack stack = MemoryStack.stackPush())
					{
						ByteBuffer root = stack.malloc(TERRAIN_ROOT_BYTES).order(ByteOrder.nativeOrder());
						RawVkTerrainPush.putVertShared(root, 0, renderEventParam, this.frameIndexMod8, width, height,
								blockTextureAtlas.getWidth(), blockTextureAtlas.getHeight());
						RawVkTerrainPush.putFragUniform(root, 128, renderEventParam);
						RawVkPushData.putHandle(root, 152, hLightMapImage);
						RawVkPushData.putHandle(root, 160, hLightMapSampler);
						RawVkPushData.putHandle(root, 168, hAtlasImage);
						RawVkPushData.putHandle(root, 176, hAtlasSampler);
						RawVkPushData.putHandle(root, 184, hModelTable);
						RawVkPushData.putHandle(root, 192, hItems);
						RawVkPushData.putHandle(root, 200, hSlabTable);
						RawVkPushData.putHandle(root, 208, hIndirect);
						root.putInt(216, passBase);
						root.putInt(220, (MESH_CULL_STATS && HZB_STATS) ? 1 : 0);
						RawVkPushData.putHandle(root, 224, hVisibleCount);
						root.position(TERRAIN_ROOT_BYTES);
						root.flip();
						RawVkPushData.push(cmd, root);
					}
					long indirectOffset = (long)passBase * INDIRECT_STRIDE;
					// GPU LOD pass also bounds the transparent draw by the select count (visibleCount[3 + countIndex]);
					// compacted passes use the visible count cull writes into visibleCount[countIndex].
					boolean indirectCount = compact || (gpuLod && TRANS_INDIRECT_COUNT);
					long countOffset = (compact ? (long)countIndex : (long)(3 + countIndex)) * 4L;
					if (useMesh)
					{
						if (indirectCount)
						{
							EXTMeshShader.vkCmdDrawMeshTasksIndirectCountEXT(cmd, indirectBuf.vkBuffer(), indirectOffset,
									countBuf.vkBuffer(), countOffset, passCount, INDIRECT_STRIDE);
						}
						else
						{
							EXTMeshShader.vkCmdDrawMeshTasksIndirectEXT(cmd, indirectBuf.vkBuffer(), indirectOffset,
									passCount, INDIRECT_STRIDE);
						}
					}
					else
					{
						VK12.vkCmdBindIndexBuffer(cmd, drawIndexBuffer, 0L, VK12.VK_INDEX_TYPE_UINT32);
						if (indirectCount)
						{
							VK12.vkCmdDrawIndexedIndirectCount(cmd, indirectBuf.vkBuffer(), indirectOffset,
									countBuf.vkBuffer(), countOffset, passCount, INDIRECT_STRIDE);
						}
						else
						{
							VK12.vkCmdDrawIndexedIndirect(cmd, indirectBuf.vkBuffer(), indirectOffset,
									passCount, INDIRECT_STRIDE);
						}
					}
				}
				finally
				{
					RawVkDynamicRendering.end(cmd);
				}
				int drawMark = passIndex == 0 ? RawVkGpuTimestamps.MARK_DRAW_OPAQUE
						: (passIndex == 1 ? RawVkGpuTimestamps.MARK_DRAW_NOSSAO
						: RawVkGpuTimestamps.MARK_DRAW_TRANSPARENT);
				this.timestampMark(cmd, drawMark, RawVkGpuTimestamps.STAGE_DRAW);
				if (HZB_ENABLED && terrainPass == EDhApiTerrainRenderPass.OPAQUE && hDepth >= 0)
				{
					WORLD_VIEW_PROJ_MATRIX.get(this.hzbPrevViewProj);
					WORLD_VIEW_MATRIX.get(this.hzbPrevView);
					this.hzbPrevCamX = this.frameCamX;
					this.hzbPrevCamY = this.frameCamY;
					this.hzbPrevCamZ = this.frameCamZ;
					this.hzbPrevViewProjValid = true;
					if (this.hzbPipeline != 0L)
					{
						RawVkBarriers.depthWriteToComputeRead(cmd);
						if (this.buildHzb(cmd, vk, width, height, hDepth))
						{
							this.timestampMark(cmd, RawVkGpuTimestamps.MARK_HZB, RawVkGpuTimestamps.STAGE_COMPUTE);
							computeToComputeBarrier(cmd);
						}
					}
				}
				RawVkBarriers.attachmentHandoff(cmd);
			}
		}
		catch (Throwable t)
		{
			try { this.release(); } catch (Throwable ignored) { }
			this.failed = true;
			GPU_CULL_ACTIVE = false;
			GPU_LOD_ACTIVE = false;
			LOGGER.error("[rawvk] GPU-driven terrain renderer failed, falling back to per-draw raw path", t);
		}
		finally
		{
			if (FRAME_SPIKE_LOG && renderStartNs != 0L)
			{
				long renderNs = System.nanoTime() - renderStartNs;
				if (terrainPass == EDhApiTerrainRenderPass.OPAQUE)
				{
					this.lastOpaqueRenderNs = renderNs;
				}
				else
				{
					this.frameOtherPassesNs += renderNs;
				}
			}
		}
	}

	// ==================== Stage 4b GPU meshing ====================

	/** Processes section close events, queued mesh jobs and record page release for this frame. */
	private void prepareGpuMesh()
	{
		if (!GPU_MESH_ENABLED || this.failed || !this.initialised)
		{
			return;
		}
		// release retired slots / slabs once no in-flight frame can reference them
		for (int i = this.retiredMeshSlots.size() - 1; i >= 0; i--)
		{
			RetiredSlot rs = this.retiredMeshSlots.get(i);
			if (rs.freeFrame <= this.frameCounter)
			{
				this.recordSlotStats(rs.slot, false);
				this.releaseSlotPages(rs.slot);
				if (this.meshFreeSlotCount < this.meshFreeSlots.length)
				{
					this.meshFreeSlots[this.meshFreeSlotCount++] = rs.slot;
				}
				this.retiredMeshSlots.remove(i);
			}
		}
		for (int i = this.retiredMeshSlabs.size() - 1; i >= 0; i--)
		{
			RetiredSlab ra = this.retiredMeshSlabs.get(i);
			if (ra.freeFrame <= this.frameCounter)
			{
				try { ra.buffer.destroy(); } catch (Throwable ignored) { }
				this.meshSlabFreeFrame[ra.slabIndex] = 0;
				this.retiredMeshSlabs.remove(i);
			}
		}
		this.pollLiveMeshStats();
		RawVkGpuMesher.reclaimInputBlocks(this.frameCounter);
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
				markSectionChanged(closeEvent.pos);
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
		int ci = 0;
		while (ci < this.carryJobs.size() && this.frameJobCount < MESH_JOBS_PER_FRAME)
		{
			RawVkGpuMesher.GpuMeshJob job = this.carryJobs.get(ci);
			int slot = this.carryJobSlots.get(ci).intValue();
			SectionMeshEntry entry = this.meshSections.get(job.pos);
			if (entry == null || entry.slot != slot || entry.sequence != job.sequence)
			{
				// Section was closed/replaced while this job was carried; drop it and return its arena block.
				RawVkGpuMesher.releaseInputBlock(job.input, 0L);
				ci++;
				continue;
			}
			this.addFrameJob(job, slot, job.inputBaseWord);
			ci++;
			dirty = true;
		}
		if (ci > 0)
		{
			this.carryJobs.subList(0, ci).clear();
			this.carryJobSlots.subList(0, ci).clear();
		}
		while (this.frameJobCount < MESH_JOBS_PER_FRAME)
		{
			RawVkGpuMesher.GpuMeshJob job = RawVkGpuMesher.PENDING.peek();
			if (job == null)
			{
				break;
			}
			if (RawVkGpuMesher.latest(job.pos) != job)
			{
				RawVkGpuMesher.PENDING.poll();
				RawVkGpuMesher.releaseInputBlock(job.input, 0L);
				continue;
			}
			RawVkGpuMesher.PENDING.poll();
			int slot = this.allocMeshSlot();
			if (slot < 0)
			{
				RawVkGpuMesher.PENDING.add(job);
				if (!this.meshSlotFailLogged)
				{
					this.meshSlotFailLogged = true;
					LOGGER.warn("[rawvk] GPU mesh slot limit reached (>" + RawVkGpuMesher.MAX_SLOTS + "); deferring mesh jobs");
				}
				break;
			}
			if (!this.allocateSlotPages(slot))
			{
				this.meshFreeSlots[this.meshFreeSlotCount++] = slot;
				RawVkGpuMesher.PENDING.add(job);
				if (!this.meshAllocFailLogged)
				{
					this.meshAllocFailLogged = true;
					LOGGER.warn("[rawvk] GPU mesh record slabs exhausted ("
							+ this.meshSlabCount + " active, " + this.meshPageAssigned
							+ " pages assigned); deferring mesh jobs");
				}
				break;
			}
			long countPtr = this.meshCountsBuffer.mappedPointer()
					+ (long) slot * RawVkGpuMesher.SLOT_COUNTER_WORDS * 4L;
			for (int k = 0; k < RawVkGpuMesher.SLOT_COUNTER_WORDS; k++)
			{
				// counts=0, minY=INT_MAX, maxY=INT_MIN, spare=0
				int value = 0;
				if (k >= RawVkGpuMesher.SLOT_MIN_Y_WORD && k < RawVkGpuMesher.SLOT_MIN_Y_WORD + 3) { value = Integer.MAX_VALUE; }
				else if (k >= RawVkGpuMesher.SLOT_MAX_Y_WORD && k < RawVkGpuMesher.SLOT_MAX_Y_WORD + 3) { value = Integer.MIN_VALUE; }
				MemoryUtil.memPutInt(countPtr + k * 4L, value);
			}
			SectionMeshEntry old = this.meshSections.put(job.pos, new SectionMeshEntry(job.pos, slot, job.hasNoSsao, job.sequence));
			if (old != null)
			{
				this.retireMeshSlot(old.slot);
			}
			this.addFrameJob(job, slot, job.inputBaseWord);
			markSectionChanged(job.pos);
			dirty = true;
		}
	}

	private void addFrameJob(RawVkGpuMesher.GpuMeshJob job, int slot, int baseWord)
	{
		this.frameJobRefs[this.frameJobCount] = job;
		this.frameJobSlots[this.frameJobCount] = slot;
		this.frameJobBaseWords[this.frameJobCount] = baseWord;
		this.frameJobCount++;
	}

	private void pollLiveMeshStats()
	{
		if (!this.pendingStatsSlots.isEmpty())
		{
			java.util.Iterator<Integer> iterator = this.pendingStatsSlots.iterator();
			while (iterator.hasNext())
			{
				int slot = iterator.next().intValue();
				if (slot < 0 || slot >= RawVkGpuMesher.MAX_SLOTS || this.slotStatsRead[slot])
				{
					iterator.remove();
					continue;
				}
				if (this.slotDispatchFrame[slot] > 0
						&& this.slotDispatchFrame[slot] + MESH_STATS_DELAY <= this.frameCounter)
				{
					this.recordSlotStats(slot, true);
					iterator.remove();
				}
			}
		}
		if (this.frameCounter > 0 && this.frameCounter % 240L == 0L && this.meshSlotsCounted > 0L)
		{
			int lost = MemoryUtil.memGetInt(this.meshCountsBuffer.mappedPointer()
					+ (long) RawVkGpuMesher.LOST_WORD * 4L);
			if (lost > this.meshLostReported)
			{
				LOGGER.warn("[rawvk] GPU mesh record cap exceeded: lost=" + lost + " records");
				this.meshLostReported = lost;
			}
			LOGGER.info("[rawvk] mesh record stats: slots=" + this.meshSlotsCounted
					+ " peaks(op/nos/tr)=" + this.meshCountPeaks[0] + "/" + this.meshCountPeaks[1] + "/" + this.meshCountPeaks[2]
					+ " totals=" + this.meshCountTotals[0] + "/" + this.meshCountTotals[1] + "/" + this.meshCountTotals[2]
					+ " capHits=" + this.meshCapHits + " excessRecords=" + this.meshOverflowRecords
					+ " lost=" + lost
					+ " pagesAssigned=" + this.meshPageAssigned + " peakPages=" + this.meshPagePeakAssigned
					+ " freePages=" + this.meshFreePageCount + " freeRuns=" + this.meshFreeRunCount + " slabs=" + this.meshSlabCount
					+ " recordMiB=" + ((long) this.meshSlabCount * RawVkGpuMesher.SLAB_RECORDS * MESH_RECORD_BYTES / (1024L * 1024L))
					+ " pageTableKB=" + ((long) RawVkGpuMesher.MESH_COUNTS_WORDS * 4L / 1024L));
			String loadTiming = LodRenderSection.rawvkLoadTimingSummary();
			if (loadTiming != null)
			{
				LOGGER.info("[rawvk] load timing: " + loadTiming);
				String packTiming = RawVkGpuMesher.rawvkMeshPackTimingSummary();
				if (packTiming != null) { LOGGER.info("[rawvk] mesh pack timing: " + packTiming); }
			}
		}
	}

	private void recordSlotStats(int slot, boolean reclaimPages)
	{
		if (slot < 0 || slot >= RawVkGpuMesher.MAX_SLOTS || this.slotStatsRead[slot]
				|| this.slotDispatchFrame[slot] <= 0)
		{
			return;
		}
		this.slotStatsRead[slot] = true;
		long ptr = this.meshCountsBuffer.mappedPointer()
				+ (long) slot * RawVkGpuMesher.SLOT_COUNTER_WORDS * 4L;
		for (int pass = 0; pass < 3; pass++)
		{
			int count = MemoryUtil.memGetInt(ptr + (long) pass * 4L);
			int usedRecords = Math.min(Math.max(count, 0), MESH_PASS_MAX_RECORDS[pass]);
			if (reclaimPages)
			{
				this.shrinkSlotPages(slot, pass, usedRecords);
			}
			if (count <= 0) { continue; }
			this.meshCountTotals[pass] += count;
			if (count > this.meshCountPeaks[pass]) { this.meshCountPeaks[pass] = count; }
			if (count > MESH_PASS_MAX_RECORDS[pass])
			{
				this.meshCapHits++;
				this.meshOverflowRecords += count - MESH_PASS_MAX_RECORDS[pass];
			}
		}
		this.meshSlotsCounted++;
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
				this.meshNextSlot--;
				return -1;
			}
		}
		return slot;
	}

	/** Reserves the maximum page set for every pass of a slot and fills its page table. */
	private boolean allocateSlotPages(int slot)
	{
		long basePtr = this.meshCountsBuffer.mappedPointer()
				+ (long) (MESH_PAGE_TABLE_BASE_WORD + slot * MESH_SLOT_PAGES) * 4L;
		this.slotPageAlloc[slot * 3] = 0;
		this.slotPageAlloc[slot * 3 + 1] = 0;
		this.slotPageAlloc[slot * 3 + 2] = 0;
		int n = 0;
		for (int pass = 0; pass < 3; pass++)
		{
			int pages = MESH_PASS_PAGES[pass];
			int got = this.allocMeshPages(pages, n);
			if (got < pages)
			{
				for (int i = 0; i < n + got; i++)
				{
					this.freeMeshPage(this.meshSlotScratchPages[i]);
				}
				return false;
			}
			// allocMeshPages prefers a single physically contiguous run, so page runs stay
			// merged into one draw item instead of fragmenting into many small ones.
			long passPtr = basePtr + (long) MESH_PASS_PAGE_OFFSET[pass] * 4L;
			for (int p = 0; p < pages; p++)
			{
				MemoryUtil.memPutInt(passPtr + p * 4L, this.meshSlotScratchPages[n + p]);
			}
			n += pages;
			this.slotPageAlloc[slot * 3 + pass] = pages;
		}
		return true;
	}

	/** Allocates up to {@code count} pages, preferring one physically contiguous run. Writes ids to scratch. */
	private int allocMeshPages(int count, int outOffset)
	{
		while (this.meshFreePageCount < count)
		{
			if (!this.allocMeshSlab())
			{
				if (!this.meshAllocFailLogged)
				{
					this.meshAllocFailLogged = true;
					LOGGER.warn("[rawvk] GPU mesh slab alloc failed (slabs=" + this.meshSlabCount
							+ " freePages=" + this.meshFreePageCount + " freeRuns=" + this.meshFreeRunCount
							+ " assigned=" + this.meshPageAssigned + ")");
				}
				break;
			}
		}
		int got = 0;
		while (got < count)
		{
			int remaining = count - got;
			int best = -1;
			for (int i = 0; i < this.meshFreeRunCount; i++)
			{
				if (this.meshFreeRunLen[i] >= remaining) { best = i; break; }
			}
			if (best < 0)
			{
				int bestLen = 0;
				for (int i = 0; i < this.meshFreeRunCount; i++)
				{
					if (this.meshFreeRunLen[i] > bestLen) { bestLen = this.meshFreeRunLen[i]; best = i; }
				}
			}
			if (best < 0) { break; }
			int runLen = this.meshFreeRunLen[best];
			int runStart = this.meshFreeRunStart[best];
			int take = Math.min(runLen, remaining);
			for (int p = 0; p < take; p++)
			{
				int page = runStart + p;
				if (this.meshPageAllocated[page])
				{
					// Continuing here would consume the run while leaving the scratch slot unwritten,
					// which then ends up in the page table. Fail the fast path instead of corrupting it.
					throw new IllegalStateException("free page list contains already-allocated page " + page);
				}
				this.meshPageAllocated[page] = true;
				this.meshSlotScratchPages[outOffset + got + p] = page;
				this.meshSlabUsedPages[page / MESH_SLAB_PAGES]++;
				this.meshPageAssigned++;
				if (this.meshPageAssigned > this.meshPagePeakAssigned)
				{
					this.meshPagePeakAssigned = this.meshPageAssigned;
				}
			}
			this.meshFreePageCount -= take;
			if (take == runLen)
			{
				this.removeMeshFreeRun(best);
			}
			else
			{
				this.meshFreeRunStart[best] = runStart + take;
				this.meshFreeRunLen[best] = runLen - take;
			}
			got += take;
		}
		return got;
	}

	/** Adds a free page run, coalescing adjacent runs inside the same slab. */
	private void addMeshFreeRun(int start, int len)
	{
		if (len <= 0) { return; }
		int slab = start / MESH_SLAB_PAGES;
		int insertPos = 0;
		while (insertPos < this.meshFreeRunCount && this.meshFreeRunStart[insertPos] < start) { insertPos++; }
		if (insertPos > 0)
		{
			int pi = insertPos - 1;
			if (this.meshFreeRunStart[pi] / MESH_SLAB_PAGES == slab
					&& this.meshFreeRunStart[pi] + this.meshFreeRunLen[pi] == start)
			{
				this.meshFreeRunLen[pi] += len;
				this.meshFreePageCount += len;
				if (insertPos < this.meshFreeRunCount
						&& this.meshFreeRunStart[insertPos] / MESH_SLAB_PAGES == slab
						&& this.meshFreeRunStart[pi] + this.meshFreeRunLen[pi] == this.meshFreeRunStart[insertPos])
				{
					this.meshFreeRunLen[pi] += this.meshFreeRunLen[insertPos];
					this.removeMeshFreeRun(insertPos);
				}
				return;
			}
		}
		if (insertPos < this.meshFreeRunCount
				&& this.meshFreeRunStart[insertPos] / MESH_SLAB_PAGES == slab
				&& start + len == this.meshFreeRunStart[insertPos])
		{
			this.meshFreeRunStart[insertPos] = start;
			this.meshFreeRunLen[insertPos] += len;
			this.meshFreePageCount += len;
			return;
		}
		for (int i = this.meshFreeRunCount; i > insertPos; i--)
		{
			this.meshFreeRunStart[i] = this.meshFreeRunStart[i - 1];
			this.meshFreeRunLen[i] = this.meshFreeRunLen[i - 1];
		}
		this.meshFreeRunStart[insertPos] = start;
		this.meshFreeRunLen[insertPos] = len;
		this.meshFreeRunCount++;
		this.meshFreePageCount += len;
	}

	private void removeMeshFreeRun(int index)
	{
		for (int i = index; i + 1 < this.meshFreeRunCount; i++)
		{
			this.meshFreeRunStart[i] = this.meshFreeRunStart[i + 1];
			this.meshFreeRunLen[i] = this.meshFreeRunLen[i + 1];
		}
		this.meshFreeRunCount--;
	}

	private void freeMeshPage(int page)
	{
		if (page < 0 || page >= RawVkGpuMesher.MAX_PAGES)
		{
			return;
		}
		int slab = page / MESH_SLAB_PAGES;
		if (this.meshSlabs[slab] == null)
		{
			LOGGER.warn("[rawvk] freeing page " + page + " from inactive slab " + slab);
			return;
		}
		if (!this.meshPageAllocated[page])
		{
			return;
		}
		this.meshPageAllocated[page] = false;
		this.addMeshFreeRun(page, 1);
		this.meshPageAssigned--;
		this.meshSlabUsedPages[slab]--;
		if (this.meshSlabUsedPages[slab] <= 0)
		{
			this.releaseMeshSlab(slab);
		}
	}

	private boolean allocMeshSlab()
	{
		int idx = -1;
		for (int i = 0; i < RawVkGpuMesher.MAX_SLABS; i++)
		{
			if (this.meshSlabs[i] == null && this.meshSlabHandles[i] < 0 && this.meshSlabFreeFrame[i] == 0)
			{
				idx = i;
				break;
			}
		}
		if (idx < 0)
		{
			return false;
		}
		VkDevice vk = this.deviceRef.vkDevice();
		RawVkDeviceBuffer slab = RawVkDeviceBuffer.create(vk, RawVkRuntime.physicalDevice(),
				(long) RawVkGpuMesher.SLAB_RECORDS * MESH_RECORD_BYTES, MESH_ARENA_USAGE);
		int handle = this.resourceHeap.createStorageBuffer(vk, slab.deviceAddress(), slab.size());
		this.meshSlabs[idx] = slab;
		this.meshSlabHandles[idx] = handle;
		this.meshSlabUsedPages[idx] = 0;
		MemoryUtil.memPutInt(this.meshSlabHandleBuffer.mappedPointer() + (long) idx * 4L, handle);
		this.addMeshFreeRun(idx * MESH_SLAB_PAGES, MESH_SLAB_PAGES);
		this.meshSlabCount++;
		LOGGER.info("[rawvk] GPU mesh record slab allocated (idx " + idx + ", "
				+ (slab.size() / (1024 * 1024)) + " MiB, active=" + this.meshSlabCount + ")");
		return true;
	}

	private void releaseMeshSlab(int slabIndex)
	{
		RawVkDeviceBuffer buffer = this.meshSlabs[slabIndex];
		if (buffer == null)
		{
			return;
		}
		int basePage = slabIndex * MESH_SLAB_PAGES;
		for (int i = this.meshFreeRunCount - 1; i >= 0; i--)
		{
			int runStart = this.meshFreeRunStart[i];
			if (runStart >= basePage && runStart < basePage + MESH_SLAB_PAGES)
			{
				this.meshFreePageCount -= this.meshFreeRunLen[i];
				this.removeMeshFreeRun(i);
			}
		}
		int handle = this.meshSlabHandles[slabIndex];
		long freeFrame = this.frameCounter + MESH_RETIRE_FRAMES;
		if (handle >= 0)
		{
			this.resourceHeap.retire(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, handle, freeFrame);
		}
		this.retiredMeshSlabs.add(new RetiredSlab(slabIndex, buffer, freeFrame));
		this.meshSlabs[slabIndex] = null;
		this.meshSlabHandles[slabIndex] = -1;
		this.meshSlabUsedPages[slabIndex] = 0;
		this.meshSlabFreeFrame[slabIndex] = (int) freeFrame;
		this.meshSlabCount--;
		LOGGER.info("[rawvk] GPU mesh record slab " + slabIndex + " released (active=" + this.meshSlabCount + ")");
	}

	private void shrinkSlotPages(int slot, int pass, int usedRecords)
	{
		int usedPages = (usedRecords + MESH_PAGE_RECORDS - 1) >> RawVkGpuMesher.PAGE_SHIFT;
		if (usedPages > MESH_PASS_PAGES[pass])
		{
			usedPages = MESH_PASS_PAGES[pass];
		}
		int allocIndex = slot * 3 + pass;
		int allocated = this.slotPageAlloc[allocIndex];
		if (usedPages >= allocated)
		{
			return;
		}
		long passPtr = this.meshCountsBuffer.mappedPointer()
				+ (long) (MESH_PAGE_TABLE_BASE_WORD + slot * MESH_SLOT_PAGES + MESH_PASS_PAGE_OFFSET[pass]) * 4L;
		for (int p = usedPages; p < allocated; p++)
		{
			int page = MemoryUtil.memGetInt(passPtr + p * 4L);
			MemoryUtil.memPutInt(passPtr + p * 4L, -1);
			if (page >= 0)
			{
				this.freeMeshPage(page);
			}
		}
		this.slotPageAlloc[allocIndex] = usedPages;
	}

	private void releaseSlotPages(int slot)
	{
		for (int pass = 0; pass < 3; pass++)
		{
			int allocIndex = slot * 3 + pass;
			int allocated = this.slotPageAlloc[allocIndex];
			if (allocated <= 0)
			{
				continue;
			}
			long passPtr = this.meshCountsBuffer.mappedPointer()
					+ (long) (MESH_PAGE_TABLE_BASE_WORD + slot * MESH_SLOT_PAGES + MESH_PASS_PAGE_OFFSET[pass]) * 4L;
			for (int p = 0; p < allocated; p++)
			{
				int page = MemoryUtil.memGetInt(passPtr + p * 4L);
				MemoryUtil.memPutInt(passPtr + p * 4L, -1);
				if (page >= 0)
				{
					this.freeMeshPage(page);
				}
			}
			this.slotPageAlloc[allocIndex] = 0;
		}
	}

	private void retireMeshSlot(int slot)
	{
		this.retiredMeshSlots.add(new RetiredSlot(slot, this.frameCounter + MESH_RETIRE_FRAMES));
	}

	/** Dispatches this frame's GPU mesh jobs into allocated slots. */
	private void dispatchMeshJobs(VkCommandBuffer cmd, int hSlabTable, int hMeshCounts, int hMeshInput)
	{
		if (this.frameJobCount <= 0 || this.meshPipeline == 0L)
		{
			return;
		}
		int dispatchedJobs = this.frameJobCount;
		int jobTableWord = MESH_JOB_TABLE_BASE_WORD
				+ this.frameSlotIndex * RawVkGpuMesher.JOB_TABLE_JOBS_PER_FRAME * RawVkGpuMesher.JOB_TABLE_ENTRY_WORDS;
		long jobTablePtr = this.meshCountsBuffer.mappedPointer() + (long) jobTableWord * 4L;
		for (int i = 0; i < this.frameJobCount; i++)
		{
			this.slotDispatchFrame[this.frameJobSlots[i]] = this.frameCounter;
			this.slotStatsRead[this.frameJobSlots[i]] = false;
			this.pendingStatsSlots.add(Integer.valueOf(this.frameJobSlots[i]));
			MemoryUtil.memPutInt(jobTablePtr + (long) i * 8L, this.frameJobBaseWords[i]);
			MemoryUtil.memPutInt(jobTablePtr + (long) i * 8L + 4L, this.frameJobSlots[i]);
		}
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			ByteBuffer push = stack.malloc(MESH_PUSH_DATA_BYTES).order(ByteOrder.nativeOrder());
			push.putInt(this.frameJobCount);
			push.putInt(jobTableWord);
			push.putInt(0);
			push.putInt(0);
			RawVkPushData.putHandle(push, 16, hSlabTable);
			RawVkPushData.putHandle(push, 24, hMeshCounts);
			RawVkPushData.putHandle(push, 32, hMeshInput);
			push.position(MESH_PUSH_DATA_BYTES);
			push.flip();
			RawVkPushData.push(cmd, push);
			// All jobs in the frame share one dispatch; each thread resolves its job from
			// the job table, and jobs write disjoint slots/pages so no inter-job barriers
			// are needed. When both split pipelines exist, box faces and model quads are
			// dispatched as two low-register kernels (compute barrier between them).
			int groups = MESH_GROUPS_PER_JOB * this.frameJobCount;
			if (this.meshBoxPipeline != 0L && this.meshModelPipeline != 0L)
			{
				VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, this.meshBoxPipeline);
				VK12.vkCmdDispatch(cmd, groups, 1, 1);
				// Both kernels update the same per-pass record counters with atomic RMWs.
				computeToComputeWriteBarrier(cmd);
				VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, this.meshModelPipeline);
				VK12.vkCmdDispatch(cmd, groups, 1, 1);
			}
			else
			{
				VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, this.meshPipeline);
				VK12.vkCmdDispatch(cmd, groups, 1, 1);
			}
		}
		for (int i = 0; i < dispatchedJobs; i++)
		{
			RawVkGpuMesher.releaseInputBlock(this.frameJobRefs[i].input, this.frameCounter + MESH_RETIRE_FRAMES);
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
		CameraZoom zoom = CameraZoom.INSTANCE;
		this.sceneZoomMagnification = (float) zoom.magnification;
		this.sceneZoomConeTanHalfAngle = (float) zoom.coneTanHalfAngle;
		this.sceneZoomLookDirX = (float) zoom.lookDirectionX;
		this.sceneZoomLookDirZ = (float) zoom.lookDirectionZ;
		this.sceneZoomMaxViewDistance = (float) zoom.maxViewDistanceInBlocks;
		if (renderParams.renderBufferHandler == null)
		{
			return;
		}
		LodQuadTree tree = renderParams.renderBufferHandler.lodQuadTree;
		if (tree == null)
		{
			return;
		}
		this.flightDebugTree = tree;
		if (!this.treeSignatureMatches(tree))
		{
			// Quad tree recentering / render-distance changes alter in-bounds status and root layout
			// without firing section events; force a full scene rebuild so childrenCover stays valid.
			SCENE_DIRTY = true;
		}
		if (SCENE_DIRTY)
		{
			SCENE_DIRTY = false;
			SCENE_EVENTS.clear();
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
		else if (!SCENE_EVENTS.isEmpty())
		{
			try
			{
				if (!INCREMENTAL_SCENE_ENABLED || !this.sceneUsable)
				{
					SCENE_EVENTS.clear();
					this.rebuildGpuScene(renderParams, tree);
				}
				else
				{
					this.applySceneEvents(tree);
				}
			}
			catch (Throwable t)
			{
				LOGGER.warn("[rawvk] incremental GPU scene update failed, rebuilding scene: " + t.getMessage());
				SCENE_EVENTS.clear();
				this.sceneUsable = false;
				try
				{
					this.rebuildGpuScene(renderParams, tree);
				}
				catch (Throwable rebuildError)
				{
					this.sceneUsable = false;
					LOGGER.warn("[rawvk] GPU LOD scene rebuild failed, falling back to CPU render list: " + rebuildError.getMessage());
				}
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
		long rebuildStart = System.nanoTime();
		SceneCollector collector = this.sceneCollector;
		collector.reset(tree, this.meshSections);
		int[] rootSlots = new int[MAX_SCENE_ROOTS];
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
			if (rootIndex >= 0)
			{
				if (rootCount < MAX_SCENE_ROOTS)
				{
					rootSlots[rootCount++] = rootIndex;
				}
				else
				{
					this.warnSceneLimit("roots", "too many GPU LOD scene roots (>" + MAX_SCENE_ROOTS + ")");
				}
			}
		}
		if (collector.overflow)
		{
			this.warnSceneLimit("collector", collector.overflowReason);
		}

		// geometry changed: the previous frame's HZB may no longer match the opaque scene
		this.hzbBuiltFrame = -1;
		VkDevice vk = this.deviceRef.vkDevice();
		for (int pass = 0; pass < 3; pass++)
		{
			int count = collector.wrapperCount[pass];
			for (int i = 0; i < count; i++)
			{
				int selector = collector.wrapperInts[pass][i * 4];
				if ((selector & 0x80000000) == 0)
				{
					BlazeTextureWrapper recordTexture = collector.recordTextures[pass][i];
					VulkanGpuTextureView recordView = (VulkanGpuTextureView) recordTexture.getTextureView();
					int handle = this.recordTextureCache.handle(this.resourceHeap, vk, recordTexture, recordView, this.frameCounter);
					collector.wrapperInts[pass][i * 4 + 1] = handle;
				}
			}
		}
		this.resetSceneCanonical();
		for (int i = 0; i < collector.nodeCount; i++)
		{
			long pos = collector.nodePositions[i];
			this.sceneNodePositions[i] = pos;
			this.sceneNodeByPos.put(pos, i);
			this.sceneNodeAllocated[i] = true;
			System.arraycopy(collector.nodeInts, i * SCENE_NODE_WORDS, this.sceneNodeWords, i * SCENE_NODE_WORDS, SCENE_NODE_WORDS);
		}
		this.sceneNodeHighWater = collector.nodeCount;
		this.sceneNodeUsedCount = collector.nodeCount;
		this.sceneNodeFreeCount = 0;
		for (int pass = 0; pass < 3; pass++)
		{
			int count = collector.wrapperCount[pass];
			this.sceneWrapperBump[pass] = count;
			System.arraycopy(collector.wrapperInts[pass], 0, this.sceneWrapperWords[pass], 0, count * SCENE_WRAPPER_WORDS);
		}
		this.sceneRootCount = rootCount;
		System.arraycopy(rootSlots, 0, this.sceneRoots, 0, rootCount);
		this.sceneIndexBuffer = collector.indexBuffer != 0L ? collector.indexBuffer : blazeGlobalIndexBuffer();
		this.sceneUsable = true;
		this.sceneFullRebuilds++;
		this.updateTreeSignature(tree);
		this.publishSceneSlot();
		{
			long rebuildNs = System.nanoTime() - rebuildStart;
			this.sceneRebuildsInWindow++;
			this.sceneRebuildNsInWindow += rebuildNs;
			if (rebuildNs > this.sceneRebuildMaxNsInWindow) { this.sceneRebuildMaxNsInWindow = rebuildNs; }
		}
		if (!this.sceneRebuiltOnce && collector.nodeCount > 0)
		{
			this.sceneRebuiltOnce = true;
			LOGGER.info("[rawvk] GPU LOD selection active (scene nodes=" + collector.nodeCount + ", roots=" + rootCount
					+ ", wrappers=" + collector.wrapperCount[0] + "/" + collector.wrapperCount[1] + "/" + collector.wrapperCount[2] + ")");
		}
	}


	// ==================== incremental GPU scene updates ====================

	private void resetSceneCanonical()
	{
		this.sceneNodeByPos.clear();
		Arrays.fill(this.sceneNodeAllocated, false);
		this.sceneNodeFreeCount = 0;
		this.sceneNodeHighWater = 0;
		this.sceneNodeUsedCount = 0;
		for (int pass = 0; pass < 3; pass++)
		{
			this.sceneWrapperBump[pass] = 0;
			this.sceneWrapperFree[pass].clear();
		}
		this.sceneRootCount = 0;
		Arrays.fill(this.sceneRoots, 0);
		this.sceneNodeCount = 0;
		this.sceneIndexBuffer = 0L;
		this.sceneTreeCenterX = Integer.MIN_VALUE;
		this.sceneTreeCenterZ = Integer.MIN_VALUE;
		this.sceneTreeDiameter = -1;
		this.sceneTreeRootDetail = -1;
	}

	private boolean treeSignatureMatches(LodQuadTree tree)
	{
		DhBlockPos2D center = tree.getCenterBlockPos();
		return center.x == this.sceneTreeCenterX && center.z == this.sceneTreeCenterZ
				&& tree.diameterInBlocks() == this.sceneTreeDiameter
				&& tree.treeRootDetailLevel == this.sceneTreeRootDetail;
	}

	private void updateTreeSignature(LodQuadTree tree)
	{
		DhBlockPos2D center = tree.getCenterBlockPos();
		this.sceneTreeCenterX = center.x;
		this.sceneTreeCenterZ = center.z;
		this.sceneTreeDiameter = tree.diameterInBlocks();
		this.sceneTreeRootDetail = tree.treeRootDetailLevel;
	}

	private void publishSceneSlot()
	{
		this.sceneVersion++;
		int slot = Math.floorMod(this.sceneVersion, SCENE_SLOTS);
		// Freed slots are zeroed in sceneNodeWords by removeSceneNodeSlot, so the canonical array can be
		// uploaded in one sequential copy instead of allocating wrappers for every node.
		int nodeWords = this.sceneNodeHighWater * SCENE_NODE_WORDS;
		if (nodeWords > 0)
		{
			writeWords(this.sceneNodeBuffers[slot], this.sceneNodeWords, 0, 0, nodeWords);
		}
		for (int pass = 0; pass < 3; pass++)
		{
			int count = this.sceneWrapperBump[pass];
			if (count > 0)
			{
				writeWords(this.sceneWrapperBuffers[slot][pass], this.sceneWrapperWords[pass], 0, 0, count * SCENE_WRAPPER_WORDS);
			}
		}
		this.currentSceneSlot = slot;
		this.sceneNodeCount = this.sceneNodeUsedCount;
	}

	private void applySceneEvents(LodQuadTree tree)
	{
		LongOpenHashSet seen = new LongOpenHashSet();
		boolean changed = false;
		Long eventPos;
		while ((eventPos = SCENE_EVENTS.poll()) != null)
		{
			if (!seen.add(eventPos.longValue()))
			{
				continue;
			}
			if (this.refreshSceneNode(tree, eventPos.longValue(), true))
			{
				changed = true;
			}
			this.sceneEventsApplied++;
		}
		if (changed)
		{
			// Selection/geometry changes can make the previous frame's depth pyramid stale
			// (e.g. parent fallback switching to children); keep HZB conservative and rebuild it.
			this.hzbBuiltFrame = -1;
			this.publishSceneSlot();
			this.sceneIncrementalUpdates++;
		}
	}

	private boolean refreshSceneNode(LodQuadTree tree, long startPos, boolean recomputeWrappers)
	{
		boolean changed = false;
		long pos = startPos;
		boolean wrappers = recomputeWrappers;
		for (int depth = 0; depth < 64; depth++)
		{
			changed |= this.refreshSingleSceneNode(tree, pos, wrappers);
			long parentPos = DhSectionPos.getParentPos(pos);
			if (tree.tryGetNode(parentPos) == null && !this.sceneNodeByPos.containsKey(parentPos))
			{
				break;
			}
			pos = parentPos;
			wrappers = false;
		}
		return changed;
	}

	private boolean refreshSingleSceneNode(LodQuadTree tree, long pos, boolean recomputeWrappers)
	{
		int slot = this.sceneNodeByPos.containsKey(pos) ? this.sceneNodeByPos.get(pos) : -1;
		QuadNode<LodRenderSection> quadNode = tree.tryGetNode(pos);
		LodRenderSection section = quadNode != null ? quadNode.value : null;
		LodBufferContainer container = section != null ? section.renderBufferContainer : null;
		boolean hasContainer = container != null && container.buffersUploaded;
		if (hasContainer && !this.meshSections.containsKey(pos) && RawVkGpuMesher.hasPendingMeshJob(pos))
		{
			// A GPU mesh job is still queued; don't expose the empty placeholder container as
			// renderable yet (it would mask fallback coverage and leave a one-frame hole).
			hasContainer = false;
		}

		int[] childSlots = { -1, -1, -1, -1 };
		boolean hasAnyChild = false;
		boolean childrenCover = true;
		for (int i = 0; i < 4; i++)
		{
			long childPos = DhSectionPos.getChildByIndex(pos, i);
			int cs = this.sceneNodeByPos.containsKey(childPos) ? this.sceneNodeByPos.get(childPos) : -1;
			childSlots[i] = cs;
			if (cs >= 0)
			{
				hasAnyChild = true;
				if (!this.sceneNodeCoverable(cs))
				{
					childrenCover = false;
				}
			}
			else if (tree.isSectionPosInBounds(childPos))
			{
				childrenCover = false;
			}
		}
		boolean exists = hasContainer || hasAnyChild;
		if (!exists)
		{
			if (slot >= 0)
			{
				this.removeSceneNodeSlot(slot);
				return true;
			}
			return false;
		}
		boolean created = slot < 0;
		if (created)
		{
			slot = this.allocSceneNodeSlot(pos);
			if (slot < 0)
			{
				return false;
			}
		}
		int base = slot * SCENE_NODE_WORDS;
		int[] w = this.sceneNodeScratch;
		w[0] = DhSectionPos.getCenterBlockPosX(pos);
		w[1] = DhSectionPos.getCenterBlockPosZ(pos);
		w[2] = DhSectionPos.getBlockWidth(pos);
		w[3] = DhSectionPos.getDetailLevel(pos);
		w[4] = DhSectionPos.getMinCornerBlockX(pos);
		w[5] = DhSectionPos.getMinCornerBlockZ(pos);
		long parentPos = DhSectionPos.getParentPos(pos);
		w[6] = this.sceneNodeByPos.containsKey(parentPos) ? this.sceneNodeByPos.get(parentPos) : -1;
		w[7] = (hasContainer ? 1 : 0) | (childrenCover ? 2 : 0);
		w[8] = childSlots[0];
		w[9] = childSlots[1];
		w[10] = childSlots[2];
		w[11] = childSlots[3];

		int oldFirst0 = -1;
		int oldFirst1 = -1;
		int oldFirst2 = -1;
		int oldCount0 = 0;
		int oldCount1 = 0;
		int oldCount2 = 0;
		if (!created)
		{
			oldFirst0 = this.sceneNodeWords[base + 12];
			oldCount0 = this.sceneNodeWords[base + 13];
			oldFirst1 = this.sceneNodeWords[base + 16];
			oldCount1 = this.sceneNodeWords[base + 17];
			oldFirst2 = this.sceneNodeWords[base + 20];
			oldCount2 = this.sceneNodeWords[base + 21];
		}
		boolean doWrappers = created || recomputeWrappers;
		if (doWrappers)
		{
			if (!created)
			{
				if (oldCount0 > 0) this.freeWrapperRange(0, oldFirst0, oldCount0);
				if (oldCount1 > 0) this.freeWrapperRange(1, oldFirst1, oldCount1);
				if (oldCount2 > 0) this.freeWrapperRange(2, oldFirst2, oldCount2);
			}
			SectionMeshEntry meshEntry = hasContainer ? this.meshSections.get(pos) : null;
			for (int pass = 0; pass < 3; pass++)
			{
				int count = 0;
				IDhApiVertexBufferWrapper[] wrapperList = null;
				if (hasContainer)
				{
					if (meshEntry != null)
					{
						count = (pass == 0 || (pass == 1 ? meshEntry.hasNoSsao : true)) ? 1 : 0;
					}
					else
					{
						wrapperList = pass == 0 ? container.getVboOpaqueWrappers()
								: (pass == 1 ? container.getVboWithoutSsaoWrappers() : container.getVboTransparentWrappers());
						if (wrapperList != null)
						{
							for (int i = 0; i < wrapperList.length; i++)
							{
								if (this.isValidCpuWrapper(wrapperList[i]))
								{
									count++;
								}
							}
						}
					}
				}
				int first = count > 0 ? this.allocWrapperRange(pass, count) : -1;
				if (count > 0 && first < 0)
				{
					count = 0;
				}
				if (count > 0)
				{
					if (meshEntry != null)
					{
						int ws = first * SCENE_WRAPPER_WORDS;
						this.sceneWrapperWords[pass][ws] = 0x80000000 | meshEntry.slot;
						this.sceneWrapperWords[pass][ws + 1] = 0;
						this.sceneWrapperWords[pass][ws + 2] = 0;
						this.sceneWrapperWords[pass][ws + 3] = 0;
					}
					else
					{
						VkDevice vk = this.deviceRef.vkDevice();
						int cursor = 0;
						for (int i = 0; i < wrapperList.length; i++)
						{
							if (!(wrapperList[i] instanceof BlazeVertexBufferWrapper wrapper) || !this.isValidCpuWrapper(wrapper))
							{
								continue;
							}
							GpuBuffer indexObject = wrapper.getIndexGpuBuffer();
							long indexBuffer = ((VulkanGpuBuffer) indexObject).vkBuffer();
							if (this.sceneIndexBuffer == 0L)
							{
								this.sceneIndexBuffer = indexBuffer;
							}
							else if (this.sceneIndexBuffer != indexBuffer)
							{
								throw new IllegalStateException("terrain buffers use different index buffers (single IBO expected)");
							}
							BlazeTextureWrapper recordTexture = wrapper.recordTexture;
							VulkanGpuTextureView recordView = (VulkanGpuTextureView) recordTexture.getTextureView();
							int handle = this.recordTextureCache.handle(this.resourceHeap, vk, recordTexture, recordView, this.frameCounter);
							int ws = (first + cursor) * SCENE_WRAPPER_WORDS;
							this.sceneWrapperWords[pass][ws] = wrapper.indexCount;
							this.sceneWrapperWords[pass][ws + 1] = handle;
							this.sceneWrapperWords[pass][ws + 2] = wrapper.minBlockY;
							this.sceneWrapperWords[pass][ws + 3] = wrapper.maxBlockY;
							cursor++;
						}
						if (cursor != count)
						{
							throw new IllegalStateException("inconsistent CPU wrapper count");
						}
					}
				}
				w[12 + pass * 4] = first;
				w[13 + pass * 4] = count;
				w[14 + pass * 4] = 0;
				w[15 + pass * 4] = 0;
			}
		}
		else
		{
			w[12] = oldFirst0; w[13] = oldCount0; w[14] = 0; w[15] = 0;
			w[16] = oldFirst1; w[17] = oldCount1; w[18] = 0; w[19] = 0;
			w[20] = oldFirst2; w[21] = oldCount2; w[22] = 0; w[23] = 0;
		}
		// recomputeWrappers may change wrapper-table words while the node's own words stay identical
		// (e.g. a section remeshed into a new GPU mesh slot with the same wrapper range).
		boolean changed = created || recomputeWrappers;
		if (!created)
		{
			for (int i = 0; i < SCENE_NODE_WORDS; i++)
			{
				if (this.sceneNodeWords[base + i] != w[i])
				{
					changed = true;
					break;
				}
			}
		}
		if (changed)
		{
			System.arraycopy(w, 0, this.sceneNodeWords, base, SCENE_NODE_WORDS);
		}
		for (int i = 0; i < 4; i++)
		{
			int ci = childSlots[i];
			if (ci >= 0 && this.sceneNodeWords[ci * SCENE_NODE_WORDS + 6] != slot)
			{
				this.sceneNodeWords[ci * SCENE_NODE_WORDS + 6] = slot;
				changed = true;
			}
		}
		boolean isRoot = tree.tryGetNode(DhSectionPos.getParentPos(pos)) == null;
		this.setSceneRoot(slot, isRoot);
		return changed;
	}

	private boolean isValidCpuWrapper(IDhApiVertexBufferWrapper apiWrapper)
	{
		if (!(apiWrapper instanceof BlazeVertexBufferWrapper wrapper))
		{
			return false;
		}
		if (!wrapper.uploaded || wrapper.vertexCount == 0 || wrapper.indexCount <= 0)
		{
			return false;
		}
		BlazeTextureWrapper recordTexture = wrapper.recordTexture;
		if (recordTexture == null || recordTexture.getTexture() == null || recordTexture.getTexture().isClosed())
		{
			return false;
		}
		if (!(recordTexture.getTextureView() instanceof VulkanGpuTextureView))
		{
			return false;
		}
		GpuBuffer indexObject = wrapper.getIndexGpuBuffer();
		return indexObject instanceof VulkanGpuBuffer && !indexObject.isClosed();
	}

	private boolean sceneNodeCoverable(int slot)
	{
		return (this.sceneNodeWords[slot * SCENE_NODE_WORDS + 7] & 3) != 0;
	}

	private boolean sceneNodeHasWrappers(int slot)
	{
		int base = slot * SCENE_NODE_WORDS;
		for (int pass = 0; pass < 3; pass++)
		{
			if (this.sceneNodeWords[base + 12 + pass * 4 + 1] > 0)
			{
				return true;
			}
		}
		return false;
	}

	private int allocSceneNodeSlot(long pos)
	{
		int slot;
		if (this.sceneNodeFreeCount > 0)
		{
			slot = this.sceneNodeFree[--this.sceneNodeFreeCount];
		}
		else
		{
			if (this.sceneNodeHighWater >= MAX_SCENE_NODES)
			{
				this.warnSceneLimit("nodes", "too many GPU LOD scene nodes (> " + MAX_SCENE_NODES + ")");
				return -1;
			}
			slot = this.sceneNodeHighWater++;
		}
		this.sceneNodeAllocated[slot] = true;
		this.sceneNodePositions[slot] = pos;
		this.sceneNodeByPos.put(pos, slot);
		this.sceneNodeUsedCount++;
		return slot;
	}

	private void removeSceneNodeSlot(int slot)
	{
		int base = slot * SCENE_NODE_WORDS;
		for (int pass = 0; pass < 3; pass++)
		{
			int count = this.sceneNodeWords[base + 12 + pass * 4 + 1];
			int first = this.sceneNodeWords[base + 12 + pass * 4];
			if (count > 0)
			{
				this.freeWrapperRange(pass, first, count);
			}
		}
		long pos = this.sceneNodePositions[slot];
		this.sceneNodeByPos.remove(pos);
		this.sceneNodeAllocated[slot] = false;
		this.sceneNodeUsedCount--;
		this.sceneNodeFree[this.sceneNodeFreeCount++] = slot;
		Arrays.fill(this.sceneNodeWords, base, base + SCENE_NODE_WORDS, 0);
		for (int i = 0; i < this.sceneRootCount; i++)
		{
			if (this.sceneRoots[i] == slot)
			{
				this.sceneRoots[i] = this.sceneRoots[--this.sceneRootCount];
				break;
			}
		}
	}

	private void setSceneRoot(int slot, boolean isRoot)
	{
		int index = -1;
		for (int i = 0; i < this.sceneRootCount; i++)
		{
			if (this.sceneRoots[i] == slot)
			{
				index = i;
				break;
			}
		}
		if (isRoot)
		{
			if (index < 0)
			{
				if (this.sceneRootCount < MAX_SCENE_ROOTS)
				{
					this.sceneRoots[this.sceneRootCount++] = slot;
				}
				else
				{
					this.warnSceneLimit("roots", "too many GPU LOD scene roots (>" + MAX_SCENE_ROOTS + ")");
				}
			}
		}
		else if (index >= 0)
		{
			this.sceneRoots[index] = this.sceneRoots[--this.sceneRootCount];
		}
	}

	private int allocWrapperRange(int pass, int count)
	{
		ArrayList<int[]> free = this.sceneWrapperFree[pass];
		for (int i = 0; i < free.size(); i++)
		{
			int[] range = free.get(i);
			if (range[1] >= count)
			{
				int start = range[0];
				if (range[1] == count)
				{
					free.remove(i);
				}
				else
				{
					range[0] += count;
					range[1] -= count;
				}
				return start;
			}
		}
		if (this.sceneWrapperBump[pass] + count > MAX_RECORD_SLOTS)
		{
			this.warnSceneLimit("wrappers", "too many terrain wrappers for pass " + pass + " (> " + MAX_RECORD_SLOTS + ")");
			return -1;
		}
		int start = this.sceneWrapperBump[pass];
		this.sceneWrapperBump[pass] += count;
		return start;
	}

	private void freeWrapperRange(int pass, int start, int count)
	{
		if (start < 0 || count <= 0)
		{
			return;
		}
		ArrayList<int[]> list = this.sceneWrapperFree[pass];
		int i = 0;
		while (i < list.size() && list.get(i)[0] < start)
		{
			i++;
		}
		list.add(i, new int[] { start, count });
		if (i + 1 < list.size())
		{
			int[] cur = list.get(i);
			int[] next = list.get(i + 1);
			if (cur[0] + cur[1] == next[0])
			{
				cur[1] += next[1];
				list.remove(i + 1);
			}
		}
		if (i > 0)
		{
			int[] prev = list.get(i - 1);
			int[] cur = list.get(i);
			if (prev[0] + prev[1] == cur[0])
			{
				prev[1] += cur[1];
				list.remove(i);
			}
		}
		// reclaim trailing free ranges so bump and the free list never overlap
		while (!list.isEmpty())
		{
			int[] last = list.get(list.size() - 1);
			if (last[0] + last[1] == this.sceneWrapperBump[pass])
			{
				this.sceneWrapperBump[pass] = last[0];
				list.remove(list.size() - 1);
			}
			else
			{
				break;
			}
		}
	}


	private void validateSceneCanonical(LodQuadTree tree)
	{
		if (tree == null) return;
		SceneCollector collector = this.sceneCollector;
		collector.reset(tree, this.meshSections);
		int collectorRootCount = 0;
		int[] collectorRoots = new int[MAX_SCENE_ROOTS];
		var rootPositions = tree.rootNodePosIterator();
		while (rootPositions.hasNext())
		{
			long rootPos = rootPositions.nextLong();
			QuadNode<LodRenderSection> root = tree.tryGetNode(rootPos);
			if (root == null) continue;
			int rootIndex = collector.collect(root);
			if (collector.overflow)
			{
				LOGGER.warn("[rawvk] scene validate: collector overflow: " + collector.overflowReason);
				return;
			}
			if (rootIndex >= 0 && collectorRootCount < MAX_SCENE_ROOTS) collectorRoots[collectorRootCount++] = rootIndex;
		}
		int positionMismatches = 0;
		int wordMismatches = 0;
		int countMismatches = 0;
		int wrapperMismatches = 0;
		int logged = 0;
		LongOpenHashSet collectorPositions = new LongOpenHashSet();
		for (int i = 0; i < collector.nodeCount; i++)
		{
			long pos = collector.nodePositions[i];
			collectorPositions.add(pos);
			if (!this.sceneNodeByPos.containsKey(pos))
			{
				positionMismatches++;
				if (logged++ < 5)
				{
					QuadNode<LodRenderSection> missNode = tree.tryGetNode(pos);
					LodRenderSection missSection = missNode != null ? missNode.value : null;
					LodBufferContainer missContainer = missSection != null ? missSection.renderBufferContainer : null;
					boolean missHasContainer = missContainer != null && missContainer.buffersUploaded;
					int missTreeKids = 0;
					int missSceneKids = 0;
					for (int k = 0; k < 4; k++)
					{
						long childPos = DhSectionPos.getChildByIndex(pos, k);
						if (tree.tryGetNode(childPos) != null) missTreeKids++;
						if (this.sceneNodeByPos.containsKey(childPos))
						{
							missSceneKids++;
						}
					}
					long missParentPos = DhSectionPos.getParentPos(pos);
					LOGGER.warn("[rawvk] scene validate: node missing pos=" + DhSectionPos.toString(pos)
						+ " treeNode=" + (missNode != null) + " hasContainer=" + missHasContainer
						+ " canRender=" + (missSection != null && missSection.canRender())
						+ " uploadInProgress=" + (missSection != null && missSection.gpuUploadInProgress())
						+ " uploadComplete=" + (missSection != null && missSection.gpuUploadComplete())
						+ " meshEntry=" + this.meshSections.containsKey(pos)
						+ " pendingJob=" + RawVkGpuMesher.hasPendingMeshJob(pos)
						+ " treeKids=" + missTreeKids + " sceneKids=" + missSceneKids
						+ " parentScene=" + this.sceneNodeByPos.containsKey(missParentPos)
						+ " parentTree=" + (tree.tryGetNode(missParentPos) != null));
				}
				continue;
			}
			int slot = this.sceneNodeByPos.get(pos);
			int cb = i * SCENE_NODE_WORDS;
			int sb = slot * SCENE_NODE_WORDS;
			for (int w = 0; w < 8; w++)
			{
				if (w == 6) { continue; } // parent index compared by position below
				if (collector.nodeInts[cb + w] != this.sceneNodeWords[sb + w])
				{
					wordMismatches++;
					if (logged++ < 5) LOGGER.warn("[rawvk] scene validate: word mismatch pos=" + DhSectionPos.toString(pos) + " w=" + w + " expected=" + collector.nodeInts[cb + w] + " actual=" + this.sceneNodeWords[sb + w]);
					break;
				}
			}
			{
				int expectedParent = collector.nodeInts[cb + 6];
				int actualParent = this.sceneNodeWords[sb + 6];
				long expectedParentPos = expectedParent >= 0 ? collector.nodePositions[expectedParent] : 0L;
				long actualParentPos = actualParent >= 0 ? this.sceneNodePositions[actualParent] : 0L;
				if (expectedParentPos != actualParentPos)
				{
					wordMismatches++;
					if (logged++ < 5) LOGGER.warn("[rawvk] scene validate: parent mismatch pos=" + DhSectionPos.toString(pos)
							+ " expectedPos=" + DhSectionPos.toString(expectedParentPos) + " actualPos=" + DhSectionPos.toString(actualParentPos));
				}
			}
			for (int c = 0; c < 4; c++)
			{
				int expectedChild = collector.nodeInts[cb + 8 + c];
				int actualChild = this.sceneNodeWords[sb + 8 + c];
				long expectedChildPos = expectedChild >= 0 ? collector.nodePositions[expectedChild] : 0L;
				long actualChildPos = actualChild >= 0 ? this.sceneNodePositions[actualChild] : 0L;
				if (expectedChildPos != actualChildPos)
				{
					wordMismatches++;
					if (logged++ < 5) LOGGER.warn("[rawvk] scene validate: child mismatch pos=" + DhSectionPos.toString(pos) + " c=" + c + " expectedPos=" + DhSectionPos.toString(expectedChildPos) + " actualPos=" + DhSectionPos.toString(actualChildPos));
					break;
				}
			}
			for (int pass = 0; pass < 3; pass++)
			{
				int expectedCount = collector.nodeInts[cb + 13 + pass * 4];
				int actualCount = this.sceneNodeWords[sb + 13 + pass * 4];
				if (expectedCount != actualCount)
				{
					countMismatches++;
					if (logged++ < 5) LOGGER.warn("[rawvk] scene validate: wrapper count mismatch pos=" + DhSectionPos.toString(pos) + " pass=" + pass + " expected=" + expectedCount + " actual=" + actualCount);
				}
				else
				{
					int expectedFirst = collector.nodeInts[cb + 12 + pass * 4];
					int actualFirst = this.sceneNodeWords[sb + 12 + pass * 4];
					for (int k = 0; k < expectedCount; k++)
					{
						int ew = collector.wrapperInts[pass][(expectedFirst + k) * SCENE_WRAPPER_WORDS];
						int aw = this.sceneWrapperWords[pass][(actualFirst + k) * SCENE_WRAPPER_WORDS];
						int ew1 = collector.wrapperInts[pass][(expectedFirst + k) * SCENE_WRAPPER_WORDS + 1];
						int aw1 = this.sceneWrapperWords[pass][(actualFirst + k) * SCENE_WRAPPER_WORDS + 1];
						int ew2 = collector.wrapperInts[pass][(expectedFirst + k) * SCENE_WRAPPER_WORDS + 2];
						int aw2 = this.sceneWrapperWords[pass][(actualFirst + k) * SCENE_WRAPPER_WORDS + 2];
						int ew3 = collector.wrapperInts[pass][(expectedFirst + k) * SCENE_WRAPPER_WORDS + 3];
						int aw3 = this.sceneWrapperWords[pass][(actualFirst + k) * SCENE_WRAPPER_WORDS + 3];
						boolean wordsDiffer = ((ew & 0x80000000) != 0)
								? (ew1 != aw1)
								: (ew2 != aw2 || ew3 != aw3);
						if (ew != aw || wordsDiffer)
						{
							wrapperMismatches++;
							if (logged++ < 5) LOGGER.warn("[rawvk] scene validate: wrapper mismatch pos=" + DhSectionPos.toString(pos) + " pass=" + pass + " expected=" + ew + " actual=" + aw);
						}
					}
				}
			}
		}
		int extraNodes = 0;
		for (long pos : this.sceneNodeByPos.keySet())
		{
			if (!collectorPositions.contains(pos))
			{
				extraNodes++;
			}
		}
		int rootMismatches = 0;
		if (collectorRootCount != this.sceneRootCount) rootMismatches = Math.abs(collectorRootCount - this.sceneRootCount);
		else
		{
			LongOpenHashSet actualRootPositions = new LongOpenHashSet();
			for (int i = 0; i < this.sceneRootCount; i++)
			{
				actualRootPositions.add(this.sceneNodePositions[this.sceneRoots[i]]);
			}
			for (int i = 0; i < collectorRootCount; i++)
			{
				if (!actualRootPositions.contains(collector.nodePositions[collectorRoots[i]]))
				{
					rootMismatches++;
				}
			}
		}
		LOGGER.info("[rawvk] scene validate: collectorNodes=" + collector.nodeCount + " canonicalNodes=" + this.sceneNodeUsedCount
				+ " missing=" + positionMismatches + " extra=" + extraNodes + " wordMismatches=" + wordMismatches
				+ " countMismatches=" + countMismatches + " wrapperMismatches=" + wrapperMismatches
				+ " roots expected=" + collectorRootCount + " actual=" + this.sceneRootCount + " rootMismatches=" + rootMismatches);
		int gpuNodeMismatches = 0;
		int gpuWrapperMismatches = 0;
		long nodePtr = this.sceneNodeBuffers[this.currentSceneSlot].mappedPointer();
		for (int i = 0; i < this.sceneNodeHighWater; i++)
		{
			if (!this.sceneNodeAllocated[i]) continue;
			for (int w = 0; w < SCENE_NODE_WORDS; w++)
			{
				int gpuWord = MemoryUtil.memGetInt(nodePtr + (long) (i * SCENE_NODE_WORDS + w) * 4L);
				if (gpuWord != this.sceneNodeWords[i * SCENE_NODE_WORDS + w])
				{
					gpuNodeMismatches++;
					if (logged++ < 10) LOGGER.warn("[rawvk] scene validate: GPU node mismatch slot=" + i + " w=" + w + " canonical=" + this.sceneNodeWords[i * SCENE_NODE_WORDS + w] + " gpu=" + gpuWord);
					break;
				}
			}
		}
		for (int pass = 0; pass < 3; pass++)
		{
			long wrapPtr = this.sceneWrapperBuffers[this.currentSceneSlot][pass].mappedPointer();
			for (int w = 0; w < this.sceneWrapperBump[pass] * SCENE_WRAPPER_WORDS; w++)
			{
				int gpuWord = MemoryUtil.memGetInt(wrapPtr + (long) w * 4L);
				if (gpuWord != this.sceneWrapperWords[pass][w])
				{
					gpuWrapperMismatches++;
					if (logged++ < 10) LOGGER.warn("[rawvk] scene validate: GPU wrapper mismatch pass=" + pass + " w=" + w + " canonical=" + this.sceneWrapperWords[pass][w] + " gpu=" + gpuWord);
					break;
				}
			}
		}
		LOGGER.info("[rawvk] scene validate: gpuSlot=" + this.currentSceneSlot + " gpuNodeMismatches=" + gpuNodeMismatches
				+ " gpuWrapperMismatches=" + gpuWrapperMismatches);
	}



	/** Descriptor handles for CPU record textures currently referenced by the canonical scene. */
	private IntOpenHashSet collectSceneRecordHandles()
	{
		IntOpenHashSet handles = new IntOpenHashSet();
		for (int pass = 0; pass < 3; pass++)
		{
			int words = this.sceneWrapperBump[pass] * SCENE_WRAPPER_WORDS;
			int[] table = this.sceneWrapperWords[pass];
			for (int i = 0; i + 1 < words; i += SCENE_WRAPPER_WORDS)
			{
				int selector = table[i];
				if ((selector & 0x80000000) == 0)
				{
					handles.add(table[i + 1]);
				}
			}
		}
		return handles;
	}

	private void logSceneStatsIfDue()
	{
		if (this.frameCounter > 0 && this.frameCounter % 240L == 0L)
		{
			LOGGER.info("[rawvk] scene stats: nodes=" + this.sceneNodeCount + " roots=" + this.sceneRootCount
					+ " wrappers=" + this.sceneWrapperBump[0] + "/" + this.sceneWrapperBump[1] + "/" + this.sceneWrapperBump[2]
					+ " events=" + this.sceneEventsApplied + " incremental=" + this.sceneIncrementalUpdates
					+ " fullRebuilds=" + this.sceneFullRebuilds + " hzbOpaque=" + this.sceneHzbFrames + "/240"
					+ " rebuildAvgMs=" + String.format(java.util.Locale.ROOT, "%.2f", this.sceneRebuildsInWindow > 0 ? this.sceneRebuildNsInWindow / 1e6 / this.sceneRebuildsInWindow : 0.0)
					+ " rebuildMaxMs=" + String.format(java.util.Locale.ROOT, "%.2f", this.sceneRebuildMaxNsInWindow / 1e6)
					+ " rebuildsWindow=" + this.sceneRebuildsInWindow
					+ " meshPending=" + RawVkGpuMesher.PENDING.size());
			this.sceneHzbFrames = 0;
			this.sceneRebuildsInWindow = 0L;
			this.sceneRebuildNsInWindow = 0L;
			this.sceneRebuildMaxNsInWindow = 0L;
			if (HZB_STATS && this.hzbStatsFrames > 0)
			{
				StringBuilder sb = new StringBuilder("[rawvk] hzb stats avg/frame (frames=" + this.hzbStatsFrames + "): ");
				String[] names = { "opaque", "nosa", "trans" };
				for (int pass = 0; pass < 3; pass++)
				{
					long total = this.hzbStatsTotals[pass * 3] / this.hzbStatsFrames;
					long frustum = this.hzbStatsTotals[pass * 3 + 1] / this.hzbStatsFrames;
					long hzb = this.hzbStatsTotals[pass * 3 + 2] / this.hzbStatsFrames;
					double pct = total > 0 ? (1000.0 * hzb / total) : 0.0;
					if (pass > 0) sb.append(" | ");
					sb.append(names[pass]).append(" items=").append(total).append(" frustumCulled=").append(frustum)
							.append(" hzbCulled=").append(hzb).append(" hzbPct=").append(Math.round(pct) / 10.0)
							.append(" visible=").append(total - frustum - hzb);
				}
				long[] why = new long[7];
				for (int i = 0; i < 7; i++) { why[i] = this.hzbStatsTotals[9 + i] / this.hzbStatsFrames; }
				sb.append(" | hzbDiag disabled=" ).append(why[0]).append(" clipW=").append(why[2])
						.append(" ndcZ=").append(why[3]).append(" rect=").append(why[4])
						.append(" notOccluded=").append(why[5]).append(" hzbZero=").append(why[6]);
				sb.append(" | quads=opaque:").append(this.hzbQuadTotals[0] / this.hzbStatsFrames)
						.append(" nosa:").append(this.hzbQuadTotals[1] / this.hzbStatsFrames)
						.append(" trans:").append(this.hzbQuadTotals[2] / this.hzbStatsFrames);
				if (MESH_CULL_STATS)
				{
					sb.append(" | meshCulled:").append(this.meshCulledQuads / this.hzbStatsFrames);
				}
				LOGGER.info(sb.toString());
				Arrays.fill(this.hzbStatsTotals, 0L);
				Arrays.fill(this.hzbQuadTotals, 0L);
				this.meshCulledQuads = 0L;
				this.hzbStatsFrames = 0;
			}
		}
	}


	private boolean debugSceneNodeSelected(int slot)
	{
		int cur = slot;
		int guard = 0;
		boolean first = true;
		while (true)
		{
			if (cur < 0 || cur >= MAX_SCENE_NODES || !this.sceneNodeAllocated[cur]) { return false; }
			int b = cur * SCENE_NODE_WORDS;
			int detail = this.sceneNodeWords[b + 3];
			int flags = this.sceneNodeWords[b + 7];
			boolean has = (flags & 1) != 0;
			boolean cover = (flags & 2) != 0;
			int expected = this.flightExpectedDetail(this.sceneNodeWords[b], this.sceneNodeWords[b + 1], this.sceneNodeWords[b + 2], detail);
			if (first)
			{
				boolean selects = (detail <= expected) ? has : (!cover && has);
				if (!selects) { return false; }
				first = false;
			}
			else
			{
				boolean descends = (detail <= expected) ? !has : (cover || !has);
				if (!descends) { return false; }
			}
			cur = this.sceneNodeWords[b + 6];
			if (cur < 0) { return true; }
			if (++guard >= 64) { return false; }
		}
	}

	private boolean debugFrustumVisible(int b, int minY, int maxY)
	{
		int width = this.sceneNodeWords[b + 2];
		int x0 = this.sceneNodeWords[b + 4];
		int z0 = this.sceneNodeWords[b + 5];
		int x1 = x0 + width;
		int z1 = z0 + width;
		for (int p = 0; p < 6; p++)
		{
			float nx = FRUSTUM_PLANES[p * 4];
			float ny = FRUSTUM_PLANES[p * 4 + 1];
			float nz = FRUSTUM_PLANES[p * 4 + 2];
			float pw = FRUSTUM_PLANES[p * 4 + 3];
			float cx = nx >= 0.0f ? (float)x1 : (float)x0;
			float cy = ny >= 0.0f ? (float)maxY : (float)minY;
			float cz = nz >= 0.0f ? (float)z1 : (float)z0;
			if (nx * cx + ny * cy + nz * cz + pw < 0.0f) { return false; }
		}
		return true;
	}

	private int flightExpectedDetail(int centerX, int centerZ, int width, int detail)
	{
		double dx = (double)(centerX - this.selectionPosX);
		double dz = (double)(centerZ - this.selectionPosZ);
		double dist = Math.max(Math.sqrt(dx * dx + dz * dz), 0.0001);
		if (this.sceneZoomMagnification > 1.0f && detail < 12)
		{
			double radius = width * (Math.sqrt(2.0) / 2.0);
			double along = dx * this.sceneZoomLookDirX + dz * this.sceneZoomLookDirZ;
			double across = Math.abs(dx * this.sceneZoomLookDirZ - dz * this.sceneZoomLookDirX);
			boolean inCone = along >= -radius
					&& along - radius <= this.sceneZoomMaxViewDistance
					&& across <= along * this.sceneZoomConeTanHalfAngle + radius;
			if (inCone)
			{
				dist = Math.max(dist / this.sceneZoomMagnification, 0.0001);
			}
		}
		int rawDetail = (int)(Math.log(dist / this.sceneDropOffUnit) / this.sceneDropOffLogBase);
		int clamped = Math.min(Math.max(rawDetail, this.sceneMaxLeafDetail), this.sceneMinRootDetail);
		return clamped + DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL;
	}

	/** Debug-only: dumps the canonical scene plus tree sections that are hidden placeholders or missing at their expected detail. */
	public void dumpFlightDebug(String filePath)
	{
		if (!FLIGHT_DEBUG)
		{
			return;
		}
		LodQuadTree tree = this.flightDebugTree;
		if (tree == null)
		{
			return;
		}
		try
		{
			// Compare the current canonical scene against a fresh collector right at the capture frame.
			this.validateSceneCanonical(tree);
			java.io.File file = new java.io.File(filePath);
			java.io.File parent = file.getParentFile();
			if (parent != null) { parent.mkdirs(); }
			try (java.io.PrintWriter out = new java.io.PrintWriter(file))
			{
				out.println("frame=" + this.frameCounter + " selPos=" + this.selectionPosX + "," + this.selectionPosZ
						+ " dropUnit=" + this.sceneDropOffUnit + " dropLogBase=" + this.sceneDropOffLogBase
						+ " maxLeaf=" + this.sceneMaxLeafDetail + " minRoot=" + this.sceneMinRootDetail
						+ " directFineLoad=" + System.getProperty("rawvk.directFineLoad", "true")
						+ " meshPending=" + RawVkGpuMesher.PENDING.size()
						+ " latest=" + RawVkGpuMesher.latestCount()
						+ " sceneNodes=" + this.sceneNodeUsedCount + " roots=" + this.sceneRootCount
						+ " highWater=" + this.sceneNodeHighWater + " free=" + this.sceneNodeFreeCount
						+ " treeCenter=" + tree.getCenterBlockPos().x + "," + tree.getCenterBlockPos().z
						+ " diameter=" + tree.diameterInBlocks() + " rootDetail=" + tree.treeRootDetailLevel);
				int selectedOpaqueCount = 0;
				int frustumCulledCount = 0;
				int badPageCount = 0;
				for (int i = 0; i < this.sceneNodeHighWater; i++)
				{
					if (!this.sceneNodeAllocated[i]) { continue; }
					int b = i * SCENE_NODE_WORDS;
					StringBuilder sceneLine = new StringBuilder();
					sceneLine.append("SCENE idx=").append(i)
							.append(" cx=").append(this.sceneNodeWords[b]).append(" cz=").append(this.sceneNodeWords[b + 1])
							.append(" w=").append(this.sceneNodeWords[b + 2]).append(" d=").append(this.sceneNodeWords[b + 3])
							.append(" flags=").append(this.sceneNodeWords[b + 7])
							.append(" wc=").append(this.sceneNodeWords[b + 13]).append(',')
							.append(this.sceneNodeWords[b + 17]).append(',').append(this.sceneNodeWords[b + 21]);
					sceneLine.append(" parent=").append(this.sceneNodeWords[b + 6]).append(" children=");
					for (int c = 0; c < 4; c++)
					{
						int ci = this.sceneNodeWords[b + 8 + c];
						if (c > 0) { sceneLine.append(','); }
						if (ci >= 0 && ci < MAX_SCENE_NODES && this.sceneNodeAllocated[ci])
						{
							int cb = ci * SCENE_NODE_WORDS;
							sceneLine.append('(').append(this.sceneNodeWords[cb]).append(',').append(this.sceneNodeWords[cb + 1]).append(')');
						}
						else
						{
							sceneLine.append(ci >= 0 ? ("stale" + ci) : "-");
						}
					}
					SectionMeshEntry meshEntry = this.meshSections.get(Long.valueOf(this.sceneNodePositions[i]));
					if (meshEntry != null && this.meshCountsBuffer != null)
					{
						long base = this.meshCountsBuffer.mappedPointer() + (long)meshEntry.slot * RawVkGpuMesher.SLOT_COUNTER_WORDS * 4L;
						sceneLine.append(" slot=").append(meshEntry.slot).append(" meshes=");
						for (int pass = 0; pass < 3; pass++)
						{
							int count = MemoryUtil.memGetInt(base + (long)pass * 4L);
							int minY = MemoryUtil.memGetInt(base + (long)(RawVkGpuMesher.SLOT_MIN_Y_WORD + pass) * 4L);
							int maxY = MemoryUtil.memGetInt(base + (long)(RawVkGpuMesher.SLOT_MAX_Y_WORD + pass) * 4L);
							if (pass > 0) { sceneLine.append('|'); }
							sceneLine.append(count).append(',').append(minY).append(',').append(maxY);
						}
						if (this.sceneNodeWords[b + 13] > 0 && this.debugSceneNodeSelected(i))
						{
							int count0 = MemoryUtil.memGetInt(base);
							if (count0 > 0)
							{
								selectedOpaqueCount++;
								int minY0 = MemoryUtil.memGetInt(base + (long)RawVkGpuMesher.SLOT_MIN_Y_WORD * 4L);
								int maxY0 = MemoryUtil.memGetInt(base + (long)RawVkGpuMesher.SLOT_MAX_Y_WORD * 4L);
								boolean validBounds = minY0 != Integer.MAX_VALUE && minY0 <= maxY0;
								int aMinY = validBounds ? this.lastWorldMinY + minY0 : this.lastWorldMinY;
								int aMaxY = validBounds ? this.lastWorldMinY + maxY0 : this.lastWorldMaxY;
								if (!this.debugFrustumVisible(b, aMinY, aMaxY))
								{
									frustumCulledCount++;
									if (frustumCulledCount <= 2000)
									{
										out.println("FRUSTUM_CULLED idx=" + i + " cx=" + this.sceneNodeWords[b] + " cz=" + this.sceneNodeWords[b + 1]
												+ " w=" + this.sceneNodeWords[b + 2] + " d=" + this.sceneNodeWords[b + 3]
												+ " slot=" + meshEntry.slot + " y=" + aMinY + ".." + aMaxY);
									}
								}
								int used = Math.min(count0, RawVkGpuMesher.OPAQUE_MAX_RECORDS);
								int pages = (used + RawVkGpuMesher.PAGE_RECORDS - 1) >> RawVkGpuMesher.PAGE_SHIFT;
								long ptBase = this.meshCountsBuffer.mappedPointer()
										+ (long)(MESH_PAGE_TABLE_BASE_WORD + meshEntry.slot * MESH_SLOT_PAGES + MESH_PASS_PAGE_OFFSET[0]) * 4L;
								for (int p = 0; p < pages; p++)
								{
									int pageId = MemoryUtil.memGetInt(ptBase + (long)p * 4L);
									if (pageId < 0 || pageId >= RawVkGpuMesher.MAX_PAGES)
									{
										badPageCount++;
										if (badPageCount <= 20)
										{
											out.println("BAD_PAGE idx=" + i + " cx=" + this.sceneNodeWords[b] + " cz=" + this.sceneNodeWords[b + 1]
													+ " d=" + this.sceneNodeWords[b + 3] + " slot=" + meshEntry.slot
													+ " page=" + p + " id=" + pageId + " pages=" + pages);
										}
										break;
									}
								}
							}
						}
					}
					out.println(sceneLine);
				}
				int total = 0;
				int hiddenCount = 0;
				int missingCount = 0;
				java.util.Iterator<QuadNode<LodRenderSection>> iterator = tree.nodeIterator();
				while (iterator.hasNext())
				{
					QuadNode<LodRenderSection> node = iterator.next();
					LodRenderSection section = node != null ? node.value : null;
					if (section == null) { continue; }
					long pos = node.sectionPos;
					if (!tree.isSectionPosInBounds(pos)) { continue; }
					total++;
					LodBufferContainer container = section.renderBufferContainer;
					boolean hasContainer = container != null && container.buffersUploaded;
					boolean hidden = hasContainer && !this.meshSections.containsKey(Long.valueOf(pos)) && RawVkGpuMesher.hasPendingMeshJob(pos);
					int cx = DhSectionPos.getCenterBlockPosX(pos);
					int cz = DhSectionPos.getCenterBlockPosZ(pos);
					int detail = DhSectionPos.getDetailLevel(pos);
					int expected = this.flightExpectedDetail(cx, cz, DhSectionPos.getBlockWidth(pos), detail);
					if (hidden)
					{
						hiddenCount++;
						out.println("HIDDEN cx=" + cx + " cz=" + cz + " w=" + DhSectionPos.getBlockWidth(pos)
								+ " d=" + detail + " expected=" + expected);
					}
					if ((!hasContainer || hidden) && detail <= expected && detail >= expected - 1)
					{
						missingCount++;
						StringBuilder chain = new StringBuilder();
						long parentPos = DhSectionPos.getParentPos(pos);
						for (int k = 0; k < 6; k++)
						{
							QuadNode<LodRenderSection> parentNode = tree.tryGetNode(parentPos);
							String state = "-";
							if (parentNode != null && parentNode.value != null)
							{
								LodBufferContainer parentContainer = parentNode.value.renderBufferContainer;
								boolean parentHasContainer = parentContainer != null && parentContainer.buffersUploaded;
								boolean parentHidden = parentHasContainer && !this.meshSections.containsKey(Long.valueOf(parentPos)) && RawVkGpuMesher.hasPendingMeshJob(parentPos);
								state = parentHidden ? "H" : (parentHasContainer ? "C" : "N");
							}
							chain.append(' ').append(state).append('@').append(DhSectionPos.getDetailLevel(parentPos));
							parentPos = DhSectionPos.getParentPos(parentPos);
						}
						out.println("MISS cx=" + cx + " cz=" + cz + " w=" + DhSectionPos.getBlockWidth(pos)
								+ " d=" + detail + " expected=" + expected + " hasContainer=" + hasContainer
								+ " hidden=" + hidden + " canRender=" + section.canRender()
								+ " uploadInProgress=" + section.gpuUploadInProgress()
								+ " chain=" + chain);
					}
				}
				out.println("SUMMARY treeNodes=" + total + " hiddenPlaceholders=" + hiddenCount + " missingExpected=" + missingCount);
				out.println("CHECK selectedOpaque=" + selectedOpaqueCount + " frustumCulled=" + frustumCulledCount + " badPages=" + badPageCount);
			}
		}
		catch (Throwable t)
		{
			LOGGER.warn("[rawvk] flight debug dump failed: " + t);
		}
	}

	private static void writeWords(RawVkHostBuffer buffer, int[] values, int srcWord, int dstWord, int wordCount)
	{
		if (wordCount <= 0)
		{
			return;
		}
		IntBuffer view = MemoryUtil.memByteBuffer(buffer.mappedPointer(), (int) buffer.size()).order(ByteOrder.nativeOrder()).asIntBuffer();
		view.position(dstWord);
		view.put(values, srcWord, wordCount);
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
		LodQuadTree tree;
		Long2ObjectOpenHashMap<SectionMeshEntry> meshSections;
		final int[] nodeInts = new int[MAX_SCENE_NODES * 24];
		final long[] nodePositions = new long[MAX_SCENE_NODES];
		int nodeCount = 0;
		final int[][] wrapperInts = {
				new int[MAX_RECORD_SLOTS * 4], new int[MAX_RECORD_SLOTS * 4], new int[MAX_RECORD_SLOTS * 4] };
		final int[] wrapperCount = new int[3];
		final BlazeTextureWrapper[][] recordTextures = {
				new BlazeTextureWrapper[MAX_RECORD_SLOTS], new BlazeTextureWrapper[MAX_RECORD_SLOTS], new BlazeTextureWrapper[MAX_RECORD_SLOTS] };
		final boolean[] coverable = new boolean[MAX_SCENE_NODES];
		long indexBuffer = 0L;
		boolean overflow = false;
		String overflowReason = "";

		SceneCollector() { }

		void reset(LodQuadTree tree, Long2ObjectOpenHashMap<SectionMeshEntry> meshSections)
		{
			for (int pass = 0; pass < 3; pass++)
			{
				int count = this.wrapperCount[pass];
				if (count > 0)
				{
					java.util.Arrays.fill(this.recordTextures[pass], 0, Math.min(count, MAX_RECORD_SLOTS), null);
				}
				this.wrapperCount[pass] = 0;
			}
			this.nodeCount = 0;
			this.indexBuffer = 0L;
			this.overflow = false;
			this.overflowReason = "";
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
			if (hasContainer && !this.meshSections.containsKey(quadNode.sectionPos) && RawVkGpuMesher.hasPendingMeshJob(quadNode.sectionPos))
			{
				hasContainer = false;
			}

			int[] childIndices = { -1, -1, -1, -1 };
			for (int i = 0; i < 4; i++)
			{
				QuadNode<LodRenderSection> child = quadNode.getChildByIndex(i);
				if (child != null)
				{
					childIndices[i] = this.collect(child);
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
			this.nodePositions[nodeIndex] = pos;
			int out = nodeIndex * 24;
			this.nodeInts[out] = DhSectionPos.getCenterBlockPosX(pos);
			this.nodeInts[out + 1] = DhSectionPos.getCenterBlockPosZ(pos);
			this.nodeInts[out + 2] = DhSectionPos.getBlockWidth(pos);
			this.nodeInts[out + 3] = DhSectionPos.getDetailLevel(pos);
			this.nodeInts[out + 4] = DhSectionPos.getMinCornerBlockX(pos);
			this.nodeInts[out + 5] = DhSectionPos.getMinCornerBlockZ(pos);
			this.nodeInts[out + 6] = -1; // parent scene-node index (patched below once this node exists)
			this.nodeInts[out + 7] = (hasContainer ? 1 : 0) | (childrenCover ? 2 : 0);
			this.nodeInts[out + 8] = childIndices[0];
			this.nodeInts[out + 9] = childIndices[1];
			this.nodeInts[out + 10] = childIndices[2];
			this.nodeInts[out + 11] = childIndices[3];
			this.coverable[nodeIndex] = hasContainer || childrenCover;
			for (int i = 0; i < 4; i++)
			{
				int ci = childIndices[i];
				if (ci >= 0) { this.nodeInts[ci * 24 + 6] = nodeIndex; }
			}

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
							}
							else
							{
								int slot = first + count;
								this.wrapperInts[pass][slot * 4] = 0x80000000 | meshEntry.slot;
								this.wrapperInts[pass][slot * 4 + 1] = 0;
								this.wrapperInts[pass][slot * 4 + 2] = 0;
								this.wrapperInts[pass][slot * 4 + 3] = 0;
								count++;
							}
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
							if (!(recordTexture.getTextureView() instanceof VulkanGpuTextureView recordView))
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
								break;
							}
							if (first + count >= MAX_RECORD_SLOTS || first + count >= GPU_MAX_ITEMS_PER_PASS)
							{
								this.overflow = true;
								this.overflowReason = "too many terrain wrappers for one pass (>" + MAX_RECORD_SLOTS + ")";
								break;
							}
							int slot = first + count;
							this.wrapperInts[pass][slot * 4] = wrapper.indexCount;
							this.wrapperInts[pass][slot * 4 + 1] = 0;
							this.wrapperInts[pass][slot * 4 + 2] = wrapper.minBlockY;
							this.wrapperInts[pass][slot * 4 + 3] = wrapper.maxBlockY;
							this.recordTextures[pass][slot] = recordTexture;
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

	/** Debug-only: requests a readback of the select/cull buffers of this frame, written from frame +3. */
	public void requestFlightGpuDump(String path)
	{
		if (!FLIGHT_DEBUG) { return; }
		this.flightGpuCaptureFrame = this.frameCounter;
		this.flightGpuCaptureSlot = this.frameSlotIndex;
		this.flightGpuDumpPath = path;
	}

	private void dumpFlightGpuFrame(int slot, int captureFrame, String path)
	{
		try (java.io.PrintWriter out = new java.io.PrintWriter(new java.io.File(path)))
		{
			RawVkHostBuffer countBuf = this.countBuffers[slot];
			long cp = countBuf.mappedPointer();
			int c0 = MemoryUtil.memGetInt(cp);
			int c1 = MemoryUtil.memGetInt(cp + 4L);
			int c2 = MemoryUtil.memGetInt(cp + 8L);
			int s0 = MemoryUtil.memGetInt(cp + 12L);
			int s1 = MemoryUtil.memGetInt(cp + 16L);
			int s2 = MemoryUtil.memGetInt(cp + 20L);
			out.println("frame=" + captureFrame + " slot=" + slot + " compactCounts=" + c0 + "," + c1 + "," + c2
					+ " selectCounts=" + s0 + "," + s1 + "," + s2);
			int[] selCounts = { s0, s1, s2 };
			int[] compactCounts = { c0, c1, c2 };
			long itemPtr = this.itemBuffers[slot].mappedPointer();
			long indPtr = this.indirectBuffers[slot].mappedPointer();
			for (int pass = 0; pass < 3; pass++)
			{
				int base = pass * GPU_MAX_ITEMS_PER_PASS;
				int cnt = Math.min(Math.max(selCounts[pass], 0), GPU_MAX_ITEMS_PER_PASS);
				for (int i = 0; i < cnt; i++)
				{
					long a = itemPtr + (long)(base + i) * DRAW_ITEM_BYTES;
					int m0 = MemoryUtil.memGetInt(a);
					int m1 = MemoryUtil.memGetInt(a + 4L);
					int m2 = MemoryUtil.memGetInt(a + 8L);
					int m3 = MemoryUtil.memGetInt(a + 12L);
					int m4 = MemoryUtil.memGetInt(a + 16L);
					int m5 = MemoryUtil.memGetInt(a + 20L);
					int m6 = MemoryUtil.memGetInt(a + 24L);
					int m7 = MemoryUtil.memGetInt(a + 28L);
					int m8 = MemoryUtil.memGetInt(a + 32L);
					int m9 = MemoryUtil.memGetInt(a + 36L);
					int m10 = MemoryUtil.memGetInt(a + 40L);
					int m11 = MemoryUtil.memGetInt(a + 44L);
					out.println("ITEM pass=" + pass + " i=" + i + " min=" + m4 + "," + m5 + "," + m6
							+ " max=" + m8 + "," + m9 + "," + m10 + " quads=" + (m7 / 6) + " w0=" + m0 + " w1=" + m1 + " w2=" + m2 + " w3=" + m3);
				}
				int indCnt = (pass < 2) ? Math.min(Math.max(compactCounts[pass], 0), cnt) : cnt;
				for (int j = 0; j < indCnt; j++)
				{
					long a = indPtr + (long)(base + j) * INDIRECT_STRIDE;
					int w0 = MemoryUtil.memGetInt(a);
					int w1 = MemoryUtil.memGetInt(a + 4L);
					int w2 = MemoryUtil.memGetInt(a + 8L);
					int w3 = MemoryUtil.memGetInt(a + 12L);
					int w4 = MemoryUtil.memGetInt(a + 16L);
					out.println("IND pass=" + pass + " j=" + j + " w=" + w0 + "," + w1 + "," + w2 + "," + w3 + "," + w4);
				}
			}
		}
		catch (Throwable t)
		{
			LOGGER.warn("[rawvk] flight gpu dump failed: " + t);
		}
	}

	private void pushCullData(VkCommandBuffer cmd, int passBase, int passCount, int countIndex, int compactMode,
			int hItems, int hIndirect, int hVisibleCount, MemoryStack stack)
	{
		ByteBuffer push = stack.malloc(CULL_PUSH_DATA_BYTES).order(ByteOrder.nativeOrder());
		for (int i = 0; i < 24; i++)
		{
			push.putFloat(FRUSTUM_PLANES[i]);
		}
		push.putInt(passBase);
		push.putInt(passCount);
		push.putInt(countIndex);
		push.putInt(compactMode);
		RawVkPushData.putHandle(push, 112, hItems);
		RawVkPushData.putHandle(push, 120, hIndirect);
		RawVkPushData.putHandle(push, 128, hVisibleCount);
		push.putInt(136, this.meshShaderUsable ? 1 : 0);
		push.putInt(140, HZB_STATS ? 1 : 0);
		ByteBuffer matrixSlice = push.duplicate().order(ByteOrder.nativeOrder());
		matrixSlice.position(144);
		matrixSlice.limit(208);
		if (this.cullPassIndex == 0 && this.hzbPrevViewProjValid)
		{
			// OPAQUE tests against the previous frame's HZB, so project with that frame's viewProj.
			for (int i = 0; i < 16; i++)
			{
				matrixSlice.putFloat(this.hzbPrevViewProj[i]);
			}
		}
		else
		{
			WORLD_VIEW_PROJ_MATRIX.get(matrixSlice);
		}
		boolean hzbUsable = HZB_ENABLED && this.hzbBuffer != null && this.hzbHandle >= 0
				&& this.hzbWidth == this.currentWidth && this.hzbHeight == this.currentHeight && this.hzbLevelCount > 0;
		int hzbMode = 0;
		if (hzbUsable)
		{
			if (this.cullPassIndex == 0)
			{
				// The opaque pass tests against the previous frame's opaque-depth pyramid, using that
				// frame's viewProj. Allow small camera motion with a wider conservative screen margin;
				// large camera jumps disable HZB for this pass (newly revealed geometry safety).
				hzbUsable = this.hzbBuiltFrame == (int) this.frameCounter - 1 && this.hzbPrevViewProjValid;
				if (hzbUsable)
				{
					boolean staticView = this.viewProjMatchesPrev();
					if (!staticView && !this.cameraMotionAllowsReprojection())
					{
						hzbUsable = false;
					}
					else
					{
						hzbMode = staticView ? 1 : 2;
					}
				}
			}
			else
			{
				hzbUsable = this.hzbBuiltFrame == (int) this.frameCounter;
				if (hzbUsable) { hzbMode = 1; }
			}
		}
		if (hzbUsable && this.cullPassIndex == 0)
		{
			this.sceneHzbFrames++;
		}
		RawVkPushData.putHandle(push, 208, hzbUsable ? this.hzbHandle : 0);
		push.putInt(216, Math.max(1, this.currentWidth));
		push.putInt(220, Math.max(1, this.currentHeight));
		push.putInt(224, Math.max(1, this.hzbLevelCount));
		push.putInt(228, hzbMode);
		push.position(CULL_PUSH_DATA_BYTES);
		push.flip();
		RawVkPushData.push(cmd, push);
	}

	private void timestampMark(VkCommandBuffer cmd, int mark, long stage)
	{
		if (this.timestamps != null && this.timestampSlot >= 0)
		{
			if (!this.timestampSlotReset)
			{
				this.timestamps.resetSlot(cmd, this.timestampSlot);
				this.timestampSlotReset = true;
			}
			this.timestamps.mark(cmd, this.timestampSlot, mark, stage);
		}
	}

	// ==================== HZB occlusion culling ====================

	private boolean ensureHzbTarget(VkCommandBuffer cmd, VkDevice vk, int width, int height)
	{
		if (this.hzbBuffer != null && this.hzbWidth == width && this.hzbHeight == height)
		{
			return true;
		}
		int w = Math.max(1, (width + 1) / 2);
		int h = Math.max(1, (height + 1) / 2);
		int offset = 0;
		int levels = 0;
		while (levels < this.hzbLevelW.length)
		{
			this.hzbLevelW[levels] = w;
			this.hzbLevelH[levels] = h;
			this.hzbLevelOffset[levels] = offset;
			offset += w * h;
			levels++;
			if (w == 1 && h == 1)
			{
				break;
			}
			w = (w + 1) / 2;
			h = (h + 1) / 2;
		}
		long bytes = (long) offset * 4L;
		RawVkDeviceBuffer newBuffer = RawVkDeviceBuffer.create(vk, RawVkRuntime.physicalDevice(),
				bytes, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		int newHandle = this.resourceHeap.createStorageBuffer(vk, newBuffer.deviceAddress(), newBuffer.size());
		if (this.hzbBuffer != null)
		{
			if (this.hzbHandle >= 0)
			{
				this.resourceHeap.retire(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, this.hzbHandle, this.frameCounter + 5L);
			}
			this.retiredHzb.add(new RetiredHzb(this.hzbBuffer, (int) (this.frameCounter + 5L)));
		}
		this.hzbBuffer = newBuffer;
		this.hzbHandle = newHandle;
		this.hzbWidth = width;
		this.hzbHeight = height;
		this.hzbLevelCount = levels;
		this.hzbBuiltFrame = -1;
		this.resourceHeap.flushUploads(cmd);
		LOGGER.info("[rawvk] HZB buffer allocated: " + width + "x" + height + " -> " + levels
				+ " levels, " + bytes + " bytes");
		return true;
	}

	/** Builds the reverse-Z min-depth pyramid from the just-rendered opaque depth image. */
	private boolean buildHzb(VkCommandBuffer cmd, VkDevice vk, int width, int height, int hDepth)
	{
		if (this.hzbPipeline == 0L)
		{
			return false;
		}
		if (!this.ensureHzbTarget(cmd, vk, width, height))
		{
			return false;
		}
		if (this.hzbLevelCount > this.hzbLevelW.length)
		{
			return false;
		}
		VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, this.hzbPipeline);
		for (int level = 0; level < this.hzbLevelCount; level++)
		{
			int srcW = level == 0 ? width : this.hzbLevelW[level - 1];
			int srcH = level == 0 ? height : this.hzbLevelH[level - 1];
			int srcOffset = level == 0 ? 0 : this.hzbLevelOffset[level - 1];
			int dstW = this.hzbLevelW[level];
			int dstH = this.hzbLevelH[level];
			try (MemoryStack stack = MemoryStack.stackPush())
			{
				ByteBuffer push = stack.malloc(HZB_PUSH_DATA_BYTES).order(ByteOrder.nativeOrder());
				RawVkPushData.putHandle(push, 0, level == 0 ? hDepth : 0);
				RawVkPushData.putHandle(push, 8, this.hzbHandle);
				push.putInt(16, srcW);
				push.putInt(20, srcH);
				push.putInt(24, srcOffset);
				push.putInt(28, level == 0 ? 1 : 0);
				push.putInt(32, dstW);
				push.putInt(36, dstH);
				push.putInt(40, this.hzbLevelOffset[level]);
				push.putInt(44, 0);
				push.position(HZB_PUSH_DATA_BYTES);
				push.flip();
				RawVkPushData.push(cmd, push);
			}
			VK12.vkCmdDispatch(cmd, (dstW + 7) / 8, (dstH + 7) / 8, 1);
			if (level + 1 < this.hzbLevelCount)
			{
				computeToComputeBarrier(cmd);
			}
		}
		this.hzbBuiltFrame = (int) this.frameCounter;
		return true;
	}

	private boolean viewProjMatchesPrev()
	{
		WORLD_VIEW_PROJ_MATRIX.get(this.hzbCurrentViewProj);
		for (int i = 0; i < 16; i++)
		{
			if (Math.abs(this.hzbCurrentViewProj[i] - this.hzbPrevViewProj[i]) > 1e-5f)
			{
				return false;
			}
		}
		return true;
	}

	private boolean cameraMotionAllowsReprojection()
	{
		if (!this.hzbPrevViewProjValid)
		{
			return false;
		}
		float dx = this.frameCamX - this.hzbPrevCamX;
		float dy = this.frameCamY - this.hzbPrevCamY;
		float dz = this.frameCamZ - this.hzbPrevCamZ;
		if (dx * dx + dy * dy + dz * dz > HZB_REPROJ_MAX_TRANSLATION * HZB_REPROJ_MAX_TRANSLATION)
		{
			return false;
		}
		WORLD_VIEW_MATRIX.get(this.hzbCurrentView);
		float trace = 0.0f;
		for (int col = 0; col < 3; col++)
		{
			for (int row = 0; row < 3; row++)
			{
				int idx = col * 4 + row;
				trace += this.hzbPrevView[idx] * this.hzbCurrentView[idx];
			}
		}
		return (trace - 1.0f) * 0.5f >= HZB_REPROJ_MIN_COS;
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

	private static void computeToComputeWriteBarrier(VkCommandBuffer commandBuffer)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default();
			barrier.srcStageMask(VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
			barrier.srcAccessMask(VK12.VK_ACCESS_SHADER_WRITE_BIT);
			barrier.dstStageMask(VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
			barrier.dstAccessMask(VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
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

	private void computeToDrawBarrier(VkCommandBuffer commandBuffer)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default();
			barrier.srcStageMask(VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
			barrier.srcAccessMask(VK12.VK_ACCESS_SHADER_WRITE_BIT);
			long dstStageMask = VK12.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK12.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT;
			if (this.meshShaderUsable)
			{
				// The meshlet path reads the culler's DrawItems / indirect data from the mesh shader stage.
				dstStageMask |= KHRSynchronization2.VK_PIPELINE_STAGE_2_MESH_SHADER_BIT_EXT;
			}
			barrier.dstStageMask(dstStageMask);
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

	private void destroyGraphicsPipelines(VkDevice vk)
	{
		if (this.opaquePipeline != 0L) { VK12.vkDestroyPipeline(vk, this.opaquePipeline, null); this.opaquePipeline = 0L; }
		if (this.noDiscardOpaquePipeline != 0L) { VK12.vkDestroyPipeline(vk, this.noDiscardOpaquePipeline, null); this.noDiscardOpaquePipeline = 0L; }
		if (this.transparentPipeline != 0L) { VK12.vkDestroyPipeline(vk, this.transparentPipeline, null); this.transparentPipeline = 0L; }
		if (this.meshOpaquePipeline != 0L) { VK12.vkDestroyPipeline(vk, this.meshOpaquePipeline, null); this.meshOpaquePipeline = 0L; }
		if (this.meshTransparentPipeline != 0L) { VK12.vkDestroyPipeline(vk, this.meshTransparentPipeline, null); this.meshTransparentPipeline = 0L; }
	}

	/** Compute pipelines do not depend on the render pass / attachment formats and survive target rebuilds. */
	private void destroyComputePipelines(VkDevice vk)
	{
		if (this.computePipeline != 0L) { VK12.vkDestroyPipeline(vk, this.computePipeline, null); this.computePipeline = 0L; }
		if (this.selectPipeline != 0L) { VK12.vkDestroyPipeline(vk, this.selectPipeline, null); this.selectPipeline = 0L; }
		if (this.transSortPipeline != 0L) { VK12.vkDestroyPipeline(vk, this.transSortPipeline, null); this.transSortPipeline = 0L; }
		if (this.cullGpuPipeline != 0L) { VK12.vkDestroyPipeline(vk, this.cullGpuPipeline, null); this.cullGpuPipeline = 0L; }
		if (this.meshPipeline != 0L) { VK12.vkDestroyPipeline(vk, this.meshPipeline, null); this.meshPipeline = 0L; }
		if (this.meshBoxPipeline != 0L) { VK12.vkDestroyPipeline(vk, this.meshBoxPipeline, null); this.meshBoxPipeline = 0L; }
		if (this.meshModelPipeline != 0L) { VK12.vkDestroyPipeline(vk, this.meshModelPipeline, null); this.meshModelPipeline = 0L; }
		if (this.hzbPipeline != 0L) { VK12.vkDestroyPipeline(vk, this.hzbPipeline, null); this.hzbPipeline = 0L; }
	}

	public void release()
	{
		VulkanDevice device = this.deviceRef;
		if (device != null)
		{
				try
			{
				VkDevice vk = device.vkDevice();
				VK12.vkDeviceWaitIdle(vk);
				this.destroyGraphicsPipelines(vk);
				this.destroyComputePipelines(vk);
				if (this.timestamps != null) { this.timestamps.destroy(); this.timestamps = null; }
				if (this.resourceHeap != null) { this.resourceHeap.destroy(vk); this.resourceHeap = null; }
				if (this.samplerHeap != null) { this.samplerHeap.destroy(vk); this.samplerHeap = null; }
				if (this.recordTextureCache != null) { this.recordTextureCache.clear(); this.recordTextureCache = null; }
				this.modelTableMirror.release();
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
				if (this.meshSlabHandleBuffer != null) { this.meshSlabHandleBuffer.destroy(); this.meshSlabHandleBuffer = null; }
				RawVkGpuMesher.releaseInputArena();
				if (this.meshInputArenaBuffer != null)
				{
					this.meshInputArenaBuffer.destroy();
					this.meshInputArenaBuffer = null;
				}
				for (RawVkDeviceBuffer slab : this.meshSlabs)
				{
					if (slab != null) { try { slab.destroy(); } catch (Throwable ignored) { } }
				}
				java.util.Arrays.fill(this.meshSlabs, null);
				for (RetiredSlab ra : this.retiredMeshSlabs)
				{
					try { ra.buffer.destroy(); } catch (Throwable ignored) { }
				}
				this.retiredMeshSlabs.clear();
				if (this.hzbBuffer != null) { try { this.hzbBuffer.destroy(); } catch (Throwable ignored) { } this.hzbBuffer = null; }
				for (RetiredHzb retired : this.retiredHzb)
				{
					try { retired.buffer.destroy(); } catch (Throwable ignored) { }
				}
				this.retiredHzb.clear();
			}
			catch (Throwable ignored)
			{
				// device may already be partially torn down
			}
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
		SCENE_EVENTS.clear();
		this.resetSceneCanonical();
		this.meshSlabCount = 0;
		this.meshSlabTableHandle = -1;
		java.util.Arrays.fill(this.meshSlabs, null);
		java.util.Arrays.fill(this.meshSlabHandles, -1);
		java.util.Arrays.fill(this.meshSlabUsedPages, 0);
		java.util.Arrays.fill(this.meshSlabFreeFrame, 0);
		java.util.Arrays.fill(this.slotPageAlloc, 0);
		java.util.Arrays.fill(this.slotDispatchFrame, 0);
		java.util.Arrays.fill(this.slotStatsRead, false);
		this.pendingStatsSlots.clear();
		this.retiredMeshSlabs.clear();
		this.meshFreeRunCount = 0;
		this.meshFreePageCount = 0;
		java.util.Arrays.fill(this.meshPageAllocated, false);
		this.meshPageAssigned = 0;
		this.meshPagePeakAssigned = 0;
		this.meshAllocFailLogged = false;
		this.meshSlotFailLogged = false;
		this.drawItemLimitWarned = false;
		this.meshSlotsCounted = 0L;
		this.meshCapHits = 0L;
		this.meshOverflowRecords = 0L;
		this.meshLostReported = 0;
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
		this.modelTableSlot = null;
		this.lightMapSlot = null;
		this.atlasSlot = null;
		this.lightMapSamplerSlot = null;
		this.atlasSamplerSlot = null;
		this.itemHandles = null;
		this.indirectHandles = null;
		this.countHandles = null;
		this.meshInputArenaHandle = -1;
		this.sceneNodeHandles = null;
		this.sceneWrapperHandles = null;
		this.meshCountsHandle = -1;
		this.hzbHandle = -1;
		this.hzbWidth = 0;
		this.hzbHeight = 0;
		this.hzbLevelCount = 0;
		this.hzbBuiltFrame = -1;
		this.hzbPrevViewProjValid = false;
		this.depthSlot = null;
		this.timestampSlot = -1;
		this.timestampSlotReset = false;
		SCENE_DIRTY = true;
		this.frameCounter = 0;
		this.frameIndexMod8 = 0;
		this.colorFormat = 0;
		this.depthFormat = 0;
		this.gpuFeatureCheck = 0;
		this.meshShaderUsable = false;
	}

	private static void check(int result, String what)
	{
		if (result != VK12.VK_SUCCESS)
		{
			throw new IllegalStateException(what + " failed: " + result);
		}
	}
}
