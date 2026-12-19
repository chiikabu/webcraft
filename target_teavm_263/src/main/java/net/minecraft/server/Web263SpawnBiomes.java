// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.server;

import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.MobSpawnSettings;

public final class Web263SpawnBiomes {
	public static boolean enabled = true;
	static final long MAX_AGE_TICKS = 200L;
	static final int MAX_ENTRIES = 1024;

	private static MinecraftServer server;
	private static final Map<Level, Web263SpawnBiomes> PER_LEVEL = new IdentityHashMap<>();

	private final IdentityHashMap<Biome, MobSpawnSettings> values = new IdentityHashMap<>();
	private long filledAt = -1L;

	private Web263SpawnBiomes() {
	}

	public static void clear() {
		server = null;
		PER_LEVEL.clear();
	}

	public static MobSpawnSettings naturalMobSpawns(final Level level, final BlockPos pos) {
		if (!enabled || !(level instanceof ServerLevel serverLevel)) {
			return level.environmentAttributes().getValue(EnvironmentAttributes.NATURAL_MOB_SPAWNS, pos);
		}
		if (!serverLevel.hasChunk(pos.getX() >> 4, pos.getZ() >> 4)) {
			return serverLevel.environmentAttributes().getValue(EnvironmentAttributes.NATURAL_MOB_SPAWNS, pos);
		}
		MinecraftServer owner = serverLevel.getServer();
		if (owner != server) {
			PER_LEVEL.clear();
			server = owner;
		}
		Web263SpawnBiomes cache = PER_LEVEL.get(level);
		if (cache == null) {
			cache = new Web263SpawnBiomes();
			PER_LEVEL.put(level, cache);
		}
		return cache.get(serverLevel, pos);
	}

	private MobSpawnSettings get(final ServerLevel level, final BlockPos pos) {
		long now = level.getGameTime();
		if (this.filledAt < 0L || now < this.filledAt || now - this.filledAt >= MAX_AGE_TICKS || this.values.size() >= MAX_ENTRIES) {
			this.values.clear();
			this.filledAt = now;
		}
		Biome biome = level.getBiome(pos).value();
		MobSpawnSettings value = this.values.get(biome);
		if (value == null) {
			value = level.environmentAttributes().getValue(EnvironmentAttributes.NATURAL_MOB_SPAWNS, pos);
			this.values.put(biome, value);
		}
		return value;
	}
}
