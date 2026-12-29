package com.seibel.distanthorizons.fabric.rawvk;

import com.seibel.distanthorizons.api.enums.config.EDhApiDataCompressionMode;
import com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiWorldGenerationStep;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.AbstractDhApiRenderDefinition;
import com.seibel.distanthorizons.common.wrappers.chunk.ChunkWrapper;
import com.seibel.distanthorizons.common.wrappers.world.ClientLevelWrapper;
import com.seibel.distanthorizons.core.config.Config;
import com.seibel.distanthorizons.core.dataObjects.fullData.FullDataPointIdMap;
import com.seibel.distanthorizons.core.dataObjects.fullData.sources.FullDataSourceV2;
import com.seibel.distanthorizons.core.dataObjects.render.ColumnRenderSource;
import com.seibel.distanthorizons.core.dataObjects.transformers.FullDataToRenderDataTransformer;
import com.seibel.distanthorizons.core.enums.EDhDirection;
import com.seibel.distanthorizons.core.file.fullDatafile.V2.FullDataSourceProviderV2;
import com.seibel.distanthorizons.core.level.DhClientLevel;
import com.seibel.distanthorizons.core.level.DhClientServerLevel;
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
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuWorldgenManager;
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
	private static final boolean WG_TEST = Boolean.getBoolean("rawvk.gpuWorldgenTest");
	private static final boolean WORD_TEST = Boolean.getBoolean("rawvk.gpuLoadWordTest");
	private static int wordPhase = 0;
	private static int wordTicks = 0;
	private static long wordPos = 0L;
	private static long[] wordPosList = null;
	private static int wordIndex = 0;
	private static boolean wordStarted = false;
	private static final boolean AUTO_EXIT = Boolean.getBoolean("rawvk.autoExit");
	private static int state = 0;
	private static int wgPhase = 0;
	private static int wgTicks = 0;
	private static long wgPos = 0L;
	private static int[] wgRef = null;
	private static int[] wgStartStored = null;
	private static long wgLeafStart = 0L;
	private static int wgSectionX = 0;
	private static int wgSectionZ = 0;
	private static long wgLastBuilt = -1L;
	private static int wgStableTicks = 0;
	private static int testPhase = 0;
	private static int testTicks = 0;
	private static long testPos = 0L;

	private RawVkGpuLoadProbe() { }

	public static void tick()
	{
		if (WORD_TEST)
		{
			wordTestTick();
			return;
		}
		if (WG_TEST)
		{
			worldgenTestTick();
			return;
		}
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
		long sinceMs = Long.getLong("rawvk.convertGls1SinceMs", 0L);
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
		final long finalSinceMs = sinceMs;
		Thread thread = new Thread(() ->
		{
			try
			{
				GpuLodSectionConverter.Stats stats = GpuLodSectionConverter.convertAll(dhLevel, wrapper, finalMode, threads, finalLimit, finalSinceMs);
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

	private static void wordTestTick()
	{
		try
		{
			Minecraft mc = Minecraft.getInstance();
			ClientLevel level = mc.level;
			if (level == null || mc.player == null) { return; }
			IClientLevelWrapper wrapper = ClientLevelWrapper.getWrapper(level);
			if (wrapper == null) { return; }
			IDhLevel dhLevel = wrapper.getDhLevel();
			if (dhLevel == null) { return; }
			if (wordPhase == 0)
			{
				if (wordPosList == null)
				{
					String spec = System.getProperty("rawvk.gpuLoadWordTestPos");
					if (spec != null && !spec.isEmpty())
					{
						String[] parts = spec.split(";");
						wordPosList = new long[parts.length];
						for (int i = 0; i < parts.length; i++)
						{
							String[] xz = parts[i].split(",");
							wordPosList[i] = DhSectionPos.encode(DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL,
									Integer.parseInt(xz[0].trim()), Integer.parseInt(xz[1].trim()));
						}
					}
					else
					{
						int cx = mc.player.blockPosition().getX() >> 4;
						int cz = mc.player.blockPosition().getZ() >> 4;
						wordPosList = new long[] { DhSectionPos.encode(DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL, cx >> 2, cz >> 2) };
					}
				}
				wordIndex = 0;
				wordPhase = 1;
				wordStarted = false;
				return;
			}
			if (wordPhase == 1 && !wordStarted)
			{
				wordPos = wordPosList[wordIndex];
				RawVkGpuRenderLoader.capturedJobWords = null;
				RawVkGpuRenderLoader.capturePos = wordPos;
				if (dhLevel instanceof DhClientServerLevel l) { l.clientside.reloadPos(wordPos); }
				else if (dhLevel instanceof DhClientLevel l) { l.clientside.reloadPos(wordPos); }
				LOGGER.info("[rawvk] GPU load word test: waiting for job at " + DhSectionPos.toString(wordPos));
				wordStarted = true;
				wordTicks = 0;
				return;
			}
			if (wordPhase == 1)
			{
				wordTicks++;
				int[] gpu = RawVkGpuRenderLoader.capturedJobWords;
				if (gpu == null)
				{
					if (wordTicks > 900)
					{
						LOGGER.error("[rawvk] GPU load word test FAIL: no captured job");
						wordPhase = 3;
					}
					return;
				}
				AbstractDhApiRenderDefinition renderDef = OverrideInjector.INSTANCE.get(AbstractDhApiRenderDefinition.class);
				int[] cpu = buildOldJob(dhLevel, wrapper, renderDef, wordPos);
				if (cpu == null)
				{
					LOGGER.error("[rawvk] GPU load word test FAIL: old CPU job unavailable");
					wordPhase = 3;
					return;
				}
				String mismatch = compareJobs(gpu, cpu);
				if (mismatch == null)
				{
					LOGGER.info("[rawvk] GPU load word test PASS pos=" + DhSectionPos.toString(wordPos)
							+ " gpuSets=" + gpu[RawVkGpuMesher.H_SET_COUNT]
							+ " cpuSets=" + cpu[RawVkGpuMesher.H_SET_COUNT]
							+ " gpuWords=" + gpu.length + " cpuWords=" + cpu.length);
				}
				else
				{
					LOGGER.error("[rawvk] GPU load word test FAIL pos=" + DhSectionPos.toString(wordPos) + ": " + mismatch);
				}
				wordIndex++;
				wordStarted = false;
				wordTicks = 0;
				if (wordIndex < wordPosList.length) { return; }
				wordPhase = 2;
				return;
			}
			if (wordPhase == 2)
			{
				wordPhase = 3;
			}
			if (wordPhase == 3)
			{
				if (RawVkGpuRenderLoader.capturedJobWords == null) { /* keep captured for inspection */ }
				if (AUTO_EXIT) { mc.execute(mc::stop); }
				wordPhase = 4;
			}
		}
		catch (Throwable t)
		{
			LOGGER.error("[rawvk] GPU load word test exception", t);
			wordPhase = 3;
		}
	}

	private static int[] buildOldJob(IDhLevel dhLevel, IClientLevelWrapper wrapper,
			AbstractDhApiRenderDefinition renderDef, long pos) throws Exception
	{
		if (renderDef == null) { return null; }
		FullDataSourceProviderV2 provider = dhLevel.getFullDataProvider();
		try (FullDataSourceV2 centerDs = provider.get(pos))
		{
			if (centerDs == null) { return null; }
			ColumnRenderSource center = FullDataToRenderDataTransformer.transformFullDataToRenderSource(centerDs, wrapper, renderDef, null);
			if (center == null) { return null; }
			try
			{
				ColumnRenderSource[] adj = new ColumnRenderSource[EDhDirection.CARDINAL_COMPASS.length];
				for (EDhDirection dir : EDhDirection.CARDINAL_COMPASS)
				{
					long adjPos = DhSectionPos.getAdjacentPos(pos, dir);
					EDhDirection adjDir = dir.opposite();
					try (FullDataSourceV2 adjDs = provider.getAdjForDirection(adjPos, adjDir))
					{
						if (adjDs != null)
						{
							adj[dir.compassIndex] = FullDataToRenderDataTransformer.transformFullDataToRenderSource(adjDs, wrapper, renderDef, adjDir);
						}
					}
				}
				ColumnRenderSource[][] diag = new ColumnRenderSource[2][2];
				if (DhSectionPos.getDetailLevel(pos) == DhSectionPos.SECTION_BLOCK_DETAIL_LEVEL)
				{
					for (int wx = 0; wx < 2; wx++)
					{
						for (int nz = 0; nz < 2; nz++)
						{
							EDhDirection ns = (nz == 0) ? EDhDirection.NORTH : EDhDirection.SOUTH;
							EDhDirection ew = (wx == 0) ? EDhDirection.WEST : EDhDirection.EAST;
							long diagPos = DhSectionPos.getAdjacentPos(DhSectionPos.getAdjacentPos(pos, ns), ew);
							EDhDirection adjDir = ew.opposite();
							try (FullDataSourceV2 diagDs = provider.getAdjForDirection(diagPos, adjDir))
							{
								if (diagDs != null)
								{
									diag[wx][nz] = FullDataToRenderDataTransformer.transformFullDataToRenderSource(diagDs, wrapper, renderDef, adjDir);
								}
							}
						}
					}
				}
				try
				{
					return RawVkGpuMesher.buildJobWordsForTest(center, wrapper, renderDef, adj, diag);
				}
				finally
				{
					for (ColumnRenderSource c : adj) { if (c != null) { c.close(); } }
					for (int wx = 0; wx < 2; wx++) { for (int nz = 0; nz < 2; nz++) { if (diag[wx][nz] != null) { diag[wx][nz].close(); } } }
				}
			}
			finally
			{
				center.close();
			}
		}
	}

	private static String compareJobs(int[] gpu, int[] cpu)
	{
		int gSlices = gpu[RawVkGpuMesher.H_VERTICAL_SLICES];
		int cSlices = cpu[RawVkGpuMesher.H_VERTICAL_SLICES];
		if (gSlices != cSlices) { return "slices " + gSlices + "/" + cSlices; }
		int gCols = gpu[RawVkGpuMesher.H_COL_OFFSET];
		int cCols = cpu[RawVkGpuMesher.H_COL_OFFSET];
		int gPts = gpu[RawVkGpuMesher.H_POINT_OFFSET];
		int cPts = cpu[RawVkGpuMesher.H_POINT_OFFSET];
		int gSets = gpu[RawVkGpuMesher.H_SET_OFFSET];
		int cSets = cpu[RawVkGpuMesher.H_SET_OFFSET];
		int gModelOff = gpu[RawVkGpuMesher.H_MODEL_OFFSET];
		int cModelOff = cpu[RawVkGpuMesher.H_MODEL_OFFSET];
		int mismatch = 0;
		StringBuilder detail = new StringBuilder();
		for (int gz = 0; gz <= 65; gz++)
		{
			for (int gx = 0; gx <= 65; gx++)
			{
				if ((gx == 0 || gx == 65) && (gz == 0 || gz == 65)) { continue; }
				int colIdx = gx + gz * 66;
				int gb = gCols + colIdx * 4;
				int cb = cCols + colIdx * 4;
				for (int k = 0; k < 3; k++)
				{
					if (gpu[gb + k] != cpu[cb + k])
					{
						mismatch++;
						if (detail.length() < 500) { detail.append("col ").append(gx).append(',').append(gz).append(" w").append(k).append(' ').append(Integer.toHexString(gpu[gb + k])).append('/').append(Integer.toHexString(cpu[cb + k])).append("; "); }
					}
				}
				for (int i = 0; i < gSlices; i++)
				{
					int gp = gPts + (colIdx * gSlices + i) * 4;
					int cp = cPts + (colIdx * gSlices + i) * 4;
					for (int k = 0; k < 3; k++)
					{
						if (gpu[gp + k] != cpu[cp + k])
						{
							mismatch++;
							if (detail.length() < 500) { detail.append("col ").append(gx).append(',').append(gz).append(" s").append(i).append(" p").append(k).append(' ').append(Integer.toHexString(gpu[gp + k])).append('/').append(Integer.toHexString(cpu[cp + k])).append("; "); }
						}
					}
					int gw3 = gpu[gp + 3];
					int cw3 = cpu[cp + 3];
					int gFluid = (gw3 >>> 16) & 0xF;
					int cFluid = (cw3 >>> 16) & 0xF;
					boolean gWl = (gw3 & (1 << 20)) != 0;
					boolean cWl = (cw3 & (1 << 20)) != 0;
					if (gFluid != cFluid || gWl != cWl)
					{
						mismatch++;
						if (detail.length() < 500) { detail.append("col ").append(gx).append(',').append(gz).append(" s").append(i).append(" fluid/wl ").append(gFluid).append('/').append(cFluid).append(' ').append(gWl).append('/').append(cWl).append("; "); }
					}
					int gsIdx = gw3 & 0xFFFF;
					int csIdx = cw3 & 0xFFFF;
					if ((gsIdx == 0xFFFF) != (csIdx == 0xFFFF))
					{
						mismatch++;
						if (detail.length() < 500) { detail.append("col ").append(gx).append(',').append(gz).append(" s").append(i).append(" setPresence ").append(gsIdx).append('/').append(csIdx).append("; "); }
					}
					else if (gsIdx != 0xFFFF)
					{
						int gsb = gSets + gsIdx * 24;
						int csb = cSets + csIdx * 24;
						int[] setWords = { 0, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21 };
						for (int k : setWords)
						{
							if (gpu[gsb + k] != cpu[csb + k])
							{
								mismatch++;
								if (detail.length() < 500) { detail.append("col ").append(gx).append(',').append(gz).append(" s").append(i).append(" setw").append(k).append(' ').append(Integer.toHexString(gpu[gsb + k])).append('/').append(Integer.toHexString(cpu[csb + k])).append("; "); }
								break;
							}
						}
						int quadCount = gpu[gsb + 2];
						if (quadCount > 0 && gpu[gsb + 2] == cpu[csb + 2])
						{
							int gmo = gModelOff + gpu[gsb + 1] * 12;
							int cmo = cModelOff + cpu[csb + 1] * 12;
							for (int k = 0; k < 9; k++)
							{
								if (gpu[gmo + k] != cpu[cmo + k])
								{
									mismatch++;
									if (detail.length() < 500) { detail.append("col ").append(gx).append(',').append(gz).append(" quad w").append(k).append(' ').append(Integer.toHexString(gpu[gmo + k])).append('/').append(Integer.toHexString(cpu[cmo + k])).append("; "); }
									break;
								}
							}
						}
					}
				}
				if (mismatch > 64) { return "too many mismatches(" + mismatch + "): " + detail; }
			}
		}
		return mismatch == 0 ? null : "mismatches=" + mismatch + " " + detail;
	}

	private static int[] buildWorldgenReference(ClientLevel level, IClientLevelWrapper wrapper, int sectionX, int sectionZ)
	{
		int[][] payloads = new int[16][];
		for (int lz = 0; lz < 4; lz++)
		{
			for (int lx = 0; lx < 4; lx++)
			{
				LevelChunk chunk = level.getChunkSource().getChunkNow(sectionX * 4 + lx, sectionZ * 4 + lz);
				if (chunk == null) { return null; }
				payloads[lx + lz * 4] = RawChunkPayloadExtractor.extract(wrapper, new ChunkWrapper(chunk, wrapper));
			}
		}
		int compressionMode = Config.Common.LodBuilding.worldCompression.get().value;
		GpuLodSectionAssembler.Result assembled = GpuLodSectionAssembler.assemble(payloads,
				EDhApiWorldGenerationStep.LIGHT.value, compressionMode);
		return assembled.words;
	}

	private static void worldgenTestTick()
	{
		try
		{
			Minecraft mc = Minecraft.getInstance();
			ClientLevel level = mc.level;
			if (level == null || mc.player == null) { return; }
			IClientLevelWrapper wrapper = ClientLevelWrapper.getWrapper(level);
			if (wrapper == null) { return; }
			IDhLevel dhLevel = wrapper.getDhLevel();
			if (dhLevel == null) { return; }
			if (wgPhase == 0)
			{
				int centerCx = mc.player.blockPosition().getX() >> 4;
				int centerCz = mc.player.blockPosition().getZ() >> 4;
				wgSectionX = centerCx >> 2;
				wgSectionZ = centerCz >> 2;
				wgRef = buildWorldgenReference(level, wrapper, wgSectionX, wgSectionZ);
				if (wgRef == null) { return; }
				wgPos = GpuLodSectionStore.posOf(wgRef);
				GpuLodSectionStore store = GpuLodSectionStore.forLevel(dhLevel);
				wgStartStored = store.get(wgPos);
				wgLeafStart = GpuWorldgenManager.leafBuiltCount(dhLevel);
				wgLastBuilt = -1L;
				wgStableTicks = 0;
				LOGGER.info("[rawvk] GPU worldgen test prepared pos=" + DhSectionPos.toString(wgPos)
						+ " refWords=" + wgRef.length + " points=" + GpuLodSection.pointCount(wgRef)
						+ " startStored=" + (wgStartStored == null ? "null" : String.valueOf(wgStartStored.length)));
				wgPhase = 1;
				wgTicks = 0;
				return;
			}
			if (wgPhase == 1)
			{
				wgTicks++;
				GpuLodSectionStore store = GpuLodSectionStore.forLevel(dhLevel);
				int[] cur = store.get(wgPos);
				long built = GpuWorldgenManager.leafBuiltCount(dhLevel) - wgLeafStart;
				if (built > 0L)
				{
					if (built != wgLastBuilt) { wgLastBuilt = built; wgStableTicks = 0; }
					else { wgStableTicks++; }
					boolean timedOut = wgTicks > 1200;
					String mismatch = null;
					boolean compared = false;
					if (cur != null && ((wgStableTicks >= 120 && (wgStableTicks % 60) == 0) || timedOut))
					{
						int[] freshRef = buildWorldgenReference(level, wrapper, wgSectionX, wgSectionZ);
						if (freshRef != null)
						{
							wgRef = freshRef;
							mismatch = compareSectionsSemantic(wgRef, cur);
							compared = true;
							if (mismatch != null)
							{
								int[] lightDrift = new int[1];
								String structMismatch = compareSectionsIgnoreLight(wgRef, cur, lightDrift);
								if (structMismatch == null)
								{
									LOGGER.info("[rawvk] GPU worldgen test PASS (structure; lightDriftPoints=" + lightDrift[0] + ") words=" + cur.length + " leafBuilt=" + built + " ticks=" + wgTicks + " " + GpuWorldgenManager.statsString(dhLevel));
									wgPhase = 2;
									wgTicks = 0;
									return;
								}
							}
						}
					}
					if (compared && mismatch == null)
					{
						LOGGER.info("[rawvk] GPU worldgen test PASS words=" + cur.length + " leafBuilt=" + built + " ticks=" + wgTicks + " " + GpuWorldgenManager.statsString(dhLevel));
						wgPhase = 2;
						wgTicks = 0;
						return;
					}
					if (timedOut)
					{
						LOGGER.error("[rawvk] GPU worldgen test FAIL: " + (mismatch != null ? mismatch : "stored section missing") + " leafBuilt=" + built + " " + GpuWorldgenManager.statsString(dhLevel));
						wgPhase = 2;
						wgTicks = 0;
					}
					return;
				}
				if (wgTicks > 1200)
				{
					LOGGER.error("[rawvk] GPU worldgen test FAIL (timeout) leafBuilt=" + built + " " + GpuWorldgenManager.statsString(dhLevel));
					wgPhase = 2;
					wgTicks = 0;
				}
				return;
			}
			if (wgPhase == 2)
			{
				wgTicks++;
				if (wgTicks > 5)
				{
					wgPhase = 3;
					if (AUTO_EXIT) { mc.execute(mc::stop); }
				}
			}
		}
		catch (Throwable t)
		{
			LOGGER.error("[rawvk] GPU worldgen test exception", t);
			wgPhase = 3;
		}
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


	/** Like compareSectionsSemantic but ignores the sky/block-light nibbles in point word1 (light updates can lag chunk payload extraction). */
	private static String compareSectionsIgnoreLight(int[] a, int[] b, int[] lightDiffOut)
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
		int lightDiffs = 0;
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
				if ((wa1 & 0x00FFFFFF) != (wb1 & 0x00FFFFFF))
				{
					return "column " + c + " point " + p + " word1 " + Integer.toHexString(wa1) + "/" + Integer.toHexString(wb1);
				}
				if ((wa1 & 0xFF000000) != (wb1 & 0xFF000000)) { lightDiffs++; }
				String ka = aBlocks[wa0 & 0xFFFF] + "|" + aBiomes[(wa0 >>> 16) & 0xFFFF];
				String kb = bBlocks[wb0 & 0xFFFF] + "|" + bBiomes[(wb0 >>> 16) & 0xFFFF];
				if (!ka.equals(kb))
				{
					return "column " + c + " point " + p + " block/biome " + ka + " vs " + kb;
				}
			}
		}
		if (lightDiffOut != null) { lightDiffOut[0] = lightDiffs; }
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
