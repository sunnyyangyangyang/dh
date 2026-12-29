package com.seibel.distanthorizons.fabric.rawvk;

import com.seibel.distanthorizons.core.dataObjects.render.textures.BlockRenderRegistry;
import com.seibel.distanthorizons.core.dataObjects.render.textures.BlockRenderSet;
import com.seibel.distanthorizons.core.dataObjects.render.textures.DhBlockModelQuad;
import com.seibel.distanthorizons.core.dataObjects.render.textures.DhModelQuadTable;
import com.seibel.distanthorizons.core.dataObjects.render.textures.SideShape;
import com.seibel.distanthorizons.core.enums.EDhDirection;
import com.seibel.distanthorizons.core.wrapperInterfaces.block.IBlockStateWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IClientLevelWrapper;
import java.util.ArrayList;
import java.util.IdentityHashMap;

/**
 * Precomputed GPU library for Stage 4b-3 job packing. Serializes every render set
 * reachable from the section attribute table (plus water) into the exact 24-word
 * set layout and 12-word model quad layout that RawVkGpuMesher writes into jobs,
 * plus a 65536-entry raw-setId -> library entry lookup table.
 */
public final class GpuMeshSetLibrary
{
	public static final int HEADER_WORDS = 8;
	public static final int SET_WORDS = RawVkGpuMesher.SET_WORDS;
	public static final int MODEL_WORDS = RawVkGpuMesher.MODEL_WORDS;
	public static final int SET_ID_MAP_WORDS = 65536;
	public static final int H_ENTRY_COUNT = 0;
	public static final int H_SET_OFFSET = 1;
	public static final int H_MODEL_OFFSET = 2;
	public static final int H_MODEL_COUNT = 3;
	public static final int H_SET_ID_MAP_OFFSET = 4;
	public static final int H_WATER_ENTRY = 5;

	public final int[] words;
	public final int entryCount;
	public final int modelQuadCount;
	public final int waterEntry;
	public final int[] setIdMap;

	public GpuMeshSetLibrary(GpuTerrainAttributeTables table, IClientLevelWrapper level)
	{
		BlockRenderRegistry registry = BlockRenderRegistry.INSTANCE;
		int[] candidateSetIds = collectCandidateSetIds(table);
		IdentityHashMap<BlockRenderSet, Integer> entryBySet = new IdentityHashMap<>();
		ArrayList<BlockRenderSet> sets = new ArrayList<>();
		int[] setToEntry = new int[SET_ID_MAP_WORDS];
		java.util.Arrays.fill(setToEntry, -1);
		int waterSetId = -1;
		if (table.water != null)
		{
			waterSetId = table.water.setId & 0xFFFF;
		}
		for (int sid : candidateSetIds)
		{
			BlockRenderSet set = registry.getRenderSet(sid);
			if (set == null) { continue; }
			Integer existing = entryBySet.get(set);
			if (existing == null)
			{
				existing = sets.size();
				sets.add(set);
				entryBySet.put(set, existing);
			}
			setToEntry[sid & 0xFFFF] = existing;
		}
		this.entryCount = sets.size();
		int[] meta = new int[this.entryCount * SET_WORDS];
		int[] models = new int[0];
		int modelCursor = 0;
		for (int ei = 0; ei < this.entryCount; ei++)
		{
			BlockRenderSet set = sets.get(ei);
			int base = ei * SET_WORDS;
			IBlockStateWrapper blockState = set.blockState;
			int flags = (blockState != null && blockState.isWaterlogged() ? 1 : 0)
					| (set.isFlatNearSide ? 2 : 0);
			for (EDhDirection dir : EDhDirection.ALL)
			{
				if (blockState != null && blockState.isFaceFull(dir)) { flags |= 1 << (3 + dir.faceIndex); }
			}
			int tileCount = Math.min(set.faceTileIds.length, 10);
			flags |= (tileCount & 0x1F) << 9;
			meta[base] = flags;
			meta[base + 1] = modelCursor;
			meta[base + 2] = set.modelQuads.length;
			if (blockState != null)
			{
				meta[base + 3] = Float.floatToRawIntBits(blockState.getMaxHorizontalModelOffset());
				meta[base + 4] = Float.floatToRawIntBits(blockState.getMaxVerticalModelOffset());
			}
			for (int f = 0; f < 6; f++) { meta[base + 5 + f] = set.faceColors[f]; }
			for (int t = 0; t < 10; t += 2)
			{
				int t0 = t < tileCount ? set.faceTileIds[t] & 0xFFFF : 0;
				int t1 = (t + 1) < tileCount ? set.faceTileIds[t + 1] & 0xFFFF : 0;
				meta[base + 11 + t / 2] = t0 | (t1 << 16);
			}
			for (EDhDirection sideDir : EDhDirection.ALL)
			{
				SideShape shape = set.getSideShape(sideDir);
				int code = -1;
				if (shape != null)
				{
					DhBlockModelQuad piece = shape.uncoveredFacePiece;
					code = (piece == null) ? 0 : DhModelQuadTable.INSTANCE.getOrAddIndex(piece) + 1;
				}
				meta[base + 16 + sideDir.faceIndex] = code;
			}
			int nextModels = models.length + set.modelQuads.length * MODEL_WORDS;
			int[] grown = new int[nextModels];
			System.arraycopy(models, 0, grown, 0, models.length);
			models = grown;
			for (int q = 0; q < set.modelQuads.length; q++)
			{
				DhBlockModelQuad quad = set.modelQuads[q];
				int mo = modelCursor * MODEL_WORDS + q * MODEL_WORDS;
				for (int c = 0; c < 4; c++)
				{
					int px = quad.cornerPositions[c * 3];
					int py = quad.cornerPositions[c * 3 + 1];
					int pz = quad.cornerPositions[c * 3 + 2];
					models[mo + c] = (px & 0x1FF) | ((py & 0x1FF) << 9) | ((pz & 0x1FF) << 18);
				}
				int u0 = quad.cornerUvBytes[0] & 0xFF, v0 = quad.cornerUvBytes[1] & 0xFF;
				int u1 = quad.cornerUvBytes[2] & 0xFF, v1 = quad.cornerUvBytes[3] & 0xFF;
				int u2 = quad.cornerUvBytes[4] & 0xFF, v2 = quad.cornerUvBytes[5] & 0xFF;
				int u3 = quad.cornerUvBytes[6] & 0xFF, v3 = quad.cornerUvBytes[7] & 0xFF;
				models[mo + 4] = u0 | (v0 << 8) | (u1 << 16) | (v1 << 24);
				models[mo + 5] = u2 | (v2 << 8) | (u3 << 16) | (v3 << 24);
				int qflags = (quad.cullDirection == null ? 7 : quad.cullDirection.faceIndex)
						| (quad.shadeDirection.faceIndex << 3)
						| (quad.ambientOcclusion ? 1 << 6 : 0)
						| (quad.tinted ? 1 << 7 : 0)
						| (quad.texture.hasClearPixels() ? 1 << 8 : 0);
				models[mo + 6] = qflags;
				int tileId = set.modelQuadTileIds[q] & 0xFFFF;
				models[mo + 7] = (quad.packedNormal & 0xFFFF) | (tileId << 16);
				models[mo + 8] = set.modelQuadColors[q];
				models[mo + 9] = DhModelQuadTable.INSTANCE.getOrAddIndex(quad);
			}
			modelCursor += set.modelQuads.length;
		}
		this.modelQuadCount = modelCursor;
		this.waterEntry = (waterSetId >= 0) ? setToEntry[waterSetId & 0xFFFF] : -1;
		int setOffset = HEADER_WORDS;
		int modelOffset = setOffset + this.entryCount * SET_WORDS;
		int mapOffset = modelOffset + this.modelQuadCount * MODEL_WORDS;
		this.words = new int[mapOffset + SET_ID_MAP_WORDS];
		this.words[H_ENTRY_COUNT] = this.entryCount;
		this.words[H_SET_OFFSET] = setOffset;
		this.words[H_MODEL_OFFSET] = modelOffset;
		this.words[H_MODEL_COUNT] = this.modelQuadCount;
		this.words[H_SET_ID_MAP_OFFSET] = mapOffset;
		this.words[H_WATER_ENTRY] = this.waterEntry;
		System.arraycopy(meta, 0, this.words, setOffset, meta.length);
		System.arraycopy(models, 0, this.words, modelOffset, models.length);
		for (int i = 0; i < SET_ID_MAP_WORDS; i++) { this.words[mapOffset + i] = setToEntry[i]; }
		this.setIdMap = setToEntry;
	}

	private static int[] collectCandidateSetIds(GpuTerrainAttributeTables table)
	{
		int[] ids = new int[table.blockCount() + 1];
		int n = 0;
		for (int i = 0; i < table.blockCount(); i++) { ids[n++] = table.block(i).setId & 0xFFFF; }
		if (table.water != null) { ids[n++] = table.water.setId & 0xFFFF; }
		int[] unique = new int[n];
		int un = 0;
		for (int i = 0; i < n; i++)
		{
			boolean seen = false;
			for (int j = 0; j < un; j++) { if (unique[j] == ids[i]) { seen = true; break; } }
			if (!seen) { unique[un++] = ids[i]; }
		}
		return java.util.Arrays.copyOf(unique, un);
	}
}
