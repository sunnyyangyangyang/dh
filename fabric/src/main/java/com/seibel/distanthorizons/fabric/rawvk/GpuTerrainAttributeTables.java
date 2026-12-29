package com.seibel.distanthorizons.fabric.rawvk;

import com.seibel.distanthorizons.api.interfaces.render.renderDef.AbstractDhApiRenderDefinition;
import com.seibel.distanthorizons.core.dataObjects.render.textures.BlockRenderRegistry;
import com.seibel.distanthorizons.core.dependencyInjection.SingletonInjector;
import com.seibel.distanthorizons.core.wrapperInterfaces.IWrapperFactory;
import com.seibel.distanthorizons.core.wrapperInterfaces.block.IBlockStateWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IBiomeWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IClientLevelWrapper;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;

/** CPU-built global block/biome attribute tables for the GPU terrain transform path. */
public final class GpuTerrainAttributeTables
{
	public static final int F_AIR = 1;
	public static final int F_SOLID = 2;
	public static final int F_LIQUID = 4;
	public static final int F_OPAQUE = 8;
	public static final int F_WATERLOGGED = 16;
	public static final int F_ICE = 32;
	public static final int F_IGNORED = 64;
	public static final int F_CAVE_IGNORED = 128;
	public static final int F_SNOW = 256;
	public static final int F_WATER_SURFACE = 512;
	public static final int F_WATER_SUBSURFACE = 1024;

	private static HashSet<IBlockStateWrapper> snowLayerBlockStates = null;

	public static final class BlockAttributes
	{
		public final String key;
		public final int flags;
		public final int opacity;
		public final int materialId;
		public final int fluidAmount;
		public final boolean usesModel;
		public final boolean apiColorOverride;
		public final boolean needsPostTint;
		public final short setId;
		public final int blockId;

		BlockAttributes(String key, int flags, int opacity, int materialId, int fluidAmount,
				boolean usesModel, boolean apiColorOverride, boolean needsPostTint, short setId, int blockId)
		{
			this.key = key;
			this.flags = flags;
			this.opacity = opacity;
			this.materialId = materialId;
			this.fluidAmount = fluidAmount;
			this.usesModel = usesModel;
			this.apiColorOverride = apiColorOverride;
			this.needsPostTint = needsPostTint;
			this.setId = setId;
			this.blockId = blockId;
		}
	}

	private final BlockAttributes[] blocks;
	private final HashMap<String, Integer> blockIndexByKey;
	private final IBlockStateWrapper[] blockWrappers;
	private final IBiomeWrapper[] biomeWrappers;
	private final String[] biomeKeys;
	private final IClientLevelWrapper levelWrapper;
	private final AbstractDhApiRenderDefinition renderDefinition;

	public GpuTerrainAttributeTables(IClientLevelWrapper levelWrapper, AbstractDhApiRenderDefinition renderDefinition,
			String[] blockKeys, String[] biomeKeys) throws IOException
	{
		this.levelWrapper = levelWrapper;
		this.renderDefinition = renderDefinition;
		IWrapperFactory factory = SingletonInjector.INSTANCE.get(IWrapperFactory.class);
		HashSet<IBlockStateWrapper> snow = getOrCreateSnowLayerBlockStates(levelWrapper, factory);
		var blockStatesToIgnore = factory.getRendererIgnoredBlocks(levelWrapper);
		var caveBlockStatesToIgnore = factory.getRendererIgnoredCaveBlocks(levelWrapper);
		var waterSurface = factory.getWaterSurfaceReplacementBlocks(levelWrapper);
		var waterSubsurface = factory.getWaterSubsurfaceReplacementBlocks(levelWrapper);
		this.blocks = new BlockAttributes[blockKeys.length];
		this.blockWrappers = new IBlockStateWrapper[blockKeys.length];
		this.blockIndexByKey = new HashMap<>();
		for (int i = 0; i < blockKeys.length; i++)
		{
			IBlockStateWrapper block = factory.deserializeBlockStateWrapper(blockKeys[i], levelWrapper);
			int flags = 0;
			if (block.isAir()) { flags |= F_AIR; }
			if (block.isSolid()) { flags |= F_SOLID; }
			if (block.isLiquid()) { flags |= F_LIQUID; }
			if (block.getOpacity() >= 16) { flags |= F_OPAQUE; }
			if (block.isWaterlogged()) { flags |= F_WATERLOGGED; }
			if (block.isIceBlock()) { flags |= F_ICE; }
			if (blockStatesToIgnore != null && blockStatesToIgnore.contains(block)) { flags |= F_IGNORED; }
			if (caveBlockStatesToIgnore != null && caveBlockStatesToIgnore.contains(block)) { flags |= F_CAVE_IGNORED; }
			if (snow.contains(block)) { flags |= F_SNOW; }
			if (waterSurface != null && waterSurface.contains(block)) { flags |= F_WATER_SURFACE; }
			if (waterSubsurface != null && waterSubsurface.contains(block)) { flags |= F_WATER_SUBSURFACE; }
			boolean air = block.isAir();
			short setId = air ? BlockRenderRegistry.FLAT_SET_ID : BlockRenderRegistry.INSTANCE.getOrRegisterBlockStateSetId(block, levelWrapper);
			boolean usesModel = !air && BlockRenderRegistry.usesModel(block);
			boolean apiOverride = !air && block.allowApiColorOverride();
			boolean needsPostTint = !air && levelWrapper.getBlockNeedsPostTinting(block);
			int blockId = air ? 0 : renderDefinition.getBlockId(block);
			this.blocks[i] = new BlockAttributes(blockKeys[i], flags, block.getOpacity(), block.getMaterialId(),
					block.getFluidAmount(), usesModel, apiOverride, needsPostTint, setId, blockId);
			this.blockWrappers[i] = block;
			this.blockIndexByKey.put(blockKeys[i], i);
		}
		this.biomeKeys = biomeKeys.clone();
		this.biomeWrappers = new IBiomeWrapper[biomeKeys.length];
		for (int i = 0; i < biomeKeys.length; i++)
		{
			this.biomeWrappers[i] = factory.deserializeBiomeWrapper(biomeKeys[i], levelWrapper);
		}
	}

	private static HashSet<IBlockStateWrapper> getOrCreateSnowLayerBlockStates(IClientLevelWrapper levelWrapper, IWrapperFactory factory)
	{
		HashSet<IBlockStateWrapper> set = snowLayerBlockStates;
		if (set != null) return set;
		synchronized (GpuTerrainAttributeTables.class)
		{
			if (snowLayerBlockStates == null)
			{
				HashSet<IBlockStateWrapper> built = new HashSet<>();
				String[] blockNames = { "minecraft:snow", "minecraft:snow_layer" };
				for (String blockName : blockNames)
				{
					for (int layers = 1; layers <= 3; layers++)
					{
						IBlockStateWrapper wrapper = factory.deserializeBlockStateWrapperOrGetDefault(
								blockName + "_STATE_{layers:" + layers + "}", levelWrapper);
						if (wrapper.getSerialString().contains("layers")) built.add(wrapper);
					}
				}
				snowLayerBlockStates = built;
			}
			return snowLayerBlockStates;
		}
	}

	public int blockCount() { return this.blocks.length; }
	public BlockAttributes block(int index) { return this.blocks[index]; }
	public Integer blockIndex(String key) { return this.blockIndexByKey.get(key); }
	public int biomeCount() { return this.biomeKeys.length; }
	public String biomeKey(int index) { return this.biomeKeys[index]; }
	public IBiomeWrapper biomeWrapper(int index) { return this.biomeWrappers[index]; }
	public IBlockStateWrapper blockWrapper(int index) { return this.blockWrappers[index]; }
	public IClientLevelWrapper levelWrapper() { return this.levelWrapper; }
	public AbstractDhApiRenderDefinition renderDefinition() { return this.renderDefinition; }
}
