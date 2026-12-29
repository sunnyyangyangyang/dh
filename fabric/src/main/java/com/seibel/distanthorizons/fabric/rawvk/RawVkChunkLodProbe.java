package com.seibel.distanthorizons.fabric.rawvk;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.seibel.distanthorizons.common.wrappers.chunk.ChunkWrapper;
import com.seibel.distanthorizons.common.wrappers.world.ClientLevelWrapper;
import com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiWorldGenerationStep;
import com.seibel.distanthorizons.core.config.Config;
import com.seibel.distanthorizons.core.dataObjects.fullData.sources.FullDataSourceV2;
import com.seibel.distanthorizons.core.dataObjects.transformers.LodDataBuilder;
import com.seibel.distanthorizons.core.generation.DhLightingEngine;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.core.util.FullDataPointUtil;
import com.seibel.distanthorizons.core.util.LodUtil;
import com.seibel.distanthorizons.core.wrapperInterfaces.block.IBlockStateWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.chunk.IChunkWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IBiomeWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.ILevelWrapper;
import com.seibel.distanthorizons.fabric.mixins.client.MixinVulkanCommandEncoderAccessor;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuChunkColumnBuilder;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuChunkColumns;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodSection;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodSectionAssembler;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.RawChunkPayload;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.RawChunkPayloadExtractor;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.RawChunkPayloadWriter;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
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
		resourceHeap = DescriptorHeap.createResource(vk, physicalDevice, 0, 8, 0);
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
		pipeline = createComputePipeline(vk, SHADER_SPV);
		sectionPipeline = createComputePipeline(vk, SECTION_SHADER_SPV);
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
