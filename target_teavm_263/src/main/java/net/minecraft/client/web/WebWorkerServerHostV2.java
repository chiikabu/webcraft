package net.minecraft.client.web;

import com.mojang.serialization.DataResult;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.TagParser;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.ReloadableResourceManager;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageSources;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.FurnaceResultSlot;
import net.minecraft.world.inventory.ResultSlot;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRule;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.saveddata.WeatherData;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.phys.AABB;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Int8Array;

/**
 * Contract v2 server-worker mod hook router and expanded {@code self.__webcraftServerHost}
 * methods (zero-JSON primitive 20 Hz tick gated by {@code getServerHookBitmask()}, custom
 * payload networking C2S/S2C, blockstate/entity/inventory/effect/NBT/gamerule/time/weather
 * mutations, and auth-vault-safe {@code /config/} VFS helpers).
 */
final class WebWorkerServerHostV2 {

	private static final int MAX_ENTITIES_QUERY = 128;
	private static final int MAX_VFS_FILE_BYTES = 4 * 1024 * 1024;

	private static int lastServerHookEpoch = Integer.MIN_VALUE;
	private static int cachedServerHookMask;
	private static boolean serverHooksActive;

	private WebWorkerServerHostV2() {
	}

	static void installExpandedHost() {
		jsInstallExpandedServerHost(
			WebWorkerServerHostV2::getBlockStateStr,
			WebWorkerServerHostV2::setBlockStateStr,
			WebWorkerServerHostV2::breakBlock,
			WebWorkerServerHostV2::getHeight,
			WebWorkerServerHostV2::spawnEntity,
			WebWorkerServerHostV2::getEntitiesInBoxJson,
			WebWorkerServerHostV2::getEntityJson,
			WebWorkerServerHostV2::damageEntity,
			WebWorkerServerHostV2::removeEntity,
			WebWorkerServerHostV2::getPlayerInventoryJson,
			WebWorkerServerHostV2::setPlayerSlot,
			WebWorkerServerHostV2::addPlayerEffect,
			WebWorkerServerHostV2::removePlayerEffect,
			WebWorkerServerHostV2::getGameRule,
			WebWorkerServerHostV2::setGameRule,
			WebWorkerServerHostV2::setTime,
			WebWorkerServerHostV2::setWeather,
			WebWorkerServerHostV2::getBlockEntityNbtJson,
			WebWorkerServerHostV2::setBlockEntityNbtJson,
			WebWorkerServerHostV2::sendCustomPayload,
			WebWorkerServerHostV2::vfsWriteBase64,
			WebWorkerServerHostV2::vfsReadBase64);
	}

	static void refreshServerHookFlags(final boolean force) {
		int epoch = jsGetHookEpoch();
		if (!force && serverHooksActive && epoch == lastServerHookEpoch) {
			return;
		}
		lastServerHookEpoch = epoch;
		int mask = jsGetServerHookBitmask();
		cachedServerHookMask = mask;
		serverHooksActive = true;

		ServerPlayerGameMode.webServerBlockBreakHook = (mask & (1 << 1)) != 0 ? (lvl, player, pos, state) -> {
			String dim = lvl.dimension().identifier().toString();
			String blk = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
			return dispatchServerBlockEvent("serverBlockBreak", dim, pos, blk, player,
				0, -1, pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
		} : null;

		ServerPlayerGameMode.webServerBlockUseHook = (mask & (1 << 2)) != 0 ? (lvl, player, hand, hit, state) -> {
			BlockPos pos = hit.getBlockPos();
			String dim = lvl.dimension().identifier().toString();
			String blk = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
			return dispatchServerBlockEvent("serverBlockUse", dim, pos, blk, player,
				hand != null ? hand.ordinal() : 0,
				hit.getDirection() != null ? hit.getDirection().ordinal() : -1,
				hit.getLocation().x, hit.getLocation().y, hit.getLocation().z);
		} : null;

		BlockItem.webBlockPlaceHook = (mask & (1 << 3)) != 0 ? (lvl, player, pos, state, hand, face, hitPos) -> {
			if (lvl == null || lvl.isClientSide() || pos == null) {
				return false;
			}
			String dim = lvl.dimension().identifier().toString();
			String blk = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
			return dispatchServerBlockEvent("serverBlockPlace", dim, pos, blk, player instanceof ServerPlayer sp ? sp : null,
				hand != null ? hand.ordinal() : 0,
				face != null ? face.ordinal() : -1,
				hitPos != null ? hitPos.x : pos.getX() + 0.5,
				hitPos != null ? hitPos.y : pos.getY() + 0.5,
				hitPos != null ? hitPos.z : pos.getZ() + 0.5);
		} : null;

		LivingEntity.webServerDamageHook = (mask & (1 << 4)) != 0 ? (lvl, entity, source, amount) -> {
			String typeId = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
			String srcId = source != null && source.typeHolder() != null
				? source.typeHolder().getRegisteredName() : "minecraft:generic";
			return jsDispatchServerDamage(entity.getId(), typeId, srcId, amount, false);
		} : null;

		LivingEntity.webServerDeathHook = (mask & (1 << 5)) != 0 ? (lvl, entity, source) -> {
			String typeId = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
			String srcId = source != null && source.typeHolder() != null
				? source.typeHolder().getRegisteredName() : "minecraft:generic";
			float res = jsDispatchServerDamage(entity.getId(), typeId, srcId, 0.0F, true);
			return res < 0.0F;
		} : null;

		ServerLevel.webEntitySpawnHook = (mask & (1 << 6)) != 0 ? (lvl, entity) -> {
			String dim = lvl.dimension().identifier().toString();
			String typeId = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
			return jsDispatchServerEntitySpawn(dim, entity.getId(), typeId, entity.getX(), entity.getY(), entity.getZ());
		} : null;

		ServerGamePacketListenerImpl.webServerChatHook = (mask & (1 << 7)) != 0 ? (player, rawMsg) -> {
			String res = jsDispatchServerPlayerChat(
				player.getGameProfile().name(),
				player.getUUID().toString(),
				rawMsg != null ? rawMsg : "");
			if (res == null) {
				return null;
			}
			if (res.isEmpty()) {
				return ServerGamePacketListenerImpl.WEB_CHAT_CANCEL;
			}
			return res.equals(rawMsg) ? null : res;
		} : null;

		ServerLevel.webChunkLoadHook = (mask & (1 << 8)) != 0 ? (lvl, chunk) ->
			jsDispatchServerChunkEvent("serverChunkLoad", lvl.dimension().identifier().toString(),
				chunk.getPos().x(), chunk.getPos().z()) : null;

		ServerLevel.webChunkUnloadHook = (mask & (1 << 9)) != 0 ? (lvl, chunk) ->
			jsDispatchServerChunkEvent("serverChunkUnload", lvl.dimension().identifier().toString(),
				chunk.getPos().x(), chunk.getPos().z()) : null;

		ReloadableResourceManager.webResourceReloadHook = (mask & (1 << 10)) != 0 ? packType -> {
			if (packType == PackType.SERVER_DATA) {
				jsDispatchServerSimple("serverResourceReload", "end");
			}
		} : null;

		boolean wantC2S = (mask & (1 << 11)) != 0;
		DiscardedPayload.webRetainRawBytes = wantC2S;
		ServerGamePacketListenerImpl.webCustomPayloadHook = wantC2S ? (player, channel, data) -> {
			if (channel == null || player == null) {
				return;
			}
			Int8Array view = Int8Array.copyFromJavaArray(data != null ? data : DiscardedPayload.EMPTY);
			jsDispatchServerPacket(channel.toString(), view,
				player.getGameProfile().name(), player.getUUID().toString());
		} : null;

		boolean wantItems = (mask & (1 << 12)) != 0;
		ServerPlayer.webItemDropHook = wantItems ? (player, stack, thrownFromHand) -> {
			String itemId = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
			return jsDispatchServerItemEvent("itemDrop", player.getGameProfile().name(), itemId, stack.getCount(), thrownFromHand);
		} : null;
		ItemEntity.webItemPickupHook = wantItems ? (player, itemEntity) -> {
			if (!(player instanceof ServerPlayer sp)) return false;
			ItemStack st = itemEntity.getItem();
			String itemId = BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
			return jsDispatchServerItemEvent("itemPickup", sp.getGameProfile().name(), itemId, st.getCount(), false);
		} : null;
		ResultSlot.webItemCraftHook = wantItems ? (player, stack) -> {
			if (!(player instanceof ServerPlayer sp) || stack == null || stack.isEmpty()) return;
			String itemId = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
			jsDispatchServerItemEvent("itemCraft", sp.getGameProfile().name(), itemId, stack.getCount(), false);
		} : null;
		FurnaceResultSlot.webItemSmeltHook = wantItems ? (player, stack) -> {
			if (!(player instanceof ServerPlayer sp) || stack == null || stack.isEmpty()) return;
			String itemId = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
			jsDispatchServerItemEvent("itemSmelt", sp.getGameProfile().name(), itemId, stack.getCount(), false);
		} : null;

		ServerLevel.webExplosionHook = (mask & (1 << 13)) != 0 ? (lvl, src, x, y, z, r, fire) ->
			jsDispatchServerExplosion(lvl.dimension().identifier().toString(),
				src != null ? src.getId() : -1, x, y, z, r, fire) : null;

		PlayerAdvancements.webAdvancementHook = (mask & (1 << 14)) != 0 ? (player, holder, criterion, completed) ->
			jsDispatchServerAdvancement(player.getGameProfile().name(),
				holder.id().toString(), criterion != null ? criterion : "", completed) : null;

		ServerPlayer.webPlayerCloneHook = (mask & (1 << 15)) != 0 ? (newP, oldP, restoreAll) ->
			jsDispatchServerPlayerClone(newP.getGameProfile().name(), newP.getUUID().toString(), restoreAll) : null;

		boolean wantSaves = (mask & (1 << 16)) != 0;
		ServerLevel.webLevelSaveHook = wantSaves ? (lvl, flush) ->
			jsDispatchServerSimple("levelSave", lvl.dimension().identifier().toString()) : null;
		ChunkMap.webChunkSaveHook = wantSaves ? (lvl, chunk) ->
			jsDispatchServerChunkEvent("chunkSave", lvl.dimension().identifier().toString(),
				chunk.getPos().x(), chunk.getPos().z()) : null;

		Commands.webCommandExecuteHook = (mask & (1 << 17)) != 0 ? (src, cmdStr) ->
			jsDispatchServerCommandExecute(src.getTextName(), cmdStr != null ? cmdStr : "") : null;
	}

	static void clearServerHooks() {
		serverHooksActive = false;
		cachedServerHookMask = 0;
		lastServerHookEpoch = Integer.MIN_VALUE;
		ServerPlayerGameMode.webServerBlockBreakHook = null;
		ServerPlayerGameMode.webServerBlockUseHook = null;
		BlockItem.webBlockPlaceHook = null;
		LivingEntity.webServerDamageHook = null;
		LivingEntity.webServerDeathHook = null;
		ServerLevel.webEntitySpawnHook = null;
		ServerGamePacketListenerImpl.webServerChatHook = null;
		ServerGamePacketListenerImpl.webCustomPayloadHook = null;
		DiscardedPayload.webRetainRawBytes = false;
		ServerLevel.webChunkLoadHook = null;
		ServerLevel.webChunkUnloadHook = null;
		ReloadableResourceManager.webResourceReloadHook = null;
		ServerPlayer.webItemDropHook = null;
		ItemEntity.webItemPickupHook = null;
		ResultSlot.webItemCraftHook = null;
		FurnaceResultSlot.webItemSmeltHook = null;
		ServerLevel.webExplosionHook = null;
		PlayerAdvancements.webAdvancementHook = null;
		ServerPlayer.webPlayerCloneHook = null;
		ServerLevel.webLevelSaveHook = null;
		ChunkMap.webChunkSaveHook = null;
		Commands.webCommandExecuteHook = null;
	}

	static void tickServerFast(final WebWorkerServer server, final int tickCount) {
		refreshServerHookFlags(false);
		if ((cachedServerHookMask & 1) == 0) {
			return;
		}
		ServerLevel ow = server.overworld();
		long gameTime = server.getWorldData().overworldData().getGameTime();
		long dayTime = ow != null ? ow.getOverworldClockTime() : 0L;
		int playerCount = server.getPlayerList().getPlayerCount();
		int flags = 0;
		if (ow != null && ow.isRaining()) flags |= 1;
		if (ow != null && ow.isThundering()) flags |= 2;
		if (server.isHardcore()) flags |= 4;
		if (server.getWorldData().isAllowCommands()) flags |= 8;
		int diffOrd = server.getWorldData().getDifficulty().ordinal() & 3;
		flags |= (diffOrd << 4);
		int msptX100 = Math.max(0, Math.round(server.getCurrentSmoothedTickTime() * 100.0F));
		if (!jsDispatchServerTickFast(
				tickCount,
				(int) gameTime, (int) (gameTime >>> 32),
				(int) dayTime, (int) (dayTime >>> 32),
				playerCount, flags, msptX100)) {
			// Legacy bridge fallback when dispatchServerTickFast is not present.
			server.dispatchServerModTickLegacy(tickCount);
		}
	}

	private static String getBlockStateStr(final String dimId, final int x, final int y, final int z) {
		ServerLevel lvl = WebWorkerServer.resolveServerLevelPublic(dimId);
		if (lvl == null) return "";
		BlockPos pos = new BlockPos(x, y, z);
		if (!lvl.isInWorldBounds(pos) || !lvl.isLoaded(pos)) return "";
		return BlockStateParser.serialize(lvl.getBlockState(pos));
	}

	static boolean setBlockStateStr(final String dimId, final int x, final int y, final int z,
			final String stateStr, final int flags) {
		ServerLevel lvl = WebWorkerServer.resolveServerLevelPublic(dimId);
		if (lvl == null || stateStr == null || stateStr.isEmpty()) return false;
		BlockPos pos = new BlockPos(x, y, z);
		if (!lvl.isInWorldBounds(pos) || !lvl.isLoaded(pos)) return false;
		try {
			BlockStateParser.BlockResult parsed = BlockStateParser.parseForBlock(
				BuiltInRegistries.BLOCK, stateStr.trim(), false);
			int f = flags == 0 ? 3 : flags;
			return lvl.setBlock(pos, parsed.blockState(), f);
		} catch (Throwable t) {
			System.err.println("[26.3-server] setBlockStateStr failed (" + stateStr + "): " + t.getMessage());
			return false;
		}
	}

	private static boolean breakBlock(final String dimId, final int x, final int y, final int z,
			final boolean dropItems, final String breakerName) {
		ServerLevel lvl = WebWorkerServer.resolveServerLevelPublic(dimId);
		if (lvl == null) return false;
		BlockPos pos = new BlockPos(x, y, z);
		if (!lvl.isInWorldBounds(pos) || !lvl.isLoaded(pos)) return false;
		Entity breaker = findPlayer(breakerName);
		return lvl.destroyBlock(pos, dropItems, breaker, 512);
	}

	private static int getHeight(final String dimId, final int heightmapOrd, final int x, final int z) {
		ServerLevel lvl = WebWorkerServer.resolveServerLevelPublic(dimId);
		if (lvl == null) return 0;
		Heightmap.Types type = switch (heightmapOrd) {
			case 1 -> Heightmap.Types.MOTION_BLOCKING;
			case 2 -> Heightmap.Types.OCEAN_FLOOR;
			default -> Heightmap.Types.WORLD_SURFACE;
		};
		return lvl.getHeight(type, x, z);
	}

	private static int spawnEntity(final String dimId, final String typeId,
			final double x, final double y, final double z, final String snbt) {
		ServerLevel lvl = WebWorkerServer.resolveServerLevelPublic(dimId);
		Identifier loc = typeId == null ? null : Identifier.tryParse(typeId.trim());
		if (lvl == null || loc == null) return -1;
		Optional<EntityType<?>> opt = BuiltInRegistries.ENTITY_TYPE.getOptional(loc);
		if (opt.isEmpty()) return -1;
		try {
			Entity entity = opt.get().create(lvl, EntitySpawnReason.COMMAND);
			if (entity == null) return -1;
			if (snbt != null && !snbt.isEmpty()) {
				CompoundTag tag = TagParser.parseCompoundFully(snbt);
				tag.remove("UUID");
				ValueInput input = TagValueInput.create(ProblemReporter.DISCARDING, lvl.registryAccess(), tag);
				entity.load(input);
			}
			entity.snapTo(x, y, z, entity.getYRot(), entity.getXRot());
			return lvl.addFreshEntity(entity) ? entity.getId() : -1;
		} catch (Throwable t) {
			System.err.println("[26.3-server] spawnEntity failed (" + typeId + "): " + t.getMessage());
			return -1;
		}
	}

	private static String getEntitiesInBoxJson(final String dimId,
			final double x0, final double y0, final double z0,
			final double x1, final double y1, final double z1, final int limit) {
		ServerLevel lvl = WebWorkerServer.resolveServerLevelPublic(dimId);
		if (lvl == null) return "[]";
		int cap = Math.max(1, Math.min(MAX_ENTITIES_QUERY, limit <= 0 ? 64 : limit));
		AABB box = new AABB(
			Math.min(x0, x1), Math.min(y0, y1), Math.min(z0, z1),
			Math.max(x0, x1), Math.max(y0, y1), Math.max(z0, z1));
		List<Entity> list = lvl.getEntities((Entity) null, box, e -> e != null && !e.isRemoved());
		StringBuilder sb = new StringBuilder(Math.min(list.size(), cap) * 96 + 2);
		sb.append('[');
		int n = Math.min(list.size(), cap);
		for (int i = 0; i < n; i++) {
			if (i > 0) sb.append(',');
			appendEntityJson(sb, list.get(i));
		}
		sb.append(']');
		return sb.toString();
	}

	private static String getEntityJson(final String dimId, final int entityId) {
		ServerLevel lvl = WebWorkerServer.resolveServerLevelPublic(dimId);
		if (lvl == null) return null;
		Entity e = lvl.getEntity(entityId);
		if (e == null) return null;
		StringBuilder sb = new StringBuilder(160);
		appendEntityJson(sb, e);
		return sb.toString();
	}

	private static void appendEntityJson(final StringBuilder sb, final Entity e) {
		String typeId = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString();
		String name = e.getName() != null ? e.getName().getString() : "";
		sb.append("{\"id\":").append(e.getId())
			.append(",\"uuid\":\"").append(e.getUUID())
			.append("\",\"type\":\"").append(WebWorkerServer.escapeJsonStrPublic(typeId))
			.append("\",\"name\":\"").append(WebWorkerServer.escapeJsonStrPublic(name))
			.append("\",\"x\":").append(e.getX())
			.append(",\"y\":").append(e.getY())
			.append(",\"z\":").append(e.getZ())
			.append(",\"yaw\":").append(e.getYRot())
			.append(",\"pitch\":").append(e.getXRot())
			.append(",\"onGround\":").append(e.onGround());
		if (e instanceof LivingEntity le) {
			sb.append(",\"health\":").append(le.getHealth())
				.append(",\"maxHealth\":").append(le.getMaxHealth())
				.append(",\"living\":true");
		} else {
			sb.append(",\"living\":false");
		}
		sb.append('}');
	}

	private static boolean damageEntity(final String dimId, final int entityId, final float amount, final String sourceId) {
		ServerLevel lvl = WebWorkerServer.resolveServerLevelPublic(dimId);
		if (lvl == null || !Float.isFinite(amount)) return false;
		Entity e = lvl.getEntity(entityId);
		if (e == null || e.isRemoved()) return false;
		DamageSources ds = lvl.damageSources();
		String k = sourceId == null ? "" : sourceId.trim().toLowerCase(Locale.ROOT);
		if (k.startsWith("minecraft:")) k = k.substring("minecraft:".length());
		DamageSource src = switch (k) {
			case "in_fire", "fire" -> ds.inFire();
			case "drown" -> ds.drown();
			case "fall" -> ds.fall();
			case "out_of_world", "void" -> ds.fellOutOfWorld();
			case "magic" -> ds.magic();
			default -> ds.generic();
		};
		return e.hurtServer(lvl, src, amount);
	}

	private static boolean removeEntity(final String dimId, final int entityId) {
		ServerLevel lvl = WebWorkerServer.resolveServerLevelPublic(dimId);
		if (lvl == null) return false;
		Entity e = lvl.getEntity(entityId);
		if (e == null || e instanceof ServerPlayer) return false;
		e.discard();
		return true;
	}

	private static String getPlayerInventoryJson(final String name) {
		ServerPlayer p = findPlayer(name);
		if (p == null) return "[]";
		int sz = p.getInventory().getContainerSize();
		StringBuilder sb = new StringBuilder(sz * 48 + 2);
		sb.append('[');
		boolean first = true;
		for (int i = 0; i < sz; i++) {
			ItemStack st = p.getInventory().getItem(i);
			if (st == null || st.isEmpty()) continue;
			if (!first) sb.append(',');
			first = false;
			String id = BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
			sb.append("{\"slot\":").append(i)
				.append(",\"id\":\"").append(WebWorkerServer.escapeJsonStrPublic(id))
				.append("\",\"count\":").append(st.getCount())
				.append(",\"damage\":").append(st.getDamageValue())
				.append(",\"maxDamage\":").append(st.getMaxDamage())
				.append('}');
		}
		sb.append(']');
		return sb.toString();
	}

	private static boolean setPlayerSlot(final String name, final int slot, final String itemId,
			final int count, final String nbtJson) {
		ServerPlayer p = findPlayer(name);
		if (p == null || slot < 0 || slot >= p.getInventory().getContainerSize()) return false;
		if (itemId == null || itemId.isEmpty() || "minecraft:air".equals(itemId) || count <= 0) {
			p.getInventory().setItem(slot, ItemStack.EMPTY);
			p.inventoryMenu.broadcastChanges();
			return true;
		}
		Identifier loc = Identifier.tryParse(itemId.trim());
		if (loc == null) return false;
		Optional<Item> opt = BuiltInRegistries.ITEM.getOptional(loc);
		if (opt.isEmpty() || opt.get() == Items.AIR) return false;
		int clamped = Math.max(1, Math.min(99, count));
		ItemStack st = new ItemStack(opt.get(), clamped);
		p.getInventory().setItem(slot, st);
		p.inventoryMenu.broadcastChanges();
		return true;
	}

	private static boolean addPlayerEffect(final String name, final String effectId,
			final int durationTicks, final int amplifier, final boolean ambient, final boolean showParticles) {
		ServerPlayer p = findPlayer(name);
		Identifier loc = effectId == null ? null : Identifier.tryParse(effectId.trim());
		if (p == null || loc == null) return false;
		Optional<Holder.Reference<MobEffect>> opt = BuiltInRegistries.MOB_EFFECT.get(loc);
		if (opt.isEmpty()) return false;
		MobEffectInstance inst = new MobEffectInstance(
			opt.get(), Math.max(1, durationTicks), Math.max(0, Math.min(255, amplifier)), ambient, showParticles);
		return p.addEffect(inst);
	}

	private static boolean removePlayerEffect(final String name, final String effectId) {
		ServerPlayer p = findPlayer(name);
		Identifier loc = effectId == null ? null : Identifier.tryParse(effectId.trim());
		if (p == null || loc == null) return false;
		Optional<Holder.Reference<MobEffect>> opt = BuiltInRegistries.MOB_EFFECT.get(loc);
		if (opt.isEmpty()) return false;
		return p.removeEffect(opt.get());
	}

	private static GameRule<?> findGameRule(final String ruleName) {
		if (ruleName == null || ruleName.isEmpty()) return null;
		String want = ruleName.trim();
		Identifier loc = Identifier.tryParse(want);
		if (loc != null && BuiltInRegistries.GAME_RULE.containsKey(loc)) {
			return BuiltInRegistries.GAME_RULE.getValue(loc);
		}
		for (GameRule<?> r : BuiltInRegistries.GAME_RULE) {
			if (want.equalsIgnoreCase(r.id()) || want.equalsIgnoreCase(r.getIdentifier().toString())
					|| want.equalsIgnoreCase(r.getIdentifier().getPath())) {
				return r;
			}
		}
		return null;
	}

	private static String getGameRule(final String ruleName) {
		WebWorkerServer srv = WebWorkerServer.currentPublic();
		if (srv == null || srv.overworld() == null) return null;
		GameRule<?> rule = findGameRule(ruleName);
		if (rule == null) return null;
		return srv.overworld().getGameRules().getAsString(rule);
	}

	@SuppressWarnings("unchecked")
	private static <T> boolean applyGameRule(final GameRules rules, final GameRule<T> rule,
			final String valStr, final WebWorkerServer srv) {
		DataResult<T> dr = rule.deserialize(valStr);
		Optional<T> opt = dr.result();
		if (opt.isEmpty()) return false;
		rules.set(rule, opt.get(), srv);
		return true;
	}

	private static boolean setGameRule(final String ruleName, final String valStr) {
		WebWorkerServer srv = WebWorkerServer.currentPublic();
		if (srv == null || srv.overworld() == null || valStr == null) return false;
		GameRule<?> rule = findGameRule(ruleName);
		if (rule == null) return false;
		return applyGameRule(srv.overworld().getGameRules(), rule, valStr.trim(), srv);
	}

	private static void setTime(final String dimId, final double dayTime) {
		if (!Double.isFinite(dayTime)) return;
		ServerLevel lvl = WebWorkerServer.resolveServerLevelPublic(dimId);
		if (lvl == null) return;
		long ticks = (long) Math.floor(dayTime);
		lvl.dimensionType().defaultClock().ifPresent(clock -> lvl.clockManager().setTotalTicks(clock, ticks));
	}

	private static void setWeather(final String dimId, final int clearTicks, final int rainTicks,
			final boolean raining, final boolean thundering) {
		ServerLevel lvl = WebWorkerServer.resolveServerLevelPublic(dimId);
		if (lvl == null) return;
		WeatherData wd = lvl.getWeatherData();
		if (wd == null) return;
		wd.setClearWeatherTime(Math.max(0, clearTicks));
		wd.setRainTime(Math.max(0, rainTicks));
		wd.setThunderTime(Math.max(0, rainTicks));
		wd.setRaining(raining);
		wd.setThundering(thundering);
	}

	private static String getBlockEntityNbtJson(final String dimId, final int x, final int y, final int z) {
		ServerLevel lvl = WebWorkerServer.resolveServerLevelPublic(dimId);
		if (lvl == null) return null;
		BlockPos pos = new BlockPos(x, y, z);
		if (!lvl.isInWorldBounds(pos) || !lvl.isLoaded(pos)) return null;
		BlockEntity be = lvl.getBlockEntity(pos);
		if (be == null) return null;
		try {
			CompoundTag tag = be.saveWithFullMetadata(lvl.registryAccess());
			return tag != null ? tag.toString() : null;
		} catch (Throwable t) {
			System.err.println("[26.3-server] getBlockEntityNbtJson failed: " + t.getMessage());
			return null;
		}
	}

	private static boolean setBlockEntityNbtJson(final String dimId, final int x, final int y, final int z, final String snbt) {
		ServerLevel lvl = WebWorkerServer.resolveServerLevelPublic(dimId);
		if (lvl == null || snbt == null || snbt.isEmpty()) return false;
		BlockPos pos = new BlockPos(x, y, z);
		if (!lvl.isInWorldBounds(pos) || !lvl.isLoaded(pos)) return false;
		BlockEntity be = lvl.getBlockEntity(pos);
		if (be == null) return false;
		try {
			CompoundTag tag = TagParser.parseCompoundFully(snbt);
			ValueInput input = TagValueInput.create(ProblemReporter.DISCARDING, lvl.registryAccess(), tag);
			be.loadWithComponents(input);
			be.setChanged();
			BlockState st = lvl.getBlockState(pos);
			lvl.sendBlockUpdated(pos, st, st, 3);
			return true;
		} catch (Throwable t) {
			System.err.println("[26.3-server] setBlockEntityNbtJson failed: " + t.getMessage());
			return false;
		}
	}

	private static boolean sendCustomPayload(final String playerNameOrNull, final String channelId, final Int8Array data) {
		WebWorkerServer srv = WebWorkerServer.currentPublic();
		if (srv == null || channelId == null || channelId.isEmpty()) return false;
		Identifier loc = Identifier.tryParse(channelId.trim());
		if (loc == null) return false;
		if ("minecraft".equals(loc.getNamespace()) && "brand".equals(loc.getPath())) return false;
		byte[] bytes = data != null ? data.copyToJavaArray() : DiscardedPayload.EMPTY;
		if (bytes.length > DiscardedPayload.WEB_MAX_PAYLOAD_SIZE) return false;
		ClientboundCustomPayloadPacket pkt = new ClientboundCustomPayloadPacket(new DiscardedPayload(loc, bytes));
		if (playerNameOrNull == null || playerNameOrNull.isEmpty()) {
			srv.getPlayerList().broadcastAll(pkt);
			return true;
		}
		ServerPlayer p = findPlayer(playerNameOrNull);
		if (p == null || p.connection == null) return false;
		p.connection.send(pkt);
		return true;
	}

	private static boolean isSafeConfigVfsPath(final String raw) {
		if (raw == null || raw.isEmpty() || raw.length() > 256) return false;
		String p = raw.replace('\\', '/');
		if (!p.startsWith("/config/")) return false;
		if (p.contains("..") || p.indexOf('\0') >= 0) return false;
		String lower = p.toLowerCase(Locale.ROOT);
		// Auth-vault & secret denylist
		if (lower.contains("auth") || lower.contains("token") || lower.contains("session")
				|| lower.contains("credential") || lower.contains("account") || lower.contains("secret")
				|| lower.contains("vault") || lower.contains("relay") || lower.contains("oauth")
				|| lower.contains("cookie") || lower.contains("launcher_accounts")) {
			return false;
		}
		return true;
	}

	private static boolean vfsWriteBase64(final String path, final String base64) {
		if (path == null || base64 == null) return false;
		String norm = path.replace('\\', '/');
		if (!isSafeConfigVfsPath(norm)) return false;
		try {
			byte[] data = Base64.getDecoder().decode(base64);
			if (data.length > MAX_VFS_FILE_BYTES) return false;
			int slash = norm.lastIndexOf('/');
			if (slash > 1) {
				WebSaves.mkdirs(norm.substring(0, slash));
			}
			WebSaves.writeFile(norm, data);
			return true;
		} catch (Throwable t) {
			System.err.println("[26.3-server] vfsWriteBase64 failed for " + norm + ": " + t.getMessage());
			return false;
		}
	}

	private static String vfsReadBase64(final String path) {
		if (path == null) return null;
		String norm = path.replace('\\', '/');
		if (!isSafeConfigVfsPath(norm)) return null;
		try {
			byte[] data = WebSaves.readFile(norm);
			if (data == null || data.length > MAX_VFS_FILE_BYTES) return null;
			return Base64.getEncoder().encodeToString(data);
		} catch (Throwable t) {
			return null;
		}
	}

	private static ServerPlayer findPlayer(final String name) {
		WebWorkerServer srv = WebWorkerServer.currentPublic();
		if (srv == null || name == null || name.isEmpty()) return null;
		ServerPlayer exact = srv.getPlayerList().getPlayerByName(name);
		if (exact != null) return exact;
		for (ServerPlayer p : srv.getPlayerList().getPlayers()) {
			if (name.equalsIgnoreCase(p.getGameProfile().name())) {
				return p;
			}
		}
		return null;
	}

	@JSFunctor private interface GetBlockStrFn extends JSObject { String call(String d, int x, int y, int z); }
	@JSFunctor private interface SetBlockStrFn extends JSObject { boolean call(String d, int x, int y, int z, String s, int f); }
	@JSFunctor private interface BreakBlockFn extends JSObject { boolean call(String d, int x, int y, int z, boolean drop, String p); }
	@JSFunctor private interface GetHeightFn extends JSObject { int call(String d, int ord, int x, int z); }
	@JSFunctor private interface SpawnEntityFn extends JSObject { int call(String d, String t, double x, double y, double z, String nbt); }
	@JSFunctor private interface EntitiesBoxFn extends JSObject { String call(String d, double x0, double y0, double z0, double x1, double y1, double z1, int lim); }
	@JSFunctor private interface EntityJsonFn extends JSObject { String call(String d, int eid); }
	@JSFunctor private interface DamageEntityFn extends JSObject { boolean call(String d, int eid, float amt, String src); }
	@JSFunctor private interface RemoveEntityFn extends JSObject { boolean call(String d, int eid); }
	@JSFunctor private interface StrToStrFn extends JSObject { String call(String a); }
	@JSFunctor private interface SetSlotFn extends JSObject { boolean call(String p, int slot, String id, int cnt, String nbt); }
	@JSFunctor private interface AddEffectFn extends JSObject { boolean call(String p, String id, int dur, int amp, boolean amb, boolean part); }
	@JSFunctor private interface Str2ToBoolFn extends JSObject { boolean call(String a, String b); }
	@JSFunctor private interface SetTimeFn extends JSObject { void call(String d, double t); }
	@JSFunctor private interface SetWeatherFn extends JSObject { void call(String d, int clear, int rain, boolean r, boolean th); }
	@JSFunctor private interface SetBeNbtFn extends JSObject { boolean call(String d, int x, int y, int z, String snbt); }
	@JSFunctor private interface SendPayloadS2CFn extends JSObject { boolean call(String p, String ch, Int8Array data); }

	@JSBody(
		params = {
			"fnGetBlkStr", "fnSetBlkStr", "fnBreakBlk", "fnGetHeight",
			"fnSpawnEnt", "fnEntsBox", "fnEntJson", "fnDmgEnt", "fnRemEnt",
			"fnGetInv", "fnSetSlot", "fnAddEff", "fnRemEff",
			"fnGetRule", "fnSetRule", "fnSetTime", "fnSetWeather",
			"fnGetBeNbt", "fnSetBeNbt", "fnSendPayload", "fnVfsWrite", "fnVfsRead"
		},
		script = ""
		+ "var h = self.__webcraftServerHost;"
		+ "if (!h) { return; }"
		+ "function logErr(name, e) { try { console.warn('[26.3-server] host.' + name + ' error:', e); } catch (e2) {} }"
		+ "function toI8(u) {"
		+ "  if (!u) { return null; }"
		+ "  if (u instanceof Int8Array) { return u; }"
		+ "  if (u.buffer && typeof u.byteLength === 'number') { return new Int8Array(u.buffer, u.byteOffset | 0, u.byteLength | 0); }"
		+ "  if (u instanceof ArrayBuffer) { return new Int8Array(u); }"
		+ "  return null;"
		+ "}"
		+ "h.getBlockStateStr = function(d, x, y, z) { try { return String(fnGetBlkStr(String(d || ''), x | 0, y | 0, z | 0) || ''); } catch (e) { logErr('getBlockStateStr', e); return ''; } };"
		+ "h.setBlockStateStr = function(d, x, y, z, s, f) { try { return !!fnSetBlkStr(String(d || ''), x | 0, y | 0, z | 0, String(s || ''), (f == null ? 3 : f) | 0); } catch (e) { logErr('setBlockStateStr', e); return false; } };"
		+ "h.setBlockId = function(d, x, y, z, s) { return h.setBlockStateStr(d, x, y, z, s, 3); };"
		+ "h.breakBlock = function(d, x, y, z, drop, p) { try { return !!fnBreakBlk(String(d || ''), x | 0, y | 0, z | 0, drop !== false, p == null ? '' : String(p)); } catch (e) { logErr('breakBlock', e); return false; } };"
		+ "h.getHeight = function(d, ord, x, z) { try { return fnGetHeight(String(d || ''), ord | 0, x | 0, z | 0) | 0; } catch (e) { logErr('getHeight', e); return 0; } };"
		+ "h.spawnEntity = function(d, t, x, y, z, nbt) { try { return fnSpawnEnt(String(d || ''), String(t || ''), +x, +y, +z, nbt == null ? '' : String(nbt)) | 0; } catch (e) { logErr('spawnEntity', e); return -1; } };"
		+ "h.getEntitiesInBoxJson = function(d, x0, y0, z0, x1, y1, z1, lim) { try { return String(fnEntsBox(String(d || ''), +x0, +y0, +z0, +x1, +y1, +z1, (lim == null ? 64 : lim) | 0) || '[]'); } catch (e) { logErr('getEntitiesInBoxJson', e); return '[]'; } };"
		+ "h.getEntityJson = function(d, eid) { try { var r = fnEntJson(String(d || ''), eid | 0); return r == null ? null : String(r); } catch (e) { logErr('getEntityJson', e); return null; } };"
		+ "h.damageEntity = function(d, eid, amt, src) { try { return !!fnDmgEnt(String(d || ''), eid | 0, +amt, src == null ? '' : String(src)); } catch (e) { logErr('damageEntity', e); return false; } };"
		+ "h.removeEntity = function(d, eid) { try { return !!fnRemEnt(String(d || ''), eid | 0); } catch (e) { logErr('removeEntity', e); return false; } };"
		+ "h.getPlayerInventoryJson = function(n) { try { return String(fnGetInv(String(n || '')) || '[]'); } catch (e) { logErr('getPlayerInventoryJson', e); return '[]'; } };"
		+ "h.setPlayerSlot = function(n, sl, id, cnt, nbt) { try { return !!fnSetSlot(String(n || ''), sl | 0, String(id || ''), (cnt == null ? 1 : cnt) | 0, nbt == null ? '' : String(nbt)); } catch (e) { logErr('setPlayerSlot', e); return false; } };"
		+ "h.addPlayerEffect = function(n, id, dur, amp, amb, part) { try { return !!fnAddEff(String(n || ''), String(id || ''), (dur == null ? 200 : dur) | 0, (amp == null ? 0 : amp) | 0, !!amb, part !== false); } catch (e) { logErr('addPlayerEffect', e); return false; } };"
		+ "h.removePlayerEffect = function(n, id) { try { return !!fnRemEff(String(n || ''), String(id || '')); } catch (e) { logErr('removePlayerEffect', e); return false; } };"
		+ "h.getGameRule = function(k) { try { var r = fnGetRule(String(k || '')); return r == null ? null : String(r); } catch (e) { logErr('getGameRule', e); return null; } };"
		+ "h.setGameRule = function(k, v) { try { return !!fnSetRule(String(k || ''), String(v == null ? '' : v)); } catch (e) { logErr('setGameRule', e); return false; } };"
		+ "h.setTime = function(d, t) { try { fnSetTime(String(d || ''), +t); } catch (e) { logErr('setTime', e); } };"
		+ "h.setWeather = function(d, c, r, rn, th) { try { fnSetWeather(String(d || ''), c | 0, r | 0, !!rn, !!th); } catch (e) { logErr('setWeather', e); } };"
		+ "h.getBlockEntityNbtJson = function(d, x, y, z) { try { var r = fnGetBeNbt(String(d || ''), x | 0, y | 0, z | 0); return r == null ? null : String(r); } catch (e) { logErr('getBlockEntityNbtJson', e); return null; } };"
		+ "h.setBlockEntityNbtJson = function(d, x, y, z, s) { try { return !!fnSetBeNbt(String(d || ''), x | 0, y | 0, z | 0, String(s || '')); } catch (e) { logErr('setBlockEntityNbtJson', e); return false; } };"
		+ "h.sendCustomPayload = function(p, ch, u8) { try { return !!fnSendPayload(p == null ? '' : String(p), String(ch || ''), toI8(u8)); } catch (e) { logErr('sendCustomPayload', e); return false; } };"
		+ "h.sendVfsWrite = function(path, b64) { try { return !!fnVfsWrite(String(path || ''), String(b64 || '')); } catch (e) { logErr('sendVfsWrite', e); return false; } };"
		+ "h.readVfsFile = function(path) { try { var r = fnVfsRead(String(path || '')); return r == null ? null : String(r); } catch (e) { logErr('readVfsFile', e); return null; } };")
	private static native void jsInstallExpandedServerHost(
		GetBlockStrFn fnGetBlkStr, SetBlockStrFn fnSetBlkStr, BreakBlockFn fnBreakBlk, GetHeightFn fnGetHeight,
		SpawnEntityFn fnSpawnEnt, EntitiesBoxFn fnEntsBox, EntityJsonFn fnEntJson, DamageEntityFn fnDmgEnt, RemoveEntityFn fnRemEnt,
		StrToStrFn fnGetInv, SetSlotFn fnSetSlot, AddEffectFn fnAddEff, Str2ToBoolFn fnRemEff,
		StrToStrFn fnGetRule, Str2ToBoolFn fnSetRule, SetTimeFn fnSetTime, SetWeatherFn fnSetWeather,
		GetBlockStrFn fnGetBeNbt, SetBeNbtFn fnSetBeNbt, SendPayloadS2CFn fnSendPayload,
		Str2ToBoolFn fnVfsWrite, StrToStrFn fnVfsRead);

	@JSBody(script = ""
		+ "var b = self.EaglerJvmBridge;"
		+ "if (b && typeof b.getHookEpoch === 'function') { return b.getHookEpoch() | 0; }"
		+ "return 0;")
	private static native int jsGetHookEpoch();

	@JSBody(script = ""
		+ "var b = self.EaglerJvmBridge;"
		+ "if (b && typeof b.getServerHookBitmask === 'function') { return b.getServerHookBitmask() | 0; }"
		+ "return (b && typeof b.dispatchServerTick === 'function') ? 1 : 0;")
	private static native int jsGetServerHookBitmask();

	@JSBody(
		params = {"tickCount", "gtLo", "gtHi", "dtLo", "dtHi", "playerCount", "flagsBits", "msptX100"},
		script = ""
		+ "var b = self.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchServerTickFast !== 'function') { return false; }"
		+ "try { b.dispatchServerTickFast(tickCount | 0, gtLo >>> 0, gtHi | 0, dtLo >>> 0, dtHi | 0, playerCount | 0, flagsBits | 0, msptX100 | 0); }"
		+ "catch (e) { try { console.warn('[26.3-server] dispatchServerTickFast error:', e); } catch (e2) {} }"
		+ "return true;")
	private static native boolean jsDispatchServerTickFast(
		int tickCount, int gtLo, int gtHi, int dtLo, int dtHi, int playerCount, int flagsBits, int msptX100);

	private static boolean dispatchServerBlockEvent(String hookName, String dim, BlockPos pos, String blockId,
		ServerPlayer player, int handOrd, int dirOrd, double hitX, double hitY, double hitZ) {
		return jsDispatchServerBlockEvent(hookName, dim, pos.getX(), pos.getY(), pos.getZ(), blockId,
			player != null ? player.getGameProfile().name() : "", handOrd, dirOrd, hitX, hitY, hitZ,
			player != null ? player.getStringUUID() : "", player != null ? WebWorkerServer.heldItemIdOf(player) : "minecraft:air",
			player != null ? WebWorkerServer.permissionLevelOf(player.permissions()) : 0);
	}

	@JSBody(
		params = {"hookName", "dim", "x", "y", "z", "blockId", "playerName", "handOrd", "dirOrd", "hitX", "hitY", "hitZ",
			"playerUuid", "heldItem", "permissionLevel"},
		script = ""
		+ "var b = self.EaglerJvmBridge;"
		+ "if (!b) { return false; }"
		+ "try {"
		+ "  if (typeof b.dispatchBlockAction === 'function') {"
		+ "    return !!b.dispatchBlockAction(hookName, x | 0, y | 0, z | 0, handOrd | 0, dirOrd | 0, hitX, hitY, hitZ, dim, blockId, playerName, playerUuid, heldItem, permissionLevel);"
		+ "  }"
		+ "  if (typeof b.dispatchSimpleEvent === 'function') {"
		+ "    return !!b.dispatchSimpleEvent(hookName, { dim: dim, x: x | 0, y: y | 0, z: z | 0, blockId: blockId, player: playerName, hand: handOrd | 0, dir: dirOrd | 0, hitX: hitX, hitY: hitY, hitZ: hitZ });"
		+ "  }"
		+ "} catch (e) { try { console.warn('[26.3-server] ' + hookName + ' error:', e); } catch (e2) {} }"
		+ "return false;")
	private static native boolean jsDispatchServerBlockEvent(
		String hookName, String dim, int x, int y, int z, String blockId, String playerName,
		int handOrd, int dirOrd, double hitX, double hitY, double hitZ, String playerUuid, String heldItem, int permissionLevel);

	@JSBody(
		params = {"entityId", "entityType", "sourceId", "amount", "isDeath"},
		script = ""
		+ "var b = self.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchServerDamage !== 'function') { return NaN; }"
		+ "try {"
		+ "  var v = b.dispatchServerDamage(entityId | 0, entityType || '', sourceId || '', amount, !!isDeath);"
		+ "  return (typeof v === 'number' && !isNaN(v)) ? v : NaN;"
		+ "} catch (e) { try { console.warn('[26.3-server] dispatchServerDamage error:', e); } catch (e2) {} return NaN; }")
	private static native float jsDispatchServerDamage(int entityId, String entityType, String sourceId, float amount, boolean isDeath);

	@JSBody(
		params = {"dim", "entityId", "entityType", "x", "y", "z"},
		script = ""
		+ "var b = self.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchSimpleEvent !== 'function') { return false; }"
		+ "try { return !!b.dispatchSimpleEvent('serverEntitySpawn', { dim: dim, entityId: entityId | 0, type: entityType, x: x, y: y, z: z }); }"
		+ "catch (e) { try { console.warn('[26.3-server] serverEntitySpawn error:', e); } catch (e2) {} return false; }")
	private static native boolean jsDispatchServerEntitySpawn(String dim, int entityId, String entityType, double x, double y, double z);

	@JSBody(
		params = {"playerName", "uuid", "message"},
		script = ""
		+ "var b = self.EaglerJvmBridge;"
		+ "if (!b) { return null; }"
		+ "try {"
		+ "  if (typeof b.dispatchServerPlayerChat === 'function') {"
		+ "    var r = b.dispatchServerPlayerChat(playerName, uuid, message);"
		+ "    return r == null ? null : String(r);"
		+ "  }"
		+ "  if (typeof b.dispatchSimpleEvent === 'function') {"
		+ "    return b.dispatchSimpleEvent('serverPlayerChat', { player: playerName, uuid: uuid, message: message }) ? '' : null;"
		+ "  }"
		+ "} catch (e) { try { console.warn('[26.3-server] serverPlayerChat error:', e); } catch (e2) {} }"
		+ "return null;")
	private static native String jsDispatchServerPlayerChat(String playerName, String uuid, String message);

	@JSBody(
		params = {"hookName", "dim", "cx", "cz"},
		script = ""
		+ "var b = self.EaglerJvmBridge;"
		+ "if (b && typeof b.dispatchSimpleEvent === 'function') {"
		+ "  try { b.dispatchSimpleEvent(hookName, { dim: dim, chunkX: cx | 0, chunkZ: cz | 0 }); }"
		+ "  catch (e) { try { console.warn('[26.3-server] ' + hookName + ' error:', e); } catch (e2) {} }"
		+ "}")
	private static native void jsDispatchServerChunkEvent(String hookName, String dim, int cx, int cz);

	@JSBody(
		params = {"hookName", "arg"},
		script = ""
		+ "var b = self.EaglerJvmBridge;"
		+ "if (b && typeof b.dispatchSimpleEvent === 'function') {"
		+ "  try { b.dispatchSimpleEvent(hookName, { value: arg || '' }); }"
		+ "  catch (e) { try { console.warn('[26.3-server] ' + hookName + ' error:', e); } catch (e2) {} }"
		+ "}")
	private static native void jsDispatchServerSimple(String hookName, String arg);

	@JSBody(
		params = {"channelId", "data", "senderName", "senderUuid"},
		script = ""
		+ "var b = self.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchServerPacket !== 'function') { return; }"
		+ "try {"
		+ "  var u8 = data ? new Uint8Array(data.buffer, data.byteOffset | 0, data.byteLength | 0) : new Uint8Array(0);"
		+ "  b.dispatchServerPacket(channelId || '', u8, senderName || '', senderUuid || '');"
		+ "} catch (e) { try { console.warn('[26.3-server] dispatchServerPacket error:', e); } catch (e2) {} }")
	private static native void jsDispatchServerPacket(String channelId, Int8Array data, String senderName, String senderUuid);

	@JSBody(
		params = {"hookName", "playerName", "itemId", "count", "flag"},
		script = ""
		+ "var b = self.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchSimpleEvent !== 'function') { return false; }"
		+ "try { return !!b.dispatchSimpleEvent(hookName, { player: playerName, itemId: itemId, count: count | 0, thrown: !!flag }); }"
		+ "catch (e) { try { console.warn('[26.3-server] ' + hookName + ' error:', e); } catch (e2) {} return false; }")
	private static native boolean jsDispatchServerItemEvent(String hookName, String playerName, String itemId, int count, boolean flag);

	@JSBody(
		params = {"dim", "sourceId", "x", "y", "z", "radius", "fire"},
		script = ""
		+ "var b = self.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchSimpleEvent !== 'function') { return false; }"
		+ "try { return !!b.dispatchSimpleEvent('explosion', { dim: dim, sourceEntityId: sourceId | 0, x: x, y: y, z: z, radius: radius, fire: !!fire }); }"
		+ "catch (e) { try { console.warn('[26.3-server] explosion error:', e); } catch (e2) {} return false; }")
	private static native boolean jsDispatchServerExplosion(String dim, int sourceId, double x, double y, double z, float radius, boolean fire);

	@JSBody(
		params = {"playerName", "advId", "criterion", "completed"},
		script = ""
		+ "var b = self.EaglerJvmBridge;"
		+ "if (b && typeof b.dispatchSimpleEvent === 'function') {"
		+ "  try { b.dispatchSimpleEvent('playerAdvancement', { player: playerName, advancement: advId, criterion: criterion, completed: !!completed }); }"
		+ "  catch (e) { try { console.warn('[26.3-server] playerAdvancement error:', e); } catch (e2) {} }"
		+ "}")
	private static native void jsDispatchServerAdvancement(String playerName, String advId, String criterion, boolean completed);

	@JSBody(
		params = {"playerName", "uuid", "restoreAll"},
		script = ""
		+ "var b = self.EaglerJvmBridge;"
		+ "if (b && typeof b.dispatchSimpleEvent === 'function') {"
		+ "  try { b.dispatchSimpleEvent('playerClone', { player: playerName, uuid: uuid, restoreAll: !!restoreAll }); }"
		+ "  catch (e) { try { console.warn('[26.3-server] playerClone error:', e); } catch (e2) {} }"
		+ "}")
	private static native void jsDispatchServerPlayerClone(String playerName, String uuid, boolean restoreAll);

	@JSBody(
		params = {"senderName", "command"},
		script = ""
		+ "var b = self.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchSimpleEvent !== 'function') { return false; }"
		+ "try { return !!b.dispatchSimpleEvent('commandExecute', { sender: senderName, command: command }); }"
		+ "catch (e) { try { console.warn('[26.3-server] commandExecute error:', e); } catch (e2) {} return false; }")
	private static native boolean jsDispatchServerCommandExecute(String senderName, String command);
}
