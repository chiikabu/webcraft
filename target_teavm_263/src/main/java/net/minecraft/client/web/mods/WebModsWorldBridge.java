package net.minecraft.client.web.mods;

import com.mojang.authlib.GameProfile;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.client.web.WebWorkerLifecycle;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.Container;
import net.minecraft.world.Difficulty;
import net.minecraft.world.Nameable;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectCategory;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.component.BundleContents;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.entity.SignTextSlot;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerScoreEntry;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Float64Array;
import org.teavm.jso.typedarrays.Int32Array;
import org.teavm.jso.typedarrays.Int8Array;

/**
 * On-demand WasmGC-to-JS World, Chunk, Block, Biome, Heightmap, Light, Entity, HitResult,
 * Effects, Inventory, BlockEntity, and Resource bridge exposed on {@code window.EaglerMods}.
 *
 * <p>Zero overhead when idle: nothing runs per-frame or per-tick; scratch buffers and identity
 * string caches are allocated lazily on first mod read and reused across chunk scans.
 */
final class WebModsWorldBridge {
	private static final int MAX_ENTITIES_RETURNED = 512;
	private static final int MAX_RESOURCE_BYTES = 16 * 1024 * 1024;
	private static final int MAX_FLUID_DEPTH_SCAN = 32;
	private static final int MAX_CONTAINER_SLOTS = 64;

	private static boolean installed;
	private static int[] surfaceScratch;
	private static int[] sectionScratch;
	private static int[] heightmapScratch;
	private static byte[] biomeIndex16Scratch;
	private static byte[] biomeIndex64Scratch;
	private static Biome[] biomePaletteScratch;
	private static String[] biomeIdScratch;
	private static int[] biomeColorsScratch;
	private static int[] biomeClimateScratch;
	private static Int8Array[] uniformLightInt8Cache;
	private static Int8Array zero16BytesCache;
	private static BlockPos.MutableBlockPos scratchPos;
	private static BlockPos.MutableBlockPos scratchLightPos;
	private static BlockPos.MutableBlockPos scratchFluidPos;
	private static RandomSource soundRandom;

	// Lazy identity caches to eliminate repeated Identifier.toString() allocations in hot loops
	private static IdentityHashMap<Block, String> blockIdCache;
	private static IdentityHashMap<Item, String> itemIdCache;
	private static IdentityHashMap<EntityType<?>, String> entityTypeIdCache;
	private static IdentityHashMap<EntityType<?>, String> entityDefaultNameCache;
	private static IdentityHashMap<Biome, String> biomeIdCache;
	private static IdentityHashMap<MobEffect, String> mobEffectIdCache;
	private static IdentityHashMap<BlockEntityType<?>, String> blockEntityTypeIdCache;
	private static IdentityHashMap<Enchantment, String> enchantmentIdCache;

	// Batched nearby-entity transfer scratch & zero-pinning UUID string cache (lazy, cleared on world leave)
	private static final int ENT_DOUBLES_PER_ENTITY = 13;
	private static final int ENT_INTS_PER_ENTITY = 3;
	private static final int[] ENT_BUCKET_CAPS = { 32, 64, 128, 256, MAX_ENTITIES_RETURNED };
	private static double[][] entDoubleBuckets;
	private static int[][] entIntBuckets;
	private static StringBuilder entStringBuf;
	private static long[] uuidCacheMsb;
	private static long[] uuidCacheLsb;
	private static String[] uuidCacheStr;

	private WebModsWorldBridge() {
	}

	static void onWorldLeave() {
		if (uuidCacheStr != null) {
			Arrays.fill(uuidCacheStr, null);
		}
		if (entityDefaultNameCache != null) {
			entityDefaultNameCache.clear();
		}
		if (biomeIdCache != null) {
			biomeIdCache.clear();
		}
		if (enchantmentIdCache != null) {
			enchantmentIdCache.clear();
		}
	}

	static void install() {
		if (installed) {
			return;
		}
		installed = true;
		jsInstallWorldBridge(
			WebModsWorldBridge::isChunkLoaded,
			WebModsWorldBridge::getHeight,
			WebModsWorldBridge::getLightAt,
			WebModsWorldBridge::getBlockAt,
			WebModsWorldBridge::readChunkSurface,
			WebModsWorldBridge::getChunkSectionBlockIds,
			WebModsWorldBridge::getChunkSectionMapColors,
			WebModsWorldBridge::getBlockStateMeta,
			WebModsWorldBridge::getChunkHeightmap,
			WebModsWorldBridge::getChunkLightSection,
			WebModsWorldBridge::getBiomeAt,
			WebModsWorldBridge::getChunkBiomes,
			WebModsWorldBridge::getChunkSectionBiomes,
			WebModsWorldBridge::getNearbyEntities,
			WebModsWorldBridge::getWorldMeta,
			WebModsWorldBridge::readResourceInt8);
		jsInstallPlayerWorldExtras(
			WebModsWorldBridge::getHitResult,
			WebModsWorldBridge::getActiveEffects,
			WebModsWorldBridge::getInventorySlots,
			WebModsWorldBridge::getBlockEntityInfo);
		jsInstallPhase3WorldActions(
			WebModsWorldBridge::playSound,
			WebModsWorldBridge::spawnParticle,
			WebModsWorldBridge::getPlayerList,
			WebModsWorldBridge::getScoreboard);
	}

	private static BlockPos.MutableBlockPos posBuf() {
		if (scratchPos == null) {
			scratchPos = new BlockPos.MutableBlockPos();
		}
		return scratchPos;
	}

	private static BlockPos.MutableBlockPos lightPosBuf() {
		if (scratchLightPos == null) {
			scratchLightPos = new BlockPos.MutableBlockPos();
		}
		return scratchLightPos;
	}

	private static BlockPos.MutableBlockPos fluidPosBuf() {
		if (scratchFluidPos == null) {
			scratchFluidPos = new BlockPos.MutableBlockPos();
		}
		return scratchFluidPos;
	}

	private static Int8Array uniformLightInt8(final int level) {
		int clamped = level & 0xF;
		if (uniformLightInt8Cache == null) {
			uniformLightInt8Cache = new Int8Array[16];
		}
		Int8Array cached = uniformLightInt8Cache[clamped];
		if (cached == null) {
			byte[] raw = new byte[2048];
			if (clamped != 0) {
				Arrays.fill(raw, (byte) ((clamped << 4) | clamped));
			}
			cached = Int8Array.copyFromJavaArray(raw);
			uniformLightInt8Cache[clamped] = cached;
		}
		return cached;
	}

	private static Int8Array zero16Bytes() {
		if (zero16BytesCache == null) {
			zero16BytesCache = Int8Array.copyFromJavaArray(new byte[16]);
		}
		return zero16BytesCache;
	}

	private static Heightmap.Types heightmapType(final int code) {
		switch (code) {
			case 1:
				return Heightmap.Types.MOTION_BLOCKING;
			case 2:
				return Heightmap.Types.MOTION_BLOCKING_NO_LEAVES;
			case 3:
				return Heightmap.Types.OCEAN_FLOOR;
			default:
				return Heightmap.Types.WORLD_SURFACE;
		}
	}

	private static boolean isWaterFluid(final Fluid fluid) {
		return fluid == Fluids.WATER || fluid == Fluids.FLOWING_WATER;
	}

	private static boolean isLavaFluid(final Fluid fluid) {
		return fluid == Fluids.LAVA || fluid == Fluids.FLOWING_LAVA;
	}

	private static boolean isFoliageState(final BlockState state, final MapColor mapColor) {
		return mapColor == MapColor.PLANT || state.is(BlockTags.LEAVES);
	}

	private static boolean isGrassState(final BlockState state, final MapColor mapColor) {
		return mapColor == MapColor.GRASS || state.is(BlockTags.GRASS_BLOCKS);
	}

	private static String sanitizeLevelName(final String raw) {
		if (raw == null || raw.isEmpty()) {
			return "";
		}
		StringBuilder sb = new StringBuilder(raw.length());
		for (int i = 0; i < raw.length() && sb.length() < 96; i++) {
			char c = raw.charAt(i);
			if (c == '/' || c == '\\' || c == ':' || c < 32 || c == 127) {
				sb.append('_');
			} else {
				sb.append(c);
			}
		}
		String s = sb.toString().trim();
		while (s.contains("..")) {
			s = s.replace("..", "_");
		}
		return s;
	}

	static String blockIdString(final BlockState state) {
		if (state == null) {
			return "minecraft:air";
		}
		Block block = state.getBlock();
		if (block == null) {
			return "minecraft:air";
		}
		if (blockIdCache == null) {
			blockIdCache = new IdentityHashMap<>(256);
		}
		String cached = blockIdCache.get(block);
		if (cached != null) {
			return cached;
		}
		String resolved = "minecraft:air";
		try {
			Identifier key = BuiltInRegistries.BLOCK.getKey(block);
			if (key != null) {
				resolved = key.toString();
			}
		} catch (Throwable ignored) {
		}
		blockIdCache.put(block, resolved);
		return resolved;
	}

	static String itemIdString(final Item item) {
		if (item == null) {
			return "minecraft:air";
		}
		if (itemIdCache == null) {
			itemIdCache = new IdentityHashMap<>(256);
		}
		String cached = itemIdCache.get(item);
		if (cached != null) {
			return cached;
		}
		String resolved = "minecraft:air";
		try {
			Identifier key = BuiltInRegistries.ITEM.getKey(item);
			if (key != null) {
				resolved = key.toString();
			}
		} catch (Throwable ignored) {
		}
		itemIdCache.put(item, resolved);
		return resolved;
	}

	static String entityTypeIdString(final EntityType<?> type) {
		if (type == null) {
			return "minecraft:entity";
		}
		if (entityTypeIdCache == null) {
			entityTypeIdCache = new IdentityHashMap<>(128);
		}
		String cached = entityTypeIdCache.get(type);
		if (cached != null) {
			return cached;
		}
		String resolved = "minecraft:entity";
		try {
			Identifier key = BuiltInRegistries.ENTITY_TYPE.getKey(type);
			if (key != null) {
				resolved = key.toString();
			}
		} catch (Throwable ignored) {
		}
		entityTypeIdCache.put(type, resolved);
		return resolved;
	}

	private static String biomeIdString(final Holder<Biome> holder) {
		if (holder == null) {
			return "minecraft:plains";
		}
		Biome biome = holder.value();
		if (biome != null) {
			if (biomeIdCache == null) {
				biomeIdCache = new IdentityHashMap<>(64);
			}
			String cached = biomeIdCache.get(biome);
			if (cached != null) {
				return cached;
			}
		}
		String resolved = "minecraft:plains";
		try {
			Optional<ResourceKey<Biome>> keyOpt = holder.unwrapKey();
			if (keyOpt != null && keyOpt.isPresent()) {
				resolved = keyOpt.get().identifier().toString();
			}
		} catch (Throwable ignored) {
		}
		if (biome != null) {
			biomeIdCache.put(biome, resolved);
		}
		return resolved;
	}

	private static String mobEffectIdString(final Holder<MobEffect> holder) {
		if (holder == null) {
			return "minecraft:unknown";
		}
		MobEffect effect = holder.value();
		if (effect != null) {
			if (mobEffectIdCache == null) {
				mobEffectIdCache = new IdentityHashMap<>(64);
			}
			String cached = mobEffectIdCache.get(effect);
			if (cached != null) {
				return cached;
			}
		}
		String resolved = "minecraft:unknown";
		try {
			Optional<ResourceKey<MobEffect>> keyOpt = holder.unwrapKey();
			if (keyOpt != null && keyOpt.isPresent()) {
				resolved = keyOpt.get().identifier().toString();
			} else if (effect != null) {
				Identifier key = BuiltInRegistries.MOB_EFFECT.getKey(effect);
				if (key != null) {
					resolved = key.toString();
				}
			}
		} catch (Throwable ignored) {
		}
		if (effect != null) {
			mobEffectIdCache.put(effect, resolved);
		}
		return resolved;
	}

	private static String blockEntityTypeIdString(final BlockEntityType<?> type) {
		if (type == null) {
			return "minecraft:unknown";
		}
		if (blockEntityTypeIdCache == null) {
			blockEntityTypeIdCache = new IdentityHashMap<>(64);
		}
		String cached = blockEntityTypeIdCache.get(type);
		if (cached != null) {
			return cached;
		}
		String resolved = "minecraft:unknown";
		try {
			Identifier key = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(type);
			if (key != null) {
				resolved = key.toString();
			}
		} catch (Throwable ignored) {
		}
		blockEntityTypeIdCache.put(type, resolved);
		return resolved;
	}

	private static String enchantmentIdString(final Holder<Enchantment> holder) {
		if (holder == null) {
			return "minecraft:unknown";
		}
		Enchantment ench = holder.value();
		if (ench != null) {
			if (enchantmentIdCache == null) {
				enchantmentIdCache = new IdentityHashMap<>(64);
			}
			String cached = enchantmentIdCache.get(ench);
			if (cached != null) {
				return cached;
			}
		}
		String resolved = "minecraft:unknown";
		try {
			Optional<ResourceKey<Enchantment>> keyOpt = holder.unwrapKey();
			if (keyOpt != null && keyOpt.isPresent()) {
				resolved = keyOpt.get().identifier().toString();
			}
		} catch (Throwable ignored) {
		}
		if (ench != null) {
			enchantmentIdCache.put(ench, resolved);
		}
		return resolved;
	}

	private static boolean isChunkLoaded(final int cx, final int cz) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) {
			return false;
		}
		ClientLevel level = mc.level;
		return level.hasChunk(cx, cz) && level.getChunkSource().getChunkNow(cx, cz) != null;
	}

	private static int getHeight(final int x, final int z, final int typeCode) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) {
			return 0;
		}
		ClientLevel level = mc.level;
		int cx = x >> 4;
		int cz = z >> 4;
		LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
		if (chunk == null || chunk.isEmpty()) {
			return level.getMinY();
		}
		Heightmap.Types type = heightmapType(typeCode);
		int y = chunk.getHeight(type, x & 15, z & 15) + 1;
		int minY = level.getMinY();
		if (y <= minY) {
			y = level.getHeight(type, x, z);
		}
		return y;
	}

	private static int getLightAt(final int x, final int y, final int z) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) {
			return 15 << 4;
		}
		ClientLevel level = mc.level;
		if (!level.hasChunk(x >> 4, z >> 4)) {
			return 15 << 4;
		}
		BlockPos.MutableBlockPos pos = lightPosBuf().set(x, y, z);
		int skyLight = level.getBrightness(LightLayer.SKY, pos) & 0xF;
		int blockLight = level.getBrightness(LightLayer.BLOCK, pos) & 0xF;
		return (skyLight << 4) | blockLight;
	}

	private static JSObject getBlockAt(final int x, final int y, final int z) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) {
			return null;
		}
		ClientLevel level = mc.level;
		if (!level.hasChunk(x >> 4, z >> 4)) {
			return null;
		}
		BlockPos.MutableBlockPos pos = posBuf().set(x, y, z);
		BlockState state = level.getBlockState(pos);
		if (state == null) {
			return null;
		}
		MapColor mcColor = state.getMapColor(level, pos);
		int mapColor = mcColor != null ? (mcColor.col & 0xFFFFFF) : 0;
		int mapColorId = mcColor != null ? mcColor.id : 0;
		int stateId = Block.getId(state);
		String id = blockIdString(state);
		boolean air = state.isAir();
		FluidState fs = state.getFluidState();
		boolean fluid = fs != null && !fs.isEmpty();
		boolean water = fluid && isWaterFluid(fs.getType());
		boolean solid = state.isSolid();
		int lightBlock = level.getBrightness(LightLayer.BLOCK, pos) & 0xF;
		int lightSky = level.getBrightness(LightLayer.SKY, pos) & 0xF;
		int lightDampening = state.getLightDampening();
		int lightEmission = state.getLightEmission();
		int topY = level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
		return jsMakeBlockAt(
			id, stateId, mapColor, mapColorId,
			air, fluid, water, solid,
			lightBlock, lightSky, lightDampening, lightEmission, topY);
	}

	private static JSObject getBlockStateMeta(final int stateId) {
		BlockState state;
		try {
			state = Block.stateById(stateId);
		} catch (Throwable ignored) {
			return null;
		}
		if (state == null) {
			return null;
		}
		Minecraft mc = Minecraft.getInstance();
		MapColor mcColor;
		try {
			mcColor = state.getMapColor(
				mc != null && mc.level != null ? mc.level : EmptyBlockGetter.INSTANCE,
				BlockPos.ZERO);
		} catch (Throwable ignored) {
			mcColor = MapColor.NONE;
		}
		int mapColor = mcColor != null ? (mcColor.col & 0xFFFFFF) : 0;
		int mapColorId = mcColor != null ? mcColor.id : 0;
		boolean air = state.isAir();
		FluidState fs = state.getFluidState();
		boolean fluidEmpty = fs == null || fs.isEmpty();
		boolean liquid = !fluidEmpty || state.liquid();
		boolean water = !fluidEmpty && isWaterFluid(fs.getType());
		boolean lava = !fluidEmpty && isLavaFluid(fs.getType());
		boolean ice = !air && state.is(BlockTags.ICE);
		boolean solid = state.isSolid();
		boolean canOcclude = state.canOcclude();
		int lightDampening = state.getLightDampening();
		int lightEmission = state.getLightEmission();
		boolean grass = !air && isGrassState(state, mcColor);
		boolean foliage = !air && isFoliageState(state, mcColor);
		String renderShape = state.getRenderShape() == RenderShape.INVISIBLE ? "INVISIBLE" : "MODEL";
		int flags = 0;
		if (air) {
			flags |= 1;
		}
		if (liquid) {
			flags |= 2;
		}
		if (water) {
			flags |= 4;
		}
		if (lava) {
			flags |= 8;
		}
		if (ice) {
			flags |= 16;
		}
		if (solid) {
			flags |= 32;
		}
		if (canOcclude) {
			flags |= 64;
		}
		if (grass) {
			flags |= 128;
		}
		if (foliage) {
			flags |= 256;
		}
		if (fluidEmpty) {
			flags |= 512;
		}
		return jsMakeBlockStateMeta(
			blockIdString(state), stateId, mapColor, mapColorId,
			flags, lightDampening, lightEmission, renderShape, blockStateProps(state));
	}

	// The state's property values in BlockStateParser syntax ("facing=north,half=bottom"), so mod code
	// reading BlockState.getValue on a world block sees the real value, not the property's default.
	private static String blockStateProps(final BlockState state) {
		Collection<Property<?>> props = state.getProperties();
		if (props.isEmpty()) {
			return "";
		}
		StringBuilder sb = new StringBuilder();
		for (Property<?> p : props) {
			if (sb.length() > 0) {
				sb.append(',');
			}
			sb.append(p.getName()).append('=').append(propValueName(state, p));
		}
		return sb.toString();
	}

	private static <T extends Comparable<T>> String propValueName(final BlockState state, final Property<T> p) {
		return p.getName(state.getValue(p));
	}

	private static Int32Array readChunkSurface(final int cx, final int cz) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) {
			return null;
		}
		ClientLevel level = mc.level;
		LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
		if (chunk == null || chunk.isEmpty()) {
			return null;
		}
		if (surfaceScratch == null) {
			surfaceScratch = new int[256 * 3];
		}
		int[] out = surfaceScratch;
		int minY = level.getMinY();
		int maxY = level.getMaxY();
		int minSectionY = level.getMinSectionY();
		LevelChunkSection[] sections = chunk.getSections();
		int sectionCount = sections != null ? sections.length : 0;

		int highestNonEmptyTopY = minY - 1;
		for (int s = sectionCount - 1; s >= 0; s--) {
			LevelChunkSection sec = sections[s];
			if (sec != null && !sec.hasOnlyAir()) {
				highestNonEmptyTopY = Math.min(maxY, ((minSectionY + s) << 4) + 15);
				break;
			}
		}

		// Ensure both heightmaps are primed (never insert an unprimed all-minY heightmap)
		chunk.getHeight(Heightmap.Types.WORLD_SURFACE, 0, 0);
		chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, 0, 0);
		Heightmap worldSurface = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE);
		Heightmap motionBlocking = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.MOTION_BLOCKING);
		BlockColors blockColors = mc.getBlockColors();
		LevelLightEngine lightEngine = level.getLightEngine();
		LayerLightEventListener blockLightListener = lightEngine != null ? lightEngine.getLayerListener(LightLayer.BLOCK) : null;
		LayerLightEventListener skyLightListener = lightEngine != null ? lightEngine.getLayerListener(LightLayer.SKY) : null;
		BlockPos.MutableBlockPos pos = posBuf();
		BlockPos.MutableBlockPos lightPos = lightPosBuf();
		BlockPos.MutableBlockPos fluidPos = fluidPosBuf();
		int baseX = cx << 4;
		int baseZ = cz << 4;
		BlockState lastTintState = null;
		BlockTintSource lastTintSource = null;
		boolean lastTintKnown = false;
		int cachedSecIdx = -1;
		LevelChunkSection cachedSec = null;

		for (int lz = 0; lz < 16; lz++) {
			int wz = baseZ | lz;
			int rowOff = lz << 4;
			for (int lx = 0; lx < 16; lx++) {
				int wx = baseX | lx;
				int outIdx = (rowOff | lx) * 3;
				if (highestNonEmptyTopY < minY) {
					out[outIdx] = minY - 1;
					out[outIdx + 1] = 0;
					out[outIdx + 2] = (15 << 4) | (1 << 24);
					continue;
				}

				int startY = Math.max(
					worldSurface.getFirstAvailable(lx, lz) - 1,
					motionBlocking.getFirstAvailable(lx, lz) - 1);
				if (startY < minY || startY > highestNonEmptyTopY) {
					startY = highestNonEmptyTopY;
				}

				int foundY = minY - 1;
				BlockState foundState = null;
				MapColor foundMapColor = MapColor.NONE;
				boolean foundFluid = false;
				boolean foundWater = false;

				int y = startY;
				while (y >= minY) {
					int secIdx = (y >> 4) - minSectionY;
					LevelChunkSection sec;
					if (secIdx == cachedSecIdx) {
						sec = cachedSec;
					} else {
						if (secIdx < 0 || secIdx >= sectionCount) {
							y = ((y >> 4) << 4) - 1;
							continue;
						}
						sec = sections[secIdx];
						if (sec != null && sec.hasOnlyAir()) {
							sec = null;
						}
						cachedSecIdx = secIdx;
						cachedSec = sec;
					}
					if (sec == null) {
						y = ((y >> 4) << 4) - 1;
						continue;
					}
					int localY = y & 15;
					BlockState st = sec.getBlockState(lx, localY, lz);
					if (!st.isAir()) {
						FluidState fs = st.getFluidState();
						boolean isFluid = fs != null && !fs.isEmpty();
						pos.set(wx, y, wz);
						MapColor mcCol = st.getMapColor(level, pos);
						if (isFluid || (mcCol != null && mcCol != MapColor.NONE)) {
							foundY = y;
							foundState = st;
							foundMapColor = mcCol != null ? mcCol : MapColor.NONE;
							foundFluid = isFluid;
							foundWater = isFluid && isWaterFluid(fs.getType());
							break;
						}
					}
					y--;
				}

				if (foundState == null) {
					out[outIdx] = minY - 1;
					out[outIdx + 1] = 0;
					out[outIdx + 2] = (15 << 4) | (1 << 24);
					continue;
				}

				pos.set(wx, foundY, wz);
				int rgb = foundMapColor.col & 0xFFFFFF;
				int mapColorId = foundMapColor.id & 0xFF;
				int fluidDepth = 0;
				boolean isFoliage = isFoliageState(foundState, foundMapColor);

				if (foundWater) {
					int waterRgb = BiomeColors.getAverageWaterColor(level, pos) & 0xFFFFFF;
					if (waterRgb != 0) {
						rgb = waterRgb;
					}
					fluidDepth = 1;
					int scanMinY = Math.max(minY, foundY - MAX_FLUID_DEPTH_SCAN);
					for (int fy = foundY - 1; fy >= scanMinY; fy--) {
						int fSecIdx = (fy >> 4) - minSectionY;
						LevelChunkSection fSec;
						if (fSecIdx == cachedSecIdx) {
							fSec = cachedSec;
						} else {
							if (fSecIdx < 0 || fSecIdx >= sectionCount) {
								break;
							}
							fSec = sections[fSecIdx];
							if (fSec != null && fSec.hasOnlyAir()) {
								fSec = null;
							}
							cachedSecIdx = fSecIdx;
							cachedSec = fSec;
						}
						if (fSec == null) {
							break;
						}
						BlockState fSt = fSec.getBlockState(lx, fy & 15, lz);
						FluidState fFs = fSt.getFluidState();
						if (fFs != null && !fFs.isEmpty() && isWaterFluid(fFs.getType())) {
							fluidDepth++;
						} else {
							break;
						}
					}
				} else if (!foundFluid && blockColors != null) {
					BlockTintSource tintSource;
					if (lastTintKnown && foundState == lastTintState) {
						tintSource = lastTintSource;
					} else {
						tintSource = blockColors.getTintSource(foundState, 0);
						lastTintState = foundState;
						lastTintSource = tintSource;
						lastTintKnown = true;
					}
					if (tintSource != null) {
						try {
							int tint = tintSource.colorInWorld(foundState, level, pos) & 0xFFFFFF;
							if (tint != 0 && tint != 0xFFFFFF) {
								if (isGrassState(foundState, foundMapColor) || isFoliage) {
									rgb = tint;
								} else if (rgb != 0) {
									int r = (((rgb >> 16) & 0xFF) * ((tint >> 16) & 0xFF)) / 255;
									int g = (((rgb >> 8) & 0xFF) * ((tint >> 8) & 0xFF)) / 255;
									int b = ((rgb & 0xFF) * (tint & 0xFF)) / 255;
									rgb = (r << 16) | (g << 8) | b;
								}
							}
						} catch (Throwable ignored) {
						}
					}
				} else if (foundFluid) {
					fluidDepth = 1;
				}

				int sampleLightY = Math.min(maxY, foundY + 1);
				lightPos.set(wx, sampleLightY, wz);
				int lightBlock = blockLightListener != null ? (blockLightListener.getLightValue(lightPos) & 0xF) : 0;
				int lightSky = skyLightListener != null ? (skyLightListener.getLightValue(lightPos) & 0xF) : 15;
				if (foundFluid && lightBlock == 0) {
					fluidPos.set(wx, foundY, wz);
					if (blockLightListener != null) {
						lightBlock = blockLightListener.getLightValue(fluidPos) & 0xF;
					}
				}

				int flags = (lightBlock & 0xF)
					| ((lightSky & 0xF) << 4)
					| (mapColorId << 8)
					| ((fluidDepth & 0xFF) << 16)
					| (foundFluid ? (1 << 25) : 0)
					| (foundState.isSolid() ? (1 << 26) : 0)
					| (foundWater ? (1 << 27) : 0)
					| (isFoliage ? (1 << 28) : 0);

				out[outIdx] = foundY;
				out[outIdx + 1] = rgb;
				out[outIdx + 2] = flags;
			}
		}
		return Int32Array.copyFromJavaArray(out);
	}

	private static Int32Array getChunkSectionBlockIds(final int cx, final int sectionY, final int cz) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) {
			return null;
		}
		ClientLevel level = mc.level;
		LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
		if (chunk == null || chunk.isEmpty()) {
			return null;
		}
		int secIdx = level.getSectionIndexFromSectionY(sectionY);
		LevelChunkSection[] sections = chunk.getSections();
		if (sections == null || secIdx < 0 || secIdx >= sections.length) {
			return null;
		}
		LevelChunkSection sec = sections[secIdx];
		if (sec == null || sec.hasOnlyAir()) {
			return null;
		}
		if (sectionScratch == null) {
			sectionScratch = new int[4096];
		}
		int[] out = sectionScratch;
		BlockState lastState = null;
		int lastId = 0;
		int idx = 0;
		for (int ly = 0; ly < 16; ly++) {
			for (int lz = 0; lz < 16; lz++) {
				for (int lx = 0; lx < 16; lx++) {
					BlockState st = sec.getBlockState(lx, ly, lz);
					if (st != lastState) {
						lastState = st;
						lastId = Block.getId(st);
					}
					out[idx++] = lastId;
				}
			}
		}
		return Int32Array.copyFromJavaArray(out);
	}

	private static Int32Array getChunkSectionMapColors(final int cx, final int sectionY, final int cz) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) {
			return null;
		}
		ClientLevel level = mc.level;
		LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
		if (chunk == null || chunk.isEmpty()) {
			return null;
		}
		int secIdx = level.getSectionIndexFromSectionY(sectionY);
		LevelChunkSection[] sections = chunk.getSections();
		if (sections == null || secIdx < 0 || secIdx >= sections.length) {
			return null;
		}
		LevelChunkSection sec = sections[secIdx];
		if (sec == null || sec.hasOnlyAir()) {
			return null;
		}
		if (sectionScratch == null) {
			sectionScratch = new int[4096];
		}
		int[] out = sectionScratch;
		BlockPos.MutableBlockPos pos = posBuf();
		int baseX = cx << 4;
		int baseY = sectionY << 4;
		int baseZ = cz << 4;
		BlockState lastState = null;
		int lastPacked = 0;
		int idx = 0;
		for (int ly = 0; ly < 16; ly++) {
			int wy = baseY | ly;
			for (int lz = 0; lz < 16; lz++) {
				int wz = baseZ | lz;
				for (int lx = 0; lx < 16; lx++) {
					BlockState st = sec.getBlockState(lx, ly, lz);
					if (st == lastState) {
						out[idx++] = lastPacked;
						continue;
					}
					lastState = st;
					if (st.isAir()) {
						lastPacked = 0;
					} else {
						pos.set(baseX | lx, wy, wz);
						MapColor mcCol = st.getMapColor(level, pos);
						lastPacked = (mcCol == null || mcCol == MapColor.NONE)
							? 0
							: (((mcCol.id & 0xFF) << 24) | (mcCol.col & 0xFFFFFF));
					}
					out[idx++] = lastPacked;
				}
			}
		}
		return Int32Array.copyFromJavaArray(out);
	}

	private static Int32Array getChunkHeightmap(final int cx, final int cz, final int typeCode) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) {
			return null;
		}
		ClientLevel level = mc.level;
		LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
		if (chunk == null || chunk.isEmpty()) {
			return null;
		}
		if (heightmapScratch == null) {
			heightmapScratch = new int[256];
		}
		int[] out = heightmapScratch;
		Heightmap.Types hmType = heightmapType(typeCode);
		chunk.getHeight(hmType, 0, 0);
		Heightmap hm = chunk.getOrCreateHeightmapUnprimed(hmType);
		int idx = 0;
		for (int lz = 0; lz < 16; lz++) {
			for (int lx = 0; lx < 16; lx++) {
				out[idx++] = hm.getFirstAvailable(lx, lz);
			}
		}
		return Int32Array.copyFromJavaArray(out);
	}

	/**
	 * Returns a 2048-byte MC {@link DataLayer} nibble buffer for the chunk section, or {@code null}
	 * when the chunk is unloaded or the section is uniformly 0.
	 *
	 * <p>Uses {@link DataLayer#web263ReadOnlyBytes()} so uniform-15 sky sections return all-0xFF bytes
	 * without mutating/allocating {@code DataLayer.data}.
	 */
	private static Int8Array getChunkLightSection(final int cx, final int sectionY, final int cz, final boolean sky) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) {
			return null;
		}
		ClientLevel level = mc.level;
		if (!level.hasChunk(cx, cz)) {
			return null;
		}
		LevelLightEngine engine = level.getLightEngine();
		if (engine == null) {
			return null;
		}
		LayerLightEventListener listener = engine.getLayerListener(sky ? LightLayer.SKY : LightLayer.BLOCK);
		if (listener == null) {
			return null;
		}
		DataLayer dl = listener.getDataLayerData(SectionPos.of(cx, sectionY, cz));
		if (dl == null) {
			if (!sky) {
				return null;
			}
			int sample = listener.getLightValue(lightPosBuf().set(cx << 4, sectionY << 4, cz << 4)) & 0xF;
			return sample == 0 ? null : uniformLightInt8(sample);
		}
		if (dl.isEmpty()) {
			// DataLayer.isEmpty() is true whenever data == null (including uniform sky-15!)
			int uniform = dl.get(0, 0, 0) & 0xF;
			return uniform == 0 ? null : uniformLightInt8(uniform);
		}
		byte[] raw = dl.web263ReadOnlyBytes();
		if (raw == null || raw.length == 0) {
			return null;
		}
		return Int8Array.copyFromJavaArray(raw);
	}

	private static JSObject getBiomeAt(final int x, final int y, final int z) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) {
			return null;
		}
		ClientLevel level = mc.level;
		if (!level.hasChunk(x >> 4, z >> 4)) {
			return null;
		}
		BlockPos.MutableBlockPos pos = posBuf().set(x, y, z);
		Holder<Biome> holder = level.getBiome(pos);
		if (holder == null) {
			return null;
		}
		String biomeId = biomeIdString(holder);
		Biome biome = holder.value();
		int grassColor = BiomeColors.getAverageGrassColor(level, pos) & 0xFFFFFF;
		int foliageColor = BiomeColors.getAverageFoliageColor(level, pos) & 0xFFFFFF;
		int dryFoliageColor = BiomeColors.getAverageDryFoliageColor(level, pos) & 0xFFFFFF;
		int waterColor = BiomeColors.getAverageWaterColor(level, pos) & 0xFFFFFF;
		float temperature = biome != null ? biome.getBaseTemperature() : 0.8F;
		float downfall = biome != null && biome.hasPrecipitation() ? 0.5F : 0.0F;
		if (biome != null) {
			if (grassColor == 0) {
				grassColor = biome.getGrassColor(x, z) & 0xFFFFFF;
			}
			if (foliageColor == 0) {
				foliageColor = biome.getFoliageColor() & 0xFFFFFF;
			}
			if (dryFoliageColor == 0) {
				dryFoliageColor = biome.getDryFoliageColor() & 0xFFFFFF;
			}
			if (waterColor == 0) {
				waterColor = biome.getWaterColor() & 0xFFFFFF;
			}
		}
		return jsMakeBiomeAt(biomeId, grassColor, foliageColor, waterColor, dryFoliageColor, temperature, downfall);
	}

	private static void ensureBiomeScratch() {
		if (biomePaletteScratch == null) {
			biomePaletteScratch = new Biome[64];
			biomeIdScratch = new String[64];
			biomeColorsScratch = new int[64 * 4];
			biomeClimateScratch = new int[64 * 2];
			biomeIndex16Scratch = new byte[16];
			biomeIndex64Scratch = new byte[64];
		}
	}

	private static int addBiomeToPalette(final Holder<Biome> holder, final ClientLevel level,
			final BlockPos.MutableBlockPos pos, final int wx, final int wz, final int paletteLen) {
		Biome biome = holder != null ? holder.value() : null;
		for (int i = 0; i < paletteLen; i++) {
			if (biomePaletteScratch[i] == biome) {
				return i;
			}
		}
		int idx = paletteLen;
		biomePaletteScratch[idx] = biome;
		biomeIdScratch[idx] = biomeIdString(holder);
		int grassColor = biome != null ? (biome.getGrassColor(wx, wz) & 0xFFFFFF) : 0x79C05A;
		int foliageColor = biome != null ? (biome.getFoliageColor() & 0xFFFFFF) : 0x59AE30;
		int waterColor = biome != null ? (biome.getWaterColor() & 0xFFFFFF) : 0x3F76E4;
		int dryFoliageColor = biome != null ? (biome.getDryFoliageColor() & 0xFFFFFF) : 0x7B5334;
		if (level != null && pos != null) {
			int avgGrass = BiomeColors.getAverageGrassColor(level, pos) & 0xFFFFFF;
			int avgFoliage = BiomeColors.getAverageFoliageColor(level, pos) & 0xFFFFFF;
			int avgWater = BiomeColors.getAverageWaterColor(level, pos) & 0xFFFFFF;
			int avgDry = BiomeColors.getAverageDryFoliageColor(level, pos) & 0xFFFFFF;
			if (avgGrass != 0) {
				grassColor = avgGrass;
			}
			if (avgFoliage != 0) {
				foliageColor = avgFoliage;
			}
			if (avgWater != 0) {
				waterColor = avgWater;
			}
			if (avgDry != 0) {
				dryFoliageColor = avgDry;
			}
		}
		int cOff = idx * 4;
		biomeColorsScratch[cOff] = grassColor;
		biomeColorsScratch[cOff + 1] = foliageColor;
		biomeColorsScratch[cOff + 2] = waterColor;
		biomeColorsScratch[cOff + 3] = dryFoliageColor;
		float temp = biome != null ? biome.getBaseTemperature() : 0.8F;
		float down = biome != null && biome.hasPrecipitation() ? 0.5F : 0.0F;
		int tOff = idx * 2;
		biomeClimateScratch[tOff] = Math.round(temp * 1000.0F);
		biomeClimateScratch[tOff + 1] = Math.round(down * 1000.0F);
		return idx;
	}

	private static JSObject buildBiomeBatchObj(final boolean single, final int paletteLen, final Int8Array indices) {
		JSObject paletteArr = jsNewArray();
		for (int i = 0; i < paletteLen; i++) {
			jsPushString(paletteArr, biomeIdScratch[i]);
			biomePaletteScratch[i] = null;
			biomeIdScratch[i] = null;
		}
		int colorLen = paletteLen * 4;
		Int32Array colorsArr = Int32Array.create(colorLen);
		for (int i = 0; i < colorLen; i++) {
			colorsArr.set(i, biomeColorsScratch[i]);
		}
		int climateLen = paletteLen * 2;
		Int32Array climateArr = Int32Array.create(climateLen);
		for (int i = 0; i < climateLen; i++) {
			climateArr.set(i, biomeClimateScratch[i]);
		}
		return jsMakeBiomeBatch(single, paletteArr, colorsArr, climateArr, indices);
	}

	private static JSObject getChunkBiomes(final int cx, final int cz) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) {
			return null;
		}
		ClientLevel level = mc.level;
		LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
		if (chunk == null || chunk.isEmpty()) {
			return null;
		}
		ensureBiomeScratch();
		int minY = level.getMinY();
		int maxY = level.getMaxY();
		int baseX = cx << 4;
		int baseZ = cz << 4;
		BlockPos.MutableBlockPos pos = posBuf();

		// Fast path: if every section in the chunk shares the same single biome, sample once
		LevelChunkSection[] sections = chunk.getSections();
		Holder<Biome> uniformHolder = null;
		boolean allUniform = sections != null && sections.length > 0;
		if (allUniform) {
			for (int i = 0; i < sections.length; i++) {
				LevelChunkSection sec = sections[i];
				if (sec == null) {
					continue;
				}
				Holder<Biome> sb = sec.web263SingleBiome();
				if (sb == null) {
					allUniform = false;
					break;
				}
				if (uniformHolder == null) {
					uniformHolder = sb;
				} else if (sb.value() != uniformHolder.value()) {
					allUniform = false;
					break;
				}
			}
		}

		chunk.getHeight(Heightmap.Types.WORLD_SURFACE, 0, 0);
		Heightmap hm = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE);

		if (allUniform && uniformHolder != null) {
			int sy = Math.max(minY, Math.min(maxY, hm.getFirstAvailable(8, 8) - 1));
			pos.set(baseX + 8, sy, baseZ + 8);
			addBiomeToPalette(uniformHolder, level, pos, baseX + 8, baseZ + 8, 0);
			return buildBiomeBatchObj(true, 1, zero16Bytes());
		}

		int paletteLen = 0;
		byte[] indices = biomeIndex16Scratch;
		int cell = 0;
		for (int qz = 0; qz < 4; qz++) {
			int lz = (qz << 2) + 2;
			int wz = baseZ | lz;
			for (int qx = 0; qx < 4; qx++) {
				int lx = (qx << 2) + 2;
				int wx = baseX | lx;
				int sy = Math.max(minY, Math.min(maxY, hm.getFirstAvailable(lx, lz) - 1));
				pos.set(wx, sy, wz);
				Holder<Biome> holder = level.getBiome(pos);
				int pIdx = addBiomeToPalette(holder, level, pos, wx, wz, paletteLen);
				if (pIdx == paletteLen) {
					paletteLen++;
				}
				indices[cell++] = (byte) pIdx;
			}
		}
		return buildBiomeBatchObj(paletteLen == 1, paletteLen, Int8Array.copyFromJavaArray(indices));
	}

	private static JSObject getChunkSectionBiomes(final int cx, final int sectionY, final int cz) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) {
			return null;
		}
		ClientLevel level = mc.level;
		LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
		if (chunk == null || chunk.isEmpty()) {
			return null;
		}
		int secIdx = level.getSectionIndexFromSectionY(sectionY);
		LevelChunkSection[] sections = chunk.getSections();
		if (sections == null || secIdx < 0 || secIdx >= sections.length) {
			return null;
		}
		LevelChunkSection sec = sections[secIdx];
		if (sec == null) {
			return null;
		}
		ensureBiomeScratch();
		int baseX = cx << 4;
		int baseY = sectionY << 4;
		int baseZ = cz << 4;
		BlockPos.MutableBlockPos pos = posBuf();

		Holder<Biome> single = sec.web263SingleBiome();
		if (single != null) {
			pos.set(baseX + 8, baseY + 8, baseZ + 8);
			addBiomeToPalette(single, level, pos, baseX + 8, baseZ + 8, 0);
			return buildBiomeBatchObj(true, 1, null);
		}

		int paletteLen = 0;
		byte[] indices = biomeIndex64Scratch;
		int cell = 0;
		for (int qy = 0; qy < 4; qy++) {
			int wy = baseY | ((qy << 2) + 2);
			for (int qz = 0; qz < 4; qz++) {
				int wz = baseZ | ((qz << 2) + 2);
				for (int qx = 0; qx < 4; qx++) {
					int wx = baseX | ((qx << 2) + 2);
					Holder<Biome> holder = sec.getNoiseBiome(qx, qy, qz);
					pos.set(wx, wy, wz);
					int pIdx = addBiomeToPalette(holder, level, pos, wx, wz, paletteLen);
					if (pIdx == paletteLen) {
						paletteLen++;
					}
					indices[cell++] = (byte) pIdx;
				}
			}
		}
		return buildBiomeBatchObj(paletteLen == 1, paletteLen, paletteLen == 1 ? null : Int8Array.copyFromJavaArray(indices));
	}

	private static String cachedEntityUuid(final Entity e) {
		try {
			java.util.UUID u = e.getUUID();
			if (u == null) {
				return "";
			}
			long msb = u.getMostSignificantBits();
			long lsb = u.getLeastSignificantBits();
			int slot = (int) ((msb ^ (msb >>> 32) ^ lsb ^ (lsb >>> 32)) & 255);
			if (uuidCacheStr == null) {
				uuidCacheMsb = new long[256];
				uuidCacheLsb = new long[256];
				uuidCacheStr = new String[256];
			}
			String hit = uuidCacheStr[slot];
			if (hit != null && uuidCacheMsb[slot] == msb && uuidCacheLsb[slot] == lsb) {
				return hit;
			}
			String s = e.getStringUUID();
			if (s == null) {
				s = "";
			}
			uuidCacheMsb[slot] = msb;
			uuidCacheLsb[slot] = lsb;
			uuidCacheStr[slot] = s;
			return s;
		} catch (Throwable ignored) {
			return "";
		}
	}

	private static String cachedEntityName(final Entity e, final EntityType<?> et) {
		try {
			if (et != null && !(e instanceof Player) && !(e instanceof ItemEntity) && !e.hasCustomName()) {
				if (entityDefaultNameCache == null) {
					entityDefaultNameCache = new IdentityHashMap<>(64);
				}
				String cached = entityDefaultNameCache.get(et);
				if (cached != null) {
					return cached;
				}
				Component c = e.getName();
				String s = c != null ? c.getString() : "";
				if (s == null) {
					s = "";
				}
				entityDefaultNameCache.put(et, s);
				return s;
			}
			Component c = e.getName();
			String s = c != null ? c.getString() : "";
			return s != null ? s : "";
		} catch (Throwable ignored) {
			return "";
		}
	}

	private static void appendSanitized(final StringBuilder sb, final String s) {
		if (s == null || s.isEmpty()) {
			return;
		}
		if (s.indexOf('\0') < 0) {
			sb.append(s);
			return;
		}
		for (int i = 0, n = s.length(); i < n; i++) {
			char ch = s.charAt(i);
			if (ch != '\0') {
				sb.append(ch);
			}
		}
	}

	private static int entBucketFor(final int count) {
		for (int i = 0; i < ENT_BUCKET_CAPS.length; i++) {
			if (count <= ENT_BUCKET_CAPS[i]) {
				return i;
			}
		}
		return ENT_BUCKET_CAPS.length - 1;
	}

	private static double[] entDoubleBucket(final int bucket) {
		if (entDoubleBuckets == null) {
			entDoubleBuckets = new double[ENT_BUCKET_CAPS.length][];
		}
		double[] arr = entDoubleBuckets[bucket];
		if (arr == null) {
			arr = new double[ENT_BUCKET_CAPS[bucket] * ENT_DOUBLES_PER_ENTITY];
			entDoubleBuckets[bucket] = arr;
		}
		return arr;
	}

	private static int[] entIntBucket(final int bucket) {
		if (entIntBuckets == null) {
			entIntBuckets = new int[ENT_BUCKET_CAPS.length][];
		}
		int[] arr = entIntBuckets[bucket];
		if (arr == null) {
			arr = new int[ENT_BUCKET_CAPS[bucket] * ENT_INTS_PER_ENTITY];
			entIntBuckets[bucket] = arr;
		}
		return arr;
	}

	private static JSObject getNearbyEntities(final double maxDist) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) {
			return jsNewArray();
		}
		ClientLevel level = mc.level;
		LocalPlayer player = mc.player;
		boolean filterDist = Double.isFinite(maxDist) && maxDist > 0.0 && player != null;
		double maxDistSq = filterDist ? (maxDist * maxDist) : Double.POSITIVE_INFINITY;
		double px = player != null ? player.getX() : 0.0;
		double py = player != null ? player.getY() : 0.0;
		double pz = player != null ? player.getZ() : 0.0;

		int bucket = 0;
		int cap = ENT_BUCKET_CAPS[0];
		double[] dBuf = entDoubleBucket(0);
		int[] iBuf = entIntBucket(0);
		if (entStringBuf == null) {
			entStringBuf = new StringBuilder(2048);
		} else {
			entStringBuf.setLength(0);
		}
		StringBuilder sBuf = entStringBuf;

		int count = 0;
		for (Entity e : level.entitiesForRendering()) {
			if (e == null) {
				continue;
			}
			double ex = e.getX();
			double ey = e.getY();
			double ez = e.getZ();
			if (filterDist) {
				double dx = ex - px;
				double dy = ey - py;
				double dz = ez - pz;
				if (dx * dx + dy * dy + dz * dz > maxDistSq) {
					continue;
				}
			}
			if (count >= cap) {
				int nextBucket = entBucketFor(count + 1);
				double[] nextD = entDoubleBucket(nextBucket);
				int[] nextI = entIntBucket(nextBucket);
				System.arraycopy(dBuf, 0, nextD, 0, count * ENT_DOUBLES_PER_ENTITY);
				System.arraycopy(iBuf, 0, nextI, 0, count * ENT_INTS_PER_ENTITY);
				dBuf = nextD;
				iBuf = nextI;
				bucket = nextBucket;
				cap = ENT_BUCKET_CAPS[bucket];
			}
			EntityType<?> et = e.getType();
			String typeId = entityTypeIdString(et);
			String category = "misc";
			if (et != null) {
				MobCategory cat = et.getCategory();
				if (cat != null && cat.getName() != null) {
					category = cat.getName();
				}
			}
			String name = cachedEntityName(e, et);
			String uuid = cachedEntityUuid(e);
			double sx = Double.isFinite(ex) ? ex : 0.0;
			double sy = Double.isFinite(ey) ? ey : 0.0;
			double sz = Double.isFinite(ez) ? ez : 0.0;
			double ox = Double.isFinite(e.xo) ? e.xo : sx;
			double oy = Double.isFinite(e.yo) ? e.yo : sy;
			double oz = Double.isFinite(e.zo) ? e.zo : sz;
			Vec3 vel = e.getDeltaMovement();
			double vx = vel != null && Double.isFinite(vel.x) ? vel.x : 0.0;
			double vy = vel != null && Double.isFinite(vel.y) ? vel.y : 0.0;
			double vz = vel != null && Double.isFinite(vel.z) ? vel.z : 0.0;
			float yaw = Float.isFinite(e.getYRot()) ? e.getYRot() : 0.0F;
			float pitch = Float.isFinite(e.getXRot()) ? e.getXRot() : 0.0F;
			boolean isLiving = e instanceof LivingEntity;
			float health = 0.0F;
			float maxHealth = 0.0F;
			if (isLiving) {
				LivingEntity le = (LivingEntity) e;
				health = Float.isFinite(le.getHealth()) ? le.getHealth() : 0.0F;
				maxHealth = Float.isFinite(le.getMaxHealth()) ? le.getMaxHealth() : 0.0F;
			}
			int teamColor = 0xFFFFFF;
			try {
				teamColor = e.getTeamColor() & 0xFFFFFF;
			} catch (Throwable ignored) {
			}
			int flags = 0;
			if (e instanceof Player) {
				flags |= 1;
			}
			if (e == player) {
				flags |= 2;
			}
			if (isLiving) {
				flags |= 4;
			}
			if (e instanceof Enemy) {
				flags |= 8;
			}
			if (e instanceof ItemEntity) {
				flags |= 16;
			}
			if (e.isInvisible()) {
				flags |= 32;
			}
			if (e.isAlive()) {
				flags |= 64;
			}
			if (e.isCrouching()) {
				flags |= 128;
			}
			if (e.isCurrentlyGlowing()) {
				flags |= 256;
			}
			if (isLiving && ((LivingEntity) e).isBaby()) {
				flags |= 512;
			}
			if (e.hasCustomName()) {
				flags |= 1024;
			}
			int di = count * ENT_DOUBLES_PER_ENTITY;
			dBuf[di] = sx;
			dBuf[di + 1] = sy;
			dBuf[di + 2] = sz;
			dBuf[di + 3] = ox;
			dBuf[di + 4] = oy;
			dBuf[di + 5] = oz;
			dBuf[di + 6] = vx;
			dBuf[di + 7] = vy;
			dBuf[di + 8] = vz;
			dBuf[di + 9] = yaw;
			dBuf[di + 10] = pitch;
			dBuf[di + 11] = health;
			dBuf[di + 12] = maxHealth;

			int ii = count * ENT_INTS_PER_ENTITY;
			iBuf[ii] = e.getId();
			iBuf[ii + 1] = teamColor;
			iBuf[ii + 2] = flags;

			if (count > 0) {
				sBuf.append('\0');
			}
			appendSanitized(sBuf, typeId);
			sBuf.append('\0');
			appendSanitized(sBuf, name);
			sBuf.append('\0');
			appendSanitized(sBuf, uuid);
			sBuf.append('\0');
			appendSanitized(sBuf, category);

			if (++count >= MAX_ENTITIES_RETURNED) {
				break;
			}
		}
		if (count == 0) {
			return jsNewArray();
		}
		return jsUnpackEntities(
			count,
			Float64Array.copyFromJavaArray(dBuf),
			Int32Array.copyFromJavaArray(iBuf),
			sBuf.toString());
	}

	private static JSObject getWorldMeta() {
		Minecraft mc = Minecraft.getInstance();
		ClientLevel level = mc != null ? mc.level : null;
		if (mc == null || level == null) {
			return jsMakeWorldMeta(
				false, false, "world", "", "", "",
				-64, 384, 319, 63,
				0, 64, 0,
				-4, 24,
				true, false, 1.0, 0.0F, 0, 0.0, 0.0, false, false, 2, false);
		}
		boolean isSingleplayer = mc.isLocalServer() || mc.hasSingleplayerServer() || WebWorkerLifecycle.active();
		ServerData sd = mc.getCurrentServer();
		String serverIp = (sd != null && sd.ip != null) ? sd.ip.trim() : "";
		String serverName = (sd != null && sd.name != null) ? sd.name.trim() : "";
		if (!isSingleplayer) {
			if (serverIp.isEmpty()) {
				serverIp = !serverName.isEmpty() ? serverName : "multiplayer";
			}
			if (serverName.isEmpty()) {
				serverName = serverIp;
			}
		}
		String levelName = "";
		try {
			if (mc.getSingleplayerServer() != null && mc.getSingleplayerServer().getWorldData() != null) {
				levelName = mc.getSingleplayerServer().getWorldData().getLevelName();
			}
		} catch (Throwable ignored) {
		}
		if ((levelName == null || levelName.isEmpty()) && WebWorkerLifecycle.active()) {
			levelName = WebWorkerLifecycle.currentWorldName();
		}
		levelName = sanitizeLevelName(levelName);
		if (levelName.isEmpty()) {
			if (!serverName.isEmpty()) {
				levelName = sanitizeLevelName(serverName);
			} else if (!serverIp.isEmpty()) {
				levelName = sanitizeLevelName(serverIp);
			}
		}
		if (levelName.isEmpty()) {
			levelName = "world";
		}
		String dimension = "minecraft:overworld";
		if (level.dimension() != null && level.dimension().identifier() != null) {
			dimension = level.dimension().identifier().toString();
		}
		int minY = level.getMinY();
		int height = level.getHeight();
		int maxY = level.getMaxY();
		int seaLevel = level.getSeaLevel();
		int minSectionY = level.getMinSectionY();
		int sectionsCount = level.getSectionsCount();
		int spawnX = 0;
		int spawnY = seaLevel;
		int spawnZ = 0;
		boolean hardcore = false;
		int difficultyOrd = 2;
		boolean difficultyLocked = false;
		try {
			LevelData data = level.getLevelData();
			if (data != null) {
				hardcore = data.isHardcore();
				Difficulty difficulty = data.getDifficulty();
				if (difficulty != null) {
					difficultyOrd = difficulty.getId();
				}
				difficultyLocked = data.isDifficultyLocked();
				if (data.getRespawnData() != null && data.getRespawnData().pos() != null) {
					BlockPos sp = data.getRespawnData().pos();
					spawnX = sp.getX();
					spawnY = sp.getY();
					spawnZ = sp.getZ();
				}
			}
		} catch (Throwable ignored) {
		}
		DimensionType dt = level.dimensionType();
		boolean hasSkyLight = dt == null || dt.hasSkyLight();
		boolean hasCeiling = dt != null && dt.hasCeiling();
		double coordinateScale = dt != null ? dt.coordinateScale() : 1.0;
		float ambientLight = dt != null ? dt.ambientLight() : 0.0F;
		int skyDarken = level.getSkyDarken();
		double dayTime = (double) level.getDefaultClockTime();
		double gameTime = (double) level.getGameTime();
		boolean isFlat = "superflat".equals(WebWorkerLifecycle.currentWorldType());
		return jsMakeWorldMeta(
			true, isSingleplayer, levelName, serverIp, serverName, dimension,
			minY, height, maxY, seaLevel,
			spawnX, spawnY, spawnZ,
			minSectionY, sectionsCount,
			hasSkyLight, hasCeiling, coordinateScale, ambientLight, skyDarken, dayTime, gameTime, isFlat,
			hardcore, difficultyOrd, difficultyLocked);
	}

	private static JSObject getHitResult() {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) {
			return null;
		}
		HitResult hr = mc.hitResult;
		if (hr == null || hr.getType() == HitResult.Type.MISS) {
			Vec3 loc = hr != null ? hr.getLocation() : null;
			double lx = loc != null && Double.isFinite(loc.x) ? loc.x : 0.0;
			double ly = loc != null && Double.isFinite(loc.y) ? loc.y : 0.0;
			double lz = loc != null && Double.isFinite(loc.z) ? loc.z : 0.0;
			return jsMakeHitResult("MISS", lx, ly, lz, 0, 0, 0, "up", false, "", 0, -1, "", "", 0.0F, 0.0F);
		}
		Vec3 loc = hr.getLocation();
		double lx = loc != null && Double.isFinite(loc.x) ? loc.x : 0.0;
		double ly = loc != null && Double.isFinite(loc.y) ? loc.y : 0.0;
		double lz = loc != null && Double.isFinite(loc.z) ? loc.z : 0.0;
		if (hr instanceof BlockHitResult bhr) {
			BlockPos bp = bhr.getBlockPos();
			int bx = bp != null ? bp.getX() : 0;
			int by = bp != null ? bp.getY() : 0;
			int bz = bp != null ? bp.getZ() : 0;
			Direction dir = bhr.getDirection();
			String face = dir != null ? dir.getName() : "up";
			String blockId = "minecraft:air";
			int stateId = 0;
			if (bp != null && mc.level.hasChunk(bx >> 4, bz >> 4)) {
				BlockState st = mc.level.getBlockState(bp);
				if (st != null) {
					blockId = blockIdString(st);
					stateId = Block.getId(st);
				}
			}
			return jsMakeHitResult("BLOCK", lx, ly, lz, bx, by, bz, face, bhr.isInside(), blockId, stateId, -1, "", "", 0.0F, 0.0F);
		}
		if (hr instanceof EntityHitResult ehr) {
			Entity e = ehr.getEntity();
			if (e == null) {
				e = mc.crosshairPickEntity;
			}
			if (e == null) {
				return jsMakeHitResult("MISS", lx, ly, lz, 0, 0, 0, "up", false, "", 0, -1, "", "", 0.0F, 0.0F);
			}
			String entityType = entityTypeIdString(e.getType());
			String entityName = "";
			try {
				if (e.getName() != null) {
					entityName = e.getName().getString();
				}
			} catch (Throwable ignored) {
			}
			float hp = 0.0F;
			float maxHp = 0.0F;
			if (e instanceof LivingEntity le) {
				hp = Float.isFinite(le.getHealth()) ? le.getHealth() : 0.0F;
				maxHp = Float.isFinite(le.getMaxHealth()) ? le.getMaxHealth() : 0.0F;
			}
			return jsMakeHitResult("ENTITY", lx, ly, lz, 0, 0, 0, "up", false, "", 0, e.getId(), entityType, entityName, hp, maxHp);
		}
		return jsMakeHitResult("MISS", lx, ly, lz, 0, 0, 0, "up", false, "", 0, -1, "", "", 0.0F, 0.0F);
	}

	private static JSObject getActiveEffects() {
		JSObject arr = jsNewArray();
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.player == null) {
			return arr;
		}
		Collection<MobEffectInstance> effects = mc.player.getActiveEffects();
		if (effects == null || effects.isEmpty()) {
			return arr;
		}
		for (MobEffectInstance inst : effects) {
			if (inst == null) {
				continue;
			}
			Holder<MobEffect> holder = inst.getEffect();
			MobEffect effect = holder != null ? holder.value() : null;
			String id = mobEffectIdString(holder);
			String name = id;
			int color = 0xFFFFFF;
			String category = "neutral";
			boolean beneficial = false;
			boolean harmful = false;
			if (effect != null) {
				try {
					Component dn = effect.getDisplayName();
					if (dn != null) {
						name = dn.getString();
					}
				} catch (Throwable ignored) {
				}
				color = effect.getColor() & 0xFFFFFF;
				MobEffectCategory cat = effect.getCategory();
				if (cat != null) {
					category = cat.name().toLowerCase(Locale.ROOT);
					beneficial = cat == MobEffectCategory.BENEFICIAL;
					harmful = cat == MobEffectCategory.HARMFUL;
				}
			}
			String descId = inst.getDescriptionId() != null ? inst.getDescriptionId() : "";
			int flags = 0;
			if (inst.isInfiniteDuration()) {
				flags |= 1;
			}
			if (inst.isAmbient()) {
				flags |= 2;
			}
			if (inst.isVisible()) {
				flags |= 4;
			}
			if (inst.showIcon()) {
				flags |= 8;
			}
			if (beneficial) {
				flags |= 16;
			}
			if (harmful) {
				flags |= 32;
			}
			jsPushEffect(arr, id, name, descId, inst.getAmplifier(), inst.getDuration(), color, category, flags);
		}
		return arr;
	}

	private static JSObject makeItemObj(final int slot, final ItemStack stack, final boolean includeContainer) {
		if (stack == null || stack.isEmpty()) {
			return null;
		}
		String id = itemIdString(stack.getItem());
		String name = "";
		try {
			Component hn = stack.getHoverName();
			if (hn != null) {
				name = hn.getString();
			}
		} catch (Throwable ignored) {
		}
		FoodProperties fp = null;
		try {
			fp = stack.get(DataComponents.FOOD);
		} catch (Throwable ignored) {
		}
		boolean isFood = fp != null;
		int nutrition = isFood ? fp.nutrition() : 0;
		float saturation = isFood && Float.isFinite(fp.saturation()) ? fp.saturation() : 0.0F;
		boolean canAlwaysEat = isFood && fp.canAlwaysEat();

		JSObject containerItems = null;
		if (includeContainer) {
			try {
				ItemContainerContents contents = stack.get(DataComponents.CONTAINER);
				if (contents != null) {
					JSObject cArr = null;
					int subIdx = 0;
					for (ItemStackTemplate tpl : contents.nonEmptyItems()) {
						if (tpl == null) {
							continue;
						}
						if (cArr == null) {
							cArr = jsNewArray();
						}
						Item subItem = tpl.item() != null ? tpl.item().value() : null;
						String subId = itemIdString(subItem);
						jsPushContainerSubItem(cArr, subIdx++, subId, tpl.count());
						if (subIdx >= MAX_CONTAINER_SLOTS) {
							break;
						}
					}
					containerItems = cArr;
				}
			} catch (Throwable ignored) {
			}
			if (containerItems == null) {
				try {
					BundleContents bundle = stack.get(DataComponents.BUNDLE_CONTENTS);
					if (bundle != null && !bundle.isEmpty()) {
						List<ItemStackTemplate> bItems = bundle.items();
						if (bItems != null && !bItems.isEmpty()) {
							JSObject bArr = jsNewArray();
							int limit = Math.min(bItems.size(), MAX_CONTAINER_SLOTS);
							for (int i = 0; i < limit; i++) {
								ItemStackTemplate tpl = bItems.get(i);
								if (tpl == null) {
									continue;
								}
								Item subItem = tpl.item() != null ? tpl.item().value() : null;
								jsPushContainerSubItem(bArr, i, itemIdString(subItem), tpl.count());
							}
							containerItems = bArr;
						}
					}
				} catch (Throwable ignored) {
				}
			}
		}

		JSObject enchantmentsArr = null;
		try {
			ItemEnchantments enchs = stack.get(DataComponents.ENCHANTMENTS);
			if (enchs == null || enchs.isEmpty()) {
				enchs = stack.get(DataComponents.STORED_ENCHANTMENTS);
			}
			if (enchs != null && !enchs.isEmpty()) {
				enchantmentsArr = jsNewArray();
				for (Object2IntMap.Entry<Holder<Enchantment>> entry : enchs.entrySet()) {
					if (entry != null && entry.getKey() != null) {
						jsPushEnchantment(enchantmentsArr, enchantmentIdString(entry.getKey()), entry.getIntValue());
					}
				}
			}
		} catch (Throwable ignored) {
		}

		JSObject loreArr = null;
		try {
			ItemLore itemLore = stack.get(DataComponents.LORE);
			if (itemLore != null && itemLore.lines() != null && !itemLore.lines().isEmpty()) {
				loreArr = jsNewArray();
				List<Component> lines = itemLore.lines();
				for (int i = 0; i < lines.size(); i++) {
					Component c = lines.get(i);
					jsPushString(loreArr, c != null ? c.getString() : "");
				}
			}
		} catch (Throwable ignored) {
		}

		int flags = 0;
		if (stack.isEnchanted()) {
			flags |= 1;
		}
		if (isFood) {
			flags |= 2;
		}
		if (canAlwaysEat) {
			flags |= 4;
		}
		return jsMakeItemObj(
			slot, id, stack.getCount(), stack.getMaxStackSize(),
			stack.getDamageValue(), stack.getMaxDamage(),
			name, flags, nutrition, saturation, containerItems, enchantmentsArr, loreArr);
	}

	/**
	 * Build a rich JS tooltip metadata object from live MC 26.3 {@link DataComponents}
	 * ({@code CUSTOM_NAME}, {@code ENCHANTMENTS}, {@code STORED_ENCHANTMENTS}, {@code CONTAINER},
	 * {@code BUNDLE_CONTENTS}, {@code FOOD}, {@code LORE}) for {@code WebMods.onTooltipRender}.
	 * Returns {@code null} for plain items so there is zero allocation overhead on normal hovers.
	 */
	static JSObject buildTooltipMeta(final ItemStack stack) {
		if (stack == null || stack.isEmpty()) {
			return null;
		}
		String customName = null;
		try {
			Component cn = stack.get(DataComponents.CUSTOM_NAME);
			if (cn != null) {
				String s = cn.getString();
				if (s != null && !s.isEmpty()) {
					customName = s;
				}
			}
		} catch (Throwable ignored) {
		}

		JSObject enchMap = null;
		try {
			ItemEnchantments enchs = stack.get(DataComponents.ENCHANTMENTS);
			if (enchs != null && !enchs.isEmpty()) {
				enchMap = jsNewObj();
				for (Object2IntMap.Entry<Holder<Enchantment>> entry : enchs.entrySet()) {
					if (entry != null && entry.getKey() != null) {
						jsSetIntProp(enchMap, enchantmentIdString(entry.getKey()), entry.getIntValue());
					}
				}
			}
		} catch (Throwable ignored) {
		}

		JSObject storedEnchMap = null;
		try {
			ItemEnchantments stored = stack.get(DataComponents.STORED_ENCHANTMENTS);
			if (stored != null && !stored.isEmpty()) {
				storedEnchMap = jsNewObj();
				for (Object2IntMap.Entry<Holder<Enchantment>> entry : stored.entrySet()) {
					if (entry != null && entry.getKey() != null) {
						jsSetIntProp(storedEnchMap, enchantmentIdString(entry.getKey()), entry.getIntValue());
					}
				}
			}
		} catch (Throwable ignored) {
		}

		JSObject containerArr = null;
		try {
			ItemContainerContents contents = stack.get(DataComponents.CONTAINER);
			if (contents != null) {
				int subIdx = 0;
				for (ItemStackTemplate tpl : contents.nonEmptyItems()) {
					if (tpl == null) {
						continue;
					}
					if (containerArr == null) {
						containerArr = jsNewArray();
					}
					Item subItem = tpl.item() != null ? tpl.item().value() : null;
					jsPushContainerSubItem(containerArr, subIdx++, itemIdString(subItem), tpl.count());
					if (subIdx >= MAX_CONTAINER_SLOTS) {
						break;
					}
				}
			}
		} catch (Throwable ignored) {
		}

		JSObject bundleArr = null;
		try {
			BundleContents bundle = stack.get(DataComponents.BUNDLE_CONTENTS);
			if (bundle != null && !bundle.isEmpty()) {
				List<ItemStackTemplate> bItems = bundle.items();
				if (bItems != null && !bItems.isEmpty()) {
					bundleArr = jsNewArray();
					int limit = Math.min(bItems.size(), MAX_CONTAINER_SLOTS);
					for (int i = 0; i < limit; i++) {
						ItemStackTemplate tpl = bItems.get(i);
						if (tpl == null) {
							continue;
						}
						Item subItem = tpl.item() != null ? tpl.item().value() : null;
						jsPushContainerSubItem(bundleArr, i, itemIdString(subItem), tpl.count());
					}
				}
			}
		} catch (Throwable ignored) {
		}

		JSObject foodObj = null;
		try {
			FoodProperties fp = stack.get(DataComponents.FOOD);
			if (fp != null) {
				float sat = Float.isFinite(fp.saturation()) ? fp.saturation() : 0.0F;
				foodObj = jsMakeFoodObj(fp.nutrition(), sat, fp.canAlwaysEat());
			}
		} catch (Throwable ignored) {
		}

		JSObject loreArr = null;
		try {
			ItemLore itemLore = stack.get(DataComponents.LORE);
			if (itemLore != null && itemLore.lines() != null && !itemLore.lines().isEmpty()) {
				loreArr = jsNewArray();
				List<Component> lines = itemLore.lines();
				for (int i = 0; i < lines.size(); i++) {
					Component c = lines.get(i);
					jsPushString(loreArr, c != null ? c.getString() : "");
				}
			}
		} catch (Throwable ignored) {
		}

		if (customName == null && enchMap == null && storedEnchMap == null
				&& containerArr == null && bundleArr == null && foodObj == null && loreArr == null) {
			return null;
		}
		return jsMakeTooltipMeta(customName, enchMap, storedEnchMap, containerArr, bundleArr, foodObj, loreArr);
	}

	private static JSObject getInventorySlots() {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.player == null) {
			return null;
		}
		LocalPlayer player = mc.player;
		Inventory inv = player.getInventory();
		if (inv == null) {
			return null;
		}
		JSObject itemsArr = jsNewArray();
		int invSize = Math.min(inv.getContainerSize(), MAX_CONTAINER_SLOTS);
		for (int i = 0; i < invSize; i++) {
			ItemStack st = inv.getItem(i);
			if (st != null && !st.isEmpty()) {
				JSObject itemObj = makeItemObj(i, st, true);
				if (itemObj != null) {
					jsPushObj(itemsArr, itemObj);
				}
			}
		}
		AbstractContainerMenu menu = player.containerMenu;
		JSObject carriedObj = null;
		JSObject menuSlotsArr = null;
		if (menu != null) {
			ItemStack carried = menu.getCarried();
			if (carried != null && !carried.isEmpty()) {
				carriedObj = makeItemObj(-1, carried, true);
			}
			if (menu != player.inventoryMenu && menu.slots != null) {
				menuSlotsArr = jsNewArray();
				int slotCount = Math.min(menu.slots.size(), 96);
				for (int i = 0; i < slotCount; i++) {
					Slot s = menu.slots.get(i);
					if (s != null) {
						ItemStack st = s.getItem();
						if (st != null && !st.isEmpty()) {
							JSObject itemObj = makeItemObj(i, st, true);
							if (itemObj != null) {
								jsPushObj(menuSlotsArr, itemObj);
							}
						}
					}
				}
			}
		}
		return jsMakeInventoryObj(inv.getSelectedSlot(), carriedObj, itemsArr, menuSlotsArr);
	}

	private static JSObject getBlockEntityInfo(final int x, final int y, final int z) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) {
			return null;
		}
		ClientLevel level = mc.level;
		if (!level.hasChunk(x >> 4, z >> 4)) {
			return null;
		}
		BlockEntity be = level.getBlockEntity(posBuf().set(x, y, z));
		if (be == null) {
			return null;
		}
		String type = blockEntityTypeIdString(be.getType());
		String customName = "";
		if (be instanceof Nameable nameable) {
			try {
				Component cn = nameable.getCustomName();
				if (cn != null) {
					customName = cn.getString();
				}
			} catch (Throwable ignored) {
			}
		}
		int containerSize = 0;
		JSObject itemsArr = null;
		if (be instanceof Container cont) {
			containerSize = cont.getContainerSize();
			itemsArr = jsNewArray();
			int limit = Math.min(containerSize, MAX_CONTAINER_SLOTS);
			for (int i = 0; i < limit; i++) {
				ItemStack st = cont.getItem(i);
				if (st != null && !st.isEmpty()) {
					JSObject itemObj = makeItemObj(i, st, false);
					if (itemObj != null) {
						jsPushObj(itemsArr, itemObj);
					}
				}
			}
		}
		JSObject frontText = null;
		JSObject backText = null;
		if (be instanceof SignBlockEntity sbe) {
			frontText = readSignText(sbe.getText(SignTextSlot.FRONT));
			backText = readSignText(sbe.getText(SignTextSlot.BACK));
		}
		return jsMakeBlockEntityObj(type, x, y, z, customName, containerSize, itemsArr, frontText, backText);
	}

	private static JSObject readSignText(final SignText signText) {
		if (signText == null) {
			return null;
		}
		List<Component> msgs = signText.getMessages(false);
		if (msgs == null) {
			return null;
		}
		JSObject arr = jsNewArray();
		for (int i = 0; i < msgs.size(); i++) {
			Component c = msgs.get(i);
			jsPushString(arr, c != null ? c.getString() : "");
		}
		return arr;
	}

	private static Int8Array readResourceInt8(final String namespace, final String path) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || namespace == null || path == null || namespace.isEmpty() || path.isEmpty()) {
			return null;
		}
		Identifier id = Identifier.tryBuild(namespace, path);
		if (id == null) {
			return null;
		}
		ResourceManager rm = mc.getResourceManager();
		if (rm == null) {
			return null;
		}
		Optional<Resource> opt;
		try {
			opt = rm.getResource(id);
		} catch (Throwable ignored) {
			return null;
		}
		if (opt == null || opt.isEmpty()) {
			return null;
		}
		try (InputStream in = opt.get().open()) {
			ByteArrayOutputStream baos = new ByteArrayOutputStream(4096);
			byte[] buf = new byte[8192];
			int total = 0;
			int n;
			while ((n = in.read(buf)) > 0) {
				total += n;
				if (total > MAX_RESOURCE_BYTES) {
					return null;
				}
				baos.write(buf, 0, n);
			}
			return Int8Array.copyFromJavaArray(baos.toByteArray());
		} catch (Throwable ignored) {
			return null;
		}
	}

	private static boolean playSound(
			final String soundId, final float volume, final float pitch,
			final double x, final double y, final double z) {
		if (soundId == null || soundId.isEmpty()) {
			return false;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) {
			return false;
		}
		SoundManager sm = mc.getSoundManager();
		if (sm == null) {
			return false;
		}
		try {
			Identifier id = Identifier.tryParse(soundId.trim());
			if (id == null) {
				return false;
			}
			SoundEvent event = BuiltInRegistries.SOUND_EVENT.getValue(id);
			if (event == null) {
				event = SoundEvent.createVariableRangeEvent(id);
			}
			float safeVol = (Float.isFinite(volume) && volume >= 0.0F) ? Math.min(volume, 16.0F) : 1.0F;
			float safePitch = (Float.isFinite(pitch) && pitch > 0.0F) ? Math.max(0.1F, Math.min(pitch, 4.0F)) : 1.0F;
			if (Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z)) {
				if (soundRandom == null) {
					soundRandom = RandomSource.create();
				}
				sm.play(new SimpleSoundInstance(event, SoundSource.MASTER, safeVol, safePitch, soundRandom, x, y, z));
			} else {
				sm.play(SimpleSoundInstance.forUI(event, safePitch, safeVol));
			}
			return true;
		} catch (Throwable ignored) {
			return false;
		}
	}

	private static boolean spawnParticle(
			final String particleId,
			final double x, final double y, final double z,
			final double vx, final double vy, final double vz) {
		if (particleId == null || particleId.isEmpty()) {
			return false;
		}
		if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
			return false;
		}
		Minecraft mc = Minecraft.getInstance();
		ClientLevel level = mc != null ? mc.level : null;
		if (level == null) {
			return false;
		}
		try {
			Identifier id = Identifier.tryParse(particleId.trim());
			if (id == null) {
				return false;
			}
			ParticleType<?> type = BuiltInRegistries.PARTICLE_TYPE.getValue(id);
			ParticleOptions options = null;
			if (type instanceof ParticleOptions opts) {
				options = opts;
			} else if ("minecraft:dust".equals(id.toString())) {
				options = DustParticleOptions.REDSTONE;
			}
			if (options == null) {
				return false;
			}
			double safeVx = Double.isFinite(vx) ? vx : 0.0;
			double safeVy = Double.isFinite(vy) ? vy : 0.0;
			double safeVz = Double.isFinite(vz) ? vz : 0.0;
			level.addParticle(options, x, y, z, safeVx, safeVy, safeVz);
			return true;
		} catch (Throwable ignored) {
			return false;
		}
	}

	private static JSObject getPlayerList() {
		JSObject arr = jsNewArray();
		Minecraft mc = Minecraft.getInstance();
		ClientPacketListener conn = mc != null ? mc.getConnection() : null;
		if (conn == null) {
			return arr;
		}
		Collection<PlayerInfo> online = conn.getOnlinePlayers();
		if (online == null || online.isEmpty()) {
			return arr;
		}
		Collection<PlayerInfo> listedColl = conn.getListedOnlinePlayers();
		Set<PlayerInfo> listedSet = (listedColl != null && !listedColl.isEmpty()) ? new HashSet<>(listedColl) : null;
		for (PlayerInfo info : online) {
			if (info == null) {
				continue;
			}
			GameProfile prof = info.getProfile();
			String uuid = (prof != null && prof.id() != null) ? prof.id().toString() : "";
			String name = (prof != null && prof.name() != null) ? prof.name() : "";
			Component tabDisp = info.getTabListDisplayName();
			String displayName = tabDisp != null ? tabDisp.getString() : name;
			int latency = info.getLatency();
			GameType gm = info.getGameMode();
			String gameMode = gm != null ? gm.getName() : "survival";
			PlayerTeam team = info.getTeam();
			String teamName = (team != null && team.getName() != null) ? team.getName() : "";
			boolean listed = listedSet != null && listedSet.contains(info);
			jsPushPlayerInfo(arr, uuid, name, displayName, latency, gameMode, teamName, listed);
		}
		return arr;
	}

	private static JSObject getScoreboard() {
		Minecraft mc = Minecraft.getInstance();
		ClientLevel level = mc != null ? mc.level : null;
		if (level == null) {
			return null;
		}
		Scoreboard sb = level.getScoreboard();
		if (sb == null) {
			return null;
		}
		Objective obj = sb.getDisplayObjective(DisplaySlot.SIDEBAR);
		if (obj == null) {
			return null;
		}
		String objName = obj.getName() != null ? obj.getName() : "";
		Component titleComp = obj.getDisplayName();
		String title = titleComp != null ? titleComp.getString() : objName;
		Collection<PlayerScoreEntry> rawEntries = sb.listPlayerScores(obj);
		JSObject scoresArr = jsNewArray();
		if (rawEntries != null && !rawEntries.isEmpty()) {
			List<PlayerScoreEntry> visible = new ArrayList<>(rawEntries.size());
			for (PlayerScoreEntry e : rawEntries) {
				if (e != null && !e.isHidden()) {
					visible.add(e);
				}
			}
			visible.sort((a, b) -> {
				int cmp = Integer.compare(b.value(), a.value());
				if (cmp != 0) {
					return cmp;
				}
				String oa = a.owner() != null ? a.owner() : "";
				String ob = b.owner() != null ? b.owner() : "";
				return oa.compareToIgnoreCase(ob);
			});
			int limit = Math.min(visible.size(), 32);
			for (int i = 0; i < limit; i++) {
				PlayerScoreEntry e = visible.get(i);
				String owner = e.owner() != null ? e.owner() : "";
				Component disp = e.display();
				String displayName;
				if (disp != null) {
					displayName = disp.getString();
				} else {
					PlayerTeam team = sb.getPlayersTeam(owner);
					displayName = team != null
						? PlayerTeam.formatNameForTeam(team, Component.literal(owner)).getString()
						: owner;
				}
				jsPushScoreEntry(scoresArr, owner, displayName, e.value());
			}
		}
		return jsMakeScoreboard(objName, title, scoresArr);
	}

	// TeaVM JSO Functors & Strict-ES5 @JSBody helpers

	@JSFunctor
	private interface TwoIntToBool extends JSObject {
		boolean call(int a, int b);
	}

	@JSFunctor
	private interface ThreeIntToInt extends JSObject {
		int call(int a, int b, int c);
	}

	@JSFunctor
	private interface TwoIntToObj extends JSObject {
		JSObject call(int a, int b);
	}

	@JSFunctor
	private interface ThreeIntToObj extends JSObject {
		JSObject call(int a, int b, int c);
	}

	@JSFunctor
	private interface TwoIntToInt32 extends JSObject {
		Int32Array call(int a, int b);
	}

	@JSFunctor
	private interface ThreeIntToInt32 extends JSObject {
		Int32Array call(int a, int b, int c);
	}

	@JSFunctor
	private interface IntToObj extends JSObject {
		JSObject call(int a);
	}

	@JSFunctor
	private interface ThreeIntBoolToInt8 extends JSObject {
		Int8Array call(int a, int b, int c, boolean d);
	}

	@JSFunctor
	private interface DoubleToObj extends JSObject {
		JSObject call(double a);
	}

	@JSFunctor
	private interface VoidToObj extends JSObject {
		JSObject call();
	}

	@JSFunctor
	private interface TwoStringToInt8 extends JSObject {
		Int8Array call(String a, String b);
	}

	@JSFunctor
	private interface PlaySoundFn extends JSObject {
		boolean call(String soundId, float volume, float pitch, double x, double y, double z);
	}

	@JSFunctor
	private interface SpawnParticleFn extends JSObject {
		boolean call(String particleId, double x, double y, double z, double vx, double vy, double vz);
	}

	@JSBody(script = "return [];")
	private static native JSObject jsNewArray();

	@JSBody(script = "return {};")
	private static native JSObject jsNewObj();

	@JSBody(params = {"obj", "k", "v"}, script = "obj[k] = v | 0;")
	private static native void jsSetIntProp(JSObject obj, String k, int v);

	@JSBody(params = {"nutrition", "saturation", "canAlwaysEat"},
		script = "return { nutrition: nutrition | 0, saturation: saturation, canAlwaysEat: !!canAlwaysEat };")
	private static native JSObject jsMakeFoodObj(int nutrition, float saturation, boolean canAlwaysEat);

	@JSBody(params = {"customName", "enchantments", "storedEnchantments", "containerItems", "bundleItems", "food", "lore"},
		script = ""
		+ "var m = {};"
		+ "if (customName !== null && customName !== undefined) { m.customName = customName; }"
		+ "if (enchantments) { m.enchantments = enchantments; }"
		+ "if (storedEnchantments) { m.storedEnchantments = storedEnchantments; }"
		+ "if (containerItems) { m.containerItems = containerItems; }"
		+ "if (bundleItems) { m.bundleItems = bundleItems; }"
		+ "if (food) { m.food = food; }"
		+ "if (lore) { m.lore = lore; }"
		+ "return m;")
	private static native JSObject jsMakeTooltipMeta(
			String customName, JSObject enchantments, JSObject storedEnchantments,
			JSObject containerItems, JSObject bundleItems, JSObject food, JSObject lore);

	@JSBody(params = {"arr", "s"}, script = "arr.push(s);")
	private static native void jsPushString(JSObject arr, String s);

	@JSBody(params = {"arr", "obj"}, script = "arr.push(obj);")
	private static native void jsPushObj(JSObject arr, JSObject obj);

	@JSBody(params = {"single", "palette", "colors", "climate", "indices"},
		script = ""
		+ "var u8 = indices ? new Uint8Array(indices.buffer, indices.byteOffset, indices.byteLength) : null;"
		+ "return { single: !!single, palette: palette, colors: colors, climate: climate, indices: u8 };")
	private static native JSObject jsMakeBiomeBatch(
			boolean single, JSObject palette, Int32Array colors, Int32Array climate, Int8Array indices);

	@JSBody(params = {
			"id", "stateId", "mapColor", "mapColorId",
			"air", "fluid", "water", "solid",
			"lightBlock", "lightSky", "lightDampening", "lightEmission", "topY"},
		script = ""
		+ "return {"
		+ "  id: id, blockId: id, stateId: stateId | 0, mapColor: mapColor | 0, mapColorId: mapColorId | 0,"
		+ "  air: !!air, isAir: !!air, fluid: !!fluid, isLiquid: !!fluid, water: !!water, isWater: !!water,"
		+ "  solid: !!solid, isSolid: !!solid,"
		+ "  lightBlock: lightBlock | 0, lightSky: lightSky | 0,"
		+ "  lightDampening: lightDampening | 0, lightEmission: lightEmission | 0,"
		+ "  topY: topY | 0"
		+ "};")
	private static native JSObject jsMakeBlockAt(
			String id, int stateId, int mapColor, int mapColorId,
			boolean air, boolean fluid, boolean water, boolean solid,
			int lightBlock, int lightSky, int lightDampening, int lightEmission, int topY);

	@JSBody(params = {
			"id", "stateId", "mapColor", "mapColorId",
			"flags", "lightDampening", "lightEmission", "renderShape", "props"},
		script = ""
		+ "var isAir = (flags & 1) !== 0;"
		+ "var isLiquid = (flags & 2) !== 0;"
		+ "var isWater = (flags & 4) !== 0;"
		+ "var isLava = (flags & 8) !== 0;"
		+ "var isIce = (flags & 16) !== 0;"
		+ "var isSolid = (flags & 32) !== 0;"
		+ "var canOcclude = (flags & 64) !== 0;"
		+ "var isGrass = (flags & 128) !== 0;"
		+ "var isFoliage = (flags & 256) !== 0;"
		+ "var fluidEmpty = (flags & 512) !== 0;"
		+ "return {"
		+ "  id: id, blockId: id, stateId: stateId | 0, mapColor: mapColor | 0, mapColorId: mapColorId | 0,"
		+ "  air: isAir, isAir: isAir,"
		+ "  fluid: isLiquid, isLiquid: isLiquid,"
		+ "  water: isWater, isWater: isWater, isLava: isLava, isIce: isIce,"
		+ "  solid: isSolid, isSolid: isSolid,"
		+ "  opaque: canOcclude, canOcclude: canOcclude,"
		+ "  lightDampening: lightDampening | 0, lightEmission: lightEmission | 0,"
		+ "  grass: isGrass, isGrass: isGrass, foliage: isFoliage, isFoliage: isFoliage,"
		+ "  fluidEmpty: fluidEmpty, renderShape: renderShape, props: props || ''"
		+ "};")
	private static native JSObject jsMakeBlockStateMeta(
			String id, int stateId, int mapColor, int mapColorId,
			int flags, int lightDampening, int lightEmission, String renderShape, String props);

	@JSBody(params = {"id", "grassColor", "foliageColor", "waterColor", "dryFoliageColor", "temperature", "downfall"},
		script = ""
		+ "return {"
		+ "  id: id, grassColor: grassColor | 0, foliageColor: foliageColor | 0,"
		+ "  waterColor: waterColor | 0, dryFoliageColor: dryFoliageColor | 0,"
		+ "  temperature: temperature, downfall: downfall"
		+ "};")
	private static native JSObject jsMakeBiomeAt(
			String id, int grassColor, int foliageColor, int waterColor, int dryFoliageColor, float temperature, float downfall);

	@JSBody(params = {"count", "doubles", "ints", "packedStrings"},
		script = ""
		+ "var n = count | 0;"
		+ "var out = new Array(n);"
		+ "var parts = packedStrings.split('\\0');"
		+ "for (var i = 0; i < n; i++) {"
		+ "  var di = i * 13;"
		+ "  var ii = i * 3;"
		+ "  var si = i * 4;"
		+ "  var flags = ints[ii + 2] | 0;"
		+ "  out[i] = {"
		+ "    id: ints[ii] | 0,"
		+ "    type: parts[si] || '',"
		+ "    name: parts[si + 1] || '',"
		+ "    uuid: parts[si + 2] || '',"
		+ "    category: parts[si + 3] || 'misc',"
		+ "    x: doubles[di], y: doubles[di + 1], z: doubles[di + 2],"
		+ "    oldX: doubles[di + 3], oldY: doubles[di + 4], oldZ: doubles[di + 5],"
		+ "    vx: doubles[di + 6], vy: doubles[di + 7], vz: doubles[di + 8],"
		+ "    yaw: doubles[di + 9], pitch: doubles[di + 10],"
		+ "    health: doubles[di + 11], maxHealth: doubles[di + 12],"
		+ "    teamColor: ints[ii + 1] | 0,"
		+ "    isPlayer: (flags & 1) !== 0,"
		+ "    isLocalPlayer: (flags & 2) !== 0,"
		+ "    isLiving: (flags & 4) !== 0,"
		+ "    isHostile: (flags & 8) !== 0,"
		+ "    isItem: (flags & 16) !== 0,"
		+ "    isInvisible: (flags & 32) !== 0,"
		+ "    isAlive: (flags & 64) !== 0,"
		+ "    isCrouching: (flags & 128) !== 0,"
		+ "    isGlowing: (flags & 256) !== 0,"
		+ "    isBaby: (flags & 512) !== 0,"
		+ "    hasCustomName: (flags & 1024) !== 0"
		+ "  };"
		+ "}"
		+ "return out;")
	private static native JSObject jsUnpackEntities(int count, Float64Array doubles, Int32Array ints, String packedStrings);

	@JSBody(params = {
			"inWorld", "isSingleplayer", "levelName", "serverIp", "serverName", "dimension",
			"minY", "height", "maxY", "seaLevel",
			"spawnX", "spawnY", "spawnZ",
			"minSectionY", "sectionsCount",
			"hasSkyLight", "hasCeiling", "coordinateScale", "ambientLight", "skyDarken",
			"dayTime", "gameTime", "isFlat", "hardcore", "difficultyOrd", "difficultyLocked"},
		script = ""
		+ "return {"
		+ "  inWorld: !!inWorld, isSingleplayer: !!isSingleplayer,"
		+ "  levelName: levelName, serverIp: serverIp, serverName: serverName, dimension: dimension,"
		+ "  minY: minY | 0, height: height | 0, maxY: maxY | 0, seaLevel: seaLevel | 0,"
		+ "  spawnX: spawnX | 0, spawnY: spawnY | 0, spawnZ: spawnZ | 0,"
		+ "  minSectionY: minSectionY | 0, sectionsCount: sectionsCount | 0,"
		+ "  hasSkyLight: !!hasSkyLight, hasCeiling: !!hasCeiling,"
		+ "  coordinateScale: coordinateScale, ambientLight: ambientLight, skyDarken: skyDarken | 0,"
		+ "  dayTime: dayTime, gameTime: gameTime, isFlat: !!isFlat,"
		+ "  hardcore: !!hardcore, difficultyOrd: difficultyOrd | 0, difficultyLocked: !!difficultyLocked"
		+ "};")
	private static native JSObject jsMakeWorldMeta(
			boolean inWorld, boolean isSingleplayer, String levelName, String serverIp, String serverName, String dimension,
			int minY, int height, int maxY, int seaLevel,
			int spawnX, int spawnY, int spawnZ,
			int minSectionY, int sectionsCount,
			boolean hasSkyLight, boolean hasCeiling, double coordinateScale, float ambientLight, int skyDarken,
			double dayTime, double gameTime, boolean isFlat,
			boolean hardcore, int difficultyOrd, boolean difficultyLocked);

	@JSBody(params = {
			"type", "x", "y", "z", "blockX", "blockY", "blockZ", "face", "inside",
			"blockId", "stateId", "entityId", "entityType", "entityName", "entityHealth", "entityMaxHealth"},
		script = ""
		+ "return {"
		+ "  type: type, x: x, y: y, z: z,"
		+ "  blockX: blockX | 0, blockY: blockY | 0, blockZ: blockZ | 0,"
		+ "  face: face, inside: !!inside,"
		+ "  blockId: blockId, stateId: stateId | 0,"
		+ "  entityId: entityId | 0, entityType: entityType, entityName: entityName,"
		+ "  entityHealth: entityHealth, entityMaxHealth: entityMaxHealth"
		+ "};")
	private static native JSObject jsMakeHitResult(
			String type, double x, double y, double z, int blockX, int blockY, int blockZ, String face, boolean inside,
			String blockId, int stateId, int entityId, String entityType, String entityName, float entityHealth, float entityMaxHealth);

	@JSBody(params = {"arr", "id", "name", "descriptionId", "amplifier", "duration", "color", "category", "flags"},
		script = ""
		+ "arr.push({"
		+ "  id: id, name: name, descriptionId: descriptionId,"
		+ "  amplifier: amplifier | 0, duration: duration | 0, color: color | 0, category: category,"
		+ "  infinite: (flags & 1) !== 0,"
		+ "  ambient: (flags & 2) !== 0,"
		+ "  showParticles: (flags & 4) !== 0,"
		+ "  showIcon: (flags & 8) !== 0,"
		+ "  beneficial: (flags & 16) !== 0,"
		+ "  harmful: (flags & 32) !== 0"
		+ "});")
	private static native void jsPushEffect(
			JSObject arr, String id, String name, String descriptionId,
			int amplifier, int duration, int color, String category, int flags);

	@JSBody(params = {"arr", "id", "level"},
		script = "arr.push({ id: id, level: level | 0 });")
	private static native void jsPushEnchantment(JSObject arr, String id, int level);

	@JSBody(params = {"arr", "slot", "id", "count"},
		script = "arr.push({ slot: slot | 0, id: id, count: count | 0 });")
	private static native void jsPushContainerSubItem(JSObject arr, int slot, String id, int count);

	@JSBody(params = {
			"slot", "id", "count", "maxStack", "damage", "maxDamage",
			"name", "flags", "nutrition", "saturation", "containerItems", "enchantments", "lore"},
		script = ""
		+ "return {"
		+ "  slot: slot | 0, id: id, count: count | 0, maxStack: maxStack | 0,"
		+ "  damage: damage | 0, maxDamage: maxDamage | 0, name: name,"
		+ "  enchanted: (flags & 1) !== 0,"
		+ "  food: (flags & 2) !== 0,"
		+ "  canAlwaysEat: (flags & 4) !== 0,"
		+ "  nutrition: nutrition | 0, saturation: saturation,"
		+ "  containerItems: containerItems,"
		+ "  enchantments: enchantments,"
		+ "  lore: lore"
		+ "};")
	private static native JSObject jsMakeItemObj(
			int slot, String id, int count, int maxStack, int damage, int maxDamage,
			String name, int flags, int nutrition, float saturation, JSObject containerItems, JSObject enchantments, JSObject lore);

	@JSBody(params = {"selectedSlot", "carried", "items", "menuSlots"},
		script = "return { selectedSlot: selectedSlot | 0, carried: carried, items: items, menuSlots: menuSlots };")
	private static native JSObject jsMakeInventoryObj(int selectedSlot, JSObject carried, JSObject items, JSObject menuSlots);

	@JSBody(params = {"type", "x", "y", "z", "customName", "containerSize", "items", "frontText", "backText"},
		script = ""
		+ "return {"
		+ "  type: type, x: x | 0, y: y | 0, z: z | 0,"
		+ "  customName: customName, containerSize: containerSize | 0,"
		+ "  items: items, frontText: frontText, backText: backText"
		+ "};")
	private static native JSObject jsMakeBlockEntityObj(
			String type, int x, int y, int z, String customName, int containerSize,
			JSObject items, JSObject frontText, JSObject backText);

	@JSBody(params = {
			"fnIsChunkLoaded", "fnGetHeight", "fnGetLightAt", "fnGetBlockAt",
			"fnReadChunkSurface", "fnGetChunkSectionBlockIds", "fnGetChunkSectionMapColors",
			"fnGetBlockStateMeta", "fnGetChunkHeightmap", "fnGetChunkLightSection",
			"fnGetBiomeAt", "fnGetChunkBiomes", "fnGetChunkSectionBiomes",
			"fnGetNearbyEntities", "fnGetWorldMeta", "fnReadResourceInt8"},
		script = ""
		+ "var api = window.EaglerMods;"
		+ "if (!api) { return; }"
		+ "function parseHmType(v) {"
		+ "  if (typeof v === 'string') {"
		+ "    var u = v.toUpperCase();"
		+ "    if (u === 'MOTION_BLOCKING') { return 1; }"
		+ "    if (u === 'MOTION_BLOCKING_NO_LEAVES') { return 2; }"
		+ "    if (u === 'OCEAN_FLOOR' || u === 'OCEAN_FLOOR_WG') { return 3; }"
		+ "    return 0;"
		+ "  }"
		+ "  if (typeof v === 'number') { return v | 0; }"
		+ "  return v ? 1 : 0;"
		+ "}"
		+ "api.isChunkLoaded = function(cx, cz) {"
		+ "  return !!fnIsChunkLoaded(cx | 0, cz | 0);"
		+ "};"
		+ "api.getHeight = function(x, z, motionBlocking) {"
		+ "  return fnGetHeight(Math.floor(Number(x) || 0) | 0, Math.floor(Number(z) || 0) | 0, parseHmType(motionBlocking)) | 0;"
		+ "};"
		+ "api.getLightAt = function(x, y, z) {"
		+ "  return fnGetLightAt(Math.floor(Number(x) || 0) | 0, Math.floor(Number(y) || 0) | 0, Math.floor(Number(z) || 0) | 0) | 0;"
		+ "};"
		+ "api.getBlockAt = function(x, y, z) {"
		+ "  return fnGetBlockAt(Math.floor(Number(x) || 0) | 0, Math.floor(Number(y) || 0) | 0, Math.floor(Number(z) || 0) | 0);"
		+ "};"
		+ "api.readChunkSurface = function(cx, cz) {"
		+ "  return fnReadChunkSurface(cx | 0, cz | 0);"
		+ "};"
		+ "api.getChunkSectionBlockIds = function(cx, sectionY, cz) {"
		+ "  return fnGetChunkSectionBlockIds(cx | 0, sectionY | 0, cz | 0);"
		+ "};"
		+ "api.getChunkSectionMapColors = function(cx, sectionY, cz) {"
		+ "  return fnGetChunkSectionMapColors(cx | 0, sectionY | 0, cz | 0);"
		+ "};"
		+ "api.getBlockStateMeta = function(stateId) {"
		+ "  return fnGetBlockStateMeta(stateId | 0);"
		+ "};"
		+ "api.getChunkHeightmap = function(cx, cz, type) {"
		+ "  return fnGetChunkHeightmap(cx | 0, cz | 0, parseHmType(type));"
		+ "};"
		+ "api.getChunkLightSection = function(cx, sectionY, cz, isSky) {"
		+ "  var raw = fnGetChunkLightSection(cx | 0, sectionY | 0, cz | 0, !!isSky);"
		+ "  if (!raw) { return null; }"
		+ "  return new Uint8Array(raw.buffer, raw.byteOffset, raw.byteLength);"
		+ "};"
		+ "api.getBiomeAt = function(x, y, z) {"
		+ "  return fnGetBiomeAt(Math.floor(Number(x) || 0) | 0, Math.floor(Number(y) || 0) | 0, Math.floor(Number(z) || 0) | 0);"
		+ "};"
		+ "api.getChunkBiomes = function(cx, cz) {"
		+ "  return fnGetChunkBiomes(cx | 0, cz | 0);"
		+ "};"
		+ "api.getChunkSectionBiomes = function(cx, sectionY, cz) {"
		+ "  return fnGetChunkSectionBiomes(cx | 0, sectionY | 0, cz | 0);"
		+ "};"
		+ "api.getNearbyEntities = function(maxDist) {"
		+ "  var d = (maxDist == null) ? 0 : Number(maxDist);"
		+ "  return fnGetNearbyEntities(isFinite(d) && d > 0 ? d : 0);"
		+ "};"
		+ "api.getWorldMeta = function() {"
		+ "  return fnGetWorldMeta();"
		+ "};"
		+ "api.readResourceBytes = function(namespace, path) {"
		+ "  var ns = namespace == null ? '' : String(namespace);"
		+ "  var p = path == null ? '' : String(path);"
		+ "  if (!p && ns.indexOf(':') >= 0) {"
		+ "    var idx = ns.indexOf(':');"
		+ "    p = ns.substring(idx + 1);"
		+ "    ns = ns.substring(0, idx);"
		+ "  }"
		+ "  if (!ns) { ns = 'minecraft'; }"
		+ "  if (!p) { return null; }"
		+ "  var raw = fnReadResourceInt8(ns, p);"
		+ "  if (!raw) { return null; }"
		+ "  return new Uint8Array(raw.buffer, raw.byteOffset, raw.byteLength);"
		+ "};")
	private static native void jsInstallWorldBridge(
			TwoIntToBool fnIsChunkLoaded,
			ThreeIntToInt fnGetHeight,
			ThreeIntToInt fnGetLightAt,
			ThreeIntToObj fnGetBlockAt,
			TwoIntToInt32 fnReadChunkSurface,
			ThreeIntToInt32 fnGetChunkSectionBlockIds,
			ThreeIntToInt32 fnGetChunkSectionMapColors,
			IntToObj fnGetBlockStateMeta,
			ThreeIntToInt32 fnGetChunkHeightmap,
			ThreeIntBoolToInt8 fnGetChunkLightSection,
			ThreeIntToObj fnGetBiomeAt,
			TwoIntToObj fnGetChunkBiomes,
			ThreeIntToObj fnGetChunkSectionBiomes,
			DoubleToObj fnGetNearbyEntities,
			VoidToObj fnGetWorldMeta,
			TwoStringToInt8 fnReadResourceInt8);

	@JSBody(params = {"arr", "uuid", "name", "displayName", "latency", "gameMode", "team", "listed"},
		script = ""
		+ "arr.push({"
		+ "  uuid: uuid, name: name, displayName: displayName,"
		+ "  latency: latency | 0, gameMode: gameMode, team: team, listed: !!listed"
		+ "});")
	private static native void jsPushPlayerInfo(
			JSObject arr, String uuid, String name, String displayName,
			int latency, String gameMode, String team, boolean listed);

	@JSBody(params = {"arr", "owner", "displayName", "value"},
		script = "arr.push({ owner: owner, displayName: displayName, value: value | 0 });")
	private static native void jsPushScoreEntry(JSObject arr, String owner, String displayName, int value);

	@JSBody(params = {"objective", "title", "scores"},
		script = "return { objective: objective, title: title, scores: scores };")
	private static native JSObject jsMakeScoreboard(String objective, String title, JSObject scores);

	@JSBody(params = {"fnGetHitResult", "fnGetActiveEffects", "fnGetInventorySlots", "fnGetBlockEntityInfo"},
		script = ""
		+ "var api = window.EaglerMods;"
		+ "if (!api) { return; }"
		+ "api.getHitResult = function() {"
		+ "  return fnGetHitResult();"
		+ "};"
		+ "api.getActiveEffects = function() {"
		+ "  return fnGetActiveEffects();"
		+ "};"
		+ "api.getInventorySlots = function() {"
		+ "  return fnGetInventorySlots();"
		+ "};"
		+ "api.getBlockEntityInfo = function(x, y, z) {"
		+ "  return fnGetBlockEntityInfo(Math.floor(Number(x) || 0) | 0, Math.floor(Number(y) || 0) | 0, Math.floor(Number(z) || 0) | 0);"
		+ "};")
	private static native void jsInstallPlayerWorldExtras(
			VoidToObj fnGetHitResult,
			VoidToObj fnGetActiveEffects,
			VoidToObj fnGetInventorySlots,
			ThreeIntToObj fnGetBlockEntityInfo);

	@JSBody(params = {"fnPlaySound", "fnSpawnParticle", "fnGetPlayerList", "fnGetScoreboard"},
		script = ""
		+ "var api = window.EaglerMods;"
		+ "if (!api) { return; }"
		+ "api.playSound = function(soundId, volume, pitch, x, y, z) {"
		+ "  var id = soundId == null ? '' : String(soundId);"
		+ "  if (!id) { return false; }"
		+ "  var v = (volume == null) ? 1.0 : Number(volume);"
		+ "  var p = (pitch == null) ? 1.0 : Number(pitch);"
		+ "  var px = (x == null) ? NaN : Number(x);"
		+ "  var py = (y == null) ? NaN : Number(y);"
		+ "  var pz = (z == null) ? NaN : Number(z);"
		+ "  return !!fnPlaySound(id, isFinite(v) ? v : 1.0, isFinite(p) ? p : 1.0, isFinite(px) ? px : NaN, isFinite(py) ? py : NaN, isFinite(pz) ? pz : NaN);"
		+ "};"
		+ "api.spawnParticle = function(particleId, x, y, z, vx, vy, vz) {"
		+ "  var id = particleId == null ? '' : String(particleId);"
		+ "  if (!id) { return false; }"
		+ "  var px = Number(x); var py = Number(y); var pz = Number(z);"
		+ "  if (!isFinite(px) || !isFinite(py) || !isFinite(pz)) { return false; }"
		+ "  var dx = (vx == null) ? 0.0 : Number(vx);"
		+ "  var dy = (vy == null) ? 0.0 : Number(vy);"
		+ "  var dz = (vz == null) ? 0.0 : Number(vz);"
		+ "  return !!fnSpawnParticle(id, px, py, pz, isFinite(dx) ? dx : 0.0, isFinite(dy) ? dy : 0.0, isFinite(dz) ? dz : 0.0);"
		+ "};"
		+ "api.getPlayerList = function() {"
		+ "  return fnGetPlayerList();"
		+ "};"
		+ "api.getScoreboard = function() {"
		+ "  return fnGetScoreboard();"
		+ "};")
	private static native void jsInstallPhase3WorldActions(
			PlaySoundFn fnPlaySound,
			SpawnParticleFn fnSpawnParticle,
			VoidToObj fnGetPlayerList,
			VoidToObj fnGetScoreboard);
}
