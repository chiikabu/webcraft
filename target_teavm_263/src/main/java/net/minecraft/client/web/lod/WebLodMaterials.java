package net.minecraft.client.web.lod;

import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

/**
 * Compact 1-byte surface material palette shared between real chunk captures ({@link WebLodEngine}),
 * off-thread procedural distant-terrain sampling ({@code WebWorkerLodSampler}), offline region
 * storage ({@link WebLodStorage}), and the hybrid real-texture Atlas / pixel-grain LOD mesher
 * ({@link WebLodMesher}).
 *
 * <p>All sprite mappings target 100% opaque textures on {@code RenderPipelines.SOLID_TERRAIN}
 * (zero alpha-hole artifacts) and animated {@code block/water_still} on
 * {@code RenderPipelines.TRANSLUCENT_TERRAIN}, automatically tracking active resource packs.
 */
public final class WebLodMaterials {
	public static final byte MAT_NONE = 0;

	// Core Overworld terrain
	public static final byte MAT_GRASS = 1;
	public static final byte MAT_DIRT = 2;
	public static final byte MAT_COARSE_DIRT = 3;
	public static final byte MAT_PODZOL = 4;
	public static final byte MAT_MYCELIUM = 5;
	public static final byte MAT_SAND = 6;
	public static final byte MAT_RED_SAND = 7;
	public static final byte MAT_SANDSTONE = 8;
	public static final byte MAT_RED_SANDSTONE = 9;
	public static final byte MAT_STONE = 10;
	public static final byte MAT_DEEPSLATE = 11;
	public static final byte MAT_GRAVEL = 12;
	public static final byte MAT_CLAY = 13;
	public static final byte MAT_SNOW = 14;
	public static final byte MAT_ICE = 15;
	public static final byte MAT_MUD = 16;
	public static final byte MAT_SOUL_SAND = 17;
	public static final byte MAT_MOSS = 18;
	public static final byte MAT_DIRT_PATH = 19;
	public static final byte MAT_FARMLAND = 20;

	// Badlands terracotta palette
	public static final byte MAT_TERRACOTTA = 21;
	public static final byte MAT_ORANGE_TERRACOTTA = 22;
	public static final byte MAT_YELLOW_TERRACOTTA = 23;
	public static final byte MAT_BROWN_TERRACOTTA = 24;
	public static final byte MAT_RED_TERRACOTTA = 25;
	public static final byte MAT_LIGHT_GRAY_TERRACOTTA = 26;
	public static final byte MAT_WHITE_TERRACOTTA = 27;

	// Forest canopy-covered ground (rendered with opaque biome-tinted grass_block_top to avoid alpha holes)
	public static final byte MAT_OAK_LEAVES = 28;
	public static final byte MAT_SPRUCE_LEAVES = 29;
	public static final byte MAT_BIRCH_LEAVES = 30;
	public static final byte MAT_JUNGLE_LEAVES = 31;
	public static final byte MAT_ACACIA_LEAVES = 32;
	public static final byte MAT_DARK_OAK_LEAVES = 33;
	public static final byte MAT_CHERRY_LEAVES = 34;
	public static final byte MAT_PALE_OAK_LEAVES = 35;
	public static final byte MAT_MANGROVE_LEAVES = 36;

	// Dimensions & geological stone
	public static final byte MAT_END_STONE = 37;
	public static final byte MAT_NETHERRACK = 38;
	public static final byte MAT_BLACKSTONE = 39;
	public static final byte MAT_BASALT = 40;
	public static final byte MAT_CRIMSON_NYLIUM = 41;
	public static final byte MAT_WARPED_NYLIUM = 42;
	public static final byte MAT_LAVA = 43;
	public static final byte MAT_TUFF = 44;
	public static final byte MAT_CALCITE = 45;
	public static final byte MAT_PRISMARINE = 46;

	// Architectural & player-built surfaces
	public static final byte MAT_COBBLESTONE = 47;
	public static final byte MAT_STONE_BRICKS = 48;
	public static final byte MAT_OAK_PLANKS = 49;
	public static final byte MAT_BRICKS = 50;
	public static final byte MAT_OAK_LOG = 51;
	public static final byte MAT_TINTED_WOOL = 52;
	public static final byte MAT_TINTED_CONCRETE = 53;
	public static final byte MAT_SCULK = 54;
	public static final byte MAT_OBSIDIAN = 55;
	public static final byte MAT_RED_MUSHROOM = 56;
	public static final byte MAT_BROWN_MUSHROOM = 57;
	public static final byte MAT_SNOWY_GRASS = 58;
	public static final byte MAT_SNOWY_LEAVES = 59;
	public static final byte MAT_BLUE_ICE = 60;
	public static final byte MAT_SPRUCE_LOG = 61;
	public static final byte MAT_BIRCH_LOG = 62;
	public static final byte MAT_SNOWY_STONE = 63;

	public static final int MATERIAL_COUNT = 64;

	// Inverse luminance scaling factors to recover exact raw vanilla biome tint for grayscale atlas sprites:
	// grass_block_top average luma = 220/256 -> inverse = 298/256
	// water_still average luma     = 212/256 -> inverse = 309/256
	// PixelGrain average luma      = 227/256 -> inverse = 288/256 (prevents double-darkening Grain water/solid quads)
	private static final int GRASS_UNSCALE_256 = 298;
	private static final int WATER_UNSCALE_256 = 309;
	private static final int GRAIN_WATER_UNSCALE_256 = 288;
	private static final int GRAIN_SOLID_UNSCALE_256 = 288;

	private static final String[] TOP_SPRITE_NAMES = new String[MATERIAL_COUNT];
	private static final String[] CLIFF_TOP_SPRITE_NAMES = new String[MATERIAL_COUNT];
	private static final String[] CLIFF_DEEP_SPRITE_NAMES = new String[MATERIAL_COUNT];

	static final Identifier WATER_STILL_SPRITE_ID = Identifier.withDefaultNamespace("block/water_still");
	private static final Identifier BLOCKS_ATLAS_TEXTURE_ID = Identifier.withDefaultNamespace("textures/atlas/blocks.png");

	static {
		// Default fallback: white_concrete tinted by solidRgb
		for (int i = 0; i < MATERIAL_COUNT; i++) {
			TOP_SPRITE_NAMES[i] = "block/white_concrete";
			CLIFF_TOP_SPRITE_NAMES[i] = "block/white_concrete";
			CLIFF_DEEP_SPRITE_NAMES[i] = "block/stone";
		}

		reg(MAT_NONE, "block/white_wool", "block/white_wool", "block/stone");
		reg(MAT_GRASS, "block/grass_block_top", "block/dirt", "block/stone");
		reg(MAT_DIRT, "block/dirt", "block/dirt", "block/stone");
		reg(MAT_COARSE_DIRT, "block/coarse_dirt", "block/coarse_dirt", "block/stone");
		reg(MAT_PODZOL, "block/podzol_top", "block/dirt", "block/stone");
		reg(MAT_MYCELIUM, "block/mycelium_top", "block/dirt", "block/stone");
		reg(MAT_SAND, "block/sand", "block/sand", "block/sandstone");
		reg(MAT_RED_SAND, "block/red_sand", "block/red_sand", "block/red_sandstone");
		reg(MAT_SANDSTONE, "block/sandstone_top", "block/sandstone", "block/sandstone");
		reg(MAT_RED_SANDSTONE, "block/red_sandstone_top", "block/red_sandstone", "block/red_sandstone");
		reg(MAT_STONE, "block/stone", "block/stone", "block/stone");
		reg(MAT_DEEPSLATE, "block/deepslate", "block/deepslate", "block/deepslate");
		reg(MAT_GRAVEL, "block/gravel", "block/gravel", "block/stone");
		reg(MAT_CLAY, "block/clay", "block/clay", "block/clay");
		reg(MAT_SNOW, "block/snow", "block/snow", "block/snow");
		reg(MAT_ICE, "block/packed_ice", "block/packed_ice", "block/packed_ice");
		reg(MAT_MUD, "block/mud", "block/mud", "block/mud");
		reg(MAT_SOUL_SAND, "block/soul_sand", "block/soul_sand", "block/soul_sand");
		reg(MAT_MOSS, "block/moss_block", "block/moss_block", "block/stone");
		reg(MAT_DIRT_PATH, "block/dirt_path_top", "block/dirt", "block/stone");
		reg(MAT_FARMLAND, "block/farmland", "block/dirt", "block/stone");

		reg(MAT_TERRACOTTA, "block/terracotta", "block/terracotta", "block/terracotta");
		reg(MAT_ORANGE_TERRACOTTA, "block/orange_terracotta", "block/orange_terracotta", "block/terracotta");
		reg(MAT_YELLOW_TERRACOTTA, "block/yellow_terracotta", "block/yellow_terracotta", "block/terracotta");
		reg(MAT_BROWN_TERRACOTTA, "block/brown_terracotta", "block/brown_terracotta", "block/terracotta");
		reg(MAT_RED_TERRACOTTA, "block/red_terracotta", "block/red_terracotta", "block/terracotta");
		reg(MAT_LIGHT_GRAY_TERRACOTTA, "block/light_gray_terracotta", "block/light_gray_terracotta", "block/terracotta");
		reg(MAT_WHITE_TERRACOTTA, "block/white_terracotta", "block/white_terracotta", "block/terracotta");

		// 3D tree canopies use opaque biome-tinted grass_block_top on all faces (0 alpha holes, never dirt/stone sides)
		reg(MAT_OAK_LEAVES, "block/grass_block_top", "block/grass_block_top", "block/grass_block_top");
		reg(MAT_SPRUCE_LEAVES, "block/grass_block_top", "block/grass_block_top", "block/grass_block_top");
		reg(MAT_BIRCH_LEAVES, "block/grass_block_top", "block/grass_block_top", "block/grass_block_top");
		reg(MAT_JUNGLE_LEAVES, "block/grass_block_top", "block/grass_block_top", "block/grass_block_top");
		reg(MAT_ACACIA_LEAVES, "block/grass_block_top", "block/grass_block_top", "block/grass_block_top");
		reg(MAT_DARK_OAK_LEAVES, "block/grass_block_top", "block/grass_block_top", "block/grass_block_top");
		reg(MAT_CHERRY_LEAVES, "block/grass_block_top", "block/grass_block_top", "block/grass_block_top");
		reg(MAT_PALE_OAK_LEAVES, "block/grass_block_top", "block/grass_block_top", "block/grass_block_top");
		reg(MAT_MANGROVE_LEAVES, "block/grass_block_top", "block/grass_block_top", "block/grass_block_top");

		reg(MAT_END_STONE, "block/end_stone", "block/end_stone", "block/end_stone");
		reg(MAT_NETHERRACK, "block/netherrack", "block/netherrack", "block/netherrack");
		reg(MAT_BLACKSTONE, "block/blackstone", "block/blackstone", "block/blackstone");
		reg(MAT_BASALT, "block/basalt_top", "block/basalt_top", "block/basalt_top");
		reg(MAT_CRIMSON_NYLIUM, "block/crimson_nylium", "block/netherrack", "block/netherrack");
		reg(MAT_WARPED_NYLIUM, "block/warped_nylium", "block/netherrack", "block/netherrack");
		reg(MAT_LAVA, "block/lava_still", "block/lava_still", "block/lava_still");
		reg(MAT_TUFF, "block/tuff", "block/tuff", "block/tuff");
		reg(MAT_CALCITE, "block/calcite", "block/calcite", "block/calcite");
		reg(MAT_PRISMARINE, "block/prismarine", "block/prismarine", "block/prismarine");

		reg(MAT_COBBLESTONE, "block/cobblestone", "block/cobblestone", "block/cobblestone");
		reg(MAT_STONE_BRICKS, "block/stone_bricks", "block/stone_bricks", "block/stone_bricks");
		reg(MAT_OAK_PLANKS, "block/oak_planks", "block/oak_planks", "block/oak_planks");
		reg(MAT_BRICKS, "block/bricks", "block/bricks", "block/bricks");
		reg(MAT_OAK_LOG, "block/oak_log_top", "block/oak_log", "block/oak_log");
		reg(MAT_TINTED_WOOL, "block/white_wool", "block/white_wool", "block/white_wool");
		reg(MAT_TINTED_CONCRETE, "block/white_concrete", "block/white_concrete", "block/white_concrete");
		reg(MAT_SCULK, "block/sculk", "block/sculk", "block/sculk");
		reg(MAT_OBSIDIAN, "block/obsidian", "block/obsidian", "block/obsidian");
		reg(MAT_RED_MUSHROOM, "block/red_mushroom_block", "block/red_mushroom_block", "block/red_mushroom_block");
		reg(MAT_BROWN_MUSHROOM, "block/brown_mushroom_block", "block/brown_mushroom_block", "block/brown_mushroom_block");
		reg(MAT_SNOWY_GRASS, "block/snow", "block/grass_block_snow", "block/stone");
		reg(MAT_SNOWY_LEAVES, "block/snow", "block/grass_block_top", "block/grass_block_top");
		reg(MAT_BLUE_ICE, "block/blue_ice", "block/blue_ice", "block/blue_ice");
		reg(MAT_SPRUCE_LOG, "block/spruce_log_top", "block/spruce_log", "block/spruce_log");
		reg(MAT_BIRCH_LOG, "block/birch_log_top", "block/birch_log", "block/birch_log");
		reg(MAT_SNOWY_STONE, "block/snow", "block/stone", "block/stone");
	}

	private static void reg(final byte mat, final String top, final String cliffTop, final String cliffDeep) {
		int idx = mat & 0xFF;
		TOP_SPRITE_NAMES[idx] = top;
		CLIFF_TOP_SPRITE_NAMES[idx] = cliffTop;
		CLIFF_DEEP_SPRITE_NAMES[idx] = cliffDeep;
	}

	private WebLodMaterials() {
	}

	public static int clampIndex(final byte mat) {
		int idx = mat & 0xFF;
		return idx < MATERIAL_COUNT ? idx : 0;
	}

	static String topSpritePath(final byte mat) {
		return TOP_SPRITE_NAMES[clampIndex(mat)];
	}

	static String cliffTopSpritePath(final byte mat) {
		return CLIFF_TOP_SPRITE_NAMES[clampIndex(mat)];
	}

	static String cliffDeepSpritePath(final byte mat) {
		return CLIFF_DEEP_SPRITE_NAMES[clampIndex(mat)];
	}

	/**
	 * Returns {@code true} if the material represents a 3D tree canopy leaf surface (including
	 * snow-topped conifer leaves) whose sides and undersides render foliage instead of dirt/stone.
	 */
	public static boolean isLeafMaterial(final byte mat) {
		return (mat >= MAT_OAK_LEAVES && mat <= MAT_MANGROVE_LEAVES) || mat == MAT_SNOWY_LEAVES;
	}

	/**
	 * Returns the matching trunk/stem bark material for a solid vertical column directly underneath
	 * an overhanging tree canopy or giant mushroom cap.
	 */
	public static byte trunkMatForLeaf(final byte mat) {
		if (mat == MAT_SPRUCE_LEAVES || mat == MAT_SNOWY_LEAVES || mat == MAT_DARK_OAK_LEAVES) {
			return MAT_SPRUCE_LOG;
		}
		if (mat == MAT_BIRCH_LEAVES || mat == MAT_PALE_OAK_LEAVES) {
			return MAT_BIRCH_LOG;
		}
		if (mat == MAT_RED_MUSHROOM || mat == MAT_BROWN_MUSHROOM) {
			return MAT_WHITE_TERRACOTTA;
		}
		if (mat >= MAT_OAK_LEAVES && mat <= MAT_MANGROVE_LEAVES) {
			return MAT_OAK_LOG;
		}
		return mat;
	}

	/**
	 * Returns {@code true} if the top atlas sprite is grayscale and expects live biome / canopy tint
	 * un-scaled from the stored far-ring RGB (preventing double-darkening against {@code grass_block_top}).
	 */
	public static boolean isGrassTintedTop(final byte mat) {
		return mat == MAT_GRASS || (mat >= MAT_OAK_LEAVES && mat <= MAT_MANGROVE_LEAVES);
	}

	/**
	 * Returns {@code true} if the material uses a neutral white texture ({@code white_wool} /
	 * {@code white_concrete}) tinted directly by {@code storedRgb}.
	 */
	public static boolean isDirectRgbTinted(final byte mat) {
		return mat == MAT_NONE || mat == MAT_TINTED_WOOL || mat == MAT_TINTED_CONCRETE;
	}

	/**
	 * Computes the exact vertex RGB24 tint for a near-ring {@code AtlasIds.BLOCKS} top quad.
	 *
	 * <ul>
	 *   <li>Untinted real textures ({@code sand}, {@code stone}, {@code snow}, {@code terracotta},
	 *       etc.) return {@code 0xFFFFFF} so textures match vanilla bit-for-bit with zero darkening.</li>
	 *   <li>Biome-tinted grass/canopy textures un-scale {@code storedRgb} by {@code 298/256} so
	 *       multiplying by grayscale {@code grass_block_top} reproduces the exact live biome tint.</li>
	 *   <li>Generic/dyed concrete &amp; wool pass {@code storedRgb} straight through.</li>
	 * </ul>
	 */
	public static int atlasTintFor(final byte mat, final int storedRgb) {
		if (isGrassTintedTop(mat)) {
			return scaleRgbClamp256(storedRgb, GRASS_UNSCALE_256);
		}
		if (isDirectRgbTinted(mat)) {
			return storedRgb & 0xFFFFFF;
		}
		return 0xFFFFFF;
	}

	/**
	 * Computes the vertex RGB24 tint for a near-ring {@code AtlasIds.BLOCKS} vertical cliff quad.
	 * Tree leaf canopies tint their grayscale foliage sides/undersides with live biome/canopy RGB,
	 * while soil/stone cliffs and {@link #MAT_NONE} deep cliffs use untinted {@code 0xFFFFFF}.
	 */
	public static int atlasCliffTintFor(final byte mat, final int storedRgb, final boolean deep) {
		if (isLeafMaterial(mat)) {
			return scaleRgbClamp256(storedRgb, GRASS_UNSCALE_256);
		}
		if (mat == MAT_NONE) {
			return deep ? 0xFFFFFF : (storedRgb & 0xFFFFFF);
		}
		if (isDirectRgbTinted(mat)) {
			return storedRgb & 0xFFFFFF;
		}
		return 0xFFFFFF;
	}

	/**
	 * Returns {@code true} for soil/grass/fallback surface materials whose steep cliffs
	 * ({@code drop >= 3} blocks) should expose bare {@code block/stone} all the way up rather than
	 * pasting brown {@code dirt} caps onto every step of a sheer rocky mountain wall.
	 */
	public static boolean usesStoneOnSteepCliff(final byte mat) {
		return mat == MAT_NONE
			|| mat == MAT_GRASS
			|| mat == MAT_SNOWY_GRASS
			|| mat == MAT_SNOWY_STONE
			|| mat == MAT_DIRT
			|| mat == MAT_COARSE_DIRT
			|| mat == MAT_PODZOL
			|| mat == MAT_MYCELIUM
			|| mat == MAT_MOSS
			|| mat == MAT_DIRT_PATH
			|| mat == MAT_FARMLAND;
	}

	/**
	 * Recovers the exact raw vanilla biome water tint for animated {@code block/water_still} quads.
	 */
	public static int atlasWaterTintFor(final int storedWaterRgb) {
		return scaleRgbClamp256(storedWaterRgb, WATER_UNSCALE_256);
	}

	/**
	 * Compensates for {@code WebLodRenderer}'s {@code 227/256} average pixel-grain luminance on
	 * mid/far greedy-merged water quads so Grain water matches vanilla/Atlas {@code water_still} RGB.
	 */
	public static int grainWaterTintFor(final int storedWaterRgb) {
		return scaleRgbClamp256(storedWaterRgb, GRAIN_WATER_UNSCALE_256);
	}

	/**
	 * Compensates for {@code WebLodRenderer}'s {@code 227/256} average pixel-grain luminance on
	 * mid/far greedy-merged solid terrain quads so Grain grass, foliage and rock match the
	 * vanilla/Atlas ring average brightness instead of darkening across the LOD boundary.
	 */
	public static int grainSolidTintFor(final int storedSolidRgb) {
		return scaleRgbClamp256(storedSolidRgb, GRAIN_SOLID_UNSCALE_256);
	}

	private static int scaleRgbClamp256(final int rgb, final int scale256) {
		int r = Math.min(255, (((rgb >> 16) & 0xFF) * scale256) >> 8);
		int g = Math.min(255, (((rgb >> 8) & 0xFF) * scale256) >> 8);
		int b = Math.min(255, ((rgb & 0xFF) * scale256) >> 8);
		return (r << 16) | (g << 8) | b;
	}

	/**
	 * Server-safe, zero-allocation {@link BlockState} to 1-byte material classifier shared by
	 * {@link WebLodEngine#captureChunk} and {@code WebWorkerLodSampler} flat worlds.
	 */
	public static byte classifyBlockState(final @Nullable BlockState state) {
		if (state == null || state.isAir()) {
			return MAT_NONE;
		}
		Block b = state.getBlock();
		// Fast identity checks for the most frequent natural surface blocks (95%+ of Overworld)
		if (b == Blocks.GRASS_BLOCK) return MAT_GRASS;
		if (b == Blocks.SAND || b == Blocks.SUSPICIOUS_SAND) return MAT_SAND;
		if (b == Blocks.RED_SAND) return MAT_RED_SAND;
		if (b == Blocks.STONE || b == Blocks.ANDESITE || b == Blocks.DIORITE || b == Blocks.GRANITE || b == Blocks.INFESTED_STONE) return MAT_STONE;
		if (b == Blocks.DIRT) return MAT_DIRT;
		if (b == Blocks.COARSE_DIRT) return MAT_COARSE_DIRT;
		if (b == Blocks.PODZOL) return MAT_PODZOL;
		if (b == Blocks.MYCELIUM) return MAT_MYCELIUM;
		if (b == Blocks.GRAVEL || b == Blocks.SUSPICIOUS_GRAVEL) return MAT_GRAVEL;
		if (b == Blocks.SNOW_BLOCK || b == Blocks.SNOW || b == Blocks.POWDER_SNOW) return MAT_SNOW;
		if (b == Blocks.SANDSTONE || b == Blocks.SMOOTH_SANDSTONE || b == Blocks.CUT_SANDSTONE || b == Blocks.CHISELED_SANDSTONE || b == Blocks.SANDSTONE_STAIRS) return MAT_SANDSTONE;
		if (b == Blocks.RED_SANDSTONE || b == Blocks.SMOOTH_RED_SANDSTONE || b == Blocks.CUT_RED_SANDSTONE || b == Blocks.CHISELED_RED_SANDSTONE) return MAT_RED_SANDSTONE;
		if (b == Blocks.DEEPSLATE) return MAT_DEEPSLATE;
		if (b == Blocks.CLAY) return MAT_CLAY;
		if (b == Blocks.BLUE_ICE) return MAT_BLUE_ICE;
		if (b == Blocks.ICE || b == Blocks.PACKED_ICE || b == Blocks.FROSTED_ICE) return MAT_ICE;
		if (b == Blocks.MUD || b == Blocks.PACKED_MUD || b == Blocks.MUDDY_MANGROVE_ROOTS) return MAT_MUD;
		if (b == Blocks.SOUL_SAND) return MAT_SOUL_SAND;
		if (b == Blocks.MOSS_BLOCK) return MAT_MOSS;
		if (b == Blocks.DIRT_PATH) return MAT_DIRT_PATH;
		if (b == Blocks.FARMLAND) return MAT_FARMLAND;

		// Badlands terracotta palette
		if (b == Blocks.TERRACOTTA) return MAT_TERRACOTTA;
		if (b == Blocks.DYED_TERRACOTTA.orange()) return MAT_ORANGE_TERRACOTTA;
		if (b == Blocks.DYED_TERRACOTTA.yellow()) return MAT_YELLOW_TERRACOTTA;
		if (b == Blocks.DYED_TERRACOTTA.brown()) return MAT_BROWN_TERRACOTTA;
		if (b == Blocks.DYED_TERRACOTTA.red()) return MAT_RED_TERRACOTTA;
		if (b == Blocks.DYED_TERRACOTTA.lightGray()) return MAT_LIGHT_GRAY_TERRACOTTA;
		if (b == Blocks.DYED_TERRACOTTA.white()) return MAT_WHITE_TERRACOTTA;

		// Dimensions & geological stone
		if (b == Blocks.END_STONE) return MAT_END_STONE;
		if (b == Blocks.NETHERRACK) return MAT_NETHERRACK;
		if (b == Blocks.BLACKSTONE || b == Blocks.POLISHED_BLACKSTONE || b == Blocks.POLISHED_BLACKSTONE_BRICKS) return MAT_BLACKSTONE;
		if (b == Blocks.BASALT || b == Blocks.POLISHED_BASALT) return MAT_BASALT;
		if (b == Blocks.CRIMSON_NYLIUM) return MAT_CRIMSON_NYLIUM;
		if (b == Blocks.WARPED_NYLIUM) return MAT_WARPED_NYLIUM;
		if (b == Blocks.TUFF || b == Blocks.POLISHED_TUFF) return MAT_TUFF;
		if (b == Blocks.CALCITE) return MAT_CALCITE;
		if (b == Blocks.PRISMARINE || b == Blocks.PRISMARINE_BRICKS || b == Blocks.DARK_PRISMARINE) return MAT_PRISMARINE;
		if (b == Blocks.SCULK) return MAT_SCULK;
		if (b == Blocks.OBSIDIAN) return MAT_OBSIDIAN;
		if (b == Blocks.CINNABAR || b == Blocks.POLISHED_CINNABAR || b == Blocks.CHISELED_CINNABAR) return MAT_RED_TERRACOTTA;
		if (b == Blocks.CINNABAR_BRICKS) return MAT_BRICKS;
		if (b == Blocks.RED_MUSHROOM_BLOCK) return MAT_RED_MUSHROOM;
		if (b == Blocks.BROWN_MUSHROOM_BLOCK) return MAT_BROWN_MUSHROOM;
		if (b == Blocks.MUSHROOM_STEM) return MAT_WHITE_TERRACOTTA;

		// Architectural & village surfaces
		if (b == Blocks.COBBLESTONE || b == Blocks.MOSSY_COBBLESTONE || b == Blocks.COBBLESTONE_STAIRS) return MAT_COBBLESTONE;
		if (b == Blocks.BRICKS || b == Blocks.NETHER_BRICKS || b == Blocks.MUD_BRICKS || b == Blocks.RESIN_BRICKS) return MAT_BRICKS;
		if (state.is(BlockTags.STONE_BRICKS)) return MAT_STONE_BRICKS;
		if (state.is(BlockTags.PLANKS)) return MAT_OAK_PLANKS;
		if (b == Blocks.SPRUCE_LOG || b == Blocks.SPRUCE_WOOD || b == Blocks.DARK_OAK_LOG || b == Blocks.DARK_OAK_WOOD) return MAT_SPRUCE_LOG;
		if (b == Blocks.BIRCH_LOG || b == Blocks.BIRCH_WOOD || b == Blocks.PALE_OAK_LOG || b == Blocks.PALE_OAK_WOOD) return MAT_BIRCH_LOG;
		if (state.is(BlockTags.LOGS)) return MAT_OAK_LOG;
		if (state.is(BlockTags.WOOL)) return MAT_TINTED_WOOL;
		if (state.is(BlockTags.CONCRETE)) return MAT_TINTED_CONCRETE;
		if (state.is(BlockTags.TERRACOTTA)) return MAT_TINTED_CONCRETE;
		if (state.is(BlockTags.GRASS_BLOCKS)) return MAT_GRASS;
		if (state.is(BlockTags.SAND)) return MAT_SAND;
		if (state.is(BlockTags.ICE)) return MAT_ICE;
		if (state.is(BlockTags.SNOW)) return MAT_SNOW;
		if (state.is(BlockTags.BASE_STONE_OVERWORLD)) return MAT_STONE;
		if (state.is(BlockTags.LEAVES)) return classifyCanopyState(state);

		return MAT_NONE;
	}

	/**
	 * Classifies a tree canopy leaf {@link BlockState} into its corresponding canopy-ground material.
	 */
	public static byte classifyCanopyState(final @Nullable BlockState state) {
		if (state == null) {
			return MAT_OAK_LEAVES;
		}
		Block b = state.getBlock();
		if (b == Blocks.SPRUCE_LEAVES) return MAT_SPRUCE_LEAVES;
		if (b == Blocks.BIRCH_LEAVES) return MAT_BIRCH_LEAVES;
		if (b == Blocks.JUNGLE_LEAVES) return MAT_JUNGLE_LEAVES;
		if (b == Blocks.ACACIA_LEAVES) return MAT_ACACIA_LEAVES;
		if (b == Blocks.DARK_OAK_LEAVES) return MAT_DARK_OAK_LEAVES;
		if (b == Blocks.CHERRY_LEAVES) return MAT_CHERRY_LEAVES;
		if (b == Blocks.PALE_OAK_LEAVES) return MAT_PALE_OAK_LEAVES;
		if (b == Blocks.MANGROVE_LEAVES || b == Blocks.MANGROVE_ROOTS) return MAT_MANGROVE_LEAVES;
		if (b == Blocks.RED_MUSHROOM_BLOCK) return MAT_RED_MUSHROOM;
		if (b == Blocks.BROWN_MUSHROOM_BLOCK) return MAT_BROWN_MUSHROOM;
		if (b == Blocks.NETHER_WART_BLOCK) return MAT_CRIMSON_NYLIUM;
		if (b == Blocks.WARPED_WART_BLOCK) return MAT_WARPED_NYLIUM;
		return MAT_OAK_LEAVES;
	}

	/**
	 * Live UV lookup cache bound to Minecraft's active {@link TextureAtlas} ({@code AtlasIds.BLOCKS}).
	 * Automatically detects resource-pack reloads via atlas texture-view identity / dimension changes
	 * and increments {@link #atlasVersion} so near-ring textured regions rebuild seamlessly.
	 */
	static final class AtlasUvCache {
		final float[] topU0 = new float[MATERIAL_COUNT];
		final float[] topV0 = new float[MATERIAL_COUNT];
		final float[] topU1 = new float[MATERIAL_COUNT];
		final float[] topV1 = new float[MATERIAL_COUNT];

		final float[] cliffTopU0 = new float[MATERIAL_COUNT];
		final float[] cliffTopV0 = new float[MATERIAL_COUNT];
		final float[] cliffTopU1 = new float[MATERIAL_COUNT];
		final float[] cliffTopV1 = new float[MATERIAL_COUNT];

		final float[] cliffDeepU0 = new float[MATERIAL_COUNT];
		final float[] cliffDeepV0 = new float[MATERIAL_COUNT];
		final float[] cliffDeepU1 = new float[MATERIAL_COUNT];
		final float[] cliffDeepV1 = new float[MATERIAL_COUNT];

		float waterU0;
		float waterV0;
		float waterU1 = 1.0F;
		float waterV1 = 1.0F;

		// Pre-baked IEEE-754 float32 raw int bits for zero-conversion hot-loop Atlas quad emission
		final int[] topU0Bits = new int[MATERIAL_COUNT];
		final int[] topV0Bits = new int[MATERIAL_COUNT];
		final int[] topU1Bits = new int[MATERIAL_COUNT];
		final int[] topV1Bits = new int[MATERIAL_COUNT];

		final int[] cliffTopU0Bits = new int[MATERIAL_COUNT];
		final int[] cliffTopV0Bits = new int[MATERIAL_COUNT];
		final int[] cliffTopU1Bits = new int[MATERIAL_COUNT];
		final int[] cliffTopV1Bits = new int[MATERIAL_COUNT];

		final int[] cliffDeepU0Bits = new int[MATERIAL_COUNT];
		final int[] cliffDeepV0Bits = new int[MATERIAL_COUNT];
		final int[] cliffDeepU1Bits = new int[MATERIAL_COUNT];
		final int[] cliffDeepV1Bits = new int[MATERIAL_COUNT];

		int waterU0Bits;
		int waterV0Bits;
		int waterU1Bits = Float.floatToRawIntBits(1.0F);
		int waterV1Bits = Float.floatToRawIntBits(1.0F);

		void bakeUvBits() {
			for (int i = 0; i < MATERIAL_COUNT; i++) {
				this.topU0Bits[i] = Float.floatToRawIntBits(this.topU0[i]);
				this.topV0Bits[i] = Float.floatToRawIntBits(this.topV0[i]);
				this.topU1Bits[i] = Float.floatToRawIntBits(this.topU1[i]);
				this.topV1Bits[i] = Float.floatToRawIntBits(this.topV1[i]);
				this.cliffTopU0Bits[i] = Float.floatToRawIntBits(this.cliffTopU0[i]);
				this.cliffTopV0Bits[i] = Float.floatToRawIntBits(this.cliffTopV0[i]);
				this.cliffTopU1Bits[i] = Float.floatToRawIntBits(this.cliffTopU1[i]);
				this.cliffTopV1Bits[i] = Float.floatToRawIntBits(this.cliffTopV1[i]);
				this.cliffDeepU0Bits[i] = Float.floatToRawIntBits(this.cliffDeepU0[i]);
				this.cliffDeepV0Bits[i] = Float.floatToRawIntBits(this.cliffDeepV0[i]);
				this.cliffDeepU1Bits[i] = Float.floatToRawIntBits(this.cliffDeepU1[i]);
				this.cliffDeepV1Bits[i] = Float.floatToRawIntBits(this.cliffDeepV1[i]);
			}
			this.waterU0Bits = Float.floatToRawIntBits(this.waterU0);
			this.waterV0Bits = Float.floatToRawIntBits(this.waterV0);
			this.waterU1Bits = Float.floatToRawIntBits(this.waterU1);
			this.waterV1Bits = Float.floatToRawIntBits(this.waterV1);
		}

		@Nullable GpuTextureView atlasView;
		@Nullable GpuSampler atlasSampler;
		int atlasWidth;
		int atlasHeight;
		int atlasVersion;
		private boolean ready;

		boolean isReady() {
			return this.ready;
		}

		/**
		 * Polls the live {@code AtlasIds.BLOCKS} texture once per frame (O(1) reference check when
		 * unchanged). Returns {@code true} if atlas UVs were freshly populated or reloaded.
		 */
		boolean refreshFromMinecraft(final @Nullable Minecraft mc) {
			if (mc == null) {
				return false;
			}
			TextureAtlas atlas = null;
			try {
				if (mc.getAtlasManager() != null) {
					atlas = mc.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS);
				}
			} catch (Throwable ignored) {
			}
			if (atlas == null) {
				try {
					if (mc.getTextureManager() != null) {
						AbstractTexture tex = mc.getTextureManager().getTexture(BLOCKS_ATLAS_TEXTURE_ID);
						if (tex instanceof TextureAtlas ta) {
							atlas = ta;
						}
					}
				} catch (Throwable ignored) {
				}
			}
			if (atlas == null) {
				return false;
			}

			GpuTextureView view;
			GpuSampler sampler;
			int w;
			int h;
			try {
				view = atlas.getTextureView();
				sampler = atlas.getSampler();
				if (view == null || sampler == null) {
					return false;
				}
				w = view.getWidth(0);
				h = view.getHeight(0);
			} catch (Throwable ignored) {
				return false;
			}
			if (w <= 0 || h <= 0) {
				return false;
			}

			if (this.ready && view == this.atlasView && sampler == this.atlasSampler && w == this.atlasWidth && h == this.atlasHeight) {
				return false;
			}

			this.atlasView = view;
			this.atlasSampler = sampler;
			this.atlasWidth = w;
			this.atlasHeight = h;

			try {
				for (int i = 0; i < MATERIAL_COUNT; i++) {
					TextureAtlasSprite top = atlas.getSprite(Identifier.withDefaultNamespace(TOP_SPRITE_NAMES[i]));
					if (top != null) {
						this.topU0[i] = top.getU0();
						this.topV0[i] = top.getV0();
						this.topU1[i] = top.getU1();
						this.topV1[i] = top.getV1();
					}
					TextureAtlasSprite ct = atlas.getSprite(Identifier.withDefaultNamespace(CLIFF_TOP_SPRITE_NAMES[i]));
					if (ct != null) {
						this.cliffTopU0[i] = ct.getU0();
						this.cliffTopV0[i] = ct.getV0();
						this.cliffTopU1[i] = ct.getU1();
						this.cliffTopV1[i] = ct.getV1();
					}
					TextureAtlasSprite cd = atlas.getSprite(Identifier.withDefaultNamespace(CLIFF_DEEP_SPRITE_NAMES[i]));
					if (cd != null) {
						this.cliffDeepU0[i] = cd.getU0();
						this.cliffDeepV0[i] = cd.getV0();
						this.cliffDeepU1[i] = cd.getU1();
						this.cliffDeepV1[i] = cd.getV1();
					}
				}
				TextureAtlasSprite water = atlas.getSprite(WATER_STILL_SPRITE_ID);
				if (water != null) {
					this.waterU0 = water.getU0();
					this.waterV0 = water.getV0();
					this.waterU1 = water.getU1();
					this.waterV1 = water.getV1();
				}
				bakeUvBits();
				this.atlasVersion++;
				this.ready = true;
				return true;
			} catch (Throwable ignored) {
				return false;
			}
		}

		void clear() {
			this.atlasView = null;
			this.atlasSampler = null;
			this.atlasWidth = 0;
			this.atlasHeight = 0;
			this.ready = false;
		}

		/** Populates deterministic synthetic atlas sprite rectangles for headless unit tests. */
		void installSyntheticForTest(final int width, final int height) {
			this.atlasWidth = width;
			this.atlasHeight = height;
			float tile = 16.0F / Math.max(64, width);
			for (int i = 0; i < MATERIAL_COUNT; i++) {
				int col = i & 7;
				int row = i >>> 3;
				float u0 = col * tile;
				float v0 = row * tile;
				this.topU0[i] = u0;
				this.topV0[i] = v0;
				this.topU1[i] = u0 + tile;
				this.topV1[i] = v0 + tile;

				this.cliffTopU0[i] = u0 + 0.5F;
				this.cliffTopV0[i] = v0;
				this.cliffTopU1[i] = u0 + 0.5F + tile;
				this.cliffTopV1[i] = v0 + tile;

				this.cliffDeepU0[i] = u0 + 0.5F;
				this.cliffDeepV0[i] = v0 + 0.5F;
				this.cliffDeepU1[i] = u0 + 0.5F + tile;
				this.cliffDeepV1[i] = v0 + 0.5F + tile;
			}
			this.waterU0 = 0.75F;
			this.waterV0 = 0.75F;
			this.waterU1 = 0.75F + tile;
			this.waterV1 = 0.75F + tile;
			bakeUvBits();
			this.atlasVersion++;
			this.ready = true;
		}
	}
}
