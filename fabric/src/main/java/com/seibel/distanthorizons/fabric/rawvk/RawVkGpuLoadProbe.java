package com.seibel.distanthorizons.fabric.rawvk;

import com.seibel.distanthorizons.api.enums.config.EDhApiDataCompressionMode;
import com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiWorldGenerationStep;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.AbstractDhApiRenderDefinition;
import com.seibel.distanthorizons.common.wrappers.chunk.ChunkWrapper;
import com.seibel.distanthorizons.common.wrappers.world.ClientLevelWrapper;
import com.seibel.distanthorizons.core.config.Config;
import com.seibel.distanthorizons.core.dataObjects.fullData.FullDataPointIdMap;
import com.seibel.distanthorizons.core.dataObjects.fullData.sources.FullDataSourceV2;
import com.seibel.distanthorizons.core.dependencyInjection.SingletonInjector;
import com.seibel.distanthorizons.core.level.IDhLevel;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import com.seibel.distanthorizons.core.wrapperInterfaces.IWrapperFactory;
import com.seibel.distanthorizons.core.wrapperInterfaces.block.IBlockStateWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IBiomeWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IClientLevelWrapper;
import com.seibel.distanthorizons.coreapi.DependencyInjection.OverrideInjector;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodSection;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodSectionAssembler;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodSectionConverter;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodSectionEncoder;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodSectionStore;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.RawChunkPayload;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.RawChunkPayloadExtractor;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import java.util.Arrays;

/** Stage 4c opt-in test hooks: GLS1 test-world conversion and GPU load diagnostics. */
public final class RawVkGpuLoadProbe
{
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	private static final boolean CONVERT = Boolean.getBoolean("rawvk.convertGls1");
	private static final boolean TEST = Boolean.getBoolean("rawvk.gpuLoadTest");
	private static final boolean AUTO_EXIT = Boolean.getBoolean("rawvk.autoExit");
	private static int state = 0;
	private static int testPhase = 0;
	private static int testTicks = 0;
	private static long testPos = 0L;

	private RawVkGpuLoadProbe() { }

	public static void tick()
	{
		if (TEST)
		{
			testTick();
			return;
		}
		if (!CONVERT || state != 0)
		{
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		ClientLevel level = mc.level;
		if (level == null || mc.player == null)
		{
			return;
		}
		IClientLevelWrapper wrapper = ClientLevelWrapper.getWrapper(level);
		if (wrapper == null)
		{
			return;
		}
		IDhLevel dhLevel = wrapper.getDhLevel();
		if (dhLevel == null)
		{
			return;
		}
		state = 1;
		int threads = Integer.getInteger("rawvk.convertGls1Threads", 8);
		int limit = Integer.getInteger("rawvk.convertGls1Limit", 0);
		EDhApiDataCompressionMode mode = Config.Common.LodBuilding.dataCompression.get();
		String modeOverride = System.getProperty("rawvk.convertGls1Mode");
		if (modeOverride != null)
		{
			for (EDhApiDataCompressionMode candidate : EDhApiDataCompressionMode.values())
			{
				if (candidate.name().equalsIgnoreCase(modeOverride)) { mode = candidate; break; }
			}
		}
		final EDhApiDataCompressionMode finalMode = mode;
		final int finalLimit = limit;
		Thread thread = new Thread(() ->
		{
			try
			{
				GpuLodSectionConverter.Stats stats = GpuLodSectionConverter.convertAll(dhLevel, wrapper, finalMode, threads, finalLimit);
				LOGGER.info("[rawvk] convertGls1 DONE converted=" + stats.converted + " failed=" + stats.failed);
			}
			catch (Throwable t)
			{
				LOGGER.error("[rawvk] convertGls1 failed", t);
			}
			state = 2;
			if (AUTO_EXIT)
			{
				mc.execute(mc::stop);
			}
		}, "rawvk-gls1-convert-main");
		thread.setDaemon(true);
		thread.start();
	}

	private static void testTick()
	{
		try
		{
			Minecraft mc = Minecraft.getInstance();
			ClientLevel level = mc.level;
			if (level == null || mc.player == null)
			{
				return;
			}
			IClientLevelWrapper wrapper = ClientLevelWrapper.getWrapper(level);
			if (wrapper == null) { return; }
			IDhLevel dhLevel = wrapper.getDhLevel();
			if (dhLevel == null) { return; }
			if (testPhase == 0)
			{
				if (!runEncoderRoundTripTest(level, wrapper, dhLevel))
				{
					return;
				}
				testPhase = 1;
				testTicks = 0;
			}
			if (testPhase == 1)
			{
				testTicks++;
				if (testTicks == 3)
				{
					AbstractDhApiRenderDefinition renderDefinition = OverrideInjector.INSTANCE.get(AbstractDhApiRenderDefinition.class);
					boolean handled = RawVkGpuRenderLoader.tryHandle(dhLevel, wrapper, testPos, renderDefinition);
					LOGGER.info("[rawvk] gpuLoadTest tryHandle=" + handled + " pos=" + DhSectionPos.toString(testPos));
					if (!handled)
					{
						LOGGER.error("[rawvk] gpuLoadTest FAIL: tryHandle rejected");
						testPhase = 3;
					}
					else
					{
						testPhase = 2;
					}
				}
			}
			else if (testPhase == 2)
			{
				testTicks++;
				if (RawVkGpuRenderLoader.publishedCount() > 0L)
				{
					LOGGER.info("[rawvk] gpuLoadTest PASS " + RawVkGpuRenderLoader.statsString());
					testPhase = 3;
				}
				else if (testTicks > 600)
				{
					LOGGER.error("[rawvk] gpuLoadTest FAIL (timeout) " + RawVkGpuRenderLoader.statsString());
					testPhase = 3;
				}
			}
			else if (testPhase == 3)
			{
				testPhase = 4;
				if (AUTO_EXIT)
				{
					mc.execute(mc::stop);
				}
			}
		}
		catch (Throwable t)
		{
			LOGGER.error("[rawvk] gpuLoadTest exception", t);
			testPhase = 3;
		}
	}

	private static boolean runEncoderRoundTripTest(ClientLevel level, IClientLevelWrapper wrapper, IDhLevel dhLevel) throws Exception
	{
		Minecraft mc = Minecraft.getInstance();
		int centerCx = mc.player.blockPosition().getX() >> 4;
		int centerCz = mc.player.blockPosition().getZ() >> 4;
		int sectionX = centerCx >> 2;
		int sectionZ = centerCz >> 2;
		int[][] payloads = new int[16][];
		for (int lz = 0; lz < 4; lz++)
		{
			for (int lx = 0; lx < 4; lx++)
			{
				LevelChunk chunk = level.getChunkSource().getChunkNow(sectionX * 4 + lx, sectionZ * 4 + lz);
				if (chunk == null)
				{
					return false;
				}
				payloads[lx + lz * 4] = RawChunkPayloadExtractor.extract(wrapper, new ChunkWrapper(chunk, wrapper));
			}
		}
		int genStep = EDhApiWorldGenerationStep.LIGHT.value;
		int compressionMode = Config.Common.LodBuilding.worldCompression.get().value;
		GpuLodSectionAssembler.Result assembled = GpuLodSectionAssembler.assemble(payloads, genStep, compressionMode);
		int[] section = assembled.words;
		testPos = GpuLodSectionStore.posOf(section);
		FullDataSourceV2 ds = sectionToFullDataSource(section, wrapper);
		try
		{
			int[] words2 = GpuLodSectionEncoder.encode(ds, wrapper);
			String encMismatch = compareSectionsSemantic(section, words2);
			if (encMismatch != null)
			{
				LOGGER.error("[rawvk] gpuLoadTest FAIL encoder: " + encMismatch + " len=" + section.length + "/" + words2.length);
			}
			else
			{
				LOGGER.info("[rawvk] gpuLoadTest encoder GLS1->FullData->GLS1 PASS words=" + section.length);
			}
		}
		finally
		{
			ds.close();
		}
		GpuLodSectionStore store = GpuLodSectionStore.forLevel(dhLevel);
		EDhApiDataCompressionMode mode = Config.Common.LodBuilding.dataCompression.get();
		int blobBytes = store.save(section, mode);
		int[] loaded = store.get(testPos);
		if (loaded == null || !Arrays.equals(section, loaded))
		{
			LOGGER.error("[rawvk] gpuLoadTest FAIL store roundtrip");
			return true;
		}
		LOGGER.info("[rawvk] gpuLoadTest store roundtrip PASS blobBytes=" + blobBytes
				+ " db=" + store.databaseFile() + " " + store.statsString());
		return true;
	}

	private static String compareSectionsSemantic(int[] a, int[] b)
	{
		if (GpuLodSection.detail(a) != GpuLodSection.detail(b) || GpuLodSection.sectionX(a) != GpuLodSection.sectionX(b)
				|| GpuLodSection.sectionZ(a) != GpuLodSection.sectionZ(b) || GpuLodSection.minY(a) != GpuLodSection.minY(b)
				|| GpuLodSection.height(a) != GpuLodSection.height(b) || GpuLodSection.pointCount(a) != GpuLodSection.pointCount(b))
		{
			return "header mismatch";
		}
		int ac = GpuLodSection.blockPaletteCount(a), bc = GpuLodSection.blockPaletteCount(b);
		String[] aBlocks = new String[ac], bBlocks = new String[bc];
		for (int i = 0; i < ac; i++) { aBlocks[i] = GpuLodSection.blockKey(a, i); }
		for (int i = 0; i < bc; i++) { bBlocks[i] = GpuLodSection.blockKey(b, i); }
		if (ac == 0 || bc == 0) { return "empty block palette"; }
		int ab = GpuLodSection.biomePaletteCount(a), bb = GpuLodSection.biomePaletteCount(b);
		String[] aBiomes = new String[ab], bBiomes = new String[bb];
		for (int i = 0; i < ab; i++) { aBiomes[i] = GpuLodSection.biomeKey(a, i); }
		for (int i = 0; i < bb; i++) { bBiomes[i] = GpuLodSection.biomeKey(b, i); }
		if (ab == 0 || bb == 0) { return "empty biome palette"; }
		for (int c = 0; c < GpuLodSection.COLUMN_COUNT; c++)
		{
			int ca = GpuLodSection.columnCount(a, c), cb = GpuLodSection.columnCount(b, c);
			if (ca != cb) { return "column " + c + " count " + ca + "/" + cb; }
			if (GpuLodSection.columnWord1(a, c) != GpuLodSection.columnWord1(b, c))
			{
				return "column " + c + " word1 " + Integer.toHexString(GpuLodSection.columnWord1(a, c)) + "/" + Integer.toHexString(GpuLodSection.columnWord1(b, c));
			}
			int sa = GpuLodSection.columnPointStart(a, c), sb = GpuLodSection.columnPointStart(b, c);
			for (int p = 0; p < ca; p++)
			{
				int wa0 = a[sa + p * 2], wb0 = b[sb + p * 2];
				int wa1 = a[sa + p * 2 + 1], wb1 = b[sb + p * 2 + 1];
				if (wa1 != wb1)
				{
					return "column " + c + " point " + p + " word1 " + Integer.toHexString(wa1) + "/" + Integer.toHexString(wb1);
				}
				String ka = aBlocks[wa0 & 0xFFFF] + "|" + aBiomes[(wa0 >>> 16) & 0xFFFF];
				String kb = bBlocks[wb0 & 0xFFFF] + "|" + bBiomes[(wb0 >>> 16) & 0xFFFF];
				if (!ka.equals(kb))
				{
					return "column " + c + " point " + p + " block/biome " + ka + " vs " + kb;
				}
			}
		}
		return null;
	}

	private static FullDataSourceV2 sectionToFullDataSource(int[] section, IClientLevelWrapper levelWrapper) throws Exception
	{
		int blockCount = GpuLodSection.blockPaletteCount(section);
		int biomeCount = GpuLodSection.biomePaletteCount(section);
		IWrapperFactory factory = SingletonInjector.INSTANCE.get(IWrapperFactory.class);
		IBlockStateWrapper[] blocks = new IBlockStateWrapper[blockCount];
		for (int i = 0; i < blockCount; i++) { blocks[i] = factory.deserializeBlockStateWrapper(GpuLodSection.blockKey(section, i), levelWrapper); }
		IBiomeWrapper[] biomes = new IBiomeWrapper[biomeCount];
		for (int i = 0; i < biomeCount; i++) { biomes[i] = factory.deserializeBiomeWrapper(GpuLodSection.biomeKey(section, i), levelWrapper); }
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
				list.add((Integer.toUnsignedLong(word1) << 32) | (id & 0xFFFFFFFFL));
			}
			data[cpuIndex] = list;
			int colWord1 = GpuLodSection.columnWord1(section, c);
			genSteps[cpuIndex] = (byte) ((colWord1 >>> 16) & 0xFF);
			compression[cpuIndex] = (byte) ((colWord1 >>> 24) & 0xFF);
		}
		return FullDataSourceV2.createWithData(pos, mapping, data, genSteps, compression);
	}
}
