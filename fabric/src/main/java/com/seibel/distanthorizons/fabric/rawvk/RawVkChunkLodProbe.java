package com.seibel.distanthorizons.fabric.rawvk;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.seibel.distanthorizons.common.wrappers.chunk.ChunkWrapper;
import com.seibel.distanthorizons.common.wrappers.world.ClientLevelWrapper;
import com.seibel.distanthorizons.api.enums.config.EDhApiBlocksToAvoid;
import com.seibel.distanthorizons.api.enums.config.EDhApiDataCompressionMode;
import com.seibel.distanthorizons.api.enums.config.EDhApiGrassSideRendering;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiTransparency;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.AbstractDhApiRenderDefinition;
import com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiWorldGenerationStep;
import com.seibel.distanthorizons.core.config.Config;
import com.seibel.distanthorizons.core.dataObjects.fullData.FullDataPointIdMap;
import com.seibel.distanthorizons.core.dataObjects.render.textures.BlockRenderRegistry;
import com.seibel.distanthorizons.core.dataObjects.fullData.sources.FullDataSourceV2;
import com.seibel.distanthorizons.core.dataObjects.render.ColumnRenderSource;
import com.seibel.distanthorizons.core.dataObjects.transformers.FullDataToRenderDataTransformer;
import com.seibel.distanthorizons.core.dataObjects.transformers.LodDataBuilder;
import com.seibel.distanthorizons.core.dependencyInjection.SingletonInjector;
import com.seibel.distanthorizons.core.enums.EDhDirection;
import com.seibel.distanthorizons.coreapi.DependencyInjection.OverrideInjector;
import com.seibel.distanthorizons.core.generation.DhLightingEngine;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import com.seibel.distanthorizons.core.pos.blockPos.DhBlockPosMutable;
import com.seibel.distanthorizons.core.util.RenderDataPointUtil;
import com.seibel.distanthorizons.core.util.FullDataPointUtil;
import com.seibel.distanthorizons.core.util.LodUtil;
import com.seibel.distanthorizons.core.wrapperInterfaces.IWrapperFactory;
import com.seibel.distanthorizons.core.wrapperInterfaces.block.IBlockStateWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.chunk.IChunkWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IBiomeWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IClientLevelWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.ILevelWrapper;
import com.seibel.distanthorizons.fabric.mixins.client.MixinVulkanCommandEncoderAccessor;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuChunkColumnBuilder;
import com.seibel.distanthorizons.fabric.rawvk.GpuTerrainAttributeTables;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuChunkColumns;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodSection;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodSectionAssembler;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodSectionBlob;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodSectionChildUpdater;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodPaddedSection;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodPaddedSectionAssembler;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodRenderColumns;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodSectionRepo;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodSectionParentUpdater;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.RawChunkPayload;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.RawChunkPayloadExtractor;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.RawChunkPayloadWriter;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.level.chunk.LevelChunk;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTDescriptorHeap;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPipelineCreateFlags2CreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;

/**
 * Stage 1 opt-in parity probe (-Drawvk.chunkLodParity=true):
 * extracts a client chunk into RawChunkPayload v1, compares the CPU reference builder with
 * LodDataBuilder.createFromChunk, then dispatches chunk_lod.spv and compares GPU output with the CPU reference.
 * Also runs a small synthetic payload covering forceSingleBlock, empty columns, section boundaries and maxY.
 */
public final class RawVkChunkLodProbe
{
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	private static final boolean ENABLED = Boolean.getBoolean("rawvk.chunkLodParity");
	private static final boolean AUTO_EXIT = Boolean.getBoolean("rawvk.autoExit");
	private static final String SHADER_SPV = "/assets/distanthorizons/shaders/rawvk/chunk_lod.spv";

	private static int state = 0; // 0 wait, 1 dispatched, 2 done
	private static boolean failed = false;
	private static RawVkHostBuffer[] inputBuffers = new RawVkHostBuffer[2];
	private static RawVkHostBuffer[] outputBuffers = new RawVkHostBuffer[2];
	private static int[] inputHandles = { -1, -1 };
	private static int[] outputHandles = { -1, -1 };
	private static DescriptorHeap resourceHeap = null;
	private static long pipeline = 0L;
	private static int[][] payloads = null;
	private static int[][] expectedOutputs = null;
	private static String lodMismatch = null;
	private static double extractMs = 0.0;
	private static double cpuBuildMs = 0.0;
	private static long payloadBytes = 0L;
	private static final String SECTION_SHADER_SPV = "/assets/distanthorizons/shaders/rawvk/section_pack.spv";
	private static RawVkHostBuffer sectionInputBuffer = null;
	private static RawVkHostBuffer sectionScratchBuffer = null;
	private static RawVkHostBuffer sectionOutputBuffer = null;
	private static RawVkHostBuffer sectionMetaBuffer = null;
	private static int sectionInputHandle = -1;
	private static int sectionScratchHandle = -1;
	private static int sectionOutputHandle = -1;
	private static int sectionMetaHandle = -1;
	private static int[] sectionInputBase = null;
	private static int sectionChunkScratchWords = 0;
	private static long sectionPipeline = 0L;
	private static int[] sectionExpected = null;
	private static int[] sectionMeta = null;
	private static int[][] sectionChunkPayloads = null;
	private static int sectionHeight = 0;
	private static int sectionPointCount = 0;
	private static final String PARENT_SHADER_SPV = "/assets/distanthorizons/shaders/rawvk/parent_update.spv";
	private static long parentPipeline = 0L;
	private static ParentTestData realParentTest = null;
	private static ParentTestData syntheticParentTest = null;
	private static ParentGpuBuffers realParentGpu = null;
	private static ParentGpuBuffers syntheticParentGpu = null;
	private static final String CHILD_SHADER_SPV = "/assets/distanthorizons/shaders/rawvk/child_update.spv";
	private static long childPipeline = 0L;
	private static ChildTestData[] childTests = null;
	private static ChildGpuBuffers[] childGpu = null;
	private static String propagationMismatch = null;
	private static String sectionDbMismatch = null;
	private static String sectionDbSummary = null;
	private static String paddedMismatch = null;
	private static String paddedSummary = null;
	private static String attributeMismatch = null;
	private static String attributeSummary = null;
	private static String renderMismatch = null;
	private static String renderSummary = null;
	private static final String RENDER_SHADER_SPV = "/assets/distanthorizons/shaders/rawvk/render_transform.spv";
	private static long renderPipeline = 0L;
	private static int[] renderGpuPadded = null;
	private static int[] renderGpuBlockWords = null;
	private static int[] renderGpuTintWords = null;
	private static int[] renderGpuParams = null;
	private static int[] renderGpuExpected = null;
	private static String gpuRenderSummary = null;
	private static RawVkHostBuffer renderInputBuffer = null;
	private static RawVkHostBuffer renderBlockBuffer = null;
	private static RawVkHostBuffer renderTintBuffer = null;
	private static RawVkHostBuffer renderParamBuffer = null;
	private static RawVkHostBuffer renderOutputBuffer = null;
	private static int renderInputHandle = -1;
	private static int renderBlockHandle = -1;
	private static int renderTintHandle = -1;
	private static int renderParamHandle = -1;
	private static int renderOutputHandle = -1;
	private static final String JOB_SHADER_SPV = "/assets/distanthorizons/shaders/rawvk/job_pack.spv";
	private static long jobPipeline = 0L;
	private static int[] jobGpuExpected = null;
	private static int[] jobGpuLibraryWords = null;
	private static int[] jobGpuParams = null;
	private static int[] jobGpuScratchWords = null;
	private static int jobGpuOutputWords = 0;
	private static String jobGpuSummary = null;
	private static String jobGpuSkip = null;
	private static RawVkHostBuffer jobLibraryBuffer = null;
	private static RawVkHostBuffer jobParamBuffer = null;
	private static RawVkHostBuffer jobOutputBuffer = null;
	private static RawVkHostBuffer jobScratchBuffer = null;
	private static int jobLibraryHandle = -1;
	private static int jobParamHandle = -1;
	private static int jobOutputHandle = -1;
	private static int jobScratchHandle = -1;

	private RawVkChunkLodProbe() { }

	public static void tick()
	{
		if (!ENABLED || state >= 2)
		{
			return;
		}
		try
		{
			if (state == 0)
			{
				prepare();
			}
		}
		catch (Throwable t)
		{
			LOGGER.error("[rawvk] chunk LOD parity probe failed", t);
			failed = true;
			cleanup();
			state = 2;
			maybeExit();
		}
	}

	private static void prepare()
	{
		Minecraft mc = Minecraft.getInstance();
		ClientLevel level = mc.level;
		LocalPlayer player = mc.player;
		if (level == null || player == null)
		{
			return;
		}
		VulkanDevice device = RawVkRuntime.device();
		if (device == null)
		{
			return;
		}
		VkPhysicalDevice physicalDevice = RawVkRuntime.physicalDevice();
		if (physicalDevice == null)
		{
			return;
		}

		int centerCx = player.blockPosition().getX() >> 4;
		int centerCz = player.blockPosition().getZ() >> 4;
		LevelChunk[] chunks = new LevelChunk[9];
		int chunkIndex = 0;
		for (int dz = -1; dz <= 1; dz++)
		{
			for (int dx = -1; dx <= 1; dx++)
			{
				LevelChunk chunk = level.getChunkSource().getChunkNow(centerCx + dx, centerCz + dz);
				if (chunk == null)
				{
					return;
				}
				chunks[chunkIndex++] = chunk;
			}
		}

		ILevelWrapper levelWrapper = ClientLevelWrapper.getWrapper(level);
		if (levelWrapper == null)
		{
			return;
		}
		int sectionX = centerCx >> 2;
		int sectionZ = centerCz >> 2;
		LevelChunk[] sectionChunks = new LevelChunk[16];
		for (int lz = 0; lz < 4; lz++)
		{
			for (int lx = 0; lx < 4; lx++)
			{
				LevelChunk chunk = level.getChunkSource().getChunkNow(sectionX * 4 + lx, sectionZ * 4 + lz);
				if (chunk == null)
				{
					return;
				}
				sectionChunks[lx + lz * 4] = chunk;
			}
		}
		ChunkWrapper center = null;
		ArrayList<IChunkWrapper> nearby = new ArrayList<>(9);
		for (int i = 0; i < 9; i++)
		{
			ChunkWrapper wrapper = new ChunkWrapper(chunks[i], levelWrapper);
			nearby.add(wrapper);
			if (i == 4)
			{
				center = wrapper;
			}
		}
		center.createDhHeightMaps();
		DhLightingEngine.INSTANCE.lightChunk(center, nearby,
				levelWrapper.hasSkyLight() ? LodUtil.MAX_MC_LIGHT : LodUtil.MIN_MC_LIGHT);

		long t0 = System.nanoTime();
		int[] payloadReal = RawChunkPayloadExtractor.extract(levelWrapper, center);
		long t1 = System.nanoTime();
		int[] cpuReal = buildCpuExpected(payloadReal);
		long t2 = System.nanoTime();
		extractMs = (t1 - t0) / 1_000_000.0;
		cpuBuildMs = (t2 - t1) / 1_000_000.0;
		payloadBytes = (long) payloadReal.length * 4L;

		try (FullDataSourceV2 ds = LodDataBuilder.createFromChunk(levelWrapper, center))
		{
			lodMismatch = compareWithLodDataBuilder(payloadReal, cpuReal, ds);
		}
		LOGGER.info("[rawvk] chunk LOD CPU vs LodDataBuilder " + (lodMismatch == null ? "PASS" : "FAIL")
				+ (lodMismatch == null ? "" : " " + lodMismatch)
				+ " payloadWords=" + payloadReal.length + " bytes=" + payloadBytes
				+ " extractMs=" + String.format("%.2f", extractMs)
				+ " cpuBuildMs=" + String.format("%.2f", cpuBuildMs));

		int[] payloadSyn = buildSyntheticPayload();
		int[] cpuSyn = buildCpuExpected(payloadSyn);
		payloads = new int[][] { payloadReal, payloadSyn };
		expectedOutputs = new int[][] { cpuReal, cpuSyn };

		int[][] sectionPayloads = new int[16][];
		for (int ci = 0; ci < 16; ci++)
		{
			ChunkWrapper wrapper = new ChunkWrapper(sectionChunks[ci], levelWrapper);
			sectionPayloads[ci] = RawChunkPayloadExtractor.extract(levelWrapper, wrapper);
		}
		int genStep = EDhApiWorldGenerationStep.LIGHT.value;
		int compressionMode = Config.Common.LodBuilding.worldCompression.get().value;
		GpuLodSectionAssembler.Result sectionResult = GpuLodSectionAssembler.assemble(sectionPayloads, genStep, compressionMode);
		sectionChunkPayloads = sectionPayloads;
		sectionExpected = sectionResult.words;
		sectionHeight = sectionResult.height;
		sectionPointCount = GpuLodSection.pointCount(sectionResult.words);
		sectionMeta = buildSectionMeta(sectionResult.blockRemaps, sectionResult.biomeRemaps,
				sectionResult.minY, sectionResult.height, genStep, compressionMode);
		LOGGER.info("[rawvk] chunk LOD section prepared chunks=16 words=" + sectionResult.words.length
				+ " points=" + sectionPointCount
				+ " blockPalette=" + GpuLodSection.blockPaletteCount(sectionResult.words)
				+ " biomePalette=" + GpuLodSection.biomePaletteCount(sectionResult.words));

		realParentTest = buildRealParentTest(level, levelWrapper, sectionResult, compressionMode);
		if (realParentTest == null)
		{
			return;
		}
		syntheticParentTest = buildSyntheticParentTest(levelWrapper, sectionResult.words, compressionMode);
		childTests = buildChildTests(levelWrapper, sectionResult.words, realParentTest, syntheticParentTest, compressionMode);
		propagationMismatch = runPropagationTests(compressionMode, syntheticParentTest);
		runSectionDbGoldenTest(new int[][] {
				sectionResult.words,
				realParentTest.stepExpected[realParentTest.stepExpected.length - 1],
				syntheticParentTest.stepExpected[syntheticParentTest.stepExpected.length - 1]
		});
		runPaddedSectionTest(sectionResult.words);
		runAttributeTableTest((IClientLevelWrapper) levelWrapper, sectionResult.words);
		runRenderTransformTest((IClientLevelWrapper) levelWrapper, sectionResult.words);
		LOGGER.info("[rawvk] chunk LOD child prepared tests=" + childTests.length
				+ " propagation=" + (propagationMismatch == null ? "PASS" : "FAIL " + propagationMismatch));
		LOGGER.info("[rawvk] chunk LOD parent prepared realSteps=" + realParentTest.stepChildren.length
				+ " synSteps=" + syntheticParentTest.stepChildren.length
				+ " height=" + realParentTest.height
				+ " finalWords=" + realParentTest.stepExpected[realParentTest.stepExpected.length - 1].length
				+ " finalPoints=" + GpuLodSection.pointCount(realParentTest.stepExpected[realParentTest.stepExpected.length - 1]));

		uploadAndDispatch(device, physicalDevice);
	}

	private static int[] buildCpuExpected(int[] payload)
	{
		int height = RawChunkPayload.height(payload);
		int[] out = new int[GpuChunkColumns.wordsForHeight(height)];
		GpuChunkColumns.writeHeader(out, RawChunkPayload.chunkX(payload), RawChunkPayload.chunkZ(payload),
				RawChunkPayload.minY(payload), height);
		GpuChunkColumnBuilder.build(payload, out);
		return out;
	}

	private static String compareWithLodDataBuilder(int[] payload, int[] cpuOut, FullDataSourceV2 ds)
	{
		int chunkX = RawChunkPayload.chunkX(payload);
		int chunkZ = RawChunkPayload.chunkZ(payload);
		int height = RawChunkPayload.height(payload);
		int capacity = GpuChunkColumns.pointCapacity(height);
		int offsetX = (chunkX & 3) * 16;
		int offsetZ = (chunkZ & 3) * 16;
		for (int z = 0; z < 16; z++)
		{
			for (int x = 0; x < 16; x++)
			{
				int column = x + (z << 4);
				int base = GpuChunkColumns.columnBase(capacity, column);
				int count = cpuOut[base];
				LongArrayList list = ds.getColumnAtRelPos(offsetX + x, offsetZ + z);
				int lodCount = (list == null) ? 0 : list.size();
				if (count != lodCount)
				{
					return "column " + x + "," + z + " count cpuRef=" + count + " lod=" + lodCount;
				}
				for (int i = 0; i < count; i++)
				{
					int word0 = cpuOut[base + 1 + i * 2];
					int word1 = cpuOut[base + 2 + i * 2];
					int blockIndex = word0 & 0xFFFF;
					int biomeIndex = (word0 >>> 16) & 0xFFFF;
					long point = list.getLong(i);
					int id = FullDataPointUtil.getId(point);
					IBlockStateWrapper block = ds.mapping.getBlockStateWrapper(id);
					IBiomeWrapper biome = ds.mapping.getBiomeWrapper(id);
					String expectedBlock = RawChunkPayload.blockKey(payload, blockIndex);
					String expectedBiome = RawChunkPayload.biomeKey(payload, biomeIndex);
					if (!expectedBlock.equals(block.getSerialString()) || !expectedBiome.equals(biome.getSerialString()))
					{
						return "column " + x + "," + z + " point " + i
								+ " block/biome cpuRef=[" + expectedBlock + "," + expectedBiome + "] lod=["
								+ block.getSerialString() + "," + biome.getSerialString() + "]";
					}
					int heightField = word1 & 0xFFF;
					int minYRel = (word1 >>> 12) & 0xFFF;
					int sky = (word1 >>> 24) & 0xF;
					int blockLight = (word1 >>> 28) & 0xF;
					if (heightField != FullDataPointUtil.getHeight(point)
							|| minYRel != FullDataPointUtil.getBottomY(point)
							|| sky != FullDataPointUtil.getSkyLight(point)
							|| blockLight != FullDataPointUtil.getBlockLight(point))
					{
						return "column " + x + "," + z + " point " + i
								+ " fields cpuRef=[h=" + heightField + ",minY=" + minYRel + ",sky=" + sky + ",block=" + blockLight + "] lod=["
								+ "h=" + FullDataPointUtil.getHeight(point) + ",minY=" + FullDataPointUtil.getBottomY(point)
								+ ",sky=" + FullDataPointUtil.getSkyLight(point) + ",block=" + FullDataPointUtil.getBlockLight(point) + "]";
					}
				}
			}
		}
		return null;
	}

	private static void uploadAndDispatch(VulkanDevice device, VkPhysicalDevice physicalDevice)
	{
		VkDevice vk = device.vkDevice();
		resourceHeap = DescriptorHeap.createResource(vk, physicalDevice, 0, 128, 0);
		for (int i = 0; i < 2; i++)
		{
			int[] payload = payloads[i];
			int[] expected = expectedOutputs[i];
			inputBuffers[i] = RawVkHostBuffer.create(vk, physicalDevice,
					(long) payload.length * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			outputBuffers[i] = RawVkHostBuffer.create(vk, physicalDevice,
					(long) expected.length * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			copyInts(inputBuffers[i].mappedPointer(), payload);
			copyInts(outputBuffers[i].mappedPointer(), expected);
			inputHandles[i] = resourceHeap.createStorageBuffer(vk,
					inputBuffers[i].deviceAddress(), inputBuffers[i].size());
			outputHandles[i] = resourceHeap.createStorageBuffer(vk,
					outputBuffers[i].deviceAddress(), outputBuffers[i].size());
		}
		sectionChunkScratchWords = GpuChunkColumns.wordsForHeight(sectionHeight);
		sectionInputBase = new int[16];
		int totalInputWords = 0;
		for (int i = 0; i < 16; i++)
		{
			totalInputWords += sectionChunkPayloads[i].length;
		}
		int[] concatenated = new int[totalInputWords];
		int inputCursor = 0;
		for (int i = 0; i < 16; i++)
		{
			sectionInputBase[i] = inputCursor;
			System.arraycopy(sectionChunkPayloads[i], 0, concatenated, inputCursor, sectionChunkPayloads[i].length);
			inputCursor += sectionChunkPayloads[i].length;
		}
		sectionInputBuffer = RawVkHostBuffer.create(vk, physicalDevice, (long) totalInputWords * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		copyInts(sectionInputBuffer.mappedPointer(), concatenated);
		long scratchWords = (long) sectionChunkScratchWords * 16L;
		sectionScratchBuffer = RawVkHostBuffer.create(vk, physicalDevice, scratchWords * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		MemoryUtil.memSet(sectionScratchBuffer.mappedPointer(), 0, sectionScratchBuffer.size());
		for (int i = 0; i < 16; i++)
		{
			int[] header = new int[GpuChunkColumns.HEADER_WORDS];
			GpuChunkColumns.writeHeader(header, RawChunkPayload.chunkX(sectionChunkPayloads[i]), RawChunkPayload.chunkZ(sectionChunkPayloads[i]),
					RawChunkPayload.minY(sectionChunkPayloads[i]), RawChunkPayload.height(sectionChunkPayloads[i]));
			long ptr = sectionScratchBuffer.mappedPointer() + (long) i * sectionChunkScratchWords * 4L;
			for (int w = 0; w < header.length; w++)
			{
				MemoryUtil.memPutInt(ptr + (long) w * 4L, header[w]);
			}
		}
		int sectionPointsOffset = GpuLodSection.pointsOffset(sectionExpected);
		long maxPoints = (long) GpuLodSection.COLUMN_COUNT * GpuChunkColumns.pointCapacity(sectionHeight);
		long maxSectionWords = (long) sectionPointsOffset + maxPoints * 2L;
		sectionOutputBuffer = RawVkHostBuffer.create(vk, physicalDevice, maxSectionWords * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		MemoryUtil.memSet(sectionOutputBuffer.mappedPointer(), 0, sectionOutputBuffer.size());
		copyInts(sectionOutputBuffer.mappedPointer(), sectionExpected);
		sectionMetaBuffer = RawVkHostBuffer.create(vk, physicalDevice, (long) sectionMeta.length * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		copyInts(sectionMetaBuffer.mappedPointer(), sectionMeta);
		sectionInputHandle = resourceHeap.createStorageBuffer(vk, sectionInputBuffer.deviceAddress(), sectionInputBuffer.size());
		sectionScratchHandle = resourceHeap.createStorageBuffer(vk, sectionScratchBuffer.deviceAddress(), sectionScratchBuffer.size());
		sectionOutputHandle = resourceHeap.createStorageBuffer(vk, sectionOutputBuffer.deviceAddress(), sectionOutputBuffer.size());
		sectionMetaHandle = resourceHeap.createStorageBuffer(vk, sectionMetaBuffer.deviceAddress(), sectionMetaBuffer.size());
		realParentGpu = createParentGpuBuffers(vk, physicalDevice, realParentTest);
		syntheticParentGpu = createParentGpuBuffers(vk, physicalDevice, syntheticParentTest);
		childGpu = new ChildGpuBuffers[childTests.length];
		for (int i = 0; i < childTests.length; i++)
		{
			childGpu[i] = createChildGpuBuffers(vk, physicalDevice, childTests[i]);
		}
		if (renderGpuExpected != null)
		{
			renderInputBuffer = RawVkHostBuffer.create(vk, physicalDevice, (long) renderGpuPadded.length * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			copyInts(renderInputBuffer.mappedPointer(), renderGpuPadded);
			renderBlockBuffer = RawVkHostBuffer.create(vk, physicalDevice, (long) renderGpuBlockWords.length * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			copyInts(renderBlockBuffer.mappedPointer(), renderGpuBlockWords);
			renderTintBuffer = RawVkHostBuffer.create(vk, physicalDevice, (long) renderGpuTintWords.length * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			copyInts(renderTintBuffer.mappedPointer(), renderGpuTintWords);
			renderParamBuffer = RawVkHostBuffer.create(vk, physicalDevice, (long) renderGpuParams.length * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			copyInts(renderParamBuffer.mappedPointer(), renderGpuParams);
			renderOutputBuffer = RawVkHostBuffer.create(vk, physicalDevice, (long) renderGpuExpected.length * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			MemoryUtil.memSet(renderOutputBuffer.mappedPointer(), 0, renderOutputBuffer.size());
			renderInputHandle = resourceHeap.createStorageBuffer(vk, renderInputBuffer.deviceAddress(), renderInputBuffer.size());
			renderBlockHandle = resourceHeap.createStorageBuffer(vk, renderBlockBuffer.deviceAddress(), renderBlockBuffer.size());
			renderTintHandle = resourceHeap.createStorageBuffer(vk, renderTintBuffer.deviceAddress(), renderTintBuffer.size());
			renderParamHandle = resourceHeap.createStorageBuffer(vk, renderParamBuffer.deviceAddress(), renderParamBuffer.size());
			renderOutputHandle = resourceHeap.createStorageBuffer(vk, renderOutputBuffer.deviceAddress(), renderOutputBuffer.size());
		}
		if (jobGpuExpected != null)
		{
			jobLibraryBuffer = RawVkHostBuffer.create(vk, physicalDevice, (long) jobGpuLibraryWords.length * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			copyInts(jobLibraryBuffer.mappedPointer(), jobGpuLibraryWords);
			jobParamBuffer = RawVkHostBuffer.create(vk, physicalDevice, (long) jobGpuParams.length * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			copyInts(jobParamBuffer.mappedPointer(), jobGpuParams);
			jobOutputBuffer = RawVkHostBuffer.create(vk, physicalDevice, (long) jobGpuOutputWords * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			MemoryUtil.memSet(jobOutputBuffer.mappedPointer(), 0, jobOutputBuffer.size());
			jobScratchBuffer = RawVkHostBuffer.create(vk, physicalDevice, (long) jobGpuScratchWords.length * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			MemoryUtil.memSet(jobScratchBuffer.mappedPointer(), 0, jobScratchBuffer.size());
			jobLibraryHandle = resourceHeap.createStorageBuffer(vk, jobLibraryBuffer.deviceAddress(), jobLibraryBuffer.size());
			jobParamHandle = resourceHeap.createStorageBuffer(vk, jobParamBuffer.deviceAddress(), jobParamBuffer.size());
			jobOutputHandle = resourceHeap.createStorageBuffer(vk, jobOutputBuffer.deviceAddress(), jobOutputBuffer.size());
			jobScratchHandle = resourceHeap.createStorageBuffer(vk, jobScratchBuffer.deviceAddress(), jobScratchBuffer.size());
		}
		pipeline = createComputePipeline(vk, SHADER_SPV);
		sectionPipeline = createComputePipeline(vk, SECTION_SHADER_SPV);
		parentPipeline = createComputePipeline(vk, PARENT_SHADER_SPV);
		childPipeline = createComputePipeline(vk, CHILD_SHADER_SPV);
		if (renderGpuExpected != null)
		{
			renderPipeline = createComputePipeline(vk, RENDER_SHADER_SPV);
		}
		if (jobGpuExpected != null)
		{
			jobPipeline = createComputePipeline(vk, JOB_SHADER_SPV);
		}
		Object encoder = device.createCommandEncoder();
		VkCommandBuffer cmd = ((MixinVulkanCommandEncoderAccessor) encoder).rawvk$currentCommandBuffer();
		if (cmd == null)
		{
			throw new IllegalStateException("no current Vulkan command buffer");
		}
		resourceHeap.flushUploads(cmd);
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			resourceHeap.bindResource(cmd, stack);
			VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
			for (int i = 0; i < 2; i++)
			{
				ByteBuffer push = stack.malloc(32).order(ByteOrder.nativeOrder());
				RawVkPushData.putHandle(push, 0, inputHandles[i]);
				RawVkPushData.putHandle(push, 8, outputHandles[i]);
				push.putInt(16, 0);
				push.putInt(20, 0);
				push.putInt(24, 0);
				push.putInt(28, 0);
				push.position(32);
				push.flip();
				RawVkPushData.push(cmd, push, stack);
				VK12.vkCmdDispatch(cmd, 1, 1, 1);
			}
			for (int i = 0; i < 16; i++)
			{
				ByteBuffer push = stack.malloc(32).order(ByteOrder.nativeOrder());
				RawVkPushData.putHandle(push, 0, sectionInputHandle);
				RawVkPushData.putHandle(push, 8, sectionScratchHandle);
				push.putInt(16, sectionInputBase[i]);
				push.putInt(20, i * sectionChunkScratchWords);
				push.putInt(24, 0);
				push.putInt(28, 0);
				push.position(32);
				push.flip();
				RawVkPushData.push(cmd, push, stack);
				VK12.vkCmdDispatch(cmd, 1, 1, 1);
			}
		}
		computeBarrier(cmd);
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			resourceHeap.bindResource(cmd, stack);
			VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, sectionPipeline);
			for (int pass = 0; pass < 2; pass++)
			{
				ByteBuffer push = stack.malloc(32).order(ByteOrder.nativeOrder());
				RawVkPushData.putHandle(push, 0, sectionScratchHandle);
				RawVkPushData.putHandle(push, 8, sectionOutputHandle);
				RawVkPushData.putHandle(push, 16, sectionMetaHandle);
				push.putInt(24, pass);
				push.putInt(28, 0);
				push.position(32);
				push.flip();
				RawVkPushData.push(cmd, push, stack);
				VK12.vkCmdDispatch(cmd, 1, 1, 1);
				computeBarrier(cmd);
			}
		}
		recordParentUpdates(cmd, realParentGpu, realParentTest);
		recordParentUpdates(cmd, syntheticParentGpu, syntheticParentTest);
		for (int i = 0; i < childTests.length; i++)
		{
			recordChildUpdate(cmd, childGpu[i], childTests[i]);
		}
		if (renderPipeline != 0L)
		{
			try (MemoryStack stack = MemoryStack.stackPush())
			{
				resourceHeap.bindResource(cmd, stack);
				VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, renderPipeline);
				ByteBuffer push = stack.malloc(48).order(ByteOrder.nativeOrder());
				RawVkPushData.putHandle(push, 0, renderInputHandle);
				RawVkPushData.putHandle(push, 8, renderBlockHandle);
				RawVkPushData.putHandle(push, 16, renderTintHandle);
				RawVkPushData.putHandle(push, 24, renderOutputHandle);
				RawVkPushData.putHandle(push, 32, renderParamHandle);
				push.putInt(40, 0);
				push.putInt(44, 0);
				push.position(48);
				push.flip();
				RawVkPushData.push(cmd, push, stack);
				VK12.vkCmdDispatch(cmd, GpuLodRenderColumns.WIDTH, GpuLodRenderColumns.WIDTH, 1);
			}
			computeBarrier(cmd);
		}
		if (jobPipeline != 0L)
		{
			for (int pass = 0; pass < 2; pass++)
			{
				try (MemoryStack stack = MemoryStack.stackPush())
				{
					resourceHeap.bindResource(cmd, stack);
					VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, jobPipeline);
					ByteBuffer push = stack.malloc(48).order(ByteOrder.nativeOrder());
					RawVkPushData.putHandle(push, 0, renderOutputHandle);
					RawVkPushData.putHandle(push, 8, jobLibraryHandle);
					RawVkPushData.putHandle(push, 16, jobParamHandle);
					RawVkPushData.putHandle(push, 24, jobOutputHandle);
					RawVkPushData.putHandle(push, 32, jobScratchHandle);
					push.putInt(40, pass);
					push.putInt(44, 0);
					push.position(48);
					push.flip();
					RawVkPushData.push(cmd, push, stack);
					if (pass == 0)
					{
						VK12.vkCmdDispatch(cmd, 1, 1, 1);
					}
					else
					{
						VK12.vkCmdDispatch(cmd, 5, 5, 1);
					}
				}
				computeBarrier(cmd);
			}
		}
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default();
			barrier.srcStageMask(VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
			barrier.srcAccessMask(VK12.VK_ACCESS_SHADER_WRITE_BIT);
			barrier.dstStageMask(VK12.VK_PIPELINE_STAGE_HOST_BIT);
			barrier.dstAccessMask(VK12.VK_ACCESS_HOST_READ_BIT);
			VkDependencyInfo dependency = VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(barrier);
			KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dependency);
		}
		state = 1;
		RenderSystem.queueFencedTask(RawVkChunkLodProbe::finish);
	}

	private static void computeBarrier(VkCommandBuffer cmd)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default();
			barrier.srcStageMask(VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
			barrier.srcAccessMask(VK12.VK_ACCESS_SHADER_WRITE_BIT);
			barrier.dstStageMask(VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
			barrier.dstAccessMask(VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
			VkDependencyInfo dependency = VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(barrier);
			KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dependency);
		}
	}

	private static void finish()
	{
		try
		{
			for (int i = 0; i < 2; i++)
			{
				String label = (i == 0) ? "real" : "synthetic";
				int[] expected = expectedOutputs[i];
				int[] actual = new int[expected.length];
				readInts(outputBuffers[i].mappedPointer(), actual);
				int height = RawChunkPayload.height(payloads[i]);
				String mismatch = compareOutputs(expected, actual, height);
				if (mismatch != null)
				{
					failed = true;
					LOGGER.error("[rawvk] chunk LOD parity FAIL " + label + ": " + mismatch);
				}
				else
				{
					LOGGER.info("[rawvk] chunk LOD parity PASS " + label + " words=" + expected.length);
				}
			}
			if (sectionExpected != null)
			{
				int[] actual = new int[sectionExpected.length];
				readInts(sectionOutputBuffer.mappedPointer(), actual);
				String mismatch = compareSectionOutputs(sectionExpected, actual);
				if (mismatch != null)
				{
					failed = true;
					LOGGER.error("[rawvk] chunk LOD section parity FAIL: " + mismatch);
				}
				else
				{
					LOGGER.info("[rawvk] chunk LOD section parity PASS words=" + sectionExpected.length + " points=" + sectionPointCount);
				}
			}
			if (realParentTest != null && realParentGpu != null)
			{
				checkParentTest("real", realParentTest, realParentGpu);
			}
			if (syntheticParentTest != null && syntheticParentGpu != null)
			{
				checkParentTest("synthetic", syntheticParentTest, syntheticParentGpu);
			}
			if (childTests != null && childGpu != null)
			{
				for (int i = 0; i < childTests.length; i++)
				{
					checkChildTest(childTests[i], childGpu[i]);
				}
			}
			if (propagationMismatch != null)
			{
				failed = true;
				LOGGER.error("[rawvk] chunk LOD propagation flags FAIL: " + propagationMismatch);
			}
			else if (childTests != null)
			{
				LOGGER.info("[rawvk] chunk LOD propagation flags PASS upSteps=11 downSteps=20 guard=1");
			}
			if (sectionDbMismatch != null)
			{
				failed = true;
				LOGGER.error("[rawvk] chunk LOD db golden FAIL: " + sectionDbMismatch);
			}
			else if (sectionDbSummary != null)
			{
				LOGGER.info("[rawvk] chunk LOD db golden PASS " + sectionDbSummary);
			}
			if (paddedMismatch != null)
			{
				failed = true;
				LOGGER.error("[rawvk] chunk LOD padded section FAIL: " + paddedMismatch);
			}
			else if (paddedSummary != null)
			{
				LOGGER.info("[rawvk] chunk LOD padded section PASS " + paddedSummary);
			}
			if (attributeMismatch != null)
			{
				failed = true;
				LOGGER.error("[rawvk] chunk LOD attribute table FAIL: " + attributeMismatch);
			}
			else if (attributeSummary != null)
			{
				LOGGER.info("[rawvk] chunk LOD attribute table PASS " + attributeSummary);
			}
			if (renderMismatch != null)
			{
				failed = true;
				LOGGER.error("[rawvk] chunk LOD render transform FAIL: " + renderMismatch);
			}
			else if (renderSummary != null)
			{
				LOGGER.info("[rawvk] chunk LOD render transform PASS " + renderSummary);
			}
			if (renderOutputBuffer != null && renderGpuExpected != null)
			{
				int[] actual = new int[renderGpuExpected.length];
				readInts(renderOutputBuffer.mappedPointer(), actual);
				int mismatchCount = 0;
				StringBuilder detail = new StringBuilder();
				int maxSlices = renderGpuExpected[GpuLodRenderColumns.H_VERTICAL_SLICES];
				int pointsBase = renderGpuExpected[GpuLodRenderColumns.H_POINTS_OFFSET];
				for (int i = 0; i < renderGpuExpected.length; i++)
				{
					if (renderGpuExpected[i] == actual[i]) { continue; }
					mismatchCount++;
					if (mismatchCount <= 6)
					{
						String where;
						if (i < 32) { where = "header[" + i + "]"; }
						else if (i < pointsBase)
						{
							int rel = i - 32;
							int col = rel / 4;
							where = "col(" + (col % GpuLodRenderColumns.WIDTH) + "," + (col / GpuLodRenderColumns.WIDTH) + ").w" + (rel % 4);
						}
						else
						{
							int rel = i - pointsBase;
							int col = rel / (maxSlices * 4);
							int rem = rel % (maxSlices * 4);
							where = "pt(" + (col % GpuLodRenderColumns.WIDTH) + "," + (col / GpuLodRenderColumns.WIDTH) + ").s" + (rem / 4) + ".w" + (rem % 4);
						}
						detail.append(where).append(" exp=0x").append(Integer.toHexString(renderGpuExpected[i]))
								.append(" act=0x").append(Integer.toHexString(actual[i])).append("; ");
					}
				}
				if (mismatchCount > 0)
				{
					failed = true;
					LOGGER.error("[rawvk] chunk LOD GPU render transform FAIL: words=" + mismatchCount + " " + detail);
				}
				else
				{
					LOGGER.info("[rawvk] chunk LOD GPU render transform PASS " + gpuRenderSummary);
				}
			}
			if (jobGpuSkip != null)
			{
				LOGGER.info("[rawvk] chunk LOD GPU job pack SKIP " + jobGpuSkip);
			}
			else if (jobOutputBuffer != null && jobGpuExpected != null)
			{
				int[] expected = jobGpuExpected;
				int[] actual = new int[expected.length];
				readInts(jobOutputBuffer.mappedPointer(), actual);
				int setOffset = expected[RawVkGpuMesher.H_SET_OFFSET];
				int modelOffset = expected[RawVkGpuMesher.H_MODEL_OFFSET];
				int colOffset = expected[RawVkGpuMesher.H_COL_OFFSET];
				int pointOffset = expected[RawVkGpuMesher.H_POINT_OFFSET];
				int slices = expected[RawVkGpuMesher.H_VERTICAL_SLICES];
				int mismatchCount = 0;
				StringBuilder detail = new StringBuilder();
				for (int i = 0; i < expected.length; i++)
				{
					if (expected[i] == actual[i]) { continue; }
					mismatchCount++;
					if (mismatchCount <= 8)
					{
						String where;
						if (i < 32) { where = "header[" + i + "]"; }
						else if (i < modelOffset)
						{
							int rel = i - setOffset;
							where = "set[" + (rel / 24) + "].w" + (rel % 24);
						}
						else if (i < colOffset)
						{
							int rel = i - modelOffset;
							where = "model[" + (rel / 12) + "].w" + (rel % 12);
						}
						else if (i < pointOffset)
						{
							int rel = i - colOffset;
							int col = rel / 4;
							where = "col(" + (col % 66) + "," + (col / 66) + ").w" + (rel % 4);
						}
						else
						{
							int rel = i - pointOffset;
							int col = rel / (slices * 4);
							int rem = rel % (slices * 4);
							where = "pt(" + (col % 66) + "," + (col / 66) + ").s" + (rem / 4) + ".w" + (rem % 4);
						}
						detail.append(where).append(" exp=0x").append(Integer.toHexString(expected[i]))
								.append(" act=0x").append(Integer.toHexString(actual[i])).append("; ");
					}
				}
				if (mismatchCount > 0)
				{
					failed = true;
					LOGGER.error("[rawvk] chunk LOD GPU job pack FAIL: words=" + mismatchCount + " " + detail);
				}
				else
				{
					LOGGER.info("[rawvk] chunk LOD GPU job pack PASS " + jobGpuSummary);
				}
			}
			if (lodMismatch != null)
			{
				failed = true;
			}
			LOGGER.info("[rawvk] chunk LOD parity " + (failed ? "FAIL" : "PASS")
					+ " payloadBytes=" + payloadBytes
					+ " extractMs=" + String.format("%.2f", extractMs)
					+ " cpuBuildMs=" + String.format("%.2f", cpuBuildMs));
		}
		catch (Throwable t)
		{
			failed = true;
			LOGGER.error("[rawvk] chunk LOD parity probe failed while comparing", t);
		}
		finally
		{
			cleanup();
			state = 2;
			maybeExit();
		}
	}

	private static String compareOutputs(int[] expected, int[] actual, int height)
	{
		if (expected.length != actual.length)
		{
			return "output length expected=" + expected.length + " actual=" + actual.length;
		}
		for (int i = 0; i < GpuChunkColumns.HEADER_WORDS; i++)
		{
			if (expected[i] != actual[i])
			{
				return "header word " + i + " expected=" + Integer.toHexString(expected[i]) + " actual=" + Integer.toHexString(actual[i]);
			}
		}
		int capacity = GpuChunkColumns.pointCapacity(height);
		for (int column = 0; column < GpuChunkColumns.COLUMN_COUNT; column++)
		{
			int base = GpuChunkColumns.columnBase(capacity, column);
			int expectedCount = expected[base];
			int actualCount = actual[base];
			if (expectedCount != actualCount)
			{
				return "column " + column + " count expected=" + expectedCount + " actual=" + actualCount;
			}
			for (int i = 0; i < expectedCount; i++)
			{
				int pos = base + 1 + i * 2;
				if (expected[pos] != actual[pos] || expected[pos + 1] != actual[pos + 1])
				{
					return "column " + column + " point " + i
							+ " expected=[" + Integer.toHexString(expected[pos]) + "," + Integer.toHexString(expected[pos + 1]) + "]"
							+ " actual=[" + Integer.toHexString(actual[pos]) + "," + Integer.toHexString(actual[pos + 1]) + "]";
				}
			}
		}
		return null;
	}

	private static String compareSectionOutputs(int[] expected, int[] actual)
	{
		if (expected.length != actual.length)
		{
			return "output length expected=" + expected.length + " actual=" + actual.length;
		}
		int columnTableOffset = GpuLodSection.columnTableOffset(expected);
		int pointsOffset = GpuLodSection.pointsOffset(expected);
		for (int i = 0; i < expected.length; i++)
		{
			if (expected[i] != actual[i])
			{
				String where;
				if (i < GpuLodSection.HEADER_WORDS)
				{
					where = "header word " + i;
				}
				else if (i >= pointsOffset)
				{
					where = "point word " + (i - pointsOffset) + " (point " + ((i - pointsOffset) / 2) + ")";
				}
				else if (i >= columnTableOffset)
				{
					where = "column table word " + (i - columnTableOffset) + " (column " + ((i - columnTableOffset) / 2) + ")";
				}
				else
				{
					where = "palette word " + i;
				}
				return where + " expected=0x" + Integer.toHexString(expected[i]) + " actual=0x" + Integer.toHexString(actual[i]);
			}
		}
		return null;
	}

	private static int[] buildSyntheticPayload()
	{
		int height = 64;
		int sections = height / 16;
		String[] blockKeys = { "AIR", "syn:solid", "syn:liquid", "syn:flower" };
		int[] blockFlags = {
				RawChunkPayload.BLOCK_FLAG_AIR,
				RawChunkPayload.BLOCK_FLAG_SOLID | RawChunkPayload.BLOCK_FLAG_FULL_BLOCK | (16 << RawChunkPayload.BLOCK_OPACITY_SHIFT),
				RawChunkPayload.BLOCK_FLAG_LIQUID,
				0
		};
		String[] biomeKeys = { "syn:plains", "syn:forest" };
		int[][] sectionBlocks = new int[sections][];
		int[][] sectionBiomes = new int[sections][];
		int[][] sectionBlockLight = new int[sections][];
		int[][] sectionSkyLight = new int[sections][];
		for (int s = 0; s < sections; s++)
		{
			int[] biomes = new int[64];
			for (int yc = 0; yc < 4; yc++)
			{
				for (int zc = 0; zc < 4; zc++)
				{
					for (int xc = 0; xc < 4; xc++)
					{
						boolean forest = (s == 1 && yc == 1) || (xc == 2 && zc == 1);
						biomes[xc | (zc << 2) | (yc << 4)] = forest ? 1 : 0;
					}
				}
			}
			sectionBiomes[s] = biomes;
			int[] bl = new int[4096];
			int[] sl = new int[4096];
			for (int i = 0; i < 4096; i++)
			{
				bl[i] = (i * 7 + s * 3) & 15;
				sl[i] = (i * 5 + s + 9) & 15;
			}
			sectionBlockLight[s] = bl;
			sectionSkyLight[s] = sl;
		}
		int[] sec0 = new int[4096];
		int[] sec1 = new int[4096];
		int[] sec3 = new int[4096];
		int[] topHeightRel = new int[256];
		int[] topBiome = new int[256];
		for (int z = 0; z < 16; z++)
		{
			for (int x = 0; x < 16; x++)
			{
				int column = x + (z << 4);
				boolean empty = ((x + z) % 9) == 0;
				boolean top = ((x + 2 * z) % 13) == 0;
				if (!empty)
				{
					for (int y = 0; y <= 7; y++)
					{
						sec0[x | (z << 4) | (y << 8)] = 1;
					}
					int topBlock = (((x ^ z) & 1) == 0) ? 3 : 2;
					sec0[x | (z << 4) | (8 << 8)] = topBlock;
					if (top)
					{
						sec1[x | (z << 4) | (15 << 8)] = 1;
						sec3[x | (z << 4) | (15 << 8)] = 1;
					}
				}
				topHeightRel[column] = empty ? 0 : (top ? 63 : 8);
				topBiome[column] = ((x + z) & 3) == 0 ? 1 : 0;
			}
		}
		sectionBlocks[0] = sec0;
		sectionBlocks[1] = sec1;
		sectionBlocks[2] = null;
		sectionBlocks[3] = sec3;
		return RawChunkPayloadWriter.write(7, -9, 0, height, 0,
				blockKeys, blockFlags, biomeKeys, topHeightRel, topBiome,
				sectionBlocks, sectionBiomes, sectionBlockLight, sectionSkyLight);
	}

	private static long createComputePipeline(VkDevice vk, String resource)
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
				check(VK12.vkCreateComputePipelines(vk, VK12.VK_NULL_HANDLE, info, null, handle),
						"vkCreateComputePipelines(" + resource + ")");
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

	private static ByteBuffer readSpv(String resource)
	{
		try (InputStream in = RawVkChunkLodProbe.class.getResourceAsStream(resource))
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

	private static void copyInts(long mappedPointer, int[] values)
	{
		ByteBuffer buffer = MemoryUtil.memByteBuffer(mappedPointer, values.length * 4).order(ByteOrder.nativeOrder());
		buffer.asIntBuffer().put(values);
	}

	private static void readInts(long mappedPointer, int[] out)
	{
		ByteBuffer buffer = MemoryUtil.memByteBuffer(mappedPointer, out.length * 4).order(ByteOrder.nativeOrder());
		buffer.asIntBuffer().get(out);
	}


	private static int[] buildSectionMeta(int[][] blockRemaps, int[][] biomeRemaps,
			int minY, int height, int genStep, int compressionMode)
	{
		int scratchWordsPerChunk = GpuChunkColumns.wordsForHeight(height);
		int metaLength = 8 + 16 * 4;
		for (int i = 0; i < 16; i++)
		{
			metaLength += blockRemaps[i].length + biomeRemaps[i].length;
		}
		int[] meta = new int[metaLength];
		meta[0] = 16;
		meta[1] = minY;
		meta[2] = height;
		meta[3] = genStep;
		meta[4] = compressionMode;
		int pos = 8 + 16 * 4;
		for (int i = 0; i < 16; i++)
		{
			int entry = 8 + i * 4;
			meta[entry] = i * scratchWordsPerChunk;
			meta[entry + 1] = pos;
			System.arraycopy(blockRemaps[i], 0, meta, pos, blockRemaps[i].length);
			pos += blockRemaps[i].length;
		}
		for (int i = 0; i < 16; i++)
		{
			int entry = 8 + i * 4;
			meta[entry + 2] = pos;
			System.arraycopy(biomeRemaps[i], 0, meta, pos, biomeRemaps[i].length);
			pos += biomeRemaps[i].length;
		}
		return meta;
	}

	private static final class ParentTestData
	{
		final int[][] stepChildren;
		final int[][] stepExpected;
		final int[][] stepMeta;
		final int height;
		final String cpuMismatch;

		ParentTestData(int[][] stepChildren, int[][] stepExpected, int[][] stepMeta, int height, String cpuMismatch)
		{
			this.stepChildren = stepChildren;
			this.stepExpected = stepExpected;
			this.stepMeta = stepMeta;
			this.height = height;
			this.cpuMismatch = cpuMismatch;
		}
	}

	private static final class ParentGpuBuffers
	{
		RawVkHostBuffer dummyParent;
		int dummyParentHandle = -1;
		RawVkHostBuffer scratch;
		int scratchHandle = -1;
		RawVkHostBuffer[] children;
		int[] childHandles;
		RawVkHostBuffer[] outputs;
		int[] outputHandles;
		RawVkHostBuffer[] metas;
		int[] metaHandles;
	}

	private static final class SynthBlocks
	{
		final String airKey;
		final int airFlags;
		final String aKey;
		final int aFlags;
		final String bKey;
		final int bFlags;
		final String biomeKey;

		SynthBlocks(String airKey, int airFlags, String aKey, int aFlags, String bKey, int bFlags, String biomeKey)
		{
			this.airKey = airKey;
			this.airFlags = airFlags;
			this.aKey = aKey;
			this.aFlags = aFlags;
			this.bKey = bKey;
			this.bFlags = bFlags;
			this.biomeKey = biomeKey;
		}
	}

	private static ParentTestData buildRealParentTest(ClientLevel level, ILevelWrapper levelWrapper,
			GpuLodSectionAssembler.Result centerSection, int compressionMode)
	{
		int parentX = centerSection.sectionX >> 1;
		int parentZ = centerSection.sectionZ >> 1;
		int genStep = EDhApiWorldGenerationStep.LIGHT.value;
		int[][] children = new int[4][];
		for (int ci = 0; ci < 4; ci++)
		{
			int childX = parentX * 2 + (ci & 1);
			int childZ = parentZ * 2 + (ci >> 1);
			if (childX == centerSection.sectionX && childZ == centerSection.sectionZ)
			{
				children[ci] = centerSection.words;
				continue;
			}
			int[][] payloads = new int[16][];
			for (int lz = 0; lz < 4; lz++)
			{
				for (int lx = 0; lx < 4; lx++)
				{
					LevelChunk chunk = level.getChunkSource().getChunkNow(childX * 4 + lx, childZ * 4 + lz);
					if (chunk == null)
					{
						return null;
					}
					payloads[lx + lz * 4] = RawChunkPayloadExtractor.extract(levelWrapper,
							new ChunkWrapper(chunk, levelWrapper));
				}
			}
			children[ci] = GpuLodSectionAssembler.assemble(payloads, genStep, compressionMode).words;
		}
		int[][] expected = new int[4][];
		int[][] metas = new int[4][];
		int[] current = null;
		for (int ci = 0; ci < 4; ci++)
		{
			GpuLodSectionParentUpdater.Result result = GpuLodSectionParentUpdater.apply(current, children[ci], compressionMode);
			expected[ci] = result.words;
			metas[ci] = result.meta;
			current = result.words;
		}
		String cpuMismatch = compareParentWithFullDataSource(levelWrapper, children, expected[3]);
		return new ParentTestData(children, expected, metas, centerSection.height, cpuMismatch);
	}

	private static ParentTestData buildSyntheticParentTest(ILevelWrapper levelWrapper, int[] template, int compressionMode)
	{
		SynthBlocks blocks = selectSynthBlocks(template);
		int height = 16;
		int[] gen9 = new int[GpuLodSection.COLUMN_COUNT];
		int[] comp1 = new int[GpuLodSection.COLUMN_COUNT];
		Arrays.fill(gen9, EDhApiWorldGenerationStep.LIGHT.value);
		Arrays.fill(comp1, 1);
		int[] gen0 = gen9.clone();
		int[] comp0 = comp1.clone();
		int[][] overrides = {
				{ 26, 26, 5, 0 },
				{ 26, 27, 9, 1 },
				{ 27, 26, 9, 0 },
				{ 27, 27, 9, 0 }
		};
		for (int[] o : overrides)
		{
			int col = o[0] + o[1] * 64;
			gen0[col] = o[2];
			comp0[col] = o[3];
		}
		int[] genPlaceholder = new int[GpuLodSection.COLUMN_COUNT];
		Arrays.fill(genPlaceholder, 0xFF);
		int[][] children = new int[6][];
		children[0] = buildSyntheticSection(0, 0, 0, 0, height, blocks, gen0, comp0);
		children[1] = buildSyntheticSection(1, 0, 1, 0, height, blocks, gen9, comp1);
		children[2] = buildSyntheticSection(2, 0, 0, 1, height, blocks, gen9, comp1);
		children[3] = buildSyntheticSection(3, 0, 1, 1, height, blocks, gen9, comp1);
		children[4] = buildSyntheticSection(0, 1, 0, 0, height, blocks, gen0, comp0);
		children[5] = buildSyntheticSection(0, 2, 0, 0, height, blocks, genPlaceholder, comp1);
		int[][] expected = new int[6][];
		int[][] metas = new int[6][];
		int[] current = null;
		for (int ci = 0; ci < 6; ci++)
		{
			GpuLodSectionParentUpdater.Result result = GpuLodSectionParentUpdater.apply(current, children[ci], compressionMode);
			expected[ci] = result.words;
			metas[ci] = result.meta;
			current = result.words;
		}
		String cpuMismatch = compareParentWithFullDataSource(levelWrapper, children, expected[5]);
		return new ParentTestData(children, expected, metas, height, cpuMismatch);
	}

	private static SynthBlocks selectSynthBlocks(int[] template)
	{
		int blockCount = GpuLodSection.blockPaletteCount(template);
		if (blockCount <= 0 || GpuLodSection.biomePaletteCount(template) <= 0)
		{
			throw new IllegalStateException("template section has empty palette");
		}
		int airFlags = GpuLodSection.blockFlagsAt(template, 0);
		if ((airFlags & RawChunkPayload.BLOCK_FLAG_AIR) == 0)
		{
			throw new IllegalStateException("template block palette index 0 is not air");
		}
		int a = -1;
		int b = -1;
		for (int i = 1; i < blockCount; i++)
		{
			int flags = GpuLodSection.blockFlagsAt(template, i);
			if ((flags & RawChunkPayload.BLOCK_FLAG_AIR) != 0)
			{
				continue;
			}
			int opacity = (flags >>> RawChunkPayload.BLOCK_OPACITY_SHIFT) & RawChunkPayload.BLOCK_OPACITY_MASK;
			if (opacity != 16 || (flags & RawChunkPayload.BLOCK_FLAG_FULL_BLOCK) == 0)
			{
				continue;
			}
			if (a < 0) { a = i; }
			else if (b < 0) { b = i; break; }
		}
		if (a < 0)
		{
			throw new IllegalStateException("template palette has no opaque full block");
		}
		if (b < 0)
		{
			b = a;
		}
		return new SynthBlocks(
				GpuLodSection.blockKey(template, 0), airFlags,
				GpuLodSection.blockKey(template, a), GpuLodSection.blockFlagsAt(template, a),
				GpuLodSection.blockKey(template, b), GpuLodSection.blockFlagsAt(template, b),
				GpuLodSection.biomeKey(template, 0));
	}

	private static int[] buildSyntheticSection(int childIdx, int variant, int sectionX, int sectionZ,
			int height, SynthBlocks blocks, int[] genSteps, int[] compressions)
	{
		String[] blockKeys;
		int[] blockFlags;
		int[] roleToIndex;
		if (childIdx == 1)
		{
			blockKeys = new String[] { blocks.airKey, blocks.bKey, blocks.aKey };
			blockFlags = new int[] { blocks.airFlags, blocks.bFlags, blocks.aFlags };
			roleToIndex = new int[] { 0, 2, 1 };
		}
		else if (childIdx == 3)
		{
			blockKeys = new String[] { blocks.airKey, blocks.aKey };
			blockFlags = new int[] { blocks.airFlags, blocks.aFlags };
			roleToIndex = new int[] { 0, 1, -1 };
		}
		else
		{
			blockKeys = new String[] { blocks.airKey, blocks.aKey, blocks.bKey };
			blockFlags = new int[] { blocks.airFlags, blocks.aFlags, blocks.bFlags };
			roleToIndex = new int[] { 0, 1, 2 };
		}
		String[] biomeKeys = new String[] { blocks.biomeKey };
		int[][] columns = new int[GpuLodSection.COLUMN_COUNT][];
		for (int cz = 0; cz < 64; cz++)
		{
			for (int cx = 0; cx < 64; cx++)
			{
				int px = (childIdx & 1) * 32 + (cx >> 1);
				int pz = (childIdx >> 1) * 32 + (cz >> 1);
				int slot = (cx & 1) + ((cz & 1) << 1);
				columns[cx + cz * 64] = syntheticColumnPoints(px, pz, slot, childIdx, variant, height, roleToIndex);
			}
		}
		return buildGlsSectionWords(sectionX, sectionZ, 0, 0, height,
				blockKeys, blockFlags, biomeKeys, columns, genSteps, compressions);
	}

	private static int[] syntheticColumnPoints(int px, int pz, int slot, int childIdx, int variant,
			int height, int[] roleToIndex)
	{
		int[] roles = new int[3];
		int[] hs = new int[3];
		int[] bs = new int[3];
		int[] bls = new int[3];
		int[] sls = new int[3];
		int n = 0;
		boolean special = (childIdx == 0 && variant != 2);
		if (childIdx == 0 && variant == 2)
		{
			roles[0] = 2; hs[0] = height; bs[0] = 0; bls[0] = 3; sls[0] = 15; n = 1;
		}
		else if (special && pz == 10 && (px == 10 || px == 31))
		{
			roles[0] = 1; hs[0] = 8; bs[0] = 8; bls[0] = 14; sls[0] = 15;
			roles[1] = 2; hs[1] = 4; bs[1] = 4; bls[1] = 8; sls[1] = 10;
			roles[2] = 1; hs[2] = 4; bs[2] = 0; bls[2] = 0; sls[2] = 0;
			n = 3;
		}
		else if (special && px == 4 && pz == 4)
		{
			roles[0] = ((slot & 1) == 0) ? 1 : 2;
			hs[0] = height; bs[0] = 0;
			bls[0] = (slot == 0) ? 4 : (slot == 1) ? 8 : (slot == 2) ? 10 : 12;
			sls[0] = 15; n = 1;
		}
		else if (special && px == 5 && pz == 4)
		{
			int[] rs = { 1, 0, 0, 2 };
			int[] bl = { 6, 15, 2, 12 };
			roles[0] = rs[slot]; hs[0] = height; bs[0] = 0; bls[0] = bl[slot]; sls[0] = 15; n = 1;
		}
		else if (special && px == 6 && pz == 4)
		{
			roles[0] = 0; hs[0] = height; bs[0] = 0; bls[0] = 1 + slot; sls[0] = 15; n = 1;
		}
		else if (special && px == 7 && pz == 4)
		{
			int[] sl = { 4, 8, 12, 14 };
			roles[0] = 1; hs[0] = height; bs[0] = 0; bls[0] = 1 + slot; sls[0] = sl[slot]; n = 1;
		}
		else
		{
			roles[0] = 1; hs[0] = height; bs[0] = 0;
			bls[0] = (variant == 1 && px == 12 && pz == 12) ? 9 : 0;
			sls[0] = 15; n = 1;
		}
		int[] out = new int[n * 2];
		for (int i = 0; i < n; i++)
		{
			int blockIdx = roleToIndex[roles[i]];
			out[i * 2] = (blockIdx & 0xFFFF);
			out[i * 2 + 1] = (hs[i] & 0xFFF)
					| ((bs[i] & 0xFFF) << 12)
					| ((sls[i] & 0xF) << 24)
					| ((bls[i] & 0xF) << 28);
		}
		return out;
	}

	private static int[] buildGlsSectionWords(int sectionX, int sectionZ, int detail, int minY, int height,
			String[] blockKeys, int[] blockFlags, String[] biomeKeys, int[][] columnPoints,
			int[] genSteps, int[] compressions)
	{
		int pos = GpuLodSection.HEADER_WORDS;
		int blockFlagsOffset = pos;
		pos += blockKeys.length;
		int blockStringsOffset = pos;
		pos += glsStringWords(blockKeys);
		int biomeStringsOffset = pos;
		pos += glsStringWords(biomeKeys);
		int columnTableOffset = pos;
		pos += GpuLodSection.COLUMN_COUNT * GpuLodSection.COLUMN_WORDS;
		int pointsOffset = pos;
		int totalPoints = 0;
		int minGen = Integer.MAX_VALUE;
		int maxComp = 0;
		for (int c = 0; c < GpuLodSection.COLUMN_COUNT; c++)
		{
			totalPoints += columnPoints[c].length / 2;
			int b = genSteps[c] & 0xFF;
			int sg = (b >= 128) ? b - 256 : b;
			if (sg < minGen) { minGen = sg; }
			if ((compressions[c] & 0xFF) > maxComp) { maxComp = compressions[c] & 0xFF; }
		}
		int totalWords = pointsOffset + totalPoints * 2;
		int[] words = new int[totalWords];
		words[GpuLodSection.H_MAGIC] = GpuLodSection.MAGIC;
		words[GpuLodSection.H_VERSION] = GpuLodSection.VERSION;
		words[GpuLodSection.H_FLAGS] = (totalPoints == 0) ? GpuLodSection.FLAG_EMPTY : 0;
		words[GpuLodSection.H_DETAIL] = detail;
		words[GpuLodSection.H_SECTION_X] = sectionX;
		words[GpuLodSection.H_SECTION_Z] = sectionZ;
		words[GpuLodSection.H_MIN_Y] = minY;
		words[GpuLodSection.H_HEIGHT] = height;
		words[GpuLodSection.H_COLUMN_COUNT] = GpuLodSection.COLUMN_COUNT;
		words[GpuLodSection.H_POINT_COUNT] = totalPoints;
		words[GpuLodSection.H_BLOCK_PALETTE_COUNT] = blockKeys.length;
		words[GpuLodSection.H_BIOME_PALETTE_COUNT] = biomeKeys.length;
		words[GpuLodSection.H_BLOCK_FLAGS_OFFSET] = blockFlagsOffset;
		words[GpuLodSection.H_BLOCK_STRINGS_OFFSET] = blockStringsOffset;
		words[GpuLodSection.H_BIOME_STRINGS_OFFSET] = biomeStringsOffset;
		words[GpuLodSection.H_COLUMN_TABLE_OFFSET] = columnTableOffset;
		words[GpuLodSection.H_POINTS_OFFSET] = pointsOffset;
		words[GpuLodSection.H_TOTAL_WORDS] = totalWords;
		words[GpuLodSection.H_GEN_STEP] = minGen & 0xFF;
		words[GpuLodSection.H_COMPRESSION_MODE] = maxComp;
		System.arraycopy(blockFlags, 0, words, blockFlagsOffset, blockFlags.length);
		writeGlsStrings(words, blockStringsOffset, blockKeys);
		writeGlsStrings(words, biomeStringsOffset, biomeKeys);
		int pointCursor = 0;
		for (int c = 0; c < GpuLodSection.COLUMN_COUNT; c++)
		{
			int count = columnPoints[c].length / 2;
			int table = columnTableOffset + c * 2;
			words[table] = pointsOffset + pointCursor * 2;
			words[table + 1] = (count & 0xFFFF)
					| ((genSteps[c] & 0xFF) << 16)
					| ((compressions[c] & 0xFF) << 24);
			System.arraycopy(columnPoints[c], 0, words, pointsOffset + pointCursor * 2, count * 2);
			pointCursor += count;
		}
		return words;
	}

	private static int glsStringWords(String[] keys)
	{
		int words = 0;
		for (String key : keys)
		{
			words += 1 + ((key.getBytes(StandardCharsets.UTF_8).length + 3) >>> 2);
		}
		return words;
	}

	private static void writeGlsStrings(int[] words, int base, String[] keys)
	{
		int pos = base;
		for (String key : keys)
		{
			byte[] bytes = key.getBytes(StandardCharsets.UTF_8);
			words[pos++] = bytes.length;
			for (int i = 0; i < bytes.length; i += 4)
			{
				int word = 0;
				for (int j = 0; j < 4 && i + j < bytes.length; j++)
				{
					word |= (bytes[i + j] & 0xFF) << (j * 8);
				}
				words[pos++] = word;
			}
		}
	}

	private static String compareParentWithFullDataSource(ILevelWrapper levelWrapper, int[][] stepChildren, int[] expectedParent)
	{
		try
		{
			byte parentDetail = (byte) (DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL + GpuLodSection.detail(expectedParent));
			long parentPos = DhSectionPos.encode(parentDetail, GpuLodSection.sectionX(expectedParent), GpuLodSection.sectionZ(expectedParent));
			try (FullDataSourceV2 parent = FullDataSourceV2.createEmpty(parentPos))
			{
				for (int[] childSection : stepChildren)
				{
					try (FullDataSourceV2 child = sectionToFullDataSource(childSection, levelWrapper))
					{
						parent.updateFromDataSource(child);
					}
				}
				return compareParentWithDataSource(parent, expectedParent);
			}
		}
		catch (Throwable t)
		{
			return "exception " + t.getClass().getSimpleName() + ": " + t.getMessage();
		}
	}

	private static FullDataSourceV2 sectionToFullDataSource(int[] section, ILevelWrapper levelWrapper) throws IOException
	{
		if (!GpuLodSection.isSection(section))
		{
			throw new IOException("not a GLS1 section");
		}
		int blockCount = GpuLodSection.blockPaletteCount(section);
		int biomeCount = GpuLodSection.biomePaletteCount(section);
		if (blockCount <= 0 || biomeCount <= 0)
		{
			throw new IOException("empty section palette");
		}
		IWrapperFactory factory = SingletonInjector.INSTANCE.get(IWrapperFactory.class);
		IBlockStateWrapper[] blocks = new IBlockStateWrapper[blockCount];
		for (int i = 0; i < blockCount; i++)
		{
			blocks[i] = factory.deserializeBlockStateWrapper(GpuLodSection.blockKey(section, i), levelWrapper);
		}
		IBiomeWrapper[] biomes = new IBiomeWrapper[biomeCount];
		for (int i = 0; i < biomeCount; i++)
		{
			biomes[i] = factory.deserializeBiomeWrapper(GpuLodSection.biomeKey(section, i), levelWrapper);
		}
		byte absDetail = (byte) (DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL + GpuLodSection.detail(section));
		long pos = DhSectionPos.encode(absDetail, GpuLodSection.sectionX(section), GpuLodSection.sectionZ(section));
		FullDataPointIdMap mapping = new FullDataPointIdMap(pos);
		int[] pairIds = new int[blockCount * biomeCount];
		Arrays.fill(pairIds, -1);
		pairIds[0] = mapping.addIfNotPresentAndGetId(biomes[0], blocks[0]);
		int width = FullDataSourceV2.WIDTH * FullDataSourceV2.WIDTH;
		LongArrayList[] data = new LongArrayList[width];
		byte[] genSteps = new byte[width];
		byte[] compression = new byte[width];
		for (int c = 0; c < GpuLodSection.COLUMN_COUNT; c++)
		{
			int gx = c & 63;
			int gz = c >>> 6;
			int cpuIndex = gx * 64 + gz;
			int count = GpuLodSection.columnCount(section, c);
			int start = GpuLodSection.columnPointStart(section, c);
			LongArrayList list = new LongArrayList(count);
			for (int p = 0; p < count; p++)
			{
				int word0 = section[start + p * 2];
				int word1 = section[start + p * 2 + 1];
				int blockIdx = word0 & 0xFFFF;
				int biomeIdx = (word0 >>> 16) & 0xFFFF;
				int pairIndex = blockIdx * biomeCount + biomeIdx;
				int id = pairIds[pairIndex];
				if (id < 0)
				{
					id = mapping.addIfNotPresentAndGetId(biomes[biomeIdx], blocks[blockIdx]);
					pairIds[pairIndex] = id;
				}
				long dp = (Integer.toUnsignedLong(word1) << 32) | (id & 0xFFFFFFFFL);
				list.add(dp);
			}
			data[cpuIndex] = list;
			int colWord1 = GpuLodSection.columnWord1(section, c);
			genSteps[cpuIndex] = (byte) ((colWord1 >>> 16) & 0xFF);
			compression[cpuIndex] = (byte) ((colWord1 >>> 24) & 0xFF);
		}
		return FullDataSourceV2.createWithData(pos, mapping, data, genSteps, compression);
	}

	private static String compareParentWithDataSource(FullDataSourceV2 ds, int[] expected)
	{
		for (int c = 0; c < GpuLodSection.COLUMN_COUNT; c++)
		{
			int gx = c & 63;
			int gz = c >>> 6;
			int cpuIndex = gx * 64 + gz;
			LongArrayList column = ds.getColumnAtRelPos(gx, gz);
			int count = GpuLodSection.columnCount(expected, c);
			if (column.size() != count)
			{
				return "column (" + gx + "," + gz + ") count expected=" + count + " cpu=" + column.size();
			}
			int colWord1 = GpuLodSection.columnWord1(expected, c);
			int expGen = (colWord1 >>> 16) & 0xFF;
			int expComp = (colWord1 >>> 24) & 0xFF;
			int cpuGen = Byte.toUnsignedInt(ds.columnGenerationSteps.getByte(cpuIndex));
			int cpuComp = Byte.toUnsignedInt(ds.columnWorldCompressionMode.getByte(cpuIndex));
			if (expGen != cpuGen || expComp != cpuComp)
			{
				return "column (" + gx + "," + gz + ") gen/comp expected=" + expGen + "/" + expComp + " cpu=" + cpuGen + "/" + cpuComp;
			}
			int start = GpuLodSection.columnPointStart(expected, c);
			for (int p = 0; p < count; p++)
			{
				int word0 = expected[start + p * 2];
				int word1 = expected[start + p * 2 + 1];
				long dp = column.getLong(p);
				int id = FullDataPointUtil.getId(dp);
				String expBlock = GpuLodSection.blockKey(expected, word0 & 0xFFFF);
				String cpuBlock = ds.mapping.getBlockStateWrapper(id).getSerialString();
				if (!expBlock.equals(cpuBlock))
				{
					return "column (" + gx + "," + gz + ") point " + p + ") block expected=" + expBlock + " cpu=" + cpuBlock;
				}
				String expBiome = GpuLodSection.biomeKey(expected, (word0 >>> 16) & 0xFFFF);
				String cpuBiome = ds.mapping.getBiomeWrapper(id).getSerialString();
				if (!expBiome.equals(cpuBiome))
				{
					return "column (" + gx + "," + gz + ") point " + p + ") biome expected=" + expBiome + " cpu=" + cpuBiome;
				}
				int expHeight = word1 & 0xFFF;
				int expMinY = (word1 >>> 12) & 0xFFF;
				int expSky = (word1 >>> 24) & 0xF;
				int expBlockLight = (word1 >>> 28) & 0xF;
				if (FullDataPointUtil.getHeight(dp) != expHeight
						|| FullDataPointUtil.getBottomY(dp) != expMinY
						|| FullDataPointUtil.getSkyLight(dp) != expSky
						|| FullDataPointUtil.getBlockLight(dp) != expBlockLight)
				{
					return "column (" + gx + "," + gz + ") point " + p + ") data mismatch expected="
							+ expHeight + "/" + expMinY + "/" + expSky + "/" + expBlockLight + " cpu="
							+ FullDataPointUtil.getHeight(dp) + "/" + FullDataPointUtil.getBottomY(dp)
							+ "/" + FullDataPointUtil.getSkyLight(dp) + "/" + FullDataPointUtil.getBlockLight(dp);
				}
			}
		}
		return null;
	}

	private static ParentGpuBuffers createParentGpuBuffers(VkDevice vk, VkPhysicalDevice physicalDevice, ParentTestData data)
	{
		ParentGpuBuffers gpu = new ParentGpuBuffers();
		int steps = data.stepChildren.length;
		gpu.dummyParent = RawVkHostBuffer.create(vk, physicalDevice, 128L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		MemoryUtil.memSet(gpu.dummyParent.mappedPointer(), 0, gpu.dummyParent.size());
		gpu.dummyParentHandle = resourceHeap.createStorageBuffer(vk, gpu.dummyParent.deviceAddress(), gpu.dummyParent.size());
		gpu.children = new RawVkHostBuffer[steps];
		gpu.childHandles = new int[steps];
		gpu.outputs = new RawVkHostBuffer[steps];
		gpu.outputHandles = new int[steps];
		gpu.metas = new RawVkHostBuffer[steps];
		gpu.metaHandles = new int[steps];
		for (int i = 0; i < steps; i++)
		{
			int[] childWords = data.stepChildren[i];
			gpu.children[i] = RawVkHostBuffer.create(vk, physicalDevice, (long) childWords.length * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			copyInts(gpu.children[i].mappedPointer(), childWords);
			gpu.childHandles[i] = resourceHeap.createStorageBuffer(vk, gpu.children[i].deviceAddress(), gpu.children[i].size());
			int[] expected = data.stepExpected[i];
			gpu.outputs[i] = RawVkHostBuffer.create(vk, physicalDevice, (long) expected.length * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			long outPtr = gpu.outputs[i].mappedPointer();
			MemoryUtil.memSet(outPtr, 0, gpu.outputs[i].size());
			int columnTableOffset = GpuLodSection.columnTableOffset(expected);
			for (int w = 0; w < columnTableOffset; w++)
			{
				MemoryUtil.memPutInt(outPtr + (long) w * 4L, expected[w]);
			}
			gpu.outputHandles[i] = resourceHeap.createStorageBuffer(vk, gpu.outputs[i].deviceAddress(), gpu.outputs[i].size());
			int[] meta = data.stepMeta[i];
			gpu.metas[i] = RawVkHostBuffer.create(vk, physicalDevice, (long) meta.length * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			copyInts(gpu.metas[i].mappedPointer(), meta);
			gpu.metaHandles[i] = resourceHeap.createStorageBuffer(vk, gpu.metas[i].deviceAddress(), gpu.metas[i].size());
		}
		long stride = 2L + 2L * (data.height + 2L);
		long scratchWords = GpuLodSection.COLUMN_COUNT * stride + 1L + 128L;
		gpu.scratch = RawVkHostBuffer.create(vk, physicalDevice, scratchWords * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		gpu.scratchHandle = resourceHeap.createStorageBuffer(vk, gpu.scratch.deviceAddress(), gpu.scratch.size());
		return gpu;
	}

	private static void recordParentUpdates(VkCommandBuffer cmd, ParentGpuBuffers gpu, ParentTestData data)
	{
		int steps = data.stepChildren.length;
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			resourceHeap.bindResource(cmd, stack);
			VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, parentPipeline);
			for (int step = 0; step < steps; step++)
			{
				int parentHandle = (step == 0) ? gpu.dummyParentHandle : gpu.outputHandles[step - 1];
				for (int pass = 0; pass < 5; pass++)
				{
					ByteBuffer push = stack.malloc(48).order(ByteOrder.nativeOrder());
					RawVkPushData.putHandle(push, 0, parentHandle);
					RawVkPushData.putHandle(push, 8, gpu.childHandles[step]);
					RawVkPushData.putHandle(push, 16, gpu.outputHandles[step]);
					RawVkPushData.putHandle(push, 24, gpu.scratchHandle);
					RawVkPushData.putHandle(push, 32, gpu.metaHandles[step]);
					push.putInt(40, pass);
					push.putInt(44, 0);
					push.position(48);
					push.flip();
					RawVkPushData.push(cmd, push, stack);
					if (pass == 2 || pass == 3)
					{
						VK12.vkCmdDispatch(cmd, 1, 1, 1);
					}
					else
					{
						VK12.vkCmdDispatch(cmd, 2, 2, 1);
					}
					computeBarrier(cmd);
				}
			}
		}
	}

	private static String compareParentSteps(ParentTestData data, ParentGpuBuffers gpu)
	{
		for (int step = 0; step < data.stepExpected.length; step++)
		{
			int[] expected = data.stepExpected[step];
			int[] actual = new int[expected.length];
			readInts(gpu.outputs[step].mappedPointer(), actual);
			String mismatch = compareSectionOutputs(expected, actual);
			if (mismatch != null)
			{
				return "step " + step + " " + mismatch;
			}
		}
		return null;
	}

	private static final class ChildTestData
	{
		final String label;
		final int[] parent;
		final int[] existingChild;
		final int[] expected;
		final int[] meta;
		final int height;
		final String cpuMismatch;

		ChildTestData(String label, int[] parent, int[] existingChild, int[] expected, int[] meta,
				int height, String cpuMismatch)
		{
			this.label = label;
			this.parent = parent;
			this.existingChild = existingChild;
			this.expected = expected;
			this.meta = meta;
			this.height = height;
			this.cpuMismatch = cpuMismatch;
		}
	}

	private static final class ChildGpuBuffers
	{
		RawVkHostBuffer parent;
		int parentHandle = -1;
		RawVkHostBuffer child;
		int childHandle = -1;
		RawVkHostBuffer output;
		int outputHandle = -1;
		RawVkHostBuffer meta;
		int metaHandle = -1;
		RawVkHostBuffer scratch;
		int scratchHandle = -1;
	}

	private static ChildTestData[] buildChildTests(ILevelWrapper levelWrapper, int[] template,
			ParentTestData realParent, ParentTestData syntheticParent, int compressionMode)
	{
		ChildTestData[] tests = new ChildTestData[3];
		int[] realParentFinal = realParent.stepExpected[realParent.stepExpected.length - 1];
		int[] realChild = realParent.stepChildren[0];
		GpuLodSectionChildUpdater.Result emptyRes = GpuLodSectionChildUpdater.apply(null, realParentFinal, 0, compressionMode);
		tests[0] = new ChildTestData("real-empty", realParentFinal, null, emptyRes.words, emptyRes.meta,
				emptyRes.height, compareChildWithFullDataSource(levelWrapper, null, realParentFinal, emptyRes.words));
		GpuLodSectionChildUpdater.Result existingRes = GpuLodSectionChildUpdater.apply(realChild, realParentFinal, 0, compressionMode);
		tests[1] = new ChildTestData("real-existing", realParentFinal, realChild, existingRes.words, existingRes.meta,
				existingRes.height, compareChildWithFullDataSource(levelWrapper, realChild, realParentFinal, existingRes.words));

		SynthBlocks blocks = selectSynthBlocks(template);
		int height = 16;
		String[] blockKeys = new String[] { blocks.airKey, blocks.aKey, blocks.bKey };
		int[] blockFlags = new int[] { blocks.airFlags, blocks.aFlags, blocks.bFlags };
		String[] biomeKeys = new String[] { blocks.biomeKey };
		int[][] columns = new int[GpuLodSection.COLUMN_COUNT][];
		Arrays.fill(columns, new int[0]);
		int[] roleToIndex = new int[] { 0, 1, 2 };
		columns[10 + 10 * 64] = syntheticColumnPoints(10, 10, 0, 0, 0, height, roleToIndex);
		int[] gen = new int[GpuLodSection.COLUMN_COUNT];
		int[] comp = new int[GpuLodSection.COLUMN_COUNT];
		Arrays.fill(gen, EDhApiWorldGenerationStep.LIGHT.value);
		Arrays.fill(comp, 1);
		int[] synthExisting = buildGlsSectionWords(0, 0, 0, 0, height, blockKeys, blockFlags, biomeKeys, columns, gen, comp);
		GpuLodSection.setFlag(synthExisting, GpuLodSection.FLAG_APPLY_TO_PARENT, true);
		GpuLodSection.setFlag(synthExisting, GpuLodSection.FLAG_APPLY_TO_CHILDREN, true);
		int[] synthParent = syntheticParent.stepExpected[syntheticParent.stepExpected.length - 1];
		GpuLodSectionChildUpdater.Result synthRes = GpuLodSectionChildUpdater.apply(synthExisting, synthParent, 0, compressionMode);
		tests[2] = new ChildTestData("synthetic-partial-cull", synthParent, synthExisting, synthRes.words, synthRes.meta,
				synthRes.height, compareChildWithFullDataSource(levelWrapper, synthExisting, synthParent, synthRes.words));
		return tests;
	}

	private static String compareChildWithFullDataSource(ILevelWrapper levelWrapper, int[] existingChild,
			int[] parentWords, int[] expectedChild)
	{
		try
		{
			byte childDetail = (byte) (DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL + GpuLodSection.detail(expectedChild));
			long childPos = DhSectionPos.encode(childDetail, GpuLodSection.sectionX(expectedChild), GpuLodSection.sectionZ(expectedChild));
			try (FullDataSourceV2 parent = sectionToFullDataSource(parentWords, levelWrapper))
			{
				try (FullDataSourceV2 child = (existingChild == null)
						? FullDataSourceV2.createEmpty(childPos)
						: sectionToFullDataSource(existingChild, levelWrapper))
				{
					child.updateFromDataSource(parent);
					return compareParentWithDataSource(child, expectedChild);
				}
			}
		}
		catch (Throwable t)
		{
			return "exception " + t.getClass().getSimpleName() + ": " + t.getMessage();
		}
	}

	private static ChildGpuBuffers createChildGpuBuffers(VkDevice vk, VkPhysicalDevice physicalDevice, ChildTestData test)
	{
		ChildGpuBuffers gpu = new ChildGpuBuffers();
		gpu.parent = RawVkHostBuffer.create(vk, physicalDevice, (long) test.parent.length * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		copyInts(gpu.parent.mappedPointer(), test.parent);
		gpu.parentHandle = resourceHeap.createStorageBuffer(vk, gpu.parent.deviceAddress(), gpu.parent.size());
		if (test.existingChild != null)
		{
			gpu.child = RawVkHostBuffer.create(vk, physicalDevice, (long) test.existingChild.length * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			copyInts(gpu.child.mappedPointer(), test.existingChild);
		}
		else
		{
			gpu.child = RawVkHostBuffer.create(vk, physicalDevice, 128L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			MemoryUtil.memSet(gpu.child.mappedPointer(), 0, gpu.child.size());
		}
		gpu.childHandle = resourceHeap.createStorageBuffer(vk, gpu.child.deviceAddress(), gpu.child.size());
		gpu.output = RawVkHostBuffer.create(vk, physicalDevice, (long) test.expected.length * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		long outPtr = gpu.output.mappedPointer();
		MemoryUtil.memSet(outPtr, 0, gpu.output.size());
		int columnTableOffset = GpuLodSection.columnTableOffset(test.expected);
		for (int w = 0; w < columnTableOffset; w++)
		{
			MemoryUtil.memPutInt(outPtr + (long) w * 4L, test.expected[w]);
		}
		gpu.outputHandle = resourceHeap.createStorageBuffer(vk, gpu.output.deviceAddress(), gpu.output.size());
		gpu.meta = RawVkHostBuffer.create(vk, physicalDevice, (long) test.meta.length * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		copyInts(gpu.meta.mappedPointer(), test.meta);
		gpu.metaHandle = resourceHeap.createStorageBuffer(vk, gpu.meta.deviceAddress(), gpu.meta.size());
		long stride = 2L + 2L * (test.height + 2L);
		long scratchWords = GpuLodSection.COLUMN_COUNT * stride + 1L + 128L;
		gpu.scratch = RawVkHostBuffer.create(vk, physicalDevice, scratchWords * 4L, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		gpu.scratchHandle = resourceHeap.createStorageBuffer(vk, gpu.scratch.deviceAddress(), gpu.scratch.size());
		return gpu;
	}

	private static void recordChildUpdate(VkCommandBuffer cmd, ChildGpuBuffers gpu, ChildTestData test)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			resourceHeap.bindResource(cmd, stack);
			VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, childPipeline);
			for (int pass = 0; pass < 5; pass++)
			{
				ByteBuffer push = stack.malloc(48).order(ByteOrder.nativeOrder());
				RawVkPushData.putHandle(push, 0, gpu.parentHandle);
				RawVkPushData.putHandle(push, 8, gpu.childHandle);
				RawVkPushData.putHandle(push, 16, gpu.outputHandle);
				RawVkPushData.putHandle(push, 24, gpu.scratchHandle);
				RawVkPushData.putHandle(push, 32, gpu.metaHandle);
				push.putInt(40, pass);
				push.putInt(44, 0);
				push.position(48);
				push.flip();
				RawVkPushData.push(cmd, push, stack);
				if (pass == 2 || pass == 3) { VK12.vkCmdDispatch(cmd, 1, 1, 1); }
				else { VK12.vkCmdDispatch(cmd, 2, 2, 1); }
				computeBarrier(cmd);
			}
		}
	}

	private static void checkChildTest(ChildTestData test, ChildGpuBuffers gpu)
	{
		if (test.cpuMismatch == null)
		{
			LOGGER.info("[rawvk] chunk LOD child CPU vs FullDataSourceV2 PASS " + test.label);
		}
		else
		{
			failed = true;
			LOGGER.error("[rawvk] chunk LOD child CPU vs FullDataSourceV2 FAIL " + test.label + ": " + test.cpuMismatch);
		}
		int[] actual = new int[test.expected.length];
		readInts(gpu.output.mappedPointer(), actual);
		String mismatch = compareSectionOutputs(test.expected, actual);
		if (mismatch != null)
		{
			failed = true;
			LOGGER.error("[rawvk] chunk LOD child parity FAIL " + test.label + ": " + mismatch);
		}
		else
		{
			LOGGER.info("[rawvk] chunk LOD child parity PASS " + test.label + " words=" + test.expected.length
					+ " points=" + GpuLodSection.pointCount(test.expected));
		}
	}

	private static void destroyChildGpuBuffers(ChildGpuBuffers gpu)
	{
		if (gpu.parent != null) { gpu.parent.destroy(); gpu.parent = null; }
		if (gpu.child != null) { gpu.child.destroy(); gpu.child = null; }
		if (gpu.output != null) { gpu.output.destroy(); gpu.output = null; }
		if (gpu.meta != null) { gpu.meta.destroy(); gpu.meta = null; }
		if (gpu.scratch != null) { gpu.scratch.destroy(); gpu.scratch = null; }
	}

	private static final int PROP_LEAF_DETAIL = 0;
	private static final int PROP_HIGHEST_DOWNSAMPLE = 6;
	private static final int PROP_ROOT_DETAIL = 8;

	private static long sectionKey(int[] words)
	{
		return DhSectionPos.encode((byte) (DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL + GpuLodSection.detail(words)),
				GpuLodSection.sectionX(words), GpuLodSection.sectionZ(words));
	}

	private static int sectionDetailOffset(long key)
	{
		return DhSectionPos.getDetailLevel(key) - DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL;
	}

	private static long sectionDistance(long key)
	{
		int detail = DhSectionPos.getDetailLevel(key);
		long bx = ((long) DhSectionPos.getX(key)) << detail;
		long bz = ((long) DhSectionPos.getZ(key)) << detail;
		return Math.abs(bx) + Math.abs(bz);
	}

	private static ArrayList<Long> selectFlagKeys(Map<Long, int[]> store, int flag)
	{
		ArrayList<Long> list = new ArrayList<>();
		for (Map.Entry<Long, int[]> e : store.entrySet())
		{
			if (GpuLodSection.hasFlag(e.getValue(), flag))
			{
				list.add(e.getKey());
			}
		}
		list.sort((a, b) -> {
			int cmp = Long.compare(sectionDistance(a), sectionDistance(b));
			return (cmp != 0) ? cmp : Long.compare(a, b);
		});
		return list;
	}

	private static int childIndexInParent(long childKey)
	{
		return (DhSectionPos.getX(childKey) & 1) + ((DhSectionPos.getZ(childKey) & 1) << 1);
	}

	private static boolean runParentPhase(Map<Long, int[]> store, int compressionMode, int[] counters)
	{
		ArrayList<Long> selected = selectFlagKeys(store, GpuLodSection.FLAG_APPLY_TO_PARENT);
		if (selected.isEmpty())
		{
			return false;
		}
		LinkedHashMap<Long, ArrayList<Long>> groups = new LinkedHashMap<>();
		for (Long childKey : selected)
		{
			long parentKey = DhSectionPos.getParentPos(childKey);
			groups.computeIfAbsent(parentKey, k -> new ArrayList<>()).add(childKey);
		}
		for (Map.Entry<Long, ArrayList<Long>> e : groups.entrySet())
		{
			long parentKey = e.getKey();
			ArrayList<Long> childKeys = e.getValue();
			childKeys.sort((a, b) -> Integer.compare(childIndexInParent(a), childIndexInParent(b)));
			int[] parentWords = store.get(parentKey);
			boolean parentUpdated = false;
			for (Long childKey : childKeys)
			{
				int[] childWords = store.get(childKey);
				GpuLodSectionParentUpdater.Result result = GpuLodSectionParentUpdater.apply(parentWords, childWords, compressionMode);
				parentWords = result.words;
				parentUpdated |= result.dataChanged;
				int[] storedChild = store.get(childKey);
				if (storedChild != null)
				{
					GpuLodSection.setFlag(storedChild, GpuLodSection.FLAG_APPLY_TO_PARENT, false);
				}
				counters[0]++;
			}
			if (parentUpdated)
			{
				GpuLodSection.setFlag(parentWords, GpuLodSection.FLAG_APPLY_TO_PARENT,
						sectionDetailOffset(parentKey) < PROP_ROOT_DETAIL);
				GpuLodSection.setFlag(parentWords, GpuLodSection.FLAG_REGENERATE_LEAF, false);
				store.put(parentKey, parentWords);
			}
		}
		return true;
	}

	private static boolean runChildPhase(Map<Long, int[]> store, int compressionMode, int[] counters)
	{
		ArrayList<Long> selected = selectFlagKeys(store, GpuLodSection.FLAG_APPLY_TO_CHILDREN);
		if (selected.isEmpty())
		{
			return false;
		}
		for (Long parentKey : selected)
		{
			int[] parentWords = store.get(parentKey);
			if (parentWords == null)
			{
				continue;
			}
			int parentDetail = sectionDetailOffset(parentKey);
			GpuLodSection.setFlag(parentWords, GpuLodSection.FLAG_APPLY_TO_CHILDREN, false);
			if (parentDetail >= PROP_HIGHEST_DOWNSAMPLE)
			{
				continue;
			}
			for (int ci = 0; ci < 4; ci++)
			{
				long childKey = DhSectionPos.getChildByIndex(parentKey, ci);
				int[] existingChild = store.get(childKey);
				GpuLodSectionChildUpdater.Result result = GpuLodSectionChildUpdater.apply(existingChild, parentWords, ci, compressionMode);
				if (result.dataChanged)
				{
					int[] childWords = result.words;
					int childDetail = sectionDetailOffset(childKey);
					GpuLodSection.setFlag(childWords, GpuLodSection.FLAG_APPLY_TO_CHILDREN, childDetail > PROP_LEAF_DETAIL);
					GpuLodSection.setFlag(childWords, GpuLodSection.FLAG_REGENERATE_LEAF, childDetail == PROP_LEAF_DETAIL);
					store.put(childKey, childWords);
					counters[1]++;
				}
			}
		}
		return true;
	}

	private static String runPropagation(Map<Long, int[]> store, int compressionMode, int[] counters)
	{
		for (int cycle = 0; cycle < 64; cycle++)
		{
			boolean parentWork = runParentPhase(store, compressionMode, counters);
			boolean childWork = runChildPhase(store, compressionMode, counters);
			if (!parentWork && !childWork)
			{
				return null;
			}
		}
		return "propagation did not stabilize";
	}

	private static String flagsClean(int[] words)
	{
		int bad = words[GpuLodSection.H_FLAGS] & GpuLodSection.PROPAGATION_FLAGS;
		return (bad == 0) ? null : ("unexpected propagation flags=0x" + Integer.toHexString(bad));
	}

	private static String testPropagationUp(int compressionMode, ParentTestData syntheticParent)
	{
		Map<Long, int[]> store = new HashMap<>();
		for (int ci = 0; ci < 4; ci++)
		{
			int[] child = syntheticParent.stepChildren[ci].clone();
			GpuLodSection.setFlag(child, GpuLodSection.FLAG_APPLY_TO_PARENT, true);
			store.put(sectionKey(child), child);
		}
		int[] counters = new int[2];
		String err = runPropagation(store, compressionMode, counters);
		if (err != null) return err;
		if (counters[0] != 11 || counters[1] != 0) return "counters parent=" + counters[0] + " child=" + counters[1];
		if (store.size() != 12) return "section count=" + store.size();
		int maxDetail = -1;
		int[] root = null;
		for (Map.Entry<Long, int[]> e : store.entrySet())
		{
			int d = sectionDetailOffset(e.getKey());
			if (d > maxDetail) { maxDetail = d; root = e.getValue(); }
			String ferr = flagsClean(e.getValue());
			if (ferr != null) return "detail " + d + ": " + ferr;
		}
		if (maxDetail != PROP_ROOT_DETAIL) return "max detail=" + maxDetail;
		if (root == null || GpuLodSection.pointCount(root) == 0) return "root has no data";
		return null;
	}

	private static String testPropagationDown(int compressionMode, ParentTestData syntheticParent)
	{
		int[] detail1 = syntheticParent.stepExpected[3].clone();
		GpuLodSectionParentUpdater.Result up = GpuLodSectionParentUpdater.apply(null, detail1, compressionMode);
		int[] detail2 = up.words;
		GpuLodSection.setFlag(detail2, GpuLodSection.FLAG_APPLY_TO_CHILDREN, true);
		Map<Long, int[]> store = new HashMap<>();
		store.put(sectionKey(detail2), detail2);
		int[] counters = new int[2];
		String err = runPropagation(store, compressionMode, counters);
		if (err != null) return err;
		if (counters[0] != 0 || counters[1] != 20) return "counters parent=" + counters[0] + " child=" + counters[1];
		if (store.size() != 21) return "section count=" + store.size();
		int[] counts = new int[3];
		for (Map.Entry<Long, int[]> e : store.entrySet())
		{
			int d = sectionDetailOffset(e.getKey());
			int[] words = e.getValue();
			if (d < 0 || d > 2) return "unexpected detail " + d + " section";
			counts[d]++;
			if (d == 0)
			{
				if (!GpuLodSection.hasFlag(words, GpuLodSection.FLAG_REGENERATE_LEAF)) return "leaf missing regenerateLeaf";
				if (GpuLodSection.hasFlag(words, GpuLodSection.FLAG_APPLY_TO_CHILDREN)) return "leaf has applyToChildren";
				if (GpuLodSection.genStep(words) != 0xFF) return "leaf genStep=" + GpuLodSection.genStep(words);
			}
			else
			{
				if (GpuLodSection.hasFlag(words, GpuLodSection.FLAG_REGENERATE_LEAF)) return "non-leaf has regenerateLeaf";
				if (GpuLodSection.hasFlag(words, GpuLodSection.FLAG_APPLY_TO_CHILDREN)) return "non-leaf still has applyToChildren";
			}
			if (GpuLodSection.hasFlag(words, GpuLodSection.FLAG_APPLY_TO_PARENT)) return "unexpected applyToParent";
		}
		if (counts[0] != 16 || counts[1] != 4 || counts[2] != 1) return "detail counts=" + counts[0] + "/" + counts[1] + "/" + counts[2];
		return null;
	}

	private static String testPropagationGuard(int compressionMode)
	{
		int[] guard = new int[] { 0 };
		int[] words = new int[GpuLodSection.HEADER_WORDS];
		words[GpuLodSection.H_MAGIC] = GpuLodSection.MAGIC;
		words[GpuLodSection.H_VERSION] = GpuLodSection.VERSION;
		words[GpuLodSection.H_DETAIL] = 6;
		words[GpuLodSection.H_SECTION_X] = 5;
		words[GpuLodSection.H_SECTION_Z] = 7;
		GpuLodSection.setFlag(words, GpuLodSection.FLAG_APPLY_TO_CHILDREN, true);
		Map<Long, int[]> store = new HashMap<>();
		store.put(sectionKey(words), words);
		int[] counters = new int[2];
		String err = runPropagation(store, compressionMode, counters);
		if (err != null) return err;
		if (counters[0] != 0 || counters[1] != 0) return "guard triggered updates";
		if (store.size() != 1) return "guard created sections";
		if (GpuLodSection.hasFlag(words, GpuLodSection.FLAG_APPLY_TO_CHILDREN)) return "guard flag not cleared";
		return null;
	}

	private static String runPropagationTests(int compressionMode, ParentTestData syntheticParent)
	{
		String err = testPropagationUp(compressionMode, syntheticParent);
		if (err != null) return "up: " + err;
		err = testPropagationDown(compressionMode, syntheticParent);
		if (err != null) return "down: " + err;
		err = testPropagationGuard(compressionMode);
		if (err != null) return "guard: " + err;
		return null;
	}
	private static void deleteDbFiles(File dbFile)
	{
		new File(dbFile.getPath()).delete();
		new File(dbFile.getPath() + "-wal").delete();
		new File(dbFile.getPath() + "-shm").delete();
	}

	private static void runSectionDbGoldenTest(int[][] sections)
	{
		File dbFile = new File("rawvk-lod-db-golden.sqlite");
		deleteDbFiles(dbFile);
		EDhApiDataCompressionMode[] modes = {
				EDhApiDataCompressionMode.UNCOMPRESSED,
				EDhApiDataCompressionMode.LZ4,
				EDhApiDataCompressionMode.Z_STD_BLOCK,
				EDhApiDataCompressionMode.LZMA2
		};
		try (GpuLodSectionRepo repo = new GpuLodSectionRepo(dbFile))
		{
			StringBuilder summary = new StringBuilder();
			for (EDhApiDataCompressionMode mode : modes)
			{
				long rawBytes = 0L;
				long blobBytes = 0L;
				long saveNs = 0L;
				long loadNs = 0L;
				for (int[] words : sections)
				{
					long t0 = System.nanoTime();
					int bytes = repo.save(words, mode);
					long t1 = System.nanoTime();
					GpuLodSectionRepo.LoadedSection loaded = repo.loadRecord(
							GpuLodSection.detail(words), GpuLodSection.sectionX(words), GpuLodSection.sectionZ(words));
					long t2 = System.nanoTime();
					saveNs += t1 - t0;
					loadNs += t2 - t1;
					rawBytes += (long) words.length * 4L;
					blobBytes += bytes;
					if (loaded == null)
					{
						sectionDbMismatch = "missing row mode=" + mode + " detail=" + GpuLodSection.detail(words)
								+ " x=" + GpuLodSection.sectionX(words) + " z=" + GpuLodSection.sectionZ(words);
						return;
					}
					if (!Arrays.equals(words, loaded.words))
					{
						sectionDbMismatch = "words mismatch mode=" + mode + " detail=" + GpuLodSection.detail(words)
								+ " x=" + GpuLodSection.sectionX(words) + " z=" + GpuLodSection.sectionZ(words);
						return;
					}
					if (loaded.dataChecksum != GpuLodSectionBlob.hash(words)
							|| loaded.compressionModeValue != mode.value
							|| loaded.generationStep != (GpuLodSection.genStep(words) & 0xFF)
							|| loaded.applyToParent != GpuLodSection.hasFlag(words, GpuLodSection.FLAG_APPLY_TO_PARENT)
							|| loaded.applyToChildren != GpuLodSection.hasFlag(words, GpuLodSection.FLAG_APPLY_TO_CHILDREN)
							|| loaded.regenerateLeaf != GpuLodSection.hasFlag(words, GpuLodSection.FLAG_REGENERATE_LEAF))
					{
						sectionDbMismatch = "metadata mismatch mode=" + mode + " detail=" + GpuLodSection.detail(words);
						return;
					}
				}
				summary.append(mode.name()).append('=').append(blobBytes).append("B/").append(rawBytes).append('B')
						.append("(").append(String.format("%.1f", 100.0 * blobBytes / Math.max(1L, rawBytes))).append("%) ")
						.append("save=").append(String.format("%.2f", saveNs / 1_000_000.0)).append("ms ")
						.append("load=").append(String.format("%.2f", loadNs / 1_000_000.0)).append("ms; ");
			}
			if (repo.count() != sections.length)
			{
				sectionDbMismatch = "row count=" + repo.count() + " expected=" + sections.length;
				return;
			}
			int[] copy = sections[0].clone();
			GpuLodSection.setFlag(copy, GpuLodSection.FLAG_APPLY_TO_PARENT, true);
			GpuLodSection.setFlag(copy, GpuLodSection.FLAG_APPLY_TO_CHILDREN, true);
			GpuLodSection.setFlag(copy, GpuLodSection.FLAG_REGENERATE_LEAF, true);
			repo.save(copy, EDhApiDataCompressionMode.Z_STD_BLOCK);
			GpuLodSectionRepo.LoadedSection updated = repo.loadRecord(
					GpuLodSection.detail(copy), GpuLodSection.sectionX(copy), GpuLodSection.sectionZ(copy));
			if (updated == null || !Arrays.equals(copy, updated.words)
					|| !updated.applyToParent || !updated.applyToChildren || !updated.regenerateLeaf)
			{
				sectionDbMismatch = "upsert flag metadata mismatch";
				return;
			}
			if (repo.count() != sections.length)
			{
				sectionDbMismatch = "upsert changed row count";
				return;
			}
			sectionDbSummary = "sections=" + sections.length + " " + summary;
		}
		catch (Throwable t)
		{
			sectionDbMismatch = "exception " + t.getClass().getSimpleName() + ": " + t.getMessage();
		}
		finally
		{
			deleteDbFiles(dbFile);
		}
	}
	private static int[] buildPadTestSection(int sectionX, int sectionZ, int variant, SynthBlocks blocks, int height)
	{
		String[] blockKeys;
		int[] blockFlags;
		int base = 1 + (variant % 3);
		String extraA = "probe:pad_" + variant + "a";
		String extraB = "probe:pad_" + variant + "b";
		switch (variant)
		{
			case 0:
				blockKeys = new String[] { blocks.airKey, blocks.aKey, blocks.bKey };
				blockFlags = new int[] { blocks.airFlags, blocks.aFlags, blocks.bFlags };
				break;
			case 1:
				blockKeys = new String[] { blocks.airKey, blocks.bKey, blocks.aKey, extraA };
				blockFlags = new int[] { blocks.airFlags, blocks.bFlags, blocks.aFlags, blocks.aFlags };
				break;
			case 2:
				blockKeys = new String[] { blocks.airKey, blocks.aKey, extraA };
				blockFlags = new int[] { blocks.airFlags, blocks.aFlags, blocks.aFlags };
				break;
			case 3:
				blockKeys = new String[] { blocks.airKey, blocks.bKey };
				blockFlags = new int[] { blocks.airFlags, blocks.bFlags };
				break;
			case 4:
				blockKeys = new String[] { blocks.airKey, extraA };
				blockFlags = new int[] { blocks.airFlags, blocks.aFlags };
				break;
			default:
				blockKeys = new String[] { blocks.airKey, blocks.aKey, extraB };
				blockFlags = new int[] { blocks.airFlags, blocks.aFlags, blocks.aFlags };
				break;
		}
		String[] biomeKeys = new String[] { blocks.biomeKey };
		int[][] cols = new int[GpuLodSection.COLUMN_COUNT][];
		int[] gen = new int[GpuLodSection.COLUMN_COUNT];
		int[] comp = new int[GpuLodSection.COLUMN_COUNT];
		int blockChoices = blockKeys.length - 1;
		for (int z = 0; z < 64; z++)
		{
			for (int x = 0; x < 64; x++)
			{
				int col = x + z * 64;
				int blockIdx = 1 + Math.floorMod(x + z + variant, blockChoices);
				int bl = (x + variant * 3) & 0xF;
				int sl = (z + variant * 5) & 0xF;
				int word1 = (height & 0xFFF) | ((sl & 0xF) << 24) | ((bl & 0xF) << 28);
				cols[col] = new int[] { blockIdx, word1 };
				gen[col] = EDhApiWorldGenerationStep.LIGHT.value;
				comp[col] = variant & 1;
			}
		}
		return buildGlsSectionWords(sectionX, sectionZ, 0, 0, height, blockKeys, blockFlags, biomeKeys, cols, gen, comp);
	}

	private static String comparePadColumn(int[] padded, int paddedCol, int[] src, int srcCol, int neighborIdx, GpuLodPaddedSectionAssembler.Result result)
	{
		int expCount = src == null ? 0 : GpuLodSection.columnCount(src, srcCol);
		int actCount = GpuLodSection.columnCount(padded, paddedCol);
		if (expCount != actCount)
		{
			return "padded col " + paddedCol + " count expected=" + expCount + " actual=" + actCount;
		}
		if (src == null || expCount == 0)
		{
			return null;
		}
		int expStart = GpuLodSection.columnPointStart(src, srcCol);
		int actStart = GpuLodSection.columnPointStart(padded, paddedCol);
		int[] blockRemap = neighborIdx < 0 ? null : result.blockRemaps[neighborIdx];
		int[] biomeRemap = neighborIdx < 0 ? null : result.biomeRemaps[neighborIdx];
		for (int p = 0; p < expCount; p++)
		{
			int expW0 = src[expStart + p * 2];
			if (neighborIdx >= 0)
			{
				expW0 = (blockRemap[expW0 & 0xFFFF] & 0xFFFF) | ((biomeRemap[(expW0 >>> 16) & 0xFFFF] & 0xFFFF) << 16);
			}
			int expW1 = src[expStart + p * 2 + 1];
			int actW0 = padded[actStart + p * 2];
			int actW1 = padded[actStart + p * 2 + 1];
			if (expW0 != actW0 || expW1 != actW1)
			{
				return "padded col " + paddedCol + " point " + p + " expected=[0x"
						+ Integer.toHexString(expW0) + ",0x" + Integer.toHexString(expW1) + "] actual=[0x"
						+ Integer.toHexString(actW0) + ",0x" + Integer.toHexString(actW1) + "]";
			}
		}
		int expHigh = GpuLodSection.columnWord1(src, srcCol) & 0xFFFF0000;
		int actHigh = GpuLodSection.columnWord1(padded, paddedCol) & 0xFFFF0000;
		if (expHigh != actHigh)
		{
			return "padded col " + paddedCol + " gen/comp expected=0x" + Integer.toHexString(expHigh) + " actual=0x" + Integer.toHexString(actHigh);
		}
		return null;
	}

	private static void runPaddedSectionTest(int[] realSection)
	{
		try
		{
			int[] template = realSection;
			SynthBlocks blocks = selectSynthBlocks(template);
			int height = 16;
			int[] center = buildPadTestSection(0, 0, 0, blocks, height);
			int[] west = buildPadTestSection(-1, 0, 1, blocks, height);
			int[] east = buildPadTestSection(1, 0, 2, blocks, height);
			int[] north = buildPadTestSection(0, -1, 3, blocks, height);
			int[] south = buildPadTestSection(0, 1, 0, blocks, height);
			int[] nw = buildPadTestSection(-1, -1, 4, blocks, height);
			int[] ne = buildPadTestSection(1, -1, 5, blocks, height);
			int[] sw = buildPadTestSection(-1, 1, 1, blocks, height);
			int[] se = buildPadTestSection(1, 1, 2, blocks, height);
			GpuLodPaddedSectionAssembler.Result result = GpuLodPaddedSectionAssembler.assemble(center, west, east, north, south, nw, ne, sw, se);
			int[] padded = result.words;
			if (!GpuLodPaddedSection.isPadded(padded) || GpuLodSection.totalWords(padded) != padded.length
					|| GpuLodSection.columnCountHeader(padded) != GpuLodPaddedSection.COLUMN_COUNT)
			{
				paddedMismatch = "padded header invalid";
				return;
			}
			if (GpuLodSection.detail(padded) != 0 || GpuLodSection.sectionX(padded) != 0 || GpuLodSection.sectionZ(padded) != 0
					|| GpuLodSection.minY(padded) != 0 || GpuLodSection.height(padded) != height)
			{
				paddedMismatch = "padded section metadata mismatch";
				return;
			}
			for (int i = 0; i < GpuLodSection.blockPaletteCount(center); i++)
			{
				if (!GpuLodSection.blockKey(padded, i).equals(GpuLodSection.blockKey(center, i)))
				{
					paddedMismatch = "center block palette prefix mismatch at " + i;
					return;
				}
			}
			HashSet<String> allBlocks = new HashSet<>();
			HashSet<String> allBiomes = new HashSet<>();
			int[][] sections = { west, east, north, south, nw, ne, sw, se };
			for (int i = 0; i < GpuLodSection.blockPaletteCount(center); i++) allBlocks.add(GpuLodSection.blockKey(center, i));
			for (int i = 0; i < GpuLodSection.biomePaletteCount(center); i++) allBiomes.add(GpuLodSection.biomeKey(center, i));
			for (int[] sec : sections)
			{
				for (int i = 0; i < GpuLodSection.blockPaletteCount(sec); i++) allBlocks.add(GpuLodSection.blockKey(sec, i));
				for (int i = 0; i < GpuLodSection.biomePaletteCount(sec); i++) allBiomes.add(GpuLodSection.biomeKey(sec, i));
			}
			if (GpuLodSection.blockPaletteCount(padded) != allBlocks.size() || GpuLodSection.biomePaletteCount(padded) != allBiomes.size())
			{
				paddedMismatch = "palette union size mismatch";
				return;
			}
			for (int z = 0; z < 64; z++)
			{
				for (int x = 0; x < 64; x++)
				{
					int col = x + z * 64;
					int paddedCol = GpuLodPaddedSection.paddedIndex(x, z);
					String m = comparePadColumn(padded, paddedCol, center, col, -1, result);
					if (m != null) { paddedMismatch = m; return; }
				}
			}
			for (int rz = 0; rz < 64; rz++)
			{
				String m = comparePadColumn(padded, GpuLodPaddedSection.paddedIndex(-1, rz), west, 63 + rz * 64, GpuLodPaddedSectionAssembler.WEST, result);
				if (m != null) { paddedMismatch = "west " + m; return; }
				m = comparePadColumn(padded, GpuLodPaddedSection.paddedIndex(64, rz), east, rz * 64, GpuLodPaddedSectionAssembler.EAST, result);
				if (m != null) { paddedMismatch = "east " + m; return; }
			}
			for (int rx = 0; rx < 64; rx++)
			{
				String m = comparePadColumn(padded, GpuLodPaddedSection.paddedIndex(rx, -1), north, rx + 63 * 64, GpuLodPaddedSectionAssembler.NORTH, result);
				if (m != null) { paddedMismatch = "north " + m; return; }
				m = comparePadColumn(padded, GpuLodPaddedSection.paddedIndex(rx, 64), south, rx, GpuLodPaddedSectionAssembler.SOUTH, result);
				if (m != null) { paddedMismatch = "south " + m; return; }
			}
			String m = comparePadColumn(padded, GpuLodPaddedSection.paddedIndex(-1, -1), nw, 63 + 63 * 64, GpuLodPaddedSectionAssembler.NORTH_WEST, result);
			if (m != null) { paddedMismatch = "nw " + m; return; }
			m = comparePadColumn(padded, GpuLodPaddedSection.paddedIndex(64, -1), ne, 0 + 63 * 64, GpuLodPaddedSectionAssembler.NORTH_EAST, result);
			if (m != null) { paddedMismatch = "ne " + m; return; }
			m = comparePadColumn(padded, GpuLodPaddedSection.paddedIndex(-1, 64), sw, 63, GpuLodPaddedSectionAssembler.SOUTH_WEST, result);
			if (m != null) { paddedMismatch = "sw " + m; return; }
			m = comparePadColumn(padded, GpuLodPaddedSection.paddedIndex(64, 64), se, 0, GpuLodPaddedSectionAssembler.SOUTH_EAST, result);
			if (m != null) { paddedMismatch = "se " + m; return; }
			int[] badWest = buildPadTestSection(-1, 0, 1, blocks, height + 16);
			GpuLodPaddedSectionAssembler.Result badResult = GpuLodPaddedSectionAssembler.assemble(center, badWest, null, null, null, null, null, null, null);
			if (badResult.neighborUsable[GpuLodPaddedSectionAssembler.WEST])
			{
				paddedMismatch = "mismatched-height neighbor marked usable";
				return;
			}
			int westCount = GpuLodSection.columnCount(badResult.words, GpuLodPaddedSection.paddedIndex(-1, 10));
			if (westCount != 0)
			{
				paddedMismatch = "mismatched-height west edge not empty count=" + westCount;
				return;
			}
			paddedSummary = "center=4096 edges=4x64 corners=4 unionBlocks=" + allBlocks.size() + " unionBiomes=" + allBiomes.size()
					+ " points=" + GpuLodSection.pointCount(padded) + " words=" + padded.length;
		}
		catch (Throwable t)
		{
			paddedMismatch = "exception " + t.getClass().getSimpleName() + ": " + t.getMessage();
		}
	}
	private static void runAttributeTableTest(IClientLevelWrapper level, int[] section)
	{
		try
		{
			AbstractDhApiRenderDefinition renderDefinition = OverrideInjector.INSTANCE.get(AbstractDhApiRenderDefinition.class);
			if (renderDefinition == null)
			{
				attributeMismatch = "no render definition";
				return;
			}
			int blockCount = GpuLodSection.blockPaletteCount(section);
			int biomeCount = GpuLodSection.biomePaletteCount(section);
			String[] blockKeys = new String[blockCount];
			String[] biomeKeys = new String[biomeCount];
			for (int i = 0; i < blockCount; i++) blockKeys[i] = GpuLodSection.blockKey(section, i);
			for (int i = 0; i < biomeCount; i++) biomeKeys[i] = GpuLodSection.biomeKey(section, i);
			GpuTerrainAttributeTables table = new GpuTerrainAttributeTables(level, renderDefinition, blockKeys, biomeKeys);
			if (table.blockCount() != blockCount || table.biomeCount() != biomeCount)
			{
				attributeMismatch = "table size mismatch";
				return;
			}
			IWrapperFactory factory = SingletonInjector.INSTANCE.get(IWrapperFactory.class);
			HashSet<IBlockStateWrapper> snow = getProbeSnowSet(level, factory);
			var ignored = factory.getRendererIgnoredBlocks(level);
			var caveIgnored = factory.getRendererIgnoredCaveBlocks(level);
			var waterSurface = factory.getWaterSurfaceReplacementBlocks(level);
			var waterSubsurface = factory.getWaterSubsurfaceReplacementBlocks(level);
			int modelCount = 0;
			HashSet<Integer> setIds = new HashSet<>();
			for (int i = 0; i < blockCount; i++)
			{
				IBlockStateWrapper block = factory.deserializeBlockStateWrapper(blockKeys[i], level);
				GpuTerrainAttributeTables.BlockAttributes entry = table.block(i);
				int flags = 0;
				if (block.isAir()) flags |= GpuTerrainAttributeTables.F_AIR;
				if (block.isSolid()) flags |= GpuTerrainAttributeTables.F_SOLID;
				if (block.isLiquid()) flags |= GpuTerrainAttributeTables.F_LIQUID;
				if (block.getOpacity() >= 16) flags |= GpuTerrainAttributeTables.F_OPAQUE;
				if (block.isWaterlogged()) flags |= GpuTerrainAttributeTables.F_WATERLOGGED;
				if (block.isIceBlock()) flags |= GpuTerrainAttributeTables.F_ICE;
				if (ignored != null && ignored.contains(block)) flags |= GpuTerrainAttributeTables.F_IGNORED;
				if (caveIgnored != null && caveIgnored.contains(block)) flags |= GpuTerrainAttributeTables.F_CAVE_IGNORED;
				if (snow.contains(block)) flags |= GpuTerrainAttributeTables.F_SNOW;
				if (waterSurface != null && waterSurface.contains(block)) flags |= GpuTerrainAttributeTables.F_WATER_SURFACE;
				if (waterSubsurface != null && waterSubsurface.contains(block)) flags |= GpuTerrainAttributeTables.F_WATER_SUBSURFACE;
				boolean air = block.isAir();
				short setId = air ? BlockRenderRegistry.FLAT_SET_ID : BlockRenderRegistry.INSTANCE.getOrRegisterBlockStateSetId(block, level);
				int blockId = air ? 0 : renderDefinition.getBlockId(block);
				boolean expUsesModel = !air && BlockRenderRegistry.usesModel(block);
				boolean expApiOverride = !air && block.allowApiColorOverride();
				boolean expNeedsPostTint = !air && level.getBlockNeedsPostTinting(block);
				if (!entry.key.equals(blockKeys[i]) || entry.flags != flags || entry.opacity != block.getOpacity()
						|| entry.materialId != block.getMaterialId() || entry.fluidAmount != block.getFluidAmount()
						|| entry.usesModel != expUsesModel
						|| entry.apiColorOverride != expApiOverride
						|| entry.needsPostTint != expNeedsPostTint
						|| entry.setId != setId || entry.blockId != blockId)
				{
					attributeMismatch = "block " + i + " (" + blockKeys[i] + ") mismatch flags " + entry.flags + "/" + flags;
					return;
				}
				if (entry.usesModel) modelCount++;
				setIds.add((int) entry.setId);
			}
			for (int i = 0; i < biomeCount; i++)
			{
				if (!table.biomeKey(i).equals(biomeKeys[i]))
				{
					attributeMismatch = "biome " + i + " key mismatch";
					return;
				}
			}
			// color parity against the transformer's level.getBlockColor (incl. biome smoothing)
			FullDataSourceV2 ds = sectionToFullDataSource(section, level);
			int sectionDetail = GpuLodSection.detail(section);
			int colorRadius = Config.Client.Advanced.Graphics.Quality.lodBiomeBlending.get();
			int baseX = DhSectionPos.getMinCornerBlockX(ds.getPos());
			int baseZ = DhSectionPos.getMinCornerBlockZ(ds.getPos());
			int minHeight = level.getMinHeight();
			int pointsChecked = 0;
			int tintPoints = 0;
			HashSet<Integer> colorBlocks = new HashSet<>();
			DhBlockPosMutable colorPos = new DhBlockPosMutable();
			for (int c = 0; c < GpuLodSection.COLUMN_COUNT; c++)
			{
				int cx = c & 63;
				int cz = c >>> 6;
				int count = GpuLodSection.columnCount(section, c);
				int start = GpuLodSection.columnPointStart(section, c);
				for (int p = 0; p < count; p++)
				{
					int word0 = section[start + p * 2];
					int word1 = section[start + p * 2 + 1];
					int blockIdx = word0 & 0xFFFF;
					if ((table.block(blockIdx).flags & GpuTerrainAttributeTables.F_AIR) != 0) { continue; }
					int biomeIdx = (word0 >>> 16) & 0xFFFF;
					int topYRel = ((word1 >>> 12) & 0xFFF) + (word1 & 0xFFF);
					colorPos.setX(baseX + (cx << sectionDetail));
					colorPos.setY(minHeight + topYRel - 1);
					colorPos.setZ(baseZ + (cz << sectionDetail));
					int ref = level.getBlockColor(colorPos, table.biomeWrapper(biomeIdx), ds, table.blockWrapper(blockIdx), false);
					int got = GpuTerrainAttributeTables.resolveColor(table, section, cx, cz, blockIdx, biomeIdx, topYRel, colorRadius);
					if (ref != got)
					{
						attributeMismatch = "color mismatch col=" + cx + "," + cz + " p=" + p
								+ " block=" + blockKeys[blockIdx] + " biome=" + biomeKeys[biomeIdx]
								+ " ref=0x" + Integer.toHexString(ref) + " got=0x" + Integer.toHexString(got);
						return;
					}
					pointsChecked++;
					if (table.block(blockIdx).needsPostTint) { tintPoints++; }
					colorBlocks.add(blockIdx);
				}
			}
			attributeSummary = "blocks=" + blockCount + " biomes=" + biomeCount
					+ " modelBlocks=" + modelCount + " setIds=" + setIds.size()
					+ " colorPoints=" + pointsChecked + " colorBlocks=" + colorBlocks.size()
					+ " tintPoints=" + tintPoints + " radius=" + colorRadius;
		}
		catch (Throwable t)
		{
			attributeMismatch = "exception " + t.getClass().getSimpleName() + ": " + t.getMessage();
			LOGGER.error("[rawvk] attribute table exception", t);
		}
	}


	private static void runRenderTransformTest(IClientLevelWrapper level, int[] section)
	{
		try
		{
			AbstractDhApiRenderDefinition renderDefinition = OverrideInjector.INSTANCE.get(AbstractDhApiRenderDefinition.class);
			if (renderDefinition == null)
			{
				renderMismatch = "no render definition";
				return;
			}
			int blockCount = GpuLodSection.blockPaletteCount(section);
			int biomeCount = GpuLodSection.biomePaletteCount(section);
			String[] blockKeys = new String[blockCount];
			String[] biomeKeys = new String[biomeCount];
			for (int i = 0; i < blockCount; i++) blockKeys[i] = GpuLodSection.blockKey(section, i);
			for (int i = 0; i < biomeCount; i++) biomeKeys[i] = GpuLodSection.biomeKey(section, i);
			GpuTerrainAttributeTables table = new GpuTerrainAttributeTables(level, renderDefinition, blockKeys, biomeKeys);
			FullDataSourceV2 ds = sectionToFullDataSource(section, level);
			ColumnRenderSource ref = FullDataToRenderDataTransformer.transformFullDataToRenderSource(ds, level, renderDefinition, null);
			ColumnRenderSource got = GpuLodRenderTransformer.transform(level, renderDefinition, table, section);
			if (ref == null || got == null)
			{
				renderMismatch = "null render source ref=" + (ref != null) + " got=" + (got != null);
				return;
			}
			if (ref.isEmpty() != got.isEmpty() || ref.maxVerticalSliceCount != got.maxVerticalSliceCount
					|| ref.hasSetIds() != got.hasSetIds() || ref.usesTextures() != got.usesTextures())
			{
				renderMismatch = "header empty=" + ref.isEmpty() + "/" + got.isEmpty()
						+ " slices=" + ref.maxVerticalSliceCount + "/" + got.maxVerticalSliceCount
						+ " setIds=" + ref.hasSetIds() + "/" + got.hasSetIds()
						+ " textures=" + ref.usesTextures() + "/" + got.usesTextures();
				return;
			}
			if (ref.getPaletteSize() != got.getPaletteSize())
			{
				renderMismatch = "palette size " + ref.getPaletteSize() + "/" + got.getPaletteSize();
				return;
			}
			for (int i = 0; i < ref.getPaletteSize(); i++)
			{
				if (ref.getPaletteSetId(i) != got.getPaletteSetId(i) || ref.getPaletteBlockId(i) != got.getPaletteBlockId(i))
				{
					renderMismatch = "palette[" + i + "] ref=" + ref.getPaletteSetId(i) + "/" + ref.getPaletteBlockId(i)
							+ " got=" + got.getPaletteSetId(i) + "/" + got.getPaletteBlockId(i);
					return;
				}
			}
			int maxSlices = ref.maxVerticalSliceCount;
			int pointCount = 0;
			int tintPoints = 0;
			for (int x = 0; x < ColumnRenderSource.WIDTH; x++)
			{
				for (int z = 0; z < ColumnRenderSource.WIDTH; z++)
				{
					int columnIndex = x * ColumnRenderSource.WIDTH + z;
					long rv = ref.voidRenderDataContainer.getLong(columnIndex);
					long gv = got.voidRenderDataContainer.getLong(columnIndex);
					if (rv != gv)
					{
						renderMismatch = "void col=" + x + "," + z + " ref=0x" + Long.toHexString(rv) + " got=0x" + Long.toHexString(gv);
						return;
					}
					if (ref.columnDrawsModels(x, z) != got.columnDrawsModels(x, z))
					{
						renderMismatch = "models flag col=" + x + "," + z;
						return;
					}
					for (int i = 0; i < maxSlices; i++)
					{
						long r = ref.getDataPoint(x, z, i);
						long g = got.getDataPoint(x, z, i);
						if (r != g)
						{
							renderMismatch = "point col=" + x + "," + z + " i=" + i
									+ " ref=0x" + Long.toHexString(r) + " got=0x" + Long.toHexString(g);
							return;
						}
						if (r == 0 || RenderDataPointUtil.hasZeroHeight(r)) { continue; }
						int rp = ref.getDataPointPaletteIndex(x, z, i);
						int gp = got.getDataPointPaletteIndex(x, z, i);
						if (ref.getPaletteSetId(rp) != got.getPaletteSetId(gp)
								|| ref.getPaletteBlockId(rp) != got.getPaletteBlockId(gp)
								|| ref.getDataPointFluidAmount(x, z, i) != got.getDataPointFluidAmount(x, z, i)
								|| ref.isDataPointWaterlogged(x, z, i) != got.isDataPointWaterlogged(x, z, i))
						{
							renderMismatch = "attrs col=" + x + "," + z + " i=" + i
									+ " refPalette=" + ref.getPaletteSetId(rp) + "/" + ref.getPaletteBlockId(rp)
									+ " gotPalette=" + got.getPaletteSetId(gp) + "/" + got.getPaletteBlockId(gp)
									+ " fluid=" + ref.getDataPointFluidAmount(x, z, i) + "/" + got.getDataPointFluidAmount(x, z, i)
									+ " waterlogged=" + ref.isDataPointWaterlogged(x, z, i) + "/" + got.isDataPointWaterlogged(x, z, i);
							return;
						}
						pointCount++;
					}
				}
			}
			renderSummary = "slices=" + maxSlices + " points=" + pointCount + " palette=" + ref.getPaletteSize()
					+ " setIds=" + ref.hasSetIds();
			prepareGpuRenderTest(level, renderDefinition, table, section, ref);
		}
		catch (Throwable t)
		{
			renderMismatch = "exception " + t.getClass().getSimpleName() + ": " + t.getMessage();
			LOGGER.error("[rawvk] render transform exception", t);
		}
	}

	private static void prepareGpuRenderTest(IClientLevelWrapper level, AbstractDhApiRenderDefinition renderDefinition,
			GpuTerrainAttributeTables table, int[] section, ColumnRenderSource ref)
	{
		int maxSlices = ref.maxVerticalSliceCount;
		int detail = GpuLodSection.detail(section);
		int sectionX = GpuLodSection.sectionX(section);
		int sectionZ = GpuLodSection.sectionZ(section);
		int minY = level.getMinHeight();
		int height = GpuLodSection.height(section);
		boolean modelsDrawn = BlockRenderRegistry.modelsDrawnAtDetailLevel((byte) detail, renderDefinition);
		boolean caveCulling = Config.Client.Advanced.Graphics.Culling.enableCaveCulling.get()
				&& !level.hasCeiling() && !level.getDimensionType().isTheEnd();
		boolean ignoreNonColliding = Config.Client.Advanced.Graphics.Culling.blocksToIgnore.get() == EDhApiBlocksToAvoid.NON_COLLIDING;
		boolean colorBelow = Config.Client.Advanced.Graphics.Culling.tintWithAvoidedBlocks.get();
		int radius = Config.Client.Advanced.Graphics.Quality.lodBiomeBlending.get();
		int caveCullMaxY = Config.Client.Advanced.Graphics.Culling.caveCullingHeight.get() - minY;
		int cfgFlags = (caveCulling ? 1 : 0)
				| (ignoreNonColliding ? 2 : 0)
				| (colorBelow ? 4 : 0)
				| (modelsDrawn ? 8 : 0)
				| (ref.hasSetIds() ? 16 : 0)
				| (ref.usesTextures() ? 32 : 0);
		GpuLodPaddedSectionAssembler.Result paddedResult = GpuLodPaddedSectionAssembler.assemble(
				section, null, null, null, null, null, null, null, null);
		int[] padded = paddedResult.words;
		GpuTerrainAttributeTables.GpuTables gpuTables = table.packGpu();
		int[] params = new int[16];
		params[0] = detail;
		params[1] = sectionX;
		params[2] = sectionZ;
		params[3] = minY;
		params[4] = height;
		params[5] = maxSlices;
		params[6] = table.biomeCount();
		params[7] = table.blockCount();
		params[8] = radius;
		params[9] = caveCullMaxY;
		params[10] = cfgFlags;
		params[11] = 0;
		int[] expected = new int[GpuLodRenderColumns.wordsFor(maxSlices)];
		boolean sectionEmpty = GpuLodSection.hasFlag(section, GpuLodSection.FLAG_EMPTY);
		expected[GpuLodRenderColumns.H_MAGIC] = GpuLodRenderColumns.MAGIC;
		expected[GpuLodRenderColumns.H_VERSION] = GpuLodRenderColumns.VERSION;
		int headerFlags = (sectionEmpty ? GpuLodRenderColumns.FLAG_EMPTY : 0)
				| (ref.hasSetIds() ? GpuLodRenderColumns.FLAG_HAS_SET_IDS : 0)
				| (ref.usesTextures() ? GpuLodRenderColumns.FLAG_USES_TEXTURES : 0)
				| (modelsDrawn ? GpuLodRenderColumns.FLAG_MODELS_DRAWN : 0);
		expected[GpuLodRenderColumns.H_FLAGS] = headerFlags;
		expected[GpuLodRenderColumns.H_DETAIL] = detail;
		expected[GpuLodRenderColumns.H_SECTION_X] = sectionX;
		expected[GpuLodRenderColumns.H_SECTION_Z] = sectionZ;
		expected[GpuLodRenderColumns.H_MIN_Y] = minY;
		expected[GpuLodRenderColumns.H_HEIGHT] = height;
		expected[GpuLodRenderColumns.H_WIDTH] = GpuLodRenderColumns.WIDTH;
		expected[GpuLodRenderColumns.H_COLUMN_COUNT] = GpuLodRenderColumns.COLUMN_COUNT;
		expected[GpuLodRenderColumns.H_VERTICAL_SLICES] = maxSlices;
		expected[GpuLodRenderColumns.H_TOTAL_WORDS] = expected.length;
		expected[GpuLodRenderColumns.H_COLUMN_TABLE_OFFSET] = GpuLodRenderColumns.HEADER_WORDS;
		int pointsOffset = GpuLodRenderColumns.HEADER_WORDS + GpuLodRenderColumns.COLUMN_COUNT * GpuLodRenderColumns.COLUMN_TABLE_WORDS;
		expected[GpuLodRenderColumns.H_POINTS_OFFSET] = pointsOffset;
		int pointCount = 0;
		if (!sectionEmpty)
		{
			for (int x = 0; x < ColumnRenderSource.WIDTH; x++)
			{
				for (int z = 0; z < ColumnRenderSource.WIDTH; z++)
				{
					int gx = x + 1;
					int gz = z + 1;
					int colIdx = GpuLodRenderColumns.columnIndex(gx, gz);
					int cbase = GpuLodRenderColumns.HEADER_WORDS + colIdx * GpuLodRenderColumns.COLUMN_TABLE_WORDS;
					long voidData = ref.voidRenderDataContainer.getLong(x * ColumnRenderSource.WIDTH + z);
					expected[cbase] = (int) voidData;
					expected[cbase + 1] = (int) (voidData >>> 32);
					expected[cbase + 2] = 1 | (ref.columnDrawsModels(x, z) ? 2 : 0);
					for (int i = 0; i < maxSlices; i++)
					{
						int p = pointsOffset + (colIdx * maxSlices + i) * 4;
						long data = ref.getDataPoint(x, z, i);
						expected[p] = (int) data;
						expected[p + 1] = (int) (data >>> 32);
						if (data != 0 && !RenderDataPointUtil.hasZeroHeight(data))
						{
							int pal = ref.getDataPointPaletteIndex(x, z, i);
							expected[p + 2] = ref.getPaletteBlockId(pal);
							expected[p + 3] = (ref.getPaletteSetId(pal) & 0xFFFF)
									| ((ref.getDataPointFluidAmount(x, z, i) & 0xF) << 16)
									| (ref.isDataPointWaterlogged(x, z, i) ? (1 << 20) : 0);
							pointCount++;
						}
					}
				}
			}
		}
		renderGpuPadded = padded;
		renderGpuBlockWords = gpuTables.blockWords;
		renderGpuTintWords = gpuTables.tintWords;
		renderGpuParams = params;
		renderGpuExpected = expected;
		gpuRenderSummary = "slices=" + maxSlices + " centerCols=4096 points=" + pointCount
				+ " padWords=" + padded.length + " gpuBlocks=" + gpuTables.blockCount + " biomes=" + gpuTables.biomeCount;
		prepareGpuJobTest(level, renderDefinition, table, ref);
	}

	private static void prepareGpuJobTest(IClientLevelWrapper level, AbstractDhApiRenderDefinition renderDefinition,
			GpuTerrainAttributeTables table, ColumnRenderSource ref)
	{
		try
		{
			int maxSlices = ref.maxVerticalSliceCount;
			int[] expected = RawVkGpuMesher.buildJobWordsForTest(ref, level, renderDefinition, null, null);
			if (expected == null)
			{
				jobGpuSkip = "CPU tryHandle returned null (GPU mesh disabled or unsupported config)";
				return;
			}
			GpuMeshSetLibrary library = new GpuMeshSetLibrary(table, level);
			byte detail = ref.getDataDetailLevel();
			boolean drawModels = BlockRenderRegistry.modelsDrawnAtDetailLevel(detail, renderDefinition);
			boolean doTransparency = Config.Client.Advanced.Graphics.Quality.transparency.get() == EDhApiTransparency.COMPLETE;
			boolean caveCulling = Config.Client.Advanced.Graphics.Culling.enableCaveCulling.get();
			int grassMode = Config.Client.Advanced.Graphics.Quality.grassSideRendering.get().ordinal();
			int jobFlags = RawVkGpuMesher.F_LOWER_FLUID
					| (doTransparency ? RawVkGpuMesher.F_DO_TRANSPARENCY : 0)
					| (drawModels ? RawVkGpuMesher.F_DRAW_MODELS : 0)
					| (ref.usesTextures() ? RawVkGpuMesher.F_USES_TEXTURES : 0)
					| (caveCulling ? RawVkGpuMesher.F_CAVE_CULLING : 0)
					| ((grassMode & 7) << RawVkGpuMesher.F_GRASS_MODE_SHIFT);
			int[] params = new int[16];
			params[0] = level.getMinHeight();
			params[1] = jobFlags;
			params[2] = caveCulling ? Config.Client.Advanced.Graphics.Culling.caveCullingHeight.get() - level.getMinHeight() : Integer.MIN_VALUE;
			params[3] = Float.floatToRawIntBits(Config.Client.Advanced.Graphics.Quality.saturationMultiplier.get());
			params[4] = Float.floatToRawIntBits(Config.Client.Advanced.Graphics.Quality.brightnessMultiplier.get());
			params[5] = level.getDirtBlockColor();
			IWrapperFactory factory = SingletonInjector.INSTANCE.get(IWrapperFactory.class);
			IBlockStateWrapper water = drawModels ? factory.getWaterBlockStateWrapper(level) : null;
			params[6] = water != null ? renderDefinition.getBlockId(water) : 0;
			for (EDhDirection dir : EDhDirection.ALL)
			{
				params[8 + dir.faceIndex] = Float.floatToRawIntBits(level.getShade(dir));
			}
			jobGpuExpected = expected;
			jobGpuLibraryWords = library.words;
			jobGpuParams = params;
			jobGpuScratchWords = new int[2 + 2 * library.entryCount];
			jobGpuOutputWords = 32 + library.entryCount * 24 + library.modelQuadCount * 12
					+ 66 * 66 * 4 + 66 * 66 * maxSlices * 4;
			jobGpuSummary = "sets=" + expected[RawVkGpuMesher.H_SET_COUNT] + " models=" + expected[RawVkGpuMesher.H_MODEL_COUNT]
					+ " words=" + expected.length + " entries=" + library.entryCount
					+ " libModels=" + library.modelQuadCount + " waterEntry=" + library.waterEntry;
		}
		catch (Throwable t)
		{
			jobGpuSkip = "exception " + t.getClass().getSimpleName() + ": " + t.getMessage();
			LOGGER.error("[rawvk] job pack probe prep exception", t);
		}
	}

	private static HashSet<IBlockStateWrapper> getProbeSnowSet(IClientLevelWrapper level, IWrapperFactory factory)
	{
		HashSet<IBlockStateWrapper> built = new HashSet<>();
		String[] names = { "minecraft:snow", "minecraft:snow_layer" };
		for (String name : names)
		{
			for (int layers = 1; layers <= 3; layers++)
			{
				IBlockStateWrapper wrapper = factory.deserializeBlockStateWrapperOrGetDefault(
						name + "_STATE_{layers:" + layers + "}", level);
				if (wrapper.getSerialString().contains("layers")) built.add(wrapper);
			}
		}
		return built;
	}
	private static void checkParentTest(String label, ParentTestData data, ParentGpuBuffers gpu)
	{
		if (data.cpuMismatch == null)
		{
			LOGGER.info("[rawvk] chunk LOD parent CPU vs FullDataSourceV2 PASS " + label
					+ " steps=" + data.stepChildren.length);
		}
		else
		{
			failed = true;
			LOGGER.error("[rawvk] chunk LOD parent CPU vs FullDataSourceV2 FAIL " + label + ": " + data.cpuMismatch);
		}
		String mismatch = compareParentSteps(data, gpu);
		if (mismatch != null)
		{
			failed = true;
			LOGGER.error("[rawvk] chunk LOD parent parity FAIL " + label + ": " + mismatch);
		}
		else
		{
			int last = data.stepExpected.length - 1;
			LOGGER.info("[rawvk] chunk LOD parent parity PASS " + label
					+ " steps=" + data.stepExpected.length
					+ " words=" + data.stepExpected[last].length
					+ " points=" + GpuLodSection.pointCount(data.stepExpected[last]));
		}
	}
	private static void destroyParentGpuBuffers(ParentGpuBuffers gpu)
	{
		if (gpu.dummyParent != null) { gpu.dummyParent.destroy(); gpu.dummyParent = null; }
		if (gpu.scratch != null) { gpu.scratch.destroy(); gpu.scratch = null; }
		if (gpu.children != null)
		{
			for (RawVkHostBuffer b : gpu.children) { if (b != null) { b.destroy(); } }
			gpu.children = null;
		}
		if (gpu.outputs != null)
		{
			for (RawVkHostBuffer b : gpu.outputs) { if (b != null) { b.destroy(); } }
			gpu.outputs = null;
		}
		if (gpu.metas != null)
		{
			for (RawVkHostBuffer b : gpu.metas) { if (b != null) { b.destroy(); } }
			gpu.metas = null;
		}
	}
	private static void cleanup()
	{
		VulkanDevice device = RawVkRuntime.device();
		if (device != null)
		{
			VkDevice vk = device.vkDevice();
			if (pipeline != 0L)
			{
				VK12.vkDestroyPipeline(vk, pipeline, null);
				pipeline = 0L;
			}
			if (sectionPipeline != 0L)
			{
				VK12.vkDestroyPipeline(vk, sectionPipeline, null);
				sectionPipeline = 0L;
			}
			if (parentPipeline != 0L)
			{
				VK12.vkDestroyPipeline(vk, parentPipeline, null);
				parentPipeline = 0L;
			}
			if (childPipeline != 0L)
			{
				VK12.vkDestroyPipeline(vk, childPipeline, null);
				childPipeline = 0L;
			}
			if (renderPipeline != 0L)
			{
				VK12.vkDestroyPipeline(vk, renderPipeline, null);
				renderPipeline = 0L;
			}
			if (jobPipeline != 0L)
			{
				VK12.vkDestroyPipeline(vk, jobPipeline, null);
				jobPipeline = 0L;
			}
			if (resourceHeap != null)
			{
				resourceHeap.destroy(vk);
				resourceHeap = null;
			}
			for (int i = 0; i < 2; i++)
			{
				if (inputBuffers[i] != null)
				{
					inputBuffers[i].destroy();
					inputBuffers[i] = null;
				}
				if (outputBuffers[i] != null)
				{
					outputBuffers[i].destroy();
					outputBuffers[i] = null;
				}
			}
			if (sectionInputBuffer != null) { sectionInputBuffer.destroy(); sectionInputBuffer = null; }
			if (sectionScratchBuffer != null) { sectionScratchBuffer.destroy(); sectionScratchBuffer = null; }
			if (sectionOutputBuffer != null) { sectionOutputBuffer.destroy(); sectionOutputBuffer = null; }
			if (sectionMetaBuffer != null) { sectionMetaBuffer.destroy(); sectionMetaBuffer = null; }
			if (renderInputBuffer != null) { renderInputBuffer.destroy(); renderInputBuffer = null; }
			if (renderBlockBuffer != null) { renderBlockBuffer.destroy(); renderBlockBuffer = null; }
			if (renderTintBuffer != null) { renderTintBuffer.destroy(); renderTintBuffer = null; }
			if (renderParamBuffer != null) { renderParamBuffer.destroy(); renderParamBuffer = null; }
			if (renderOutputBuffer != null) { renderOutputBuffer.destroy(); renderOutputBuffer = null; }
			if (jobLibraryBuffer != null) { jobLibraryBuffer.destroy(); jobLibraryBuffer = null; }
			if (jobParamBuffer != null) { jobParamBuffer.destroy(); jobParamBuffer = null; }
			if (jobOutputBuffer != null) { jobOutputBuffer.destroy(); jobOutputBuffer = null; }
			if (jobScratchBuffer != null) { jobScratchBuffer.destroy(); jobScratchBuffer = null; }
			if (realParentGpu != null) { destroyParentGpuBuffers(realParentGpu); realParentGpu = null; }
			if (syntheticParentGpu != null) { destroyParentGpuBuffers(syntheticParentGpu); syntheticParentGpu = null; }
			if (childGpu != null)
			{
				for (ChildGpuBuffers gpu : childGpu) { if (gpu != null) { destroyChildGpuBuffers(gpu); } }
				childGpu = null;
			}
		}
	}

	private static void maybeExit()
	{
		if (AUTO_EXIT)
		{
			Minecraft mc = Minecraft.getInstance();
			mc.execute(mc::stop);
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
