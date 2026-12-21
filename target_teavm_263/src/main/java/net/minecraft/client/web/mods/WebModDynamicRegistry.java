package net.minecraft.client.web.mods;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.minecraft.advancements.triggers.CriterionTrigger;
import net.minecraft.advancements.triggers.ImpossibleTrigger;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.stats.StatFormatter;
import net.minecraft.stats.Stats;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySelector;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelLayerLocation;
import net.minecraft.client.model.geom.ModelLayers;
import net.minecraft.client.model.object.boat.BoatModel;
import net.minecraft.client.model.object.boat.RaftModel;
import net.minecraft.client.renderer.block.FluidModel;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.HangingSignRenderer;
import net.minecraft.client.renderer.blockentity.ShelfRenderer;
import net.minecraft.client.renderer.blockentity.StandingSignRenderer;
import net.minecraft.client.renderer.entity.AbstractBoatRenderer;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.state.BoatRenderState;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.resources.model.ModelManager;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.client.resources.model.sprite.MaterialBaker;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.particles.SimpleParticleType;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Unit;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.RangedAttribute;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.entity.vehicle.boat.Boat;
import net.minecraft.world.entity.vehicle.boat.ChestBoat;
import net.minecraft.world.entity.vehicle.boat.ChestRaft;
import net.minecraft.world.entity.vehicle.boat.Raft;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BoatItem;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.DoubleHighBlockItem;
import net.minecraft.world.item.HangingSignItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemUtils;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.JukeboxPlayable;
import net.minecraft.world.item.JukeboxSong;
import net.minecraft.world.item.PlaceOnWaterBlockItem;
import net.minecraft.world.item.Rarity;
import net.minecraft.world.item.StandingAndWallBlockItem;
import net.minecraft.world.item.component.Consumables;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.ScheduledTickAccess;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BonemealSource;
import net.minecraft.world.level.block.BonemealableBlock;
import net.minecraft.world.level.block.BucketPickup;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.CeilingHangingSignBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.PressurePlateBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.ShelfBlock;
import net.minecraft.world.level.block.SignBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.StandingSignBlock;
import net.minecraft.world.level.block.TintedParticleLeavesBlock;
import net.minecraft.world.level.block.TorchBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.WallHangingSignBlock;
import net.minecraft.world.level.block.WallSignBlock;
import net.minecraft.world.level.block.WallTorchBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.HangingSignBlockEntity;
import net.minecraft.world.level.block.entity.ShelfBlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BlockSetType;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.block.state.properties.WoodType;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;
import org.teavm.jso.JSBody;

/**
 * Append-only, idempotent dynamic placeholder registration into {@link BuiltInRegistries}
 * for JVM-translated mods.
 *
 * <p>Entries are drained from {@code Bridge.drainPendingRegistrationsJson()} and registered
 * in canonical sorted {@code (kindOrder, id)} order on both client and server worker before
 * world open so numeric palette IDs stay identical across Netty/LAN. Vanilla IDs are never
 * overwritten or removed.
 */
public final class WebModDynamicRegistry {

	private static final Set<String> REGISTERED_SOUND_IDS = new HashSet<>();
	private static final Set<String> REGISTERED_FLUID_IDS = new HashSet<>();
	private static final Set<String> REGISTERED_ENTITY_IDS = new HashSet<>();
	private static final Set<String> REGISTERED_BLOCK_IDS = new HashSet<>();
	private static final Set<String> REGISTERED_ITEM_IDS = new HashSet<>();
	private static final Set<String> REGISTERED_TAB_IDS = new HashSet<>();
	private static final Set<String> REGISTERED_ATTRIBUTE_IDS = new HashSet<>();
	private static final Set<String> REGISTERED_CUSTOM_STAT_IDS = new HashSet<>();
	private static final Set<String> REGISTERED_TRIGGER_TYPE_IDS = new HashSet<>();
	private static final Map<String, List<Identifier>> TAB_ITEMS = new HashMap<>();
	private static final Map<String, Set<Identifier>> TAB_ITEM_SETS = new HashMap<>();
	private static final Map<String, String> TAB_ICON_IDS = new HashMap<>();
	private static final Map<Identifier, List<Identifier>> VANILLA_TAB_EXTRA_ITEMS = new HashMap<>();
	private static final Map<Identifier, Set<Identifier>> VANILLA_TAB_EXTRA_SETS = new HashMap<>();
	private static final Identifier FALLBACK_TAB_LOC = Identifier.fromNamespaceAndPath("minecraft_web", "modded_items");
	private static final String FALLBACK_TAB_ID = FALLBACK_TAB_LOC.toString();
	private static final Map<String, Map<String, Set<String>>> BLOCKSTATE_PROPS = new HashMap<>();
	private static final int MAX_INFERRED_BLOCK_STATES = 2048;
	private static final Map<String, Identifier> FLUID_BLOCK_TO_BUCKET_ITEM = new HashMap<>();
	private static final Map<String, WebModFluidPair> DYNAMIC_FLUID_PAIRS = new HashMap<>();
	private static final Map<String, BoatEntitySpec> DYNAMIC_BOAT_SPECS = new HashMap<>();
	private static final Set<Block> DYNAMIC_SIGN_BLOCKS = new HashSet<>();
	private static final Set<Block> DYNAMIC_HANGING_SIGN_BLOCKS = new HashSet<>();
	private static final Set<Block> DYNAMIC_SHELF_BLOCKS = new HashSet<>();
	private static @Nullable BlockEntityType<WebModSignBlockEntity> webSignBeType;
	private static @Nullable BlockEntityType<WebModHangingSignBlockEntity> webHangingSignBeType;
	private static @Nullable BlockEntityType<WebModShelfBlockEntity> webShelfBeType;
	private static boolean clientRenderHooksInstalled = false;
	private static @Nullable List<Property<?>> pendingBlockProps;
	private static int creativeTabColumnCursor = 0;
	private static int dynamicBlockCount = 0;
	/** Returns the number of dynamic mod blocks appended to {@link BuiltInRegistries#BLOCK}. */
	public static int registeredBlockCount() {
		return dynamicBlockCount;
	}

	/** Returns the number of dynamic mod items appended to {@link BuiltInRegistries#ITEM}. */
	public static int registeredItemCount() {
		return REGISTERED_ITEM_IDS.size();
	}

	private WebModDynamicRegistry() {
	}

	/**
	 * Scan a mod JAR's {@code assets/<ns>/blockstates/*.json} definitions (including nested JiJ JARs)
	 * so placeholder {@link WebModBlock} instances register the exact sorted {@link Property} schema
	 * expected by MC 26.3's {@code BlockModelDefinition} loader on both client and server worker.
	 */
	public static void recordBlockstatePropertiesFromJar(final byte[] jarBytes) {
		if (jarBytes == null || jarBytes.length < 22) {
			return;
		}
		try {
			ModJarInspector.extractBlockstateProperties(jarBytes, BLOCKSTATE_PROPS);
		} catch (Throwable t) {
			System.err.println("[WebModDynamicRegistry] blockstate property scan error: " + t.getMessage());
		}
	}

	/**
	 * Returns true when {@code propName=propVal} is a valid {@link Property} entry on a registered
	 * dynamic {@link Block} (used by {@link ModJarInspector} to strip unsupported blockstate properties
	 * from worldgen features before {@code BlockState.CODEC} decodes them).
	 */
	public static boolean isValidBlockStatePropertyValue(final String blockId, final String propName, final String propVal) {
		if (blockId == null || propName == null || propName.isEmpty()) {
			return false;
		}
		Identifier loc = Identifier.tryParse(blockId);
		if (loc == null || !BuiltInRegistries.BLOCK.containsKey(loc)) {
			return false;
		}
		Block blk = BuiltInRegistries.BLOCK.getValue(loc);
		if (blk == null) {
			return false;
		}
		Property<?> prop = blk.getStateDefinition().getProperty(propName);
		if (prop == null) {
			return false;
		}
		return propVal != null && prop.getValue(propVal).isPresent();
	}

	/**
	 * Returns true when {@code id} has been dynamically registered into {@link BuiltInRegistries#SOUND_EVENT},
	 * {@link BuiltInRegistries#BLOCK}, {@link BuiltInRegistries#ITEM}, or {@link BuiltInRegistries#CREATIVE_MODE_TAB}.
	 * Prefer the per-registry predicates or {@link #isRegisteredIdForTagRegistry} so IDs in one registry
	 * never spoof entries in another registry.
	 */
	public static boolean isRegisteredId(final String id) {
		return id != null && !id.isEmpty()
			&& (REGISTERED_BLOCK_IDS.contains(id)
				|| REGISTERED_ITEM_IDS.contains(id)
				|| REGISTERED_SOUND_IDS.contains(id)
				|| REGISTERED_TAB_IDS.contains(id));
	}

	/** Returns true when {@code id} is dynamically registered in {@link BuiltInRegistries#BLOCK}. */
	public static boolean isRegisteredBlockId(final String id) {
		return id != null && !id.isEmpty() && REGISTERED_BLOCK_IDS.contains(id);
	}

	/** Returns true when {@code id} is dynamically registered in {@link BuiltInRegistries#ITEM}. */
	public static boolean isRegisteredItemId(final String id) {
		return id != null && !id.isEmpty() && REGISTERED_ITEM_IDS.contains(id);
	}

	/** Returns true when {@code id} is dynamically registered in {@link BuiltInRegistries#SOUND_EVENT}. */
	public static boolean isRegisteredSoundId(final String id) {
		return id != null && !id.isEmpty() && REGISTERED_SOUND_IDS.contains(id);
	}

	/** Returns true when {@code id} is dynamically registered in {@link BuiltInRegistries#CREATIVE_MODE_TAB}. */
	public static boolean isRegisteredTabId(final String id) {
		return id != null && !id.isEmpty() && REGISTERED_TAB_IDS.contains(id);
	}

	/** Returns true when {@code id} is dynamically registered in {@link BuiltInRegistries#FLUID}. */
	public static boolean isRegisteredFluidId(final String id) {
		return id != null && !id.isEmpty() && REGISTERED_FLUID_IDS.contains(id);
	}

	/** Returns true when {@code id} is dynamically registered in {@link BuiltInRegistries#ENTITY_TYPE}. */
	public static boolean isRegisteredEntityId(final String id) {
		return id != null && !id.isEmpty() && REGISTERED_ENTITY_IDS.contains(id);
	}

	/**
	 * Returns true when {@code id} has been dynamically registered into
	 * {@link BuiltInRegistries#ATTRIBUTE} (kept separate from other registries
	 * so block/item/sound IDs never spoof attribute registry keys).
	 */
	public static boolean isRegisteredAttributeId(final String id) {
		return id != null && !id.isEmpty() && REGISTERED_ATTRIBUTE_IDS.contains(id);
	}

	/** Returns true when {@code id} has been dynamically registered into {@link BuiltInRegistries#CUSTOM_STAT}. */
	public static boolean isRegisteredCustomStatId(final String id) {
		return id != null && !id.isEmpty() && REGISTERED_CUSTOM_STAT_IDS.contains(id);
	}

	/** Returns true when {@code id} has been dynamically registered into {@link BuiltInRegistries#TRIGGER_TYPES}. */
	public static boolean isRegisteredTriggerTypeId(final String id) {
		return id != null && !id.isEmpty() && REGISTERED_TRIGGER_TYPE_IDS.contains(id);
	}

	/**
	 * Returns true only when {@code id} is dynamically registered in the exact built-in registry
	 * corresponding to a datapack tag folder ({@code data/<ns>/tags/<registryFolder>/...}).
	 * Registries never populated by {@link WebModDynamicRegistry} (e.g. {@code entity_type},
	 * {@code fluid}, {@code enchantment}, {@code damage_type}, {@code worldgen/*}) always return {@code false}.
	 */
	public static boolean isRegisteredIdForTagRegistry(final String registryFolder, final String id) {
		if (registryFolder == null || registryFolder.isEmpty() || id == null || id.isEmpty()) {
			return false;
		}
		return switch (registryFolder) {
			case "block", "blocks" -> REGISTERED_BLOCK_IDS.contains(id);
			case "item", "items" -> REGISTERED_ITEM_IDS.contains(id);
			case "fluid", "fluids" -> REGISTERED_FLUID_IDS.contains(id);
			case "entity_type", "entity_types" -> REGISTERED_ENTITY_IDS.contains(id);
			case "sound_event", "sound_events" -> REGISTERED_SOUND_IDS.contains(id);
			case "attribute", "attributes" -> REGISTERED_ATTRIBUTE_IDS.contains(id);
			case "creative_mode_tab", "creative_mode_tabs" -> REGISTERED_TAB_IDS.contains(id);
			case "custom_stat", "custom_stats" -> REGISTERED_CUSTOM_STAT_IDS.contains(id);
			case "trigger_type", "trigger_types" -> REGISTERED_TRIGGER_TYPE_IDS.contains(id);
			default -> false;
		};
	}

	/** Returns the number of dynamic mod attributes tracked in {@link BuiltInRegistries#ATTRIBUTE}. */
	public static int registeredAttributeCount() {
		return REGISTERED_ATTRIBUTE_IDS.size();
	}

	/** Returns the number of dynamic mod custom stats tracked in {@link BuiltInRegistries#CUSTOM_STAT}. */
	public static int registeredCustomStatCount() {
		return REGISTERED_CUSTOM_STAT_IDS.size();
	}

	/** Returns the number of dynamic mod trigger types tracked in {@link BuiltInRegistries#TRIGGER_TYPES}. */
	public static int registeredTriggerTypeCount() {
		return REGISTERED_TRIGGER_TYPE_IDS.size();
	}

	public static int registeredCount() {
		return REGISTERED_SOUND_IDS.size()
			+ REGISTERED_BLOCK_IDS.size()
			+ REGISTERED_ITEM_IDS.size()
			+ REGISTERED_TAB_IDS.size()
			+ REGISTERED_ATTRIBUTE_IDS.size()
			+ REGISTERED_CUSTOM_STAT_IDS.size()
			+ REGISTERED_TRIGGER_TYPE_IDS.size();
	}

	/**
	 * Checks whether {@code id} exists in a live static {@link BuiltInRegistries} table once
	 * bootstrapped (catching both custom-namespace IDs AND custom entries registered under the
	 * {@code minecraft:} namespace). Before {@code Bootstrap.bootStrap()} runs (empty registry),
	 * treats valid {@code minecraft:} / unqualified IDs as known and non-vanilla namespaces as unknown.
	 */
	private static boolean isKnownBuiltInKey(final net.minecraft.core.Registry<?> registry, final String id) {
		if (id == null || id.isEmpty() || id.startsWith("#")) {
			return true;
		}
		Identifier loc = Identifier.tryParse(id);
		if (loc == null) {
			return true;
		}
		if (registry.size() > 0) {
			return registry.containsKey(loc);
		}
		return "minecraft".equals(loc.getNamespace());
	}

	/** Returns true when {@code id} exists in {@link BuiltInRegistries#DATA_COMPONENT_TYPE}. */
	public static boolean isKnownDataComponentType(final String id) {
		return isKnownBuiltInKey(BuiltInRegistries.DATA_COMPONENT_TYPE, id);
	}

	/** Returns true when {@code id} exists in {@link BuiltInRegistries#POTION}. */
	public static boolean isKnownPotion(final String id) {
		return isKnownBuiltInKey(BuiltInRegistries.POTION, id);
	}

	/** Returns true when {@code id} exists in {@link BuiltInRegistries#MOB_EFFECT}. */
	public static boolean isKnownMobEffect(final String id) {
		return isKnownBuiltInKey(BuiltInRegistries.MOB_EFFECT, id);
	}

	/** Returns true when {@code id} exists in {@link BuiltInRegistries#CONTEXT_INT_PROVIDER_TYPE}. */
	public static boolean isKnownContextIntProviderType(final String id) {
		return isKnownBuiltInKey(BuiltInRegistries.CONTEXT_INT_PROVIDER_TYPE, id);
	}

	/** Returns true when {@code id} exists in {@link BuiltInRegistries#CONTEXT_FLOAT_PROVIDER_TYPE}. */
	public static boolean isKnownContextFloatProviderType(final String id) {
		return isKnownBuiltInKey(BuiltInRegistries.CONTEXT_FLOAT_PROVIDER_TYPE, id);
	}

	/** Returns true when {@code id} exists in {@link BuiltInRegistries#LOOT_CONDITION_TYPE}. */
	public static boolean isKnownLootConditionType(final String id) {
		return isKnownBuiltInKey(BuiltInRegistries.LOOT_CONDITION_TYPE, id);
	}

	public static int drainAndRegisterFromBridge(final boolean isServer) {
		String json = jsDrainPendingRegistrations();
		if (json == null || json.isEmpty() || "[]".equals(json)) {
			return 0;
		}
		return drainAndRegister(json, isServer);
	}

	public static int drainAndRegister(final String pendingJson, final boolean isServer) {
		if (pendingJson == null || pendingJson.isEmpty()) {
			return 0;
		}
		JsonArray arr;
		try {
			JsonElement root = JsonParser.parseString(pendingJson);
			if (!root.isJsonArray()) {
				return 0;
			}
			arr = root.getAsJsonArray();
		} catch (Throwable t) {
			System.err.println("[WebModDynamicRegistry] Invalid registration JSON: " + t.getMessage());
			return 0;
		}
		if (arr.isEmpty()) {
			return 0;
		}

		List<RegSpec> specs = new ArrayList<>(arr.size());
		for (int i = 0; i < arr.size(); i++) {
			JsonElement el = arr.get(i);
			if (!el.isJsonObject()) {
				continue;
			}
			JsonObject obj = el.getAsJsonObject();
			String kind = getString(obj, "kind", "");
			if (kind.isEmpty()) {
				kind = getString(obj, "type", "");
			}
			String idStr = getString(obj, "id", "");
			int ko = kindOrder(kind);
			if (ko < 0 || idStr.isEmpty()) {
				continue;
			}
			Identifier loc = Identifier.tryParse(idStr);
			if (loc == null) {
				continue;
			}
			JsonObject props = obj.has("props") && obj.get("props").isJsonObject()
				? obj.getAsJsonObject("props")
				: null;
			if (props == null && ko == 7 && obj.has("items") && obj.get("items").isJsonArray()) {
				props = obj;
			}
			specs.add(new RegSpec(ko, kind, loc.toString(), loc, props));
		}
		if (specs.isEmpty()) {
			return 0;
		}

		// Auto-ensure paired source/flowing fluids and dynamic boat EntityTypes when mods only register one side.
		Set<String> seenFluidKeys = new HashSet<>();
		Set<String> seenEntityKeys = new HashSet<>();
		for (RegSpec s : specs) {
			if (s.kindOrder == 1) seenFluidKeys.add(s.idStr);
			else if (s.kindOrder == 2) seenEntityKeys.add(s.idStr);
		}
		List<RegSpec> synthetic = new ArrayList<>();
		for (RegSpec s : specs) {
			if (s.kindOrder == 1) {
				String base = fluidBasePath(s.loc.getPath());
				Identifier srcLoc = Identifier.fromNamespaceAndPath(s.loc.getNamespace(), base);
				Identifier flwLoc = Identifier.fromNamespaceAndPath(s.loc.getNamespace(), "flowing_" + base);
				if (seenFluidKeys.add(srcLoc.toString())) {
					JsonObject p = new JsonObject();
					p.addProperty("isSource", true);
					synthetic.add(new RegSpec(1, "fluid", srcLoc.toString(), srcLoc, p));
				}
				if (seenFluidKeys.add(flwLoc.toString())) {
					JsonObject p = new JsonObject();
					p.addProperty("isSource", false);
					synthetic.add(new RegSpec(1, "fluid", flwLoc.toString(), flwLoc, p));
				}
			} else if (s.kindOrder == 4) {
				String ik = resolveItemKind(s.idStr, s.loc, s.props);
				if ("boat".equals(ik)) {
					String boatEntStr = getString(s.props, "boatEntityId", s.idStr);
					Identifier etLoc = Identifier.tryParse(boatEntStr);
					if (etLoc != null && !"minecraft".equals(etLoc.getNamespace()) && seenEntityKeys.add(etLoc.toString())) {
						JsonObject p = new JsonObject();
						boolean hasChest = getBool(s.props, "hasChest", etLoc.getPath().contains("chest_"));
						boolean isRaft = getBool(s.props, "isRaft", etLoc.getPath().contains("raft"));
						p.addProperty("entityKind", hasChest ? "chest_boat" : "boat");
						p.addProperty("isRaft", isRaft);
						p.addProperty("dropItemId", s.idStr);
						synthetic.add(new RegSpec(2, "entity_type", etLoc.toString(), etLoc, p));
					}
				}
			}
		}
		if (!synthetic.isEmpty()) {
			specs.addAll(synthetic);
		}

		// Canonical order ensures identical palette numeric IDs between client and server worker.
		specs.sort(Comparator.comparingInt((RegSpec s) -> s.kindOrder).thenComparing(s -> s.idStr));

		if (!isServer) {
			installClientRenderHooks();
		}

		boolean needSound = false;
		boolean needFluid = false;
		boolean needEntity = false;
		boolean needBlock = false;
		boolean needItem = false;
		boolean needTab = false;
		boolean needAttr = false;
		boolean needCustomStat = false;
		boolean needTriggerType = false;
		boolean needDynamicBeTypes = false;
		boolean hasTabUpdates = false;
		boolean needItemComponentRepair = false;
		for (RegSpec s : specs) {
			boolean isVanillaNs = "minecraft".equals(s.loc.getNamespace());
			switch (s.kindOrder) {
				case 0 -> {
					if (!BuiltInRegistries.SOUND_EVENT.containsKey(s.loc)) needSound = true;
					else if (!isVanillaNs) REGISTERED_SOUND_IDS.add(s.idStr);
				}
				case 1 -> {
					if (!isVanillaNs) {
						if (!BuiltInRegistries.FLUID.containsKey(s.loc)) needFluid = true;
						else REGISTERED_FLUID_IDS.add(s.idStr);
					}
				}
				case 2 -> {
					if (!isVanillaNs && isDynamicBoatEntitySpec(s.loc, s.props)) {
						if (!BuiltInRegistries.ENTITY_TYPE.containsKey(s.loc)) needEntity = true;
						else REGISTERED_ENTITY_IDS.add(s.idStr);
					}
				}
				case 3 -> {
					if (!BuiltInRegistries.BLOCK.containsKey(s.loc)) {
						needBlock = true;
						String bk = resolveBlockKind(s.idStr, s.props);
						if ("sign".equals(bk) || "wall_sign".equals(bk) || "hanging_sign".equals(bk)
								|| "wall_hanging_sign".equals(bk) || "shelf".equals(bk)) {
							needDynamicBeTypes = true;
						}
					} else if (!isVanillaNs) {
						REGISTERED_BLOCK_IDS.add(s.idStr);
					}
				}
				case 4 -> {
					if (!BuiltInRegistries.ITEM.containsKey(s.loc)) {
						needItem = true;
					} else {
						if (!isVanillaNs) REGISTERED_ITEM_IDS.add(s.idStr);
						Item existing = BuiltInRegistries.ITEM.getValue(s.loc);
						if (existing != null && !existing.builtInRegistryHolder().areComponentsBound()) {
							needItemComponentRepair = true;
						}
					}
					if (s.props != null && (s.props.has("tabId") || s.props.has("tabIds"))) {
						hasTabUpdates = true;
					}
				}
				case 5 -> {
					if (!BuiltInRegistries.CREATIVE_MODE_TAB.containsKey(s.loc)) needTab = true;
					else if (!isVanillaNs) REGISTERED_TAB_IDS.add(s.idStr);
					if (s.props != null && (s.props.has("items") || s.props.has("iconId"))) {
						hasTabUpdates = true;
					}
				}
				case 6 -> {
					if (!isVanillaNs) {
						if (!BuiltInRegistries.ATTRIBUTE.containsKey(s.loc)) needAttr = true;
						else REGISTERED_ATTRIBUTE_IDS.add(s.idStr);
					}
				}
				case 7 -> hasTabUpdates = true;
				case 8 -> {
					if (!BuiltInRegistries.CUSTOM_STAT.containsKey(s.loc)) needCustomStat = true;
					else if (!isVanillaNs) REGISTERED_CUSTOM_STAT_IDS.add(s.idStr);
				}
				case 9 -> {
					if (!BuiltInRegistries.TRIGGER_TYPES.containsKey(s.loc)) needTriggerType = true;
					else if (!isVanillaNs) REGISTERED_TRIGGER_TYPE_IDS.add(s.idStr);
				}
				default -> {
				}
			}
		}

		if (!BuiltInRegistries.CREATIVE_MODE_TAB.containsKey(FALLBACK_TAB_LOC)
				&& (needItem || hasUntabbedDynamicItem())) {
			needTab = true;
		}

		if (!needSound && !needFluid && !needEntity && !needBlock && !needItem && !needTab && !needAttr && !needCustomStat && !needTriggerType && !hasTabUpdates && !needItemComponentRepair) {
			return 0;
		}

		if (needDynamicBeTypes) {
			ensureDynamicBlockEntityTypes();
		}

		MappedRegistry<SoundEvent> soundReg = needSound && BuiltInRegistries.SOUND_EVENT instanceof MappedRegistry<?> mr
			? castReg(mr) : null;
		MappedRegistry<Fluid> fluidReg = needFluid && BuiltInRegistries.FLUID instanceof MappedRegistry<?> mr
			? castReg(mr) : null;
		MappedRegistry<EntityType<?>> entityReg = needEntity && BuiltInRegistries.ENTITY_TYPE instanceof MappedRegistry<?> mr
			? castReg(mr) : null;
		MappedRegistry<Block> blockReg = needBlock && BuiltInRegistries.BLOCK instanceof MappedRegistry<?> mr
			? castReg(mr) : null;
		MappedRegistry<Item> itemReg = needItem && BuiltInRegistries.ITEM instanceof MappedRegistry<?> mr
			? castReg(mr) : null;
		MappedRegistry<CreativeModeTab> tabReg = needTab && BuiltInRegistries.CREATIVE_MODE_TAB instanceof MappedRegistry<?> mr
			? castReg(mr) : null;
		MappedRegistry<Attribute> attrReg = needAttr && BuiltInRegistries.ATTRIBUTE instanceof MappedRegistry<?> mr
			? castReg(mr) : null;
		MappedRegistry<Identifier> customStatReg = needCustomStat && BuiltInRegistries.CUSTOM_STAT instanceof MappedRegistry<?> mr
			? castReg(mr) : null;
		MappedRegistry<CriterionTrigger<?>> triggerTypeReg = needTriggerType && BuiltInRegistries.TRIGGER_TYPES instanceof MappedRegistry<?> mr
			? castReg(mr) : null;

		int added = 0;
		int blocksAdded = 0;
		boolean tabsChanged = false;
		try {
			if (soundReg != null) soundReg.webSetFrozen(false);
			if (fluidReg != null) fluidReg.webSetFrozen(false);
			if (entityReg != null) entityReg.webSetFrozen(false);
			if (blockReg != null) blockReg.webSetFrozen(false);
			if (itemReg != null) itemReg.webSetFrozen(false);
			if (tabReg != null) tabReg.webSetFrozen(false);
			if (attrReg != null) attrReg.webSetFrozen(false);
			if (customStatReg != null) customStatReg.webSetFrozen(false);
			if (triggerTypeReg != null) triggerTypeReg.webSetFrozen(false);

			for (RegSpec s : specs) {
				try {
					if (s.kindOrder == 0 && soundReg != null) {
						if (!soundReg.containsKey(s.loc)) {
							ResourceKey<SoundEvent> key = ResourceKey.create(Registries.SOUND_EVENT, s.loc);
							soundReg.register(key, SoundEvent.createVariableRangeEvent(s.loc), RegistrationInfo.BUILT_IN);
							added++;
						}
						if (!"minecraft".equals(s.loc.getNamespace())) {
							REGISTERED_SOUND_IDS.add(s.idStr);
						}
					} else if (s.kindOrder == 1 && fluidReg != null) {
						if (!"minecraft".equals(s.loc.getNamespace()) && !fluidReg.containsKey(s.loc)) {
							String base = fluidBasePath(s.loc.getPath());
							String pairKey = s.loc.getNamespace() + ":" + base;
							WebModFluidPair pair = DYNAMIC_FLUID_PAIRS.computeIfAbsent(pairKey,
								k -> new WebModFluidPair(s.loc.getNamespace(), base));
							int tickDelay = getInt(s.props, "tickDelay", 0);
							if (tickDelay > 0) {
								pair.tickDelay = tickDelay;
							}
							String bktId = getString(s.props, "bucketId", "");
							if (!bktId.isEmpty()) {
								Identifier bl = Identifier.tryParse(bktId);
								if (bl != null) pair.bucketItemLoc = bl;
							}
							boolean isSrc = getBool(s.props, "isSource", !s.loc.getPath().startsWith("flowing_") && !s.loc.getPath().endsWith("_flowing"));
							WebModFlowingFluid fluidObj = isSrc ? new WebModFlowingFluid.Source(pair) : new WebModFlowingFluid.Flowing(pair);
							if (isSrc) {
								pair.source = fluidObj;
								pair.sourceLoc = s.loc;
							} else {
								pair.flowing = fluidObj;
								pair.flowingLoc = s.loc;
							}
							ResourceKey<Fluid> key = ResourceKey.create(Registries.FLUID, s.loc);
							fluidReg.register(key, fluidObj, RegistrationInfo.BUILT_IN);
							for (FluidState fs : fluidObj.getStateDefinition().getPossibleStates()) {
								Fluid.FLUID_STATE_REGISTRY.add(fs);
							}
							REGISTERED_FLUID_IDS.add(s.idStr);
							added++;
						}
					} else if (s.kindOrder == 2 && entityReg != null) {
						if (!"minecraft".equals(s.loc.getNamespace()) && isDynamicBoatEntitySpec(s.loc, s.props)
								&& !entityReg.containsKey(s.loc)) {
							boolean hasChest = "chest_boat".equals(getString(s.props, "entityKind", ""))
								|| s.loc.getPath().contains("chest_");
							boolean isRaft = getBool(s.props, "isRaft", s.loc.getPath().contains("raft"));
							String dropStr = getString(s.props, "dropItemId", s.idStr);
							Identifier dropLoc = Identifier.tryParse(dropStr);
							if (dropLoc == null) dropLoc = s.loc;
							final Identifier finalDropLoc = dropLoc;
							ResourceKey<EntityType<?>> key = ResourceKey.create(Registries.ENTITY_TYPE, s.loc);
							EntityType<? extends AbstractBoat> et;
							if (isRaft) {
								et = hasChest
									? EntityType.Builder.<ChestRaft>of(
										(t, lvl) -> new ChestRaft(t, lvl, () -> resolveBoatDropItem(finalDropLoc)), MobCategory.MISC)
										.noLootTable().sized(1.375F, 0.5625F).eyeHeight(0.5625F).clientTrackingRange(10).build(key)
									: EntityType.Builder.<Raft>of(
										(t, lvl) -> new Raft(t, lvl, () -> resolveBoatDropItem(finalDropLoc)), MobCategory.MISC)
										.noLootTable().sized(1.375F, 0.5625F).eyeHeight(0.5625F).clientTrackingRange(10).build(key);
							} else {
								et = hasChest
									? EntityType.Builder.<ChestBoat>of(
										(t, lvl) -> new ChestBoat(t, lvl, () -> resolveBoatDropItem(finalDropLoc)), MobCategory.MISC)
										.noLootTable().sized(1.375F, 0.5625F).eyeHeight(0.5625F).clientTrackingRange(10).build(key)
									: EntityType.Builder.<Boat>of(
										(t, lvl) -> new Boat(t, lvl, () -> resolveBoatDropItem(finalDropLoc)), MobCategory.MISC)
										.noLootTable().sized(1.375F, 0.5625F).eyeHeight(0.5625F).clientTrackingRange(10).build(key);
							}
							entityReg.register(key, et, RegistrationInfo.BUILT_IN);
							DYNAMIC_BOAT_SPECS.put(s.idStr, new BoatEntitySpec(et, s.loc, hasChest, isRaft));
							REGISTERED_ENTITY_IDS.add(s.idStr);
							added++;
						}
					} else if (s.kindOrder == 3 && blockReg != null) {
						if (!blockReg.containsKey(s.loc)) {
							ResourceKey<Block> key = ResourceKey.create(Registries.BLOCK, s.loc);
							String blockKind = resolveBlockKind(s.idStr, s.props);
							BlockBehaviour.Properties bp = buildBlockProps(key, blockKind, s.props);
							boolean noCol = isNoCollisionBlock(blockKind, s.props);
							boolean isLiq = "liquid".equals(blockKind) || getBool(s.props, "liquid", false);
							Block blk = tryCreateRealVanillaBlock(s.loc, s.idStr, blockKind, isLiq, bp, s.props);
							if (blk == null) {
								List<Property<?>> inferred = buildInferredProperties(s.idStr);
								pendingBlockProps = inferred.isEmpty() ? null : inferred;
								try {
									blk = new WebModBlock(s.idStr, blockKind, noCol, isLiq, bp);
								} catch (Throwable propErr) {
									System.err.println("[WebModDynamicRegistry] Falling back to default state for "
										+ s.idStr + ": " + propErr.getMessage());
									pendingBlockProps = null;
									blk = new WebModBlock(s.idStr, blockKind, noCol, isLiq, bp);
								} finally {
									pendingBlockProps = null;
								}
							}
							blockReg.register(key, blk, RegistrationInfo.BUILT_IN);
							for (BlockState state : blk.getStateDefinition().getPossibleStates()) {
								Block.BLOCK_STATE_REGISTRY.add(state);
								state.initCache();
							}
							dynamicBlockCount++;
							blocksAdded++;
							added++;
						}
						if (!"minecraft".equals(s.loc.getNamespace())) {
							REGISTERED_BLOCK_IDS.add(s.idStr);
						}
					} else if (s.kindOrder == 4) {
						if (itemReg != null && !itemReg.containsKey(s.loc)) {
							ResourceKey<Item> key = ResourceKey.create(Registries.ITEM, s.loc);
							Item.Properties ip = buildItemProps(key, s.props);
							String itemKind = resolveItemKind(s.idStr, s.loc, s.props);
							boolean isBlockItem = getBool(s.props, "blockItem", false)
								|| (s.props != null && s.props.has("blockId"));
							Block targetBlock = null;
							if (isBlockItem) {
								String bIdStr = getString(s.props, "blockId", s.idStr);
								Identifier bLoc = Identifier.tryParse(bIdStr);
								if (bLoc != null && BuiltInRegistries.BLOCK.containsKey(bLoc)) {
									targetBlock = BuiltInRegistries.BLOCK.getValue(bLoc);
								}
							} else if (itemKind.isEmpty() && BuiltInRegistries.BLOCK.containsKey(s.loc) && REGISTERED_BLOCK_IDS.contains(s.idStr)) {
								targetBlock = BuiltInRegistries.BLOCK.getValue(s.loc);
							}
							Item item;
							if ("bucket".equals(itemKind)) {
								String fluidId = getString(s.props, "fluidId", "");
								applyDynamicItemDescription(ip, s.loc, s.props, false);
								FlowingFluid resolvedFluid = resolveSourceFlowingFluid(fluidId, s.loc);
								if (resolvedFluid != null) {
									item = new BucketItem(resolvedFluid, ip);
									if (resolvedFluid instanceof WebModFlowingFluid wf) {
										wf.pair.bucketItemLoc = s.loc;
									}
								} else {
									item = new WebModBucketItem(s.idStr, fluidId, ip);
								}
								Identifier fluidBlkLoc = resolveFluidBlockId(fluidId, s.loc);
								if (fluidBlkLoc != null) {
									FLUID_BLOCK_TO_BUCKET_ITEM.put(fluidBlkLoc.toString(), s.loc);
								}
							} else if ("boat".equals(itemKind)) {
								boolean hasChest = getBool(s.props, "hasChest", s.loc.getPath().contains("chest_"));
								boolean isRaft = getBool(s.props, "isRaft", s.loc.getPath().contains("raft"));
								String boatEntStr = getString(s.props, "boatEntityId", s.idStr);
								BoatEntitySpec dynSpec = DYNAMIC_BOAT_SPECS.get(boatEntStr);
								if (dynSpec == null) {
									dynSpec = DYNAMIC_BOAT_SPECS.get(s.idStr);
								}
								EntityType<? extends AbstractBoat> boatType = dynSpec != null
									? dynSpec.entityType
									: (isRaft
										? (hasChest ? EntityTypes.BAMBOO_CHEST_RAFT : EntityTypes.BAMBOO_RAFT)
										: (hasChest ? EntityTypes.OAK_CHEST_BOAT : EntityTypes.OAK_BOAT));
								applyDynamicItemDescription(ip, s.loc, s.props, false);
								item = new WebModBoatItem(s.idStr, boatType, ip);
							} else if (targetBlock != null) {
								Block wallBlock = resolvePairedWallBlock(s.loc, targetBlock, s.props);
								boolean isSignTarget = targetBlock instanceof SignBlock || getBool(s.props, "signText", false);
								boolean isHangingSign = targetBlock instanceof CeilingHangingSignBlock
									|| "hanging_sign".equals(itemKind) || s.loc.getPath().endsWith("_hanging_sign");
								applyDynamicItemDescription(ip, s.loc, s.props, true);
								if (isSignTarget) {
									ip.signText();
								}
								if (isHangingSign && wallBlock != null) {
									item = new HangingSignItem(targetBlock, wallBlock, ip);
								} else if (wallBlock != null) {
									item = new StandingAndWallBlockItem(targetBlock, wallBlock, Direction.DOWN, ip);
								} else if ("double_high".equals(itemKind) || targetBlock instanceof DoorBlock || targetBlock instanceof DoublePlantBlock) {
									item = new DoubleHighBlockItem(targetBlock, ip);
								} else if ("place_on_water".equals(itemKind)) {
									item = new PlaceOnWaterBlockItem(targetBlock, ip);
								} else {
									item = new WebModBlockItem(s.idStr, targetBlock, null, ip);
								}
								Item.BY_BLOCK.putIfAbsent(targetBlock, item);
								if (wallBlock != null) {
									Item.BY_BLOCK.putIfAbsent(wallBlock, item);
								}
							} else {
								applyDynamicItemDescription(ip, s.loc, s.props, false);
								item = new WebModItem(s.idStr, ip);
							}
							itemReg.register(key, item, RegistrationInfo.BUILT_IN);
							registerSafeDelayedItemInitializers(key, s.props);
							bindDynamicItemComponents(item, s.loc, s.props);
							added++;
							tabsChanged = true;
						} else if (BuiltInRegistries.ITEM.containsKey(s.loc)) {
							Item existing = BuiltInRegistries.ITEM.getValue(s.loc);
							if (existing != null && !existing.builtInRegistryHolder().areComponentsBound()) {
								bindDynamicItemComponents(existing, s.loc, s.props);
								tabsChanged = true;
							}
						}
						if (!"minecraft".equals(s.loc.getNamespace())) {
							REGISTERED_ITEM_IDS.add(s.idStr);
						}
						if (s.props != null) {
							String tabId = getString(s.props, "tabId", "");
							if (!tabId.isEmpty() && addItemToTab(tabId, s.loc)) {
								tabsChanged = true;
							}
							if (s.props.has("tabIds") && s.props.get("tabIds").isJsonArray()) {
								JsonArray tabArr = s.props.getAsJsonArray("tabIds");
								for (int ti = 0; ti < tabArr.size(); ti++) {
									JsonElement te = tabArr.get(ti);
									if (te != null && te.isJsonPrimitive()) {
										String tid = te.getAsString();
										if (!tid.isEmpty() && addItemToTab(tid, s.loc)) {
											tabsChanged = true;
										}
									}
								}
							}
						}
					} else if (s.kindOrder == 5) {
						String iconId = getString(s.props, "iconId", "");
						if (!iconId.isEmpty()) {
							String prevIcon = TAB_ICON_IDS.put(s.idStr, iconId);
							if (!iconId.equals(prevIcon)) {
								tabsChanged = true;
							}
						}
						if (tabReg != null && !tabReg.containsKey(s.loc)) {
							ResourceKey<CreativeModeTab> key = ResourceKey.create(Registries.CREATIVE_MODE_TAB, s.loc);
							String title = getString(s.props, "title", s.loc.getNamespace() + "." + s.loc.getPath());
							String tabKeyStr = s.idStr;
							int col = creativeTabColumnCursor++ % 6;
							CreativeModeTab tab = net.minecraft.world.item.WebModCreativeTabHelper.buildTab(
								col,
								title,
								() -> resolveTabIcon(tabKeyStr),
								() -> TAB_ITEMS.get(tabKeyStr));
							tabReg.register(key, tab, RegistrationInfo.BUILT_IN);
							added++;
							tabsChanged = true;
						}
						if (!"minecraft".equals(s.loc.getNamespace())) {
							REGISTERED_TAB_IDS.add(s.idStr);
						}
						if (s.props != null && s.props.has("items") && s.props.get("items").isJsonArray()) {
							if (ingestTabItemsArray(s.idStr, s.props.getAsJsonArray("items"))) {
								tabsChanged = true;
							}
						}
					} else if (s.kindOrder == 6 && attrReg != null) {
						if (!"minecraft".equals(s.loc.getNamespace())) {
							if (!attrReg.containsKey(s.loc)) {
								ResourceKey<Attribute> key = ResourceKey.create(Registries.ATTRIBUTE, s.loc);
								Attribute attr = buildAttribute(s.loc, s.props);
								attrReg.register(key, attr, RegistrationInfo.BUILT_IN);
								added++;
							}
							REGISTERED_ATTRIBUTE_IDS.add(s.idStr);
						}
					} else if (s.kindOrder == 7) {
						if (s.props != null && s.props.has("items") && s.props.get("items").isJsonArray()) {
							if (ingestTabItemsArray(s.idStr, s.props.getAsJsonArray("items"))) {
								tabsChanged = true;
							}
						}
					} else if (s.kindOrder == 8 && customStatReg != null) {
						if (!customStatReg.containsKey(s.loc)) {
							ResourceKey<Identifier> key = ResourceKey.create(Registries.CUSTOM_STAT, s.loc);
							customStatReg.register(key, s.loc, RegistrationInfo.BUILT_IN);
							Stats.CUSTOM.get(s.loc, resolveStatFormatter(s.props));
							added++;
						}
						if (!"minecraft".equals(s.loc.getNamespace())) {
							REGISTERED_CUSTOM_STAT_IDS.add(s.idStr);
						}
					} else if (s.kindOrder == 9 && triggerTypeReg != null) {
						if (!triggerTypeReg.containsKey(s.loc)) {
							ResourceKey<CriterionTrigger<?>> key = ResourceKey.create(Registries.TRIGGER_TYPE, s.loc);
							// Distinct ImpossibleTrigger instance per key (MappedRegistry.byValue is an IdentityHashMap);
							// its TriggerInstance.CODEC uses MapCodec.unitCodec so arbitrary advancement conditions decode cleanly.
							triggerTypeReg.register(key, new ImpossibleTrigger(), RegistrationInfo.BUILT_IN);
							REGISTERED_TRIGGER_TYPE_IDS.add(s.idStr);
							added++;
						} else if (!"minecraft".equals(s.loc.getNamespace())) {
							REGISTERED_TRIGGER_TYPE_IDS.add(s.idStr);
						}
					}
				} catch (Throwable entryErr) {
					System.err.println("[WebModDynamicRegistry] Failed to register "
						+ s.kind + " " + s.idStr + " (" + (isServer ? "server" : "client") + "): " + entryErr.getMessage());
				}
			}

			if (tabReg != null && !tabReg.containsKey(FALLBACK_TAB_LOC) && hasUntabbedDynamicItem()) {
				try {
					ResourceKey<CreativeModeTab> key = ResourceKey.create(Registries.CREATIVE_MODE_TAB, FALLBACK_TAB_LOC);
					int col = creativeTabColumnCursor++ % 6;
					CreativeModeTab fallbackTab = net.minecraft.world.item.WebModCreativeTabHelper.buildTab(
						col,
						"Modded Items",
						WebModDynamicRegistry::resolveFallbackTabIcon,
						WebModDynamicRegistry::collectUntabbedDynamicItems);
					tabReg.register(key, fallbackTab, RegistrationInfo.BUILT_IN);
					REGISTERED_TAB_IDS.add(FALLBACK_TAB_ID);
					added++;
					tabsChanged = true;
				} catch (Throwable fbErr) {
					System.err.println("[WebModDynamicRegistry] Failed to register fallback Modded Items tab: " + fbErr.getMessage());
				}
			}
		} finally {
			safeRefreeze(soundReg, "SOUND_EVENT");
			safeRefreeze(fluidReg, "FLUID");
			safeRefreeze(entityReg, "ENTITY_TYPE");
			safeRefreeze(blockReg, "BLOCK");
			safeRefreeze(itemReg, "ITEM");
			safeRefreeze(tabReg, "CREATIVE_MODE_TAB");
			safeRefreeze(attrReg, "ATTRIBUTE");
			safeRefreeze(customStatReg, "CUSTOM_STAT");
			safeRefreeze(triggerTypeReg, "TRIGGER_TYPES");
		}
		if (tabsChanged) {
			net.minecraft.world.item.WebModCreativeTabHelper.invalidateTabCache();
		}
		if (!isServer && blocksAdded > 0) {
			net.minecraft.client.web.WebMeshWorker.bumpRegistryEpoch();
		}
		return added;
	}

	private static void safeRefreeze(final @Nullable MappedRegistry<?> reg, final String name) {
		if (reg == null) {
			return;
		}
		try {
			reg.webSetFrozen(true);
		} catch (Throwable error) {
			System.err.println("[WebModDynamicRegistry] Failed to refreeze " + name + ": " + error);
		}
	}

	private static void bindDynamicItemComponents(final Item item, final Identifier loc, final @Nullable JsonObject props) {
		if (item == null) {
			return;
		}
		Holder.Reference<Item> holder = item.builtInRegistryHolder();
		if (holder == null || holder.areComponentsBound()) {
			return;
		}
		DataComponentMap.Builder cb = DataComponentMap.builder()
			.addAll(DataComponents.COMMON_ITEM_COMPONENTS)
			.set(DataComponents.ITEM_NAME, Component.translatable(item.getDescriptionId()))
			.set(DataComponents.ITEM_MODEL, loc);
		if (props != null) {
			int maxDamage = getInt(props, "maxDamage", 0);
			if (maxDamage > 0) {
				cb.set(DataComponents.MAX_DAMAGE, Integer.valueOf(maxDamage));
				cb.set(DataComponents.DAMAGE, Integer.valueOf(0));
				cb.set(DataComponents.MAX_STACK_SIZE, Integer.valueOf(1));
			} else {
				int maxStack = getInt(props, "maxStack", 64);
				if (maxStack > 0 && maxStack <= 99 && maxStack != 64) {
					cb.set(DataComponents.MAX_STACK_SIZE, Integer.valueOf(maxStack));
				}
			}
			if (props.has("food") && props.get("food").isJsonObject()) {
				JsonObject f = props.getAsJsonObject("food");
				FoodProperties.Builder fb = new FoodProperties.Builder()
					.nutrition(Math.max(0, getInt(f, "nut", 2)))
					.saturationModifier(Math.max(0.0F, getFloat(f, "sat", 0.3F)));
				if (getBool(f, "always", false)) {
					fb.alwaysEdible();
				}
				cb.set(DataComponents.FOOD, fb.build());
				cb.set(DataComponents.CONSUMABLE, Consumables.DEFAULT_FOOD);
			}
			String rarityStr = getString(props, "rarity", "");
			if (!rarityStr.isEmpty()) {
				Rarity rar = resolveRarity(rarityStr);
				if (rar != null) {
					cb.set(DataComponents.RARITY, rar);
				}
			}
			if (getBool(props, "signText", false)
					|| item instanceof HangingSignItem
					|| (item instanceof StandingAndWallBlockItem sw && sw.getBlock() instanceof SignBlock)) {
				cb.set(DataComponents.SIGN_TEXT_FRONT, SignText.EMPTY);
				cb.set(DataComponents.SIGN_TEXT_BACK, SignText.EMPTY);
			}
		} else if (item instanceof HangingSignItem
				|| (item instanceof StandingAndWallBlockItem sw && sw.getBlock() instanceof SignBlock)) {
			cb.set(DataComponents.SIGN_TEXT_FRONT, SignText.EMPTY);
			cb.set(DataComponents.SIGN_TEXT_BACK, SignText.EMPTY);
		}
		holder.bindComponents(cb.build());
	}

	private static void registerSafeDelayedItemInitializers(final ResourceKey<Item> key, final @Nullable JsonObject props) {
		if (props == null) {
			return;
		}
		String songStr = getString(props, "jukeboxSong", "");
		if (!songStr.isEmpty()) {
			Identifier songLoc = Identifier.tryParse(songStr);
			if (songLoc != null) {
				ResourceKey<JukeboxSong> songKey = ResourceKey.create(Registries.JUKEBOX_SONG, songLoc);
				BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.add(key, (builder, lookup, itemKey) ->
					lookup.lookup(Registries.JUKEBOX_SONG)
						.flatMap(reg -> reg.get(songKey))
						.ifPresent(holder -> builder.set(DataComponents.JUKEBOX_PLAYABLE, new JukeboxPlayable(holder)))
				);
			}
		}
	}

	private static @Nullable Rarity resolveRarity(final String s) {
		return switch (s.trim().toUpperCase(Locale.ROOT)) {
			case "COMMON" -> Rarity.COMMON;
			case "UNCOMMON" -> Rarity.UNCOMMON;
			case "RARE" -> Rarity.RARE;
			case "EPIC" -> Rarity.EPIC;
			default -> null;
		};
	}

	private static @Nullable Identifier resolveFluidBlockId(final String fluidId, final Identifier bucketItemLoc) {
		if (fluidId != null && !fluidId.isEmpty()) {
			Identifier fl = Identifier.tryParse(fluidId);
			if (fl != null) {
				if (BuiltInRegistries.BLOCK.containsKey(fl)) {
					return fl;
				}
				String p = fl.getPath();
				String stripped = p.startsWith("flowing_") ? p.substring(8)
					: (p.startsWith("source_") ? p.substring(7)
						: (p.startsWith("still_") ? p.substring(6) : p));
				if (!stripped.equals(p)) {
					Identifier cand = Identifier.fromNamespaceAndPath(fl.getNamespace(), stripped);
					if (BuiltInRegistries.BLOCK.containsKey(cand)) {
						return cand;
					}
				}
			}
		}
		if (bucketItemLoc != null) {
			String p = bucketItemLoc.getPath();
			if (p.endsWith("_bucket") && p.length() > 7) {
				Identifier cand = Identifier.fromNamespaceAndPath(bucketItemLoc.getNamespace(), p.substring(0, p.length() - 7));
				if (BuiltInRegistries.BLOCK.containsKey(cand)) {
					return cand;
				}
			}
		}
		return null;
	}

	private static boolean ingestTabItemsArray(final String rawTabId, final JsonArray itemsArr) {
		if (itemsArr == null || itemsArr.isEmpty()) {
			return false;
		}
		boolean anyAdded = false;
		for (int i = 0; i < itemsArr.size(); i++) {
			JsonElement ie = itemsArr.get(i);
			if (ie == null || !ie.isJsonPrimitive()) {
				continue;
			}
			String itemStr = ie.getAsString();
			if (itemStr == null || itemStr.isEmpty()) {
				continue;
			}
			Identifier itemLoc = Identifier.tryParse(itemStr);
			if (itemLoc != null && addItemToTab(rawTabId, itemLoc)) {
				anyAdded = true;
			}
		}
		return anyAdded;
	}

	private static boolean addItemToTab(final String rawTabId, final Identifier itemLoc) {
		if (rawTabId == null || rawTabId.isEmpty() || itemLoc == null) {
			return false;
		}
		Identifier tabLoc = Identifier.tryParse(rawTabId);
		if (tabLoc == null) {
			return false;
		}
		String tabKey = tabLoc.toString();
		boolean isVanillaTab = "minecraft".equals(tabLoc.getNamespace())
			|| (BuiltInRegistries.CREATIVE_MODE_TAB.containsKey(tabLoc) && !REGISTERED_TAB_IDS.contains(tabKey));
		if (isVanillaTab) {
			Set<Identifier> seen = VANILLA_TAB_EXTRA_SETS.computeIfAbsent(tabLoc, k -> new LinkedHashSet<>());
			if (!seen.add(itemLoc)) {
				return false;
			}
			VANILLA_TAB_EXTRA_ITEMS.computeIfAbsent(tabLoc, k -> new ArrayList<>()).add(itemLoc);
			net.minecraft.world.item.WebModCreativeTabHelper.installExtraItemsHook(VANILLA_TAB_EXTRA_ITEMS::get);
			return true;
		}
		Set<Identifier> seen = TAB_ITEM_SETS.computeIfAbsent(tabKey, k -> new LinkedHashSet<>());
		if (!seen.add(itemLoc)) {
			return false;
		}
		TAB_ITEMS.computeIfAbsent(tabKey, k -> new ArrayList<>()).add(itemLoc);
		return true;
	}

	private static boolean isAssignedToAnyRegisteredTab(final Identifier itemLoc) {
		for (Set<Identifier> s : VANILLA_TAB_EXTRA_SETS.values()) {
			if (s.contains(itemLoc)) {
				return true;
			}
		}
		for (Map.Entry<String, Set<Identifier>> e : TAB_ITEM_SETS.entrySet()) {
			String tabKey = e.getKey();
			if (FALLBACK_TAB_ID.equals(tabKey)) {
				continue;
			}
			if (e.getValue().contains(itemLoc)) {
				Identifier tLoc = Identifier.tryParse(tabKey);
				if (tLoc != null && BuiltInRegistries.CREATIVE_MODE_TAB.containsKey(tLoc)) {
					return true;
				}
			}
		}
		return false;
	}

	private static boolean isTechnicalFallbackExcluded(final Identifier loc) {
		if (loc == null) {
			return true;
		}
		String path = loc.getPath();
		return path.startsWith("potted_")
			|| path.endsWith("_wall_sign")
			|| path.endsWith("_wall_hanging_sign")
			|| path.endsWith("_wall_torch")
			|| path.endsWith("_wall_banner")
			|| path.endsWith("_wall_fan")
			|| path.endsWith("_wall_skull")
			|| path.endsWith("_wall_head");
	}

	private static boolean hasUntabbedDynamicItem() {
		if (REGISTERED_ITEM_IDS.isEmpty()) {
			return false;
		}
		for (String idStr : REGISTERED_ITEM_IDS) {
			Identifier loc = Identifier.tryParse(idStr);
			if (loc != null
				&& !isTechnicalFallbackExcluded(loc)
				&& BuiltInRegistries.ITEM.containsKey(loc)
				&& !isAssignedToAnyRegisteredTab(loc)) {
				return true;
			}
		}
		return false;
	}

	private static List<Identifier> collectUntabbedDynamicItems() {
		if (REGISTERED_ITEM_IDS.isEmpty()) {
			return List.of();
		}
		List<Identifier> out = new ArrayList<>();
		for (String idStr : REGISTERED_ITEM_IDS) {
			Identifier loc = Identifier.tryParse(idStr);
			if (loc != null
				&& !isTechnicalFallbackExcluded(loc)
				&& BuiltInRegistries.ITEM.containsKey(loc)
				&& !isAssignedToAnyRegisteredTab(loc)) {
				out.add(loc);
			}
		}
		if (out.size() > 1) {
			out.sort(Comparator.comparing(Identifier::toString));
		}
		return out;
	}

	private static ItemStack resolveTabIcon(final String tabKeyStr) {
		String iconId = TAB_ICON_IDS.get(tabKeyStr);
		if (iconId != null && !iconId.isEmpty()) {
			Identifier iLoc = Identifier.tryParse(iconId);
			ItemStack st = safeItemStackFor(iLoc);
			if (st != null) {
				return st;
			}
		}
		List<Identifier> list = TAB_ITEMS.get(tabKeyStr);
		if (list != null) {
			for (int i = 0; i < list.size(); i++) {
				Identifier cand = list.get(i);
				if (isTechnicalFallbackExcluded(cand)) {
					continue;
				}
				ItemStack st = safeItemStackFor(cand);
				if (st != null) {
					return st;
				}
			}
			for (int i = 0; i < list.size(); i++) {
				ItemStack st = safeItemStackFor(list.get(i));
				if (st != null) {
					return st;
				}
			}
		}
		return new ItemStack(Items.CHEST);
	}

	private static ItemStack resolveFallbackTabIcon() {
		ItemStack chest = safeItemStackFor(BuiltInRegistries.ITEM.getKey(Items.CHEST));
		return chest != null ? chest : new ItemStack(Items.BOOK);
	}

	private static @Nullable ItemStack safeItemStackFor(final @Nullable Identifier itemLoc) {
		if (itemLoc == null || !BuiltInRegistries.ITEM.containsKey(itemLoc)) {
			return null;
		}
		Item it = BuiltInRegistries.ITEM.getValue(itemLoc);
		if (it == null || it == Items.AIR) {
			return null;
		}
		Holder.Reference<Item> holder = it.builtInRegistryHolder();
		if (holder == null || !holder.areComponentsBound()) {
			return null;
		}
		ItemStack st = new ItemStack(it);
		return st.isEmpty() ? null : st;
	}

	@SuppressWarnings("unchecked")
	private static <T> MappedRegistry<T> castReg(final MappedRegistry<?> mr) {
		return (MappedRegistry<T>) mr;
	}

	private static int kindOrder(final String kind) {
		if ("sound".equals(kind) || "sound_event".equals(kind)) return 0;
		if ("fluid".equals(kind) || "fluids".equals(kind)) return 1;
		if ("entity_type".equals(kind) || "entity_types".equals(kind)) return 2;
		if ("block".equals(kind)) return 3;
		if ("item".equals(kind)) return 4;
		if ("creative_tab".equals(kind) || "item_group".equals(kind)) return 5;
		if ("attribute".equals(kind) || "attributes".equals(kind)) return 6;
		if ("tab_entries".equals(kind) || "creative_tab_entries".equals(kind)) return 7;
		if ("custom_stat".equals(kind) || "custom_stats".equals(kind)) return 8;
		if ("trigger_type".equals(kind) || "trigger_types".equals(kind)) return 9;
		return -1;
	}

	private static String fluidBasePath(final String path) {
		if (path.startsWith("flowing_")) return path.substring(8);
		if (path.endsWith("_flowing")) return path.substring(0, path.length() - 8);
		if (path.startsWith("still_")) return path.substring(6);
		if (path.startsWith("source_")) return path.substring(7);
		return path;
	}

	private static boolean isDynamicBoatEntitySpec(final Identifier loc, final @Nullable JsonObject props) {
		String ek = getString(props, "entityKind", "");
		if ("boat".equals(ek) || "chest_boat".equals(ek)) {
			return true;
		}
		String p = loc.getPath();
		return p.endsWith("_boat") || p.endsWith("_chest_boat") || p.endsWith("_raft") || p.endsWith("_chest_raft");
	}

	private static Item resolveBoatDropItem(final Identifier dropLoc) {
		if (dropLoc != null && BuiltInRegistries.ITEM.containsKey(dropLoc)) {
			Item it = BuiltInRegistries.ITEM.getValue(dropLoc);
			if (it != null && it != Items.AIR) {
				return it;
			}
		}
		return Items.OAK_BOAT;
	}

	private static @Nullable FlowingFluid resolveSourceFlowingFluid(
			final String fluidId, final @Nullable Identifier itemOrBlockLoc) {
		boolean genericFluidId = fluidId == null || fluidId.isEmpty()
			|| "minecraft:empty".equals(fluidId) || "minecraft:water".equals(fluidId);
		if (itemOrBlockLoc != null && !"minecraft".equals(itemOrBlockLoc.getNamespace()) && genericFluidId) {
			String p = itemOrBlockLoc.getPath();
			String base = p.endsWith("_bucket") && p.length() > 7 ? p.substring(0, p.length() - 7) : fluidBasePath(p);
			WebModFluidPair pair = DYNAMIC_FLUID_PAIRS.get(itemOrBlockLoc.getNamespace() + ":" + base);
			if (pair != null && pair.source != null) {
				return pair.source;
			}
			Identifier cand = Identifier.fromNamespaceAndPath(itemOrBlockLoc.getNamespace(), base);
			if (BuiltInRegistries.FLUID.containsKey(cand)) {
				Fluid f = BuiltInRegistries.FLUID.getValue(cand);
				if (f instanceof FlowingFluid ff) {
					Fluid src = ff.getSource();
					return src instanceof FlowingFluid sff ? sff : ff;
				}
			}
		}
		if (fluidId != null && !fluidId.isEmpty()) {
			Identifier fl = Identifier.tryParse(fluidId);
			if (fl != null) {
				if (BuiltInRegistries.FLUID.containsKey(fl)) {
					Fluid f = BuiltInRegistries.FLUID.getValue(fl);
					if (f instanceof FlowingFluid ff) {
						Fluid src = ff.getSource();
						return src instanceof FlowingFluid sff ? sff : ff;
					}
				}
				String base = fluidBasePath(fl.getPath());
				WebModFluidPair pair = DYNAMIC_FLUID_PAIRS.get(fl.getNamespace() + ":" + base);
				if (pair != null && pair.source != null) {
					return pair.source;
				}
			}
		}
		if (itemOrBlockLoc != null) {
			String p = itemOrBlockLoc.getPath();
			String base = p.endsWith("_bucket") && p.length() > 7 ? p.substring(0, p.length() - 7) : fluidBasePath(p);
			WebModFluidPair pair = DYNAMIC_FLUID_PAIRS.get(itemOrBlockLoc.getNamespace() + ":" + base);
			if (pair != null && pair.source != null) {
				return pair.source;
			}
			Identifier cand = Identifier.fromNamespaceAndPath(itemOrBlockLoc.getNamespace(), base);
			if (BuiltInRegistries.FLUID.containsKey(cand)) {
				Fluid f = BuiltInRegistries.FLUID.getValue(cand);
				if (f instanceof FlowingFluid ff) {
					Fluid src = ff.getSource();
					return src instanceof FlowingFluid sff ? sff : ff;
				}
			}
		}
		return null;
	}

	private static @Nullable Block resolvePairedWallBlock(
			final Identifier itemLoc, final Block targetBlock, final @Nullable JsonObject props) {
		String wbStr = getString(props, "wallBlockId", "");
		if (!wbStr.isEmpty()) {
			Identifier wbLoc = Identifier.tryParse(wbStr);
			if (wbLoc != null && BuiltInRegistries.BLOCK.containsKey(wbLoc)) {
				return BuiltInRegistries.BLOCK.getValue(wbLoc);
			}
		}
		String ns = itemLoc.getNamespace();
		String p = itemLoc.getPath();
		String inferredWall = null;
		if (targetBlock instanceof CeilingHangingSignBlock || p.endsWith("_hanging_sign")) {
			if (p.endsWith("_hanging_sign")) {
				inferredWall = p.substring(0, p.length() - 13) + "_wall_hanging_sign";
			}
		} else if (targetBlock instanceof StandingSignBlock || p.endsWith("_sign")) {
			if (p.endsWith("_sign")) {
				inferredWall = p.substring(0, p.length() - 5) + "_wall_sign";
			}
		} else if (targetBlock instanceof TorchBlock || p.endsWith("_torch")) {
			if (p.endsWith("_torch")) {
				inferredWall = p.substring(0, p.length() - 6) + "_wall_torch";
			}
		}
		if (inferredWall != null) {
			Identifier wLoc = Identifier.fromNamespaceAndPath(ns, inferredWall);
			if (BuiltInRegistries.BLOCK.containsKey(wLoc)) {
				return BuiltInRegistries.BLOCK.getValue(wLoc);
			}
		}
		return null;
	}

	private static BlockSetType resolveBlockSetType(final String path, final @Nullable JsonObject props) {
		String explicit = getString(props, "blockSetType", "").trim().toLowerCase(Locale.ROOT);
		if (!explicit.isEmpty()) {
			if (explicit.contains("iron")) return BlockSetType.IRON;
			if (explicit.contains("copper")) return BlockSetType.COPPER;
			if (explicit.contains("gold")) return BlockSetType.GOLD;
			if (explicit.contains("blackstone")) return BlockSetType.POLISHED_BLACKSTONE;
			if (explicit.contains("stone")) return BlockSetType.STONE;
			if (explicit.contains("cherry")) return BlockSetType.CHERRY;
			if (explicit.contains("bamboo")) return BlockSetType.BAMBOO;
			if (explicit.contains("crimson") || explicit.contains("hellbark")) return BlockSetType.CRIMSON;
			if (explicit.contains("warped")) return BlockSetType.WARPED;
		}
		if (isStoneLikePath(path)) return BlockSetType.STONE;
		if (path.contains("hellbark") || path.contains("crimson")) return BlockSetType.CRIMSON;
		if (path.contains("cherry") || path.contains("jacaranda")) return BlockSetType.CHERRY;
		if (path.contains("bamboo")) return BlockSetType.BAMBOO;
		return BlockSetType.OAK;
	}

	private static WoodType resolveWoodType(final String path, final @Nullable JsonObject props) {
		String explicit = getString(props, "woodType", "").trim().toLowerCase(Locale.ROOT);
		String s = !explicit.isEmpty() ? explicit : path;
		if (s.contains("crimson") || s.contains("hellbark")) return WoodType.CRIMSON;
		if (s.contains("warped")) return WoodType.WARPED;
		if (s.contains("cherry") || s.contains("jacaranda")) return WoodType.CHERRY;
		if (s.contains("bamboo")) return WoodType.BAMBOO;
		if (s.contains("spruce") || s.contains("fir") || s.contains("pine") || s.contains("redwood")) return WoodType.SPRUCE;
		if (s.contains("birch") || s.contains("maple")) return WoodType.BIRCH;
		if (s.contains("dark_oak") || s.contains("umbran") || s.contains("dead")) return WoodType.DARK_OAK;
		if (s.contains("jungle") || s.contains("mahogany") || s.contains("palm")) return WoodType.JUNGLE;
		if (s.contains("mangrove") || s.contains("willow")) return WoodType.MANGROVE;
		return WoodType.OAK;
	}

	private static boolean vanillaBlockSupportsAllJsonProps(final Block candidate, final String blockId) {
		Map<String, Set<String>> jsonProps = BLOCKSTATE_PROPS.get(blockId);
		if (jsonProps == null || jsonProps.isEmpty()) {
			return true;
		}
		StateDefinition<Block, BlockState> def = candidate.getStateDefinition();
		for (Map.Entry<String, Set<String>> e : jsonProps.entrySet()) {
			Property<?> prop = def.getProperty(e.getKey());
			if (prop == null) {
				return false;
			}
			for (String v : e.getValue()) {
				if (prop.getValue(v).isEmpty()) {
					return false;
				}
			}
		}
		return true;
	}

	private static @Nullable Block tryCreateRealVanillaBlock(
			final Identifier loc,
			final String idStr,
			final String blockKind,
			final boolean isLiquid,
			final BlockBehaviour.Properties bp,
			final @Nullable JsonObject props) {
		String path = loc.getPath();
		Block candidate = null;
		try {
			if (isLiquid || "liquid".equals(blockKind)) {
				FlowingFluid ff = resolveSourceFlowingFluid(getString(props, "fluidId", ""), loc);
				if (ff != null) {
					candidate = new WebModLiquidBlock(ff, bp);
					if (ff instanceof WebModFlowingFluid wf) {
						wf.pair.blockLoc = loc;
					}
				}
			} else if ("sign".equals(blockKind)) {
				candidate = new WebModStandingSignBlock(resolveWoodType(path, props), bp);
			} else if ("wall_sign".equals(blockKind)) {
				candidate = new WebModWallSignBlock(resolveWoodType(path, props), bp);
			} else if ("hanging_sign".equals(blockKind)) {
				candidate = new WebModCeilingHangingSignBlock(resolveWoodType(path, props), bp);
			} else if ("wall_hanging_sign".equals(blockKind)) {
				candidate = new WebModWallHangingSignBlock(resolveWoodType(path, props), bp);
			} else if ("shelf".equals(blockKind)) {
				candidate = new WebModShelfBlock(bp);
			} else if ("door".equals(blockKind)) {
				candidate = new WebModDoorBlock(resolveBlockSetType(path, props), bp);
			} else if ("trapdoor".equals(blockKind)) {
				candidate = new WebModTrapDoorBlock(resolveBlockSetType(path, props), bp);
			} else if ("stair".equals(blockKind)) {
				candidate = new WebModStairBlock(Blocks.OAK_PLANKS.defaultBlockState(), bp);
			} else if ("slab".equals(blockKind)) {
				candidate = new SlabBlock(bp);
			} else if ("fence".equals(blockKind)) {
				candidate = new FenceBlock(bp);
			} else if ("fence_gate".equals(blockKind)) {
				candidate = new FenceGateBlock(resolveWoodType(path, props), bp);
			} else if ("wall".equals(blockKind)) {
				candidate = new WebModWallBlock(bp);
			} else if ("button".equals(blockKind)) {
				BlockSetType bst = resolveBlockSetType(path, props);
				int ticks = getInt(props, "ticksToStayPressed", bst == BlockSetType.STONE || bst == BlockSetType.POLISHED_BLACKSTONE ? 20 : 30);
				candidate = new WebModButtonBlock(bst, ticks, bp);
			} else if ("pressure_plate".equals(blockKind)) {
				candidate = new WebModPressurePlateBlock(resolveBlockSetType(path, props), bp);
			} else if ("pillar".equals(blockKind)) {
				candidate = new RotatedPillarBlock(bp);
			} else if ("leaves".equals(blockKind)) {
				candidate = new TintedParticleLeavesBlock(0.01F, bp);
			} else if ("falling".equals(blockKind)) {
				candidate = new WebModFallingBlock(bp);
			} else if ("double_plant".equals(blockKind)) {
				candidate = new DoublePlantBlock(bp);
			} else if ("carpet".equals(blockKind)) {
				candidate = new CarpetBlock(bp);
			} else if ("pane".equals(blockKind)) {
				candidate = new WebModPaneBlock(bp);
			} else if ("torch".equals(blockKind)) {
				candidate = new WebModTorchBlock(ParticleTypes.FLAME, bp);
			} else if ("wall_torch".equals(blockKind)) {
				candidate = new WebModWallTorchBlock(ParticleTypes.FLAME, bp);
			}
		} catch (Throwable t) {
			System.err.println("[WebModDynamicRegistry] Vanilla subclass init fallback for " + idStr + ": " + t.getMessage());
			return null;
		}
		if (candidate == null) {
			return null;
		}
		if (!vanillaBlockSupportsAllJsonProps(candidate, idStr)) {
			return null;
		}
		if (candidate instanceof WebModStandingSignBlock || candidate instanceof WebModWallSignBlock) {
			DYNAMIC_SIGN_BLOCKS.add(candidate);
		} else if (candidate instanceof WebModCeilingHangingSignBlock || candidate instanceof WebModWallHangingSignBlock) {
			DYNAMIC_HANGING_SIGN_BLOCKS.add(candidate);
		} else if (candidate instanceof WebModShelfBlock) {
			DYNAMIC_SHELF_BLOCKS.add(candidate);
		}
		return candidate;
	}

	private static void ensureDynamicBlockEntityTypes() {
		if (webSignBeType != null && webHangingSignBeType != null && webShelfBeType != null) {
			return;
		}
		if (!(BuiltInRegistries.BLOCK_ENTITY_TYPE instanceof MappedRegistry<?> mr)) {
			return;
		}
		MappedRegistry<BlockEntityType<?>> beReg = castReg(mr);
		beReg.webSetFrozen(false);
		try {
			if (webSignBeType == null) {
				Identifier id = Identifier.fromNamespaceAndPath("minecraft_web", "mod_sign");
				if (beReg.containsKey(id)) {
					@SuppressWarnings("unchecked")
					BlockEntityType<WebModSignBlockEntity> existing = (BlockEntityType<WebModSignBlockEntity>) beReg.getValue(id);
					webSignBeType = existing;
				} else {
					webSignBeType = new BlockEntityType<>(WebModSignBlockEntity::new, DYNAMIC_SIGN_BLOCKS);
					beReg.register(ResourceKey.create(Registries.BLOCK_ENTITY_TYPE, id), webSignBeType, RegistrationInfo.BUILT_IN);
				}
			}
			if (webHangingSignBeType == null) {
				Identifier id = Identifier.fromNamespaceAndPath("minecraft_web", "mod_hanging_sign");
				if (beReg.containsKey(id)) {
					@SuppressWarnings("unchecked")
					BlockEntityType<WebModHangingSignBlockEntity> existing = (BlockEntityType<WebModHangingSignBlockEntity>) beReg.getValue(id);
					webHangingSignBeType = existing;
				} else {
					webHangingSignBeType = new BlockEntityType<>(WebModHangingSignBlockEntity::new, DYNAMIC_HANGING_SIGN_BLOCKS);
					beReg.register(ResourceKey.create(Registries.BLOCK_ENTITY_TYPE, id), webHangingSignBeType, RegistrationInfo.BUILT_IN);
				}
			}
			if (webShelfBeType == null) {
				Identifier id = Identifier.fromNamespaceAndPath("minecraft_web", "mod_shelf");
				if (beReg.containsKey(id)) {
					@SuppressWarnings("unchecked")
					BlockEntityType<WebModShelfBlockEntity> existing = (BlockEntityType<WebModShelfBlockEntity>) beReg.getValue(id);
					webShelfBeType = existing;
				} else {
					webShelfBeType = new BlockEntityType<>(WebModShelfBlockEntity::new, DYNAMIC_SHELF_BLOCKS);
					beReg.register(ResourceKey.create(Registries.BLOCK_ENTITY_TYPE, id), webShelfBeType, RegistrationInfo.BUILT_IN);
				}
			}
		} finally {
			beReg.webSetFrozen(true);
		}
	}

	private static void installClientRenderHooks() {
		if (clientRenderHooksInstalled) {
			return;
		}
		clientRenderHooksInstalled = true;
		ModelManager.webDynamicFluidModelsHook = WebModDynamicRegistry::bakeDynamicFluidModels;
		EntityRenderDispatcher.webDynamicEntityRenderersHook = WebModDynamicRegistry::registerDynamicEntityRenderers;
		BlockEntityRenderDispatcher.webDynamicBlockEntityRenderersHook = WebModDynamicRegistry::registerDynamicBlockEntityRenderers;
	}

	private static void bakeDynamicFluidModels(
			final MaterialBaker baker,
			final Map<Fluid, FluidModel> fluidModels) {
		if (DYNAMIC_FLUID_PAIRS.isEmpty()) {
			return;
		}
		net.minecraft.server.packs.resources.ResourceManager rm = null;
		try {
			net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
			if (mc != null) {
				rm = mc.getResourceManager();
			}
		} catch (Throwable ignored) {
		}
		for (WebModFluidPair pair : DYNAMIC_FLUID_PAIRS.values()) {
			Identifier stillTex = resolveFluidSpriteId(rm, pair.namespace, pair.basePath, true);
			Identifier flowTex = resolveFluidSpriteId(rm, pair.namespace, pair.basePath, false);
			FluidModel.Unbaked unbaked = new FluidModel.Unbaked(
				new Material(stillTex), new Material(flowTex), null, null);
			FluidModel baked = unbaked.bake(baker, () -> "webmod_fluid:" + pair.namespace + ":" + pair.basePath);
			if (pair.source != null) {
				fluidModels.put(pair.source, baked);
			}
			if (pair.flowing != null) {
				fluidModels.put(pair.flowing, baked);
			}
		}
	}

	private static Identifier resolveFluidSpriteId(
			final net.minecraft.server.packs.resources.@Nullable ResourceManager rm,
			final String ns,
			final String basePath,
			final boolean still) {
		String[] candidates = still
			? new String[] {
				"block/" + basePath + "_still",
				"block/" + basePath,
				"block/still_" + basePath,
				"fluid/" + basePath + "_still"
			}
			: new String[] {
				"block/" + basePath + "_flow",
				"block/" + basePath + "_flowing",
				"block/flowing_" + basePath,
				"block/" + basePath + "_still",
				"block/" + basePath
			};
		if (rm != null) {
			for (String c : candidates) {
				Identifier texFile = Identifier.fromNamespaceAndPath(ns, "textures/" + c + ".png");
				if (rm.getResource(texFile).isPresent()) {
					return Identifier.fromNamespaceAndPath(ns, c);
				}
			}
		}
		return Identifier.withDefaultNamespace(still ? "block/water_still" : "block/water_flow");
	}

	private static void registerDynamicEntityRenderers(
			final EntityRendererProvider.Context ctx,
			final Map<EntityType<?>, net.minecraft.client.renderer.entity.EntityRenderer<?, ?>> renderers) {
		if (DYNAMIC_BOAT_SPECS.isEmpty()) {
			return;
		}
		net.minecraft.server.packs.resources.ResourceManager rm = ctx.getResourceManager();
		for (BoatEntitySpec spec : DYNAMIC_BOAT_SPECS.values()) {
			if (renderers.containsKey(spec.entityType)) {
				continue;
			}
			Identifier tex = resolveBoatTexture(rm, spec);
			ModelLayerLocation layer = spec.isRaft
				? (spec.hasChest ? ModelLayers.BAMBOO_CHEST_RAFT : ModelLayers.BAMBOO_RAFT)
				: (spec.hasChest ? ModelLayers.OAK_CHEST_BOAT : ModelLayers.OAK_BOAT);
			renderers.put(spec.entityType, new WebModBoatRenderer(ctx, layer, tex, spec.isRaft));
		}
	}

	private static Identifier resolveBoatTexture(
			final net.minecraft.server.packs.resources.@Nullable ResourceManager rm,
			final BoatEntitySpec spec) {
		String ns = spec.entityLoc.getNamespace();
		String p = spec.entityLoc.getPath();
		String wood = p;
		if (wood.endsWith("_chest_boat")) wood = wood.substring(0, wood.length() - 11);
		else if (wood.endsWith("_chest_raft")) wood = wood.substring(0, wood.length() - 11);
		else if (wood.endsWith("_boat")) wood = wood.substring(0, wood.length() - 5);
		else if (wood.endsWith("_raft")) wood = wood.substring(0, wood.length() - 5);
		String primaryDir = spec.hasChest ? "chest_boat" : "boat";
		String secondaryDir = spec.hasChest ? "boat" : "chest_boat";
		Identifier[] cands = new Identifier[] {
			Identifier.fromNamespaceAndPath(ns, "textures/entity/" + primaryDir + "/" + wood + ".png"),
			Identifier.fromNamespaceAndPath(ns, "textures/entity/" + secondaryDir + "/" + wood + ".png"),
			Identifier.fromNamespaceAndPath(ns, "textures/entity/boat/" + p + ".png")
		};
		if (rm != null) {
			for (Identifier c : cands) {
				if (rm.getResource(c).isPresent()) {
					return c;
				}
			}
		}
		return Identifier.withDefaultNamespace(spec.hasChest ? "textures/entity/chest_boat/oak.png" : "textures/entity/boat/oak.png");
	}

	private static void registerDynamicBlockEntityRenderers(
			final net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider.Context ctx,
			final Map<BlockEntityType<?>, net.minecraft.client.renderer.blockentity.BlockEntityRenderer<?, ?>> renderers) {
		if (webSignBeType != null && !renderers.containsKey(webSignBeType)) {
			renderers.put(webSignBeType, new StandingSignRenderer(ctx));
		}
		if (webHangingSignBeType != null && !renderers.containsKey(webHangingSignBeType)) {
			renderers.put(webHangingSignBeType, new HangingSignRenderer(ctx));
		}
		if (webShelfBeType != null && !renderers.containsKey(webShelfBeType)) {
			renderers.put(webShelfBeType, new ShelfRenderer(ctx));
		}
	}

	private static StatFormatter resolveStatFormatter(final @Nullable JsonObject props) {
		String fmt = getString(props, "formatter", "").trim().toLowerCase(Locale.ROOT);
		return switch (fmt) {
			case "time" -> StatFormatter.TIME;
			case "distance" -> StatFormatter.DISTANCE;
			case "divide_by_ten" -> StatFormatter.DIVIDE_BY_TEN;
			default -> StatFormatter.DEFAULT;
		};
	}

	private static Attribute buildAttribute(final Identifier loc, final @Nullable JsonObject props) {
		String fallbackDesc = "attribute.name." + loc.getNamespace() + "." + loc.getPath();
		String desc = getString(props, "descriptionId", fallbackDesc);
		if (desc.isEmpty()) {
			desc = fallbackDesc;
		}
		double minVal = getDouble(props, "minValue", 0.0);
		double maxVal = getDouble(props, "maxValue", 1024.0);
		if (minVal > maxVal) {
			double tmp = minVal;
			minVal = maxVal;
			maxVal = tmp;
		}
		double defVal = getDouble(props, "defaultValue", minVal <= 0.0 && maxVal >= 0.0 ? 0.0 : minVal);
		if (defVal < minVal) {
			minVal = defVal;
		} else if (defVal > maxVal) {
			maxVal = defVal;
		}
		RangedAttribute attr = new RangedAttribute(desc, defVal, minVal, maxVal);
		if (getBool(props, "syncable", false)) {
			attr.setSyncable(true);
		}
		String sentiment = getString(props, "sentiment", "").trim().toUpperCase(Locale.ROOT);
		if ("NEUTRAL".equals(sentiment)) {
			attr.setSentiment(Attribute.Sentiment.NEUTRAL);
		} else if ("NEGATIVE".equals(sentiment)) {
			attr.setSentiment(Attribute.Sentiment.NEGATIVE);
		}
		return attr;
	}

	private static String resolveItemKind(final String idStr, final Identifier loc, final @Nullable JsonObject props) {
		String explicit = getString(props, "itemKind", "");
		if (!explicit.isEmpty()) {
			return explicit;
		}
		if (loc == null || (props != null && (getBool(props, "blockItem", false) || props.has("blockId")))) {
			return "";
		}
		String path = loc.getPath();
		if (path.endsWith("_boat") || path.endsWith("_chest_boat") || path.endsWith("_raft") || path.endsWith("_chest_raft")) {
			return "boat";
		}
		if (path.endsWith("_bucket") && resolveFluidBlockId("", loc) != null) {
			return "bucket";
		}
		return "";
	}

	private static String resolveBlockKind(final String idStr, final @Nullable JsonObject props) {
		String explicit = getString(props, "blockKind", "");
		if (!explicit.isEmpty()) {
			return explicit;
		}
		int colon = idStr.indexOf(':');
		String path = colon >= 0 ? idStr.substring(colon + 1) : idStr;
		if (path.endsWith("_stairs")) return "stair";
		if (path.endsWith("_slab")) return "slab";
		if (path.endsWith("_fence_gate")) return "fence_gate";
		if (path.endsWith("_fence")) return "fence";
		if (path.endsWith("_wall")) return "wall";
		if (path.endsWith("_trapdoor")) return "trapdoor";
		if (path.endsWith("_door")) return "door";
		if (path.endsWith("_button")) return "button";
		if (path.endsWith("_pressure_plate")) return "pressure_plate";
		if (path.endsWith("_shelf")) return "shelf";
		if (path.endsWith("_wall_hanging_sign")) return "wall_hanging_sign";
		if (path.endsWith("_hanging_sign")) return "hanging_sign";
		if (path.endsWith("_wall_sign")) return "wall_sign";
		if (path.endsWith("_sign")) return "sign";
		if (path.endsWith("_wall_torch")) return "wall_torch";
		if (path.endsWith("_torch")) return "torch";
		if (path.endsWith("_carpet") || path.endsWith("_petals") || path.endsWith("_leaf_litter")) return "carpet";
		if (path.endsWith("_leaves")) return "leaves";
		if (path.endsWith("_sapling")) return "sapling";
		if (path.endsWith("_pane") || path.endsWith("_bars")) return "pane";
		if (path.endsWith("_log") || path.endsWith("_wood") || path.endsWith("_stem") || path.endsWith("_hyphae")) return "pillar";
		if (path.startsWith("potted_")) return "bush";
		return "";
	}

	private static boolean isNoCollisionBlock(final String blockKind, final @Nullable JsonObject props) {
		if (getBool(props, "noCollision", false) || getBool(props, "liquid", false)) {
			return true;
		}
		return switch (blockKind) {
			case "bush", "double_plant", "sapling", "sign", "wall_sign", "hanging_sign", "wall_hanging_sign",
				"torch", "wall_torch", "vine", "liquid", "web", "button", "pressure_plate" -> true;
			default -> false;
		};
	}

	private static boolean isNonOccludingKind(final String blockKind) {
		return switch (blockKind) {
			case "stair", "slab", "fence", "fence_gate", "wall", "door", "trapdoor", "shelf",
				"button", "pressure_plate", "sign", "wall_sign", "hanging_sign", "wall_hanging_sign",
				"torch", "wall_torch", "leaves", "sapling", "carpet", "vine", "web", "bush", "double_plant",
				"pane", "glass", "liquid" -> true;
			default -> false;
		};
	}

	private static BlockBehaviour.Properties buildBlockProps(
			final ResourceKey<Block> key, final String blockKind, final @Nullable JsonObject props) {
		BlockBehaviour.Properties bp = BlockBehaviour.Properties.of().setId(key);
		if (getBool(props, "instabreak", false)
				|| "bush".equals(blockKind) || "double_plant".equals(blockKind) || "sapling".equals(blockKind)
				|| "torch".equals(blockKind) || "wall_torch".equals(blockKind)) {
			bp.instabreak();
		} else {
			float defHard = switch (blockKind) {
				case "leaves", "vine" -> 0.2F;
				case "carpet" -> 0.1F;
				case "sign", "wall_sign", "hanging_sign", "wall_hanging_sign" -> 1.0F;
				case "button", "pressure_plate" -> 0.5F;
				case "glass", "pane" -> 0.3F;
				case "falling" -> 0.5F;
				case "pillar", "door", "trapdoor", "fence", "fence_gate", "shelf" -> 2.0F;
				default -> 1.5F;
			};
			float hardness = getFloat(props, "hardness", defHard);
			float resistance = getFloat(props, "resistance", Math.max(0.0F, hardness));
			bp.strength(hardness, resistance);
		}
		if (getBool(props, "requiresCorrectTool", false)) {
			bp.requiresCorrectToolForDrops();
		}
		if (getBool(props, "replaceable", false) || "liquid".equals(blockKind)) {
			bp.replaceable();
		}
		int light = Math.max(0, Math.min(15, getInt(props, "lightLevel", 0)));
		if (light > 0) {
			final int lv = light;
			bp.lightLevel(st -> lv);
		}
		if (isNoCollisionBlock(blockKind, props)) {
			bp.noCollision();
		}
		if (props != null && props.has("solid")) {
			if (getBool(props, "solid", true)) {
				bp.forceSolidOn();
			} else {
				bp.forceSolidOff();
				bp.noOcclusion();
			}
		}
		if (getBool(props, "noOcclusion", false) || isNonOccludingKind(blockKind)) {
			bp.noOcclusion();
		}
		if (props != null && props.has("friction")) {
			bp.friction(getFloat(props, "friction", 0.6F));
		}
		String sound = getString(props, "soundType", "");
		if (!sound.isEmpty()) {
			bp.sound(resolveSoundType(sound));
		} else {
			bp.sound(inferFallbackSoundType(key.identifier().getPath(), blockKind));
		}
		return bp;
	}

	private static void applyDynamicItemDescription(
			final Item.Properties ip,
			final Identifier loc,
			final @Nullable JsonObject props,
			final boolean isBlockItem) {
		String explicitDesc = getString(props, "descriptionId", "").trim();
		if (!explicitDesc.isEmpty()) {
			ip.overrideDescription(explicitDesc);
			return;
		}
		if (!isBlockItem) {
			return;
		}
		if (props != null && props.has("useBlockDescriptionPrefix")) {
			if (getBool(props, "useBlockDescriptionPrefix", false)) {
				ip.useBlockDescriptionPrefix();
			}
			return;
		}
		net.minecraft.locale.Language lang = net.minecraft.locale.Language.getInstance();
		if (lang != null) {
			String itemKey = "item." + loc.getNamespace() + "." + loc.getPath();
			String blockKey = "block." + loc.getNamespace() + "." + loc.getPath();
			if (!lang.has(itemKey) && lang.has(blockKey)) {
				ip.useBlockDescriptionPrefix();
			}
		}
	}

	private static Item.Properties buildItemProps(final ResourceKey<Item> key, final JsonObject props) {
		Item.Properties ip = new Item.Properties().setId(key);
		if (props == null) {
			return ip;
		}
		int maxDamage = getInt(props, "maxDamage", 0);
		if (maxDamage > 0) {
			ip.durability(maxDamage);
		} else {
			int maxStack = getInt(props, "maxStack", 64);
			if (maxStack > 0 && maxStack <= 99 && maxStack != 64) {
				ip.stacksTo(maxStack);
			}
		}
		if (props.has("food") && props.get("food").isJsonObject()) {
			JsonObject f = props.getAsJsonObject("food");
			FoodProperties.Builder fb = new FoodProperties.Builder()
				.nutrition(Math.max(0, getInt(f, "nut", 2)))
				.saturationModifier(Math.max(0.0F, getFloat(f, "sat", 0.3F)));
			if (getBool(f, "always", false)) {
				fb.alwaysEdible();
			}
			ip.food(fb.build());
		}
		if (getBool(props, "fireResistant", false)) {
			ip.fireResistant();
		}
		String rarStr = getString(props, "rarity", "");
		if (!rarStr.isEmpty()) {
			Rarity r = resolveRarity(rarStr);
			if (r != null) {
				ip.rarity(r);
			}
		}
		return ip;
	}

	private static boolean isStoneLikePath(final String path) {
		return path.contains("stone") || path.contains("brick") || path.contains("slate")
			|| path.contains("basalt") || path.contains("quartz") || path.contains("obsidian")
			|| path.contains("granite") || path.contains("diorite") || path.contains("andesite")
			|| path.contains("calcite") || path.contains("tuff") || path.contains("brimstone")
			|| path.contains("orpiment") || path.contains("sphalerite") || path.contains("rock")
			|| path.contains("ore") || path.contains("marble") || path.contains("limestone");
	}

	private static SoundType inferFallbackSoundType(final String path, final String blockKind) {
		if ("shelf".equals(blockKind)) return SoundType.SHELF;
		if ("hanging_sign".equals(blockKind) || "wall_hanging_sign".equals(blockKind)) return SoundType.HANGING_SIGN;
		if ("leaves".equals(blockKind) || "bush".equals(blockKind) || "double_plant".equals(blockKind)
				|| "sapling".equals(blockKind) || "vine".equals(blockKind)) return SoundType.GRASS;
		if ("pillar".equals(blockKind) || "sign".equals(blockKind) || "wall_sign".equals(blockKind)
				|| "fence".equals(blockKind) || "fence_gate".equals(blockKind)) return SoundType.WOOD;
		if ("door".equals(blockKind) || "trapdoor".equals(blockKind)
				|| "button".equals(blockKind) || "pressure_plate".equals(blockKind)) {
			return isStoneLikePath(path) ? SoundType.STONE : SoundType.WOOD;
		}
		if ("glass".equals(blockKind) || "pane".equals(blockKind)) return SoundType.GLASS;
		if ("falling".equals(blockKind)) return SoundType.SAND;
		if ("carpet".equals(blockKind)) return path.contains("moss") ? SoundType.MOSS_CARPET : (path.contains("petal") ? SoundType.PINK_PETALS : (path.contains("litter") ? SoundType.LEAF_LITTER : SoundType.WOOL));
		if ("web".equals(blockKind)) return SoundType.COBWEB;
		if ("liquid".equals(blockKind)) return SoundType.EMPTY;
		if (path.endsWith("_planks") || path.contains("wood") || path.contains("plank")) return SoundType.WOOD;
		if (path.contains("sand") && !path.contains("sandstone")) return SoundType.SAND;
		if (path.contains("dirt") || path.contains("gravel") || path.contains("loam")) return SoundType.GRAVEL;
		if (path.contains("mud")) return SoundType.MUD;
		if (path.contains("moss")) return SoundType.MOSS;
		if (path.contains("grass") || path.contains("clover") || path.contains("foliage")) return SoundType.GRASS;
		if (path.contains("cobweb")) return SoundType.COBWEB;
		if (path.contains("wool") || path.contains("flesh")) return SoundType.WOOL;
		if (path.contains("bone")) return SoundType.BONE_BLOCK;
		if (path.contains("coral")) return SoundType.CORAL_BLOCK;
		if (path.contains("amethyst") || path.contains("crystal")) return SoundType.AMETHYST;
		if (("stair".equals(blockKind) || "slab".equals(blockKind)) && !isStoneLikePath(path)) return SoundType.WOOD;
		return SoundType.STONE;
	}

	private static SoundType resolveSoundType(final String name) {
		String k = name.trim().toLowerCase(Locale.ROOT);
		return switch (k) {
			case "wood", "planks" -> SoundType.WOOD;
			case "cherry_wood" -> SoundType.CHERRY_WOOD;
			case "cherry_leaves" -> SoundType.CHERRY_LEAVES;
			case "cherry_sapling" -> SoundType.CHERRY_SAPLING;
			case "cherry_wood_hanging_sign" -> SoundType.CHERRY_WOOD_HANGING_SIGN;
			case "bamboo_wood" -> SoundType.BAMBOO_WOOD;
			case "bamboo_wood_hanging_sign" -> SoundType.BAMBOO_WOOD_HANGING_SIGN;
			case "nether_wood" -> SoundType.NETHER_WOOD;
			case "nether_wood_hanging_sign" -> SoundType.NETHER_WOOD_HANGING_SIGN;
			case "hanging_sign" -> SoundType.HANGING_SIGN;
			case "shelf" -> SoundType.SHELF;
			case "chiseled_bookshelf" -> SoundType.CHISELED_BOOKSHELF;
			case "poplar_leaves" -> SoundType.POPLAR_LEAVES;
			case "grass" -> SoundType.GRASS;
			case "wet_grass" -> SoundType.WET_GRASS;
			case "lily_pad" -> SoundType.LILY_PAD;
			case "big_dripleaf" -> SoundType.BIG_DRIPLEAF;
			case "small_dripleaf" -> SoundType.SMALL_DRIPLEAF;
			case "pink_petals" -> SoundType.PINK_PETALS;
			case "leaf_litter" -> SoundType.LEAF_LITTER;
			case "moss" -> SoundType.MOSS;
			case "moss_carpet" -> SoundType.MOSS_CARPET;
			case "azalea" -> SoundType.AZALEA;
			case "flowering_azalea" -> SoundType.FLOWERING_AZALEA;
			case "azalea_leaves" -> SoundType.AZALEA_LEAVES;
			case "sweet_berry_bush" -> SoundType.SWEET_BERRY_BUSH;
			case "spore_blossom" -> SoundType.SPORE_BLOSSOM;
			case "glow_lichen" -> SoundType.GLOW_LICHEN;
			case "cave_vines" -> SoundType.CAVE_VINES;
			case "weeping_vines" -> SoundType.WEEPING_VINES;
			case "twisting_vines" -> SoundType.TWISTING_VINES;
			case "roots" -> SoundType.ROOTS;
			case "hanging_roots" -> SoundType.HANGING_ROOTS;
			case "rooted_dirt" -> SoundType.ROOTED_DIRT;
			case "fungus" -> SoundType.FUNGUS;
			case "stem" -> SoundType.STEM;
			case "nylium" -> SoundType.NYLIUM;
			case "wart_block" -> SoundType.WART_BLOCK;
			case "shroomlight" -> SoundType.SHROOMLIGHT;
			case "netherrack" -> SoundType.NETHERRACK;
			case "nether_bricks" -> SoundType.NETHER_BRICKS;
			case "soul_sand" -> SoundType.SOUL_SAND;
			case "soul_soil" -> SoundType.SOUL_SOIL;
			case "basalt" -> SoundType.BASALT;
			case "deepslate" -> SoundType.DEEPSLATE;
			case "deepslate_bricks" -> SoundType.DEEPSLATE_BRICKS;
			case "deepslate_tiles" -> SoundType.DEEPSLATE_TILES;
			case "bone_block" -> SoundType.BONE_BLOCK;
			case "coral_block" -> SoundType.CORAL_BLOCK;
			case "amethyst" -> SoundType.AMETHYST;
			case "amethyst_cluster" -> SoundType.AMETHYST_CLUSTER;
			case "small_amethyst_bud" -> SoundType.SMALL_AMETHYST_BUD;
			case "medium_amethyst_bud" -> SoundType.MEDIUM_AMETHYST_BUD;
			case "large_amethyst_bud" -> SoundType.LARGE_AMETHYST_BUD;
			case "calcite" -> SoundType.CALCITE;
			case "tuff" -> SoundType.TUFF;
			case "dripstone_block" -> SoundType.DRIPSTONE_BLOCK;
			case "pointed_dripstone" -> SoundType.POINTED_DRIPSTONE;
			case "mud" -> SoundType.MUD;
			case "mud_bricks" -> SoundType.MUD_BRICKS;
			case "packed_mud" -> SoundType.PACKED_MUD;
			case "sculk" -> SoundType.SCULK;
			case "copper" -> SoundType.COPPER;
			case "chain" -> SoundType.CHAIN;
			case "candle" -> SoundType.CANDLE;
			case "cobweb" -> SoundType.COBWEB;
			case "froglight" -> SoundType.FROGLIGHT;
			case "frogspawn" -> SoundType.FROGSPAWN;
			case "resin" -> SoundType.RESIN;
			case "resin_bricks" -> SoundType.RESIN_BRICKS;
			case "gravel", "dirt" -> SoundType.GRAVEL;
			case "metal", "iron" -> SoundType.METAL;
			case "glass" -> SoundType.GLASS;
			case "wool", "cloth" -> SoundType.WOOL;
			case "sand" -> SoundType.SAND;
			case "suspicious_sand" -> SoundType.SUSPICIOUS_SAND;
			case "suspicious_gravel" -> SoundType.SUSPICIOUS_GRAVEL;
			case "snow" -> SoundType.SNOW;
			case "powder_snow" -> SoundType.POWDER_SNOW;
			case "ladder" -> SoundType.LADDER;
			case "anvil" -> SoundType.ANVIL;
			case "slime", "slime_block" -> SoundType.SLIME_BLOCK;
			case "honey", "honey_block" -> SoundType.HONEY_BLOCK;
			case "bamboo" -> SoundType.BAMBOO;
			case "bamboo_sapling" -> SoundType.BAMBOO_SAPLING;
			case "crop" -> SoundType.CROP;
			case "vine" -> SoundType.VINE;
			case "lantern" -> SoundType.LANTERN;
			case "sponge" -> SoundType.SPONGE;
			case "wet_sponge" -> SoundType.WET_SPONGE;
			case "empty", "none" -> SoundType.EMPTY;
			default -> SoundType.STONE;
		};
	}

	private static String getString(final JsonObject obj, final String key, final String def) {
		if (obj == null || !obj.has(key)) return def;
		JsonElement e = obj.get(key);
		return e != null && e.isJsonPrimitive() ? e.getAsString() : def;
	}

	private static int getInt(final JsonObject obj, final String key, final int def) {
		if (obj == null || !obj.has(key)) return def;
		try {
			JsonElement e = obj.get(key);
			return e != null && e.isJsonPrimitive() ? e.getAsInt() : def;
		} catch (Throwable ignored) {
			return def;
		}
	}

	private static float getFloat(final JsonObject obj, final String key, final float def) {
		if (obj == null || !obj.has(key)) return def;
		try {
			JsonElement e = obj.get(key);
			return e != null && e.isJsonPrimitive() ? e.getAsFloat() : def;
		} catch (Throwable ignored) {
			return def;
		}
	}

	private static double getDouble(final JsonObject obj, final String key, final double def) {
		if (obj == null || !obj.has(key)) return def;
		try {
			JsonElement e = obj.get(key);
			if (e != null && e.isJsonPrimitive()) {
				double v = e.getAsDouble();
				return Double.isFinite(v) ? v : def;
			}
			return def;
		} catch (Throwable ignored) {
			return def;
		}
	}

	private static boolean getBool(final JsonObject obj, final String key, final boolean def) {
		if (obj == null || !obj.has(key)) return def;
		try {
			JsonElement e = obj.get(key);
			return e != null && e.isJsonPrimitive() ? e.getAsBoolean() : def;
		} catch (Throwable ignored) {
			return def;
		}
	}

	private static InteractionResult parseResult(final String res) {
		if (res == null || res.isEmpty() || "PASS".equals(res)) {
			return InteractionResult.PASS;
		}
		if ("SUCCESS".equals(res) || "SUCCESS_SERVER".equals(res)) {
			return InteractionResult.SUCCESS;
		}
		if ("CONSUME".equals(res)) {
			return InteractionResult.CONSUME;
		}
		if ("FAIL".equals(res)) {
			return InteractionResult.FAIL;
		}
		if ("TRY_EMPTY_HAND".equals(res)) {
			return InteractionResult.TRY_WITH_EMPTY_HAND;
		}
		return InteractionResult.PASS;
	}

	private static final class RegSpec {
		final int kindOrder;
		final String kind;
		final String idStr;
		final Identifier loc;
		final JsonObject props;

		RegSpec(final int kindOrder, final String kind, final String idStr, final Identifier loc, final JsonObject props) {
			this.kindOrder = kindOrder;
			this.kind = kind;
			this.idStr = idStr;
			this.loc = loc;
			this.props = props;
		}
	}

	private static List<Property<?>> buildInferredProperties(final String blockId) {
		Map<String, Set<String>> spec = BLOCKSTATE_PROPS.get(blockId);
		if (spec == null || spec.isEmpty()) {
			return List.of();
		}
		long product = 1L;
		for (Set<String> vals : spec.values()) {
			if (vals == null || vals.isEmpty()) {
				return List.of();
			}
			product *= Math.max(2, vals.size());
			if (product > MAX_INFERRED_BLOCK_STATES) {
				System.err.println("[WebModDynamicRegistry] Skipping inferred blockstate properties for "
					+ blockId + " (state space > " + MAX_INFERRED_BLOCK_STATES + ")");
				return List.of();
			}
		}
		List<Property<?>> out = new ArrayList<>(spec.size());
		for (Map.Entry<String, Set<String>> e : spec.entrySet()) {
			String name = e.getKey();
			Set<String> vals = e.getValue();
			if (vals.size() == 2 && vals.contains("false") && vals.contains("true")) {
				out.add(BooleanProperty.create(name));
				continue;
			}
			int min = Integer.MAX_VALUE;
			int max = Integer.MIN_VALUE;
			boolean allCanonInt = true;
			for (String v : vals) {
				if (!isCanonicalNonNegInt(v)) {
					allCanonInt = false;
					break;
				}
				int iv = Integer.parseInt(v);
				if (iv > 64) {
					allCanonInt = false;
					break;
				}
				if (iv < min) min = iv;
				if (iv > max) max = iv;
			}
			if (allCanonInt && min < max && vals.size() == (max - min + 1)) {
				out.add(IntegerProperty.create(name, min, max));
			} else if (allCanonInt && vals.size() == 1 && min < 64) {
				out.add(IntegerProperty.create(name, min, min + 1));
			} else {
				List<String> sorted = new ArrayList<>(vals);
				if (sorted.size() == 1) {
					// MC 26.3 StateDefinition.Builder.validateProperty requires >= 2 possible values.
					String only = sorted.get(0);
					String extra = only.length() < 64
						? (only + "_")
						: (only.substring(0, 63) + (only.charAt(63) == '0' ? '1' : '0'));
					sorted.add(extra);
				}
				sorted.sort(Comparator.naturalOrder());
				out.add(new WebModStringProperty(name, sorted));
			}
		}
		return out;
	}

	private static boolean isCanonicalNonNegInt(final String s) {
		if (s == null || s.isEmpty() || s.length() > 3) {
			return false;
		}
		if (s.length() > 1 && s.charAt(0) == '0') {
			return false;
		}
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c < '0' || c > '9') {
				return false;
			}
		}
		return true;
	}

	private static final class WebModStringProperty extends Property<String> {
		private final List<String> values;
		private final Map<String, Integer> indexByValue;

		WebModStringProperty(final String name, final List<String> sortedValues) {
			super(name, String.class);
			this.values = List.copyOf(sortedValues);
			Map<String, Integer> map = new HashMap<>(sortedValues.size() * 2);
			for (int i = 0; i < this.values.size(); i++) {
				map.put(this.values.get(i), Integer.valueOf(i));
			}
			this.indexByValue = map;
		}

		@Override
		public List<String> getPossibleValues() {
			return this.values;
		}

		@Override
		public String getName(final String value) {
			return value;
		}

		@Override
		public Optional<String> getValue(final String name) {
			return this.indexByValue.containsKey(name) ? Optional.of(name) : Optional.empty();
		}

		@Override
		public int getInternalIndex(final String value) {
			Integer idx = this.indexByValue.get(value);
			return idx != null ? idx.intValue() : -1;
		}

		@Override
		public boolean equals(final Object obj) {
			if (this == obj) {
				return true;
			}
			if (obj instanceof WebModStringProperty other && super.equals(obj)) {
				return this.values.equals(other.values);
			}
			return false;
		}

		@Override
		public int generateHashCode() {
			return 31 * super.generateHashCode() + this.values.hashCode();
		}
	}

	public static final class WebModBlock extends Block implements BucketPickup, BonemealableBlock {
		private static final VoxelShape SHAPE_SLAB_BOTTOM = Block.box(0, 0, 0, 16, 8, 16);
		private static final VoxelShape SHAPE_SLAB_TOP = Block.box(0, 8, 0, 16, 16, 16);
		private static final VoxelShape SHAPE_CARPET = Block.box(0, 0, 0, 16, 1, 16);
		private static final VoxelShape SHAPE_PLATE = Block.box(1, 0, 1, 15, 1, 15);
		private static final VoxelShape SHAPE_PLATE_PRESSED = Block.box(1, 0, 1, 15, 0.5, 15);
		private static final VoxelShape SHAPE_SIGN = Block.box(4, 0, 4, 12, 16, 12);
		private static final VoxelShape SHAPE_HANGING_SIGN = Block.box(1, 0, 7, 15, 10, 9);
		private static final VoxelShape SHAPE_BUSH = Block.box(2, 0, 2, 14, 12, 14);
		private static final VoxelShape SHAPE_TORCH = Block.box(6, 0, 6, 10, 10, 10);
		private static final VoxelShape SHAPE_FENCE_POST = Block.box(6, 0, 6, 10, 16, 10);
		private static final VoxelShape SHAPE_FENCE_COL_POST = Block.box(6, 0, 6, 10, 24, 10);
		private static final VoxelShape SHAPE_WALL_POST = Block.box(4, 0, 4, 12, 16, 12);
		private static final VoxelShape SHAPE_WALL_COL_POST = Block.box(4, 0, 4, 12, 24, 12);
		private static final VoxelShape SHAPE_PANE_POST = Block.box(7, 0, 7, 9, 16, 9);
		private static final VoxelShape SHAPE_TRAPDOOR_BOTTOM = Block.box(0, 0, 0, 16, 3, 16);
		private static final VoxelShape SHAPE_TRAPDOOR_TOP = Block.box(0, 13, 0, 16, 16, 16);
		private static final VoxelShape SHAPE_PANEL_NORTH = Block.box(0, 0, 13, 16, 16, 16);
		private static final VoxelShape SHAPE_PANEL_SOUTH = Block.box(0, 0, 0, 16, 16, 3);
		private static final VoxelShape SHAPE_PANEL_WEST = Block.box(13, 0, 0, 16, 16, 16);
		private static final VoxelShape SHAPE_PANEL_EAST = Block.box(0, 0, 0, 3, 16, 16);
		private static final VoxelShape SHAPE_SHELF_NORTH = Block.box(0, 0, 11, 16, 16, 16);
		private static final VoxelShape SHAPE_SHELF_SOUTH = Block.box(0, 0, 0, 16, 16, 5);
		private static final VoxelShape SHAPE_SHELF_WEST = Block.box(11, 0, 0, 16, 16, 16);
		private static final VoxelShape SHAPE_SHELF_EAST = Block.box(0, 0, 0, 5, 16, 16);
		private static final VoxelShape SHAPE_WALL_SIGN_NORTH = Block.box(0, 4.5, 14, 16, 12.5, 16);
		private static final VoxelShape SHAPE_WALL_SIGN_SOUTH = Block.box(0, 4.5, 0, 16, 12.5, 2);
		private static final VoxelShape SHAPE_WALL_SIGN_WEST = Block.box(14, 4.5, 0, 16, 12.5, 16);
		private static final VoxelShape SHAPE_WALL_SIGN_EAST = Block.box(0, 4.5, 0, 2, 12.5, 16);
		private static final VoxelShape SHAPE_BUTTON_FLOOR = Block.box(5, 0, 6, 11, 2, 10);
		private static final VoxelShape SHAPE_BUTTON_FLOOR_P = Block.box(5, 0, 6, 11, 1, 10);
		private static final VoxelShape SHAPE_BUTTON_CEIL = Block.box(5, 14, 6, 11, 16, 10);
		private static final VoxelShape SHAPE_BUTTON_CEIL_P = Block.box(5, 15, 6, 11, 16, 10);
		private static final VoxelShape SHAPE_BUTTON_NORTH = Block.box(5, 6, 14, 11, 10, 16);
		private static final VoxelShape SHAPE_BUTTON_NORTH_P = Block.box(5, 6, 15, 11, 10, 16);
		private static final VoxelShape SHAPE_BUTTON_SOUTH = Block.box(5, 6, 0, 11, 10, 2);
		private static final VoxelShape SHAPE_BUTTON_SOUTH_P = Block.box(5, 6, 0, 11, 10, 1);
		private static final VoxelShape SHAPE_BUTTON_WEST = Block.box(14, 6, 5, 16, 10, 11);
		private static final VoxelShape SHAPE_BUTTON_WEST_P = Block.box(15, 6, 5, 16, 10, 11);
		private static final VoxelShape SHAPE_BUTTON_EAST = Block.box(0, 6, 5, 2, 10, 11);
		private static final VoxelShape SHAPE_BUTTON_EAST_P = Block.box(0, 6, 5, 1, 10, 11);
		private static final VoxelShape SHAPE_STAIR_BN = Shapes.or(SHAPE_SLAB_BOTTOM, Block.box(0, 8, 0, 16, 16, 8));
		private static final VoxelShape SHAPE_STAIR_BS = Shapes.or(SHAPE_SLAB_BOTTOM, Block.box(0, 8, 8, 16, 16, 16));
		private static final VoxelShape SHAPE_STAIR_BW = Shapes.or(SHAPE_SLAB_BOTTOM, Block.box(0, 8, 0, 8, 16, 16));
		private static final VoxelShape SHAPE_STAIR_BE = Shapes.or(SHAPE_SLAB_BOTTOM, Block.box(8, 8, 0, 16, 16, 16));
		private static final VoxelShape SHAPE_STAIR_TN = Shapes.or(SHAPE_SLAB_TOP, Block.box(0, 0, 0, 16, 8, 8));
		private static final VoxelShape SHAPE_STAIR_TS = Shapes.or(SHAPE_SLAB_TOP, Block.box(0, 0, 8, 16, 8, 16));
		private static final VoxelShape SHAPE_STAIR_TW = Shapes.or(SHAPE_SLAB_TOP, Block.box(0, 0, 0, 8, 8, 16));
		private static final VoxelShape SHAPE_STAIR_TE = Shapes.or(SHAPE_SLAB_TOP, Block.box(8, 0, 0, 16, 8, 16));

		private final String modBlockId;
		private final String blockKind;
		private final boolean noCollision;
		private final boolean isLiquid;

		public WebModBlock(
				final String modBlockId, final String blockKind,
				final boolean noCollision, final boolean isLiquid, final Properties properties) {
			super(properties);
			this.modBlockId = modBlockId;
			this.blockKind = blockKind != null ? blockKind : "";
			this.noCollision = noCollision;
			this.isLiquid = isLiquid;
		}

		@Override
		protected void createBlockStateDefinition(final StateDefinition.Builder<Block, BlockState> builder) {
			List<Property<?>> props = pendingBlockProps;
			if (props != null) {
				for (int i = 0; i < props.size(); i++) {
					builder.add(props.get(i));
				}
			}
		}

		private static @Nullable String propVal(final BlockState state, final String name) {
			Property<?> p = state.getBlock().getStateDefinition().getProperty(name);
			if (p == null) {
				return null;
			}
			Object v = state.getValue(p);
			return v != null ? v.toString() : null;
		}

		@SuppressWarnings({"unchecked", "rawtypes"})
		private static BlockState trySetProp(final BlockState state, final String name, final String rawVal) {
			if (rawVal == null || rawVal.isEmpty()) {
				return state;
			}
			Property p = state.getBlock().getStateDefinition().getProperty(name);
			if (p == null) {
				return state;
			}
			Optional parsed = p.getValue(rawVal);
			if (parsed.isPresent()) {
				return state.setValue(p, (Comparable) parsed.get());
			}
			return state;
		}

		@Override
		protected VoxelShape getShape(
				final BlockState state, final BlockGetter level, final BlockPos pos, final CollisionContext ctx) {
			return computeShape(state, false);
		}

		@Override
		protected VoxelShape getCollisionShape(
				final BlockState state, final BlockGetter level, final BlockPos pos, final CollisionContext ctx) {
			if (this.noCollision) {
				return Shapes.empty();
			}
			if ("fence_gate".equals(this.blockKind) && "true".equals(propVal(state, "open"))) {
				return Shapes.empty();
			}
			return computeShape(state, true);
		}

		private VoxelShape computeShape(final BlockState state, final boolean collision) {
			return switch (this.blockKind) {
				case "slab" -> {
					String t = propVal(state, "type");
					if ("double".equals(t)) yield Shapes.block();
					if ("top".equals(t)) yield SHAPE_SLAB_TOP;
					yield SHAPE_SLAB_BOTTOM;
				}
				case "stair" -> {
					boolean top = "top".equals(propVal(state, "half"));
					String f = propVal(state, "facing");
					if ("south".equals(f)) yield top ? SHAPE_STAIR_TS : SHAPE_STAIR_BS;
					if ("west".equals(f)) yield top ? SHAPE_STAIR_TW : SHAPE_STAIR_BW;
					if ("east".equals(f)) yield top ? SHAPE_STAIR_TE : SHAPE_STAIR_BE;
					yield top ? SHAPE_STAIR_TN : SHAPE_STAIR_BN;
				}
				case "carpet" -> SHAPE_CARPET;
				case "pressure_plate" -> "true".equals(propVal(state, "powered")) ? SHAPE_PLATE_PRESSED : SHAPE_PLATE;
				case "shelf" -> {
					String f = propVal(state, "facing");
					if ("south".equals(f)) yield SHAPE_SHELF_SOUTH;
					if ("west".equals(f)) yield SHAPE_SHELF_WEST;
					if ("east".equals(f)) yield SHAPE_SHELF_EAST;
					yield SHAPE_SHELF_NORTH;
				}
				case "sign" -> SHAPE_SIGN;
				case "hanging_sign", "wall_hanging_sign" -> SHAPE_HANGING_SIGN;
				case "wall_sign" -> {
					String f = propVal(state, "facing");
					if ("south".equals(f)) yield SHAPE_WALL_SIGN_SOUTH;
					if ("west".equals(f)) yield SHAPE_WALL_SIGN_WEST;
					if ("east".equals(f)) yield SHAPE_WALL_SIGN_EAST;
					yield SHAPE_WALL_SIGN_NORTH;
				}
				case "bush", "double_plant", "sapling" -> SHAPE_BUSH;
				case "torch", "wall_torch" -> SHAPE_TORCH;
				case "trapdoor" -> {
					if ("true".equals(propVal(state, "open"))) {
						String f = propVal(state, "facing");
						if ("south".equals(f)) yield SHAPE_PANEL_SOUTH;
						if ("west".equals(f)) yield SHAPE_PANEL_WEST;
						if ("east".equals(f)) yield SHAPE_PANEL_EAST;
						yield SHAPE_PANEL_NORTH;
					}
					yield "top".equals(propVal(state, "half")) ? SHAPE_TRAPDOOR_TOP : SHAPE_TRAPDOOR_BOTTOM;
				}
				case "door" -> {
					String f = propVal(state, "facing");
					boolean open = "true".equals(propVal(state, "open"));
					boolean right = "right".equals(propVal(state, "hinge"));
					Direction dir = switch (f != null ? f : "north") {
						case "south" -> Direction.SOUTH;
						case "west" -> Direction.WEST;
						case "east" -> Direction.EAST;
						default -> Direction.NORTH;
					};
					if (open) {
						dir = right ? dir.getCounterClockWise() : dir.getClockWise();
					}
					yield switch (dir) {
						case SOUTH -> SHAPE_PANEL_SOUTH;
						case WEST -> SHAPE_PANEL_WEST;
						case EAST -> SHAPE_PANEL_EAST;
						default -> SHAPE_PANEL_NORTH;
					};
				}
				case "button" -> {
					boolean p = "true".equals(propVal(state, "powered"));
					String face = propVal(state, "face");
					if ("floor".equals(face)) yield p ? SHAPE_BUTTON_FLOOR_P : SHAPE_BUTTON_FLOOR;
					if ("ceiling".equals(face)) yield p ? SHAPE_BUTTON_CEIL_P : SHAPE_BUTTON_CEIL;
					String f = propVal(state, "facing");
					if ("south".equals(f)) yield p ? SHAPE_BUTTON_SOUTH_P : SHAPE_BUTTON_SOUTH;
					if ("west".equals(f)) yield p ? SHAPE_BUTTON_WEST_P : SHAPE_BUTTON_WEST;
					if ("east".equals(f)) yield p ? SHAPE_BUTTON_EAST_P : SHAPE_BUTTON_EAST;
					yield p ? SHAPE_BUTTON_NORTH_P : SHAPE_BUTTON_NORTH;
				}
				case "fence" -> collision ? SHAPE_FENCE_COL_POST : SHAPE_FENCE_POST;
				case "fence_gate" -> {
					String f = propVal(state, "facing");
					double h = collision ? 24.0 : 16.0;
					if ("east".equals(f) || "west".equals(f)) {
						yield Block.box(6, 0, 0, 10, h, 16);
					}
					yield Block.box(0, 0, 6, 16, h, 10);
				}
				case "wall" -> collision ? SHAPE_WALL_COL_POST : SHAPE_WALL_POST;
				case "pane" -> SHAPE_PANE_POST;
				case "vine" -> {
					if ("true".equals(propVal(state, "north"))) yield SHAPE_PANEL_SOUTH;
					if ("true".equals(propVal(state, "south"))) yield SHAPE_PANEL_NORTH;
					if ("true".equals(propVal(state, "west"))) yield SHAPE_PANEL_EAST;
					if ("true".equals(propVal(state, "east"))) yield SHAPE_PANEL_WEST;
					yield SHAPE_BUSH;
				}
				default -> Shapes.block();
			};
		}

		@Override
		protected boolean canBeReplaced(final BlockState state, final BlockPlaceContext ctx) {
			if ("slab".equals(this.blockKind) && ctx.getItemInHand().is(this.asItem())) {
				String t = propVal(state, "type");
				if ("bottom".equals(t) || "top".equals(t)) {
					if (ctx.replacingClickedOnBlock()) {
						boolean topClick = ctx.getClickLocation().y - ctx.getClickedPos().getY() > 0.5;
						Direction face = ctx.getClickedFace();
						if ("bottom".equals(t)) {
							return face == Direction.UP || (topClick && face.getAxis().isHorizontal());
						}
						return face == Direction.DOWN || (!topClick && face.getAxis().isHorizontal());
					}
					return true;
				}
			}
			return super.canBeReplaced(state, ctx);
		}

		private boolean isTwoTallBlock() {
			if ("door".equals(this.blockKind) || "double_plant".equals(this.blockKind)) {
				return true;
			}
			Property<?> hp = this.getStateDefinition().getProperty("half");
			return hp != null && hp.getValue("lower").isPresent() && hp.getValue("upper").isPresent();
		}

		private boolean isWoodenKind() {
			int colon = this.modBlockId.indexOf(':');
			String path = colon >= 0 ? this.modBlockId.substring(colon + 1) : this.modBlockId;
			return !isStoneLikePath(path);
		}

		private Direction buttonAttachedDirection(final BlockState state) {
			String face = propVal(state, "face");
			if ("floor".equals(face)) return Direction.UP;
			if ("ceiling".equals(face)) return Direction.DOWN;
			String f = propVal(state, "facing");
			return switch (f != null ? f : "north") {
				case "south" -> Direction.SOUTH;
				case "west" -> Direction.WEST;
				case "east" -> Direction.EAST;
				default -> Direction.NORTH;
			};
		}

		@Override
		public @Nullable BlockState getStateForPlacement(final BlockPlaceContext ctx) {
			BlockPos pos = ctx.getClickedPos();
			Level level = ctx.getLevel();
			if (isTwoTallBlock()) {
				if (pos.getY() >= level.getMaxY() || !level.getBlockState(pos.above()).canBeReplaced(ctx)) {
					return null;
				}
			}
			BlockState existing = level.getBlockState(pos);
			if ("slab".equals(this.blockKind) && existing.is(this)) {
				return trySetProp(trySetProp(existing, "type", "double"), "waterlogged", "false");
			}
			BlockState st = this.defaultBlockState();
			Direction clickedFace = ctx.getClickedFace();
			Direction horiz = ctx.getHorizontalDirection();
			boolean topHalf = clickedFace == Direction.DOWN
				|| (clickedFace != Direction.UP && (ctx.getClickLocation().y - pos.getY() > 0.5));
			st = trySetProp(st, "axis", clickedFace.getAxis().getName());
			if ("slab".equals(this.blockKind)) {
				st = trySetProp(st, "type", topHalf ? "top" : "bottom");
			}
			if ("stair".equals(this.blockKind) || "trapdoor".equals(this.blockKind)) {
				st = trySetProp(st, "half", topHalf ? "top" : "bottom");
			}
			if (isTwoTallBlock()) {
				st = trySetProp(st, "half", "lower");
			}
			if ("wall_sign".equals(this.blockKind) || "wall_hanging_sign".equals(this.blockKind)
					|| "wall_torch".equals(this.blockKind)) {
				if (!clickedFace.getAxis().isHorizontal()) {
					return null;
				}
				st = trySetProp(st, "facing", clickedFace.getName());
			} else if ("button".equals(this.blockKind)) {
				if (clickedFace == Direction.UP) {
					st = trySetProp(st, "face", "floor");
					st = trySetProp(st, "facing", horiz.getName());
				} else if (clickedFace == Direction.DOWN) {
					st = trySetProp(st, "face", "ceiling");
					st = trySetProp(st, "facing", horiz.getName());
				} else {
					st = trySetProp(st, "face", "wall");
					st = trySetProp(st, "facing", clickedFace.getName());
				}
			} else if ("stair".equals(this.blockKind) || "door".equals(this.blockKind)
					|| "fence_gate".equals(this.blockKind)) {
				st = trySetProp(st, "facing", horiz.getName());
			} else if ("shelf".equals(this.blockKind)) {
				st = trySetProp(st, "facing", horiz.getOpposite().getName());
			} else {
				Property<?> fp = this.getStateDefinition().getProperty("facing");
				if (fp != null) {
					boolean hasVertical = fp.getValue("up").isPresent() || fp.getValue("down").isPresent();
					Direction target = hasVertical ? ctx.getNearestLookingDirection().getOpposite() : horiz.getOpposite();
					st = trySetProp(st, "facing", target.getName());
				}
			}
			if (this.getStateDefinition().getProperty("rotation") != null) {
				int rot = Mth.floor((double) ((180.0F + ctx.getRotation()) * 16.0F / 360.0F) + 0.5) & 15;
				st = trySetProp(st, "rotation", Integer.toString(rot));
			}
			if (this.getStateDefinition().getProperty("waterlogged") != null) {
				boolean wl = level.getFluidState(pos).getType() == Fluids.WATER;
				st = trySetProp(st, "waterlogged", wl ? "true" : "false");
			}
			return st;
		}

		@Override
		public void setPlacedBy(
				final Level level, final BlockPos pos, final BlockState state,
				final @Nullable LivingEntity placer, final ItemStack stack) {
			super.setPlacedBy(level, pos, state, placer, stack);
			if (isTwoTallBlock() && "lower".equals(propVal(state, "half"))) {
				BlockState upper = trySetProp(state, "half", "upper");
				if (!upper.equals(state)) {
					level.setBlock(pos.above(), upper, 3);
				}
			}
		}

		@Override
		public BlockState playerWillDestroy(
				final Level level, final BlockPos pos, final BlockState state, final Player player) {
			if (!level.isClientSide() && isTwoTallBlock()) {
				String half = propVal(state, "half");
				if ("upper".equals(half)) {
					BlockPos below = pos.below();
					if (level.getBlockState(below).is(this)) {
						level.setBlock(below, Blocks.AIR.defaultBlockState(), 35);
					}
				} else if ("lower".equals(half)) {
					BlockPos above = pos.above();
					if (level.getBlockState(above).is(this)) {
						level.setBlock(above, Blocks.AIR.defaultBlockState(), 35);
					}
				}
			}
			return super.playerWillDestroy(level, pos, state, player);
		}

		@Override
		protected BlockState updateShape(
				final BlockState state, final LevelReader level, final ScheduledTickAccess ticks,
				final BlockPos pos, final Direction dir, final BlockPos neighborPos,
				final BlockState neighborState, final RandomSource random) {
			if (isTwoTallBlock()) {
				String half = propVal(state, "half");
				if ("lower".equals(half) && dir == Direction.UP && !neighborState.is(this)) {
					return Blocks.AIR.defaultBlockState();
				}
				if ("upper".equals(half) && dir == Direction.DOWN && !neighborState.is(this)) {
					return Blocks.AIR.defaultBlockState();
				}
			}
			if (!this.canSurvive(state, level, pos)) {
				return Blocks.AIR.defaultBlockState();
			}
			return super.updateShape(state, level, ticks, pos, dir, neighborPos, neighborState, random);
		}

		@Override
		protected boolean canSurvive(final BlockState state, final LevelReader level, final BlockPos pos) {
			if (isTwoTallBlock() && "upper".equals(propVal(state, "half"))) {
				return level.getBlockState(pos.below()).is(this);
			}
			return switch (this.blockKind) {
				case "sign", "torch", "pressure_plate", "door" ->
					Block.canSupportCenter(level, pos.below(), Direction.UP);
				case "carpet" ->
					!level.getBlockState(pos.below()).isAir()
						&& Block.isFaceFull(level.getBlockState(pos.below()).getCollisionShape(level, pos.below()), Direction.UP);
				case "bush", "double_plant", "sapling" -> {
					BlockState below = level.getBlockState(pos.below());
					yield isValidPlantSoil(below, this.modBlockId);
				}
				case "vine" -> {
					BlockState above = level.getBlockState(pos.above());
					if (above.is(this) || Block.isFaceFull(above.getCollisionShape(level, pos.above()), Direction.DOWN)) {
						yield true;
					}
					boolean anySide = false;
					for (Direction d : Direction.Plane.HORIZONTAL) {
						BlockState adj = level.getBlockState(pos.relative(d));
						if (Block.isFaceFull(adj.getCollisionShape(level, pos.relative(d)), d.getOpposite())) {
							anySide = true;
							break;
						}
					}
					yield anySide;
				}
				case "wall_sign", "wall_torch" -> {
					String f = propVal(state, "facing");
					Direction dir = switch (f != null ? f : "north") {
						case "south" -> Direction.SOUTH;
						case "west" -> Direction.WEST;
						case "east" -> Direction.EAST;
						default -> Direction.NORTH;
					};
					BlockPos sup = pos.relative(dir.getOpposite());
					yield level.getBlockState(sup).isFaceSturdy(level, sup, dir);
				}
				case "hanging_sign" -> Block.canSupportCenter(level, pos.above(), Direction.DOWN);
				default -> true;
			};
		}

		private static boolean isValidPlantSoil(final BlockState below, final String blockId) {
			if (below.isAir() || below.getFluidState().isSource()) {
				return false;
			}
			if (below.is(BlockTags.DIRT) || below.is(Blocks.FARMLAND) || below.is(BlockTags.SAND)
					|| below.is(BlockTags.NYLIUM) || below.is(Blocks.SOUL_SAND) || below.is(Blocks.SOUL_SOIL)
					|| below.is(Blocks.NETHERRACK) || below.is(Blocks.END_STONE) || below.is(Blocks.MOSS_BLOCK)) {
				return true;
			}
			Identifier bLoc = BuiltInRegistries.BLOCK.getKey(below.getBlock());
			if (bLoc != null && !"minecraft".equals(bLoc.getNamespace())) {
				String p = bLoc.getPath();
				if (p.contains("dirt") || p.contains("grass") || p.contains("sand") || p.contains("loam")
						|| p.contains("mud") || p.contains("moss") || p.contains("mycelium")
						|| p.contains("end_stone") || p.contains("flesh") || p.contains("netherrack")
						|| p.contains("brimstone") || p.contains("orpiment") || p.contains("ash")) {
					return true;
				}
			}
			return false;
		}

		@Override
		protected boolean isSignalSource(final BlockState state) {
			return "button".equals(this.blockKind) || "pressure_plate".equals(this.blockKind);
		}

		@Override
		protected int getSignal(
				final BlockState state, final BlockGetter level, final BlockPos pos, final Direction dir) {
			if (("button".equals(this.blockKind) || "pressure_plate".equals(this.blockKind))
					&& "true".equals(propVal(state, "powered"))) {
				return 15;
			}
			return 0;
		}

		@Override
		protected int getDirectSignal(
				final BlockState state, final BlockGetter level, final BlockPos pos, final Direction dir) {
			if (!"true".equals(propVal(state, "powered"))) {
				return 0;
			}
			if ("pressure_plate".equals(this.blockKind)) {
				return dir == Direction.UP ? 15 : 0;
			}
			if ("button".equals(this.blockKind)) {
				return buttonAttachedDirection(state) == dir ? 15 : 0;
			}
			return 0;
		}

		private void notifyRedstoneNeighbors(final Level level, final BlockPos pos, final BlockState state) {
			level.updateNeighborsAt(pos, this);
			if ("pressure_plate".equals(this.blockKind)) {
				level.updateNeighborsAt(pos.below(), this);
			} else if ("button".equals(this.blockKind)) {
				level.updateNeighborsAt(pos.relative(buttonAttachedDirection(state).getOpposite()), this);
			}
		}

		@Override
		protected void affectNeighborsAfterRemoval(
				final BlockState state, final ServerLevel level, final BlockPos pos, final boolean moved) {
			if (!moved && ("button".equals(this.blockKind) || "pressure_plate".equals(this.blockKind))
					&& "true".equals(propVal(state, "powered"))) {
				notifyRedstoneNeighbors(level, pos, state);
			}
			super.affectNeighborsAfterRemoval(state, level, pos, moved);
		}

		@Override
		protected void entityInside(
				final BlockState state, final Level level, final BlockPos pos,
				final Entity entity, final InsideBlockEffectApplier applier, final boolean isPrecise) {
			if (!level.isClientSide() && "pressure_plate".equals(this.blockKind)) {
				Property<?> powProp = this.getStateDefinition().getProperty("powered");
				if (powProp instanceof BooleanProperty bp && !state.getValue(bp)) {
					BlockState next = state.setValue(bp, Boolean.TRUE);
					level.setBlock(pos, next, 2);
					notifyRedstoneNeighbors(level, pos, next);
					level.playSound(null, pos,
						isWoodenKind() ? SoundEvents.WOODEN_PRESSURE_PLATE_CLICK_ON : SoundEvents.STONE_PRESSURE_PLATE_CLICK_ON,
						SoundSource.BLOCKS, 0.3F, 0.8F);
					level.scheduleTick(pos, this, 20);
				}
			}
		}

		@Override
		protected void tick(
				final BlockState state, final ServerLevel level, final BlockPos pos, final RandomSource random) {
			Property<?> powProp = this.getStateDefinition().getProperty("powered");
			if (!(powProp instanceof BooleanProperty bp) || !state.getValue(bp)) {
				return;
			}
			if ("pressure_plate".equals(this.blockKind)) {
				AABB box = new AABB(pos.getX() + 0.125, pos.getY(), pos.getZ() + 0.125,
					pos.getX() + 0.875, pos.getY() + 0.25, pos.getZ() + 0.875);
				if (!level.getEntitiesOfClass(Entity.class, box, EntitySelector.NO_SPECTATORS).isEmpty()) {
					level.scheduleTick(pos, this, 20);
					return;
				}
				BlockState next = state.setValue(bp, Boolean.FALSE);
				level.setBlock(pos, next, 2);
				notifyRedstoneNeighbors(level, pos, next);
				level.playSound(null, pos,
					isWoodenKind() ? SoundEvents.WOODEN_PRESSURE_PLATE_CLICK_OFF : SoundEvents.STONE_PRESSURE_PLATE_CLICK_OFF,
					SoundSource.BLOCKS, 0.3F, 0.7F);
			} else if ("button".equals(this.blockKind)) {
				BlockState next = state.setValue(bp, Boolean.FALSE);
				level.setBlock(pos, next, 3);
				notifyRedstoneNeighbors(level, pos, next);
				level.playSound(null, pos,
					isWoodenKind() ? SoundEvents.WOODEN_BUTTON_CLICK_OFF : SoundEvents.STONE_BUTTON_CLICK_OFF,
					SoundSource.BLOCKS, 0.3F, 0.5F);
			}
		}

		@Override
		public boolean isValidBonemealTarget(
				final LevelReader level, final BlockPos pos, final BlockState state, final BonemealSource source) {
			return "sapling".equals(this.blockKind);
		}

		@Override
		public boolean isBonemealSuccess(
				final Level level, final RandomSource random, final BlockPos pos,
				final BlockState state, final BonemealSource source) {
			return "sapling".equals(this.blockKind) && random.nextFloat() < 0.45F;
		}

		@Override
		public void performBonemeal(
				final ServerLevel level, final RandomSource random, final BlockPos pos,
				final BlockState state, final BonemealSource source) {
			if (!"sapling".equals(this.blockKind)) {
				return;
			}
			BlockState logState = Blocks.OAK_LOG.defaultBlockState();
			BlockState leavesState = Blocks.OAK_LEAVES.defaultBlockState();
			Identifier selfLoc = Identifier.tryParse(this.modBlockId);
			if (selfLoc != null) {
				String p = selfLoc.getPath();
				String prefix = p.endsWith("_sapling") ? p.substring(0, p.length() - 8) : p;
				Identifier logLoc = Identifier.fromNamespaceAndPath(selfLoc.getNamespace(), prefix + "_log");
				if (BuiltInRegistries.BLOCK.containsKey(logLoc)) {
					logState = BuiltInRegistries.BLOCK.getValue(logLoc).defaultBlockState();
				}
				Identifier leafLoc = Identifier.fromNamespaceAndPath(selfLoc.getNamespace(), prefix + "_leaves");
				if (BuiltInRegistries.BLOCK.containsKey(leafLoc)) {
					leavesState = BuiltInRegistries.BLOCK.getValue(leafLoc).defaultBlockState();
				}
			}
			int height = 4 + random.nextInt(3);
			level.setBlock(pos, logState, 3);
			for (int y = 1; y < height; y++) {
				BlockPos tp = pos.above(y);
				BlockState cur = level.getBlockState(tp);
				if (cur.isAir() || cur.canBeReplaced()) {
					level.setBlock(tp, logState, 3);
				}
			}
			for (int dy = height - 2; dy <= height; dy++) {
				int rad = (dy == height) ? 1 : 2;
				for (int dx = -rad; dx <= rad; dx++) {
					for (int dz = -rad; dz <= rad; dz++) {
						if (dx == 0 && dz == 0 && dy < height) continue;
						if (Math.abs(dx) == rad && Math.abs(dz) == rad && (dy == height || random.nextBoolean())) continue;
						BlockPos lp = pos.offset(dx, dy, dz);
						BlockState cur = level.getBlockState(lp);
						if (cur.isAir() || cur.canBeReplaced()) {
							level.setBlock(lp, leavesState, 3);
						}
					}
				}
			}
		}

		@Override
		public ItemStack pickupBlock(
				final @Nullable LivingEntity user, final LevelAccessor level,
				final BlockPos pos, final BlockState state) {
			if (!this.isLiquid) {
				return ItemStack.EMPTY;
			}
			Identifier bktLoc = FLUID_BLOCK_TO_BUCKET_ITEM.get(this.modBlockId);
			if (bktLoc == null || !BuiltInRegistries.ITEM.containsKey(bktLoc)) {
				return ItemStack.EMPTY;
			}
			level.setBlock(pos, Blocks.AIR.defaultBlockState(), 11);
			return new ItemStack(BuiltInRegistries.ITEM.getValue(bktLoc));
		}

		@Override
		public Optional<SoundEvent> getPickupSound() {
			return this.isLiquid ? Optional.of(SoundEvents.BUCKET_FILL) : Optional.empty();
		}

		@Override
		protected InteractionResult useWithoutItem(
				final BlockState state, final Level level, final BlockPos pos,
				final Player player, final BlockHitResult hit) {
			String r = jsDispatchCustomCallback("block", modBlockId, "use",
				level != null && level.isClientSide(),
				pos.getX(), pos.getY(), pos.getZ(), 0,
				hit != null ? hit.getDirection().ordinal() : -1,
				player != null ? player.getScoreboardName() : "");
			InteractionResult parsed = parseResult(r);
			if (parsed != InteractionResult.PASS) {
				return parsed;
			}
			if ("door".equals(this.blockKind) || "trapdoor".equals(this.blockKind) || "fence_gate".equals(this.blockKind)) {
				Property<?> openProp = this.getStateDefinition().getProperty("open");
				if (openProp instanceof BooleanProperty bp) {
					boolean nextOpen = !state.getValue(bp);
					level.setBlock(pos, state.setValue(bp, nextOpen), 10);
					if ("door".equals(this.blockKind)) {
						String half = propVal(state, "half");
						BlockPos otherPos = "upper".equals(half) ? pos.below() : pos.above();
						BlockState otherState = level.getBlockState(otherPos);
						if (otherState.is(this)) {
							level.setBlock(otherPos, otherState.setValue(bp, nextOpen), 10);
						}
					}
					SoundEvent snd = "fence_gate".equals(this.blockKind)
						? (nextOpen ? SoundEvents.FENCE_GATE_OPEN : SoundEvents.FENCE_GATE_CLOSE)
						: ("trapdoor".equals(this.blockKind)
							? (nextOpen ? SoundEvents.WOODEN_TRAPDOOR_OPEN : SoundEvents.WOODEN_TRAPDOOR_CLOSE)
							: (nextOpen ? SoundEvents.WOODEN_DOOR_OPEN : SoundEvents.WOODEN_DOOR_CLOSE));
					level.playSound(player, pos, snd, SoundSource.BLOCKS, 1.0F, 1.0F);
					return InteractionResult.SUCCESS;
				}
			}
			if ("button".equals(this.blockKind)) {
				Property<?> powProp = this.getStateDefinition().getProperty("powered");
				if (powProp instanceof BooleanProperty bp && !state.getValue(bp)) {
					BlockState next = state.setValue(bp, Boolean.TRUE);
					level.setBlock(pos, next, 3);
					notifyRedstoneNeighbors(level, pos, next);
					boolean wood = isWoodenKind();
					level.playSound(player, pos, wood ? SoundEvents.WOODEN_BUTTON_CLICK_ON : SoundEvents.STONE_BUTTON_CLICK_ON, SoundSource.BLOCKS, 0.3F, 0.6F);
					if (!level.isClientSide()) {
						level.scheduleTick(pos, this, wood ? 30 : 20);
					}
					return InteractionResult.SUCCESS;
				}
			}
			return InteractionResult.PASS;
		}

		@Override
		protected InteractionResult useItemOn(
				final ItemStack stack, final BlockState state, final Level level, final BlockPos pos,
				final Player player, final InteractionHand hand, final BlockHitResult hit) {
			String r = jsDispatchCustomCallback("block", modBlockId, "useOn",
				level != null && level.isClientSide(),
				pos.getX(), pos.getY(), pos.getZ(),
				hand != null ? hand.ordinal() : 0,
				hit != null ? hit.getDirection().ordinal() : -1,
				player != null ? player.getScoreboardName() : "");
			if (r == null || r.isEmpty() || "PASS".equals(r)) {
				return InteractionResult.TRY_WITH_EMPTY_HAND;
			}
			return parseResult(r);
		}

		@Override
		protected void attack(final BlockState state, final Level level, final BlockPos pos, final Player player) {
			jsDispatchCustomCallback("block", modBlockId, "attack",
				level != null && level.isClientSide(),
				pos.getX(), pos.getY(), pos.getZ(), 0, -1,
				player != null ? player.getScoreboardName() : "");
		}

		@Override
		public void destroy(final LevelAccessor level, final BlockPos pos, final BlockState state) {
			jsDispatchCustomCallback("block", modBlockId, "destroy",
				level != null && level.isClientSide(),
				pos.getX(), pos.getY(), pos.getZ(), 0, -1, "");
		}
	}

	public static final class WebModItem extends Item {
		private final String modItemId;

		public WebModItem(final String modItemId, final Properties properties) {
			super(properties);
			this.modItemId = modItemId;
		}

		@Override
		public InteractionResult use(final Level level, final Player player, final InteractionHand hand) {
			BlockPos pos = player != null ? player.blockPosition() : BlockPos.ZERO;
			String r = jsDispatchCustomCallback("item", modItemId, "use",
				level != null && level.isClientSide(),
				pos.getX(), pos.getY(), pos.getZ(),
				hand != null ? hand.ordinal() : 0, -1,
				player != null ? player.getScoreboardName() : "");
			InteractionResult parsed = parseResult(r);
			return parsed != InteractionResult.PASS ? parsed : super.use(level, player, hand);
		}

		@Override
		public InteractionResult useOn(final UseOnContext ctx) {
			Level level = ctx.getLevel();
			BlockPos pos = ctx.getClickedPos();
			Player player = ctx.getPlayer();
			String r = jsDispatchCustomCallback("item", modItemId, "useOn",
				level != null && level.isClientSide(),
				pos.getX(), pos.getY(), pos.getZ(),
				ctx.getHand() != null ? ctx.getHand().ordinal() : 0,
				ctx.getClickedFace() != null ? ctx.getClickedFace().ordinal() : -1,
				player != null ? player.getScoreboardName() : "");
			return parseResult(r);
		}
	}

	public static final class WebModBucketItem extends Item {
		private final String modItemId;
		private final String fluidId;

		public WebModBucketItem(final String modItemId, final String fluidId, final Properties properties) {
			super(properties);
			this.modItemId = modItemId;
			this.fluidId = fluidId != null ? fluidId : "";
		}

		@Override
		public InteractionResult use(final Level level, final Player player, final InteractionHand hand) {
			BlockPos pPos = player != null ? player.blockPosition() : BlockPos.ZERO;
			String r = jsDispatchCustomCallback("item", modItemId, "use",
				level != null && level.isClientSide(),
				pPos.getX(), pPos.getY(), pPos.getZ(),
				hand != null ? hand.ordinal() : 0, -1,
				player != null ? player.getScoreboardName() : "");
			InteractionResult parsed = parseResult(r);
			if (parsed != InteractionResult.PASS) {
				return parsed;
			}
			ItemStack stack = player.getItemInHand(hand);
			BlockHitResult hit = getPlayerPOVHitResult(level, player, ClipContext.Fluid.NONE);
			if (hit.getType() != HitResult.Type.BLOCK) {
				return InteractionResult.PASS;
			}
			BlockPos hitPos = hit.getBlockPos();
			Direction dir = hit.getDirection();
			return tryPlaceFluid(level, player, hand, stack, hitPos, dir);
		}

		@Override
		public InteractionResult useOn(final UseOnContext ctx) {
			Player player = ctx.getPlayer();
			if (player == null) {
				return InteractionResult.PASS;
			}
			return tryPlaceFluid(ctx.getLevel(), player, ctx.getHand(), ctx.getItemInHand(), ctx.getClickedPos(), ctx.getClickedFace());
		}

		private InteractionResult tryPlaceFluid(
				final Level level, final Player player, final InteractionHand hand,
				final ItemStack stack, final BlockPos hitPos, final Direction dir) {
			BlockPos targetPos = level.getBlockState(hitPos).canBeReplaced() ? hitPos : hitPos.relative(dir);
			if (!level.mayInteract(player, hitPos) || !player.mayUseItemAt(targetPos, dir, stack)) {
				return InteractionResult.FAIL;
			}
			BlockState placeState = resolveFluidBlockState();
			if (placeState == null) {
				return InteractionResult.FAIL;
			}
			BlockState existing = level.getBlockState(targetPos);
			if (!existing.isAir() && !existing.canBeReplaced()) {
				return InteractionResult.FAIL;
			}
			if (!level.isClientSide()) {
				level.setBlock(targetPos, placeState, 11);
				level.gameEvent(player, GameEvent.FLUID_PLACE, targetPos);
			}
			level.playSound(player, targetPos, SoundEvents.BUCKET_EMPTY, SoundSource.BLOCKS, 1.0F, 1.0F);
			player.awardStat(Stats.ITEM_USED.get(this));
			ItemStack emptyResult = ItemUtils.createFilledResult(stack, player, BucketItem.getEmptySuccessItem(stack, player));
			return InteractionResult.SUCCESS.heldItemTransformedTo(emptyResult);
		}

		private @Nullable BlockState resolveFluidBlockState() {
			if ("minecraft:water".equals(this.fluidId) || "minecraft:flowing_water".equals(this.fluidId)) {
				return Blocks.WATER.defaultBlockState();
			}
			if ("minecraft:lava".equals(this.fluidId) || "minecraft:flowing_lava".equals(this.fluidId)) {
				return Blocks.LAVA.defaultBlockState();
			}
			Identifier itemLoc = Identifier.tryParse(this.modItemId);
			Identifier blkLoc = resolveFluidBlockId(this.fluidId, itemLoc);
			if (blkLoc != null && BuiltInRegistries.BLOCK.containsKey(blkLoc)) {
				return BuiltInRegistries.BLOCK.getValue(blkLoc).defaultBlockState();
			}
			return null;
		}
	}

	public static final class WebModBoatItem extends BoatItem {
		private final String modItemId;
		private final EntityType<? extends AbstractBoat> boatEntityType;

		public WebModBoatItem(
				final String modItemId,
				final EntityType<? extends AbstractBoat> entityType,
				final Properties properties) {
			super(entityType, properties);
			this.modItemId = modItemId;
			this.boatEntityType = entityType;
		}

		@Override
		public InteractionResult useOn(final UseOnContext ctx) {
			Level level = ctx.getLevel();
			Player player = ctx.getPlayer();
			if (player == null) {
				return InteractionResult.PASS;
			}
			Vec3 loc = ctx.getClickLocation();
			AbstractBoat boat = this.boatEntityType.create(level, EntitySpawnReason.SPAWN_ITEM_USE);
			if (boat == null) {
				return InteractionResult.FAIL;
			}
			boat.setInitialPos(loc.x, loc.y, loc.z);
			boat.setYRot(player.getYRot());
			if (!level.noCollision(boat, boat.getBoundingBox())) {
				return InteractionResult.FAIL;
			}
			if (!level.isClientSide()) {
				level.addFreshEntity(boat);
				level.gameEvent(player, GameEvent.ENTITY_PLACE, loc);
				ctx.getItemInHand().consume(1, player);
			}
			player.awardStat(Stats.ITEM_USED.get(this));
			return InteractionResult.SUCCESS;
		}

		@Override
		public InteractionResult use(final Level level, final Player player, final InteractionHand hand) {
			return super.use(level, player, hand);
		}
	}

	public static final class WebModBlockItem extends BlockItem {
		private final String modItemId;
		private final @Nullable Block wallBlock;

		public WebModBlockItem(
				final String modItemId, final Block block,
				final @Nullable Block wallBlock, final Properties properties) {
			super(block, properties);
			this.modItemId = modItemId;
			this.wallBlock = wallBlock;
		}

		@Override
		protected @Nullable BlockState getPlacementState(final BlockPlaceContext ctx) {
			if (this.wallBlock != null && ctx.getClickedFace().getAxis().isHorizontal()) {
				BlockState wallState = this.wallBlock.getStateForPlacement(ctx);
				if (wallState != null && this.canPlace(ctx, wallState)) {
					return wallState;
				}
			}
			return super.getPlacementState(ctx);
		}

		@Override
		public Component getName(final ItemStack stack) {
			Component base = super.getName(stack);
			if (base != null && base.getContents() instanceof net.minecraft.network.chat.contents.TranslatableContents tc) {
				String key = tc.getKey();
				net.minecraft.locale.Language lang = net.minecraft.locale.Language.getInstance();
				if (lang != null && !lang.has(key)) {
					String alt = key.startsWith("item.")
						? ("block." + key.substring(5))
						: (key.startsWith("block.") ? ("item." + key.substring(6)) : null);
					if (alt != null && lang.has(alt)) {
						return Component.translatable(alt);
					}
				}
			}
			return base;
		}

		@Override
		public InteractionResult useOn(final UseOnContext ctx) {
			Level level = ctx.getLevel();
			BlockPos pos = ctx.getClickedPos();
			Player player = ctx.getPlayer();
			String r = jsDispatchCustomCallback("item", modItemId, "useOn",
				level != null && level.isClientSide(),
				pos.getX(), pos.getY(), pos.getZ(),
				ctx.getHand() != null ? ctx.getHand().ordinal() : 0,
				ctx.getClickedFace() != null ? ctx.getClickedFace().ordinal() : -1,
				player != null ? player.getScoreboardName() : "");
			if ("FAIL".equals(r) || "CONSUME".equals(r) || "SUCCESS".equals(r)) {
				return parseResult(r);
			}
			return super.useOn(ctx);
		}
	}

	private static final class BoatEntitySpec {
		final EntityType<? extends AbstractBoat> entityType;
		final Identifier entityLoc;
		final boolean hasChest;
		final boolean isRaft;

		BoatEntitySpec(final EntityType<? extends AbstractBoat> entityType, final Identifier entityLoc,
				final boolean hasChest, final boolean isRaft) {
			this.entityType = entityType;
			this.entityLoc = entityLoc;
			this.hasChest = hasChest;
			this.isRaft = isRaft;
		}
	}

	private static final class WebModBoatRenderer extends AbstractBoatRenderer {
		private final EntityModel<BoatRenderState> model;
		private final Model.@Nullable Simple waterPatchModel;

		WebModBoatRenderer(final EntityRendererProvider.Context ctx, final ModelLayerLocation layer,
				final Identifier texture, final boolean isRaft) {
			super(ctx, texture);
			this.model = isRaft ? new RaftModel(ctx.bakeLayer(layer)) : new BoatModel(ctx.bakeLayer(layer));
			this.waterPatchModel = isRaft
				? null
				: new Model.Simple(ctx.bakeLayer(ModelLayers.BOAT_WATER_PATCH), id -> RenderTypes.waterMask());
		}

		@Override
		protected EntityModel<BoatRenderState> model() {
			return this.model;
		}

		@Override
		protected void submitTypeAdditions(
				final BoatRenderState state,
				final com.mojang.blaze3d.vertex.PoseStack poseStack,
				final net.minecraft.client.renderer.SubmitNodeCollector submitNodeCollector,
				final int packedLight) {
			if (this.waterPatchModel != null && !state.isUnderWater) {
				submitNodeCollector.submitModel(
					this.waterPatchModel, Unit.INSTANCE, poseStack,
					this.waterPatchModel.renderType(this.texture), packedLight,
					OverlayTexture.NO_OVERLAY, state.outlineColor);
			}
		}
	}

	private static final class WebModFluidPair {
		final String namespace;
		final String basePath;
		@Nullable WebModFlowingFluid source;
		@Nullable WebModFlowingFluid flowing;
		@Nullable Identifier sourceLoc;
		@Nullable Identifier flowingLoc;
		@Nullable Identifier blockLoc;
		@Nullable Identifier bucketItemLoc;
		int tickDelay = 5;

		WebModFluidPair(final String namespace, final String basePath) {
			this.namespace = namespace;
			this.basePath = basePath;
			this.blockLoc = Identifier.fromNamespaceAndPath(namespace, basePath);
			this.bucketItemLoc = Identifier.fromNamespaceAndPath(namespace, basePath + "_bucket");
		}
	}

	private static abstract class WebModFlowingFluid extends FlowingFluid {
		final WebModFluidPair pair;

		WebModFlowingFluid(final WebModFluidPair pair) {
			this.pair = pair;
		}

		@Override
		public Fluid getFlowing() {
			return pair.flowing != null ? pair.flowing : this;
		}

		@Override
		public Fluid getSource() {
			return pair.source != null ? pair.source : this;
		}

		@Override
		public Item getBucket() {
			if (pair.bucketItemLoc != null && BuiltInRegistries.ITEM.containsKey(pair.bucketItemLoc)) {
				return BuiltInRegistries.ITEM.getValue(pair.bucketItemLoc);
			}
			return Items.AIR;
		}

		@Override
		protected boolean canConvertToSource(final ServerLevel level) {
			return false;
		}

		@Override
		protected void beforeDestroyingBlock(final LevelAccessor level, final BlockPos pos, final BlockState state) {
			BlockEntity be = state.hasBlockEntity() ? level.getBlockEntity(pos) : null;
			Block.dropResources(state, level, pos, be);
		}

		@Override
		protected int getSlopeFindDistance(final LevelReader level) {
			return 4;
		}

		@Override
		protected int getDropOff(final LevelReader level) {
			return 1;
		}

		@Override
		public int getTickDelay(final LevelReader level) {
			return pair.tickDelay > 0 ? pair.tickDelay : 5;
		}

		@Override
		protected float getExplosionResistance() {
			return 100.0F;
		}

		@Override
		protected boolean canBeReplacedWith(
				final FluidState state, final BlockGetter level, final BlockPos pos,
				final Fluid fluid, final Direction direction) {
			return direction == Direction.DOWN && !isSame(fluid);
		}

		@Override
		public boolean isSame(final Fluid other) {
			return other == getSource() || other == getFlowing();
		}

		@Override
		protected BlockState createLegacyBlock(final FluidState state) {
			if (pair.blockLoc != null && BuiltInRegistries.BLOCK.containsKey(pair.blockLoc)) {
				Block b = BuiltInRegistries.BLOCK.getValue(pair.blockLoc);
				if (b instanceof LiquidBlock) {
					return b.defaultBlockState().setValue(LiquidBlock.LEVEL, Integer.valueOf(getLegacyLevel(state)));
				}
				return b.defaultBlockState();
			}
			return Blocks.AIR.defaultBlockState();
		}

		@Override
		public Optional<SoundEvent> getPickupSound() {
			return Optional.of(SoundEvents.BUCKET_FILL);
		}

		static final class Source extends WebModFlowingFluid {
			Source(final WebModFluidPair pair) {
				super(pair);
			}

			@Override
			public int getAmount(final FluidState state) {
				return 8;
			}

			@Override
			public boolean isSource(final FluidState state) {
				return true;
			}
		}

		static final class Flowing extends WebModFlowingFluid {
			Flowing(final WebModFluidPair pair) {
				super(pair);
			}

			@Override
			protected void createFluidStateDefinition(final StateDefinition.Builder<Fluid, FluidState> builder) {
				super.createFluidStateDefinition(builder);
				builder.add(LEVEL);
			}

			@Override
			public int getAmount(final FluidState state) {
				return state.getValue(LEVEL);
			}

			@Override
			public boolean isSource(final FluidState state) {
				return false;
			}
		}
	}

	private static final class WebModLiquidBlock extends LiquidBlock {
		WebModLiquidBlock(final FlowingFluid fluid, final Properties props) {
			super(fluid, props);
		}
	}

	private static final class WebModStairBlock extends StairBlock {
		WebModStairBlock(final BlockState baseState, final Properties props) {
			super(baseState, props);
		}
	}

	private static final class WebModDoorBlock extends DoorBlock {
		WebModDoorBlock(final BlockSetType type, final Properties props) {
			super(type, props);
		}
	}

	private static final class WebModTrapDoorBlock extends TrapDoorBlock {
		WebModTrapDoorBlock(final BlockSetType type, final Properties props) {
			super(type, props);
		}
	}

	private static final class WebModWallBlock extends WallBlock {
		WebModWallBlock(final Properties props) {
			super(props);
		}
	}

	private static final class WebModButtonBlock extends ButtonBlock {
		WebModButtonBlock(final BlockSetType type, final int ticksToStayPressed, final Properties props) {
			super(type, ticksToStayPressed, props);
		}
	}

	private static final class WebModPressurePlateBlock extends PressurePlateBlock {
		WebModPressurePlateBlock(final BlockSetType type, final Properties props) {
			super(type, props);
		}
	}

	private static final class WebModFallingBlock extends FallingBlock {
		WebModFallingBlock(final Properties props) {
			super(props);
		}

		@Override
		public int getDustColor(final BlockState state, final BlockGetter level, final BlockPos pos) {
			return 0xFF888888;
		}
	}

	private static final class WebModPaneBlock extends IronBarsBlock {
		WebModPaneBlock(final Properties props) {
			super(props);
		}
	}

	private static final class WebModTorchBlock extends TorchBlock {
		WebModTorchBlock(final SimpleParticleType particle, final Properties props) {
			super(particle, props);
		}
	}

	private static final class WebModWallTorchBlock extends WallTorchBlock {
		WebModWallTorchBlock(final SimpleParticleType particle, final Properties props) {
			super(particle, props);
		}
	}

	private static final class WebModSignBlockEntity extends SignBlockEntity {
		WebModSignBlockEntity(final BlockPos pos, final BlockState state) {
			super(webSignBeType, pos, state);
		}

		@Override
		public boolean isValidBlockState(final BlockState state) {
			return state.getBlock() instanceof SignBlock;
		}
	}

	private static final class WebModHangingSignBlockEntity extends HangingSignBlockEntity {
		WebModHangingSignBlockEntity(final BlockPos pos, final BlockState state) {
			super(pos, state);
		}

		@Override
		public BlockEntityType<?> getType() {
			return webHangingSignBeType != null ? webHangingSignBeType : super.getType();
		}

		@Override
		public boolean isValidBlockState(final BlockState state) {
			return state.getBlock() instanceof CeilingHangingSignBlock || state.getBlock() instanceof WallHangingSignBlock;
		}
	}

	private static final class WebModShelfBlockEntity extends ShelfBlockEntity {
		WebModShelfBlockEntity(final BlockPos pos, final BlockState state) {
			super(pos, state);
		}

		@Override
		public BlockEntityType<?> getType() {
			return webShelfBeType != null ? webShelfBeType : super.getType();
		}

		@Override
		public boolean isValidBlockState(final BlockState state) {
			return state.getBlock() instanceof ShelfBlock;
		}
	}

	private static final class WebModStandingSignBlock extends StandingSignBlock {
		WebModStandingSignBlock(final WoodType woodType, final Properties props) {
			super(woodType, props);
		}

		@Override
		public BlockEntity newBlockEntity(final BlockPos pos, final BlockState state) {
			return new WebModSignBlockEntity(pos, state);
		}
	}

	private static final class WebModWallSignBlock extends WallSignBlock {
		WebModWallSignBlock(final WoodType woodType, final Properties props) {
			super(woodType, props);
		}

		@Override
		public BlockEntity newBlockEntity(final BlockPos pos, final BlockState state) {
			return new WebModSignBlockEntity(pos, state);
		}
	}

	private static final class WebModCeilingHangingSignBlock extends CeilingHangingSignBlock {
		WebModCeilingHangingSignBlock(final WoodType woodType, final Properties props) {
			super(woodType, props);
		}

		@Override
		public BlockEntity newBlockEntity(final BlockPos pos, final BlockState state) {
			return new WebModHangingSignBlockEntity(pos, state);
		}
	}

	private static final class WebModWallHangingSignBlock extends WallHangingSignBlock {
		WebModWallHangingSignBlock(final WoodType woodType, final Properties props) {
			super(woodType, props);
		}

		@Override
		public BlockEntity newBlockEntity(final BlockPos pos, final BlockState state) {
			return new WebModHangingSignBlockEntity(pos, state);
		}
	}

	private static final class WebModShelfBlock extends ShelfBlock {
		WebModShelfBlock(final Properties props) {
			super(props);
		}

		@Override
		public BlockEntity newBlockEntity(final BlockPos pos, final BlockState state) {
			return new WebModShelfBlockEntity(pos, state);
		}
	}

	@JSBody(script = ""
		+ "try {"
		+ "  var b = globalThis.EaglerJvmBridge;"
		+ "  if (b && typeof b.drainPendingRegistrationsJson === 'function') {"
		+ "    var out = b.drainPendingRegistrationsJson();"
		+ "    return typeof out === 'string' ? out : '';"
		+ "  }"
		+ "} catch (e) {"
		+ "  if (typeof console !== 'undefined' && console.warn) { console.warn('[WebModDynamicRegistry] drain failed:', e); }"
		+ "}"
		+ "return '';")
	private static native String jsDrainPendingRegistrations();

	@JSBody(
		params = {"kind", "id", "event", "isClient", "x", "y", "z", "handOrd", "dirOrd", "playerName"},
		script = ""
		+ "try {"
		+ "  var b = globalThis.EaglerJvmBridge;"
		+ "  if (b && typeof b.dispatchCustomItemOrBlock === 'function') {"
		+ "    var out = b.dispatchCustomItemOrBlock(kind, id, event, isClient, x, y, z, handOrd, dirOrd, playerName);"
		+ "    return typeof out === 'string' ? out : '';"
		+ "  }"
		+ "} catch (e) {"
		+ "  if (!globalThis.__webModDynErrLogged) { globalThis.__webModDynErrLogged = {}; }"
		+ "  var ek = kind + ':' + id + ':' + event;"
		+ "  if (!globalThis.__webModDynErrLogged[ek]) {"
		+ "    globalThis.__webModDynErrLogged[ek] = 1;"
		+ "    if (typeof console !== 'undefined' && console.warn) { console.warn('[WebModDynamicRegistry] callback failed ' + ek + ':', e); }"
		+ "  }"
		+ "}"
		+ "return '';")
	private static native String jsDispatchCustomCallback(
		String kind, String id, String event, boolean isClient,
		int x, int y, int z, int handOrd, int dirOrd, String playerName);
}
