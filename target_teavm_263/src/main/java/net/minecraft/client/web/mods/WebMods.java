package net.minecraft.client.web.mods;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.Window;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.jspecify.annotations.Nullable;
import net.minecraft.SharedConstants;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.WebContainerAccess;
import net.minecraft.client.gui.screens.recipebook.RecipeCollection;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.FogRenderer;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.client.web.WebLifecycleMsg;
import net.minecraft.client.web.WebSaves;
import net.minecraft.client.web.WebWorkerLifecycle;
import net.minecraft.client.web.lod.WebLodEngine;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.VanillaPackResources;
import net.minecraft.server.packs.metadata.pack.PackFormat;
import net.minecraft.server.packs.repository.Pack;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeAccess;
import net.minecraft.world.item.crafting.SelectableRecipe;
import net.minecraft.world.item.crafting.StonecutterRecipe;
import net.minecraft.world.item.crafting.display.FurnaceRecipeDisplay;
import net.minecraft.world.item.crafting.display.RecipeDisplay;
import net.minecraft.world.item.crafting.display.RecipeDisplayEntry;
import net.minecraft.world.item.crafting.display.ShapedCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.ShapelessCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;
import net.minecraft.world.item.crafting.display.SmithingRecipeDisplay;
import net.minecraft.world.item.crafting.display.StonecutterRecipeDisplay;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Float64Array;
import org.teavm.jso.typedarrays.Int8Array;

/**
 * In-browser Mod Manager, Pure-Data/Asset Mod Extractor, Baked WASM Profile Selector, and
 * {@code window.EaglerMods} JavaScript Mod Runtime.
 *
 * <p>Storage lives under {@code /config/mods} (and extracted resource packs under
 * {@code /resourcepacks}), both of which {@link WebSaves} mirrors to IndexedDB on the page realm so
 * installed mods survive page reloads without touching the worker-owned {@code /saves} root.
 *
 * <p>Extracted data packs from pure data/asset mods are staged in {@code /config/mods/datapacks}
 * and forwarded into newly created worlds via {@link #appendDataPacksTo(WebLifecycleMsg.OpenSpec)}.
 */
public final class WebMods {
	/** Stored mod files (.js, .mjs, .jar, .mcmod.zip) — mirrored to IndexedDB under /config. */
	public static final String DIR = "/config/mods";
	/** Extracted data packs from pure data/asset mods — mirrored under /config. */
	public static final String DATAPACKS_DIR = DIR + "/datapacks";
	/** Vanilla resource packs folder — mirrored under /resourcepacks. */
	private static final String RESOURCEPACKS_DIR = "/resourcepacks";
	/** Persisted disable list ({@code disabled=<filename>}). */
	private static final String STATE_FILE = DIR + "/state.txt";
	/** Persisted installed modpack registry ({@code /config/mods/modpacks.json}). */
	private static final String MODPACKS_FILE = DIR + "/modpacks.json";
	/** localStorage key read synchronously by index.html to choose a baked WASM profile. */
	public static final String LS_MOD_PROFILE = "minecraft.modprofile.selected";
	/** Optional localStorage override for the local mod-builder base URL. */
	public static final String LS_MOD_BUILDER_URL = "minecraft.modbuilder.url";
	/** localStorage hint read by index.html to preload JVM mod translator/bridge only when Java mods are enabled. */
	public static final String LS_HAS_JAVA_MODS = "minecraft.webmods.hasJavaMods";

	private static final int FALLBACK_RESOURCE_FORMAT = 104;
	static final int FALLBACK_DATA_FORMAT = 129;
	private static final long TICK_INTERVAL_NANOS = 50_000_000L; // 20 Hz fallback tick pulse

	private static boolean installed;
	private static boolean scanned;
	private static boolean modpacksLoaded;
	private static boolean modpacksDirty;
	private static final Map<String, InstalledMod> mods = new LinkedHashMap<>();
	private static final Map<String, InstalledModpack> modpacks = new LinkedHashMap<>();
	private static final Set<String> disabledFiles = new HashSet<>();
	private static final Set<String> runningJsFiles = new HashSet<>();
	private static final Set<String> runningJvmFiles = new HashSet<>();
	private static final Map<String, byte[]> pendingJvmLoads = new LinkedHashMap<>();
	private static boolean jvmScriptsLoading;
	private static String status = "";
	private static String dependencyProgress = "";
	private static String bootedProfile = "";
	private static Runnable onChanged;
	private static int lastBuilderRev = -1;
	private static Reload pendingReload;
	private static String recoveryUrl;
	private static boolean gpuRecovery;

	// Reference-counted batching so multi-mod imports perform AT MOST ONE resource reload & save flush
	private static int batchDepth;
	private static final Set<String> batchAddedPacks = new LinkedHashSet<>();
	private static final Set<String> batchRemovedPacks = new LinkedHashSet<>();
	private static final Map<String, byte[]> batchDeferredJvmMods = new LinkedHashMap<>();
	private static final Set<InstalledMod> batchLocalImports = new LinkedHashSet<>();
	private static boolean batchPersistDirty;
	private static boolean batchSavesDirty;
	private static boolean batchNotifyDirty;
	private static boolean inModSendChat;
	private static int lastJvmHookEpoch = -1;
	private static long lastSyncTickCounter = -1L;
	private static boolean suppressToggleToasts;
	private static boolean transientToggleMode;

	// Fast static active-mod & hook flags (zero overhead in Camera / LightmapRenderStateExtractor / onFrame when false)
	private static boolean hasActiveJsMods;
	private static boolean hasActiveJvmMods;
	private static boolean hasJvmHooks;
	private static boolean hasFovHooks;
	private static boolean hasGammaHooks;
	private static boolean hasHudHooks;
	private static boolean hasTickHooks;
	private static boolean hasFrameHooks;
	private static boolean hasJsTickListeners;
	private static boolean hasJsScreenListeners;
	private static boolean hasJsWorldJoinListeners;
	private static boolean hasJsWorldLeaveListeners;
	private static boolean hasJsChunkLoadListeners;
	private static boolean hasJsChunkUnloadListeners;
	private static boolean hasJvmTickStartHooks;
	private static boolean hasJvmWorldTickStartHooks;
	private static boolean hasJvmPlayerTickHooks;
	private static boolean hasJvmWorldTickEndHooks;
	private static boolean hasJvmTickEndHooks;
	private static boolean hasJvmScreenHooks;
	private static boolean hasJvmScreenChangeHooks;
	private static boolean hasJvmContainerOpenHooks;
	private static boolean hasJvmContainerCloseHooks;
	private static boolean hasJvmContainerRenderHooks;
	private static boolean hasJvmWorldJoinHooks;
	private static boolean hasJvmWorldLeaveHooks;
	private static boolean hasJvmServerStartHooks;
	private static boolean hasJvmRecipesUpdatedHooks;
	private static boolean hasJvmTagsUpdatedHooks;
	private static boolean hasJvmDimChangeHooks;
	private static boolean hasJvmHurtHooks;
	private static boolean hasJvmDeathHooks;
	private static boolean hasJvmRespawnHooks;
	private static boolean hasDebugHudHooks;
	private static boolean hasJvmMountHooks;
	private static boolean hasJvmDismountHooks;
	private static boolean hasJvmChatSendHooks;
	private static boolean hasJvmChatReceiveHooks;
	private static boolean hasJvmMouseHooks;
	private static boolean hasJvmLeftClickHooks;
	private static boolean hasJvmRightClickHooks;
	private static boolean hasJvmScrollHooks;
	private static boolean hasJvmMouseTurnHooks;
	private static boolean hasJvmTooltipHooks;
	private static boolean hasJvmOptionsSaveHooks;
	private static boolean hasJvmFogSetupHooks;
	private static boolean hasJvmEntityLoadHooks;
	private static boolean hasJvmEntityUnloadHooks;
	private static boolean hasJvmSoundPlayHooks;
	private static boolean hasJvmKeyHooks;
	private static boolean hasJvmOptionsLoadHooks;
	private static boolean hasJvmFrameStartHooks;
	private static boolean hasJvmFrameEndHooks;
	private static boolean hasJvmWorldRenderStartHooks;
	private static boolean hasJvmWorldRenderEndHooks;
	private static boolean hasJvmLevelExtractHooks;
	private static boolean hasJvmCameraUpdateHooks;
	private static boolean hasJvmMouseGrabHooks;
	private static boolean hasJvmMouseReleaseHooks;
	private static boolean hasJvmGameEventHooks;
	private static boolean hasJvmChunkLoadHooks;
	private static boolean hasJvmChunkUnloadHooks;
	private static boolean hasJvmBlockUseHooks;
	private static boolean hasJvmBlockBreakHooks;
	private static boolean hasJvmDestroyBlockHooks;
	private static boolean hasJvmEntityInteractHooks;
	private static boolean hasJvmEntityAttackHooks;
	private static boolean hasJvmItemUseHooks;
	private static boolean hasJvmResourceReloadHooks;
	private static boolean hasJvmCustomPayloadS2CHooks;
	private static boolean hasJvmContainerInputHooks;
	private static boolean hasJvmBlockPlaceHooks;
	private static boolean hasJvmBlockBreakSpeedHooks;
	private static boolean hasJvmChatLineHooks;
	private static boolean hasJvmParticleAddHooks;
	private static boolean hasJvmItemCraftHooks;
	private static boolean hasJvmItemSmeltHooks;
	private static boolean hasJvmScreenEffectHooks;
	private static boolean hasJvmCommandSendHooks;
	private static boolean hasJvmMouseMovementHooks;
	private static boolean hasJvmMouseTurnPlayerHooks;
	private static boolean hasJvmCameraAlignHooks;
	private static boolean hasRegisteredKeyMappings;
	private static boolean hasNativeHudOverlays;
	private static boolean hasNativeScreenOverlays;
	private static boolean legacyHudCanvasDirty;
	private static boolean builderActive;
	private static @Nullable Screen lastDispatchedScreen;
	private static boolean lastDispatchedScreenInit;
	private static final double[] liveNumScratch = new double[51];

	// Client-side vanilla-formula food exhaustion estimator (server never syncs exhaustion without server AppleSkin)
	private static float trackedExhaustion;
	private static float lastTrackedSaturation = -1.0F;
	private static int lastTrackedFood = -1;
	private static double lastExhX = Double.NaN;
	private static double lastExhZ = Double.NaN;
	private static boolean lastExhOnGround = true;
	private static long lastExhTick = -1L;

	// Lazy item/registry/tag/recipe caches for JEI, REI, EMI, Jade, AppleSkin, etc. (zero vanilla boot cost)
	private static @Nullable String cachedRegisteredItemIds;
	private static int cachedRegisteredItemCount = -1;
	private static final Map<String, String> cachedRegistryIds = new HashMap<>();
	private static final Map<String, String> cachedRegistryTags = new HashMap<>();
	private static @Nullable String cachedVanillaRecipesJson;
	private static @Nullable String cachedRecipesJson;
	private static int cachedRecipesBookCount = -1;
	private static int cachedRecipesModHash = -1;

	// Phase 3 / Phase 4: Unclamped gamma override, camera override & virtual screen state
	private static float webGammaOverride = Float.NaN;
	private static boolean cameraOverrideActive;
	private static double cameraOverrideX = Double.NaN;
	private static double cameraOverrideY = Double.NaN;
	private static double cameraOverrideZ = Double.NaN;
	private static float cameraOverrideYaw = Float.NaN;
	private static float cameraOverridePitch = Float.NaN;
	private static float cameraOverrideRoll;
	private static boolean cameraOverrideDetached;
	private static boolean virtualScreenOpen;
	private static boolean worldRenderEndDispatchedThisFrame;
	private static boolean lodAutoEnabledByMod;
	private static boolean lodExplicitlySetByUser;

	// Lifecycle tracking for JS/JVM event hooks
	private static long frameCounter;
	private static long tickCounter;
	private static long lastFrameNanos;
	private static long lastTickPulseNanos;
	private static long lastLevelGameTime = Long.MIN_VALUE;
	private static boolean explicitTickHookSeen;
	private static String lastScreenName = "";
	private static boolean lastScreenContainer;
	private static boolean lastInWorld;
	private static String lastTrackedDim = "";
	private static Object lastLodDimObj;
	private static float lastTrackedHealth = -1.0F;
	private static boolean lastTrackedDead;
	private static boolean lastTrackedPassenger;

	// Zero-allocation reference caches for syncLiveState string fields
	private static boolean liveStateStringsInit;
	private static Object lastDimension;
	private static Screen lastScreen;
	private static Object lastMainItem;
	private static Object lastOffItem;
	private static LocalPlayer lastPlayer;
	private static GameType lastGameType;
	private static Object lastUser;
	private static String cachedDimension = "";
	private static String cachedScreenName = "";
	private static String cachedScreenTitle = "";

	private WebMods() {
	}

	/** View of one mod stored in {@code /config/mods}. */
	public static final class InstalledMod {
		public final String file;
		public final ModJarInspector.ModInfo info;
		public final int byteSize;
		public boolean enabled;
		public boolean jsRunning;
		public boolean jvmTranslated;
		public String jvmSummary = "";
		public boolean jvmHasUnsupportedMixins;
		public int jvmClassesLoaded;
		public int jvmEntrypointsRun;
		public int jvmMixinsAttached;
		public int jvmMixinsUnsupported;
		public int jvmSoftStubCount;
		public int jvmHookSkips;
		public int jvmHudDraws;
		public boolean jvmNeedsNative3DRenderer;
		public boolean jvmImpossible;
		public String jvmRuntimeStatus = "";
		public String jvmRuntimeReason = "";
		public String jvmLastHookError = "";
		public String extractedResourcePack;
		public String extractedDataPack;
		public String runtimeError = "";

		InstalledMod(final String file, final ModJarInspector.ModInfo info, final int byteSize, final boolean enabled) {
			this.file = file;
			this.info = info;
			this.byteSize = byteSize;
			this.enabled = enabled;
		}

		public boolean canRunInBrowser() {
			return this.info.canRunInBrowser();
		}

		public boolean canRunViaTranslator() {
			return isJvmTranslatableKind(this.info.kind);
		}

		public boolean isFabricBakeable() {
			return this.info.kind == ModJarInspector.ModKind.FABRIC_NEEDS_BAKE;
		}

		public boolean isNativeLod() {
			return WebMods.isNativeLodMod(this);
		}

		public boolean isToggleable() {
			return this.canRunInBrowser() || this.canRunViaTranslator() || this.isNativeLod();
		}

		public boolean canExtractPack() {
			return this.info.canExtractPack();
		}

		public boolean hasExtractedPacks() {
			return this.extractedResourcePack != null || this.extractedDataPack != null;
		}
	}

	/** Persisted metadata for an installed Modrinth {@code .mrpack} modpack. */
	public static final class InstalledModpack {
		public final String id;
		public final String slug;
		public final String name;
		public final String version;
		public final String filename;
		public final String mcVersion;
		public final String loader;
		public final List<String> modFiles;
		public final List<String> resourcePacks;
		public final List<String> dataPacks;

		public InstalledModpack(
				final String id,
				final String slug,
				final String name,
				final String version,
				final String filename,
				final String mcVersion,
				final String loader,
				final List<String> modFiles) {
			this(id, slug, name, version, filename, mcVersion, loader, modFiles, Collections.emptyList(), Collections.emptyList());
		}

		public InstalledModpack(
				final String id,
				final String slug,
				final String name,
				final String version,
				final String filename,
				final String mcVersion,
				final String loader,
				final List<String> modFiles,
				final List<String> resourcePacks,
				final List<String> dataPacks) {
			this.id = id == null ? "" : id;
			this.slug = slug == null ? "" : slug;
			this.name = name == null ? "" : name;
			this.version = version == null ? "" : version;
			this.filename = filename == null ? "" : filename;
			this.mcVersion = mcVersion == null ? "" : mcVersion;
			this.loader = loader == null ? "" : loader;
			this.modFiles = modFiles == null
				? Collections.emptyList()
				: Collections.unmodifiableList(new ArrayList<>(modFiles));
			this.resourcePacks = resourcePacks == null
				? Collections.emptyList()
				: Collections.unmodifiableList(new ArrayList<>(resourcePacks));
			this.dataPacks = dataPacks == null
				? Collections.emptyList()
				: Collections.unmodifiableList(new ArrayList<>(dataPacks));
		}

		public String key() {
			if (!this.id.isEmpty()) return this.id;
			if (!this.slug.isEmpty()) return this.slug;
			if (!this.filename.isEmpty()) return this.filename;
			return this.name;
		}
	}

	/** Structured active-mod manifest entry used by LAN mod sync and per-world mod profiles. */
	public static final class LanModEntry {
		public final String id;
		public final String name;
		public final String version;
		public final String filename;
		public final String sha1;
		public final String sha512;
		public final String projectId;
		public final String versionId;
		public final String downloadUrl;
		public final String environment;
		public final String serverSide;
		public final long fileSize;
		public final boolean required;
		public final boolean serverOnly;
		public final boolean clientSideOnly;
		public final boolean clientRequired;

		public LanModEntry(
				final String id,
				final String name,
				final String version,
				final String filename,
				final String sha1,
				final String sha512,
				final String projectId,
				final String versionId,
				final String downloadUrl,
				final String environment,
				final String serverSide,
				final long fileSize,
				final boolean required,
				final boolean serverOnly,
				final boolean clientSideOnly,
				final boolean clientRequired) {
			this.id = id == null ? "" : id;
			this.name = name == null ? "" : name;
			this.version = version == null ? "" : version;
			this.filename = filename == null ? "" : filename;
			this.sha1 = sha1 == null ? "" : sha1;
			this.sha512 = sha512 == null ? "" : sha512;
			this.projectId = projectId == null ? "" : projectId;
			this.versionId = versionId == null ? "" : versionId;
			this.downloadUrl = downloadUrl == null ? "" : downloadUrl;
			this.environment = environment == null ? "*" : environment;
			this.serverSide = serverSide == null ? "" : serverSide;
			this.fileSize = Math.max(0L, fileSize);
			this.required = required;
			this.serverOnly = serverOnly;
			this.clientSideOnly = clientSideOnly;
			this.clientRequired = clientRequired;
		}
	}

	/**
	 * Install the hidden mod file input, {@code window.EaglerMods} runtime API, offline JVM-to-JS
	 * translator hooks, optional local auto-builder HTTP bridge, and load stored mods from
	 * IndexedDB-restored {@code /config/mods}. Call once after {@code Minecraft} exists.
	 */
	public static void install() {
		if (installed) {
			return;
		}
		installed = true;
		bootedProfile = readBootedProfile();
		installFileInput((name, data) -> acceptLocal(name, data.copyToJavaArray()), WebMods::beginBatch, WebMods::endBatch);
		installRuntimeBridge(
			SharedConstants.getCurrentVersion().name(),
			WebMods::toast,
			WebMods::chatLocal,
			WebMods::sendChatOrCommand,
			WebMods::actionBar,
			WebMods::reloadResources,
			WebMods::openModsScreen,
			WebMods::syncLiveStateFromJs,
			WebMods::buildModsListJson,
			WebMods::status,
			WebMods::buildProfileJson,
			WebMods::selectProfile,
			WebMods::acceptFromJsText,
			WebMods::setEnabledFromJs,
			WebMods::removeFromJs,
			WebMods::extractPack,
			WebMods::reloadAllMods,
			WebMods::refreshJvmHookFlags);
		installBuilderBridge(
			WebMods::toast,
			WebMods::isSafeAutoReload,
			WebMods::isInWorld,
			WebMods::reloadNow,
			WebMods::flushSaves,
			WebMods::bootedProfile,
			WebMods::selectedProfile);
		installExtendedJsApi(
			WebMods::getGamma,
			WebMods::setGamma,
			WebMods::getFov,
			WebMods::setFov,
			WebMods::setSprinting,
			WebMods::setRotation,
			WebMods::turnPlayer,
			WebMods::setVelocity,
			WebMods::reloadNow,
			WebMods::triggerRebuild);
		installCameraAndScreenApi(
			WebMods::setCameraOverride,
			WebMods::getCameraOverride,
			WebMods::setVirtualScreenOpen,
			WebMods::isVirtualScreenOpen);
		installModScreenHostApi(
			WebMods::openModHostScreen,
			WebMods::closeModHostScreen,
			WebMods::isModHostScreenActive,
			WebMods::measureMcTextWidth,
			WebMods::playUiClickSound);
		installLodApi(
			WebMods::lodSetEnabled,
			WebMods::lodSetAutoEnabled,
			WebMods::lodIsEnabled,
			WebMods::lodSetDistance,
			WebMods::lodGetDistance,
			WebMods::lodSetGenEnabled,
			WebMods::lodIsGenEnabled,
			WebMods::lodGetStatsJson);
		installBatchAndManifestApi(
			WebMods::removeBatchFromJsJson,
			WebMods::applyPendingChangesFromJsJson,
			WebMods::buildModpacksListJson,
			WebMods::exportActiveModManifestJson);
		installOverlayDataApi(
			WebMods::getRegisteredItemIdsCsv,
			WebMods::buildInventoryJson,
			WebMods::buildFoodPropertiesJson,
			WebMods::getRegistryIdsCsv,
			WebMods::getRegistryTagsJson,
			WebMods::getRecipesJson,
			WebMods::buildItemMetaJson,
			WebMods::buildDiagnosticsJson);
		net.minecraft.client.Options.web263RenderDistanceChangedHook = totalRd -> {
			Minecraft mc = Minecraft.getInstance();
			int effectiveRd = (mc != null && mc.options != null)
				? mc.options.getEffectiveRenderDistance()
				: Math.min(totalRd, WebLodEngine.maxRealChunksForVanilla());
			WebLodEngine.syncFromVanillaRenderDistance(totalRd, effectiveRd);
		};
		net.minecraft.client.web.WebWorkerLodBridge.install();
		net.minecraft.client.web.WebWorlds.onWorldLodPurgeHook = WebLodEngine::onSingleplayerWorldDeleted;
		WebModsWorldBridge.install();
		WebMods3DBridge.install();
		WebModsClientApiV2.install();
		loadPersistedState();
		Map<String, byte[]> preloaded = new HashMap<>();
		try {
			scanStorage(preloaded);
			probeStoredModFiles();
			activateEnabledMods(false, preloaded);
		} finally {
			preloaded.clear();
			ModJarInspector.clearUnzipCache();
		}
		refreshJvmHookFlags();
		net.minecraft.client.Camera.webFovModifier = fov -> applyFovModifier((float) fov);
		jsProbeBuilderStatus();
		System.out.println("[webmods] installed (" + mods.size() + " mod(s), "
			+ runningJsFiles.size() + " JS active, " + runningJvmFiles.size() + " Java translated, profile="
			+ (bootedProfile.isEmpty() ? "vanilla" : bootedProfile) + ")");
	}

	/**
	 * Live FOV modifier hook ready to be called from {@code Camera.calculateFov(float)}.
	 * Zero overhead (single static boolean check) when no JVM FOV hook is active.
	 */
	public static float applyFovModifier(final float fov) {
		if (!hasFovHooks) {
			return fov;
		}
		double out = jsDispatchNumericHook("fovModifier", fov);
		if (!Double.isFinite(out) || out <= 0.0) {
			return fov;
		}
		return (float) Math.max(1.0, Math.min(175.0, out));
	}

	/**
	 * Live gamma/brightness modifier hook called from {@code LightmapRenderStateExtractor}.
	 * Zero overhead (single static boolean check) when no JVM gamma hook is active.
	 */
	public static float applyGammaModifier(final float gamma) {
		float base = Float.isNaN(webGammaOverride) ? gamma : webGammaOverride;
		if (!hasGammaHooks) {
			return base;
		}
		double out = jsDispatchNumericHook("gammaModifier", base);
		if (!Double.isFinite(out)) {
			return base;
		}
		return (float) Math.max(0.0, Math.min(32.0, out));
	}

	private static void refreshJvmHookFlags() {
		hasJsTickListeners = jsHasEventListeners("tick");
		hasFrameHooks = jsHasEventListeners("frame");
		hasJsScreenListeners = jsHasEventListeners("screen");
		hasJsWorldJoinListeners = jsHasEventListeners("worldJoin");
		hasJsWorldLeaveListeners = jsHasEventListeners("worldLeave");
		hasJsChunkLoadListeners = jsHasEventListeners("chunkLoad");
		hasJsChunkUnloadListeners = jsHasEventListeners("chunkUnload");
		boolean anyJsListeners = hasJsTickListeners || hasFrameHooks
			|| hasJsScreenListeners || hasJsWorldJoinListeners || hasJsWorldLeaveListeners
			|| hasJsChunkLoadListeners || hasJsChunkUnloadListeners;
		hasActiveJsMods = !runningJsFiles.isEmpty() || anyJsListeners;

		boolean anyRunningJvm = !runningJvmFiles.isEmpty();
		lastJvmHookEpoch = jsJvmHookEpoch();
		boolean realJvmHooks = jsJvmHasRealHooks();
		hasActiveJvmMods = anyRunningJvm || realJvmHooks;
		hasJvmHooks = hasActiveJvmMods && realJvmHooks;
		int maskLo = hasJvmHooks ? jsJvmHookBitmaskLo() : 0;
		int maskHi = hasActiveJvmMods ? jsJvmHookBitmaskHi() : 0;
		int maskExt = hasActiveJvmMods ? jsJvmHookBitmaskExt() : 0;

		hasFovHooks = (maskLo & (1 << 0)) != 0;
		hasGammaHooks = (maskLo & (1 << 1)) != 0;
		hasDebugHudHooks = (maskLo & (1 << 2)) != 0;
		hasHudHooks = ((maskLo & (1 << 3)) != 0) || hasDebugHudHooks;
		hasJvmTickStartHooks = (maskLo & (1 << 4)) != 0;
		hasJvmPlayerTickHooks = (maskLo & (1 << 5)) != 0;
		hasJvmTickEndHooks = (maskLo & (1 << 6)) != 0;
		hasJvmScreenHooks = (maskLo & (1 << 7)) != 0;
		hasJvmScreenChangeHooks = (maskLo & (1 << 8)) != 0;
		hasJvmContainerOpenHooks = (maskLo & (1 << 9)) != 0;
		hasJvmContainerCloseHooks = (maskLo & (1 << 10)) != 0;
		hasJvmContainerRenderHooks = (maskLo & (1 << 11)) != 0;
		hasJvmWorldJoinHooks = (maskLo & (1 << 12)) != 0;
		hasJvmWorldLeaveHooks = (maskLo & (1 << 13)) != 0;
		hasJvmServerStartHooks = (maskLo & (1 << 14)) != 0;
		hasJvmRecipesUpdatedHooks = (maskLo & (1 << 15)) != 0;
		hasJvmTagsUpdatedHooks = (maskLo & (1 << 16)) != 0;
		hasJvmDimChangeHooks = (maskLo & (1 << 17)) != 0;
		hasJvmHurtHooks = (maskLo & (1 << 18)) != 0;
		hasJvmDeathHooks = (maskLo & (1 << 19)) != 0;
		hasJvmRespawnHooks = (maskLo & (1 << 20)) != 0;
		hasJvmMountHooks = (maskLo & (1 << 21)) != 0;
		hasJvmDismountHooks = (maskLo & (1 << 22)) != 0;
		hasJvmChatSendHooks = (maskLo & (1 << 23)) != 0;
		hasJvmChatReceiveHooks = (maskLo & (1 << 24)) != 0;
		hasJvmMouseHooks = (maskLo & (1 << 25)) != 0;
		hasJvmLeftClickHooks = (maskLo & (1 << 26)) != 0;
		hasJvmRightClickHooks = (maskLo & (1 << 27)) != 0;
		hasJvmScrollHooks = (maskLo & (1 << 28)) != 0;
		hasJvmMouseTurnHooks = (maskLo & (1 << 29)) != 0;
		hasJvmTooltipHooks = (maskLo & (1 << 30)) != 0;
		hasJvmOptionsSaveHooks = (maskLo & (1 << 31)) != 0;

		hasJvmFogSetupHooks = (maskHi & (1 << 0)) != 0;
		hasJvmEntityLoadHooks = (maskHi & ((1 << 1) | (1 << 2))) != 0;
		hasJvmEntityUnloadHooks = (maskHi & (1 << 3)) != 0;
		hasJvmSoundPlayHooks = (maskHi & (1 << 4)) != 0;
		hasJvmKeyHooks = (maskHi & (1 << 5)) != 0;
		hasJvmOptionsLoadHooks = (maskHi & (1 << 6)) != 0;
		hasJvmFrameStartHooks = (maskHi & (1 << 7)) != 0;
		hasJvmFrameEndHooks = (maskHi & (1 << 8)) != 0;
		hasJvmWorldRenderStartHooks = (maskHi & (1 << 9)) != 0;
		hasJvmWorldRenderEndHooks = (maskHi & (1 << 10)) != 0;
		hasJvmLevelExtractHooks = (maskHi & (1 << 11)) != 0;
		hasJvmCameraUpdateHooks = (maskHi & (1 << 12)) != 0;
		hasJvmMouseGrabHooks = (maskHi & (1 << 13)) != 0;
		hasJvmMouseReleaseHooks = (maskHi & (1 << 14)) != 0;
		hasJvmGameEventHooks = (maskHi & (1 << 15)) != 0;
		hasJvmChunkLoadHooks = (maskHi & (1 << 16)) != 0;
		hasJvmChunkUnloadHooks = ((maskHi & (1 << 26)) != 0) || hasJvmChunkLoadHooks;
		hasJvmBlockUseHooks = (maskHi & (1 << 17)) != 0;
		hasJvmBlockBreakHooks = (maskHi & (1 << 18)) != 0;
		hasJvmEntityInteractHooks = (maskHi & (1 << 19)) != 0;
		hasJvmItemUseHooks = (maskHi & (1 << 20)) != 0;
		hasJvmResourceReloadHooks = (maskHi & (1 << 21)) != 0;
		hasJvmCommandSendHooks = (maskHi & (1 << 22)) != 0;
		hasJvmMouseMovementHooks = (maskHi & (1 << 23)) != 0;
		hasJvmMouseTurnPlayerHooks = (maskHi & (1 << 24)) != 0;
		hasJvmCameraAlignHooks = (maskHi & (1 << 25)) != 0;
		hasRegisteredKeyMappings = (maskHi & (1 << 27)) != 0;
		hasJvmWorldTickStartHooks = (maskHi & (1 << 28)) != 0;
		hasJvmWorldTickEndHooks = (maskHi & (1 << 29)) != 0;
		hasJvmCustomPayloadS2CHooks = (maskHi & (1 << 30)) != 0;
		hasJvmDestroyBlockHooks = (maskHi & (1 << 31)) != 0;

		hasJvmEntityAttackHooks = (maskExt & (1 << 0)) != 0;
		hasJvmContainerInputHooks = (maskExt & (1 << 1)) != 0;
		hasJvmBlockPlaceHooks = (maskExt & (1 << 2)) != 0;
		hasJvmBlockBreakSpeedHooks = (maskExt & (1 << 3)) != 0;
		hasJvmChatLineHooks = (maskExt & (1 << 4)) != 0;
		hasJvmParticleAddHooks = (maskExt & (1 << 5)) != 0;
		hasJvmItemCraftHooks = (maskExt & (1 << 8)) != 0;
		hasJvmItemSmeltHooks = (maskExt & (1 << 9)) != 0;
		hasJvmScreenEffectHooks = (maskExt & (1 << 17)) != 0;

		hasTickHooks = hasJvmTickStartHooks || hasJvmWorldTickStartHooks
			|| hasJvmPlayerTickHooks || hasJvmWorldTickEndHooks || hasJvmTickEndHooks;
		boolean driveMouseBtn = hasJvmMouseHooks || hasJvmLeftClickHooks || hasJvmRightClickHooks;
		boolean driveScreen = hasJsScreenListeners || hasJvmScreenChangeHooks || hasJvmScreenHooks
			|| hasJvmContainerOpenHooks || hasJvmContainerCloseHooks;

		syncClientTickHook();
		net.minecraft.client.KeyboardHandler.webKeyHook = (hasJvmKeyHooks || hasRegisteredKeyMappings || virtualScreenOpen) ? WebMods::onKeyPress : null;
		net.minecraft.client.MouseHandler.webMouseButtonHook = (driveMouseBtn || virtualScreenOpen) ? WebMods::onMouseButton : null;
		net.minecraft.client.MouseHandler.webMouseScrollHook = (hasJvmScrollHooks || virtualScreenOpen) ? WebMods::onMouseScroll : null;
		net.minecraft.client.MouseHandler.webTurnSensitivityHook = hasJvmMouseTurnHooks ? WebMods::applyMouseTurnSensitivity : null;
		net.minecraft.client.MouseHandler.webMouseMovementHook = hasJvmMouseMovementHooks ? WebMods::onMouseMovement : null;
		net.minecraft.client.MouseHandler.webTurnPlayerHook = hasJvmMouseTurnPlayerHooks ? WebMods::onMouseTurnPlayer : null;
		net.minecraft.client.MouseHandler.webMouseGrabHook = hasJvmMouseGrabHooks ? WebMods::onMouseGrab : null;
		net.minecraft.client.MouseHandler.webMouseReleaseHook = hasJvmMouseReleaseHooks ? WebMods::onMouseRelease : null;
		net.minecraft.client.Options.webOptionsSaveHook = hasJvmOptionsSaveHooks ? WebMods::onOptionsSave : null;
		net.minecraft.client.Options.webOptionsLoadHook = hasJvmOptionsLoadHooks ? WebMods::onOptionsLoad : null;
		net.minecraft.client.gui.Gui.webScreenChangeHook = driveScreen ? WebMods::onScreenChanged : null;
		net.minecraft.client.Camera.webCameraUpdateHook = hasJvmCameraUpdateHooks ? WebMods::onCameraUpdate : null;
		net.minecraft.client.Camera.webCameraAlignHook = hasJvmCameraAlignHooks ? WebMods::onCameraAlign : null;
		net.minecraft.client.renderer.GameRenderer.webFrameStartHook = hasJvmFrameStartHooks ? WebMods::onFrameStart : null;
		net.minecraft.client.renderer.GameRenderer.webFrameEndHook = hasJvmFrameEndHooks ? WebMods::onFrameEnd : null;
		net.minecraft.client.renderer.GameRenderer.webWorldRenderStartHook = hasJvmWorldRenderStartHooks ? WebMods::onWorldRenderStart : null;
		net.minecraft.client.renderer.GameRenderer.webWorldRenderEndHook = hasJvmWorldRenderEndHooks ? WebMods::onWorldRenderEnd : null;
		net.minecraft.client.renderer.extract.LevelExtractor.webLevelExtractHook = hasJvmLevelExtractHooks ? WebMods::onLevelExtract : null;
		ClientPacketListener.webChatSendHook = hasJvmChatSendHooks ? WebMods::onChatSend : null;
		ClientPacketListener.webCommandSendHook = hasJvmCommandSendHooks ? WebMods::onCommandSend : null;
		ClientPacketListener.webChatReceiveHook = null;
		ClientPacketListener.webChatReceiveExHook = hasJvmChatReceiveHooks ? WebMods::onChatReceiveEx : null;
		ClientPacketListener.webCustomPayloadHook = hasJvmCustomPayloadS2CHooks ? WebMods::onCustomPayloadS2C : null;
		ClientPacketListener.webCommandsSyncHook = hasActiveJvmMods
			? (cpl -> WebModsClientApiV2.syncClientCommandsIfNeeded(cpl, true)) : null;
		net.minecraft.network.protocol.common.custom.DiscardedPayload.webRetainRawBytes = hasJvmCustomPayloadS2CHooks;
		net.minecraft.server.packs.resources.ReloadableResourceManager.webResourceReloadHook =
			hasJvmResourceReloadHooks ? WebMods::onResourceReload : null;
		ClientPacketListener.webGameEventHook = hasJvmGameEventHooks ? WebMods::onGameEvent : null;
		syncLodAutoEnable();
		boolean lodEnabled = WebLodEngine.isEnabled();
		ClientPacketListener.webChunkLoadHook = (hasJvmChunkLoadHooks || hasJsChunkLoadListeners || lodEnabled) ? WebMods::onChunkLoad : null;
		ClientPacketListener.webChunkUnloadHook = (hasJvmChunkUnloadHooks || hasJsChunkUnloadListeners || lodEnabled) ? WebMods::onChunkUnload : null;
		ClientPacketListener.webChunkPreDropHook = lodEnabled ? WebMods::onChunkUnloadBeforeDrop : null;
		net.minecraft.client.multiplayer.MultiPlayerGameMode.webBlockUseHook = null;
		net.minecraft.client.multiplayer.MultiPlayerGameMode.webBlockBreakHook = null;
		net.minecraft.client.multiplayer.MultiPlayerGameMode.webEntityInteractHook = null;
		net.minecraft.client.multiplayer.MultiPlayerGameMode.webBlockUseExHook = hasJvmBlockUseHooks ? WebMods::onBlockUseEx : null;
		net.minecraft.client.multiplayer.MultiPlayerGameMode.webBlockBreakExHook = hasJvmBlockBreakHooks ? WebMods::onBlockBreakEx : null;
		net.minecraft.client.multiplayer.MultiPlayerGameMode.webBlockDestroyHook = hasJvmDestroyBlockHooks ? WebMods::onBlockDestroyEx : null;
		net.minecraft.client.multiplayer.MultiPlayerGameMode.webEntityAttackHook = hasJvmEntityAttackHooks ? WebMods::onEntityAttack : null;
		net.minecraft.client.multiplayer.MultiPlayerGameMode.webEntityInteractExHook = hasJvmEntityInteractHooks ? WebMods::onEntityInteractEx : null;
		net.minecraft.client.multiplayer.MultiPlayerGameMode.webContainerInputHook = hasJvmContainerInputHooks ? WebMods::onContainerInput : null;
		net.minecraft.client.multiplayer.MultiPlayerGameMode.webItemUseHook = hasJvmItemUseHooks ? WebMods::onItemUse : null;
		net.minecraft.world.item.BlockItem.webBlockPlaceHook = hasJvmBlockPlaceHooks ? WebMods::onClientBlockPlace : null;
		net.minecraft.world.entity.player.Player.webBreakSpeedHook = hasJvmBlockBreakSpeedHooks ? WebMods::onBlockBreakSpeed : null;
		net.minecraft.client.gui.components.ChatComponent.webChatLineHook = hasJvmChatLineHooks ? WebMods::onChatLineRender : null;
		net.minecraft.client.particle.ParticleEngine.webParticleAddHook = hasJvmParticleAddHooks ? WebMods::onParticleAdd : null;
		net.minecraft.world.inventory.ResultSlot.webItemCraftHook = hasJvmItemCraftHooks ? WebMods::onClientItemCraft : null;
		net.minecraft.world.inventory.FurnaceResultSlot.webItemSmeltHook = hasJvmItemSmeltHooks ? WebMods::onClientItemSmelt : null;
		net.minecraft.client.renderer.ScreenEffectRenderer.webScreenEffectHook = hasJvmScreenEffectHooks ? WebMods::onScreenEffectRender : null;
		syncBlockChangeHook();
		net.minecraft.client.gui.GuiGraphicsExtractor.webTooltipHook = hasJvmTooltipHooks ? WebMods::onTooltipRender : null;
		FogRenderer.webFogHook = (hasJvmFogSetupHooks || lodEnabled) ? WebMods::onFogSetup : null;
		ClientLevel.webEntityLoadHook = hasJvmEntityLoadHooks ? WebMods::onEntityLoad : null;
		ClientLevel.webEntityUnloadHook = hasJvmEntityUnloadHooks ? WebMods::onEntityUnload : null;
		SoundManager.webSoundPlayHook = hasJvmSoundPlayHooks ? WebMods::onSoundPlay : null;
		hasNativeHudOverlays = hasActiveJvmMods && jsHasNativeHudOverlays();
		hasNativeScreenOverlays = hasActiveJvmMods && jsHasNativeScreenOverlays();
		net.minecraft.client.gui.Gui.webModHudOverlayActive = hasNativeHudOverlays;
		net.minecraft.client.gui.Gui.webModHudOverlayHook = hasNativeHudOverlays ? WebMods::onModHudOverlay : null;
		if (!hasNativeHudOverlays) {
			net.minecraft.client.gui.Hud.web263SuppressVanillaCrosshair = false;
		}
		net.minecraft.client.gui.Gui.webModScreenOverlayHook = hasNativeScreenOverlays ? WebMods::onModScreenOverlay : null;
		net.minecraft.client.MouseHandler.webModOverlayMouseButtonHook = hasNativeScreenOverlays ? WebMods::onModOverlayMouseButton : null;
		net.minecraft.client.MouseHandler.webModOverlayMouseScrollHook = hasNativeScreenOverlays ? WebMods::onModOverlayMouseScroll : null;
		net.minecraft.client.MouseHandler.webModOverlayMouseMoveHook = hasNativeScreenOverlays ? WebMods::onModOverlayMouseMove : null;
		net.minecraft.client.KeyboardHandler.webModOverlayKeyHook = hasNativeScreenOverlays ? WebMods::onModOverlayKey : null;
		net.minecraft.client.KeyboardHandler.webModOverlayCharHook = hasNativeScreenOverlays ? WebMods::onModOverlayChar : null;
		jsSetDrivesMouse(driveMouseBtn || hasJvmScrollHooks || virtualScreenOpen);
		jsSetDrivesKey(hasJvmKeyHooks || hasRegisteredKeyMappings || virtualScreenOpen);
		boolean anyActiveMods = hasActiveJsMods || hasActiveJvmMods || virtualScreenOpen;
		boolean need3D = anyActiveMods && (hasJvmWorldRenderEndHooks || WebMods3DBridge.isActive());
		net.minecraft.client.renderer.LevelRenderer.web3DCaptureHook = need3D ? WebMods3DBridge::captureCamera : null;
		net.minecraft.client.renderer.LevelRenderer.web3DRenderHook = need3D ? WebMods3DBridge::onPostOitRender : null;
		jsSetLiveStateAutoSync(anyActiveMods);
		if (!anyActiveMods) {
			liveStateStringsInit = false;
			lastSyncTickCounter = -1L;
			lastPlayer = null;
			lastScreen = null;
			lastDispatchedScreen = null;
			lastDispatchedScreenInit = false;
			lastDimension = null;
			lastMainItem = null;
			lastOffItem = null;
			lastGameType = null;
			lastUser = null;
			webGammaOverride = Float.NaN;
			resetExhaustionTracker();
			net.minecraft.client.gui.Hud.web263SuppressVanillaCrosshair = false;
			clearCameraOverrideInternal();
			clearVirtualScreenInternal();
			WebModsClientApiV2.onModsUnloaded();
			WebMods3DBridge.resetAll();
		}
	}

	static void enable3DHooksLazily() {
		if (!installed) {
			return;
		}
		if (hasActiveJsMods || hasActiveJvmMods || virtualScreenOpen) {
			net.minecraft.client.renderer.LevelRenderer.web3DCaptureHook = WebMods3DBridge::captureCamera;
			net.minecraft.client.renderer.LevelRenderer.web3DRenderHook = WebMods3DBridge::onPostOitRender;
		}
	}

	/**
	 * Per-frame hook (call once per frame from {@code WebMain.pumpFrame()}).
	 *
	 * <p>Zero WASM&lt;-&gt;JS overhead in vanilla when no JS or JVM mods are active (only polls
	 * {@code jsBuilderRev()} every 15 frames while {@link ModsScreen} is closed). When active,
	 * pushes live state once per frame via flat WASM primitives (zero JSON/object allocations),
	 * tracks screen/world transitions, fires JS {@code frame} listeners, renders JVM HUD overlays
	 * only when {@code hasHudHooks} is true, and pulses 20 Hz ticks only when tick hooks exist.
	 */
	public static void onFrame() {
		if (!installed) {
			return;
		}
		frameCounter++;
		if (!engineStartDone) {
			engineStart(Minecraft.getInstance());
		}

		if (builderActive || onChanged != null) {
			int rev = jsBuilderRev();
			if (rev != lastBuilderRev) {
				lastBuilderRev = rev;
				builderActive = jsIsBuilding() || jsIsBuildReadyForReload();
				notifyChanged();
			}
		}

		if (hasActiveJvmMods && (frameCounter % 15L == 0L)) {
			int epoch = jsJvmHookEpoch();
			if (epoch != lastJvmHookEpoch) {
				refreshJvmHookFlags();
			}
		}

		boolean hasActiveMods = hasActiveJsMods || hasActiveJvmMods || virtualScreenOpen;
		boolean lodEnabled = WebLodEngine.isEnabled();
		if (!hasActiveMods && !lodEnabled) {
			return;
		}

		Minecraft mc = Minecraft.getInstance();
		if (mc == null) {
			return;
		}

		if (!hasActiveMods) {
			boolean inWorldLod = mc.level != null;
			if (inWorldLod != lastInWorld) {
				lastInWorld = inWorldLod;
				if (inWorldLod) {
					Object dimRef = mc.level.dimension();
					lastLodDimObj = dimRef;
					lastTrackedDim = mc.level.dimension().identifier().toString();
					WebLodEngine.onWorldJoin(mc.level);
				} else {
					lastLodDimObj = null;
					lastTrackedDim = "";
					WebModsWorldBridge.onWorldLeave();
					WebLodEngine.onWorldLeave();
				}
			} else if (inWorldLod) {
				Object curDimObj = mc.level.dimension();
				if (curDimObj != lastLodDimObj) {
					lastLodDimObj = curDimObj;
					String curDim = mc.level.dimension().identifier().toString();
					if (!curDim.equals(lastTrackedDim)) {
						lastTrackedDim = curDim;
						WebLodEngine.onWorldJoin(mc.level);
					}
				}
			}
			return;
		}

		// Push fresh live state every frame via a single flat primitive crossing before HUD/transition checks
		syncLiveState(mc);

		// 1. Screen change & container screen detection (deduplicated with synchronous Gui.setScreen hook)
		dispatchScreenChangeIfNeeded(lastScreen, cachedScreenName, cachedScreenTitle);
		boolean isContainerScreen = lastScreen instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
		String screenName = cachedScreenName;

		// 2. World join / leave, recipe & tag sync, dimension & player health/death/respawn detection
		boolean inWorld = mc.level != null;
		if (inWorld != lastInWorld) {
			lastInWorld = inWorld;
			lastLevelGameTime = Long.MIN_VALUE;
			lastTrackedHealth = -1.0F;
			lastTrackedDead = false;
			lastTrackedPassenger = false;
			if (inWorld) {
				invalidateWorldRegistryCaches();
				lastLodDimObj = mc.level.dimension();
				lastTrackedDim = cachedDimension;
				if (lodEnabled) {
					WebLodEngine.onWorldJoin(mc.level);
				}
				if (hasJsWorldJoinListeners) {
					jsEmitWorldJoin(cachedDimension);
				}
				if (hasActiveJvmMods) {
					drainClientDynamicRegistryAndRefreshAttrPacks();
					WebModsClientApiV2.syncClientCommandsIfNeeded(mc.getConnection(), true);
				}
				boolean dispatchedWorld = false;
				if (hasJvmServerStartHooks && (mc.hasSingleplayerServer() || WebWorkerLifecycle.active())) {
					jsDispatchJvmSimpleHook("serverStart", cachedDimension);
					dispatchedWorld = true;
				}
				if (hasActiveJvmMods || hasJvmWorldJoinHooks) {
					jsDispatchJvmWorldJoin(cachedDimension);
					dispatchedWorld = true;
				}
				if (hasJvmTagsUpdatedHooks) {
					jsDispatchJvmSimpleHook("tagsUpdated", cachedDimension);
					dispatchedWorld = true;
				}
				if (hasJvmRecipesUpdatedHooks) {
					jsDispatchJvmSimpleHook("recipesUpdated", cachedDimension);
					dispatchedWorld = true;
				}
				if (dispatchedWorld) {
					drainClientDynamicRegistryAndRefreshAttrPacks();
					refreshJvmHookFlags();
				}
			} else {
				lastLodDimObj = null;
				lastTrackedDim = "";
				invalidateWorldRegistryCaches();
				resetExhaustionTracker();
				net.minecraft.client.gui.Hud.web263SuppressVanillaCrosshair = false;
				clearCameraOverrideInternal();
				closeModHostScreen();
				clearVirtualScreenInternal();
				WebModsClientApiV2.onWorldLeave();
				WebMods3DBridge.onWorldLeave();
				WebModsWorldBridge.onWorldLeave();
				WebLodEngine.onWorldLeave();
				if (hasJsWorldLeaveListeners) {
					jsEmitWorldLeave();
				}
				if (hasActiveJvmMods || hasJvmWorldLeaveHooks) {
					jsDispatchJvmWorldLeave();
					refreshJvmHookFlags();
				} else if (hasJvmHooks) {
					jsResetJvmWorldSingletons();
				}
			}
		} else if (inWorld) {
			if (hasActiveJvmMods && mc.getConnection() != null) {
				WebModsClientApiV2.syncClientCommandsIfNeeded(mc.getConnection(), false);
			}
			if (!cachedDimension.isEmpty() && !cachedDimension.equals(lastTrackedDim)) {
				lastTrackedDim = cachedDimension;
				if (lodEnabled) {
					WebLodEngine.onWorldJoin(mc.level);
				}
				if (hasActiveJvmMods || hasJvmDimChangeHooks) {
					jsDispatchJvmSimpleHook("playerChangeDimension", cachedDimension);
				}
				if (hasJvmRespawnHooks) {
					jsDispatchJvmSimpleHook("playerRespawn", cachedDimension);
				}
			}
			LocalPlayer lp = mc.player;
			if (lp != null && (hasJvmHurtHooks || hasJvmDeathHooks || hasJvmRespawnHooks)) {
				float hp = lp.getHealth();
				if (lastTrackedHealth >= 0.0F) {
					if (hp < lastTrackedHealth && hasJvmHurtHooks) {
						jsDispatchJvmSimpleHook("entityHurt", cachedDimension);
					}
					if (!lastTrackedDead && hp <= 0.0F) {
						lastTrackedDead = true;
						if (hasJvmDeathHooks) {
							jsDispatchJvmSimpleHook("entityDeath", cachedDimension);
						}
					} else if (lastTrackedDead && hp > 0.0F) {
						lastTrackedDead = false;
						if (hasJvmRespawnHooks) {
							jsDispatchJvmSimpleHook("playerRespawn", cachedDimension);
						}
					}
				}
				lastTrackedHealth = hp;
			}
			if (lp != null && (hasJvmMountHooks || hasJvmDismountHooks)) {
				boolean riding = lp.isPassenger();
				if (riding != lastTrackedPassenger) {
					lastTrackedPassenger = riding;
					if (riding && hasJvmMountHooks) {
						jsDispatchJvmSimpleHook("entityMount", cachedDimension);
					} else if (!riding && hasJvmDismountHooks) {
						jsDispatchJvmSimpleHook("entityDismount", cachedDimension);
					}
				}
			}
		}

		// 3. Per-frame JS callbacks (only when JS frame listeners are registered)
		if (hasFrameHooks) {
			long nowNanos = System.nanoTime();
			double dtMs = lastFrameNanos == 0L ? 16.67 : (nowNanos - lastFrameNanos) / 1_000_000.0;
			lastFrameNanos = nowNanos;
			jsEmitFrame((double) frameCounter, (double) System.currentTimeMillis(), dtMs, mc.getFps(), screenName, inWorld);
		}

		// 4. Legacy Canvas 2D fallback when native GuiGraphicsExtractor hooks are not handling all HUD/container layers
		boolean hostScreenActive = isModHostScreenActive();
		boolean legacyHudNeeded = !hostScreenActive && (
			virtualScreenOpen
			|| (hasHudHooks && (!hasNativeHudOverlays || jsHasLegacyHudOverlays()))
			|| (isContainerScreen && hasJvmContainerRenderHooks && !hasNativeScreenOverlays));
		if (legacyHudNeeded) {
			Window win = mc.getWindow();
			int guiWidth = win != null ? win.getGuiScaledWidth() : 0;
			int guiHeight = win != null ? win.getGuiScaledHeight() : 0;
			int guiScale = win != null ? win.getGuiScale() : 1;
			float partialTick = 1.0F;
			if (mc.getDeltaTracker() != null) {
				float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);
				if (Float.isFinite(pt)) {
					partialTick = pt;
				}
			}
			jsEmitJvmHudRender(guiWidth, guiHeight, guiScale, partialTick, lastScreen != null, inWorld, mc.isPaused(), isContainerScreen);
			legacyHudCanvasDirty = true;
		} else if (legacyHudCanvasDirty && !jsModHudHasCustomOverlay()) {
			clearHudOverlayFromHost();
			legacyHudCanvasDirty = false;
		}

		// 5. Fallback 20 Hz tick dispatch when WebMods.onClientTick() is not hooked directly
		if (!explicitTickHookSeen && (hasJsTickListeners || hasTickHooks || virtualScreenOpen)) {
			boolean shouldTick = false;
			long nowNanos = 0L;
			if (mc.level != null) {
				long gt = mc.level.getGameTime();
				if (gt != lastLevelGameTime) {
					lastLevelGameTime = gt;
					shouldTick = true;
				}
			} else {
				nowNanos = System.nanoTime();
				if (lastTickPulseNanos == 0L || nowNanos - lastTickPulseNanos >= TICK_INTERVAL_NANOS) {
					shouldTick = true;
				}
			}
			if (shouldTick) {
				if (nowNanos != 0L) {
					lastTickPulseNanos = nowNanos;
				}
				tickCounter++;
				WebModsClientApiV2.applyInputOverrideTick(mc);
				if (hasJsTickListeners) {
					jsEmitTick((double) tickCounter);
				}
				if (hasTickHooks || virtualScreenOpen) {
					jsEmitJvmTick((double) tickCounter, mc.player != null, inWorld,
						hasJvmTickStartHooks, hasJvmWorldTickStartHooks, hasJvmPlayerTickHooks,
						hasJvmWorldTickEndHooks, hasJvmTickEndHooks);
				}
			}
		}
	}

	private static void onScreenChanged(final Screen screen) {
		if (!installed) {
			return;
		}
		if (screen != null && !(screen instanceof ModsScreen.ModConfigHostScreen)) {
			WebModsClientApiV2.clearInputOverride();
		}
		if (screen != null && virtualScreenOpen && !(screen instanceof ModsScreen.ModConfigHostScreen)) {
			clearVirtualScreenInternal();
		}
		if (screen == null || screen != lastScreen) {
			jsClearModOverlayScreen();
		}
		String screenName = screen == null ? "" : screen.getClass().getSimpleName();
		String screenTitle = screen == null ? "" : screen.getTitle().getString();
		lastScreen = screen;
		cachedScreenName = screenName;
		cachedScreenTitle = screenTitle;
		jsPushLiveStrings(null, screenName, screenTitle, null, null, null, null, null, null, null);
		dispatchScreenChangeIfNeeded(screen, screenName, screenTitle);
	}

	private static void dispatchScreenChangeIfNeeded(final Screen screen, final String screenName, final String screenTitle) {
		if (lastDispatchedScreenInit && screen == lastDispatchedScreen) {
			return;
		}
		lastDispatchedScreen = screen;
		lastDispatchedScreenInit = true;
		String prev = lastScreenName;
		boolean wasContainer = lastScreenContainer;
		boolean isContainerScreen = screen instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
		lastScreenName = screenName;
		lastScreenContainer = isContainerScreen;
		if (hasJsScreenListeners) {
			jsEmitScreenChange(screenName, prev, screenTitle);
		}
		boolean dispatchedScreen = false;
		if (hasJvmScreenChangeHooks) {
			jsDispatchJvmSimpleScreenHook("screenChange", screenName, prev, screenTitle);
			dispatchedScreen = true;
		}
		if (hasJvmScreenHooks) {
			jsDispatchJvmScreenInit(screenName, prev, screenTitle);
			dispatchedScreen = true;
		}
		if (wasContainer && !isContainerScreen && hasJvmContainerCloseHooks) {
			jsDispatchJvmSimpleHook("containerClose", prev);
			dispatchedScreen = true;
		}
		if (isContainerScreen && !wasContainer && hasJvmContainerOpenHooks) {
			jsDispatchJvmSimpleScreenHook("containerOpen", screenName, prev, screenTitle);
			dispatchedScreen = true;
		}
		if (dispatchedScreen) {
			refreshJvmHookFlags();
		}
	}

	/** Optional direct 20 Hz client tick hook (e.g. from {@code Minecraft.tick()}). */
	public static void onClientTick() {
		if (!installed) {
			return;
		}
		explicitTickHookSeen = true;
		tickCounter++;
		Minecraft mc = Minecraft.getInstance();
		if (deferredResourcePackReloadNeeded && mc != null && mc.isGameLoadFinished()
				&& mc.getModelManager() != null && !mc.getModelManager().web263Waiting()
				&& (mc.gui == null || mc.gui.overlay() == null)) {
			deferredResourcePackReloadNeeded = false;
			syncClientTickHook();
			ModsScreen.invalidateNativeSpriteCache();
			mc.reloadResourcePacks();
		}
		WebModsClientApiV2.applyInputOverrideTick(mc);
		if (!hasJsTickListeners && !hasTickHooks && !virtualScreenOpen) {
			return;
		}
		if (mc != null && lastSyncTickCounter != tickCounter) {
			syncLiveState(mc);
		}
		if (hasJsTickListeners) {
			jsEmitTick((double) tickCounter);
		}
		if (hasTickHooks || virtualScreenOpen) {
			jsEmitJvmTick((double) tickCounter, mc != null && mc.player != null, mc != null && mc.level != null,
				hasJvmTickStartHooks, hasJvmWorldTickStartHooks, hasJvmPlayerTickHooks,
				hasJvmWorldTickEndHooks, hasJvmTickEndHooks);
		}
	}

	private static String onChatSend(final String message) {
		if (!installed || !hasJvmChatSendHooks || inModSendChat) {
			return message;
		}
		return jsDispatchBridgeChatSendEx(message != null ? message : "");
	}

	private static String onCommandSend(final String command) {
		if (!installed || !hasJvmCommandSendHooks || inModSendChat) {
			return command;
		}
		return jsDispatchBridgeCommandSendEx(command != null ? command : "");
	}

	private static boolean onChatReceive(final Component content) {
		if (!installed || !hasJvmChatReceiveHooks) {
			return false;
		}
		return jsDispatchBridgeChatReceive(content != null ? content.getString() : "");
	}

	private static boolean onKeyPress(final int key, final int scancode, final int action, final int modifiers) {
		if (!installed || isModHostScreenActive()) {
			return false;
		}
		Minecraft mc = Minecraft.getInstance();
		Screen curScreen = (mc != null && mc.gui != null) ? mc.gui.screen() : null;
		if (curScreen != null && virtualScreenOpen && !(curScreen instanceof ModsScreen.ModConfigHostScreen)) {
			clearVirtualScreenInternal();
		}
		boolean handled = (hasJvmKeyHooks || hasRegisteredKeyMappings) && jsDispatchBridgeKey(key, scancode, action, modifiers);
		if (!virtualScreenOpen && (key == 60 || key == 292 || scancode == 1073741884)) {
			return false;
		}
		return handled || virtualScreenOpen;
	}

	private static boolean onMouseButton(final int sdlButton, final int action, final int modifiers) {
		if (!installed || isModHostScreenActive()) {
			return false;
		}
		Minecraft mc = Minecraft.getInstance();
		Screen curScreen = (mc != null && mc.gui != null) ? mc.gui.screen() : null;
		if (curScreen != null && virtualScreenOpen && !(curScreen instanceof ModsScreen.ModConfigHostScreen)) {
			clearVirtualScreenInternal();
		}
		boolean handled = false;
		if (hasJvmMouseHooks || hasJvmLeftClickHooks || hasJvmRightClickHooks) {
			int glfwBtn = sdlButton == 1 ? 0
				: (sdlButton == 3 ? 1
					: (sdlButton == 2 ? 2
						: (sdlButton == 4 ? 3
							: (sdlButton == 5 ? 4 : sdlButton))));
			handled = jsDispatchBridgeMouseButton(glfwBtn, action, modifiers);
		}
		if (curScreen instanceof net.minecraft.client.gui.screens.PauseScreen) {
			return false;
		}
		return handled || virtualScreenOpen;
	}

	private static boolean onMouseScroll(final double dx, final double dy) {
		if (!installed || isModHostScreenActive()) {
			return false;
		}
		boolean handled = hasJvmScrollHooks && jsDispatchBridgeMouseScroll(dx, dy);
		return handled || virtualScreenOpen;
	}

	private static double applyMouseTurnSensitivity(final double sensMod) {
		if (!installed || !hasJvmMouseTurnHooks) {
			return sensMod;
		}
		double out = jsDispatchBridgeMouseTurn(sensMod);
		return Double.isFinite(out) ? out : sensMod;
	}

	private static void onMouseMovement(final double timeDelta) {
		if (!installed || !hasJvmMouseMovementHooks) {
			return;
		}
		double dt = (Double.isFinite(timeDelta) && timeDelta > 0.0 && timeDelta <= 0.5) ? timeDelta : 0.016;
		jsDispatchBridgeMouseMovement(dt);
	}

	private static boolean onMouseTurnPlayer(final double dx, final double dy, final double timeDelta) {
		if (!installed || !hasJvmMouseTurnPlayerHooks) {
			return false;
		}
		double dt = (Double.isFinite(timeDelta) && timeDelta > 0.0 && timeDelta <= 0.5) ? timeDelta : 0.016;
		return jsDispatchBridgeMouseTurnPlayer(dx, dy, dt);
	}

	private static void onMouseGrab() {
		if (installed && hasJvmMouseGrabHooks) {
			jsDispatchBridgeSimpleEvent("mouseGrab");
		}
	}

	private static void onMouseRelease() {
		if (installed && hasJvmMouseReleaseHooks) {
			jsDispatchBridgeSimpleEvent("mouseRelease");
		}
	}

	private static void onOptionsSave() {
		if (installed && hasJvmOptionsSaveHooks) {
			jsDispatchJvmSimpleHook("optionsSave", "");
		}
	}

	private static void onOptionsLoad() {
		if (installed && hasJvmOptionsLoadHooks) {
			jsDispatchJvmSimpleHook("optionsLoad", "");
		}
	}

	private static void onFrameStart() {
		if (installed && hasJvmFrameStartHooks) {
			jsDispatchBridgeSimpleEvent("frameStart");
		}
	}

	private static void onFrameEnd() {
		if (installed && hasJvmFrameEndHooks) {
			jsDispatchBridgeSimpleEvent("frameEnd");
		}
	}

	private static void onWorldRenderStart() {
		worldRenderEndDispatchedThisFrame = false;
		if (installed && hasJvmWorldRenderStartHooks) {
			jsDispatchBridgeSimpleEvent("worldRenderStart");
		}
	}

	static boolean hasWorldRenderEndHooks() {
		return installed && hasJvmWorldRenderEndHooks;
	}

	static void dispatchWorldRenderEndInsidePass() {
		if (installed && hasJvmWorldRenderEndHooks) {
			worldRenderEndDispatchedThisFrame = true;
			jsDispatchBridgeSimpleEvent("worldRenderEnd");
		}
	}

	private static void onWorldRenderEnd() {
		if (worldRenderEndDispatchedThisFrame) {
			worldRenderEndDispatchedThisFrame = false;
			return;
		}
		if (installed && hasJvmWorldRenderEndHooks) {
			jsDispatchBridgeSimpleEvent("worldRenderEnd");
		}
	}

	private static void onLevelExtract() {
		if (installed && hasJvmLevelExtractHooks) {
			jsDispatchBridgeSimpleEvent("levelExtract");
		}
	}

	private static void onCameraUpdate() {
		if (installed && hasJvmCameraUpdateHooks) {
			jsDispatchBridgeSimpleEvent("cameraUpdate");
		}
	}

	private static float onCameraAlign(final float partialTicks, final float yRot, final float xRot,
			final boolean detached, final boolean mirrored, final boolean sleeping) {
		if (!installed || !hasJvmCameraAlignHooks) {
			return 0.0F;
		}
		float out = jsDispatchBridgeCameraAlign(partialTicks, yRot, xRot, detached, mirrored, sleeping);
		return Float.isFinite(out) ? out : 0.0F;
	}

	private static boolean onCameraOverride(final float partialTicks, final net.minecraft.client.Camera.WebCameraOverride out) {
		if (!cameraOverrideActive || out == null) {
			return false;
		}
		if (Double.isFinite(cameraOverrideX)) {
			out.x = cameraOverrideX;
		}
		if (Double.isFinite(cameraOverrideY)) {
			out.y = cameraOverrideY;
		}
		if (Double.isFinite(cameraOverrideZ)) {
			out.z = cameraOverrideZ;
		}
		if (Float.isFinite(cameraOverrideYaw)) {
			out.yRot = cameraOverrideYaw;
		}
		if (Float.isFinite(cameraOverridePitch)) {
			out.xRot = cameraOverridePitch;
		}
		out.rollDeg = Float.isFinite(cameraOverrideRoll) ? cameraOverrideRoll : 0.0F;
		out.detached = cameraOverrideDetached;
		return true;
	}

	private static void clearCameraOverrideInternal() {
		cameraOverrideActive = false;
		cameraOverrideX = Double.NaN;
		cameraOverrideY = Double.NaN;
		cameraOverrideZ = Double.NaN;
		cameraOverrideYaw = Float.NaN;
		cameraOverridePitch = Float.NaN;
		cameraOverrideRoll = 0.0F;
		cameraOverrideDetached = false;
		net.minecraft.client.Camera.webCameraOverrideHook = null;
	}

	private static void setCameraOverride(
			final boolean active, final double x, final double y, final double z,
			final double yaw, final double pitch, final double roll, final boolean detached) {
		if (!active) {
			clearCameraOverrideInternal();
			return;
		}
		cameraOverrideActive = true;
		cameraOverrideX = Double.isFinite(x) ? x : Double.NaN;
		cameraOverrideY = Double.isFinite(y) ? y : Double.NaN;
		cameraOverrideZ = Double.isFinite(z) ? z : Double.NaN;
		cameraOverrideYaw = Double.isFinite(yaw) ? (float) yaw : Float.NaN;
		cameraOverridePitch = Double.isFinite(pitch) ? (float) pitch : Float.NaN;
		cameraOverrideRoll = Double.isFinite(roll) ? (float) roll : 0.0F;
		cameraOverrideDetached = detached;
		net.minecraft.client.Camera.webCameraOverrideHook = WebMods::onCameraOverride;
	}

	private static JSObject getCameraOverride() {
		return jsMakeCameraOverride(
			cameraOverrideActive,
			cameraOverrideX, cameraOverrideY, cameraOverrideZ,
			cameraOverrideYaw, cameraOverridePitch, cameraOverrideRoll,
			cameraOverrideDetached);
	}

	private static void clearVirtualScreenInternal() {
		if (!virtualScreenOpen && !net.minecraft.client.MouseHandler.webVirtualScreenOpen) {
			return;
		}
		virtualScreenOpen = false;
		net.minecraft.client.MouseHandler.webVirtualScreenOpen = false;
		net.minecraft.client.KeyboardHandler.webKeyHook = (hasJvmKeyHooks || hasRegisteredKeyMappings) ? WebMods::onKeyPress : null;
		boolean driveMouseBtn = hasJvmMouseHooks || hasJvmLeftClickHooks || hasJvmRightClickHooks;
		net.minecraft.client.MouseHandler.webMouseButtonHook = driveMouseBtn ? WebMods::onMouseButton : null;
		net.minecraft.client.MouseHandler.webMouseScrollHook = hasJvmScrollHooks ? WebMods::onMouseScroll : null;
	}

	private static void setVirtualScreenOpen(final boolean open, final boolean grabsMouse) {
		Minecraft mc = Minecraft.getInstance();
		if (open) {
			boolean hosted = isModHostScreenActive();
			virtualScreenOpen = true;
			net.minecraft.client.MouseHandler.webVirtualScreenOpen = !hosted;
			if (!hosted) {
				net.minecraft.client.KeyboardHandler.webKeyHook = WebMods::onKeyPress;
				net.minecraft.client.MouseHandler.webMouseButtonHook = WebMods::onMouseButton;
				net.minecraft.client.MouseHandler.webMouseScrollHook = WebMods::onMouseScroll;
			}
			net.minecraft.client.KeyMapping.releaseAll();
			if (mc != null && mc.mouseHandler != null && mc.mouseHandler.isMouseGrabbed()) {
				mc.mouseHandler.releaseMouse();
			}
			refreshJvmHookFlags();
			return;
		}
		clearVirtualScreenInternal();
		refreshJvmHookFlags();
		if (grabsMouse && mc != null && mc.mouseHandler != null && mc.level != null
				&& mc.gui != null && mc.gui.screen() == null && !mc.mouseHandler.isMouseGrabbed()) {
			mc.mouseHandler.grabMouse();
		}
	}

	private static boolean isVirtualScreenOpen() {
		return virtualScreenOpen;
	}

	/** Open (or update) the real MC 26.3 {@link ModsScreen.ModConfigHostScreen} hosting an active JS mod screen. */
	static boolean openModHostScreen(final String title) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.gui == null) {
			return false;
		}
		Screen current = mc.gui.screen();
		if (current instanceof ModsScreen.ModConfigHostScreen host) {
			host.updateHostTitle(title);
			net.minecraft.client.MouseHandler.webVirtualScreenOpen = false;
			return true;
		}
		net.minecraft.client.KeyMapping.releaseAll();
		if (mc.mouseHandler != null && mc.mouseHandler.isMouseGrabbed()) {
			mc.mouseHandler.releaseMouse();
		}
		net.minecraft.client.MouseHandler.webVirtualScreenOpen = false;
		mc.gui.setScreen(new ModsScreen.ModConfigHostScreen(current, title));
		return true;
	}

	/** Close the active {@link ModsScreen.ModConfigHostScreen} from JS and restore its exact parent screen. */
	static void closeModHostScreen() {
		Minecraft mc = Minecraft.getInstance();
		if (mc != null && mc.gui != null && mc.gui.screen() instanceof ModsScreen.ModConfigHostScreen host) {
			host.closeFromJs();
		}
	}

	/** True when a real MC 26.3 {@link ModsScreen.ModConfigHostScreen} is currently the active screen. */
	public static boolean isModHostScreenActive() {
		Minecraft mc = Minecraft.getInstance();
		return mc != null && mc.gui != null && mc.gui.screen() instanceof ModsScreen.ModConfigHostScreen;
	}

	/** True when translated Java mods have active native in-game HUD overlays. */
	public static boolean hasActiveHudOverlays() {
		return hasNativeHudOverlays;
	}

	/** True when translated Java mods have active native screen/container overlays (e.g. JEI). */
	public static boolean hasActiveScreenOverlays() {
		return hasNativeScreenOverlays;
	}

	private static void onModHudOverlay(final GuiGraphicsExtractor graphics, final DeltaTracker deltaTracker) {
		if (!installed || !hasNativeHudOverlays || graphics == null) {
			net.minecraft.client.gui.Hud.web263SuppressVanillaCrosshair = false;
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null || mc.font == null) {
			net.minecraft.client.gui.Hud.web263SuppressVanillaCrosshair = false;
			return;
		}
		if (mc.gui != null && mc.gui.hud != null && mc.gui.hud.isHidden()) {
			net.minecraft.client.gui.Hud.web263SuppressVanillaCrosshair = false;
			return;
		}
		Window win = mc.getWindow();
		int guiW = win != null ? win.getGuiScaledWidth() : 0;
		int guiH = win != null ? win.getGuiScaledHeight() : 0;
		if (guiW <= 0 || guiH <= 0) {
			return;
		}
		float partialTick = 1.0F;
		if (deltaTracker != null) {
			float pt = deltaTracker.getGameTimeDeltaPartialTick(true);
			if (Float.isFinite(pt)) {
				partialTick = pt;
			}
		}
		int cmdCount = jsRenderModHudNative(guiW, guiH, partialTick);
		net.minecraft.client.gui.Hud.web263SuppressVanillaCrosshair = jsIsModHudCrosshairSuppressed();
		if (cmdCount > 0) {
			ModsScreen.replayNativeDrawCommands(graphics, mc.font, cmdCount, true);
		}
	}

	private static void onModScreenOverlay(
			final Screen screen,
			final GuiGraphicsExtractor graphics,
			final int mouseX,
			final int mouseY,
			final float partialTick) {
		if (!installed || !hasNativeScreenOverlays || screen == null || graphics == null) {
			return;
		}
		if (screen instanceof ModsScreen.ModConfigHostScreen) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.font == null) {
			return;
		}
		Window win = mc.getWindow();
		int guiW = win != null ? win.getGuiScaledWidth() : screen.width;
		int guiH = win != null ? win.getGuiScaledHeight() : screen.height;
		if (guiW <= 0 || guiH <= 0) {
			return;
		}
		int leftPos = 0;
		int topPos = 0;
		int imageW = 0;
		int imageH = 0;
		int hoveredSlotIdx = -1;
		String hoveredItemId = "";
		int hoveredItemCount = 0;
		int hoveredItemDamage = 0;
		int hoveredItemMaxDamage = 0;
		int hoveredFoodNut = 0;
		float hoveredFoodSat = 0.0F;
		boolean hoveredFoodAlways = false;
		boolean hoveredConsumable = false;
		if (screen instanceof AbstractContainerScreen<?> acs) {
			leftPos = WebContainerAccess.leftPos(acs);
			topPos = WebContainerAccess.topPos(acs);
			imageW = WebContainerAccess.imageWidth(acs);
			imageH = WebContainerAccess.imageHeight(acs);
			Slot hovered = WebContainerAccess.hoveredSlot(acs);
			if (hovered != null) {
				hoveredSlotIdx = hovered.index;
				ItemStack st = hovered.getItem();
				if (st != null && !st.isEmpty()) {
					hoveredItemId = itemIdString(st);
					hoveredItemCount = st.getCount();
					hoveredItemDamage = st.getDamageValue();
					hoveredItemMaxDamage = st.getMaxDamage();
					FoodProperties fp = st.get(DataComponents.FOOD);
					if (fp != null) {
						hoveredFoodNut = fp.nutrition();
						hoveredFoodSat = safeFloat(fp.saturation());
						hoveredFoodAlways = fp.canAlwaysEat();
					}
					hoveredConsumable = st.get(DataComponents.CONSUMABLE) != null;
				}
			}
		}
		float pt = Float.isFinite(partialTick) ? partialTick : 1.0F;
		String screenClass = screen.getClass().getName();
		int cmdCount = jsRenderModScreenOverlayNative(
			screenClass, guiW, guiH, mouseX, mouseY, pt,
			leftPos, topPos, imageW, imageH,
			hoveredSlotIdx, hoveredItemId, hoveredItemCount, hoveredItemDamage, hoveredItemMaxDamage,
			hoveredFoodNut, hoveredFoodSat, hoveredFoodAlways, hoveredConsumable);
		if (cmdCount > 0) {
			boolean emittedTooltip = ModsScreen.replayNativeDrawCommands(
				graphics, mc.font, cmdCount, mc.level != null);
			if (emittedTooltip) {
				graphics.extractDeferredElements();
			}
		}
	}

	private static boolean onModOverlayMouseButton(
			final Screen screen,
			final double mouseX,
			final double mouseY,
			final int button,
			final int action,
			final int modifiers) {
		if (!installed || !hasNativeScreenOverlays || screen == null
				|| screen instanceof ModsScreen.ModConfigHostScreen) {
			return false;
		}
		String type = action == 0 ? "up" : "down";
		return jsDispatchModOverlayMouse(type, mouseX, mouseY, button, 0.0, 0.0, modifiers, screen.getClass().getName());
	}

	private static boolean onModOverlayMouseScroll(
			final Screen screen,
			final double mouseX,
			final double mouseY,
			final double scrollX,
			final double scrollY) {
		if (!installed || !hasNativeScreenOverlays || screen == null
				|| screen instanceof ModsScreen.ModConfigHostScreen) {
			return false;
		}
		return jsDispatchModOverlayMouse("wheel", mouseX, mouseY, 0, scrollX, scrollY, 0, screen.getClass().getName());
	}

	private static boolean onModOverlayMouseMove(
			final Screen screen,
			final double mouseX,
			final double mouseY,
			final boolean dragging,
			final int button,
			final double dx,
			final double dy) {
		if (!installed || !hasNativeScreenOverlays || screen == null
				|| screen instanceof ModsScreen.ModConfigHostScreen) {
			return false;
		}
		return jsDispatchModOverlayMouse(dragging ? "drag" : "move", mouseX, mouseY, dragging ? button : -1, dx, dy, 0, screen.getClass().getName());
	}

	private static boolean onModOverlayKey(
			final Screen screen,
			final int key,
			final int scancode,
			final int action,
			final int modifiers) {
		if (!installed || !hasNativeScreenOverlays || screen == null
				|| screen instanceof ModsScreen.ModConfigHostScreen) {
			return false;
		}
		String type = action == 0 ? "up" : "down";
		return jsDispatchModOverlayKey(type, key, scancode, modifiers, "", true, screen.getClass().getName());
	}

	private static boolean onModOverlayChar(final Screen screen, final int codepoint) {
		if (!installed || !hasNativeScreenOverlays || screen == null
				|| screen instanceof ModsScreen.ModConfigHostScreen || codepoint <= 0) {
			return false;
		}
		String s = new String(Character.toChars(codepoint));
		return jsDispatchModOverlayKey("char", 0, 0, 0, s, true, screen.getClass().getName());
	}

	private static void resetExhaustionTracker() {
		trackedExhaustion = 0.0F;
		lastTrackedSaturation = -1.0F;
		lastTrackedFood = -1;
		lastExhX = Double.NaN;
		lastExhZ = Double.NaN;
		lastExhOnGround = true;
		lastExhTick = -1L;
	}

	private static String getRegisteredItemIdsCsv() {
		int curSize = BuiltInRegistries.ITEM.size();
		if (cachedRegisteredItemIds != null && cachedRegisteredItemCount == curSize) {
			return cachedRegisteredItemIds;
		}
		StringBuilder sb = new StringBuilder(Math.max(1024, curSize * 24));
		boolean first = true;
		for (Identifier key : BuiltInRegistries.ITEM.keySet()) {
			if (key == null) {
				continue;
			}
			if (!first) {
				sb.append(',');
			}
			first = false;
			sb.append(key.toString());
		}
		cachedRegisteredItemIds = sb.toString();
		cachedRegisteredItemCount = curSize;
		return cachedRegisteredItemIds;
	}

	private static String buildInventoryJson() {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.player == null) {
			return "[]";
		}
		LocalPlayer p = mc.player;
		Inventory inv = p.getInventory();
		if (inv == null) {
			return "[]";
		}
		StringBuilder sb = new StringBuilder(512);
		sb.append('[');
		for (int i = 0; i < 41; i++) {
			if (i > 0) {
				sb.append(',');
			}
			ItemStack st;
			if (i < 36) {
				st = i < inv.getContainerSize() ? inv.getItem(i) : ItemStack.EMPTY;
			} else if (i == 36) {
				st = p.getItemBySlot(EquipmentSlot.FEET);
			} else if (i == 37) {
				st = p.getItemBySlot(EquipmentSlot.LEGS);
			} else if (i == 38) {
				st = p.getItemBySlot(EquipmentSlot.CHEST);
			} else if (i == 39) {
				st = p.getItemBySlot(EquipmentSlot.HEAD);
			} else {
				st = p.getItemBySlot(EquipmentSlot.OFFHAND);
			}
			if (st == null || st.isEmpty()) {
				sb.append("null");
			} else {
				appendInventorySlotJson(sb, i, st);
			}
		}
		sb.append(']');
		return sb.toString();
	}

	private static void appendInventorySlotJson(final StringBuilder sb, final int slot, final ItemStack st) {
		sb.append("{\"slot\":").append(slot);
		sb.append(",\"id\":\"").append(ModJarInspector.escapeJson(itemIdString(st))).append('"');
		sb.append(",\"count\":").append(st.getCount());
		sb.append(",\"maxStack\":").append(st.getMaxStackSize());
		sb.append(",\"damage\":").append(st.getDamageValue());
		sb.append(",\"maxDamage\":").append(st.getMaxDamage());
		sb.append(",\"enchanted\":").append(st.isEnchanted());
		FoodProperties fp = st.get(DataComponents.FOOD);
		if (fp != null) {
			sb.append(",\"food\":{\"nutrition\":").append(fp.nutrition())
				.append(",\"saturation\":").append(safeFloat(fp.saturation()))
				.append(",\"canAlwaysEat\":").append(fp.canAlwaysEat()).append('}');
		} else {
			sb.append(",\"food\":null");
		}
		sb.append(",\"consumable\":").append(st.get(DataComponents.CONSUMABLE) != null);
		sb.append('}');
	}

	private static String buildFoodPropertiesJson(final String rawItemId) {
		if (rawItemId == null || rawItemId.isEmpty()) {
			return "";
		}
		Identifier id = Identifier.tryParse(rawItemId);
		if (id == null) {
			return "";
		}
		Item item = BuiltInRegistries.ITEM.getValue(id);
		if (item == null || item == Items.AIR) {
			return "";
		}
		ItemStack st = item.getDefaultInstance();
		if (st == null || st.isEmpty()) {
			return "";
		}
		FoodProperties fp = st.get(DataComponents.FOOD);
		boolean consumable = st.get(DataComponents.CONSUMABLE) != null;
		if (fp == null && !consumable) {
			return "";
		}
		StringBuilder sb = new StringBuilder(96);
		sb.append('{');
		if (fp != null) {
			sb.append("\"nutrition\":").append(fp.nutrition())
				.append(",\"saturation\":").append(safeFloat(fp.saturation()))
				.append(",\"canAlwaysEat\":").append(fp.canAlwaysEat());
		} else {
			sb.append("\"nutrition\":0,\"saturation\":0,\"canAlwaysEat\":false");
		}
		sb.append(",\"consumable\":").append(consumable).append('}');
		return sb.toString();
	}

	private static void invalidateWorldRegistryCaches() {
		cachedRegistryIds.clear();
		cachedRegistryTags.clear();
		cachedRecipesJson = null;
		cachedRecipesBookCount = -1;
	}

	private static @Nullable Registry<?> resolveRegistryByName(final String rawName) {
		if (rawName == null || rawName.isEmpty()) {
			return null;
		}
		String key = rawName.trim().toLowerCase(Locale.ROOT);
		if (key.startsWith("minecraft:")) {
			key = key.substring("minecraft:".length());
		}
		// Fast built-in registries (accept singular & common plural aliases)
		switch (key) {
			case "item":
			case "items":
				return BuiltInRegistries.ITEM;
			case "block":
			case "blocks":
				return BuiltInRegistries.BLOCK;
			case "fluid":
			case "fluids":
				return BuiltInRegistries.FLUID;
			case "entity_type":
			case "entity_types":
			case "entity":
			case "entities":
				return BuiltInRegistries.ENTITY_TYPE;
			case "mob_effect":
			case "mob_effects":
			case "effect":
			case "effects":
			case "status_effect":
				return BuiltInRegistries.MOB_EFFECT;
			case "sound_event":
			case "sound_events":
			case "sound":
			case "sounds":
				return BuiltInRegistries.SOUND_EVENT;
			case "potion":
			case "potions":
				return BuiltInRegistries.POTION;
			case "menu":
			case "menus":
			case "screen_handler":
				return BuiltInRegistries.MENU;
			case "recipe_type":
			case "recipe_types":
				return BuiltInRegistries.RECIPE_TYPE;
			case "recipe_serializer":
			case "recipe_serializers":
				return BuiltInRegistries.RECIPE_SERIALIZER;
			case "particle_type":
			case "particle_types":
			case "particle":
			case "particles":
				return BuiltInRegistries.PARTICLE_TYPE;
			case "block_entity_type":
			case "block_entity_types":
				return BuiltInRegistries.BLOCK_ENTITY_TYPE;
			case "attribute":
			case "attributes":
				return BuiltInRegistries.ATTRIBUTE;
			case "creative_mode_tab":
			case "creative_mode_tabs":
			case "item_group":
				return BuiltInRegistries.CREATIVE_MODE_TAB;
			case "data_component_type":
			case "data_component_types":
				return BuiltInRegistries.DATA_COMPONENT_TYPE;
			default:
				break;
		}
		// Dynamic world/server-synced registries via live RegistryAccess
		String regPath = key;
		if ("biome".equals(key) || "biomes".equals(key)) {
			regPath = "worldgen/biome";
		} else if ("enchantments".equals(key)) {
			regPath = "enchantment";
		} else if ("paintings".equals(key) || "painting_variants".equals(key)) {
			regPath = "painting_variant";
		} else if ("damage_types".equals(key)) {
			regPath = "damage_type";
		} else if ("banner_patterns".equals(key)) {
			regPath = "banner_pattern";
		} else if ("trim_materials".equals(key)) {
			regPath = "trim_material";
		} else if ("trim_patterns".equals(key)) {
			regPath = "trim_pattern";
		} else if ("instruments".equals(key)) {
			regPath = "instrument";
		} else if ("jukebox_songs".equals(key)) {
			regPath = "jukebox_song";
		}
		Identifier regId = rawName.indexOf(':') >= 0
			? Identifier.tryParse(rawName.trim().toLowerCase(Locale.ROOT))
			: Identifier.tryBuild("minecraft", regPath);
		if (regId == null) {
			return null;
		}
		Minecraft mc = Minecraft.getInstance();
		RegistryAccess access = null;
		if (mc != null && mc.level != null) {
			access = mc.level.registryAccess();
		} else if (mc != null && mc.getConnection() != null) {
			access = mc.getConnection().registryAccess();
		}
		if (access == null) {
			return null;
		}
		try {
			Optional<? extends Registry<?>> opt = access.lookup(ResourceKey.createRegistryKey(regId));
			return opt.isPresent() ? opt.get() : null;
		} catch (Throwable ignored) {
			return null;
		}
	}

	private static String getRegistryIdsCsv(final String rawName) {
		if (rawName == null || rawName.isEmpty()) {
			return "";
		}
		String cacheKey = rawName.trim().toLowerCase(Locale.ROOT);
		if ("item".equals(cacheKey) || "items".equals(cacheKey) || "minecraft:item".equals(cacheKey)) {
			return getRegisteredItemIdsCsv();
		}
		String cached = cachedRegistryIds.get(cacheKey);
		if (cached != null) {
			return cached;
		}
		Registry<?> reg = resolveRegistryByName(rawName);
		if (reg == null) {
			return "";
		}
		StringBuilder sb = new StringBuilder(Math.max(256, reg.size() * 24));
		boolean first = true;
		for (Identifier id : reg.keySet()) {
			if (id == null) {
				continue;
			}
			if (!first) {
				sb.append(',');
			}
			first = false;
			sb.append(id.toString());
		}
		String out = sb.toString();
		if (reg.size() > 0 && cachedRegistryIds.size() < 48) {
			cachedRegistryIds.put(cacheKey, out);
		}
		return out;
	}

	private static String getRegistryTagsJson(final String rawName) {
		if (rawName == null || rawName.isEmpty()) {
			return "{}";
		}
		String cacheKey = rawName.trim().toLowerCase(Locale.ROOT);
		String cached = cachedRegistryTags.get(cacheKey);
		if (cached != null) {
			return cached;
		}
		Registry<?> reg = resolveRegistryByName(rawName);
		if (reg == null) {
			return "{}";
		}
		StringBuilder sb = new StringBuilder(1024);
		sb.append('{');
		int[] tagCount = new int[]{0};
		try {
			reg.getTags().forEach(named -> {
				if (named == null || named.key() == null || named.key().location() == null) {
					return;
				}
				if (tagCount[0] > 0) {
					sb.append(',');
				}
				tagCount[0]++;
				sb.append('"').append(ModJarInspector.escapeJson(named.key().location().toString())).append("\":[");
				int[] itemCount = new int[]{0};
				named.stream().forEach(holder -> {
					if (holder == null) {
						return;
					}
					Optional<? extends ResourceKey<?>> keyOpt = holder.unwrapKey();
					if (keyOpt.isPresent() && keyOpt.get().identifier() != null) {
						if (itemCount[0] > 0) {
							sb.append(',');
						}
						itemCount[0]++;
						sb.append('"').append(ModJarInspector.escapeJson(keyOpt.get().identifier().toString())).append('"');
					}
				});
				sb.append(']');
			});
		} catch (Throwable ignored) {
		}
		sb.append('}');
		String out = sb.toString();
		if (tagCount[0] > 0 && cachedRegistryTags.size() < 24) {
			cachedRegistryTags.put(cacheKey, out);
		}
		return out;
	}

	private static String buildItemMetaJson(final String rawItemId) {
		if (rawItemId == null || rawItemId.isEmpty()) {
			return "";
		}
		Identifier id = Identifier.tryParse(rawItemId);
		if (id == null) {
			return "";
		}
		Item item = BuiltInRegistries.ITEM.getValue(id);
		if (item == null || item == Items.AIR) {
			return "";
		}
		ItemStack st = item.getDefaultInstance();
		if (st == null || st.isEmpty()) {
			return "";
		}
		String displayName = "";
		try {
			Component c = item.getName(st);
			if (c != null) {
				displayName = c.getString();
			}
		} catch (Throwable ignored) {
		}
		FoodProperties fp = st.get(DataComponents.FOOD);
		boolean consumable = st.get(DataComponents.CONSUMABLE) != null;
		boolean enchantable = st.get(DataComponents.ENCHANTABLE) != null;
		StringBuilder sb = new StringBuilder(192);
		sb.append("{\"id\":\"").append(ModJarInspector.escapeJson(id.toString())).append('"');
		sb.append(",\"name\":\"").append(ModJarInspector.escapeJson(displayName)).append('"');
		sb.append(",\"descriptionId\":\"").append(ModJarInspector.escapeJson(item.getDescriptionId())).append('"');
		sb.append(",\"maxStack\":").append(st.getMaxStackSize());
		sb.append(",\"maxDamage\":").append(st.getMaxDamage());
		sb.append(",\"enchantable\":").append(enchantable);
		sb.append(",\"consumable\":").append(consumable);
		if (fp != null) {
			sb.append(",\"food\":{\"nutrition\":").append(fp.nutrition())
				.append(",\"saturation\":").append(safeFloat(fp.saturation()))
				.append(",\"canAlwaysEat\":").append(fp.canAlwaysEat()).append('}');
		} else {
			sb.append(",\"food\":null");
		}
		sb.append('}');
		return sb.toString();
	}

	private static int computeActiveDataPackHash() {
		int h = 17;
		for (InstalledMod m : mods.values()) {
			if (m != null && m.enabled && m.extractedDataPack != null) {
				h = 31 * h + m.extractedDataPack.hashCode();
			}
		}
		return h;
	}

	private static String getRecipesJson() {
		Minecraft mc = Minecraft.getInstance();
		int bookCount = 0;
		if (mc != null && mc.player != null && mc.player.getRecipeBook() != null) {
			try {
				for (RecipeCollection col : mc.player.getRecipeBook().getCollections()) {
					if (col != null) {
						bookCount += col.getRecipes().size();
					}
				}
			} catch (Throwable ignored) {
			}
		}
		int modHash = computeActiveDataPackHash();
		if (cachedRecipesJson != null && cachedRecipesBookCount == bookCount && cachedRecipesModHash == modHash) {
			return cachedRecipesJson;
		}
		Set<String> seenIds = new HashSet<>(2048);
		StringBuilder sb = new StringBuilder(65536);
		sb.append('[');
		int[] count = new int[]{0};

		// 1. All vanilla recipes from bundled ServerPacksSource (data/minecraft/recipe/*.json) — cached once
		if (cachedVanillaRecipesJson == null) {
			StringBuilder vsb = new StringBuilder(65536);
			int[] vCount = new int[]{0};
			try {
				VanillaPackResources vpack = ServerPacksSource.createVanillaPackSource();
				try (net.minecraft.server.packs.PackResources vres = vpack.fullResources()) {
					vres.listResources(PackType.SERVER_DATA, "minecraft", "recipe", (resId, ioSup) -> {
						if (resId == null || ioSup == null || !resId.getPath().endsWith(".json")) {
							return;
						}
						String path = resId.getPath();
						String recPath = path.startsWith("recipe/") ? path.substring("recipe/".length(), path.length() - 5) : path.substring(0, path.length() - 5);
						String recId = resId.getNamespace() + ":" + recPath;
						try (InputStream in = ioSup.get(); InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
							JsonElement el = JsonParser.parseReader(reader);
							if (el != null && el.isJsonObject()) {
								String compact = normalizeRecipeJsonObject(recId, el.getAsJsonObject());
								if (compact != null) {
									if (vCount[0] > 0) vsb.append(',');
									vsb.append(compact);
									vCount[0]++;
								}
							}
						} catch (Throwable ignored) {
						}
					});
				}
			} catch (Throwable ignored) {
			}
			cachedVanillaRecipesJson = vsb.toString();
		}
		if (!cachedVanillaRecipesJson.isEmpty()) {
			sb.append(cachedVanillaRecipesJson);
			count[0] = 1;
			// Track vanilla recipe IDs only if we need to dedup mod overrides
			try {
				JsonArray arr = JsonParser.parseString("[" + cachedVanillaRecipesJson + "]").getAsJsonArray();
				for (JsonElement e : arr) {
					if (e.isJsonObject() && e.getAsJsonObject().has("id")) {
						seenIds.add(e.getAsJsonObject().get("id").getAsString());
					}
				}
			} catch (Throwable ignored) {
			}
		}

		// 2. Enabled mod datapack recipes (data/<ns>/recipe/*.json and legacy recipes/*.json)
		for (InstalledMod m : mods.values()) {
			if (m == null || !m.enabled || m.extractedDataPack == null) {
				continue;
			}
			File dpFile = new File(DATAPACKS_DIR + "/" + m.extractedDataPack);
			if (!dpFile.isFile()) {
				continue;
			}
			try {
				byte[] zbytes = WebSaves.readFile(dpFile.getPath());
				if (zbytes == null || zbytes.length < 22) {
					continue;
				}
				try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zbytes))) {
					ZipEntry ze;
					while ((ze = zis.getNextEntry()) != null) {
						String name = ze.getName();
						if (ze.isDirectory() || !name.startsWith("data/") || !name.endsWith(".json")) {
							continue;
						}
						int slash = name.indexOf('/', 5);
						if (slash <= 5) {
							continue;
						}
						String ns = name.substring(5, slash);
						String rest = name.substring(slash + 1);
						String recPath = null;
						if (rest.startsWith("recipe/")) {
							recPath = rest.substring("recipe/".length(), rest.length() - 5);
						} else if (rest.startsWith("recipes/")) {
							recPath = rest.substring("recipes/".length(), rest.length() - 5);
						}
						if (recPath == null || recPath.isEmpty()) {
							continue;
						}
						String recId = ns + ":" + recPath;
						if (!seenIds.add(recId)) {
							continue;
						}
						try {
							ByteArrayOutputStream rbos = new ByteArrayOutputStream(512);
							byte[] rbuf = new byte[2048];
							int rn;
							int total = 0;
							while (total < 65536 && (rn = zis.read(rbuf, 0, Math.min(rbuf.length, 65536 - total))) > 0) {
								rbos.write(rbuf, 0, rn);
								total += rn;
							}
							JsonElement el = JsonParser.parseString(new String(rbos.toByteArray(), StandardCharsets.UTF_8));
							if (el != null && el.isJsonObject()) {
								String compact = normalizeRecipeJsonObject(recId, el.getAsJsonObject());
								if (compact != null) {
									if (count[0] > 0) sb.append(',');
									sb.append(compact);
									count[0]++;
								}
							}
						} catch (Throwable ignored) {
						}
					}
				}
			} catch (Throwable ignored) {
			}
		}

		// 3. Live synced ClientRecipeBook & stonecutter displays (for multiplayer/server-only recipes)
		if (mc != null && mc.level != null && count[0] == 0) {
			appendClientSyncedRecipeDisplays(mc, sb, count);
		} else if (mc != null && mc.level != null && !mc.hasSingleplayerServer()) {
			appendClientSyncedRecipeDisplays(mc, sb, count);
		}

		sb.append(']');
		cachedRecipesJson = sb.toString();
		cachedRecipesBookCount = bookCount;
		cachedRecipesModHash = modHash;
		return cachedRecipesJson;
	}

	private static @Nullable String normalizeRecipeJsonObject(final String id, final JsonObject obj) {
		if (!obj.has("type") || !obj.get("type").isJsonPrimitive()) {
			return null;
		}
		String type = obj.get("type").getAsString();
		if (type.indexOf(':') < 0) {
			type = "minecraft:" + type;
		}
		JsonObject out = new JsonObject();
		out.addProperty("id", id);
		out.addProperty("type", type);
		if (obj.has("group") && obj.get("group").isJsonPrimitive()) {
			out.addProperty("group", obj.get("group").getAsString());
		}
		if (obj.has("category") && obj.get("category").isJsonPrimitive()) {
			out.addProperty("category", obj.get("category").getAsString());
		}
		switch (type) {
			case "minecraft:crafting_shaped" -> {
				if (!obj.has("pattern") || !obj.get("pattern").isJsonArray() || !obj.has("key") || !obj.get("key").isJsonObject()) {
					return null;
				}
				JsonObject res = normalizeRecipeResult(obj.get("result"));
				if (res == null) return null;
				JsonArray pat = obj.getAsJsonArray("pattern");
				int h = pat.size();
				int w = 0;
				for (JsonElement pe : pat) {
					if (pe.isJsonPrimitive()) {
						w = Math.max(w, pe.getAsString().length());
					}
				}
				if (w <= 0 || h <= 0) return null;
				out.addProperty("w", w);
				out.addProperty("h", h);
				out.add("pattern", pat);
				JsonObject keyOut = new JsonObject();
				for (Map.Entry<String, JsonElement> ke : obj.getAsJsonObject("key").entrySet()) {
					JsonElement norm = normalizeIngredientElement(ke.getValue());
					if (norm != null) {
						keyOut.add(ke.getKey(), norm);
					}
				}
				out.add("key", keyOut);
				out.add("result", res);
				return out.toString();
			}
			case "minecraft:crafting_shapeless" -> {
				if (!obj.has("ingredients") || !obj.get("ingredients").isJsonArray()) {
					return null;
				}
				JsonObject res = normalizeRecipeResult(obj.get("result"));
				if (res == null) return null;
				JsonArray ings = new JsonArray();
				for (JsonElement ie : obj.getAsJsonArray("ingredients")) {
					JsonElement norm = normalizeIngredientElement(ie);
					if (norm != null) {
						ings.add(norm);
					}
				}
				if (ings.size() == 0) return null;
				out.add("ingredients", ings);
				out.add("result", res);
				return out.toString();
			}
			case "minecraft:smelting", "minecraft:blasting", "minecraft:smoking", "minecraft:campfire_cooking" -> {
				JsonElement ing = normalizeIngredientElement(obj.get("ingredient"));
				JsonObject res = normalizeRecipeResult(obj.get("result"));
				if (ing == null || res == null) return null;
				out.add("ingredient", ing);
				out.add("result", res);
				out.addProperty("xp", obj.has("experience") && obj.get("experience").isJsonPrimitive() ? obj.get("experience").getAsFloat() : 0.0F);
				int defTime = "minecraft:smelting".equals(type) ? 200 : ("minecraft:campfire_cooking".equals(type) ? 600 : 100);
				out.addProperty("time", obj.has("cookingtime") && obj.get("cookingtime").isJsonPrimitive() ? obj.get("cookingtime").getAsInt() : defTime);
				return out.toString();
			}
			case "minecraft:stonecutting" -> {
				JsonElement ing = normalizeIngredientElement(obj.get("ingredient"));
				JsonObject res = normalizeRecipeResult(obj.get("result"));
				if (ing == null || res == null) return null;
				out.add("ingredient", ing);
				out.add("result", res);
				return out.toString();
			}
			case "minecraft:smithing_transform", "minecraft:smithing_trim" -> {
				JsonElement tpl = normalizeIngredientElement(obj.get("template"));
				JsonElement base = normalizeIngredientElement(obj.get("base"));
				JsonElement add = normalizeIngredientElement(obj.get("addition"));
				if (tpl != null) out.add("template", tpl);
				if (base != null) out.add("base", base);
				if (add != null) out.add("addition", add);
				JsonObject res = normalizeRecipeResult(obj.get("result"));
				if (res != null) out.add("result", res);
				return (base != null || add != null) ? out.toString() : null;
			}
			default -> {
				return null;
			}
		}
	}

	private static @Nullable JsonObject normalizeRecipeResult(final @Nullable JsonElement el) {
		if (el == null || el.isJsonNull()) {
			return null;
		}
		if (el.isJsonPrimitive()) {
			String id = el.getAsString();
			if (id.isEmpty()) return null;
			JsonObject o = new JsonObject();
			o.addProperty("id", id.indexOf(':') < 0 ? ("minecraft:" + id) : id);
			o.addProperty("count", 1);
			return o;
		}
		if (el.isJsonObject()) {
			JsonObject src = el.getAsJsonObject();
			String id = "";
			if (src.has("id") && src.get("id").isJsonPrimitive()) {
				id = src.get("id").getAsString();
			} else if (src.has("item") && src.get("item").isJsonPrimitive()) {
				id = src.get("item").getAsString();
			}
			if (id.isEmpty()) return null;
			int cnt = src.has("count") && src.get("count").isJsonPrimitive() ? Math.max(1, src.get("count").getAsInt()) : 1;
			JsonObject o = new JsonObject();
			o.addProperty("id", id.indexOf(':') < 0 ? ("minecraft:" + id) : id);
			o.addProperty("count", cnt);
			return o;
		}
		return null;
	}

	private static @Nullable JsonElement normalizeIngredientElement(final @Nullable JsonElement el) {
		if (el == null || el.isJsonNull()) {
			return null;
		}
		if (el.isJsonPrimitive()) {
			return el;
		}
		if (el.isJsonObject()) {
			JsonObject o = el.getAsJsonObject();
			if (o.has("item") && o.get("item").isJsonPrimitive()) {
				return o.get("item");
			}
			if (o.has("tag") && o.get("tag").isJsonPrimitive()) {
				String t = o.get("tag").getAsString();
				return JsonParser.parseString("\"" + ModJarInspector.escapeJson(t.startsWith("#") ? t : ("#" + t)) + "\"");
			}
			return null;
		}
		if (el.isJsonArray()) {
			JsonArray out = new JsonArray();
			for (JsonElement sub : el.getAsJsonArray()) {
				JsonElement n = normalizeIngredientElement(sub);
				if (n != null && n.isJsonPrimitive()) {
					out.add(n);
				}
			}
			return out.size() > 0 ? out : null;
		}
		return null;
	}

	private static void appendClientSyncedRecipeDisplays(final Minecraft mc, final StringBuilder sb, final int[] count) {
		try {
			ContextMap ctx = SlotDisplayContext.fromLevel(mc.level);
			if (mc.player != null && mc.player.getRecipeBook() != null) {
				int idx = 0;
				for (RecipeCollection col : mc.player.getRecipeBook().getCollections()) {
					if (col == null) continue;
					for (RecipeDisplayEntry entry : col.getRecipes()) {
						if (entry == null || entry.display() == null) continue;
						RecipeDisplay disp = entry.display();
						JsonObject o = new JsonObject();
						o.addProperty("id", "client_sync:recipe_" + (idx++));
						if (disp instanceof ShapedCraftingRecipeDisplay sd) {
							ItemStack res = sd.result().resolveForFirstStack(ctx);
							if (res == null || res.isEmpty()) continue;
							o.addProperty("type", "minecraft:crafting_shaped");
							o.addProperty("w", sd.width());
							o.addProperty("h", sd.height());
							JsonArray ings = new JsonArray();
							for (SlotDisplay slot : sd.ingredients()) {
								ings.add(slotDisplayToJson(slot, ctx));
							}
							o.add("ingredients", ings);
							JsonObject ro = new JsonObject();
							ro.addProperty("id", itemIdString(res));
							ro.addProperty("count", Math.max(1, res.getCount()));
							o.add("result", ro);
						} else if (disp instanceof ShapelessCraftingRecipeDisplay sld) {
							ItemStack res = sld.result().resolveForFirstStack(ctx);
							if (res == null || res.isEmpty()) continue;
							o.addProperty("type", "minecraft:crafting_shapeless");
							JsonArray ings = new JsonArray();
							for (SlotDisplay slot : sld.ingredients()) {
								ings.add(slotDisplayToJson(slot, ctx));
							}
							o.add("ingredients", ings);
							JsonObject ro = new JsonObject();
							ro.addProperty("id", itemIdString(res));
							ro.addProperty("count", Math.max(1, res.getCount()));
							o.add("result", ro);
						} else if (disp instanceof FurnaceRecipeDisplay fd) {
							ItemStack res = fd.result().resolveForFirstStack(ctx);
							if (res == null || res.isEmpty()) continue;
							ItemStack station = fd.craftingStation().resolveForFirstStack(ctx);
							String stId = (station != null && !station.isEmpty()) ? itemIdString(station) : "";
							String rType = stId.endsWith("blast_furnace") ? "minecraft:blasting"
								: (stId.endsWith("smoker") ? "minecraft:smoking"
									: (stId.endsWith("campfire") ? "minecraft:campfire_cooking" : "minecraft:smelting"));
							o.addProperty("type", rType);
							o.add("ingredient", slotDisplayToJson(fd.ingredient(), ctx));
							o.addProperty("xp", safeFloat(fd.experience()));
							o.addProperty("time", fd.duration());
							JsonObject ro = new JsonObject();
							ro.addProperty("id", itemIdString(res));
							ro.addProperty("count", Math.max(1, res.getCount()));
							o.add("result", ro);
						} else if (disp instanceof StonecutterRecipeDisplay scd) {
							ItemStack res = scd.result().resolveForFirstStack(ctx);
							if (res == null || res.isEmpty()) continue;
							o.addProperty("type", "minecraft:stonecutting");
							o.add("ingredient", slotDisplayToJson(scd.input(), ctx));
							JsonObject ro = new JsonObject();
							ro.addProperty("id", itemIdString(res));
							ro.addProperty("count", Math.max(1, res.getCount()));
							o.add("result", ro);
						} else if (disp instanceof SmithingRecipeDisplay smd) {
							ItemStack res = smd.result().resolveForFirstStack(ctx);
							if (res == null || res.isEmpty()) continue;
							o.addProperty("type", "minecraft:smithing_transform");
							o.add("template", slotDisplayToJson(smd.template(), ctx));
							o.add("base", slotDisplayToJson(smd.base(), ctx));
							o.add("addition", slotDisplayToJson(smd.addition(), ctx));
							JsonObject ro = new JsonObject();
							ro.addProperty("id", itemIdString(res));
							ro.addProperty("count", Math.max(1, res.getCount()));
							o.add("result", ro);
						} else {
							continue;
						}
						if (count[0] > 0) sb.append(',');
						sb.append(o.toString());
						count[0]++;
					}
				}
			}
			if (mc.getConnection() != null && mc.getConnection().recipes() != null) {
				RecipeAccess ra = mc.getConnection().recipes();
				SelectableRecipe.SingleInputSet<StonecutterRecipe> scSet = ra.stonecutterRecipes();
				if (scSet != null && !scSet.isEmpty()) {
					int sIdx = 0;
					for (SelectableRecipe.SingleInputEntry<StonecutterRecipe> se : scSet.entries()) {
						if (se == null || se.input() == null || se.recipe() == null) continue;
						ItemStack res = se.recipe().optionDisplay().resolveForFirstStack(ctx);
						if (res == null || res.isEmpty()) continue;
						JsonArray inArr = new JsonArray();
						Ingredient ing = se.input();
						ing.items().forEach(h -> {
							Optional<ResourceKey<Item>> k = h.unwrapKey();
							if (k.isPresent()) inArr.add(k.get().identifier().toString());
						});
						if (inArr.size() == 0) continue;
						JsonObject o = new JsonObject();
						o.addProperty("id", "client_sync:stonecut_" + (sIdx++));
						o.addProperty("type", "minecraft:stonecutting");
						o.add("ingredient", inArr.size() == 1 ? inArr.get(0) : inArr);
						JsonObject ro = new JsonObject();
						ro.addProperty("id", itemIdString(res));
						ro.addProperty("count", Math.max(1, res.getCount()));
						o.add("result", ro);
						if (count[0] > 0) sb.append(',');
						sb.append(o.toString());
						count[0]++;
					}
				}
			}
		} catch (Throwable ignored) {
		}
	}

	private static JsonElement slotDisplayToJson(final SlotDisplay slot, final ContextMap ctx) {
		if (slot instanceof SlotDisplay.TagSlotDisplay tsd) {
			Optional<?> keyOpt = tsd.tag().unwrapKey();
			if (keyOpt.isPresent() && keyOpt.get() instanceof net.minecraft.tags.TagKey<?> tk && tk.location() != null) {
				return JsonParser.parseString("\"" + ModJarInspector.escapeJson("#" + tk.location().toString()) + "\"");
			}
		}
		List<ItemStack> stacks = slot.resolveForStacks(ctx);
		if (stacks == null || stacks.isEmpty()) {
			return new JsonArray();
		}
		if (stacks.size() == 1) {
			return JsonParser.parseString("\"" + ModJarInspector.escapeJson(itemIdString(stacks.get(0))) + "\"");
		}
		JsonArray arr = new JsonArray();
		for (int i = 0; i < stacks.size() && i < 64; i++) {
			ItemStack st = stacks.get(i);
			if (st != null && !st.isEmpty()) {
				arr.add(itemIdString(st));
			}
		}
		return arr;
	}

	private static String buildDiagnosticsJson() {
		String modsJson = buildModsListJson();
		List<String> missing = ModsScreen.getMissingNativeSpritesSnapshot();
		int enabledCount = 0;
		for (InstalledMod m : mods.values()) {
			if (m != null && m.enabled) enabledCount++;
		}
		String lastCfgErr = getLastConfigScreenError();
		StringBuilder sb = new StringBuilder(modsJson.length() + 256);
		sb.append("{\"installedCount\":").append(mods.size());
		sb.append(",\"enabledCount\":").append(enabledCount);
		sb.append(",\"jvmActiveCount\":").append(runningJvmFiles.size());
		sb.append(",\"jsActiveCount\":").append(runningJsFiles.size());
		sb.append(",\"hasNativeHudOverlays\":").append(hasNativeHudOverlays);
		sb.append(",\"hasNativeScreenOverlays\":").append(hasNativeScreenOverlays);
		sb.append(",\"lastConfigError\":\"").append(ModJarInspector.escapeJson(lastCfgErr == null ? "" : lastCfgErr)).append('"');
		sb.append(",\"missingSprites\":[");
		for (int i = 0; i < missing.size(); i++) {
			if (i > 0) sb.append(',');
			sb.append('"').append(ModJarInspector.escapeJson(missing.get(i))).append('"');
		}
		sb.append("],\"mods\":").append(modsJson).append('}');
		return sb.toString();
	}

	private static int measureMcTextWidth(final String text) {
		if (text == null || text.isEmpty()) {
			return 0;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.font == null) {
			return text.length() * 6;
		}
		return ModsScreen.measureLegacyTextWidth(mc.font, text);
	}

	private static void playUiClickSound() {
		Minecraft mc = Minecraft.getInstance();
		if (mc != null && mc.getSoundManager() != null) {
			mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK));
		}
	}

	private static void onGameEvent(final int eventId, final float param) {
		if (installed && hasJvmGameEventHooks) {
			jsDispatchBridgeGameEvent(eventId, param);
		}
	}

	private static void onChunkLoad(final int chunkX, final int chunkZ) {
		if (!installed) {
			return;
		}
		if (WebLodEngine.isEnabled()) {
			WebLodEngine.onChunkLoad(chunkX, chunkZ);
		}
		if (hasJsChunkLoadListeners) {
			jsEmitChunkLoad(chunkX, chunkZ);
		}
		if (hasJvmChunkLoadHooks) {
			jsDispatchBridgeChunkLoad(chunkX, chunkZ);
		}
	}

	private static void onChunkUnload(final int chunkX, final int chunkZ) {
		if (!installed) {
			return;
		}
		if (WebLodEngine.isEnabled()) {
			WebLodEngine.onChunkUnload(chunkX, chunkZ);
		}
		if (hasJsChunkUnloadListeners) {
			jsEmitChunkUnload(chunkX, chunkZ);
		}
		if (hasJvmChunkUnloadHooks) {
			jsDispatchBridgeChunkUnload(chunkX, chunkZ);
		}
	}

	private static void onChunkUnloadBeforeDrop(final ClientLevel level, final net.minecraft.world.level.chunk.LevelChunk chunk) {
		if (!installed || !WebLodEngine.isEnabled()) {
			return;
		}
		WebLodEngine.onChunkUnloadBeforeDrop(level, chunk);
	}

	/** Returns true when a mod file/metadata matches a distant-terrain LOD mod backed by native {@link WebLodEngine}. */
	public static boolean isNativeLodInfo(final String filename, final ModJarInspector.ModInfo info) {
		if (info == null || info.kind == ModJarInspector.ModKind.INVALID) {
			return false;
		}
		String id = info.id != null ? info.id.toLowerCase(Locale.ROOT) : "";
		String file = filename != null ? filename.toLowerCase(Locale.ROOT) : "";
		String name = info.name != null ? info.name.toLowerCase(Locale.ROOT) : "";
		return "distanthorizons".equals(id) || "distant_horizons".equals(id) || "distant-horizons".equals(id)
			|| "bobby".equals(id)
			|| file.contains("distanthorizons") || file.contains("distant-horizons") || file.contains("distant_horizons")
			|| file.startsWith("bobby-") || file.startsWith("bobby_") || file.equals("bobby.jar")
			|| name.contains("distant horizons") || name.equals("bobby");
	}

	/** Returns true when a mod is a distant-terrain LOD mod backed by native {@link WebLodEngine}. */
	public static boolean isNativeLodMod(final InstalledMod mod) {
		return mod != null && isNativeLodInfo(mod.file, mod.info);
	}

	public static boolean isNativeLodEnabled() {
		return WebLodEngine.isEnabled();
	}

	public static boolean setNativeLodEnabled(final boolean enabled) {
		return lodSetEnabled(enabled);
	}

	public static int setNativeLodDistance(final int chunks) {
		return lodSetDistance(chunks);
	}

	public static boolean isNativeLodActiveFor(final InstalledMod mod) {
		return mod != null && mod.enabled && isNativeLodMod(mod) && WebLodEngine.isEnabled();
	}

	public static String nativeLodSummary() {
		return WebLodEngine.getStatsSummary();
	}

	private static void syncLodAutoEnable() {
		boolean anyEnabledLodMod = false;
		for (InstalledMod m : mods.values()) {
			if (m != null && m.enabled && isNativeLodMod(m)) {
				anyEnabledLodMod = true;
				break;
			}
		}
		if (!lodExplicitlySetByUser) {
			if (anyEnabledLodMod && !WebLodEngine.isEnabled()) {
				lodAutoEnabledByMod = true;
				WebLodEngine.setEnabled(true);
				Minecraft mc = Minecraft.getInstance();
				if (mc != null && mc.level != null) {
					WebLodEngine.onWorldJoin(mc.level);
				}
			} else if (!anyEnabledLodMod && lodAutoEnabledByMod) {
				lodAutoEnabledByMod = false;
				WebLodEngine.setEnabled(false);
			}
		}
		syncLodEngineHooks();
	}

	private static void syncLodEngineHooks() {
		boolean enabled = WebLodEngine.isEnabled();
		int realCap = WebLodEngine.maxRealChunksForVanilla();
		Minecraft mc = Minecraft.getInstance();
		if (mc != null && mc.options != null) {
			mc.options.web263SyncLodRenderDistance(enabled, realCap);
			int totalRd = mc.options.renderDistance().get();
			int effectiveRd = mc.options.getEffectiveRenderDistance();
			WebLodEngine.syncFromVanillaRenderDistance(totalRd, effectiveRd);
			if (mc.player != null) {
				mc.options.broadcastOptions();
			}
		} else {
			net.minecraft.client.Options.web263ModsInitialized = true;
			net.minecraft.client.Options.web263LodRealChunkCap = realCap;
			net.minecraft.client.Options.web263LodRenderDistanceEnabled = enabled;
		}
		if (enabled) {
			net.minecraft.client.Camera.webDepthFarHook = far -> WebLodEngine.isEnabled()
				? Math.max(far, WebLodEngine.getLodDistanceChunks() * 16.0 * 1.5)
				: far;
			net.minecraft.client.renderer.LevelRenderer.webLodPrepareHook = WebLodEngine::prepareFrame;
			net.minecraft.client.renderer.LevelRenderer.webLodRenderHook = WebLodEngine::renderOpaque;
			net.minecraft.client.renderer.LevelRenderer.webLodWaterRenderHook = WebLodEngine::renderWater;
			ClientPacketListener.webChunkLoadHook = WebMods::onChunkLoad;
			ClientPacketListener.webChunkUnloadHook = WebMods::onChunkUnload;
			ClientPacketListener.webChunkPreDropHook = WebMods::onChunkUnloadBeforeDrop;
			FogRenderer.webFogHook = WebMods::onFogSetup;
		} else {
			net.minecraft.client.Camera.webDepthFarHook = null;
			net.minecraft.client.renderer.LevelRenderer.webLodPrepareHook = null;
			net.minecraft.client.renderer.LevelRenderer.webLodRenderHook = null;
			net.minecraft.client.renderer.LevelRenderer.webLodWaterRenderHook = null;
			ClientPacketListener.webChunkLoadHook = (hasJvmChunkLoadHooks || hasJsChunkLoadListeners) ? WebMods::onChunkLoad : null;
			ClientPacketListener.webChunkUnloadHook = (hasJvmChunkUnloadHooks || hasJsChunkUnloadListeners) ? WebMods::onChunkUnload : null;
			ClientPacketListener.webChunkPreDropHook = null;
			FogRenderer.webFogHook = hasJvmFogSetupHooks ? WebMods::onFogSetup : null;
		}
	}

	private static boolean lodSetEnabled(final boolean enabled) {
		lodExplicitlySetByUser = true;
		lodAutoEnabledByMod = false;
		boolean was = WebLodEngine.isEnabled();
		WebLodEngine.setEnabled(enabled);
		syncLodEngineHooks();
		Minecraft mc = Minecraft.getInstance();
		if (enabled && !was && mc != null && mc.level != null) {
			WebLodEngine.onWorldJoin(mc.level);
		}
		return WebLodEngine.isEnabled();
	}

	private static boolean lodSetAutoEnabled(final boolean enabled) {
		if (lodExplicitlySetByUser) {
			return WebLodEngine.isEnabled();
		}
		boolean was = WebLodEngine.isEnabled();
		lodAutoEnabledByMod = enabled;
		WebLodEngine.setEnabled(enabled);
		syncLodEngineHooks();
		Minecraft mc = Minecraft.getInstance();
		if (enabled && !was && mc != null && mc.level != null) {
			WebLodEngine.onWorldJoin(mc.level);
		}
		return WebLodEngine.isEnabled();
	}

	private static boolean lodIsEnabled() {
		return WebLodEngine.isEnabled();
	}

	private static int lodSetDistance(final int chunks) {
		Minecraft mc = Minecraft.getInstance();
		if (WebLodEngine.isEnabled() && mc != null && mc.options != null) {
			int clamped = Math.max(2, Math.min(net.minecraft.client.Options.WEB263_LOD_MAX_RENDER_DISTANCE, chunks));
			mc.options.web263SyncLodRenderDistance(true, WebLodEngine.maxRealChunksForVanilla());
			mc.options.renderDistance().set(clamped);
			mc.options.save();
			WebLodEngine.syncFromVanillaRenderDistance(clamped, mc.options.getEffectiveRenderDistance());
			if (mc.player != null) {
				mc.options.broadcastOptions();
			}
			return WebLodEngine.getLodDistanceChunks();
		}
		WebLodEngine.setLodDistanceChunks(chunks);
		return WebLodEngine.getLodDistanceChunks();
	}

	private static int lodGetDistance() {
		return WebLodEngine.getLodDistanceChunks();
	}

	private static boolean lodSetGenEnabled(final boolean enabled) {
		WebLodEngine.setProceduralGenEnabled(enabled);
		return WebLodEngine.isProceduralGenEnabled();
	}

	private static boolean lodIsGenEnabled() {
		return WebLodEngine.isProceduralGenEnabled();
	}

	private static String lodGetStatsJson() {
		return WebLodEngine.getStatsJson();
	}

	private static boolean isJvmTranslatableKind(final ModJarInspector.ModKind kind) {
		return kind == ModJarInspector.ModKind.FABRIC_NEEDS_BAKE
			|| kind == ModJarInspector.ModKind.FORGE_JVM;
	}

	static void ensureClientTickHookActive() {
		if (installed && net.minecraft.client.Minecraft.webClientTickHook == null) {
			net.minecraft.client.Minecraft.webClientTickHook = WebMods::onClientTick;
		}
	}

	static String dispatchClientBrigadierCommand(final String command) {
		if (!installed || inModSendChat) {
			return command;
		}
		return jsDispatchBridgeCommandSendEx(command != null ? command : "");
	}

	public static void syncBlockChangeHook() {
		boolean wantLod = WebLodEngine.wantsBlockChangeHook();
		boolean wantMods = installed && hasActiveJvmMods && jsHasBlockChangeHooks();
		if (wantLod || wantMods) {
			ClientLevel.webBlockChangeHook = WebMods::onMultiplexedBlockChanged;
		} else {
			ClientLevel.webBlockChangeHook = null;
		}
	}

	private static void onMultiplexedBlockChanged(final int x, final int y, final int z) {
		if (WebLodEngine.wantsBlockChangeHook()) {
			WebLodEngine.onBlockChanged(x, y, z);
		}
		if (installed && hasActiveJvmMods) {
			jsDispatchBridgeBlockChanged(x, y, z);
		}
	}

	private static void onResourceReload(final net.minecraft.server.packs.PackType packType) {
		if (!installed || !hasJvmResourceReloadHooks || packType != net.minecraft.server.packs.PackType.CLIENT_RESOURCES) {
			return;
		}
		jsDispatchResourceReload();
	}

	private static @Nullable Component onChatReceiveEx(final Component content, final java.util.@Nullable UUID senderUuid, final boolean isSystem) {
		if (!installed || !hasJvmChatReceiveHooks || content == null) {
			return null;
		}
		Minecraft mc = Minecraft.getInstance();
		net.minecraft.core.RegistryAccess access = (mc != null && mc.level != null) ? mc.level.registryAccess() : null;
		String plain = content.getString();
		String json = WebModsDynamicTextures.encodeComponentJson(content, access);
		String uuidStr = senderUuid != null ? senderUuid.toString() : "";
		String res = jsDispatchChatReceiveEx(plain, json, uuidStr, isSystem);
		if (res == null) {
			return null;
		}
		if (res.isEmpty()) {
			return ClientPacketListener.WEB_CHAT_CANCEL;
		}
		if (res.equals(plain)) {
			return null;
		}
		return WebModsDynamicTextures.decodePrefixedOrLiteral(res, access);
	}

	private static boolean onCustomPayloadS2C(final Identifier channel, final byte[] data) {
		if (!installed || !hasJvmCustomPayloadS2CHooks || channel == null) {
			return false;
		}
		Int8Array view = Int8Array.copyFromJavaArray(data != null ? data : new byte[0]);
		return jsDispatchClientPacket(channel.toString(), view);
	}

	private static boolean onBlockUseEx(final int x, final int y, final int z, final int handOrd, final int dirOrd,
			final double hitX, final double hitY, final double hitZ) {
		return installed && hasJvmBlockUseHooks
			&& jsDispatchBridgeBlockActionEx("blockUse", x, y, z, handOrd, dirOrd, hitX, hitY, hitZ);
	}

	private static boolean onBlockBreakEx(final int x, final int y, final int z, final int handOrd, final int dirOrd,
			final double hitX, final double hitY, final double hitZ) {
		return installed && hasJvmBlockBreakHooks
			&& jsDispatchBridgeBlockActionEx("blockBreak", x, y, z, handOrd, dirOrd, hitX, hitY, hitZ);
	}

	private static boolean onBlockDestroyEx(final int x, final int y, final int z, final int handOrd, final int dirOrd,
			final double hitX, final double hitY, final double hitZ) {
		return installed && hasJvmDestroyBlockHooks
			&& jsDispatchBridgeBlockActionEx("destroyBlock", x, y, z, handOrd, dirOrd, hitX, hitY, hitZ);
	}

	private static boolean onEntityAttack(final int entityId, final int handOrd) {
		return installed && hasJvmEntityAttackHooks && jsDispatchBridgeEntityAttack(entityId, handOrd);
	}

	private static boolean onEntityInteractEx(final int entityId, final int handOrd,
			final double hitX, final double hitY, final double hitZ) {
		return installed && hasJvmEntityInteractHooks
			&& jsDispatchBridgeEntityInteractEx(entityId, handOrd, hitX, hitY, hitZ);
	}

	private static boolean onContainerInput(final int containerId, final int slotNum, final int buttonNum, final int clickTypeOrd) {
		return installed && hasJvmContainerInputHooks
			&& jsDispatchBridgeContainerInput(containerId, slotNum, buttonNum, clickTypeOrd);
	}

	private static boolean onClientBlockPlace(
			final net.minecraft.world.level.Level level,
			final net.minecraft.world.entity.player.@Nullable Player player,
			final net.minecraft.core.BlockPos pos,
			final net.minecraft.world.level.block.state.BlockState state,
			final net.minecraft.world.InteractionHand hand,
			final net.minecraft.core.Direction face,
			final net.minecraft.world.phys.Vec3 hitPos) {
		if (!installed || !hasJvmBlockPlaceHooks || level == null || !level.isClientSide() || pos == null) {
			return false;
		}
		return jsDispatchBridgeBlockActionEx("blockPlace",
			pos.getX(), pos.getY(), pos.getZ(),
			hand != null ? hand.ordinal() : 0,
			face != null ? face.ordinal() : -1,
			hitPos != null ? hitPos.x : pos.getX() + 0.5,
			hitPos != null ? hitPos.y : pos.getY() + 0.5,
			hitPos != null ? hitPos.z : pos.getZ() + 0.5);
	}

	private static float onBlockBreakSpeed(
			final net.minecraft.world.entity.player.Player player,
			final net.minecraft.world.level.block.state.BlockState state,
			final float baseSpeed) {
		if (!installed || !hasJvmBlockBreakSpeedHooks || state == null) {
			return Float.NaN;
		}
		String blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
		int bx = 0;
		int by = 0;
		int bz = 0;
		Minecraft mc = Minecraft.getInstance();
		if (mc != null && mc.hitResult instanceof net.minecraft.world.phys.BlockHitResult bhr) {
			bx = bhr.getBlockPos().getX();
			by = bhr.getBlockPos().getY();
			bz = bhr.getBlockPos().getZ();
		} else if (player != null) {
			bx = player.blockPosition().getX();
			by = player.blockPosition().getY();
			bz = player.blockPosition().getZ();
		}
		return jsDispatchBlockBreakSpeed(blockId, bx, by, bz, baseSpeed);
	}

	private static @Nullable Component onChatLineRender(final Component content) {
		if (!installed || !hasJvmChatLineHooks || content == null) {
			return null;
		}
		Minecraft mc = Minecraft.getInstance();
		net.minecraft.core.RegistryAccess access = (mc != null && mc.level != null) ? mc.level.registryAccess() : null;
		String plain = content.getString();
		String json = WebModsDynamicTextures.encodeComponentJson(content, access);
		String res = jsDispatchChatLineRender(plain, json);
		if (res == null) {
			return null;
		}
		if (res.isEmpty()) {
			return net.minecraft.client.gui.components.ChatComponent.WEB_CHAT_LINE_CANCEL;
		}
		if (res.equals(plain)) {
			return null;
		}
		return WebModsDynamicTextures.decodePrefixedOrLiteral(res, access);
	}

	private static boolean onParticleAdd(
			final net.minecraft.core.particles.ParticleOptions options,
			final double x, final double y, final double z,
			final double vx, final double vy, final double vz) {
		if (!installed || !hasJvmParticleAddHooks || options == null) {
			return false;
		}
		Identifier key = BuiltInRegistries.PARTICLE_TYPE.getKey(options.getType());
		String pid = key != null ? key.toString() : "";
		return jsDispatchParticleAdd(pid, x, y, z, vx, vy, vz);
	}

	private static void onClientItemCraft(final net.minecraft.world.entity.player.Player player, final ItemStack stack) {
		if (!installed || !hasJvmItemCraftHooks || player == null || !player.level().isClientSide() || stack == null || stack.isEmpty()) {
			return;
		}
		jsDispatchItemEvent("itemCraft", itemIdString(stack), stack.getCount());
	}

	private static void onClientItemSmelt(final net.minecraft.world.entity.player.Player player, final ItemStack stack) {
		if (!installed || !hasJvmItemSmeltHooks || player == null || !player.level().isClientSide() || stack == null || stack.isEmpty()) {
			return;
		}
		jsDispatchItemEvent("itemSmelt", itemIdString(stack), stack.getCount());
	}

	private static boolean onScreenEffectRender(final String effectType) {
		return installed && hasJvmScreenEffectHooks && jsDispatchScreenEffect(effectType != null ? effectType : "");
	}

	private static boolean onBlockUse(final int x, final int y, final int z) {
		return installed && hasJvmBlockUseHooks && jsDispatchBridgeBlockAction("blockUse", x, y, z);
	}

	private static boolean onBlockBreak(final int x, final int y, final int z) {
		return installed && hasJvmBlockBreakHooks && jsDispatchBridgeBlockAction("blockBreak", x, y, z);
	}

	private static boolean onEntityInteract(final int entityId) {
		return installed && hasJvmEntityInteractHooks && jsDispatchBridgeEntityInteract(entityId);
	}

	private static boolean onItemUse() {
		return installed && hasJvmItemUseHooks && jsDispatchBridgeSimpleEvent("itemUse");
	}

	private static void onTooltipRender(final ItemStack stack, final List<Component> lines, final int x, final int y) {
		if (!installed || !hasJvmTooltipHooks || stack == null || lines == null) {
			return;
		}
		boolean empty = stack.isEmpty();
		String itemId = empty ? "minecraft:air" : itemIdString(stack);
		int origSize = lines.size();
		String[] origTexts = new String[origSize];
		String joined = null;
		if (origSize > 0) {
			StringBuilder sb = new StringBuilder(origSize * 24);
			for (int i = 0; i < origSize; i++) {
				if (i > 0) {
					sb.append('\u001F');
				}
				Component c = lines.get(i);
				String txt = c != null ? c.getString() : "";
				origTexts[i] = txt;
				sb.append(txt);
			}
			joined = sb.toString();
		}
		JSObject meta = empty ? null : WebModsWorldBridge.buildTooltipMeta(stack);
		String updated = jsDispatchBridgeTooltip(
			itemId, stack.getCount(), joined, x, y,
			empty ? 0 : stack.getDamageValue(),
			empty ? 0 : stack.getMaxDamage(),
			meta);
		if (updated == null) {
			return;
		}
		String[] parts = updated.isEmpty() ? new String[0] : updated.split("\u001F", -1);
		if (parts.length >= origSize) {
			boolean prefixSame = true;
			for (int i = 0; i < origSize; i++) {
				if (!parts[i].equals(origTexts[i])) {
					prefixSame = false;
					break;
				}
			}
			if (prefixSame) {
				Minecraft mc = Minecraft.getInstance();
				net.minecraft.core.RegistryAccess access = (mc != null && mc.level != null) ? mc.level.registryAccess() : null;
				for (int i = origSize; i < parts.length; i++) {
					lines.add(WebModsDynamicTextures.decodePrefixedOrLiteral(parts[i], access));
				}
				return;
			}
		}
		Minecraft mc = Minecraft.getInstance();
		net.minecraft.core.RegistryAccess access = (mc != null && mc.level != null) ? mc.level.registryAccess() : null;
		List<Component> origCopy = new ArrayList<>(lines);
		lines.clear();
		for (int i = 0; i < parts.length; i++) {
			if (i < origSize && parts[i].equals(origTexts[i])) {
				lines.add(origCopy.get(i));
			} else {
				lines.add(WebModsDynamicTextures.decodePrefixedOrLiteral(parts[i], access));
			}
		}
	}

	private static void onFogSetup(final FogData fog, final float renderDistanceInBlocks) {
		if (!installed || fog == null) {
			return;
		}
		if (WebLodEngine.isEnabled()) {
			WebLodEngine.adjustVanillaFog(fog, renderDistanceInBlocks);
		}
		if (!hasJvmFogSetupHooks) {
			return;
		}
		if (jsDispatchBridgeFogSetup(
				fog.environmentalStart, fog.environmentalEnd, renderDistanceInBlocks,
				fog.renderDistanceStart, fog.renderDistanceEnd, fog.skyEnd, fog.cloudEnd)) {
			float f0 = jsLastFogField(0);
			float f1 = jsLastFogField(1);
			float f2 = jsLastFogField(2);
			float f3 = jsLastFogField(3);
			float f4 = jsLastFogField(4);
			float f5 = jsLastFogField(5);
			if (Float.isFinite(f0)) {
				fog.environmentalStart = f0;
			}
			if (Float.isFinite(f1)) {
				fog.environmentalEnd = f1;
			}
			if (Float.isFinite(f2)) {
				fog.renderDistanceStart = f2;
			}
			if (Float.isFinite(f3)) {
				fog.renderDistanceEnd = f3;
			}
			if (Float.isFinite(f4)) {
				fog.skyEnd = f4;
			}
			if (Float.isFinite(f5)) {
				fog.cloudEnd = f5;
			}
		}
	}

	private static void onEntityLoad(final Entity entity) {
		if (!installed || !hasJvmEntityLoadHooks || entity == null) {
			return;
		}
		jsDispatchBridgeEntityLoad(entity.getId(), WebModsWorldBridge.entityTypeIdString(entity.getType()));
	}

	private static void onEntityUnload(final Entity entity) {
		if (!installed || !hasJvmEntityUnloadHooks || entity == null) {
			return;
		}
		jsDispatchBridgeEntityUnload(entity.getId(), WebModsWorldBridge.entityTypeIdString(entity.getType()));
	}

	private static boolean onSoundPlay(final SoundInstance instance) {
		if (!installed || !hasJvmSoundPlayHooks || instance == null) {
			return false;
		}
		Identifier id = instance.getIdentifier();
		String soundId = id != null ? id.toString() : "minecraft:empty";
		float volume = 1.0F;
		float pitch = 1.0F;
		double x = Double.NaN;
		double y = Double.NaN;
		double z = Double.NaN;
		String sourceName = "MASTER";
		try {
			if (instance.getSound() != null) {
				volume = instance.getVolume();
				pitch = instance.getPitch();
			}
			if (!instance.isRelative()) {
				double sx = instance.getX();
				double sy = instance.getY();
				double sz = instance.getZ();
				if (Double.isFinite(sx) && Double.isFinite(sy) && Double.isFinite(sz)) {
					x = sx;
					y = sy;
					z = sz;
				}
			}
			net.minecraft.sounds.SoundSource src = instance.getSource();
			if (src != null) {
				sourceName = src.name();
			}
		} catch (Throwable ignored) {
		}
		return jsDispatchBridgeSoundPlay(soundId, volume, pitch, x, y, z, sourceName);
	}

	/** Quick check for {@code WebPacks} drag-and-drop routing. */
	public static boolean looksLikeMod(final String filename, final byte[] bytes) {
		try {
			if (ModJarInspector.looksLikeMod(filename, bytes)) {
				return true;
			}
			Minecraft mc = Minecraft.getInstance();
			if (mc != null && mc.gui != null && mc.gui.screen() instanceof ModsScreen) {
				ModJarInspector.ModInfo info = ModJarInspector.inspect(filename, bytes);
				return info.kind == ModJarInspector.ModKind.DATA_ASSET_MOD;
			}
			return false;
		} finally {
			ModJarInspector.clearUnzipCache();
		}
	}

	/** Open the native file picker for {@code .js}, {@code .mcmod.zip}, and {@code .jar} mods. */
	public static void chooseMod(final Runnable afterChange) {
		onChanged = afterChange;
		clickPicker();
	}

	/** Subscribe a live UI listener (such as an open {@link ModsScreen}) to mod/build updates. */
	public static void setOnChanged(final Runnable listener) {
		onChanged = listener;
	}

	/** Unsubscribe a live UI listener if it is still the registered callback. */
	public static void clearOnChanged(final Runnable listener) {
		if (onChanged == listener) {
			onChanged = null;
		}
	}

	/** Returns true when at least one Fabric bytecode JAR is stored in {@code /config/mods}. */
	public static boolean hasFabricMods() {
		if (!scanned) {
			loadPersistedState();
			scanStorage();
		}
		for (InstalledMod m : mods.values()) {
			if (m.isFabricBakeable()) {
				return true;
			}
		}
		return false;
	}

	/** Returns all stored mods sorted alphabetically by display name. */
	public static List<InstalledMod> listMods() {
		if (!scanned) {
			loadPersistedState();
			scanStorage();
		}
		List<InstalledMod> list = new ArrayList<>(mods.values());
		list.sort((a, b) -> {
			int cmp = a.info.name.compareToIgnoreCase(b.info.name);
			return cmp != 0 ? cmp : a.file.compareToIgnoreCase(b.file);
		});
		return list;
	}

	public static String status() {
		return dependencyProgress.isEmpty() ? status : dependencyProgress;
	}

	public static boolean resolvingDependencies() {
		return !dependencyProgress.isEmpty();
	}

	/**
	 * Begin a reference-counted multi-mod batch so resource-pack reloads, IndexedDB flushes,
	 * and UI change notifications are deferred until the outermost {@link #endBatch()} finishes.
	 */
	public static void beginBatch() {
		batchDepth++;
	}

	/**
	 * End a multi-mod batch started by {@link #beginBatch()}. When the outermost batch exits,
	 * applies all deferred mod asset overlay pack changes in a single {@code reloadResourcePacks()}
	 * (or zero reloads if no asset overlays changed), flushes saves once, and notifies UI once.
	 */
	public static void endBatch() {
		if (batchDepth <= 0) {
			batchDepth = 0;
			return;
		}
		batchDepth--;
		if (batchDepth > 0) {
			return;
		}
		if (batchPersistDirty) {
			batchPersistDirty = false;
			savePersistedState();
		}
		List<InstalledMod> deferredMods = new ArrayList<>();
		List<byte[]> deferredBytes = new ArrayList<>();
		if (!batchDeferredJvmMods.isEmpty()) {
			List<Map.Entry<String, byte[]>> rawDeferred = new ArrayList<>(batchDeferredJvmMods.entrySet());
			batchDeferredJvmMods.clear();
			List<ModJarInspector.ModInfo> dInfos = new ArrayList<>(rawDeferred.size());
			for (Map.Entry<String, byte[]> e : rawDeferred) {
				InstalledMod m = mods.get(e.getKey());
				dInfos.add(m != null ? m.info : null);
			}
			List<Integer> dOrder = ModJarInspector.topoSortIndices(dInfos);
			for (int idx : dOrder) {
				if (idx < 0 || idx >= rawDeferred.size()) {
					continue;
				}
				Map.Entry<String, byte[]> entry = rawDeferred.get(idx);
				InstalledMod mod = mods.get(entry.getKey());
				if (mod == null || !mod.enabled || !mod.canRunViaTranslator()) {
					continue;
				}
				byte[] jarBytes = entry.getValue();
				if (jarBytes == null) {
					jarBytes = WebSaves.readFile(DIR + "/" + mod.file);
				}
				entry.setValue(null);
				if (jarBytes == null) {
					continue;
				}
				deferredMods.add(mod);
				deferredBytes.add(jarBytes);
			}
		}
		if (!deferredMods.isEmpty()) {
			runJavaModsBatch(deferredMods, deferredBytes, false);
		}
		if (!batchAddedPacks.isEmpty() || !batchRemovedPacks.isEmpty()) {
			List<String> added = new ArrayList<>(batchAddedPacks);
			List<String> removed = new ArrayList<>(batchRemovedPacks);
			batchAddedPacks.clear();
			batchRemovedPacks.clear();
			applyBatchResourcePackChanges(added, removed);
		}
		if (!deferredMods.isEmpty()) {
			int loadedCount = 0;
			int pendingCount = 0;
			int restartCount = 0;
			InstalledMod lastLoadedMod = null;
			byte[] lastLoadedBytes = null;
			InstalledMod lastRestartMod = null;
			InstalledMod lastFailedMod = null;
			byte[] lastFailedBytes = null;
			for (int i = 0; i < deferredMods.size(); i++) {
				InstalledMod mod = deferredMods.get(i);
				byte[] jarBytes = deferredBytes.get(i);
				if (mod.jvmTranslated) {
					loadedCount++;
					lastLoadedMod = mod;
					lastLoadedBytes = jarBytes;
				} else if ("restart".equals(mod.jvmRuntimeStatus)) {
					restartCount++;
					lastRestartMod = mod;
				} else if (pendingJvmLoads.containsKey(mod.file)) {
					pendingCount++;
				} else if (!isModInBootedProfile(mod.file, mod.info.id)) {
					lastFailedMod = mod;
					lastFailedBytes = jarBytes;
				}
			}
			syncHasJavaModsFlag();
			if (loadedCount == 1 && lastLoadedMod != null) {
				applyJavaModLoadStatus(lastLoadedMod, lastLoadedBytes, suppressToggleToasts);
			} else if (loadedCount > 1) {
				status = "Loaded " + loadedCount + " Java mods";
				if (!suppressToggleToasts) {
					toast("Loaded Java mods", loadedCount + " mods active");
				}
			} else if (restartCount == 1 && lastRestartMod != null) {
				applyJavaModLoadStatus(lastRestartMod, null, suppressToggleToasts);
			} else if (restartCount > 1) {
				status = restartCount + " Java mods ready (reload when done to start them)";
				if (!suppressToggleToasts) {
					toast("Reload to start", restartCount + " mods will start after a reload");
				}
			} else if (pendingCount > 0) {
				status = pendingCount == 1 ? "Loading Java runtime..." : ("Loading Java runtime for " + pendingCount + " mods...");
				if (!suppressToggleToasts) {
					toast("Loading Java mod", "Downloading translator runtime...");
				}
			} else if (lastFailedMod != null) {
				applyJavaModLoadStatus(lastFailedMod, lastFailedBytes, suppressToggleToasts);
			}
			if (loadedCount > 0) {
				dispatchMidWorldCatchUpIfNeeded(Minecraft.getInstance());
			}
			batchNotifyDirty = true;
		}
		ModJarInspector.clearUnzipCache();
		if (batchSavesDirty) {
			batchSavesDirty = false;
			WebSaves.flush();
		}
		if (batchNotifyDirty) {
			batchNotifyDirty = false;
			notifyChanged();
		}
		if (!batchLocalImports.isEmpty()) {
			// An upgrade later in the same drop may have superseded an earlier file.
			List<InstalledMod> imported = new ArrayList<>();
			for (InstalledMod mod : batchLocalImports) {
				if (mods.get(mod.file) == mod) imported.add(mod);
			}
			batchLocalImports.clear();
			if (!imported.isEmpty()) installMissingDependencies(imported);
		}
	}

	enum ImportSource { LOCAL, INTERNAL, MISSING_DEPENDENCY }

	/** Only browser file pickers and window drops should start automatic dependency lookup. */
	public static String acceptLocal(final String filename, final byte[] bytes) {
		return accept(filename, bytes, ImportSource.LOCAL);
	}

	public static String accept(final String filename, final Int8Array data) {
		return accept(filename, data.copyToJavaArray());
	}

	/** Inspect, persist, and activate (when browser-runnable) an uploaded mod or {@code .mrpack} file. */
	public static String accept(final String filename, final byte[] bytes) {
		return accept(filename, bytes, ImportSource.INTERNAL);
	}

	static String accept(final String filename, final byte[] bytes, final ImportSource source) {
		if (!scanned) {
			loadPersistedState();
			scanStorage();
		}
		if (ModJarInspector.looksLikeModpack(filename, bytes)) {
			if (source == ImportSource.MISSING_DEPENDENCY) return "Expected a mod JAR";
			final String packLabel = filename == null || filename.isEmpty() ? "modpack.mrpack" : filename;
			status = "Installing modpack " + packLabel + "...";
			toast("Installing modpack", truncate(packLabel, 72));
			notifyChanged();
			ModrinthClient.installLocalMrpack(packLabel, bytes,
				(label, step, total, loaded, totalBytes) -> {
					status = label == null || label.isEmpty() ? ("Installing " + packLabel + "...") : label;
					notifyChanged();
				},
				(ok, msg) -> {
					status = msg == null || msg.isEmpty()
						? (ok ? ("Installed modpack " + packLabel) : ("Modpack install failed: " + packLabel))
						: msg;
					if (ok) {
						toast("Modpack installed", truncate(status, 92));
					}
					notifyChanged();
				});
			return null;
		}
		ModJarInspector.ModInfo info = ModJarInspector.inspect(filename, bytes);
		if (source == ImportSource.MISSING_DEPENDENCY && info.isJavaScript()) {
			ModJarInspector.clearUnzipCache();
			return "Expected a mod JAR";
		}
		if (info.kind == ModJarInspector.ModKind.INVALID) {
			ModJarInspector.clearUnzipCache();
			status = "Could not add " + filename + ": " + info.compatibilitySummary;
			reportModFailure(filename, "", "Reading mod file", info.compatibilitySummary);
			return info.compatibilitySummary;
		}

		String storedName = ModJarInspector.sanitizeFilename(filename);
		// Detect older installed version(s) of the exact same Fabric/Quilt mod ID so upgrades never leave duplicate JARs colliding
		List<String> supersededFiles = null;
		if (isJvmTranslatableKind(info.kind)
				&& info.id != null && info.id.length() >= 2 && !"unknown".equalsIgnoreCase(info.id)) {
			for (InstalledMod other : mods.values()) {
				if (other != null && !other.file.equals(storedName)
						&& other.info != null && isJvmTranslatableKind(other.info.kind)
						&& info.id.equalsIgnoreCase(other.info.id)) {
					if (supersededFiles == null) {
						supersededFiles = new ArrayList<>(2);
					}
					supersededFiles.add(other.file);
				}
			}
		}

		// Unload prior instance if overwriting an existing mod file.
		InstalledMod existing = mods.get(storedName);
		// A lookup runs asynchronously. Never replace a user's JAR, even if it
		// arrived after the resolver took its snapshot of installed mods.
		if (source == ImportSource.MISSING_DEPENDENCY && (existing != null || supersededFiles != null)) {
			ModJarInspector.clearUnzipCache();
			return "Already installed: " + (existing != null ? storedName : info.name);
		}
		if (existing != null) {
			unloadModRuntime(existing, false);
		}

		try {
			WebSaves.mkdirs(DIR);
			WebSaves.writeFile(DIR + "/" + storedName, bytes);
		} catch (Throwable e) {
			ModJarInspector.clearUnzipCache();
			status = "Could not store " + storedName + " (out of browser space?)";
			reportModFailure(filename, "", "Saving mod", "The browser refused to store this file. Check available space and storage permissions.");
			return "store failed";
		}

		boolean didBatchForSupersede = supersededFiles != null && !supersededFiles.isEmpty();
		if (didBatchForSupersede) {
			beginBatch();
		}
		try {
			boolean nativeLod = isNativeLodInfo(storedName, info);
			boolean enableNow = info.canRunInBrowser() || isJvmTranslatableKind(info.kind) || nativeLod;
			if (enableNow) {
				disabledFiles.remove(storedName);
			} else {
				disabledFiles.add(storedName);
			}
			if (batchDepth > 0) {
				batchPersistDirty = true;
			} else {
				savePersistedState();
			}

			InstalledMod mod = new InstalledMod(storedName, info, bytes.length, enableNow);
			mods.put(storedName, mod);

			if (didBatchForSupersede) {
				retargetModpackModFileReferences(supersededFiles, storedName);
				removeBatch(supersededFiles);
			}

			if (nativeLod) {
				mod.jvmTranslated = true;
				mod.jvmSummary = "Native WasmGC LOD engine";
				mod.runtimeError = "";
				lodExplicitlySetByUser = false;
				syncLodAutoEnable();
				syncHasJavaModsFlag();
				status = info.name + " enabled";
			} else if (info.isJavaScript()) {
				runJsMod(mod, bytes);
				if (mod.runtimeError.isEmpty()) {
					status = "Loaded JS mod: " + info.displayTitle();
					toast("Added JS mod", info.displayTitle());
				} else {
					status = "JS error in " + storedName + ": " + mod.runtimeError;
				}
			} else if (info.kind == ModJarInspector.ModKind.DATA_ASSET_MOD) {
				String extracted = extractModPacksInternal(mod, bytes, true);
				status = "Loaded " + info.displayTitle() + " (" + extracted + ")";
				toast("Added data/asset mod", info.name + ": " + extracted);
			} else if (isJvmTranslatableKind(info.kind)) {
				if (info.canExtractPack() && !shouldDeferExtractedPacks(mod)) {
					extractModPacksInternal(mod, bytes, true);
				}
				if (batchDepth > 0) {
					// Avoid pinning multi-megabyte JAR byte[] copies in WasmGC heap across 75-140 mod packs;
					// endBatch() reads large JARs on demand from TVfs right before activating them.
					batchDeferredJvmMods.put(storedName, bytes.length > 4 * 1024 * 1024 ? null : bytes);
					mod.jvmSummary = "Queued for batch activation...";
				} else {
					runJavaMod(mod, bytes, true);
					applyJavaModLoadStatus(mod, bytes, false);
				}
				syncHasJavaModsFlag();
			} else {
				status = info.name + ": " + info.compatibilitySummary;
				toast("Stored mod archive", info.compatibilitySummary);
			}

			ModrinthClient.bumpInstallRevision();
			ModJarInspector.clearUnzipCache();
			if (batchDepth > 0) {
				batchSavesDirty = true;
				batchNotifyDirty = true;
			} else {
				WebSaves.flush();
				notifyChanged();
			}
			System.out.println("[webmods] added " + storedName + " kind=" + info.kind + " (" + bytes.length + " bytes)");
			if (source == ImportSource.LOCAL && mod.canRunViaTranslator()) {
				if (batchDepth > 0) batchLocalImports.add(mod);
				else installMissingDependencies(List.of(mod));
			}
			return null;
		} finally {
			if (didBatchForSupersede) {
				endBatch();
			}
		}
	}

	/** A single provider index for the entire drop, including aliases and nested JARs. */
	static final class DependencyCheck {
		private static final Pattern MISSING_DEP = Pattern.compile(
			"\\bneeds\\s+([a-z0-9_.-]+),\\s+which is not installed\\b", Pattern.CASE_INSENSITIVE);
		private static final Set<String> SKIPPED_RENDERERS = Set.of("sodium", "indium", "embeddium", "rubidium");
		// Mirrors the loader and runtime IDs in the engine and Modrinth's isBuiltinDependency.
		private static final Set<String> BUILTIN_DEPS = Set.of(
			"minecraft", "java", "fabricloader", "quiltloader", "quiltbase", "modloader", "forge", "neoforge",
			"fml", "javafml", "lowcodefml", "mixinextras", "comllamalad7mixinextras", "comgithubllamalad7mixinextras",
			"spongemixin", "orgspongepoweredmixin", "orgjetbrainsannotations", "comelectronwillnightconfigcore",
			"comelectronwillnightconfigtoml", "orgapachelogginglog4jlog4jcore");

		private Set<String> enabled;
		final Set<String> skippedRenderers = new LinkedHashSet<>();

		private static String key(String id) {
			// The inspector groups all fabric-* IDs for sorting. Only the actual API
			// bundle may satisfy a different module, never an unrelated Fabric mod.
			String alias = id.startsWith("fabric-") || id.startsWith("fabric_") ? id : ModJarInspector.canonicalDepAlias(id);
			return alias.replace("-", "").replace("_", "");
		}

		private static void addProvided(Set<String> ids, ModJarInspector.ModInfo info) {
			ids.add(key(info.id));
			for (String id : info.provides) ids.add(key(id));
			for (String id : info.embeddedIds) ids.add(key(id));
		}

		private static boolean provided(Set<String> ids, String id) {
			if (ids.contains(key(id))) return true;
			return ids.contains("fabricapi") && !id.startsWith("fabric-language-") && !"fabric-permissions-api-v0".equals(id)
				&& ("fabric-api-base".equals(id) || "fabric-renderer-indigo".equals(id) || id.matches("fabric-[a-z0-9-]+-v[0-9]+"));
		}

		List<String> missing(InstalledMod mod, @Nullable List<String> extra) {
			if (isEngineImpossible(mod)) return Collections.emptyList();
			Set<String> candidates = new LinkedHashSet<>(mod.info.depends);
			if (extra != null) candidates.addAll(extra);
			for (String reason : new String[] { mod.jvmRuntimeReason, mod.runtimeError, mod.jvmSummary }) {
				if (reason == null || reason.isEmpty()) continue;
				var matcher = MISSING_DEP.matcher(reason);
				while (matcher.find()) candidates.add(matcher.group(1));
			}
			if (candidates.isEmpty()) return Collections.emptyList();
			if (enabled == null) {
				enabled = new HashSet<>();
				for (InstalledMod installed : mods.values()) {
					if (installed.enabled && !installed.jvmImpossible) addProvided(enabled, installed.info);
				}
			}
			Set<String> self = new HashSet<>();
			addProvided(self, mod.info);
			Set<String> missing = new LinkedHashSet<>();
			for (String raw : candidates) {
				String id = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
				if (id.isEmpty() || BUILTIN_DEPS.contains(key(id)) || id.startsWith("java-") || id.startsWith("openjdk")
						|| id.startsWith("org_jetbrains_kotlin")) continue;
				if (SKIPPED_RENDERERS.contains(id)) {
					skippedRenderers.add(id);
				} else if (!provided(self, id) && !provided(enabled, id)) {
					missing.add(id);
				}
			}
			return new ArrayList<>(missing);
		}
	}

	/** Disabled providers still need action, even when the engine has not started yet. */
	public static List<String> getMissingExternalDepIds(final InstalledMod mod) {
		return new DependencyCheck().missing(mod, null);
	}

	static void installMissingDependencies(List<InstalledMod> targets) {
		ModrinthClient.resolveAndInstallMissingDependencies(targets, null,
			(label, step, total, loaded, totalBytes) -> {
				boolean starting = !resolvingDependencies();
				dependencyProgress = label == null || label.isEmpty() ? "Checking dependencies..." : label;
				if (totalBytes > 0) dependencyProgress += " (" + Math.min(100L, 100L * loaded / totalBytes) + "%)";
				// The screen reads status each frame. Avoid rescanning mods on every byte update.
				if (starting) notifyChanged();
			},
			(ok, message) -> {
				boolean cleared = !ModrinthClient.isInstallInProgress() && !dependencyProgress.isEmpty();
				if (cleared) dependencyProgress = "";
				if (message == null || message.isEmpty()) {
					if (cleared) notifyChanged();
					return; // Self-contained import, keep the normal import status.
				}
				status = message;
				toast(ok ? "Mod dependencies" : "Check mod dependencies", truncate(message, 110));
				notifyChanged();
			});
	}

	/**
	 * Resolves all installed toggleable required transitive dependency filenames ({@code mod.file})
	 * for {@code filename} in topological activation order (excluding {@code filename} itself).
	 */
	public static Set<String> getInstalledRequiredDepKeys(final String filename) {
		if (filename == null || filename.isEmpty() || mods.isEmpty()) {
			return Collections.emptySet();
		}
		InstalledMod target = mods.get(filename);
		if (target == null) {
			return Collections.emptySet();
		}
		List<InstalledMod> candidates = new ArrayList<>(mods.size());
		List<ModJarInspector.ModInfo> infos = new ArrayList<>(mods.size());
		int targetIdx = -1;
		for (InstalledMod m : mods.values()) {
			if (m == null) {
				continue;
			}
			boolean isTarget = filename.equals(m.file);
			if (!isTarget && !m.isToggleable()) {
				continue;
			}
			if (isTarget) {
				targetIdx = candidates.size();
			}
			candidates.add(m);
			infos.add(m.info);
		}
		if (targetIdx < 0) {
			return Collections.emptySet();
		}
		List<Integer> depIndices = ModJarInspector.resolveTransitiveRequiredDepIndices(infos, targetIdx);
		if (depIndices.isEmpty()) {
			return Collections.emptySet();
		}
		Set<String> result = new LinkedHashSet<>(depIndices.size());
		for (int idx : depIndices) {
			if (idx >= 0 && idx < candidates.size()) {
				InstalledMod dep = candidates.get(idx);
				if (dep != null && !filename.equals(dep.file) && dep.isToggleable()) {
					result.add(dep.file);
				}
			}
		}
		return result;
	}

	/** Alias for {@link #getInstalledRequiredDepKeys(String)}. */
	public static Set<String> resolveInstalledRequiredDeps(final String filename) {
		return getInstalledRequiredDepKeys(filename);
	}

	/** Enable or disable an installed browser-runnable or Fabric auto-build mod. Returns true if state changed. */
	public static boolean setEnabled(final String filename, final boolean enabled) {
		if (enabled) {
			InstalledMod target = mods.get(filename);
			if (target == null) {
				return false;
			}
			if (!target.isToggleable()) {
				status = target.info.name + " " + target.info.kind.badge() + ": " + target.info.compatibilitySummary;
				return false;
			}
			Set<String> deps = getInstalledRequiredDepKeys(filename);
			List<String> disabledDeps = null;
			for (String depFile : deps) {
				InstalledMod depMod = mods.get(depFile);
				if (depMod != null && depMod.isToggleable() && !depMod.enabled) {
					if (disabledDeps == null) {
						disabledDeps = new ArrayList<>(deps.size());
					}
					disabledDeps.add(depFile);
				}
			}
			if (disabledDeps != null && !disabledDeps.isEmpty()) {
				boolean anyChanged = false;
				beginBatch();
				try {
					for (String depFile : disabledDeps) {
						if (setEnabledSingle(depFile, true)) {
							anyChanged = true;
						}
					}
					if (setEnabledSingle(filename, true)) {
						anyChanged = true;
					}
					if (anyChanged) {
						batchPersistDirty = true;
						batchSavesDirty = true;
						batchNotifyDirty = true;
					}
				} finally {
					endBatch();
				}
				return anyChanged;
			}
		}
		return setEnabledSingle(filename, enabled);
	}

	private static boolean setEnabledSingle(final String filename, final boolean enabled) {
		InstalledMod mod = mods.get(filename);
		if (mod == null) {
			return false;
		}
		if (!mod.isToggleable()) {
			status = mod.info.name + " " + mod.info.kind.badge() + ": " + mod.info.compatibilitySummary;
			return false;
		}
		if (mod.enabled == enabled) {
			return false;
		}
		mod.enabled = enabled;
		boolean persistState = !transientToggleMode;
		if (isNativeLodMod(mod)) {
			if (enabled) {
				if (persistState) disabledFiles.remove(filename);
				mod.jvmTranslated = true;
				mod.jvmSummary = "Native WasmGC LOD engine";
				mod.runtimeError = "";
				status = mod.info.name + " enabled";
			} else {
				if (persistState) disabledFiles.add(filename);
				unloadModRuntime(mod, true);
				status = "Disabled " + mod.info.name;
			}
			lodExplicitlySetByUser = false;
			syncLodAutoEnable();
			syncHasJavaModsFlag();
			if (batchDepth > 0) {
				if (persistState) {
					batchPersistDirty = true;
					batchSavesDirty = true;
				}
				batchNotifyDirty = true;
			} else {
				ModJarInspector.clearUnzipCache();
				if (persistState) {
					savePersistedState();
					WebSaves.flush();
				}
				notifyChanged();
			}
			return true;
		}
		if (mod.canRunViaTranslator()) {
			if (enabled) {
				if (persistState) disabledFiles.remove(filename);
				byte[] bytes = WebSaves.readFile(DIR + "/" + filename);
				if (bytes != null) {
					if (mod.info.canExtractPack() && !shouldDeferExtractedPacks(mod)) {
						extractModPacksInternal(mod, bytes, true);
					}
					if (batchDepth > 0) {
						batchDeferredJvmMods.put(filename, bytes.length > 4 * 1024 * 1024 ? null : bytes);
						mod.jvmSummary = "Queued for batch activation...";
					} else {
						runJavaMod(mod, bytes, true);
						applyJavaModLoadStatus(mod, bytes, true);
					}
				} else {
					status = "Could not read " + filename + " from browser storage.";
				}
			} else {
				if (persistState) disabledFiles.add(filename);
				unloadModRuntime(mod, true);
				if (persistState && (isBuilderConnected() || isModInBootedProfile(filename, mod.info.id))) {
					status = "Disabled " + mod.info.name + " - updating engine...";
					builderActive = true;
					jsRemoveFabricJar(filename);
				} else {
					status = "Disabled " + mod.info.name;
				}
			}
			syncHasJavaModsFlag();
			if (batchDepth > 0) {
				if (persistState) {
					batchPersistDirty = true;
					batchSavesDirty = true;
				}
				batchNotifyDirty = true;
			} else {
				ModJarInspector.clearUnzipCache();
				if (persistState) {
					savePersistedState();
					WebSaves.flush();
				}
				notifyChanged();
			}
			return true;
		}
		if (enabled) {
			if (persistState) disabledFiles.remove(filename);
			byte[] bytes = WebSaves.readFile(DIR + "/" + filename);
			if (bytes != null) {
				if (mod.info.isJavaScript()) {
					runJsMod(mod, bytes);
					status = mod.runtimeError.isEmpty()
						? "Enabled JS mod: " + mod.info.displayTitle()
						: "JS error in " + mod.file + ": " + mod.runtimeError;
				} else if (mod.info.kind == ModJarInspector.ModKind.DATA_ASSET_MOD) {
					String summary = extractModPacksInternal(mod, bytes, true);
					status = "Enabled " + mod.info.name + " (" + summary + ")";
				}
			}
		} else {
			if (persistState) disabledFiles.add(filename);
			unloadModRuntime(mod, true);
			status = "Disabled " + mod.info.name;
		}
		if (batchDepth > 0) {
			if (persistState) {
				batchPersistDirty = true;
				batchSavesDirty = true;
			}
			batchNotifyDirty = true;
		} else {
			ModJarInspector.clearUnzipCache();
			if (persistState) {
				savePersistedState();
				WebSaves.flush();
			}
			notifyChanged();
		}
		return true;
	}

	/**
	 * Apply a map of desired {@code filename -> enabled} states in a single batched commit.
	 * Automatically enables any installed required transitive dependencies of enabled mods in
	 * topological order. Returns the number of mods whose state actually changed.
	 */
	public static int applyEnabledChanges(final Map<String, Boolean> desiredStates) {
		return applyEnabledChangesInternal(desiredStates, false);
	}

	/**
	 * Crash-safe session-only variant of {@link #applyEnabledChanges(Map)} used for per-world / LAN
	 * runtime mod overrides: applies runtime enable/disable toggles in ONE atomic batch WITHOUT
	 * mutating {@code disabledFiles} or writing {@code /config/mods/state.txt}.
	 */
	public static int applyEnabledChangesTransient(final Map<String, Boolean> desiredStates) {
		return applyEnabledChangesInternal(desiredStates, true);
	}

	private static int applyEnabledChangesInternal(final Map<String, Boolean> desiredStates, final boolean transientOnly) {
		if (desiredStates == null || desiredStates.isEmpty()) {
			return 0;
		}
		// Expand desired states so every mod being enabled also enables its installed required deps first
		Map<String, Boolean> expanded = new LinkedHashMap<>(desiredStates.size() * 2);
		for (Map.Entry<String, Boolean> entry : desiredStates.entrySet()) {
			String file = entry.getKey();
			Boolean want = entry.getValue();
			if (file == null || want == null) {
				continue;
			}
			if (want.booleanValue()) {
				for (String depFile : getInstalledRequiredDepKeys(file)) {
					expanded.put(depFile, Boolean.TRUE);
				}
				expanded.put(file, Boolean.TRUE);
			} else if (!Boolean.TRUE.equals(expanded.get(file))) {
				expanded.put(file, Boolean.FALSE);
			}
		}
		// Ensure deps required by any enabled mod stay ON even if an earlier entry disabled them
		for (Map.Entry<String, Boolean> entry : desiredStates.entrySet()) {
			String file = entry.getKey();
			if (file != null && Boolean.TRUE.equals(entry.getValue())) {
				for (String depFile : getInstalledRequiredDepKeys(file)) {
					expanded.put(depFile, Boolean.TRUE);
				}
			}
		}
		int pendingDiffs = 0;
		for (Map.Entry<String, Boolean> entry : expanded.entrySet()) {
			String file = entry.getKey();
			Boolean want = entry.getValue();
			if (file == null || want == null) {
				continue;
			}
			InstalledMod mod = mods.get(file);
			if (mod != null && mod.isToggleable() && mod.enabled != want.booleanValue()) {
				pendingDiffs++;
			}
		}
		if (pendingDiffs == 0) {
			return 0;
		}
		int changed = 0;
		boolean prevSuppress = suppressToggleToasts;
		boolean prevTransient = transientToggleMode;
		suppressToggleToasts = true;
		transientToggleMode = transientOnly;
		beginBatch();
		try {
			for (Map.Entry<String, Boolean> entry : expanded.entrySet()) {
				String file = entry.getKey();
				Boolean want = entry.getValue();
				if (file == null || want == null) {
					continue;
				}
				if (setEnabledSingle(file, want.booleanValue())) {
					changed++;
				}
			}
			if (changed > 0) {
				if (!transientOnly) {
					batchPersistDirty = true;
					batchSavesDirty = true;
				}
				batchNotifyDirty = true;
			}
		} finally {
			try {
				endBatch();
			} finally {
				suppressToggleToasts = prevSuppress;
				transientToggleMode = prevTransient;
			}
		}
		return changed;
	}

	/** Bulk enable or disable multiple installed mods in a single batched reload/flush. */
	public static int setEnabledBatch(final Collection<String> filenames, final boolean enabled) {
		if (filenames == null || filenames.isEmpty()) {
			return 0;
		}
		int changed = 0;
		beginBatch();
		try {
			for (String f : filenames) {
				if (setEnabled(f, enabled)) {
					changed++;
				}
			}
			if (changed > 0) {
				batchPersistDirty = true;
				batchSavesDirty = true;
				batchNotifyDirty = true;
			}
		} finally {
			endBatch();
		}
		if (changed > 0) {
			status = (enabled ? "Enabled " : "Disabled ") + changed + (changed == 1 ? " mod" : " mods");
		}
		return changed;
	}

	/** Bulk enable multiple installed mods in a single batched reload/flush. */
	public static int enableModsBatch(final Collection<String> filenames) {
		return setEnabledBatch(filenames, true);
	}

	/**
	 * Apply staged mod removals and staged enable/disable changes together inside ONE atomic batch
	 * (single storage write, single translator/bridge unload pass, single resource-pack reload,
	 * single IndexedDB flush, single UI update).
	 */
	public static int applyPendingChanges(final Collection<String> removals, final Map<String, Boolean> enabledChanges) {
		return applyPendingChanges(removals, enabledChanges, null);
	}

	/**
	 * Apply staged modpack removals, mod removals, and enable/disable changes together inside ONE
	 * atomic batch (single storage write, single translator/bridge unload pass, single resource-pack
	 * reload, single IndexedDB flush, single UI update).
	 */
	public static int applyPendingChanges(
			final Collection<String> removals,
			final Map<String, Boolean> enabledChanges,
			final @Nullable Collection<String> modpackIdsToRemove) {
		boolean hasPackRemovals = modpackIdsToRemove != null && !modpackIdsToRemove.isEmpty();
		boolean hasRemovals = removals != null && !removals.isEmpty();
		boolean hasToggles = enabledChanges != null && !enabledChanges.isEmpty();
		if (!hasPackRemovals && !hasRemovals && !hasToggles) {
			return 0;
		}
		int removedPacksCount = 0;
		int removedCount = 0;
		int toggledCount = 0;
		Set<String> removedSet = new LinkedHashSet<>();
		boolean prevSuppress = suppressToggleToasts;
		suppressToggleToasts = true;
		beginBatch();
		try {
			if (hasPackRemovals) {
				removedPacksCount = removeModpacksInternal(modpackIdsToRemove);
			}
			if (hasRemovals) {
				for (String f : removals) {
					if (f != null && !f.isEmpty()) {
						removedSet.add(f);
					}
				}
				removedCount = removeBatch(removedSet);
			}
			if (hasToggles) {
				Map<String, Boolean> filtered = new LinkedHashMap<>();
				for (Map.Entry<String, Boolean> e : enabledChanges.entrySet()) {
					if (e.getKey() != null && e.getValue() != null && !removedSet.contains(e.getKey())) {
						filtered.put(e.getKey(), e.getValue());
					}
				}
				if (!filtered.isEmpty()) {
					toggledCount = applyEnabledChanges(filtered);
				}
			}
		} finally {
			try {
				endBatch();
			} finally {
				suppressToggleToasts = prevSuppress;
			}
		}
		if (removedPacksCount > 0) {
			status = "Removed " + removedPacksCount + (removedPacksCount == 1 ? " modpack" : " modpacks")
				+ (removedCount > 0 ? (" (" + removedCount + (removedCount == 1 ? " mod)" : " mods)")) : "");
		} else if (removedCount > 0 && toggledCount > 0) {
			status = "Removed " + removedCount + (removedCount == 1 ? " mod" : " mods")
				+ " and updated " + toggledCount + (toggledCount == 1 ? " mod" : " mods");
		} else if (removedCount > 0) {
			status = "Removed " + removedCount + (removedCount == 1 ? " mod" : " mods");
		} else if (toggledCount > 0) {
			status = "Updated " + toggledCount + (toggledCount == 1 ? " mod" : " mods");
		}
		return removedPacksCount + removedCount + toggledCount;
	}

	private static int removeModpacksInternal(final Collection<String> packIdsOrSlugs) {
		ensureModpacksLoaded();
		if (packIdsOrSlugs == null || packIdsOrSlugs.isEmpty() || modpacks.isEmpty()) {
			return 0;
		}
		Set<String> keysToRemove = new LinkedHashSet<>();
		List<InstalledModpack> packsToRemove = new ArrayList<>();
		for (String idOrSlug : packIdsOrSlugs) {
			if (idOrSlug == null || idOrSlug.isEmpty()) continue;
			String needle = idOrSlug.toLowerCase(Locale.ROOT);
			for (Map.Entry<String, InstalledModpack> e : modpacks.entrySet()) {
				InstalledModpack p = e.getValue();
				if (e.getKey().equals(needle) || p.id.equalsIgnoreCase(idOrSlug)
						|| p.slug.equalsIgnoreCase(idOrSlug) || p.key().equalsIgnoreCase(idOrSlug)) {
					if (keysToRemove.add(e.getKey())) {
						packsToRemove.add(p);
					}
				}
			}
		}
		if (packsToRemove.isEmpty()) {
			return 0;
		}
		// Compute resourcepacks/datapacks still referenced by remaining modpacks so shared packs stay intact
		Set<String> keptRps = new HashSet<>();
		Set<String> keptDps = new HashSet<>();
		for (Map.Entry<String, InstalledModpack> e : modpacks.entrySet()) {
			if (keysToRemove.contains(e.getKey())) continue;
			InstalledModpack keep = e.getValue();
			for (String rp : keep.resourcePacks) keptRps.add(rp.toLowerCase(Locale.ROOT));
			for (String dp : keep.dataPacks) keptDps.add(dp.toLowerCase(Locale.ROOT));
		}
		List<String> forgetIds = new ArrayList<>();
		List<String> forgetFiles = new ArrayList<>();
		for (String k : keysToRemove) {
			modpacks.remove(k);
		}
		for (InstalledModpack p : packsToRemove) {
			if (!p.id.isEmpty()) forgetIds.add(p.id);
			if (!p.slug.isEmpty()) forgetIds.add(p.slug);
			if (!p.filename.isEmpty()) forgetFiles.add(p.filename);
			for (String rp : p.resourcePacks) {
				if (rp != null && !rp.isEmpty() && !keptRps.contains(rp.toLowerCase(Locale.ROOT)) && isSafePackName(rp)) {
					new File(RESOURCEPACKS_DIR + "/" + rp).delete();
					removeResourcePackFromRepo("file/" + rp);
				}
			}
			for (String dp : p.dataPacks) {
				if (dp != null && !dp.isEmpty() && !keptDps.contains(dp.toLowerCase(Locale.ROOT)) && isSafePackName(dp)) {
					new File(DATAPACKS_DIR + "/" + dp).delete();
				}
			}
		}
		modpacksDirty = true;
		ModrinthClient.forgetInstalledBatch(forgetIds, forgetFiles);
		batchPersistDirty = true;
		batchSavesDirty = true;
		batchNotifyDirty = true;
		return packsToRemove.size();
	}

	/**
	 * Bulk remove multiple installed mods in ONE atomic pass (single translator/bridge unload,
	 * single resource-pack reload, single Modrinth state update, single IndexedDB flush).
	 */
	public static int removeBatch(final Collection<String> filenames) {
		if (filenames == null || filenames.isEmpty()) {
			return 0;
		}
		if (!scanned) {
			loadPersistedState();
			scanStorage();
		}
		List<InstalledMod> toRemove = new ArrayList<>();
		Set<String> seenFiles = new LinkedHashSet<>();
		for (String f : filenames) {
			if (!storedModFilename(f) || !seenFiles.add(f)) {
				continue;
			}
			InstalledMod m = mods.get(f);
			toRemove.add(m != null ? m : unreadableMod(f, STORED_MOD_ERROR));
		}
		if (toRemove.isEmpty()) {
			return 0;
		}
		List<String> removedFiles = new ArrayList<>(toRemove.size());
		List<String> removedModIds = new ArrayList<>(toRemove.size());
		Set<String> jvmKeysToUnload = new LinkedHashSet<>();
		List<String> fabricFilesForBuilder = new ArrayList<>();
		boolean anyRuntimeChanged = false;
		boolean anyNativeLodRemoved = false;

		beginBatch();
		try {
			for (InstalledMod mod : toRemove) {
				String fn = mod.file;
				String modId = mod.info != null && mod.info.id != null ? mod.info.id : "";
				mods.remove(fn);
				deleteModFile(fn);
				removedFiles.add(fn);
				if (!modId.isEmpty()) {
					removedModIds.add(modId);
				}

				if ((mod.info != null && mod.info.isJavaScript()) || runningJsFiles.contains(fn)) {
					jsUnloadModQuiet(fn);
					mod.jsRunning = false;
					runningJsFiles.remove(fn);
					anyRuntimeChanged = true;
				}
				boolean nativeLod = isNativeLodMod(mod);
				if (mod.canRunViaTranslator() || nativeLod || runningJvmFiles.contains(fn)) {
					if (nativeLod) {
						anyNativeLodRemoved = true;
					} else {
						jvmKeysToUnload.add(fn);
						if (!modId.isEmpty()) {
							jvmKeysToUnload.add(modId);
						}
					}
					clearJvmFields(mod);
					runningJvmFiles.remove(fn);
					anyRuntimeChanged = true;
				}
				if (mod.isFabricBakeable() && (isBuilderConnected() || isModInBootedProfile(fn, modId))) {
					fabricFilesForBuilder.add(fn);
				}

				if (mod.extractedResourcePack != null) {
					String rpId = "file/" + mod.extractedResourcePack;
					new File(RESOURCEPACKS_DIR + "/" + mod.extractedResourcePack).delete();
					mod.extractedResourcePack = null;
					removeResourcePackFromRepo(rpId);
				}
				String legacyRpName = legacyResourcePackFileName(fn);
				File legacyRpFile = new File(RESOURCEPACKS_DIR + "/" + legacyRpName);
				if (legacyRpFile.exists()) {
					legacyRpFile.delete();
					removeResourcePackFromRepo("file/" + legacyRpName);
				}
				if (mod.extractedDataPack != null) {
					new File(DATAPACKS_DIR + "/" + mod.extractedDataPack).delete();
					mod.extractedDataPack = null;
				}
			}

			if (!jvmKeysToUnload.isEmpty()) {
				jsUnloadJavaModsBatch(toJsonStringArray(jvmKeysToUnload));
			}
			if (anyNativeLodRemoved) {
				lodExplicitlySetByUser = false;
			}
			if (anyRuntimeChanged) {
				refreshJvmHookFlags();
			} else if (anyNativeLodRemoved) {
				syncLodAutoEnable();
			}
			syncHasJavaModsFlag();
			pruneEmptyModpacks(removedModIds, removedFiles);
			ModrinthClient.forgetInstalledBatch(removedModIds, removedFiles);

			batchPersistDirty = true;
			batchSavesDirty = true;
			batchNotifyDirty = true;
		} finally {
			endBatch();
		}

		if (!fabricFilesForBuilder.isEmpty()) {
			builderActive = true;
			jsRemoveFabricJarsBatch(toJsonStringArray(fabricFilesForBuilder));
		}
		int removed = toRemove.size();
		status = "Removed " + removed + (removed == 1 ? " mod" : " mods");
		System.out.println("[webmods] batch-removed " + removed + " mod(s)");
		return removed;
	}

	private static String toJsonStringArray(final Collection<String> items) {
		JsonArray arr = new JsonArray();
		if (items != null) {
			for (String s : items) {
				if (s != null && !s.isEmpty()) {
					arr.add(s);
				}
			}
		}
		return arr.toString();
	}

	private static void retargetModpackModFileReferences(final Collection<String> oldFiles, final String newFile) {
		if (oldFiles == null || oldFiles.isEmpty() || newFile == null || newFile.isEmpty()) {
			return;
		}
		ensureModpacksLoaded();
		if (modpacks.isEmpty()) {
			return;
		}
		Set<String> oldLow = new HashSet<>(oldFiles.size());
		for (String f : oldFiles) {
			if (f != null && !f.isEmpty()) {
				oldLow.add(f.toLowerCase(Locale.ROOT));
			}
		}
		boolean anyUpdated = false;
		for (Map.Entry<String, InstalledModpack> e : modpacks.entrySet()) {
			InstalledModpack pack = e.getValue();
			if (pack == null || pack.modFiles.isEmpty()) {
				continue;
			}
			boolean hit = false;
			for (String mf : pack.modFiles) {
				if (mf != null && oldLow.contains(mf.toLowerCase(Locale.ROOT))) {
					hit = true;
					break;
				}
			}
			if (!hit) {
				continue;
			}
			List<String> updated = new ArrayList<>(pack.modFiles.size());
			Set<String> seenLow = new HashSet<>(pack.modFiles.size());
			for (String mf : pack.modFiles) {
				if (mf == null || mf.isEmpty()) {
					continue;
				}
				String candidate = oldLow.contains(mf.toLowerCase(Locale.ROOT)) ? newFile : mf;
				if (seenLow.add(candidate.toLowerCase(Locale.ROOT))) {
					updated.add(candidate);
				}
			}
			e.setValue(new InstalledModpack(
				pack.id, pack.slug, pack.name, pack.version, pack.filename,
				pack.mcVersion, pack.loader, updated, pack.resourcePacks, pack.dataPacks));
			anyUpdated = true;
		}
		if (anyUpdated) {
			modpacksDirty = true;
			if (batchDepth > 0) {
				batchPersistDirty = true;
				batchSavesDirty = true;
			}
		}
	}

	private static void pruneEmptyModpacks(final List<String> extraForgetIds, final List<String> extraForgetFiles) {
		ensureModpacksLoaded();
		if (modpacks.isEmpty()) {
			return;
		}
		List<String> toDeleteKeys = new ArrayList<>();
		for (Map.Entry<String, InstalledModpack> e : modpacks.entrySet()) {
			InstalledModpack pack = e.getValue();
			if (pack == null || pack.modFiles.isEmpty()) {
				continue;
			}
			boolean anyStillInstalled = false;
			for (String mf : pack.modFiles) {
				if (mods.containsKey(mf)) {
					anyStillInstalled = true;
					break;
				}
			}
			if (!anyStillInstalled) {
				toDeleteKeys.add(e.getKey());
				if (!pack.id.isEmpty()) extraForgetIds.add(pack.id);
				if (!pack.slug.isEmpty()) extraForgetIds.add(pack.slug);
				if (!pack.filename.isEmpty()) extraForgetFiles.add(pack.filename);
			}
		}
		if (!toDeleteKeys.isEmpty()) {
			for (String k : toDeleteKeys) {
				modpacks.remove(k);
			}
			modpacksDirty = true;
		}
	}

	/** Queue a resource pack ID for activation inside an active batch (or activate immediately if not batched). */
	public static void queueBatchResourcePack(final String packId) {
		if (packId == null || packId.isEmpty()) {
			return;
		}
		activateResourcePackInRepo(packId);
	}

	/** Return all tracked installed modpacks from {@code /config/mods/modpacks.json}. */
	public static List<InstalledModpack> listModpacks() {
		ensureModpacksLoaded();
		return new ArrayList<>(modpacks.values());
	}

	/** Find a tracked installed modpack by id, slug, or canonical key, or null if not installed. */
	@Nullable
	public static InstalledModpack findInstalledModpack(final String idOrSlug) {
		if (idOrSlug == null || idOrSlug.isEmpty()) {
			return null;
		}
		ensureModpacksLoaded();
		String needle = idOrSlug.toLowerCase(Locale.ROOT);
		InstalledModpack exact = modpacks.get(needle);
		if (exact != null) {
			return exact;
		}
		for (InstalledModpack p : modpacks.values()) {
			if (p != null && (p.id.equalsIgnoreCase(idOrSlug) || p.slug.equalsIgnoreCase(idOrSlug)
					|| p.key().equalsIgnoreCase(idOrSlug))) {
				return p;
			}
		}
		return null;
	}

	/**
	 * When upgrading or reinstalling an already-installed modpack, return previously tracked mod
	 * filenames that are NOT in {@code nextModFiles} and NOT referenced by any OTHER installed modpack.
	 */
	public static List<String> getExclusiveObsoleteModpackFiles(
			final @Nullable InstalledModpack previousPack,
			final Collection<String> nextModFiles) {
		if (previousPack == null || previousPack.modFiles.isEmpty()) {
			return Collections.emptyList();
		}
		ensureModpacksLoaded();
		Set<String> keepLow = new HashSet<>();
		if (nextModFiles != null) {
			for (String nf : nextModFiles) {
				if (nf != null && !nf.isEmpty()) {
					keepLow.add(nf.toLowerCase(Locale.ROOT));
				}
			}
		}
		String prevKeyLow = previousPack.key().toLowerCase(Locale.ROOT);
		for (Map.Entry<String, InstalledModpack> e : modpacks.entrySet()) {
			InstalledModpack other = e.getValue();
			if (other == null || e.getKey().equals(prevKeyLow) || other.key().equalsIgnoreCase(prevKeyLow)) {
				continue;
			}
			for (String mf : other.modFiles) {
				if (mf != null && !mf.isEmpty()) {
					keepLow.add(mf.toLowerCase(Locale.ROOT));
				}
			}
		}
		List<String> obsolete = new ArrayList<>();
		for (String oldMf : previousPack.modFiles) {
			if (oldMf != null && mods.containsKey(oldMf) && !keepLow.contains(oldMf.toLowerCase(Locale.ROOT))) {
				obsolete.add(oldMf);
			}
		}
		return obsolete;
	}

	/**
	 * Remove obsolete resourcepacks and datapacks from a superseded modpack version while preserving
	 * any pack still present in the new version or referenced by another installed modpack.
	 */
	public static void cleanupObsoleteModpackPacks(
			final @Nullable InstalledModpack previousPack,
			final Collection<String> nextRps,
			final Collection<String> nextDps) {
		if (previousPack == null || (previousPack.resourcePacks.isEmpty() && previousPack.dataPacks.isEmpty())) {
			return;
		}
		ensureModpacksLoaded();
		Set<String> keepRps = new HashSet<>();
		Set<String> keepDps = new HashSet<>();
		if (nextRps != null) {
			for (String rp : nextRps) if (rp != null) keepRps.add(rp.toLowerCase(Locale.ROOT));
		}
		if (nextDps != null) {
			for (String dp : nextDps) if (dp != null) keepDps.add(dp.toLowerCase(Locale.ROOT));
		}
		String prevKeyLow = previousPack.key().toLowerCase(Locale.ROOT);
		for (Map.Entry<String, InstalledModpack> e : modpacks.entrySet()) {
			InstalledModpack other = e.getValue();
			if (other == null || e.getKey().equals(prevKeyLow) || other.key().equalsIgnoreCase(prevKeyLow)) {
				continue;
			}
			for (String rp : other.resourcePacks) if (rp != null) keepRps.add(rp.toLowerCase(Locale.ROOT));
			for (String dp : other.dataPacks) if (dp != null) keepDps.add(dp.toLowerCase(Locale.ROOT));
		}
		for (String oldRp : previousPack.resourcePacks) {
			if (oldRp != null && !oldRp.isEmpty() && !keepRps.contains(oldRp.toLowerCase(Locale.ROOT)) && isSafePackName(oldRp)) {
				new File(RESOURCEPACKS_DIR + "/" + oldRp).delete();
				removeResourcePackFromRepo("file/" + oldRp);
			}
		}
		for (String oldDp : previousPack.dataPacks) {
			if (oldDp != null && !oldDp.isEmpty() && !keepDps.contains(oldDp.toLowerCase(Locale.ROOT)) && isSafePackName(oldDp)) {
				new File(DATAPACKS_DIR + "/" + oldDp).delete();
			}
		}
	}

	/** Record or update an installed {@code .mrpack} modpack in {@code /config/mods/modpacks.json}. */
	public static void recordInstalledModpack(
			final String id,
			final String slug,
			final String name,
			final String version,
			final String filename,
			final String mcVersion,
			final String loader,
			final List<String> modFiles) {
		recordInstalledModpack(id, slug, name, version, filename, mcVersion, loader, modFiles, Collections.emptyList(), Collections.emptyList());
	}

	/** Record or update an installed {@code .mrpack} modpack (including its resourcepacks &amp; datapacks). */
	public static void recordInstalledModpack(
			final String id,
			final String slug,
			final String name,
			final String version,
			final String filename,
			final String mcVersion,
			final String loader,
			final List<String> modFiles,
			final List<String> resourcePacks,
			final List<String> dataPacks) {
		ensureModpacksLoaded();
		String key = (id != null && !id.isEmpty()) ? id
			: ((slug != null && !slug.isEmpty()) ? slug : (filename != null && !filename.isEmpty() ? filename : name));
		if (key == null || key.isEmpty()) {
			return;
		}
		InstalledModpack pack = new InstalledModpack(id, slug, name, version, filename, mcVersion, loader, modFiles, resourcePacks, dataPacks);
		modpacks.put(key.toLowerCase(Locale.ROOT), pack);
		modpacksDirty = true;
		if (batchDepth > 0) {
			batchPersistDirty = true;
			batchSavesDirty = true;
			batchNotifyDirty = true;
		} else {
			saveModpacksState();
			WebSaves.flush();
			notifyChanged();
		}
	}

	/**
	 * Return currently installed mod filenames that belong EXCLUSIVELY to {@code packIdOrSlug}
	 * (i.e. NOT referenced by any other installed modpack), so removing a modpack never breaks
	 * mods shared with another installed pack.
	 */
	public static List<String> getExclusiveModpackFiles(final String packIdOrSlug) {
		if (packIdOrSlug == null || packIdOrSlug.isEmpty()) {
			return Collections.emptyList();
		}
		if (!scanned) {
			loadPersistedState();
			scanStorage();
		}
		ensureModpacksLoaded();
		String needle = packIdOrSlug.toLowerCase(Locale.ROOT);
		String targetKey = null;
		InstalledModpack target = null;
		for (Map.Entry<String, InstalledModpack> e : modpacks.entrySet()) {
			InstalledModpack p = e.getValue();
			if (e.getKey().equals(needle) || p.id.equalsIgnoreCase(packIdOrSlug)
					|| p.slug.equalsIgnoreCase(packIdOrSlug) || p.key().equalsIgnoreCase(packIdOrSlug)) {
				targetKey = e.getKey();
				target = p;
				break;
			}
		}
		if (target == null) {
			return Collections.emptyList();
		}
		Set<String> sharedWithOtherPacks = new HashSet<>();
		for (Map.Entry<String, InstalledModpack> e : modpacks.entrySet()) {
			if (e.getKey().equals(targetKey)) continue;
			for (String mf : e.getValue().modFiles) {
				if (mf != null) sharedWithOtherPacks.add(mf.toLowerCase(Locale.ROOT));
			}
		}
		List<String> exclusive = new ArrayList<>();
		for (String mf : target.modFiles) {
			if (mf != null && mods.containsKey(mf) && !sharedWithOtherPacks.contains(mf.toLowerCase(Locale.ROOT))) {
				exclusive.add(mf);
			}
		}
		return exclusive;
	}

	/** Return how many currently installed mods in {@code packIdOrSlug} are also shared with another installed modpack. */
	public static int getSharedModpackFileCount(final String packIdOrSlug) {
		if (packIdOrSlug == null || packIdOrSlug.isEmpty()) {
			return 0;
		}
		if (!scanned) {
			loadPersistedState();
			scanStorage();
		}
		ensureModpacksLoaded();
		String needle = packIdOrSlug.toLowerCase(Locale.ROOT);
		String targetKey = null;
		InstalledModpack target = null;
		for (Map.Entry<String, InstalledModpack> e : modpacks.entrySet()) {
			InstalledModpack p = e.getValue();
			if (e.getKey().equals(needle) || p.id.equalsIgnoreCase(packIdOrSlug)
					|| p.slug.equalsIgnoreCase(packIdOrSlug) || p.key().equalsIgnoreCase(packIdOrSlug)) {
				targetKey = e.getKey();
				target = p;
				break;
			}
		}
		if (target == null) {
			return 0;
		}
		Set<String> otherFiles = new HashSet<>();
		for (Map.Entry<String, InstalledModpack> e : modpacks.entrySet()) {
			if (e.getKey().equals(targetKey)) continue;
			for (String mf : e.getValue().modFiles) {
				if (mf != null) otherFiles.add(mf.toLowerCase(Locale.ROOT));
			}
		}
		int shared = 0;
		for (String mf : target.modFiles) {
			if (mf != null && mods.containsKey(mf) && otherFiles.contains(mf.toLowerCase(Locale.ROOT))) {
				shared++;
			}
		}
		return shared;
	}

	/** Remove a tracked modpack record by id or slug. */
	public static boolean removeModpackRecord(final String idOrSlug) {
		if (idOrSlug == null || idOrSlug.isEmpty()) {
			return false;
		}
		ensureModpacksLoaded();
		String needle = idOrSlug.toLowerCase(Locale.ROOT);
		String foundKey = null;
		InstalledModpack foundPack = null;
		for (Map.Entry<String, InstalledModpack> e : modpacks.entrySet()) {
			InstalledModpack p = e.getValue();
			if (e.getKey().equals(needle) || p.id.equalsIgnoreCase(idOrSlug) || p.slug.equalsIgnoreCase(idOrSlug)) {
				foundKey = e.getKey();
				foundPack = p;
				break;
			}
		}
		if (foundKey == null) {
			return false;
		}
		modpacks.remove(foundKey);
		modpacksDirty = true;
		if (foundPack != null) {
			ModrinthClient.forgetInstalled(foundPack.id.isEmpty() ? foundPack.slug : foundPack.id, foundPack.filename);
		}
		if (batchDepth > 0) {
			batchPersistDirty = true;
			batchSavesDirty = true;
			batchNotifyDirty = true;
		} else {
			saveModpacksState();
			WebSaves.flush();
			notifyChanged();
		}
		return true;
	}

	/**
	 * True when this mod runs strictly client-side (Fabric/Quilt {@code environment == "client"},
	 * known client-only utility/HUD/performance mod, native WebLodEngine mod, or Modrinth
	 * {@code server_side == "unsupported"}). Client-only mods never mark a world or LAN session modded.
	 */
	public static boolean isClientSideOnly(final InstalledMod mod) {
		if (mod == null || mod.info == null) {
			return true;
		}
		if (isNativeLodMod(mod)) {
			return true;
		}
		if (mod.info.isClientSideOnly()) {
			return true;
		}
		return ModrinthClient.isModrinthServerUnsupported(mod.file, mod.info.id);
	}

	/** True when the installed mod identified by {@code filename} is client-side-only. */
	public static boolean isClientSideOnly(final String filename) {
		if (filename == null || filename.isEmpty()) {
			return true;
		}
		if (!scanned) {
			loadPersistedState();
			scanStorage();
		}
		InstalledMod mod = mods.get(filename);
		if (mod != null) {
			return isClientSideOnly(mod);
		}
		return ModrinthClient.isModrinthServerUnsupported(filename, "");
	}

	/** Safely read raw bytes for a stored mod filename under {@code /config/mods/}, rejecting path traversal. */
	@Nullable
	public static byte[] readStoredModBytes(final String filename) {
		if (filename == null || filename.isEmpty() || filename.length() > 160) {
			return null;
		}
		if (filename.contains("/") || filename.contains("\\") || filename.contains("..")
				|| filename.contains(":") || filename.startsWith(".")) {
			return null;
		}
		for (int i = 0; i < filename.length(); i++) {
			if (filename.charAt(i) < ' ') {
				return null;
			}
		}
		return WebSaves.readFile(DIR + "/" + filename);
	}

	/** Build a LAN/World manifest entry for a single installed mod. */
	public static LanModEntry toLanModEntry(final InstalledMod mod) {
		if (mod == null || mod.info == null) {
			return new LanModEntry("", "", "", "", "", "", "", "", "", "*", "", 0L, false, false, true, false);
		}
		boolean clientOnly = isClientSideOnly(mod);
		boolean serverOnly = mod.info.isServerOnly();
		ModrinthClient.InstalledMeta meta = ModrinthClient.findInstalledMeta(mod.file, mod.info.id);
		String sha1 = meta != null ? meta.sha1 : "";
		if (sha1.isEmpty()) {
			byte[] raw = readStoredModBytes(mod.file);
			if (raw != null && raw.length > 0) {
				sha1 = ModJarInspector.sha1Hex(raw);
			}
		}
		String sha512 = meta != null ? meta.sha512 : "";
		String projectId = meta != null ? meta.projectId : "";
		String versionId = meta != null ? meta.versionId : "";
		String downloadUrl = meta != null ? meta.downloadUrl : "";
		String serverSide = meta != null ? meta.serverSide : "";
		if (serverSide.isEmpty()) {
			serverSide = clientOnly ? "unsupported" : (serverOnly ? "required" : "optional");
		}
		boolean required = !clientOnly && !serverOnly;
		boolean clientRequired = !clientOnly && !serverOnly;
		return new LanModEntry(
			mod.info.id,
			mod.info.name,
			mod.info.version,
			mod.file,
			sha1,
			sha512,
			projectId,
			versionId,
			downloadUrl,
			mod.info.environment,
			serverSide,
			mod.byteSize,
			required,
			serverOnly,
			clientOnly,
			clientRequired);
	}

	/** Export structured manifest entries for all currently enabled mods. */
	public static List<LanModEntry> exportActiveModManifest() {
		List<InstalledMod> active = listMods();
		List<LanModEntry> out = new ArrayList<>();
		for (InstalledMod mod : active) {
			if (mod != null && mod.enabled) {
				out.add(toLanModEntry(mod));
			}
		}
		return out;
	}

	/** Serialize {@link #exportActiveModManifest()} as a JSON array string. */
	public static String exportActiveModManifestJson() {
		List<LanModEntry> entries = exportActiveModManifest();
		JsonArray arr = new JsonArray();
		for (LanModEntry e : entries) {
			JsonObject o = new JsonObject();
			o.addProperty("id", e.id);
			o.addProperty("name", e.name);
			o.addProperty("version", e.version);
			o.addProperty("filename", e.filename);
			o.addProperty("sha1", e.sha1);
			o.addProperty("sha512", e.sha512);
			o.addProperty("projectId", e.projectId);
			o.addProperty("versionId", e.versionId);
			o.addProperty("downloadUrl", e.downloadUrl);
			o.addProperty("environment", e.environment);
			o.addProperty("serverSide", e.serverSide);
			o.addProperty("fileSize", e.fileSize);
			o.addProperty("required", e.required);
			o.addProperty("serverOnly", e.serverOnly);
			o.addProperty("clientSideOnly", e.clientSideOnly);
			o.addProperty("clientRequired", e.clientRequired);
			arr.add(o);
		}
		return arr.toString();
	}

	/**
	 * True when this mod is a pure support library / API (e.g. Fabric API, Cloth Config, Balm)
	 * that does not alter world saves on its own.
	 */
	public static boolean isSupportLibrary(final InstalledMod mod) {
		if (mod == null || mod.info == null) {
			return false;
		}
		return mod.info.isSupportLibrary();
	}

	/**
	 * True when this mod should never mark a world modded or require a server reload on its own
	 * (either strictly client-side-only or a standalone support library).
	 */
	public static boolean isNonWorldModding(final InstalledMod mod) {
		return isClientSideOnly(mod) || isSupportLibrary(mod);
	}

	/** Return filenames of all currently enabled server-capable (non-client-only) mods, omitting standalone support libraries when no real server/world mod is enabled. */
	public static List<String> listServerSideModFiles() {
		List<InstalledMod> active = listMods();
		List<String> out = new ArrayList<>();
		boolean hasWorldContent = false;
		for (InstalledMod mod : active) {
			if (mod != null && mod.enabled && !isClientSideOnly(mod)) {
				if (!isSupportLibrary(mod)) {
					hasWorldContent = true;
				}
				out.add(mod.file);
			}
		}
		return hasWorldContent ? out : new ArrayList<>();
	}

	/** Delete a stored mod and clean up live JS listeners, extracted packs, and staged Fabric builds. */
	private static void deleteModFile(final String filename) {
		pendingJvmLoads.remove(filename);
		batchDeferredJvmMods.remove(filename);
		disabledFiles.remove(filename);
		probedModFiles.remove(filename);
		removalRevision++;
		String path = DIR + "/" + filename;
		new File(path).delete();
		WebSaves.deleteIndexedDbPath(path);
		if (jsForgetEngineFile(filename)) {
			removedRunningEngineMod = true;
		}
		engineAskedCache = null;
		engineNeedsReloadAtMs = 0L;
	}

	public static void remove(final String filename) {
		if (!storedModFilename(filename)) {
			return;
		}
		if (!scanned) {
			loadPersistedState();
			scanStorage();
		}
		InstalledMod mod = mods.get(filename);
		if (mod == null || mod.info.kind == ModJarInspector.ModKind.INVALID) {
			removeBatch(Collections.singletonList(filename));
			return;
		}
		mods.remove(filename);
		deleteModFile(filename);
		boolean wasFabric = mod.isFabricBakeable();
		String modId = mod.info.id;
		boolean syncBuilder = wasFabric && (isBuilderConnected() || isModInBootedProfile(filename, modId));
		boolean wasNativeLod = isNativeLodMod(mod);
		unloadModRuntime(mod, true);
		if (wasNativeLod) {
			lodExplicitlySetByUser = false;
		}
		syncLodAutoEnable();
		syncHasJavaModsFlag();
		List<String> forgetIds = new ArrayList<>();
		List<String> forgetFiles = new ArrayList<>();
		if (modId != null && !modId.isEmpty()) forgetIds.add(modId);
		forgetFiles.add(filename);
		pruneEmptyModpacks(forgetIds, forgetFiles);
		ModrinthClient.forgetInstalledBatch(forgetIds, forgetFiles);
		if (batchDepth > 0) {
			batchPersistDirty = true;
			batchSavesDirty = true;
			batchNotifyDirty = true;
		} else {
			savePersistedState();
			WebSaves.flush();
		}
		if (syncBuilder) {
			status = "Removing " + filename + " - updating engine...";
			builderActive = true;
			jsRemoveFabricJar(filename);
		} else {
			status = "Removed " + filename;
		}
		System.out.println("[webmods] removed " + filename);
		if (batchDepth == 0) {
			notifyChanged();
		}
	}

	/**
	 * Extract {@code assets/} into {@code /resourcepacks/} (activating it immediately) and/or
	 * {@code data/} into {@code /config/mods/datapacks/} for any stored mod containing pack files.
	 */
	public static String extractPack(final String filename) {
		InstalledMod mod = mods.get(filename);
		if (mod == null) {
			status = "Mod not found: " + filename;
			return status;
		}
		if (!mod.canExtractPack()) {
			status = mod.info.name + " has no extractable assets/ or data/ files.";
			return status;
		}
		byte[] bytes = WebSaves.readFile(DIR + "/" + filename);
		if (bytes == null) {
			status = "Could not read " + filename + " from browser storage.";
			return status;
		}
		String result;
		try {
			result = extractModPacksInternal(mod, bytes, true);
		} finally {
			ModJarInspector.clearUnzipCache();
		}
		WebSaves.flush();
		status = mod.info.name + ": " + result;
		toast("Extracted mod pack", mod.info.name + ": " + result);
		return result;
	}

	/**
	 * Append extracted mod datapacks from {@code /config/mods/datapacks/} into a newly created
	 * world's {@link WebLifecycleMsg.OpenSpec}. Call from {@code WebWorkerLifecycle.collectDataPacks}.
	 */
	public static void appendDataPacksTo(final WebLifecycleMsg.OpenSpec spec) {
		appendDataPacksTo(spec, null);
	}

	/**
	 * Append extracted mod datapacks into a world's {@link WebLifecycleMsg.OpenSpec}, optionally
	 * filtering to only datapacks belonging to {@code allowedModFiles} (when non-null).
	 */
	public static void appendDataPacksTo(final WebLifecycleMsg.OpenSpec spec, final @Nullable Collection<String> allowedModFiles) {
		if (spec == null) {
			return;
		}
		Set<String> allowedPackNames = null;
		if (allowedModFiles != null) {
			if (allowedModFiles.isEmpty()) {
				return;
			}
			allowedPackNames = new HashSet<>();
			Set<String> allowedModLow = new HashSet<>(allowedModFiles.size());
			for (String mf : allowedModFiles) {
				if (mf != null && !mf.isEmpty()) {
					String mfLow = mf.toLowerCase(Locale.ROOT);
					allowedModLow.add(mfLow);
					allowedPackNames.add(dataPackFileName(mf).toLowerCase(Locale.ROOT));
					if (mfLow.endsWith(".zip")) {
						allowedPackNames.add(mfLow);
					}
				}
			}
			// Include standalone datapacks (.zip) belonging to any installed modpack active in this world
			ensureModpacksLoaded();
			for (InstalledModpack pack : modpacks.values()) {
				if (pack == null || pack.dataPacks.isEmpty()) {
					continue;
				}
				boolean packActive = false;
				for (String pmf : pack.modFiles) {
					if (pmf != null && allowedModLow.contains(pmf.toLowerCase(Locale.ROOT))) {
						packActive = true;
						break;
					}
				}
				if (packActive) {
					for (String dp : pack.dataPacks) {
						if (dp != null && !dp.isEmpty()) {
							allowedPackNames.add(dp.toLowerCase(Locale.ROOT));
						}
					}
				}
			}
		}
		File dir = new File(DATAPACKS_DIR);
		String[] names = dir.list();
		if (names == null || names.length == 0) {
			return;
		}
		int added = 0;
		long totalBytes = 0;
		for (String name : names) {
			if (!isSafePackName(name)) {
				continue;
			}
			if (allowedPackNames != null && !allowedPackNames.contains(name.toLowerCase(Locale.ROOT))) {
				continue;
			}
			if (spec.packNames.contains(name)) {
				continue;
			}
			byte[] data = WebSaves.readFile(DATAPACKS_DIR + "/" + name);
			if (data != null && data.length > 0) {
				spec.packNames.add(name);
				spec.packData.add(data);
				String packId = "file/" + name;
				if (!spec.enabledPacks.contains(packId) && !spec.disabledPacks.contains(packId)) {
					spec.enabledPacks.add(packId);
				}
				added++;
				totalBytes += data.length;
			}
		}
		if (added > 0) {
			if (!spec.packNames.contains(WebModConventionalTags.PACK_FILE_NAME)) {
				int dataMajor = currentPackMajor(PackType.SERVER_DATA, FALLBACK_DATA_FORMAT);
				byte[] cTagsZip = WebModConventionalTags.buildZip(dataMajor);
				if (cTagsZip != null && cTagsZip.length > 0) {
					spec.packNames.add(0, WebModConventionalTags.PACK_FILE_NAME);
					spec.packData.add(0, cTagsZip);
					String cPackId = "file/" + WebModConventionalTags.PACK_FILE_NAME;
					if (!spec.enabledPacks.contains(cPackId) && !spec.disabledPacks.contains(cPackId)) {
						int insertAt = spec.enabledPacks.indexOf("vanilla");
						spec.enabledPacks.add(insertAt >= 0 ? insertAt + 1 : 0, cPackId);
					}
				}
			}
			System.out.println("[webmods] attached " + added + " mod data pack(s) to new world (" + totalBytes + " bytes)");
		}
	}

	private static boolean isSafePackName(final String name) {
		return name != null && !name.isEmpty() && name.length() <= 128
			&& !name.contains("/") && !name.contains("\\")
			&& !name.contains(":") && !name.contains("..")
			&& name.toLowerCase(Locale.ROOT).endsWith(".zip");
	}

	/** Selected baked WASM profile from {@code localStorage["minecraft.modprofile.selected"]}, or "". */
	public static String selectedProfile() {
		String val = lsGet(LS_MOD_PROFILE);
		if (val == null) {
			return "";
		}
		String trimmed = val.trim();
		return "vanilla".equalsIgnoreCase(trimmed) ? "" : trimmed;
	}

	/** Profile that the current page booted with (set by index.html as {@code window.__eaglerBootedModProfile}). */
	public static String bootedProfile() {
		return bootedProfile;
	}

	/** True when the selected WASM profile differs from the currently running WASM binary. */
	public static boolean profileNeedsReload() {
		return !selectedProfile().equals(bootedProfile);
	}

	// =========================================================================
	// The engine that runs Java mods together with the game
	// =========================================================================

	private static boolean engineSessionActive;
	private static boolean engineSessionRead;
	private static boolean engineSessionAdopted;
	private static boolean engineStartDone;
	private static boolean engineNoticeShown;
	private static @Nullable String enginePendingOpen;
	private static long engineOpenDeadlineMs;
	private static long engineNeedsReloadAtMs;
	private static boolean engineNeedsReloadCached;
	// Once removed from the engine's file lists, a live mod still needs a reload to stop.
	private static boolean removedRunningEngineMod;

	/** True on a site whose engine runs Java mods together with the game: they start with the page and stop with it. */
	public static boolean engineAvailable() {
		return jsEngineAvailable();
	}

	/**
	 * "engine": mods run; "none": there was none to start; "off", "safe", "failed": held back, and
	 * {@link #engineDetail()} says why; "" on a site without such an engine.
	 */
	public static String engineMode() {
		String mode = jsEngineMode();
		return mode == null ? "" : mode;
	}

	public static String engineDetail() {
		String detail = jsEngineDetail();
		return detail == null ? "" : detail;
	}

	private static boolean isEngineMod(final @Nullable InstalledMod mod) {
		return mod != null && mod.canRunViaTranslator() && !isNativeLodMod(mod);
	}

	private static boolean isEngineImpossible(final @Nullable InstalledMod mod) {
		if (mod == null) {
			return false;
		}
		if (mod.jvmImpossible) {
			return true;
		}
		return mod.info != null && mod.info.id != null && !mod.info.id.isEmpty() && jsIsImpossibleModId(mod.info.id);
	}

	/**
	 * True when the Java mods in {@code states} (file to on or off; a file it does not name counts as it is
	 * switched now) are not the ones this page started with: only a reload brings them in line.
	 */
	public static boolean engineSetDiffers(final @Nullable Map<String, Boolean> states) {
		if (!jsEngineAvailable()) {
			return false;
		}
		if (removedRunningEngineMod) return true;
		if (!scanned) {
			loadPersistedState();
			scanStorage();
		}
		Set<String> asked = new HashSet<>();
		String raw = jsEngineAsked();
		if (raw != null && !raw.isEmpty()) {
			for (String name : raw.split("\n")) {
				if (!name.isEmpty()) {
					asked.add(name);
				}
			}
		}
		for (InstalledMod mod : mods.values()) {
			if (mod == null) {
				continue;
			}
			if (!isEngineMod(mod) || isEngineImpossible(mod)) {
				asked.remove(mod.file);
				continue;
			}
			Boolean named = states == null ? null : states.get(mod.file);
			boolean on = named != null ? named.booleanValue() : mod.enabled;
			if (on != asked.remove(mod.file)) {
				return true;
			}
		}
		// What is left ran and has been removed since.
		return !asked.isEmpty();
	}

	/**
	 * True when opening a world with {@code states} requires reloading the page to match its mod
	 * set. Unlike {@link #engineSetDiffers}, an already-loaded pure support library (such as
	 * Fabric API or Cloth Config) that is unused by a vanilla world does not force a needless page
	 * reload on its own; turning a support library ON when it was not loaded still triggers a reload.
	 */
	public static boolean engineWorldDiffers(final @Nullable Map<String, Boolean> states) {
		if (!jsEngineAvailable()) {
			return false;
		}
		if (removedRunningEngineMod) return true;
		if (!scanned) {
			loadPersistedState();
			scanStorage();
		}
		Set<String> asked = new HashSet<>();
		String raw = jsEngineAsked();
		if (raw != null && !raw.isEmpty()) {
			for (String name : raw.split("\n")) {
				if (!name.isEmpty()) {
					asked.add(name);
				}
			}
		}
		for (InstalledMod mod : mods.values()) {
			if (mod == null) {
				continue;
			}
			if (!isEngineMod(mod) || isEngineImpossible(mod)) {
				asked.remove(mod.file);
				continue;
			}
			Boolean named = states == null ? null : states.get(mod.file);
			boolean on = named != null ? named.booleanValue() : mod.enabled;
			boolean wasAsked = asked.remove(mod.file);
			if (on != wasAsked) {
				if (!on && wasAsked && isSupportLibrary(mod)) {
					continue;
				}
				return true;
			}
		}
		return !asked.isEmpty();
	}

	/** True when the Java mods that are switched on are not the ones that run: a reload brings them in line. */
	public static boolean engineNeedsReload() {
		long now = System.currentTimeMillis();
		if (now - engineNeedsReloadAtMs > 250L || now < engineNeedsReloadAtMs) {
			engineNeedsReloadAtMs = now;
			engineNeedsReloadCached = jsEngineAvailable() && !"off".equals(jsEngineMode()) && engineSetDiffers(null);
		}
		return engineNeedsReloadCached;
	}

	/**
	 * The Java mods that leave something in a world (not client-side only) and that {@code states} has on while
	 * they do not run, or off while they do: by name, the first few; "" when there is none.
	 */
	public static String engineContentDiffers(final @Nullable Map<String, Boolean> states) {
		if (!jsEngineAvailable()) {
			return "";
		}
		if (!scanned) {
			loadPersistedState();
			scanStorage();
		}
		boolean runs = "engine".equals(engineMode());
		StringBuilder out = new StringBuilder();
		int more = 0;
		for (InstalledMod mod : mods.values()) {
			if (mod == null || !isEngineMod(mod) || isEngineImpossible(mod) || isNonWorldModding(mod)) {
				continue;
			}
			Boolean named = states == null ? null : states.get(mod.file);
			boolean on = named != null ? named.booleanValue() : mod.enabled;
			boolean running = runs && engineStartedWith(mod.file) && !"inactive".equals(mod.jvmRuntimeStatus);
			if (on == running || (on && "inactive".equals(mod.jvmRuntimeStatus))) {
				continue;
			}
			if (out.length() > 120) {
				more++;
				continue;
			}
			String name = mod.info != null && mod.info.name != null && !mod.info.name.isEmpty() ? mod.info.name : mod.file;
			if (out.length() > 0) {
				out.append(", ");
			}
			out.append(name).append(on ? " (not running)" : " (running)");
		}
		if (more > 0) {
			out.append(" and ").append(more).append(" more");
		}
		return out.toString();
	}

	/** {@link #engineNeedsReload()} worked out afresh. */
	public static boolean engineNeedsReloadNow() {
		engineNeedsReloadAtMs = 0L;
		return engineNeedsReload();
	}

	public static final int ENGINE_ROW_NONE = 0;
	/** Switched on, starts with the next reload. */
	public static final int ENGINE_ROW_STARTS = 1;
	/** Switched on and set aside on purpose: this version has no use for it. */
	public static final int ENGINE_ROW_ASIDE = 2;
	/** Switched off and still running until the next reload. */
	public static final int ENGINE_ROW_STOPS = 3;

	private static @Nullable Set<String> engineAskedCache;

	private static boolean engineStartedWith(final String file) {
		if (engineAskedCache == null) {
			Set<String> asked = new HashSet<>();
			String raw = jsEngineAsked();
			if (raw != null && !raw.isEmpty()) {
				for (String name : raw.split("\n")) {
					if (!name.isEmpty()) {
						asked.add(name);
					}
				}
			}
			engineAskedCache = asked;
		}
		return engineAskedCache.contains(file);
	}

	/** How a Java mod stands with the engine, for its row in the Mods screen; {@code on} is how the row shows it switched. */
	public static int engineRowState(final @Nullable InstalledMod mod, final boolean on) {
		if (mod == null || !isEngineMod(mod) || isEngineImpossible(mod) || !jsEngineAvailable()) {
			return ENGINE_ROW_NONE;
		}
		if (!on) {
			return engineStartedWith(mod.file) && "engine".equals(engineMode()) ? ENGINE_ROW_STOPS : ENGINE_ROW_NONE;
		}
		if ("off".equals(engineMode())) {
			// No reload changes that: the address has to.
			return ENGINE_ROW_ASIDE;
		}
		if (mod.enabled && "inactive".equals(mod.jvmRuntimeStatus)) {
			return ENGINE_ROW_ASIDE;
		}
		if (!engineStartedWith(mod.file) || "restart".equals(mod.jvmRuntimeStatus)) {
			return ENGINE_ROW_STARTS;
		}
		return ENGINE_ROW_NONE;
	}

	public static @Nullable String engineRowText(final @Nullable InstalledMod mod, final int state) {
		if (mod == null) {
			return null;
		}
		switch (state) {
			case ENGINE_ROW_STARTS:
				return "restart".equals(mod.jvmRuntimeStatus) && !mod.jvmSummary.isEmpty() ? mod.jvmSummary : "Starts after a reload";
			case ENGINE_ROW_ASIDE:
				if ("off".equals(engineMode())) {
					return "Not running: mods are switched off by this page's address";
				}
				return mod.jvmRuntimeReason.isEmpty() ? "Not used here" : mod.jvmRuntimeReason;
			case ENGINE_ROW_STOPS:
				return "Still running: stops after a reload";
			default:
				return null;
		}
	}

	/** Why the mods of this page are held back, for the Mods screen; null when they are not. */
	public static @Nullable String engineHeldNotice() {
		if (!jsEngineAvailable()) {
			return null;
		}
		String mode = engineMode();
		if ("safe".equals(mode) || "failed".equals(mode) || "off".equals(mode)) {
			String detail = engineDetail();
			return detail.isEmpty() ? "The mods are not running" : detail;
		}
		return null;
	}

	/**
	 * Reloads the page so that it starts with the Java mods in {@code states} (a file it does not name stays
	 * as it is switched now), for that one page load, and then goes on to open the world in {@code open} (an
	 * open request of WebLifecycleMsg, Base64) when there is one. False when the note for the next start
	 * could not be kept: nothing is reloaded then.
	 */
	public static boolean engineReloadWith(final @Nullable Map<String, Boolean> states, final @Nullable String open) {
		if (!jsEngineAvailable()) {
			return false;
		}
		StringBuilder lines = new StringBuilder();
		for (InstalledMod mod : mods.values()) {
			if (!isEngineMod(mod) || mod.file.indexOf('\n') >= 0) {
				continue;
			}
			Boolean named = states == null ? null : states.get(mod.file);
			boolean on = named != null ? named.booleanValue() : mod.enabled;
			if (lines.length() > 0) {
				lines.append('\n');
			}
			lines.append(on ? '+' : '-').append(mod.file);
		}
		if (!jsEngineLeaveSession(lines.toString(), open == null ? "" : open)) {
			return false;
		}
		reloadNow();
		return true;
	}

	/** True until a start has shown what it had to say and gone on to the world it was reloaded for. */
	public static boolean engineStartPending() {
		return !engineStartDone;
	}

	/** The mods are back at what the user chose: a choice this page start was given no longer counts. */
	public static void endEngineSession() {
		engineSessionActive = false;
	}

	/** A page that was started with a choice of mods of its own keeps the user's stored choice for afterwards. */
	private static void adoptEngineSession() {
		if (!engineSessionActive || engineSessionAdopted) {
			return;
		}
		engineSessionAdopted = true;
		Map<String, Boolean> stored = new LinkedHashMap<>();
		boolean differs = false;
		for (InstalledMod mod : mods.values()) {
			if (mod == null || !mod.isToggleable()) {
				continue;
			}
			boolean on = !disabledFiles.contains(mod.file);
			stored.put(mod.file, Boolean.valueOf(on));
			if (on != mod.enabled) {
				differs = true;
			}
		}
		if (differs) {
			net.minecraft.client.web.WorldModProfile.adoptStartOverride(stored);
		} else {
			engineSessionActive = false;
		}
	}

	/** Once the title screen is up after a start: says when mods were held back, and opens the world a reload was made for. */
	private static void engineStart(final @Nullable Minecraft mc) {
		if (!jsEngineAvailable()) {
			engineStartDone = true;
			return;
		}
		if (mc == null || mc.gui == null || !(mc.gui.screen() instanceof TitleScreen) || mc.gui.overlay() != null
				|| !mc.isGameLoadFinished()) {
			return;
		}
		if (!engineNoticeShown) {
			engineNoticeShown = true;
			String mode = engineMode();
			if ("safe".equals(mode) || "failed".equals(mode)) {
				String detail = engineDetail();
				toast("Started without mods", detail.isEmpty() ? "The mods could not start" : detail);
			}
		}
		if (enginePendingOpen == null) {
			String open = jsEngineTakeOpen();
			enginePendingOpen = open == null ? "" : open;
			engineOpenDeadlineMs = System.currentTimeMillis() + 180000L;
		}
		if (enginePendingOpen.isEmpty()) {
			engineStartDone = true;
			return;
		}
		if (!net.minecraft.client.web.WebWorkerNet.pageStarted()) {
			if (System.currentTimeMillis() > engineOpenDeadlineMs) {
				engineStartDone = true;
				enginePendingOpen = "";
				toast("World not opened", "The server did not start in time: open it from the world list");
			}
			return;
		}
		engineStartDone = true;
		String open = enginePendingOpen;
		enginePendingOpen = "";
		WebWorkerLifecycle.resumeOpen(open);
	}

	/** Persist the baked WASM profile choice; reload the page to boot that WASM binary. */
	public static void selectProfile(final String rawProfile) {
		String clean = sanitizeProfileName(rawProfile);
		lsSet(LS_MOD_PROFILE, clean);
		if (clean.isEmpty()) {
			status = profileNeedsReload()
				? "Selected vanilla WASM profile - reload page to apply"
				: "Using default vanilla WASM profile";
		} else {
			status = profileNeedsReload()
				? "Selected WASM profile '" + clean + "' - reload page to boot"
				: "Running baked WASM profile '" + clean + "'";
		}
	}

	/** Available baked WASM profiles advertised by {@code window.__eaglerModProfiles} plus vanilla. */
	public static List<String> availableProfiles() {
		List<String> out = new ArrayList<>();
		out.add("vanilla");
		String raw = readAvailableProfilesCsv();
		if (raw != null && !raw.isEmpty()) {
			for (String p : raw.split(",")) {
				String clean = sanitizeProfileName(p);
				if (!clean.isEmpty() && !out.contains(clean)) {
					out.add(clean);
				}
			}
		}
		String sel = selectedProfile();
		if (!sel.isEmpty() && !out.contains(sel)) {
			out.add(sel);
		}
		return out;
	}

	private static String sanitizeProfileName(final String raw) {
		if (raw == null) {
			return "";
		}
		String trimmed = raw.trim();
		if (trimmed.isEmpty() || "vanilla".equalsIgnoreCase(trimmed)) {
			return "";
		}
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < trimmed.length() && sb.length() < 48; i++) {
			char c = trimmed.charAt(i);
			if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
					|| (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.') {
				sb.append(c);
			}
		}
		return sb.toString();
	}

	/** Human-readable live status of the local Fabric WASM auto-builder (or empty when idle). */
	public static String buildStatus() {
		String s = jsGetBuildStatus();
		return s == null ? "" : s;
	}

	/** True while a Fabric mod upload or background WASM build job is actively running. */
	public static boolean isBuilding() {
		return jsIsBuilding();
	}

	/** True when a newly built (or vanilla-reset) WASM profile is ready and awaiting page reload. */
	public static boolean buildReadyForReload() {
		return jsIsBuildReadyForReload();
	}

	/** True when the local auto-builder HTTP endpoint responded available. */
	public static boolean isBuilderConnected() {
		return jsIsBuilderConnected();
	}

	/** Re-probe the local auto-builder asynchronously if not currently connected. */
	public static void probeBuilderIfNeeded() {
		if (!isBuilderConnected()) {
			jsProbeBuilderStatus();
		}
	}

	/** Per-file auto-builder state: building, ready, blocked, conflict, failed, offline, or "". */
	public static String modBuildState(final String filename) {
		if (filename == null || filename.isEmpty()) {
			return "";
		}
		String s = jsGetModBuildState(filename);
		return s == null ? "" : s;
	}

	/** Exact incompatibility / conflict / build error detail for a specific mod file, if any. */
	public static String modBuildError(final String filename) {
		if (filename == null || filename.isEmpty()) {
			return "";
		}
		String s = jsGetModBuildError(filename);
		return s == null ? "" : s;
	}

	/** True when a Fabric JAR is part of the currently booted baked WASM profile. */
	public static boolean isModInBootedProfile(final String filename, final String modId) {
		if (bootedProfile.isEmpty() || filename == null || filename.isEmpty()) {
			return false;
		}
		if (jsIsModInProfile(bootedProfile, filename, modId == null ? "" : modId)) {
			return true;
		}
		if ("dropped".equals(bootedProfile) && !profileNeedsReload()) {
			InstalledMod m = mods.get(filename);
			if (m != null && m.enabled && m.isFabricBakeable()) {
				String st = modBuildState(filename);
				return st.isEmpty() || "baked".equals(st);
			}
		}
		return false;
	}

	/**
	 * Safely reload the page to activate the selected WASM profile. When a singleplayer worker
	 * world is open, stops & flushes the world to IndexedDB before reloading so progress is saved.
	 */
	public static void reloadNow() {
		if (pendingReload == null) {
			pendingReload = new Reload();
			pendingReload.start();
		}
	}

	public static void reloadForGpuRecovery(String fallbackUrl) {
		gpuRecovery = true;
		if (fallbackUrl != null) {
			recoveryUrl = fallbackUrl;
		}
		reloadNow();
	}

	public static boolean isReloading() {
		return pendingReload != null;
	}

	// Independent of the render loop, including during construction failure or device loss.
	private static final class Reload {
		private final long deadline = System.currentTimeMillis() + 6000L;
		private String worldId = WebWorkerLifecycle.currentWorldId();
		private boolean flushing;
		private boolean finished;
		private net.minecraft.server.MinecraftServer localServer;

		void start() {
			try {
				Minecraft mc = Minecraft.getInstance();
				if (mc != null && mc.hasSingleplayerServer()) {
					localServer = mc.getSingleplayerServer();
				}
				if (WebWorkerLifecycle.active() || localServer != null) {
					org.lwjgl.glfw.GLFW.setUnloadPrompt(true);
					status = "Saving world before reloading...";
					jsSetSavingReloadState();
					// A progress screen forces a render. On a lost device ask the worker directly.
					if (mc != null && mc.hasSingleplayerServer()) {
						mc.disconnectWithProgressScreen();
					}
					if (WebWorkerLifecycle.active()) {
						if (!gpuRecovery && mc != null && mc.level != null) {
							mc.disconnectWithProgressScreen();
						}
						WebWorkerLifecycle.requestStop();
					}
				}
				poll();
			} catch (Throwable e) {
				fail("Could not stop the world. " + e);
			}
		}

		private boolean waiting() {
			if (finished) {
				return false;
			}
			if (System.currentTimeMillis() >= deadline) {
				fail("Saving is taking longer than expected. Wait a moment, then retry.");
				return false;
			}
			return true;
		}

		private void poll() {
			if (!waiting()) {
				return;
			}
			try {
				if (WebWorkerLifecycle.active() || flushing) {
					String error = WebWorkerLifecycle.pollShutdown();
					if (error != null) {
						fail(error);
						return;
					}
				}
				if (!flushing && !WebWorkerLifecycle.active() && (localServer == null || localServer.isShutdown())) {
					flushing = true;
					WebSaves.flushFinal(localServer != null, this::finish);
				}
				if (waiting()) {
					org.teavm.jso.browser.Window.setTimeout(this::poll, 50);
				}
			} catch (Throwable e) {
				fail("Could not confirm the save. " + e);
			}
		}

		private void finish(boolean saved) {
			if (!waiting()) {
				return;
			}
			Minecraft mc = Minecraft.getInstance();
			if (!saved || WebWorkerLifecycle.active() || (mc != null && mc.hasSingleplayerServer())) {
				fail("Could not confirm the save. Check browser storage and free space, then retry.");
				return;
			}
			finished = true;
			net.minecraft.client.web.WebAccountVault.prepareForReload(() -> jsReloadPage(recoveryUrl));
		}

		private void fail(String detail) {
			finished = true;
			org.lwjgl.glfw.GLFW.setUnloadPrompt(true);
			status = "Reload paused. Keep this tab open. " + detail;
			System.out.println("[26.3-web] " + status);
			jsReloadError(status, () -> {
				pendingReload = new Reload();
				pendingReload.localServer = localServer;
				pendingReload.worldId = worldId;
				pendingReload.start();
			}, worldId.isEmpty() ? null : () -> net.minecraft.client.web.WebWorlds.exportWorld(worldId));
		}
	}

	/** Trigger a rebuild of the default {@code dropped} Fabric profile (re-syncing offline JARs first). */
	public static void triggerRebuild() {
		triggerRebuild("dropped");
	}

	/** Trigger a rebuild of a named Fabric profile via {@code POST /api/mods/build}. */
	public static void triggerRebuild(final String rawProfile) {
		if (!scanned) {
			loadPersistedState();
			scanStorage();
		}
		String clean = sanitizeProfileName(rawProfile);
		if (clean.isEmpty()) {
			clean = "dropped";
		}
		if ("dropped".equals(clean)) {
			int synced = 0;
			boolean connected = isBuilderConnected();
			for (InstalledMod mod : mods.values()) {
				if (!mod.enabled || !mod.isFabricBakeable()) {
					continue;
				}
				String st = modBuildState(mod.file);
				if (!connected || "offline".equals(st) || st.isEmpty()) {
					byte[] bytes = WebSaves.readFile(DIR + "/" + mod.file);
					if (bytes != null && bytes.length > 0) {
						builderActive = true;
						jsImportFabricJar(mod.file, mod.info.displayTitle(), Int8Array.copyFromJavaArray(bytes));
						synced++;
					}
				}
			}
			if (synced > 0) {
				status = "Syncing " + synced + " Fabric mod(s) & starting build...";
				notifyChanged();
				return;
			}
		}
		status = "Requesting Fabric mod build (" + clean + ")...";
		builderActive = true;
		jsTriggerBuild(clean);
		notifyChanged();
	}

	private static boolean isSafeAutoReload() {
		Minecraft mc = Minecraft.getInstance();
		return !isReloading() && !WebWorkerLifecycle.active() && mc != null && mc.level == null
			&& mc.gui != null && mc.gui.screen() instanceof TitleScreen;
	}

	private static boolean isInWorld() {
		Minecraft mc = Minecraft.getInstance();
		return mc != null && mc.level != null;
	}

	private static void flushSaves() {
		WebSaves.flush();
	}

	private static double getGamma() {
		if (!Float.isNaN(webGammaOverride)) {
			return (double) webGammaOverride;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.options == null) {
			return 0.5;
		}
		Double v = mc.options.gamma().get();
		return v == null ? 0.5 : v.doubleValue();
	}

	private static double setGamma(final double val) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.options == null || !Double.isFinite(val)) {
			return getGamma();
		}
		double clamped = Math.max(0.0, Math.min(32.0, val));
		if (clamped > 1.0) {
			webGammaOverride = (float) clamped;
			return clamped;
		}
		webGammaOverride = Float.NaN;
		mc.options.gamma().set(clamped);
		return clamped;
	}

	/** Returns true when a running translated Java mod or native LOD mod exposes a config screen. */
	public static boolean hasModConfigScreen(final InstalledMod mod) {
		if (!installed || mod == null || !mod.enabled) {
			return false;
		}
		if (isNativeLodMod(mod)) {
			return true;
		}
		if (!mod.jvmTranslated) {
			return false;
		}
		return jsHasModConfigScreen(mod.info != null ? mod.info.id : "", mod.file);
	}

	/**
	 * Open a translated Java mod's interactive config screen on {@code #eagler-mod-hud-canvas},
	 * or Webcraft's native {@link net.minecraft.client.web.lod.WebLodConfigScreen} for native LOD mods.
	 * Caller should close any active vanilla screen (e.g. {@link ModsScreen}) immediately before
	 * calling so pointer-lock &amp; virtual screen focus transfer cleanly.
	 */
	public static boolean openModConfigScreen(final InstalledMod mod) {
		if (!installed || mod == null || !mod.enabled) {
			return false;
		}
		if (isNativeLodMod(mod)) {
			Minecraft mc = Minecraft.getInstance();
			if (mc != null && mc.gui != null && mc.options != null) {
				String title = mod.info != null && mod.info.name != null && !mod.info.name.isEmpty()
					? mod.info.name : "Distant Horizons";
				mc.gui.setScreen(new net.minecraft.client.web.lod.WebLodConfigScreen(mc.gui.screen(), mc.options, title));
				return true;
			}
			return false;
		}
		if (!mod.jvmTranslated) {
			return false;
		}
		return jsOpenModConfigScreen(mod.info != null ? mod.info.id : "", mod.file);
	}

	/** Last failure reason captured when opening a translated mod's config screen, or empty string. */
	public static String getLastConfigScreenError() {
		String err = jsGetLastConfigScreenError();
		return err == null ? "" : err;
	}

	private static int getFov() {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.options == null) {
			return 70;
		}
		Integer v = mc.options.fov().get();
		return v == null ? 70 : v.intValue();
	}

	private static int setFov(final int val) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.options == null) {
			return getFov();
		}
		int clamped = Math.max(30, Math.min(110, val));
		mc.options.fov().set(clamped);
		return clamped;
	}

	private static boolean setSprinting(final boolean sprinting) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.player == null) {
			return false;
		}
		mc.player.setSprinting(sprinting);
		return mc.player.isSprinting();
	}

	private static void setRotation(final double yaw, final double pitch) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.player == null) {
			return;
		}
		if (Double.isFinite(yaw)) {
			mc.player.setYRot((float) yaw);
		}
		if (Double.isFinite(pitch)) {
			float clampedPitch = (float) Math.max(-90.0, Math.min(90.0, pitch));
			mc.player.setXRot(clampedPitch);
		}
	}

	private static void turnPlayer(final double dy, final double dx) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.player == null || !Double.isFinite(dy) || !Double.isFinite(dx)) {
			return;
		}
		mc.player.turn(dy, dx);
	}

	private static void setVelocity(final double vx, final double vy, final double vz) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.player == null || !Double.isFinite(vx) || !Double.isFinite(vy) || !Double.isFinite(vz)) {
			return;
		}
		mc.player.setDeltaMovement(vx, vy, vz);
	}

	private static void loadPersistedState() {
		disabledFiles.clear();
		byte[] raw = WebSaves.readFile(STATE_FILE);
		if (raw == null || raw.length == 0) {
			return;
		}
		String text = new String(raw, StandardCharsets.UTF_8);
		for (String line : text.split("\\r?\\n")) {
			String trimmed = line.trim();
			if (trimmed.startsWith("disabled=")) {
				String file = trimmed.substring("disabled=".length()).trim();
				if (!file.isEmpty()) {
					disabledFiles.add(file);
				}
			}
		}
	}

	private static void ensureModpacksLoaded() {
		if (modpacksLoaded) {
			return;
		}
		modpacksLoaded = true;
		modpacks.clear();
		byte[] raw = WebSaves.readFile(MODPACKS_FILE);
		if (raw == null || raw.length == 0) {
			return;
		}
		try {
			JsonElement root = JsonParser.parseString(new String(raw, StandardCharsets.UTF_8));
			if (root == null || !root.isJsonArray()) {
				return;
			}
			for (JsonElement el : root.getAsJsonArray()) {
				if (el == null || !el.isJsonObject()) {
					continue;
				}
				JsonObject o = el.getAsJsonObject();
				String id = jsonStr(o, "id");
				String slug = jsonStr(o, "slug");
				String name = jsonStr(o, "name");
				String version = jsonStr(o, "version");
				String filename = jsonStr(o, "filename");
				String mcVersion = jsonStr(o, "mcVersion");
				String loader = jsonStr(o, "loader");
				List<String> files = readJsonStringArray(o, "modFiles");
				List<String> rps = readJsonStringArray(o, "resourcePacks");
				List<String> dps = readJsonStringArray(o, "dataPacks");
				String key = !id.isEmpty() ? id : (!slug.isEmpty() ? slug : (!filename.isEmpty() ? filename : name));
				if (!key.isEmpty()) {
					modpacks.put(key.toLowerCase(Locale.ROOT),
						new InstalledModpack(id, slug, name, version, filename, mcVersion, loader, files, rps, dps));
				}
			}
		} catch (Throwable e) {
			System.out.println("[webmods] could not load modpacks.json: " + e);
		}
	}

	private static void saveModpacksState() {
		modpacksDirty = false;
		try {
			WebSaves.mkdirs(DIR);
			WebSaves.writeFile(MODPACKS_FILE, buildModpacksListJson().getBytes(StandardCharsets.UTF_8));
		} catch (Throwable e) {
			System.out.println("[webmods] could not save modpacks.json: " + e);
		}
	}

	private static String buildModpacksListJson() {
		ensureModpacksLoaded();
		JsonArray arr = new JsonArray();
		for (InstalledModpack p : modpacks.values()) {
			JsonObject o = new JsonObject();
			o.addProperty("id", p.id);
			o.addProperty("slug", p.slug);
			o.addProperty("name", p.name);
			o.addProperty("version", p.version);
			o.addProperty("filename", p.filename);
			o.addProperty("mcVersion", p.mcVersion);
			o.addProperty("loader", p.loader);
			JsonArray mf = new JsonArray();
			for (String f : p.modFiles) {
				mf.add(f);
			}
			o.add("modFiles", mf);
			if (!p.resourcePacks.isEmpty()) {
				JsonArray rpa = new JsonArray();
				for (String rp : p.resourcePacks) rpa.add(rp);
				o.add("resourcePacks", rpa);
			}
			if (!p.dataPacks.isEmpty()) {
				JsonArray dpa = new JsonArray();
				for (String dp : p.dataPacks) dpa.add(dp);
				o.add("dataPacks", dpa);
			}
			arr.add(o);
		}
		return arr.toString();
	}

	private static List<String> readJsonStringArray(final JsonObject o, final String key) {
		List<String> out = new ArrayList<>();
		if (o.has(key) && o.get(key).isJsonArray()) {
			for (JsonElement fe : o.getAsJsonArray(key)) {
				if (fe != null && !fe.isJsonNull()) {
					String s = fe.getAsString();
					if (!s.isEmpty()) {
						out.add(s);
					}
				}
			}
		}
		return out;
	}

	private static String jsonStr(final JsonObject o, final String key) {
		JsonElement e = o.get(key);
		return (e != null && !e.isJsonNull()) ? e.getAsString() : "";
	}

	private static void savePersistedState() {
		try {
			WebSaves.mkdirs(DIR);
			StringBuilder sb = new StringBuilder();
			List<String> sorted = new ArrayList<>(disabledFiles);
			Collections.sort(sorted, String.CASE_INSENSITIVE_ORDER);
			for (String f : sorted) {
				sb.append("disabled=").append(f).append('\n');
			}
			WebSaves.writeFile(STATE_FILE, sb.toString().getBytes(StandardCharsets.UTF_8));
		} catch (Throwable e) {
			System.out.println("[webmods] could not save mod state: " + e);
		}
		if (modpacksDirty) {
			saveModpacksState();
		}
	}

	private static final String STORED_MOD_ERROR = "Failed to initialize (stored in browser storage)";
	private static final Set<String> probedModFiles = new LinkedHashSet<>();
	private static int removalRevision;

	private static boolean storedModFilename(final String name) {
		return name != null && name.indexOf('/') < 0 && name.indexOf('\\') < 0
			&& name.indexOf('\u0000') < 0 && name.indexOf('\u0001') < 0
			&& !ModJarInspector.looksLikeModpackFilename(name)
			&& (ModJarInspector.looksLikeModFilename(name) || name.toLowerCase(Locale.ROOT).endsWith(".zip"));
	}

	private static void markFailed(final InstalledMod mod, final String reason) {
		mod.jvmRuntimeStatus = "error";
		mod.runtimeError = mod.jvmRuntimeReason = mod.jvmSummary = reason;
	}

	private static InstalledMod unreadableMod(final String name, final String reason) {
		ModJarInspector.ModInfo info = new ModJarInspector.ModInfo(name, ModJarInspector.ModKind.INVALID,
			"", name, "", "", "", "invalid", "", 0, 0, 0, 0, false, false, Collections.emptyList(), reason);
		InstalledMod mod = new InstalledMod(name, info, 0, false);
		markFailed(mod, reason);
		return mod;
	}

	private static boolean reconcileStoredMod(final String name) {
		if (!storedModFilename(name)) return false;
		InstalledMod mod = mods.get(name);
		String failure = jsEngineFailure(name);
		if (mod == null) {
			mods.put(name, unreadableMod(name, failure.isEmpty() ? STORED_MOD_ERROR : failure));
			return true;
		}
		if (isNativeLodMod(mod)) {
			return false;
		}
		if (!failure.isEmpty() && !failure.equals(mod.runtimeError)) {
			markFailed(mod, failure);
			return true;
		}
		return false;
	}

	/** Only enumerate keys. A large mod can have dozens of pieces and no unsplit key. */
	public static void probeStoredModFiles() {
		int revision = removalRevision;
		jsProbeStoredModFiles(json -> {
			Runnable apply = () -> {
				// A read transaction started before a deletion can still see the old pieces.
				if (revision != removalRevision) {
					probeStoredModFiles();
					return;
				}
				boolean changed = false;
				probedModFiles.clear();
				for (String name : parseJsonStringList(json)) {
					if (storedModFilename(name)) {
						probedModFiles.add(name);
						changed |= reconcileStoredMod(name);
					}
				}
				if (changed) notifyChanged();
			};
			Minecraft mc = Minecraft.getInstance();
			if (mc != null) mc.execute(apply);
			else apply.run();
		});
	}

	private static void scanStorage() {
		scanStorage(null);
	}

	private static void scanStorage(final Map<String, byte[]> enabledBytesOut) {
		scanned = true;
		if (!engineSessionRead) {
			engineSessionRead = true;
			engineSessionActive = jsEngineAvailable() && jsEngineHasSession();
		}
		ensureModpacksLoaded();
		mods.clear();
		WebSaves.mkdirs(DIR);
		File dir = new File(DIR);
		String[] names = dir.list();
		try {
			for (String name : names != null ? names : new String[0]) {
				if (!storedModFilename(name)) continue;
				byte[] bytes;
				ModJarInspector.ModInfo info;
				try {
					bytes = WebSaves.readFile(DIR + "/" + name);
					if (bytes == null || bytes.length == 0) {
						mods.put(name, unreadableMod(name, "Mod file is empty or could not be read"));
						continue;
					}
					info = ModJarInspector.inspect(name, bytes);
				} catch (Throwable t) {
					mods.put(name, unreadableMod(name, "Could not read mod file: " + t));
					continue;
				}
				boolean nativeLod = isNativeLodInfo(name, info);
				boolean enabled = (info.canRunInBrowser() || isJvmTranslatableKind(info.kind) || nativeLod)
					&& !disabledFiles.contains(name);
				if (engineSessionActive && isJvmTranslatableKind(info.kind) && !nativeLod) {
					// This page was started with a choice of mods of its own (a world's, a server's): those run.
					int session = jsEngineSessionState(name);
					if (session >= 0) {
						enabled = session == 1;
					}
				}
				InstalledMod mod = new InstalledMod(name, info, bytes.length, enabled);
				if (info.kind == ModJarInspector.ModKind.INVALID) {
					markFailed(mod, info.compatibilitySummary.isEmpty() ? "Invalid mod file" : info.compatibilitySummary);
				}
				String rpName = resourcePackFileName(name);
				String legacyRpName = legacyResourcePackFileName(name);
				File rpFile = new File(RESOURCEPACKS_DIR + "/" + rpName);
				File legacyRpFile = new File(RESOURCEPACKS_DIR + "/" + legacyRpName);
				if (rpFile.exists()) {
					mod.extractedResourcePack = rpName;
					if (legacyRpFile.exists()) {
						legacyRpFile.delete();
						removeResourcePackFromRepo("file/" + legacyRpName);
					}
				} else if (legacyRpFile.exists()) {
					// Migrate legacy visible mod_*_assets.zip to hidden __mcweb_mod_*_assets.zip
					byte[] legacyBytes = WebSaves.readFile(RESOURCEPACKS_DIR + "/" + legacyRpName);
					if (legacyBytes != null && legacyBytes.length > 0) {
						try {
							WebSaves.mkdirs(RESOURCEPACKS_DIR);
							WebSaves.writeFile(RESOURCEPACKS_DIR + "/" + rpName, legacyBytes);
							legacyRpFile.delete();
							mod.extractedResourcePack = rpName;
							removeResourcePackFromRepo("file/" + legacyRpName);
						} catch (Throwable ignored) {
							mod.extractedResourcePack = legacyRpName;
						}
					} else {
						mod.extractedResourcePack = legacyRpName;
					}
				}
				String dpName = dataPackFileName(name);
				if (new File(DATAPACKS_DIR + "/" + dpName).exists()) {
					mod.extractedDataPack = dpName;
				}
				mod.jsRunning = runningJsFiles.contains(name);
				mod.jvmTranslated = runningJvmFiles.contains(name);
				if (mod.jvmTranslated) {
					pullJvmDiagnostics(mod);
				}
				mods.put(name, mod);
				if (enabled && enabledBytesOut != null && !nativeLod && (info.canRunInBrowser() || mod.canRunViaTranslator())) {
					enabledBytesOut.put(name, bytes);
				}
			}
			for (String name : parseJsonStringList(jsEngineModFiles())) reconcileStoredMod(name);
			for (String name : probedModFiles) reconcileStoredMod(name);
			syncHasJavaModsFlag();
			adoptEngineSession();
		} finally {
			if (enabledBytesOut == null) {
				ModJarInspector.clearUnzipCache();
			}
		}
	}

	private static void syncHasJavaModsFlag() {
		// The next ordinary boot reads state.txt. A world or recovery session only overrides mod.enabled.
		boolean any = false;
		for (InstalledMod mod : mods.values()) {
			if (!disabledFiles.contains(mod.file) && mod.canRunViaTranslator() && !isNativeLodMod(mod)) {
				any = true;
				break;
			}
		}
		jsSetHasJavaModsFlag(any);
	}

	private static List<InstalledMod> topoSortInstalledMods(final Collection<InstalledMod> input) {
		List<InstalledMod> list = new ArrayList<>(input);
		if (list.size() <= 1) {
			return list;
		}
		List<ModJarInspector.ModInfo> infos = new ArrayList<>(list.size());
		for (InstalledMod m : list) {
			infos.add(m != null ? m.info : null);
		}
		List<Integer> order = ModJarInspector.topoSortIndices(infos);
		List<InstalledMod> sorted = new ArrayList<>(list.size());
		for (int idx : order) {
			if (idx >= 0 && idx < list.size()) {
				sorted.add(list.get(idx));
			}
		}
		return sorted;
	}

	private static void pruneOrphanedDataPacks() {
		Set<String> validDpNames = new HashSet<>();
		for (InstalledMod mod : mods.values()) {
			if (mod.enabled && mod.info.hasData()) {
				validDpNames.add(dataPackFileName(mod.file));
			}
		}
		File dir = new File(DATAPACKS_DIR);
		String[] names = dir.list();
		if (names == null) {
			return;
		}
		for (String name : names) {
			if (name != null && name.startsWith("mod_") && name.endsWith("_data.zip") && !validDpNames.contains(name)) {
				if (new File(DATAPACKS_DIR + "/" + name).delete()) {
					System.out.println("[webmods] pruned stale/disabled mod data pack " + name);
				}
			}
		}
	}

	private static boolean needsResourcePackRefresh(final InstalledMod mod) {
		if (mod == null || !mod.info.hasAssets()) {
			return false;
		}
		if (mod.extractedResourcePack == null) {
			return true;
		}
		byte[] existing = WebSaves.readFile(RESOURCEPACKS_DIR + "/" + mod.extractedResourcePack);
		return existing == null || existing.length == 0 || !ModJarInspector.hasCurrentResourcePackRevision(existing)
			|| ModJarInspector.isPlaceholderPack(existing) != engineLoadsPacksOf(mod);
	}

	private static boolean needsDataPackRefresh(final InstalledMod mod) {
		if (mod == null || !mod.info.hasData()) {
			return false;
		}
		if (mod.extractedDataPack == null) {
			return true;
		}
		byte[] existing = WebSaves.readFile(DATAPACKS_DIR + "/" + mod.extractedDataPack);
		return existing == null || existing.length == 0 || !ModJarInspector.hasCurrentDataPackRevision(existing)
			|| ModJarInspector.isPlaceholderPack(existing) != engineLoadsPacksOf(mod);
	}

	private static void activateEnabledMods(final boolean reloadResourcesIfChanged) {
		activateEnabledMods(reloadResourcesIfChanged, null);
	}

	private static void activateEnabledMods(final boolean reloadResourcesIfChanged, final Map<String, byte[]> preloadedBytes) {
		boolean resourcePacksChanged = false;
		boolean dataPacksRefreshed = false;
		boolean anyJvmLoaded = false;
		pruneOrphanedDataPacks();
		List<InstalledMod> ordered = topoSortInstalledMods(mods.values());
		List<InstalledMod> batchJvmMods = new ArrayList<>();
		List<byte[]> batchJvmBytes = new ArrayList<>();
		try {
			for (InstalledMod mod : ordered) {
				if (!mod.enabled) {
					continue;
				}
				if (isNativeLodMod(mod)) {
					mod.jvmTranslated = true;
					mod.jvmSummary = "Native WasmGC LOD engine";
					mod.runtimeError = "";
					continue;
				}
				byte[] bytes = preloadedBytes != null ? preloadedBytes.remove(mod.file) : null;
				if (bytes == null) {
					bytes = WebSaves.readFile(DIR + "/" + mod.file);
				}
				if (bytes == null) {
					continue;
				}
				if (mod.info.isJavaScript()) {
					runJsMod(mod, bytes);
				} else if (mod.info.kind == ModJarInspector.ModKind.DATA_ASSET_MOD) {
					boolean needRp = needsResourcePackRefresh(mod);
					boolean needDp = needsDataPackRefresh(mod);
					if (needRp || needDp) {
						boolean hadRp = mod.extractedResourcePack != null;
						extractModPacksInternal(mod, bytes, false);
						if (needRp && (hadRp || mod.extractedResourcePack != null)) {
							resourcePacksChanged = true;
							dataPacksRefreshed = true;
						}
						if (needDp) {
							dataPacksRefreshed = true;
						}
					}
				} else if (mod.canRunViaTranslator()) {
					if (!shouldDeferExtractedPacks(mod)) {
						boolean fromEngine = engineLoadsPacksOf(mod);
						if (fromEngine) {
							if (mod.extractedResourcePack != null) {
								byte[] existingRp = WebSaves.readFile(RESOURCEPACKS_DIR + "/" + mod.extractedResourcePack);
								if (existingRp != null && existingRp.length > 0 && !ModJarInspector.isPlaceholderPack(existingRp)) {
									extractModPacksInternal(mod, bytes, false);
									resourcePacksChanged = true;
									dataPacksRefreshed = true;
								}
							}
							if (mod.extractedDataPack != null) {
								byte[] existingDp = WebSaves.readFile(DATAPACKS_DIR + "/" + mod.extractedDataPack);
								if (existingDp != null && existingDp.length > 0 && !ModJarInspector.isPlaceholderPack(existingDp)) {
									extractModPacksInternal(mod, bytes, false);
									dataPacksRefreshed = true;
								}
							}
						} else {
							boolean needRp = needsResourcePackRefresh(mod);
							boolean needDp = needsDataPackRefresh(mod);
							if (needRp || needDp) {
								boolean hadRp = mod.extractedResourcePack != null;
								extractModPacksInternal(mod, bytes, false);
								if (needRp && (hadRp || mod.extractedResourcePack != null)) {
									resourcePacksChanged = true;
									dataPacksRefreshed = true;
								}
								if (needDp) {
									dataPacksRefreshed = true;
								}
							}
						}
					}
					batchJvmMods.add(mod);
					batchJvmBytes.add(bytes);
				}
			}
			if (!batchJvmMods.isEmpty()) {
				runJavaModsBatch(batchJvmMods, batchJvmBytes, false);
				for (InstalledMod m : batchJvmMods) {
					if (m.jvmTranslated) {
						anyJvmLoaded = true;
						break;
					}
				}
			}
			if (dataPacksRefreshed) {
				WebSaves.flush();
			}
			boolean resourceReloadScheduled = syncExtractedResourcePacksInRepo(
				resourcePacksChanged, reloadResourcesIfChanged);
			if (anyJvmLoaded) {
				drainClientDynamicRegistryAndRefreshAttrPacks(resourceReloadScheduled);
			}
			if (anyJvmLoaded) {
				dispatchMidWorldCatchUpIfNeeded(Minecraft.getInstance());
			}
			syncLodAutoEnable();
		} finally {
			ModJarInspector.clearUnzipCache();
		}
	}

	/**
	 * Refresh live JVM runtime health metrics (hook skips, soft stubs, HUD draws, native 3D/GPU
	 * unsupported status) from {@code EaglerJvmTranslator.getModReport()} for all active Java mods.
	 * No-op when no Java mods are running.
	 */
	public static void refreshJvmDiagnostics() {
		if (runningJvmFiles.isEmpty()) {
			return;
		}
		for (InstalledMod mod : mods.values()) {
			if (mod.jvmTranslated) {
				pullJvmDiagnostics(mod);
			}
		}
	}

	private static void clearJvmFields(final InstalledMod mod) {
		mod.jvmTranslated = false;
		mod.jvmSummary = "";
		mod.jvmHasUnsupportedMixins = false;
		mod.jvmClassesLoaded = 0;
		mod.jvmEntrypointsRun = 0;
		mod.jvmMixinsAttached = 0;
		mod.jvmMixinsUnsupported = 0;
		mod.jvmSoftStubCount = 0;
		mod.jvmHookSkips = 0;
		mod.jvmHudDraws = 0;
		mod.jvmNeedsNative3DRenderer = false;
		mod.jvmImpossible = false;
		mod.jvmRuntimeStatus = "";
		mod.jvmRuntimeReason = "";
		mod.jvmLastHookError = "";
		mod.runtimeError = "";
	}

	/** Returns true when boot recovery already recorded a failure for this file. */
	private static boolean pullJvmDiagnostics(final InstalledMod mod) {
		if (mod == null) {
			return false;
		}
		String failure = jsEngineFailure(mod.file);
		if (!failure.isEmpty()) {
			markFailed(mod, failure);
			return true;
		}
		String modId = mod.info != null && mod.info.id != null ? mod.info.id : "";
		jsSyncJvmReportCache(mod.file, modId);
		mod.jvmClassesLoaded = jsJvmReportClassesLoaded(mod.file);
		mod.jvmEntrypointsRun = jsJvmReportEntrypointsRun(mod.file);
		mod.jvmMixinsAttached = jsJvmReportMixinsAttached(mod.file);
		mod.jvmMixinsUnsupported = jsJvmReportMixinsUnsupported(mod.file);
		mod.jvmSoftStubCount = jsJvmReportSoftStubCount(mod.file);
		mod.jvmHookSkips = jsJvmReportHookSkips(mod.file);
		mod.jvmHudDraws = jsJvmReportHudDraws(mod.file);
		mod.jvmNeedsNative3DRenderer = jsJvmReportNeedsNative3D(mod.file);
		mod.jvmImpossible = jsJvmReportImpossible(mod.file);
		String rStatus = jsJvmReportRuntimeStatus(mod.file);
		String rReason = jsJvmReportRuntimeReason(mod.file);
		String lastErr = jsJvmReportLastHookError(mod.file);
		mod.jvmRuntimeStatus = rStatus == null ? "" : rStatus;
		mod.jvmRuntimeReason = rReason == null ? "" : rReason;
		mod.jvmLastHookError = lastErr == null ? "" : lastErr;
		mod.jvmHasUnsupportedMixins = mod.jvmMixinsUnsupported > 0 || "partial".equals(mod.jvmRuntimeStatus);
		String summary = jsJvmReportSummary(mod.file);
		if (summary != null && !summary.isEmpty()) {
			mod.jvmSummary = summary;
		} else if (mod.jvmTranslated && mod.jvmSummary.isEmpty()) {
			mod.jvmSummary = formatJvmFallbackSummary(mod);
		}
		return false;
	}

	private static void applyJavaModLoadStatus(final InstalledMod mod, final byte[] bytes, final boolean fromToggle) {
		if (mod == null) {
			return;
		}
		ModJarInspector.ModInfo info = mod.info;
		boolean quiet = fromToggle || suppressToggleToasts;
		if (isNativeLodMod(mod)) {
			status = info.name + " enabled";
			return;
		}
		if ("restart".equals(mod.jvmRuntimeStatus)) {
			status = info.name + ": " + (mod.jvmSummary.isEmpty() ? "starts after a reload" : mod.jvmSummary);
			if (!quiet) {
				toast("Reload to start", info.name);
			}
			return;
		}
		if ("inactive".equals(mod.jvmRuntimeStatus)) {
			status = info.name + ": " + (mod.jvmRuntimeReason.isEmpty() ? "not used here" : mod.jvmRuntimeReason);
			return;
		}
		if (mod.jvmTranslated) {
			if (mod.jvmNeedsNative3DRenderer || "unsupported_3d".equals(mod.jvmRuntimeStatus)) {
				String why = !mod.jvmRuntimeReason.isEmpty() ? mod.jvmRuntimeReason : "requires native 3D world/GPU shaders";
				status = info.name + " [3D/GPU Unsupported]: " + why;
				reportModFailure(info.name, info.version, "Renderer unavailable", why);
			} else if ("error".equals(mod.jvmRuntimeStatus)) {
				String why = !mod.jvmRuntimeReason.isEmpty() ? mod.jvmRuntimeReason
					: (!mod.jvmLastHookError.isEmpty() ? mod.jvmLastHookError : "runtime hook errors");
				status = "Java mod runtime error in " + info.name + ": " + why;
				if (!jsEngineReport(mod.file)) {
					reportModFailure(info.name, info.version, "Running Java mod", why);
				}
			} else if (!mod.jvmHasUnsupportedMixins && !"partial".equals(mod.jvmRuntimeStatus) && mod.jvmHookSkips == 0) {
				status = "Loaded Java mod: " + info.name + " (offline translator: " + mod.jvmSummary + ")";
				if (!quiet) {
					toast("Loaded Java mod", info.name);
				}
			} else {
				String detail = !mod.jvmRuntimeReason.isEmpty() ? mod.jvmRuntimeReason : mod.jvmSummary;
				status = "Loaded Java mod (partial): " + info.name + " (" + detail + ")";
				if (!quiet && isBuilderConnected()) {
					toast("Loaded Java mod", info.name);
				}
			}
		} else if (pendingJvmLoads.containsKey(mod.file)) {
			status = "Loading Java runtime for " + info.name + "...";
			if (!quiet) {
				toast("Loading Java mod", info.name);
			}
		} else if (isModInBootedProfile(mod.file, info.id)) {
			status = fromToggle
				? ("Enabled " + info.displayTitle() + " (active in WASM profile)")
				: ("Active in WASM profile: " + info.displayTitle());
			if (!quiet) {
				toast("Mod active", info.displayTitle());
			}
		} else if (isBuilderConnected() && bytes != null) {
			if (fromToggle) {
				status = "Enabling " + info.displayTitle() + " - baking with local builder...";
				if (!suppressToggleToasts) {
					toast("Enabling Fabric mod", info.displayTitle());
				}
			} else {
				status = "Offline translator skipped (" + truncate(mod.runtimeError, 56) + ") - baking via local builder...";
				if (!suppressToggleToasts) {
					toast("Installing Fabric mod", info.displayTitle());
				}
				WebSaves.flush();
			}
			builderActive = true;
			jsImportFabricJar(mod.file, info.displayTitle(), Int8Array.copyFromJavaArray(bytes));
		} else {
			status = "Java mod error in " + info.name + ": " + mod.runtimeError;
		}
	}

	private static void dispatchMidWorldCatchUpIfNeeded(final Minecraft mc) {
		if (!installed || mc == null || mc.level == null || !lastInWorld || !hasActiveJvmMods) {
			return;
		}
		syncLiveState(mc);
		refreshJvmHookFlags();
		if (hasJvmServerStartHooks && (mc.hasSingleplayerServer() || WebWorkerLifecycle.active())) {
			jsDispatchJvmSimpleHook("serverStart", cachedDimension);
		}
		jsDispatchJvmWorldJoin(cachedDimension);
		if (hasJvmTagsUpdatedHooks) {
			jsDispatchJvmSimpleHook("tagsUpdated", cachedDimension);
		}
		if (hasJvmRecipesUpdatedHooks) {
			jsDispatchJvmSimpleHook("recipesUpdated", cachedDimension);
		}
		refreshJvmHookFlags();
	}

	private static void runJavaMod(final InstalledMod mod, final byte[] bytes, final boolean allowMidWorldCatchUp) {
		clearJvmFields(mod);

		if (isNativeLodMod(mod)) {
			pendingJvmLoads.remove(mod.file);
			runningJvmFiles.remove(mod.file);
			mod.jvmTranslated = true;
			mod.jvmSummary = "Native WasmGC LOD engine";
			mod.runtimeError = "";
			syncLodAutoEnable();
			return;
		}

		if (isModInBootedProfile(mod.file, mod.info.id)) {
			pendingJvmLoads.remove(mod.file);
			runningJvmFiles.remove(mod.file);
			refreshJvmHookFlags();
			return;
		}

		if (!jsHasJvmTranslator() && jsCanEnsureJvmMods()) {
			pendingJvmLoads.put(mod.file, bytes);
			mod.jvmSummary = "Loading Java runtime...";
			if (!jvmScriptsLoading) {
				jvmScriptsLoading = true;
				jsEnsureJvmMods(WebMods::onJvmModsScriptsReady);
			}
			return;
		}

		pendingJvmLoads.remove(mod.file);
		WebModDynamicRegistry.recordBlockstatePropertiesFromJar(bytes);
		jsUnloadJavaMod(mod.file);
		boolean ok = jsRunJavaJar(mod.file, mod.info.id, mod.info.name, mod.info.version, Int8Array.copyFromJavaArray(bytes));
		applySingleJvmLoadResult(mod, ok);
		if (ok) {
			drainClientDynamicRegistryAndRefreshAttrPacks();
		}
		refreshJvmHookFlags();
		if (ok && allowMidWorldCatchUp) {
			dispatchMidWorldCatchUpIfNeeded(Minecraft.getInstance());
		}
	}

	private static void applySingleJvmLoadResult(final InstalledMod mod, final boolean ok) {
		if (pullJvmDiagnostics(mod)) {
			mod.jvmTranslated = false;
			runningJvmFiles.remove(mod.file);
			return;
		}
		String summary = jsJvmReportSummary(mod.file);
		String err = jsJvmReportError(mod.file);
		if ("restart".equals(mod.jvmRuntimeStatus)) {
			// The engine that runs mods with the game takes them in at page load only: nothing failed here.
			mod.jvmTranslated = false;
			mod.jvmSummary = mod.jvmRuntimeReason.isEmpty() ? "Starts after a reload" : mod.jvmRuntimeReason;
			mod.runtimeError = "";
			runningJvmFiles.remove(mod.file);
			System.out.println("[webmods] Java mod waits for a reload (" + mod.file + "): " + mod.jvmSummary);
			return;
		}
		if ("inactive".equals(mod.jvmRuntimeStatus) || "elsewhere".equals(mod.jvmRuntimeStatus)) {
			mod.jvmTranslated = false;
			mod.jvmSummary = mod.jvmRuntimeReason.isEmpty() ? "Not used here" : mod.jvmRuntimeReason;
			mod.runtimeError = "";
			runningJvmFiles.remove(mod.file);
			return;
		}
		if (ok) {
			mod.jvmTranslated = true;
			mod.jvmSummary = (summary == null || summary.isEmpty()) ? formatJvmFallbackSummary(mod) : summary;
			mod.runtimeError = "";
			runningJvmFiles.add(mod.file);
			System.out.println("[webmods] Java mod translated offline (" + mod.file + "): " + mod.jvmSummary);
		} else {
			mod.jvmTranslated = false;
			mod.jvmSummary = summary == null ? "" : summary;
			mod.runtimeError = (err == null || err.isEmpty()) ? "Offline Java translator could not load this mod" : err;
			runningJvmFiles.remove(mod.file);
			// Linked engine reports (including nested jars) already carry a more specific stage.
			if (!isBuilderConnected() && !jsEngineReport(mod.file)) {
				reportModFailure(mod.info.name, mod.info.version, "Loading Java mod", mod.runtimeError);
			}
			System.out.println("[webmods] Java mod translation error (" + mod.file + "): " + mod.runtimeError);
		}
	}

	/**
	 * Load a topo-sorted group of JVM mods using phase-batched {@code loadJarBatch}
	 * ({@code preLaunch -> mixins -> main -> client -> finalize}) so cross-mod classes, mixins,
	 * and registries resolve cleanly across the entire pack. Falls back to single {@code loadJar}
	 * when only 1 eligible mod is present or {@code loadJarBatch} is unavailable.
	 */
	private static void runJavaModsBatch(
			final List<InstalledMod> batchMods,
			final List<byte[]> batchBytes,
			final boolean allowMidWorldCatchUp) {
		int n = Math.min(batchMods.size(), batchBytes.size());
		if (n <= 0) {
			return;
		}
		List<InstalledMod> eligibleMods = new ArrayList<>(n);
		List<byte[]> eligibleBytes = new ArrayList<>(n);
		for (int i = 0; i < n; i++) {
			InstalledMod mod = batchMods.get(i);
			byte[] bytes = batchBytes.get(i);
			if (mod == null || bytes == null || bytes.length == 0) {
				continue;
			}
			clearJvmFields(mod);
			if (isNativeLodMod(mod)) {
				pendingJvmLoads.remove(mod.file);
				runningJvmFiles.remove(mod.file);
				mod.jvmTranslated = true;
				mod.jvmSummary = "Native WasmGC LOD engine";
				mod.runtimeError = "";
				syncLodAutoEnable();
				continue;
			}
			if (isModInBootedProfile(mod.file, mod.info.id)) {
				pendingJvmLoads.remove(mod.file);
				runningJvmFiles.remove(mod.file);
				continue;
			}
			WebModDynamicRegistry.recordBlockstatePropertiesFromJar(bytes);
			eligibleMods.add(mod);
			eligibleBytes.add(bytes);
		}
		if (eligibleMods.isEmpty()) {
			refreshJvmHookFlags();
			return;
		}
		if (!jsHasJvmTranslator() && jsCanEnsureJvmMods()) {
			for (int i = 0; i < eligibleMods.size(); i++) {
				InstalledMod mod = eligibleMods.get(i);
				pendingJvmLoads.put(mod.file, eligibleBytes.get(i));
				mod.jvmSummary = "Loading Java runtime...";
			}
			if (!jvmScriptsLoading) {
				jvmScriptsLoading = true;
				jsEnsureJvmMods(WebMods::onJvmModsScriptsReady);
			}
			return;
		}
		if (eligibleMods.size() == 1 || !jsHasLoadJarBatch()) {
			boolean anyOk = false;
			for (int i = 0; i < eligibleMods.size(); i++) {
				runJavaMod(eligibleMods.get(i), eligibleBytes.get(i), false);
				if (eligibleMods.get(i).jvmTranslated) {
					anyOk = true;
				}
			}
			if (anyOk && allowMidWorldCatchUp) {
				dispatchMidWorldCatchUpIfNeeded(Minecraft.getInstance());
			}
			return;
		}
		jsBeginJavaBatch();
		for (int i = 0; i < eligibleMods.size(); i++) {
			InstalledMod mod = eligibleMods.get(i);
			pendingJvmLoads.remove(mod.file);
			jsUnloadJavaMod(mod.file);
			jsPushJavaBatchEntry(
				mod.file, mod.info.id, mod.info.name, mod.info.version,
				Int8Array.copyFromJavaArray(eligibleBytes.get(i)));
		}
		jsRunJavaBatch();
		int loadedCount = 0;
		for (InstalledMod mod : eligibleMods) {
			boolean ok = jsJvmReportOk(mod.file);
			applySingleJvmLoadResult(mod, ok);
			if (ok) {
				loadedCount++;
			}
		}
		if (loadedCount > 0) {
			drainClientDynamicRegistryAndRefreshAttrPacks();
		}
		refreshJvmHookFlags();
		if (loadedCount > 0 && allowMidWorldCatchUp) {
			dispatchMidWorldCatchUpIfNeeded(Minecraft.getInstance());
		}
	}

	private static void onJvmModsScriptsReady(final boolean ok) {
		jvmScriptsLoading = false;
		if (pendingJvmLoads.isEmpty()) {
			return;
		}
		List<Map.Entry<String, byte[]>> rawQueued = new ArrayList<>(pendingJvmLoads.entrySet());
		pendingJvmLoads.clear();
		List<ModJarInspector.ModInfo> qInfos = new ArrayList<>(rawQueued.size());
		for (Map.Entry<String, byte[]> e : rawQueued) {
			InstalledMod m = mods.get(e.getKey());
			qInfos.add(m != null ? m.info : null);
		}
		List<Integer> qOrder = ModJarInspector.topoSortIndices(qInfos);
		List<InstalledMod> readyMods = new ArrayList<>(rawQueued.size());
		List<byte[]> readyBytes = new ArrayList<>(rawQueued.size());
		for (int idx : qOrder) {
			if (idx < 0 || idx >= rawQueued.size()) {
				continue;
			}
			Map.Entry<String, byte[]> entry = rawQueued.get(idx);
			InstalledMod mod = mods.get(entry.getKey());
			if (mod == null || !mod.enabled || !mod.canRunViaTranslator()) {
				continue;
			}
			if (!ok || !jsHasJvmTranslator()) {
				mod.jvmTranslated = false;
				mod.jvmSummary = "";
				mod.runtimeError = "Failed to load offline Java mod runtime";
				reportModFailure(mod.info.name, mod.info.version, "Starting translator", mod.runtimeError);
				continue;
			}
			readyMods.add(mod);
			readyBytes.add(entry.getValue());
		}
		if (!readyMods.isEmpty()) {
			runJavaModsBatch(readyMods, readyBytes, false);
		}
		int loadedCount = 0;
		String lastLoadedName = "";
		for (InstalledMod mod : readyMods) {
			if (mod.jvmTranslated) {
				loadedCount++;
				lastLoadedName = mod.info.name;
			}
		}
		if (loadedCount > 0) {
			drainClientDynamicRegistryAndRefreshAttrPacks();
			status = loadedCount == 1
				? ("Loaded Java mod: " + lastLoadedName)
				: ("Loaded " + loadedCount + " Java mods");
			toast(loadedCount == 1 ? "Loaded Java mod" : "Loaded Java mods",
				loadedCount == 1 ? lastLoadedName : (loadedCount + " mods active"));
			dispatchMidWorldCatchUpIfNeeded(Minecraft.getInstance());
		}
		refreshJvmHookFlags();
		notifyChanged();
	}

	private static String formatJvmFallbackSummary(final InstalledMod mod) {
		StringBuilder sb = new StringBuilder();
		sb.append(mod.jvmClassesLoaded).append(mod.jvmClassesLoaded == 1 ? " class" : " classes");
		if (mod.jvmEntrypointsRun > 0) {
			sb.append(", ").append(mod.jvmEntrypointsRun).append(mod.jvmEntrypointsRun == 1 ? " entrypoint" : " entrypoints");
		}
		if (mod.jvmMixinsAttached > 0) {
			sb.append(", ").append(mod.jvmMixinsAttached).append(mod.jvmMixinsAttached == 1 ? " mixin active" : " mixins active");
		}
		if (mod.jvmMixinsUnsupported > 0) {
			sb.append(", ").append(mod.jvmMixinsUnsupported).append(" deep mixin").append(mod.jvmMixinsUnsupported == 1 ? "" : "s").append(" skipped");
		}
		return sb.toString();
	}

	private static void runJsMod(final InstalledMod mod, final byte[] bytes) {
		String source = ModJarInspector.extractJsSource(mod.file, bytes, mod.info);
		if (source == null || source.trim().isEmpty()) {
			mod.runtimeError = "Could not extract JS source";
			reportModFailure(mod.info.name, mod.info.version, "Reading JavaScript mod", mod.runtimeError);
			mod.jsRunning = false;
			runningJsFiles.remove(mod.file);
			refreshJvmHookFlags();
			return;
		}
		jsUnloadMod(mod.file);
		String err = jsEvalMod(mod.file, mod.info.id, mod.info.name, mod.info.version, source);
		if (err == null || err.isEmpty()) {
			mod.runtimeError = "";
			mod.jsRunning = true;
			runningJsFiles.add(mod.file);
		} else {
			mod.runtimeError = err;
			reportModFailure(mod.info.name, mod.info.version, "Starting JavaScript mod", err);
			mod.jsRunning = false;
			runningJsFiles.remove(mod.file);
			System.out.println("[webmods] JS mod error (" + mod.file + "): " + err);
		}
		refreshJvmHookFlags();
	}

	private static void unloadModRuntime(final InstalledMod mod, final boolean reloadResourcePacks) {
		boolean runtimeChanged = false;
		if (mod.info.isJavaScript()) {
			jsUnloadMod(mod.file);
			mod.jsRunning = false;
			runningJsFiles.remove(mod.file);
			runtimeChanged = true;
		}
		if (mod.canRunViaTranslator() || isNativeLodMod(mod)) {
			pendingJvmLoads.remove(mod.file);
			batchDeferredJvmMods.remove(mod.file);
			if (mod.canRunViaTranslator() && !isNativeLodMod(mod)) {
				jsUnloadJavaMod(mod.file);
			}
			clearJvmFields(mod);
			runningJvmFiles.remove(mod.file);
			runtimeChanged = true;
		}
		if (runtimeChanged) {
			refreshJvmHookFlags();
		}
		if (mod.extractedResourcePack != null) {
			String rpId = "file/" + mod.extractedResourcePack;
			new File(RESOURCEPACKS_DIR + "/" + mod.extractedResourcePack).delete();
			mod.extractedResourcePack = null;
			if (reloadResourcePacks) {
				removeResourcePackFromRepo(rpId);
			}
		}
		String legacyRpName = legacyResourcePackFileName(mod.file);
		File legacyRpFile = new File(RESOURCEPACKS_DIR + "/" + legacyRpName);
		if (legacyRpFile.exists()) {
			legacyRpFile.delete();
			if (reloadResourcePacks) {
				removeResourcePackFromRepo("file/" + legacyRpName);
			}
		}
		if (mod.extractedDataPack != null) {
			new File(DATAPACKS_DIR + "/" + mod.extractedDataPack).delete();
			mod.extractedDataPack = null;
		}
	}

	/**
	 * Drains pending dynamic registrations from {@code EaglerJvmBridge} on the client thread.
	 * If any new dynamic {@code minecraft:attribute} entries were registered, refreshes the
	 * sanitized {@code _data.zip} cache of enabled non-client-only JVM mods so enchantment and
	 * attribute-modifier JSONs keep references to those registered attributes without duplicating
	 * work when no mod registers attributes.
	 */
	private static boolean pendingDynamicModelReload;
	private static boolean deferredResourcePackReloadNeeded;
	private static void drainClientDynamicRegistryAndRefreshAttrPacks() {
		drainClientDynamicRegistryAndRefreshAttrPacks(false);
	}

	private static void drainClientDynamicRegistryAndRefreshAttrPacks(final boolean reloadAlreadyImminent) {
		int prevTotal = WebModDynamicRegistry.registeredCount();
		int prevBlocks = WebModDynamicRegistry.registeredBlockCount();
		int prevItems = WebModDynamicRegistry.registeredItemCount();
		WebModDynamicRegistry.drainAndRegisterFromBridge(false);
		boolean blocksOrItemsGrew = WebModDynamicRegistry.registeredBlockCount() > prevBlocks
			|| WebModDynamicRegistry.registeredItemCount() > prevItems;
		if (blocksOrItemsGrew && !reloadAlreadyImminent && batchDepth == 0) {
			scheduleCoalescedDynamicModelReload();
		}
		if (WebModDynamicRegistry.registeredCount() <= prevTotal) {
			return;
		}
		int dataMajor = currentPackMajor(PackType.SERVER_DATA, FALLBACK_DATA_FORMAT);
		int dataMinor = currentPackMinor(PackType.SERVER_DATA, 0);
		int refreshed = 0;
		try {
			for (InstalledMod mod : mods.values()) {
				if (mod == null || !mod.enabled || mod.info == null || !mod.info.hasData()
						|| mod.info.isClientSideOnly()
						|| !isJvmTranslatableKind(mod.info.kind)
						|| isModInBootedProfile(mod.file, mod.info.id)) {
					continue;
				}
				byte[] jarBytes = WebSaves.readFile(DIR + "/" + mod.file);
				if (jarBytes == null || jarBytes.length < 22) {
					continue;
				}
				byte[] dpZip = ModJarInspector.buildDataPackZip(jarBytes, mod.info, dataMajor, dataMinor, true);
				String dpName = dataPackFileName(mod.file);
				if (dpZip != null) {
					byte[] existing = mod.extractedDataPack != null ? WebSaves.readFile(DATAPACKS_DIR + "/" + dpName) : null;
					if (existing == null || !java.util.Arrays.equals(existing, dpZip)) {
						try {
							WebSaves.mkdirs(DATAPACKS_DIR);
							WebSaves.writeFile(DATAPACKS_DIR + "/" + dpName, dpZip);
							mod.extractedDataPack = dpName;
							refreshed++;
						} catch (Throwable e) {
							System.out.println("[webmods] failed to refresh data pack " + dpName + ": " + e);
						}
					}
				}
			}
		} finally {
			ModJarInspector.clearUnzipCache();
		}
		if (refreshed > 0) {
			if (batchDepth > 0) {
				batchSavesDirty = true;
			} else {
				WebSaves.flush();
			}
			System.out.println("[webmods] refreshed " + refreshed + " mod data pack(s) after dynamic attribute registration");
		}
	}

	private static void syncClientTickHook() {
		net.minecraft.client.Minecraft.webClientTickHook = (hasJsTickListeners || hasTickHooks
			|| virtualScreenOpen || WebModsClientApiV2.hasActiveInputOverride()
			|| deferredResourcePackReloadNeeded) ? WebMods::onClientTick : null;
	}

	private static void scheduleCoalescedDynamicModelReload() {
		if (pendingDynamicModelReload) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || !mc.isGameLoadFinished() || mc.getModelManager() == null || mc.getModelManager().web263Waiting()
				|| (mc.gui != null && mc.gui.overlay() != null)) {
			deferredResourcePackReloadNeeded = true;
			syncClientTickHook();
			return;
		}
		pendingDynamicModelReload = true;
		mc.execute(() -> {
			pendingDynamicModelReload = false;
			Minecraft cur = Minecraft.getInstance();
			if (cur != null && cur.isGameLoadFinished()
					&& cur.getModelManager() != null && !cur.getModelManager().web263Waiting()
					&& (cur.gui == null || cur.gui.overlay() == null)) {
				ModsScreen.invalidateNativeSpriteCache();
				cur.reloadResourcePacks();
			} else {
				deferredResourcePackReloadNeeded = true;
				syncClientTickHook();
			}
		});
	}

	private static String extractModPacksInternal(final InstalledMod mod, final byte[] bytes, final boolean activateNow) {
		int resourceMajor = currentPackMajor(PackType.CLIENT_RESOURCES, FALLBACK_RESOURCE_FORMAT);
		int resourceMinor = currentPackMinor(PackType.CLIENT_RESOURCES, 0);
		int dataMajor = currentPackMajor(PackType.SERVER_DATA, FALLBACK_DATA_FORMAT);
		int dataMinor = currentPackMinor(PackType.SERVER_DATA, 0);

		boolean extractedAssets = false;
		boolean extractedData = false;

		if (mod.info.hasAssets()) {
			boolean fromMod = engineLoadsPacksOf(mod);
			boolean sanitizeAssets = !isModInBootedProfile(mod.file, mod.info.id);
			byte[] rpZip = fromMod
				? ModJarInspector.buildPlaceholderPackZip(mod.info, false, resourceMajor)
				: ModJarInspector.buildResourcePackZip(bytes, mod.info, resourceMajor, resourceMinor, sanitizeAssets);
			if (rpZip != null) {
				String rpName = resourcePackFileName(mod.file);
				String legacyRpName = legacyResourcePackFileName(mod.file);
				try {
					WebSaves.mkdirs(RESOURCEPACKS_DIR);
					WebSaves.writeFile(RESOURCEPACKS_DIR + "/" + rpName, rpZip);
					mod.extractedResourcePack = rpName;
					extractedAssets = true;
					File legacyFile = new File(RESOURCEPACKS_DIR + "/" + legacyRpName);
					if (legacyFile.exists()) {
						legacyFile.delete();
						removeResourcePackFromRepo("file/" + legacyRpName);
					}
					System.out.println(fromMod
						? "[webmods] " + rpName + " left empty: the mod's own assets are loaded"
						: "[webmods] extracted resource pack " + rpName + " (" + rpZip.length + " bytes)");
				} catch (Throwable e) {
					System.out.println("[webmods] failed to write resource pack " + rpName + ": " + e);
				}
			} else if (!fromMod && mod.extractedResourcePack != null && needsResourcePackRefresh(mod)) {
				// Overlay-only mods can have no assets for the new pack format.
				discardStaleResourcePack(mod, activateNow);
			}
		}

		if (mod.info.hasData()) {
			// As for the assets: while the engine runs the mod, its own data is loaded through the game (the resource
			// loader of Fabric API), and a trimmed copy beside it would be read twice.
			boolean fromMod = engineLoadsPacksOf(mod);
			boolean sanitizeUnbaked = isJvmTranslatableKind(mod.info.kind)
				&& !isModInBootedProfile(mod.file, mod.info.id);
			byte[] dpZip = fromMod
				? ModJarInspector.buildPlaceholderPackZip(mod.info, true, dataMajor)
				: ModJarInspector.buildDataPackZip(bytes, mod.info, dataMajor, dataMinor, sanitizeUnbaked);
			String dpName = dataPackFileName(mod.file);
			if (dpZip != null) {
				try {
					WebSaves.mkdirs(DATAPACKS_DIR);
					WebSaves.writeFile(DATAPACKS_DIR + "/" + dpName, dpZip);
					mod.extractedDataPack = dpName;
					extractedData = true;
					System.out.println(fromMod
						? "[webmods] " + dpName + " left empty: the mod's own data is loaded"
						: "[webmods] extracted data pack " + dpName + " (" + dpZip.length + " bytes"
							+ (sanitizeUnbaked ? ", sanitized" : "") + ")");
				} catch (Throwable e) {
					System.out.println("[webmods] failed to write data pack " + dpName + ": " + e);
				}
			} else {
				new File(DATAPACKS_DIR + "/" + dpName).delete();
				mod.extractedDataPack = null;
			}
		}

		if (extractedAssets && activateNow) {
			activateResourcePackInRepo("file/" + mod.extractedResourcePack);
		}

		if (extractedAssets && extractedData) {
			return "resource pack active & data pack ready for new worlds";
		}
		if (extractedAssets) {
			return "resource pack extracted & active";
		}
		if (extractedData) {
			return "data pack ready for new worlds";
		}
		return "no pack entries extracted";
	}

	private static void activateResourcePackInRepo(final String packId) {
		if (batchDepth > 0) {
			batchRemovedPacks.remove(packId);
			batchAddedPacks.add(packId);
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) {
			return;
		}
		PackRepository repo = mc.getResourcePackRepository();
		repo.reload();
		if (!repo.getAvailableIds().contains(packId)) {
			System.out.println("[webmods] extracted resource pack " + packId + " not listed by PackRepository");
			return;
		}
		List<String> selected = new ArrayList<>(repo.getSelectedIds());
		if (!selected.contains(packId)) {
			selected.add(packId);
		}
		repo.setSelected(selected);
		List<String> previous = List.copyOf(mc.options.resourcePacks);
		mc.options.updateResourcePacks(repo);
		ModsScreen.invalidateNativeSpriteCache();
		if (previous.equals(mc.options.resourcePacks)) {
			mc.reloadResourcePacks();
		}
	}

	private static void applyBatchResourcePackChanges(final List<String> added, final List<String> removed) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) {
			return;
		}
		PackRepository repo = mc.getResourcePackRepository();
		List<String> selected = new ArrayList<>(repo.getSelectedIds());
		boolean changed = false;
		for (String id : removed) {
			if (selected.remove(id)) {
				changed = true;
			}
		}
		repo.reload();
		boolean anyAddedAvailable = false;
		for (String id : added) {
			if (repo.getAvailableIds().contains(id)) {
				anyAddedAvailable = true;
				if (!selected.contains(id)) {
					selected.add(id);
					changed = true;
				}
			}
		}
		if (!changed && !anyAddedAvailable) {
			return;
		}
		repo.setSelected(selected);
		List<String> previous = List.copyOf(mc.options.resourcePacks);
		mc.options.updateResourcePacks(repo);
		ModsScreen.invalidateNativeSpriteCache();
		if (anyAddedAvailable && previous.equals(mc.options.resourcePacks)) {
			mc.reloadResourcePacks();
		}
	}

	private static void enableExtractedResourcePacksInRepo() {
		enableExtractedResourcePacksInRepo(false);
	}

	private static void enableExtractedResourcePacksInRepo(final boolean forceReload) {
		syncExtractedResourcePacksInRepo(forceReload, true);
	}

	/**
	 * Ensure every enabled mod's extracted resource pack is selected in {@link PackRepository} and
	 * persisted in {@code options.resourcePacks}. When {@code allowImmediateReload} is false (or
	 * initial boot / deferred model loading is still in progress), updates options without starting
	 * an overlapping reload and schedules a single coalesced reload once boot completes.
	 *
	 * @return {@code true} if a resource pack reload was triggered or scheduled
	 */
	private static boolean syncExtractedResourcePacksInRepo(
			final boolean forceReload, final boolean allowImmediateReload) {
		boolean anyEnabledExtracted = false;
		for (InstalledMod mod : mods.values()) {
			if (mod.enabled && mod.extractedResourcePack != null && !engineLoadsPacksOf(mod)) {
				anyEnabledExtracted = true;
				break;
			}
		}
		if (!anyEnabledExtracted && !forceReload) {
			return false;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) {
			return false;
		}
		PackRepository repo = mc.getResourcePackRepository();
		repo.reload();
		List<String> selected = new ArrayList<>(repo.getSelectedIds());
		boolean changed = false;
		for (InstalledMod mod : mods.values()) {
			if (mod.enabled && mod.extractedResourcePack != null && !engineLoadsPacksOf(mod)) {
				String id = "file/" + mod.extractedResourcePack;
				if (repo.getAvailableIds().contains(id) && !selected.contains(id)) {
					selected.add(id);
					changed = true;
				}
			}
		}
		boolean reloadTriggered = false;
		if (changed) {
			repo.setSelected(selected);
			boolean canReloadNow = allowImmediateReload
				&& mc.isGameLoadFinished()
				&& (mc.getModelManager() == null || !mc.getModelManager().web263Waiting())
				&& (mc.gui == null || mc.gui.overlay() == null);
			if (canReloadNow) {
				List<String> previous = List.copyOf(mc.options.resourcePacks);
				mc.options.updateResourcePacks(repo);
				ModsScreen.invalidateNativeSpriteCache();
				reloadTriggered = !previous.equals(mc.options.resourcePacks);
			} else {
				syncOptionsResourcePacksWithoutReload(mc, repo);
				ModsScreen.invalidateNativeSpriteCache();
			}
		}
		if ((changed || forceReload) && !reloadTriggered) {
			ModsScreen.invalidateNativeSpriteCache();
			scheduleCoalescedDynamicModelReload();
			return true;
		}
		return reloadTriggered;
	}

	private static void syncOptionsResourcePacksWithoutReload(final Minecraft mc, final PackRepository repo) {
		List<String> prevSelected = List.copyOf(mc.options.resourcePacks);
		List<String> prevIncompatible = List.copyOf(mc.options.incompatibleResourcePacks);
		mc.options.resourcePacks.clear();
		mc.options.incompatibleResourcePacks.clear();
		for (Pack pack : repo.getSelectedPacks()) {
			if (!pack.isFixedPosition()) {
				mc.options.resourcePacks.add(pack.getId());
				if (!pack.getCompatibility().isCompatible()) {
					mc.options.incompatibleResourcePacks.add(pack.getId());
				}
			}
		}
		if (!prevSelected.equals(mc.options.resourcePacks)
				|| !prevIncompatible.equals(mc.options.incompatibleResourcePacks)) {
			mc.options.save();
		}
	}

	private static void discardStaleResourcePack(final InstalledMod mod, final boolean activateNow) {
		String name = mod.extractedResourcePack;
		new File(RESOURCEPACKS_DIR + "/" + name).delete();
		mod.extractedResourcePack = null;
		removeResourcePackFromRepo("file/" + name, activateNow);
	}

	private static void removeResourcePackFromRepo(final String packId) {
		removeResourcePackFromRepo(packId, true);
	}

	private static void removeResourcePackFromRepo(final String packId, final boolean allowImmediateReload) {
		if (batchDepth > 0) {
			batchAddedPacks.remove(packId);
			batchRemovedPacks.add(packId);
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) {
			return;
		}
		PackRepository repo = mc.getResourcePackRepository();
		List<String> selected = new ArrayList<>(repo.getSelectedIds());
		boolean wasSelected = selected.remove(packId);
		repo.reload();
		if (wasSelected) {
			repo.setSelected(selected);
			if (allowImmediateReload) {
				mc.options.updateResourcePacks(repo);
			} else {
				syncOptionsResourcePacksWithoutReload(mc, repo);
			}
		}
	}

	private static int currentPackMajor(final PackType type, final int fallback) {
		try {
			PackFormat fmt = SharedConstants.getCurrentVersion().packVersion(type);
			return fmt != null ? fmt.major() : fallback;
		} catch (Throwable e) {
			return fallback;
		}
	}

	private static int currentPackMinor(final PackType type, final int fallback) {
		try {
			PackFormat fmt = SharedConstants.getCurrentVersion().packVersion(type);
			return fmt != null ? fmt.minor() : fallback;
		} catch (Throwable e) {
			return fallback;
		}
	}

	private static String resourcePackFileName(final String modFile) {
		return "__mcweb_mod_" + ModJarInspector.stemForPack(modFile) + "_assets.zip";
	}

	private static String legacyResourcePackFileName(final String modFile) {
		return "mod_" + ModJarInspector.stemForPack(modFile) + "_assets.zip";
	}

	private static String dataPackFileName(final String modFile) {
		return ModJarInspector.dataPackFileNameFor(modFile);
	}

	/**
	 * True when the linked mod engine is available for this Java mod and the current page did not start with it,
	 * so its assets and data must not be extracted or live-reloaded before the player chooses to reload.
	 */
	private static boolean shouldDeferExtractedPacks(final @Nullable InstalledMod mod) {
		return mod != null && isEngineMod(mod) && jsEngineAvailable() && !engineStartedWith(mod.file);
	}

	/**
	 * True when the game gets this mod's assets from the mod itself on this page: the engine runs the mod, and
	 * with it a mod that hands every mod's files to the game (the resource loader of Fabric API), as on an
	 * install of Fabric. The pack extracted here is trimmed for mods that do not run, and would lie on top of
	 * the real files. {@code ?modpacks=0} keeps it, to compare.
	 */
	private static boolean engineLoadsPacksOf(final @Nullable InstalledMod mod) {
		return mod != null && isEngineMod(mod) && jsEngineRunsWithPacks(mod.file)
			&& net.minecraft.client.web.WebWorkerTransport.queryInt("modpacks", 1) != 0;
	}

	@JSBody(params = {"file"},
		script = "var s = typeof self !== 'undefined' ? self.__minecraftEngineSite : null;"
		+ "return !!(s && s.mode === 'engine' && s.packs === true && s.runs && s.runs[file] === true);")
	private static native boolean jsEngineRunsWithPacks(String file);

	@JSBody(script = "if (typeof window !== 'undefined' && window.EaglerMods) { window.EaglerMods._modListEpoch = (window.EaglerMods._modListEpoch | 0) + 1; }")
	private static native void jsBumpModListEpoch();

	private static void notifyChanged() {
		jsBumpModListEpoch();
		Runnable r = onChanged;
		if (r != null) {
			r.run();
		}
	}

	private static String truncate(final String s, final int max) {
		if (s == null) {
			return "";
		}
		return s.length() > max ? s.substring(0, max) + "..." : s;
	}

	@JSBody(params = { "name", "version", "stage", "detail" }, script = ""
		+ "var shell = typeof window !== 'undefined' && window.MinecraftWeb;"
		+ "if (shell && shell.modFailure) { shell.modFailure({mod:name, version:version, stage:stage, detail:detail || 'Unknown error'}); }")
	public static native void reportModFailure(String name, String version, String stage, String detail);

	public static void toast(final String title, final String message) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.gui == null) {
			return;
		}
		SystemToast.add(
			mc.gui.toastManager(),
			SystemToast.SystemToastId.PERIODIC_NOTIFICATION,
			Component.literal(title == null ? "Notice" : title),
			Component.literal(message == null ? "" : message));
	}

	public static void chatLocal(final String message) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.gui == null || mc.gui.hud == null || message == null) {
			return;
		}
		mc.gui.hud.getChat().addClientSystemMessage(Component.literal(message));
	}

	public static void sendChatOrCommand(final String text) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || text == null || text.isEmpty()) {
			return;
		}
		ClientPacketListener conn = mc.getConnection();
		if (conn == null) {
			return;
		}
		boolean prev = inModSendChat;
		inModSendChat = true;
		try {
			if (text.startsWith("/")) {
				String cmd = text.substring(1).trim();
				if (cmd.isEmpty()) {
					return;
				}
				if (!prev && installed && (hasJvmCommandSendHooks || hasActiveJvmMods)) {
					String rewritten = jsDispatchBridgeCommandSendEx(cmd);
					if (rewritten == null) {
						return;
					}
					cmd = rewritten.trim();
					if (cmd.isEmpty()) {
						return;
					}
				}
				conn.sendCommand(cmd);
			} else {
				conn.sendChat(text);
			}
		} finally {
			inModSendChat = prev;
		}
	}

	public static void actionBar(final String message) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.gui == null || mc.gui.hud == null) {
			return;
		}
		mc.gui.hud.setOverlayMessage(Component.literal(message == null ? "" : message), false);
	}

	private static void reloadResources() {
		Minecraft mc = Minecraft.getInstance();
		ModsScreen.invalidateNativeSpriteCache();
		if (mc != null) {
			mc.reloadResourcePacks();
		}
	}

	private static void openModsScreen() {
		Minecraft mc = Minecraft.getInstance();
		if (mc != null && mc.gui != null) {
			mc.gui.setScreen(new ModsScreen(mc.gui.screen(), mc.options));
		}
	}

	private static String acceptFromJsText(final String filename, final String source) {
		if (filename == null || source == null) {
			return "missing filename or source";
		}
		String err = accept(filename, source.getBytes(StandardCharsets.UTF_8));
		return err == null ? "" : err;
	}

	private static boolean setEnabledFromJs(final String filename, final boolean enabled) {
		boolean changed = setEnabled(filename, enabled);
		if (changed) {
			notifyChanged();
		}
		return changed;
	}

	private static void removeFromJs(final String filename) {
		remove(filename);
		notifyChanged();
	}

	private static int removeBatchFromJsJson(final String filesJson) {
		List<String> files = parseJsonStringList(filesJson);
		return removeBatch(files);
	}

	private static int applyPendingChangesFromJsJson(final String removalsJson, final String enabledJson) {
		List<String> removals = parseJsonStringList(removalsJson);
		Map<String, Boolean> toggles = new LinkedHashMap<>();
		if (enabledJson != null && !enabledJson.isEmpty()) {
			try {
				JsonElement el = JsonParser.parseString(enabledJson);
				if (el != null && el.isJsonObject()) {
					for (Map.Entry<String, JsonElement> e : el.getAsJsonObject().entrySet()) {
						if (e.getValue() != null && !e.getValue().isJsonNull()) {
							toggles.put(e.getKey(), e.getValue().getAsBoolean());
						}
					}
				}
			} catch (Throwable ignored) {
			}
		}
		return applyPendingChanges(removals, toggles);
	}

	private static List<String> parseJsonStringList(final String json) {
		if (json == null || json.isEmpty()) {
			return Collections.emptyList();
		}
		List<String> out = new ArrayList<>();
		try {
			JsonElement el = JsonParser.parseString(json);
			if (el != null && el.isJsonArray()) {
				for (JsonElement item : el.getAsJsonArray()) {
					if (item != null && !item.isJsonNull()) {
						String s = item.getAsString();
						if (!s.isEmpty()) {
							out.add(s);
						}
					}
				}
			}
		} catch (Throwable ignored) {
		}
		return out;
	}

	private static void reloadAllMods() {
		for (InstalledMod mod : mods.values()) {
			if (mod.info.isJavaScript()) {
				jsUnloadMod(mod.file);
				mod.jsRunning = false;
				runningJsFiles.remove(mod.file);
			}
			if (mod.canRunViaTranslator()) {
				jsUnloadJavaMod(mod.file);
				mod.jvmTranslated = false;
				runningJvmFiles.remove(mod.file);
			}
		}
		refreshJvmHookFlags();
		loadPersistedState();
		Map<String, byte[]> preloaded = new HashMap<>();
		try {
			scanStorage(preloaded);
			activateEnabledMods(true, preloaded);
		} finally {
			preloaded.clear();
			ModJarInspector.clearUnzipCache();
		}
		refreshJvmHookFlags();
		notifyChanged();
	}

	private static double safeDouble(final double v) {
		return Double.isFinite(v) ? v : 0.0;
	}

	private static float safeFloat(final float v) {
		return Float.isFinite(v) ? v : 0.0F;
	}

	private static String itemIdString(final ItemStack stack) {
		if (stack == null || stack.isEmpty()) {
			return "minecraft:air";
		}
		return WebModsWorldBridge.itemIdString(stack.getItem());
	}

	private static void syncLiveStateFromJs() {
		syncLiveState(Minecraft.getInstance());
	}

	private static void syncLiveState(final Minecraft mc) {
		lastSyncTickCounter = tickCounter;
		int fps = mc == null ? 0 : mc.getFps();
		ClientLevel lvl = mc == null ? null : mc.level;
		boolean inWorld = lvl != null;
		boolean paused = mc != null && mc.isPaused();
		Screen scr = mc != null && mc.gui != null ? mc.gui.screen() : null;
		Window win = mc == null ? null : mc.getWindow();
		int guiScale = win != null ? win.getGuiScale() : 1;
		int guiW = win != null ? win.getGuiScaledWidth() : 0;
		int guiH = win != null ? win.getGuiScaledHeight() : 0;
		int winW = win != null ? (win.getScreenWidth() > 0 ? win.getScreenWidth() : win.getWidth()) : 0;
		int winH = win != null ? (win.getScreenHeight() > 0 ? win.getScreenHeight() : win.getHeight()) : 0;

		int renderDistance = 8;
		int fov = 70;
		double gamma = 0.5;
		if (mc != null && mc.options != null) {
			Integer rdVal = mc.options.renderDistance().get();
			if (rdVal != null) {
				renderDistance = rdVal.intValue();
			}
			Integer fovVal = mc.options.fov().get();
			if (fovVal != null) {
				fov = fovVal.intValue();
			}
			Double gammaVal = mc.options.gamma().get();
			if (gammaVal != null) {
				gamma = safeDouble(gammaVal.doubleValue());
			}
		}
		if (!Float.isNaN(webGammaOverride)) {
			gamma = safeDouble(webGammaOverride);
		}

		LocalPlayer p = mc == null ? null : mc.player;
		boolean hasPlayer = p != null;
		double x = 0.0;
		double y = 0.0;
		double z = 0.0;
		double vx = 0.0;
		double vy = 0.0;
		double vz = 0.0;
		float yaw = 0.0F;
		float pitch = 0.0F;
		float health = 20.0F;
		float maxHealth = 20.0F;
		float absorption = 0.0F;
		float saturation = 0.0F;
		float exhaustion = 0.0F;
		float xpProgress = 0.0F;
		int food = 20;
		int armor = 0;
		int xpLevel = 0;
		int mainCount = 0;
		int mainDmg = 0;
		int mainMaxDmg = 0;
		int offCount = 0;
		int offDmg = 0;
		int offMaxDmg = 0;
		float attackStrengthScale = 1.0F;
		int airSupply = 300;
		int maxAirSupply = 300;
		int useItemRemainingTicks = 0;
		int mainFoodNut = 0;
		float mainFoodSat = 0.0F;
		int offFoodNut = 0;
		float offFoodSat = 0.0F;
		int extFlags = 0;
		int flagsBitmask = 0;
		if (inWorld) {
			flagsBitmask |= 1;
		}
		if (paused) {
			flagsBitmask |= 2;
		}

		ItemStack mainHand = null;
		ItemStack offHand = null;
		boolean mainEmpty = true;
		boolean offEmpty = true;
		GameType gt = null;
		if (hasPlayer) {
			flagsBitmask |= 4;
			x = safeDouble(p.getX());
			y = safeDouble(p.getY());
			z = safeDouble(p.getZ());
			Vec3 vel = p.getDeltaMovement();
			if (vel != null) {
				vx = safeDouble(vel.x);
				vy = safeDouble(vel.y);
				vz = safeDouble(vel.z);
			}
			yaw = safeFloat(p.getYRot());
			pitch = safeFloat(p.getXRot());
			health = safeFloat(p.getHealth());
			maxHealth = safeFloat(p.getMaxHealth());
			absorption = safeFloat(p.getAbsorptionAmount());
			FoodData foodData = p.getFoodData();
			if (foodData != null) {
				food = foodData.getFoodLevel();
				saturation = safeFloat(foodData.getSaturationLevel());
			}
			armor = p.getArmorValue();
			xpLevel = p.experienceLevel;
			xpProgress = safeFloat(p.experienceProgress);
			if (p.isSprinting()) {
				flagsBitmask |= 8;
			}
			if (p.isShiftKeyDown()) {
				flagsBitmask |= 16;
			}
			if (p.isCrouching()) {
				flagsBitmask |= 32;
			}
			if (p.onGround()) {
				flagsBitmask |= 64;
			}
			if (p.isInWater()) {
				flagsBitmask |= 128;
			}
			if (p.isUnderWater()) {
				flagsBitmask |= 256;
			}
			if (p.isFallFlying()) {
				flagsBitmask |= 512;
			}
			if (p.getVehicle() != null) {
				flagsBitmask |= 1024;
			}
			if (p.input != null && p.input.keyPresses.jump()) {
				flagsBitmask |= 16384;
			}
			mainHand = p.getMainHandItem();
			offHand = p.getOffhandItem();
			mainEmpty = mainHand == null || mainHand.isEmpty();
			offEmpty = offHand == null || offHand.isEmpty();
			extFlags |= 2048;
			attackStrengthScale = safeFloat(p.getAttackStrengthScale(0.0F));
			airSupply = p.getAirSupply();
			maxAirSupply = Math.max(1, p.getMaxAirSupply());
			if (p.isUsingItem()) {
				extFlags |= 1;
				useItemRemainingTicks = Math.max(0, p.getUseItemRemainingTicks());
			}
			if (p.isBlocking()) {
				extFlags |= 2;
			}
			if (p.isFallFlying()) {
				extFlags |= 4;
			}
			if (p.isSprinting()) {
				extFlags |= 8;
			}
			if (p.isCrouching()) {
				extFlags |= 16;
			}
			if (!mainEmpty) {
				mainCount = mainHand.getCount();
				mainDmg = mainHand.getDamageValue();
				mainMaxDmg = mainHand.getMaxDamage();
				if (mainHand.isEnchanted()) {
					extFlags |= 32;
				}
				FoodProperties mfp = mainHand.get(DataComponents.FOOD);
				if (mfp != null) {
					mainFoodNut = mfp.nutrition();
					mainFoodSat = safeFloat(mfp.saturation());
					if (mfp.canAlwaysEat()) {
						extFlags |= 128;
					}
				}
				if (mainHand.get(DataComponents.CONSUMABLE) != null) {
					extFlags |= 256;
				}
			}
			if (!offEmpty) {
				offCount = offHand.getCount();
				offDmg = offHand.getDamageValue();
				offMaxDmg = offHand.getMaxDamage();
				if (offHand.isEnchanted()) {
					extFlags |= 64;
				}
				FoodProperties ofp = offHand.get(DataComponents.FOOD);
				if (ofp != null) {
					offFoodNut = ofp.nutrition();
					offFoodSat = safeFloat(ofp.saturation());
					if (ofp.canAlwaysEat()) {
						extFlags |= 512;
					}
				}
				if (offHand.get(DataComponents.CONSUMABLE) != null) {
					extFlags |= 1024;
				}
			}
			if (mc.gameMode != null) {
				gt = mc.gameMode.getPlayerMode();
			}
			// Estimate client-side food exhaustion using exact vanilla MC rates (sprint/swim/jump/Hunger effect)
			if (p != lastPlayer) {
				trackedExhaustion = 0.0F;
				lastTrackedFood = food;
				lastTrackedSaturation = saturation;
				lastExhX = x;
				lastExhZ = z;
				lastExhOnGround = p.onGround();
				lastExhTick = tickCounter;
			} else if (inWorld && !paused) {
				if ((lastTrackedFood >= 0 && food < lastTrackedFood)
						|| (lastTrackedSaturation >= 0.0F && saturation < lastTrackedSaturation - 0.01F)) {
					trackedExhaustion = Math.max(0.0F, trackedExhaustion - 4.0F);
				}
				if (gt != GameType.CREATIVE && gt != GameType.SPECTATOR
						&& Double.isFinite(lastExhX) && Double.isFinite(lastExhZ)) {
					double ddx = x - lastExhX;
					double ddz = z - lastExhZ;
					double hDist = Math.hypot(ddx, ddz);
					if (hDist > 0.001 && hDist < 8.0) {
						if (p.isSwimming() || p.isUnderWater()) {
							trackedExhaustion += (float) (hDist * 0.01);
						} else if (p.isSprinting() && p.onGround()) {
							trackedExhaustion += (float) (hDist * 0.1);
						}
					}
					if (lastExhOnGround && !p.onGround() && vy > 0.25) {
						trackedExhaustion += p.isSprinting() ? 0.2F : 0.05F;
					}
					if (tickCounter != lastExhTick) {
						long dticks = lastExhTick < 0L ? 1L : Math.min(20L, Math.max(1L, tickCounter - lastExhTick));
						MobEffectInstance hungerInst = p.getEffect(MobEffects.HUNGER);
						if (hungerInst != null) {
							trackedExhaustion += 0.005F * (hungerInst.getAmplifier() + 1) * dticks;
						}
						lastExhTick = tickCounter;
					}
					if (trackedExhaustion > 4.0F) {
						trackedExhaustion = 4.0F;
					}
				}
				lastTrackedFood = food;
				lastTrackedSaturation = saturation;
				lastExhX = x;
				lastExhZ = z;
				lastExhOnGround = p.onGround();
			}
			exhaustion = trackedExhaustion;
		}

		double gameTime = 0.0;
		double dayTime = 0.0;
		if (inWorld) {
			gameTime = (double) lvl.getGameTime();
			dayTime = (double) lvl.getDefaultClockTime();
			if (lvl.isRaining()) {
				flagsBitmask |= 2048;
			}
			if (lvl.isThundering()) {
				flagsBitmask |= 4096;
			}
		}
		if (mc != null && ((mc.gui != null && mc.gui.hud != null
				&& mc.getDebugOverlay() != null && mc.getDebugOverlay().showDebugScreen())
				|| (mc.debugEntries != null && mc.debugEntries.isOverlayVisible()))) {
			flagsBitmask |= 8192;
		}
		if (mc != null && mc.isWindowActive()) {
			flagsBitmask |= 32768;
		}

		// Only resolve and push string fields when the underlying Java reference actually changed
		Object dimObj = inWorld ? lvl.dimension() : null;
		Object mainItemObj = mainEmpty ? null : mainHand.getItem();
		Object offItemObj = offEmpty ? null : offHand.getItem();
		Object userObj = mc != null ? mc.getUser() : null;

		String dimOut = null;
		String scrNameOut = null;
		String scrTitleOut = null;
		String mainOut = null;
		String offOut = null;
		String pNameOut = null;
		String pUuidOut = null;
		String gmOut = null;
		String userOut = null;
		String profOut = null;
		boolean stringsDirty = false;

		if (!liveStateStringsInit) {
			liveStateStringsInit = true;
			lastDimension = dimObj;
			lastScreen = scr;
			lastMainItem = mainItemObj;
			lastOffItem = offItemObj;
			lastPlayer = p;
			lastGameType = gt;
			lastUser = userObj;
			cachedDimension = inWorld ? lvl.dimension().identifier().toString() : "";
			cachedScreenName = scr == null ? "" : scr.getClass().getSimpleName();
			cachedScreenTitle = scr == null ? "" : scr.getTitle().getString();
			dimOut = cachedDimension;
			scrNameOut = cachedScreenName;
			scrTitleOut = cachedScreenTitle;
			mainOut = mainEmpty ? "minecraft:air" : itemIdString(mainHand);
			offOut = offEmpty ? "minecraft:air" : itemIdString(offHand);
			pNameOut = hasPlayer ? p.getName().getString() : "";
			pUuidOut = (hasPlayer && p.getUUID() != null) ? p.getUUID().toString() : "";
			gmOut = gt != null ? gt.getName() : "";
			userOut = userObj != null ? mc.getUser().getName() : "";
			profOut = bootedProfile.isEmpty() ? "vanilla" : bootedProfile;
			stringsDirty = true;
		} else {
			if (dimObj != lastDimension) {
				lastDimension = dimObj;
				cachedDimension = inWorld ? lvl.dimension().identifier().toString() : "";
				dimOut = cachedDimension;
				stringsDirty = true;
			}
			if (scr != lastScreen) {
				lastScreen = scr;
				cachedScreenName = scr == null ? "" : scr.getClass().getSimpleName();
				cachedScreenTitle = scr == null ? "" : scr.getTitle().getString();
				scrNameOut = cachedScreenName;
				scrTitleOut = cachedScreenTitle;
				stringsDirty = true;
			}
			if (mainItemObj != lastMainItem) {
				lastMainItem = mainItemObj;
				mainOut = mainEmpty ? "minecraft:air" : itemIdString(mainHand);
				stringsDirty = true;
			}
			if (offItemObj != lastOffItem) {
				lastOffItem = offItemObj;
				offOut = offEmpty ? "minecraft:air" : itemIdString(offHand);
				stringsDirty = true;
			}
			if (p != lastPlayer) {
				lastPlayer = p;
				pNameOut = hasPlayer ? p.getName().getString() : "";
				pUuidOut = (hasPlayer && p.getUUID() != null) ? p.getUUID().toString() : "";
				stringsDirty = true;
			}
			if (gt != lastGameType) {
				lastGameType = gt;
				gmOut = gt != null ? gt.getName() : "";
				stringsDirty = true;
			}
			if (userObj != lastUser) {
				lastUser = userObj;
				userOut = userObj != null ? mc.getUser().getName() : "";
				stringsDirty = true;
			}
		}

		if (stringsDirty) {
			jsPushLiveStrings(dimOut, scrNameOut, scrTitleOut, mainOut, offOut, pNameOut, pUuidOut, gmOut, userOut, profOut);
		}
		if (mc != null && mc.options != null && mc.options.smoothCamera) {
			extFlags |= 4096;
		}
		int selectedHotbarSlot = 0;
		int playerEntityId = 0;
		double eyeHeight = 1.62;
		double walkPos = 0.0;
		double walkSpeed = 0.0;
		double walkSpeedOld = 0.0;
		// MouseHandler.xpos/ypos and the pressed buttons: mods read the cursor on vanilla screens too.
		double mouseX = 0.0;
		double mouseY = 0.0;
		int mouseButtons = 0;
		if (mc != null && mc.mouseHandler != null && mc.getWindow() != null) {
			com.mojang.blaze3d.platform.Window mouseWin = mc.getWindow();
			double scaleX = mouseWin.getGuiScaledWidth() > 0
				? ((double) mouseWin.getScreenWidth() / (double) mouseWin.getGuiScaledWidth()) : 1.0;
			double scaleY = mouseWin.getGuiScaledHeight() > 0
				? ((double) mouseWin.getScreenHeight() / (double) mouseWin.getGuiScaledHeight()) : 1.0;
			mouseX = mc.mouseHandler.getScaledXPos(mouseWin) * scaleX;
			mouseY = mc.mouseHandler.getScaledYPos(mouseWin) * scaleY;
			int sdlMask = org.lwjgl.sdl.SDLMouse.SDL_GetMouseState(null, null);
			mouseButtons = ((sdlMask & org.lwjgl.sdl.SDLMouse.SDL_BUTTON_LMASK) != 0 ? 1 : 0)
				| ((sdlMask & org.lwjgl.sdl.SDLMouse.SDL_BUTTON_RMASK) != 0 ? 2 : 0)
				| ((sdlMask & org.lwjgl.sdl.SDLMouse.SDL_BUTTON_MMASK) != 0 ? 4 : 0);
		}
		if (hasPlayer) {
			selectedHotbarSlot = p.getInventory() != null ? p.getInventory().getSelectedSlot() : 0;
			playerEntityId = p.getId();
			eyeHeight = p.getEyeHeight();
			// Mods read the local player's walkAnimation (limb swing): position, speed and the previous speed.
			walkPos = p.walkAnimation.position();
			walkSpeed = p.walkAnimation.speed();
			walkSpeedOld = p.walkAnimation.speed(0.0F);
			if (p.isOnFire()) extFlags |= 8192;
			if (gt == GameType.CREATIVE) extFlags |= 16384;
			if (gt == GameType.SPECTATOR) extFlags |= 32768;
			if (p.isSleeping()) extFlags |= 65536;
		}
		int cameraTypeOrd = (mc != null && mc.options != null) ? mc.options.getCameraType().ordinal() : 0;
		int difficultyOrd = 0;
		double spawnX = 0.0;
		double spawnY = 0.0;
		double spawnZ = 0.0;
		if (inWorld && lvl.getLevelData() != null) {
			difficultyOrd = lvl.getLevelData().getDifficulty().ordinal();
			net.minecraft.world.level.storage.LevelData.RespawnData rd = lvl.getRespawnData();
			if (rd != null && rd.pos() != null) {
				spawnX = rd.pos().getX();
				spawnY = rd.pos().getY();
				spawnZ = rd.pos().getZ();
			}
		}
		int toolHighlightTimer = (mc != null && mc.gui != null && mc.gui.hud != null)
			? mc.gui.hud.webGetToolHighlightTimer() : 0;
		int guiSizePacked = (clampU16(guiW) << 16) | clampU16(guiH);
		int winSizePacked = (clampU16(winW) << 16) | clampU16(winH);
		int uiPacked = (clampU8(guiScale) << 24) | (clampU8(renderDistance) << 16)
			| (clampU8(fov) << 8) | clampU8(toolHighlightTimer);
		int statsPacked = (clampU8(food) << 24) | (clampU8(armor) << 16) | clampU16(xpLevel);
		int handCountsPacked = (clampU16(mainCount) << 16) | clampU16(offCount);
		int mainDurPacked = (clampU16(mainDmg) << 16) | clampU16(mainMaxDmg);
		int offDurPacked = (clampU16(offDmg) << 16) | clampU16(offMaxDmg);
		double[] ln = liveNumScratch;
		ln[0] = flagsBitmask;
		ln[1] = fps;
		ln[2] = guiSizePacked;
		ln[3] = winSizePacked;
		ln[4] = uiPacked;
		ln[5] = gameTime;
		ln[6] = dayTime;
		ln[7] = (double) frameCounter;
		ln[8] = (double) tickCounter;
		ln[9] = gamma;
		ln[10] = x;
		ln[11] = y;
		ln[12] = z;
		ln[13] = vx;
		ln[14] = vy;
		ln[15] = vz;
		ln[16] = yaw;
		ln[17] = pitch;
		ln[18] = health;
		ln[19] = maxHealth;
		ln[20] = absorption;
		ln[21] = saturation;
		ln[22] = exhaustion;
		ln[23] = xpProgress;
		ln[24] = statsPacked;
		ln[25] = handCountsPacked;
		ln[26] = mainDurPacked;
		ln[27] = offDurPacked;
		ln[28] = extFlags;
		ln[29] = attackStrengthScale;
		ln[30] = airSupply;
		ln[31] = maxAirSupply;
		ln[32] = useItemRemainingTicks;
		ln[33] = mainFoodNut;
		ln[34] = mainFoodSat;
		ln[35] = offFoodNut;
		ln[36] = offFoodSat;
		ln[37] = selectedHotbarSlot;
		ln[38] = cameraTypeOrd;
		ln[39] = difficultyOrd;
		ln[40] = playerEntityId;
		ln[41] = eyeHeight;
		ln[42] = spawnX;
		ln[43] = spawnY;
		ln[44] = spawnZ;
		ln[45] = walkPos;
		ln[46] = walkSpeed;
		ln[47] = walkSpeedOld;
		ln[48] = mouseX;
		ln[49] = mouseY;
		ln[50] = mouseButtons;
		jsPushLiveState(org.teavm.jso.typedarrays.Float64Array.copyFromJavaArray(ln));
	}

	private static int clampU8(final int v) {
		return v <= 0 ? 0 : (v >= 255 ? 255 : v);
	}

	private static int clampU16(final int v) {
		return v <= 0 ? 0 : (v >= 65535 ? 65535 : v);
	}

	private static String buildModsListJson() {
		refreshJvmDiagnostics();
		List<InstalledMod> list = listMods();
		StringBuilder sb = new StringBuilder(256);
		sb.append('[');
		for (int i = 0; i < list.size(); i++) {
			if (i > 0) {
				sb.append(',');
			}
			InstalledMod m = list.get(i);
			sb.append('{');
			sb.append("\"file\":\"").append(ModJarInspector.escapeJson(m.file)).append('"');
			sb.append(",\"id\":\"").append(ModJarInspector.escapeJson(m.info.id)).append('"');
			sb.append(",\"name\":\"").append(ModJarInspector.escapeJson(m.info.name)).append('"');
			sb.append(",\"version\":\"").append(ModJarInspector.escapeJson(m.info.version)).append('"');
			sb.append(",\"description\":\"").append(ModJarInspector.escapeJson(m.info.description)).append('"');
			sb.append(",\"author\":\"").append(ModJarInspector.escapeJson(m.info.author)).append('"');
			sb.append(",\"kind\":\"").append(m.info.kind.name()).append('"');
			sb.append(",\"badge\":\"").append(ModJarInspector.escapeJson(m.info.kind.badge())).append('"');
			sb.append(",\"loader\":\"").append(ModJarInspector.escapeJson(m.info.loader)).append('"');
			sb.append(",\"environment\":\"").append(ModJarInspector.escapeJson(m.info.environment)).append('"');
			sb.append(",\"clientSideOnly\":").append(isClientSideOnly(m));
			sb.append(",\"enabled\":").append(m.enabled);
			sb.append(",\"running\":").append(m.jsRunning || m.jvmTranslated);
			sb.append(",\"jvmTranslated\":").append(m.jvmTranslated);
			sb.append(",\"jvmHasUnsupportedMixins\":").append(m.jvmHasUnsupportedMixins);
			sb.append(",\"jvmSummary\":\"").append(ModJarInspector.escapeJson(m.jvmSummary)).append('"');
			sb.append(",\"classesLoaded\":").append(m.jvmClassesLoaded);
			sb.append(",\"entrypointsRun\":").append(m.jvmEntrypointsRun);
			sb.append(",\"mixinsAttached\":").append(m.jvmMixinsAttached);
			sb.append(",\"mixinsUnsupported\":").append(m.jvmMixinsUnsupported);
			sb.append(",\"softStubCount\":").append(m.jvmSoftStubCount);
			sb.append(",\"hookSkips\":").append(m.jvmHookSkips);
			sb.append(",\"hudDraws\":").append(m.jvmHudDraws);
			sb.append(",\"needsNative3DRenderer\":").append(m.jvmNeedsNative3DRenderer);
			sb.append(",\"runtimeStatus\":\"").append(ModJarInspector.escapeJson(m.jvmRuntimeStatus)).append('"');
			sb.append(",\"runtimeReason\":\"").append(ModJarInspector.escapeJson(m.jvmRuntimeReason)).append('"');
			sb.append(",\"lastHookError\":\"").append(ModJarInspector.escapeJson(m.jvmLastHookError)).append('"');
			sb.append(",\"canRunInBrowser\":").append(m.canRunInBrowser() || m.canRunViaTranslator());
			sb.append(",\"hasAssets\":").append(m.info.hasAssets());
			sb.append(",\"hasData\":").append(m.info.hasData());
			sb.append(",\"classCount\":").append(m.info.classCount);
			sb.append(",\"summary\":\"").append(ModJarInspector.escapeJson(m.jvmTranslated && !m.jvmSummary.isEmpty() ? m.jvmSummary : m.info.compatibilitySummary)).append('"');
			sb.append(",\"error\":\"").append(ModJarInspector.escapeJson(m.runtimeError)).append('"');
			sb.append('}');
		}
		sb.append(']');
		return sb.toString();
	}

	private static String buildProfileJson() {
		String sel = selectedProfile();
		List<String> avail = availableProfiles();
		StringBuilder sb = new StringBuilder(128);
		sb.append('{');
		sb.append("\"selected\":\"").append(ModJarInspector.escapeJson(sel.isEmpty() ? "vanilla" : sel)).append('"');
		sb.append(",\"booted\":\"").append(ModJarInspector.escapeJson(bootedProfile.isEmpty() ? "vanilla" : bootedProfile)).append('"');
		sb.append(",\"needsReload\":").append(profileNeedsReload());
		sb.append(",\"available\":[");
		for (int i = 0; i < avail.size(); i++) {
			if (i > 0) {
				sb.append(',');
			}
			sb.append('"').append(ModJarInspector.escapeJson(avail.get(i))).append('"');
		}
		sb.append("]}");
		return sb.toString();
	}

	// TeaVM JSO Bridges (strictly ES5, no statement-position IIFEs)

	@JSFunctor
	private interface FileHandler extends JSObject {
		void onFile(String filename, Int8Array data);
	}

	@JSFunctor
	private interface TwoStringAction extends JSObject {
		void call(String a, String b);
	}

	@JSFunctor
	private interface OneStringAction extends JSObject {
		void call(String a);
	}

	@JSFunctor
	private interface VoidAction extends JSObject {
		void call();
	}

	@JSFunctor
	private interface StringSupplier extends JSObject {
		String get();
	}

	@JSFunctor
	private interface TwoStringToString extends JSObject {
		String call(String a, String b);
	}

	@JSFunctor
	private interface StringBoolToBool extends JSObject {
		boolean call(String a, boolean b);
	}

	@JSFunctor
	private interface StringToString extends JSObject {
		String call(String a);
	}

	@JSFunctor
	private interface BooleanSupplierJs extends JSObject {
		boolean get();
	}

	@JSFunctor
	private interface DoubleSupplierJs extends JSObject {
		double get();
	}

	@JSFunctor
	private interface DoubleToDouble extends JSObject {
		double call(double v);
	}

	@JSFunctor
	private interface IntSupplierJs extends JSObject {
		int get();
	}

	@JSFunctor
	private interface IntToInt extends JSObject {
		int call(int v);
	}

	@JSFunctor
	private interface BoolToBool extends JSObject {
		boolean call(boolean v);
	}

	@JSFunctor
	private interface TwoDoubleAction extends JSObject {
		void call(double a, double b);
	}

	@JSFunctor
	private interface ThreeDoubleAction extends JSObject {
		void call(double a, double b, double c);
	}

	@JSFunctor
	private interface CameraOverrideFn extends JSObject {
		void call(boolean active, double x, double y, double z, double yaw, double pitch, double roll, boolean detached);
	}

	@JSFunctor
	private interface ObjectSupplierJs extends JSObject {
		JSObject get();
	}

	@JSFunctor
	private interface TwoBoolAction extends JSObject {
		void call(boolean a, boolean b);
	}

	@JSFunctor
	private interface StringToBool extends JSObject {
		boolean call(String a);
	}

	@JSFunctor
	private interface StringToInt extends JSObject {
		int call(String a);
	}

	@JSFunctor
	private interface TwoStringToInt extends JSObject {
		int call(String a, String b);
	}

	@JSBody(params = {"k"}, script = "try { return window.localStorage.getItem(k); } catch (e) { return null; }")
	private static native String lsGet(String k);

	@JSBody(params = {"k", "v"}, script = "try { if (!v) { window.localStorage.removeItem(k); } else { window.localStorage.setItem(k, v); } } catch (e) {}")
	private static native void lsSet(String k, String v);

	@JSBody(script = "try { var p = window.__eaglerBootedModProfile; return typeof p === 'string' && p !== 'vanilla' ? p : ''; } catch (e) { return ''; }")
	private static native String readBootedProfile();

	@JSBody(script = ""
		+ "try {"
		+ "  var arr = window.__eaglerModProfiles;"
		+ "  if (!Array.isArray(arr)) { return ''; }"
		+ "  var out = [];"
		+ "  for (var i = 0; i < arr.length; i++) {"
		+ "    var item = arr[i];"
		+ "    var name = typeof item === 'string' ? item : (item && typeof item.id === 'string' ? item.id : '');"
		+ "    if (name) { out.push(name); }"
		+ "  }"
		+ "  return out.join(',');"
		+ "} catch (e) { return ''; }")
	private static native String readAvailableProfilesCsv();

	@JSBody(params = {"onFile", "onBeginBatch", "onEndBatch"}, script = ""
		+ "if (document.getElementById('minecraft-mod-file')) { return; }"
		+ "window.__mcWebModsBeginBatch = function() { onBeginBatch(); };"
		+ "window.__mcWebModsEndBatch = function() { onEndBatch(); };"
		+ "var input = document.createElement('input');"
		+ "input.type = 'file';"
		+ "input.accept = '.js,.mjs,.jar,.zip,.mrpack,application/java-archive,application/javascript,application/zip';"
		+ "input.multiple = true;"
		+ "input.id = 'minecraft-mod-file';"
		+ "input.style.display = 'none';"
		+ "input.onchange = function() {"
		+ "  var files = input.files;"
		+ "  if (files && files.length) {"
		+ "    var total = files.length;"
		+ "    var loaded = new Array(total);"
		+ "    var remaining = total;"
		+ "    var finishAll = function() {"
		+ "      if (total > 1) { onBeginBatch(); }"
		+ "      try {"
		+ "        for (var j = 0; j < total; j++) {"
		+ "          if (loaded[j]) { onFile(loaded[j].name, loaded[j].data); }"
		+ "        }"
		+ "      } finally {"
		+ "        if (total > 1) { onEndBatch(); }"
		+ "      }"
		+ "    };"
		+ "    var loadOne = function(idx, f) {"
		+ "      var fr = new FileReader();"
		+ "      fr.onload = function() {"
		+ "        loaded[idx] = { name: f.name, data: new Int8Array(fr.result) };"
		+ "        if (--remaining === 0) { finishAll(); }"
		+ "      };"
		+ "      fr.onerror = function() {"
		+ "        if (--remaining === 0) { finishAll(); }"
		+ "      };"
		+ "      fr.readAsArrayBuffer(f);"
		+ "    };"
		+ "    for (var i = 0; i < total; i++) { loadOne(i, files[i]); }"
		+ "  }"
		+ "  input.value = '';"
		+ "};"
		+ "document.body.appendChild(input);")
	private static native void installFileInput(FileHandler onFile, VoidAction onBeginBatch, VoidAction onEndBatch);

	@JSBody(script = ""
		+ "var input = document.getElementById('minecraft-mod-file');"
		+ "if (!input) { console.error('[webmods] file input missing'); return; }"
		+ "input.click();")
	private static native void clickPicker();

	@JSBody(params = {
			"minecraftVersion", "fnToast", "fnChat", "fnSendChat", "fnActionBar", "fnReloadRes", "fnOpenScreen",
			"fnSyncLiveState", "fnListJson", "fnStatus", "fnProfileJson", "fnSelectProfile",
			"fnAddText", "fnSetEnabled", "fnRemove", "fnExtractPack", "fnReloadAll", "fnOnListenersChanged"},
		script = ""
		+ "function listenerFailed(entry, event, e) {"
		+ "  var msg = 'Unknown error';"
		+ "  try { msg = String(e && e.message || e).slice(0, 1024); } catch (ignored) {}"
		+ "  if (entry.failure === msg) { entry.repeats++; } else { entry.failure = msg; entry.repeats = 1; }"
		+ "  var n = entry.repeats;"
		+ "  if ((n & (n-1)) === 0) { console.error('[webmods] ' + event + ' listener error (' + entry.owner + ', ' + n + ' times):', e); }"
		+ "  if (n === 1 && window.MinecraftWeb && window.MinecraftWeb.modFailure) {"
		+ "    window.MinecraftWeb.modFailure({mod:entry.owner, stage:'JavaScript ' + event + ' listener', detail:msg});"
		+ "  }"
		+ "}"
		+ "var listeners = { tick: [], frame: [], screen: [], worldJoin: [], worldLeave: [], chunkLoad: [], chunkUnload: [] };"
		+ "var unloads = {};"
		+ "var hudItems = {};"
		+ "var currentOwner = null;"
		+ "var hudRoot = null;"
		+ "var hudObserver = null;"
		+ "var hudObservedEl = null;"
		+ "var hudLastL = ''; var hudLastT = ''; var hudLastW = ''; var hudLastH = '';"
		+ "var suppressListenerNotify = false;"
		+ "var livePlayer = {"
		+ "  name: '', x: 0, y: 0, z: 0, vx: 0, vy: 0, vz: 0,"
		+ "  yaw: 0, pitch: 0, health: 20, maxHealth: 20, absorption: 0,"
		+ "  food: 20, saturation: 5, exhaustion: 0, armor: 0,"
		+ "  xpLevel: 0, xpProgress: 0,"
		+ "  sprinting: false, sneaking: false, crouching: false,"
		+ "  onGround: false, inWater: false, underWater: false,"
		+ "  fallFlying: false, inVehicle: false, gameMode: '',"
		+ "  attackStrengthScale: 1, airSupply: 300, maxAirSupply: 300,"
		+ "  isUsingItem: false, useItemRemainingTicks: 0, isFallFlying: false, isBlocking: false,"
		+ "  isSprinting: false, isCrouching: false,"
		+ "  mainHand: 'minecraft:air', mainHandCount: 0, mainHandDamage: 0, mainHandMaxDamage: 0,"
		+ "  mainHandEnchanted: false, mainHandFood: null, mainHandConsumable: false,"
		+ "  offHand: 'minecraft:air', offHandCount: 0, offHandDamage: 0, offHandMaxDamage: 0,"
		+ "  offHandEnchanted: false, offHandFood: null, offHandConsumable: false"
		+ "};"
		+ "var liveWorld = {"
		+ "  dimension: 'minecraft:overworld', gameTime: 0, dayTime: 0, clockTime: 0,"
		+ "  raining: false, thundering: false"
		+ "};"
		+ "var liveState = {"
		+ "  frameSeq: 0, fps: 0, frame: 0, tick: 0,"
		+ "  inWorld: false, paused: false, windowFocused: true,"
		+ "  screen: null, screenName: '', screenTitle: '',"
		+ "  guiScale: 1, guiWidth: 0, guiHeight: 0, windowWidth: 0, windowHeight: 0,"
		+ "  username: '', profile: 'vanilla',"
		+ "  renderDistance: 8, fov: 70, gamma: 0.5, toolHighlightTimer: 0,"
		+ "  player: null, world: null,"
		+ "  x: 0, y: 0, z: 0, yaw: 0, pitch: 0,"
		+ "  health: 20, maxHealth: 20, absorption: 0,"
		+ "  food: 20, saturation: 5, exhaustion: 0, armor: 0,"
		+ "  xpLevel: 0, xpProgress: 0,"
		+ "  sprinting: false, sneaking: false, onGround: false,"
		+ "  inWater: false, underWater: false, fallFlying: false,"
		+ "  attackStrengthScale: 1, airSupply: 300, maxAirSupply: 300,"
		+ "  isUsingItem: false, useItemRemainingTicks: 0, isFallFlying: false, isBlocking: false,"
		+ "  isSprinting: false, isCrouching: false,"
		+ "  mainHand: 'minecraft:air', mainHandCount: 0, mainHandDamage: 0, mainHandMaxDamage: 0,"
		+ "  offHand: 'minecraft:air', offHandCount: 0,"
		+ "  gameTime: 0, dayTime: 0, raining: false, thundering: false, dimension: ''"
		+ "};"
		+ "var frameInfo = { frame: 0, nowMs: 0, dtMs: 16.67, fps: 0, screen: null, inWorld: false };"
		+ "function notifyListenersChanged() {"
		+ "  if (!suppressListenerNotify) {"
		+ "    try { fnOnListenersChanged(); } catch (e) {}"
		+ "  }"
		+ "}"
		+ "function attachHudObserver() {"
		+ "  var c = document.getElementById('game_frame');"
		+ "  if (!c || c === hudObservedEl || typeof ResizeObserver !== 'function') { return; }"
		+ "  try {"
		+ "    if (!hudObserver) { hudObserver = new ResizeObserver(syncHudBounds); }"
		+ "    if (hudObservedEl) { hudObserver.unobserve(hudObservedEl); }"
		+ "    hudObserver.observe(c);"
		+ "    hudObservedEl = c;"
		+ "  } catch (e) {}"
		+ "}"
		+ "function ensureHudRoot() {"
		+ "  if (hudRoot && document.body.contains(hudRoot)) { return hudRoot; }"
		+ "  var el = document.getElementById('eagler-mods-hud');"
		+ "  if (!el) {"
		+ "    el = document.createElement('div');"
		+ "    el.id = 'eagler-mods-hud';"
		+ "    el.style.position = 'fixed';"
		+ "    el.style.pointerEvents = 'none';"
		+ "    el.style.zIndex = '20';"
		+ "    el.style.overflow = 'hidden';"
		+ "    el.style.fontFamily = 'ui-monospace, Menlo, Consolas, monospace';"
		+ "    el.style.fontSize = '12px';"
		+ "    el.style.lineHeight = '1.35';"
		+ "    el.style.color = '#ffffff';"
		+ "    el.style.textShadow = '1px 1px 0 #000000';"
		+ "    document.body.appendChild(el);"
		+ "  }"
		+ "  hudRoot = el;"
		+ "  hudLastL = ''; hudLastT = ''; hudLastW = ''; hudLastH = '';"
		+ "  attachHudObserver();"
		+ "  syncHudBounds();"
		+ "  return hudRoot;"
		+ "}"
		+ "function syncHudBounds() {"
		+ "  if (!hudRoot) { return; }"
		+ "  var c = document.getElementById('game_frame');"
		+ "  var l, t, w, h;"
		+ "  if (!c) { l = '0'; t = '0'; w = '100%'; h = '100%'; }"
		+ "  else {"
		+ "    if (c !== hudObservedEl) { attachHudObserver(); }"
		+ "    var r = c.getBoundingClientRect();"
		+ "    l = Math.round(r.left) + 'px';"
		+ "    t = Math.round(r.top) + 'px';"
		+ "    w = Math.round(r.width) + 'px';"
		+ "    h = Math.round(r.height) + 'px';"
		+ "  }"
		+ "  if (l !== hudLastL) { hudRoot.style.left = l; hudLastL = l; }"
		+ "  if (t !== hudLastT) { hudRoot.style.top = t; hudLastT = t; }"
		+ "  if (w !== hudLastW) { hudRoot.style.width = w; hudLastW = w; }"
		+ "  if (h !== hudLastH) { hudRoot.style.height = h; hudLastH = h; }"
		+ "}"
		+ "window.addEventListener('resize', syncHudBounds);"
		+ "document.addEventListener('fullscreenchange', syncHudBounds);"
		+ "function setHudItem(id, spec, owner) {"
		+ "  var key = String(id || 'default');"
		+ "  var root = ensureHudRoot();"
		+ "  var rec = hudItems[key];"
		+ "  if (!rec) {"
		+ "    var node = document.createElement('div');"
		+ "    node.style.position = 'absolute';"
		+ "    node.style.pointerEvents = 'none';"
		+ "    node.style.whiteSpace = 'pre';"
		+ "    node.style.borderRadius = '2px';"
		+ "    root.appendChild(node);"
		+ "    rec = { id: key, owner: owner || currentOwner || '__global__', node: node };"
		+ "    hudItems[key] = rec;"
		+ "  }"
		+ "  var opts = (spec && typeof spec === 'object') ? spec : { text: String(spec == null ? '' : spec) };"
		+ "  var n = rec.node;"
		+ "  n.style.display = opts.visible === false ? 'none' : 'block';"
		+ "  n.style.left = ''; n.style.right = ''; n.style.top = ''; n.style.bottom = ''; n.style.transform = '';"
		+ "  var anchor = opts.anchor || 'top-left';"
		+ "  var x = typeof opts.x === 'number' ? opts.x : 8;"
		+ "  var y = typeof opts.y === 'number' ? opts.y : 8;"
		+ "  if (anchor === 'top-right') { n.style.right = x + 'px'; n.style.top = y + 'px'; }"
		+ "  else if (anchor === 'bottom-left') { n.style.left = x + 'px'; n.style.bottom = y + 'px'; }"
		+ "  else if (anchor === 'bottom-right') { n.style.right = x + 'px'; n.style.bottom = y + 'px'; }"
		+ "  else if (anchor === 'top-center') { n.style.left = '50%'; n.style.top = y + 'px'; n.style.transform = 'translateX(-50%)'; }"
		+ "  else if (anchor === 'bottom-center') { n.style.left = '50%'; n.style.bottom = y + 'px'; n.style.transform = 'translateX(-50%)'; }"
		+ "  else { n.style.left = x + 'px'; n.style.top = y + 'px'; }"
		+ "  n.style.color = opts.color || '#ffffff';"
		+ "  n.style.background = opts.background != null ? opts.background : 'rgba(0,0,0,0.45)';"
		+ "  n.style.padding = opts.padding != null ? opts.padding : '2px 5px';"
		+ "  if (opts.fontSize) { n.style.fontSize = typeof opts.fontSize === 'number' ? (opts.fontSize + 'px') : String(opts.fontSize); }"
		+ "  if (typeof opts.html === 'string') {"
		+ "    while (n.firstChild) { n.removeChild(n.firstChild); }"
		+ "    try {"
		+ "      var parsed = new DOMParser().parseFromString(opts.html, 'text/html');"
		+ "      if (parsed && parsed.body) {"
		+ "        var kids = parsed.body.childNodes;"
		+ "        for (var hi = 0; hi < kids.length; hi++) { n.appendChild(document.importNode(kids[hi], true)); }"
		+ "      } else { n.textContent = opts.html; }"
		+ "    } catch (e) { n.textContent = opts.html; }"
		+ "  } else { n.textContent = opts.text == null ? '' : String(opts.text); }"
		+ "  return key;"
		+ "}"
		+ "function removeHudItem(id) {"
		+ "  var key = String(id || '');"
		+ "  var rec = hudItems[key];"
		+ "  if (rec) {"
		+ "    if (rec.node && rec.node.parentNode) { rec.node.parentNode.removeChild(rec.node); }"
		+ "    delete hudItems[key];"
		+ "  }"
		+ "}"
		+ "function clearHudItems(owner) {"
		+ "  var keys = Object.keys(hudItems);"
		+ "  for (var i = 0; i < keys.length; i++) {"
		+ "    var rec = hudItems[keys[i]];"
		+ "    if (!owner || rec.owner === owner) { removeHudItem(keys[i]); }"
		+ "  }"
		+ "}"
		+ "function addListener(ev, fn, owner) {"
		+ "  if (!listeners[ev] || typeof fn !== 'function') { return function() {}; }"
		+ "  var entry = { fn: fn, owner: owner || currentOwner || '__global__' };"
		+ "  listeners[ev].push(entry);"
		+ "  notifyListenersChanged();"
		+ "  return function() { removeListener(ev, fn); };"
		+ "}"
		+ "function removeListener(ev, fn) {"
		+ "  var arr = listeners[ev];"
		+ "  if (!arr) { return; }"
		+ "  var removed = false;"
		+ "  for (var i = arr.length - 1; i >= 0; i--) {"
		+ "    if (arr[i].fn === fn) { arr.splice(i, 1); removed = true; }"
		+ "  }"
		+ "  if (removed) { notifyListenersChanged(); }"
		+ "}"
		+ "function parseSafe(json, fallback) {"
		+ "  try { return JSON.parse(json); } catch (e) { return fallback; }"
		+ "}"
		+ "var internal = {"
		+ "  listeners: listeners,"
		+ "  unloads: unloads,"
		+ "  liveState: liveState,"
		+ "  livePlayer: livePlayer,"
		+ "  liveWorld: liveWorld,"
		+ "  liveStatePushed: false,"
		+ "  liveStateAutoSync: false,"
		+ "  hasAnyListeners: function() {"
		+ "    return listeners.tick.length > 0 || listeners.frame.length > 0"
		+ "      || listeners.screen.length > 0 || listeners.worldJoin.length > 0 || listeners.worldLeave.length > 0"
		+ "      || listeners.chunkLoad.length > 0 || listeners.chunkUnload.length > 0;"
		+ "  },"
		+ "  hasEventListeners: function(ev) { return !!(listeners[ev] && listeners[ev].length > 0); },"
		+ "  emitTick: function(tick) {"
		+ "    var raw = listeners.tick;"
		+ "    var len = raw.length;"
		+ "    if (!len) { return; }"
		+ "    liveState.tick = tick;"
		+ "    var st = getState();"
		+ "    if (len === 1) {"
		+ "      var single = raw[0];"
		+ "      try { single.fn(st, tick); } catch (e) { listenerFailed(single, 'tick', e); }"
		+ "      return;"
		+ "    }"
		+ "    var arr = raw.slice();"
		+ "    for (var i = 0; i < arr.length; i++) {"
		+ "      try { arr[i].fn(st, tick); } catch (e) { listenerFailed(arr[i], 'tick', e); }"
		+ "    }"
		+ "  },"
		+ "  emitFrame: function(frame, nowMs, dtMs, fps, screen, inWorld) {"
		+ "    var raw = listeners.frame;"
		+ "    var len = raw.length;"
		+ "    if (!len) { return; }"
		+ "    frameInfo.frame = frame;"
		+ "    frameInfo.nowMs = nowMs;"
		+ "    frameInfo.dtMs = dtMs;"
		+ "    frameInfo.fps = fps;"
		+ "    frameInfo.screen = screen || null;"
		+ "    frameInfo.inWorld = !!inWorld;"
		+ "    if (len === 1) {"
		+ "      var single = raw[0];"
		+ "      try { single.fn(frameInfo); } catch (e) { listenerFailed(single, 'frame', e); }"
		+ "      return;"
		+ "    }"
		+ "    var arr = raw.slice();"
		+ "    for (var i = 0; i < arr.length; i++) {"
		+ "      try { arr[i].fn(frameInfo); } catch (e) { listenerFailed(arr[i], 'frame', e); }"
		+ "    }"
		+ "  },"
		+ "  emitScreen: function(next, prev, title) {"
		+ "    var arr = listeners.screen.slice();"
		+ "    for (var i = 0; i < arr.length; i++) {"
		+ "      try { arr[i].fn(next || null, prev || null, title || ''); } catch (e) { listenerFailed(arr[i], 'screen', e); }"
		+ "    }"
		+ "  },"
		+ "  emitWorldJoin: function(dim) {"
		+ "    var arr = listeners.worldJoin.slice();"
		+ "    for (var i = 0; i < arr.length; i++) {"
		+ "      try { arr[i].fn(dim); } catch (e) { listenerFailed(arr[i], 'worldJoin', e); }"
		+ "    }"
		+ "  },"
		+ "  emitWorldLeave: function() {"
		+ "    var arr = listeners.worldLeave.slice();"
		+ "    for (var i = 0; i < arr.length; i++) {"
		+ "      try { arr[i].fn(); } catch (e) { listenerFailed(arr[i], 'worldLeave', e); }"
		+ "    }"
		+ "  },"
		+ "  emitChunkLoad: function(cx, cz) {"
		+ "    var arr = listeners.chunkLoad.slice();"
		+ "    for (var i = 0; i < arr.length; i++) {"
		+ "      try { arr[i].fn(cx | 0, cz | 0); } catch (e) { listenerFailed(arr[i], 'chunkLoad', e); }"
		+ "    }"
		+ "  },"
		+ "  emitChunkUnload: function(cx, cz) {"
		+ "    var arr = listeners.chunkUnload.slice();"
		+ "    for (var i = 0; i < arr.length; i++) {"
		+ "      try { arr[i].fn(cx | 0, cz | 0); } catch (e) { listenerFailed(arr[i], 'chunkUnload', e); }"
		+ "    }"
		+ "  },"
		+ "  unloadMod: function(file) {"
		+ "    var fns = unloads[file];"
		+ "    if (fns) {"
		+ "      for (var i = 0; i < fns.length; i++) {"
		+ "        try { fns[i](); } catch (e) { console.error('[webmods] unload error (' + file + '):', e); }"
		+ "      }"
		+ "      delete unloads[file];"
		+ "    }"
		+ "    var evNames = Object.keys(listeners);"
		+ "    var removedAny = false;"
		+ "    for (var eIdx = 0; eIdx < evNames.length; eIdx++) {"
		+ "      var arr = listeners[evNames[eIdx]];"
		+ "      for (var j = arr.length - 1; j >= 0; j--) {"
		+ "        if (arr[j].owner === file) { arr.splice(j, 1); removedAny = true; }"
		+ "      }"
		+ "    }"
		+ "    clearHudItems(file);"
		+ "    if (removedAny) { notifyListenersChanged(); }"
		+ "  },"
		+ "  unloadModQuiet: function(file) {"
		+ "    var prevSuppress = suppressListenerNotify;"
		+ "    suppressListenerNotify = true;"
		+ "    try { internal.unloadMod(file); } finally { suppressListenerNotify = prevSuppress; }"
		+ "  },"
		+ "  evalMod: function(file, id, name, version, source) {"
		+ "    var prevOwner = currentOwner;"
		+ "    var prevSuppress = suppressListenerNotify;"
		+ "    currentOwner = file;"
		+ "    suppressListenerNotify = true;"
		+ "    unloads[file] = [];"
		+ "    var storagePrefix = 'eagler.mod.' + id + '.';"
		+ "    var modCtx = {"
		+ "      file: file, id: id, name: name, version: version,"
		+ "      on: function(ev, fn) { return addListener(ev, fn, file); },"
		+ "      onTick: function(fn) { return addListener('tick', fn, file); },"
		+ "      onFrame: function(fn) { return addListener('frame', fn, file); },"
		+ "      onScreenChange: function(fn) { return addListener('screen', fn, file); },"
		+ "      onWorldJoin: function(fn) { return addListener('worldJoin', fn, file); },"
		+ "      onWorldLeave: function(fn) { return addListener('worldLeave', fn, file); },"
		+ "      onChunkLoad: function(fn) { return addListener('chunkLoad', fn, file); },"
		+ "      onChunkUnload: function(fn) { return addListener('chunkUnload', fn, file); },"
		+ "      onUnload: function(fn) { if (typeof fn === 'function') { unloads[file].push(fn); } },"
		+ "      toast: api.toast, chat: api.chat, sendChat: api.sendChat, actionBar: api.actionBar,"
		+ "      getState: api.getState,"
		+ "      getGamma: function() { return api.getGamma ? api.getGamma() : 0.5; },"
		+ "      setGamma: function(v) { return api.setGamma ? api.setGamma(v) : 0.5; },"
		+ "      getFov: function() { return api.getFov ? api.getFov() : 70; },"
		+ "      setFov: function(v) { return api.setFov ? api.setFov(v) : 70; },"
		+ "      setSprinting: function(v) { return api.setSprinting ? api.setSprinting(v) : false; },"
		+ "      setRotation: function(yaw, pitch) { if (api.setRotation) { api.setRotation(yaw, pitch); } },"
		+ "      getBuilderStatus: function() { return api.getBuilderStatus ? api.getBuilderStatus() : null; },"
		+ "      reload: function() { if (api.reload) { api.reload(); } },"
		+ "      buildProfile: function(p) { if (api.buildProfile) { api.buildProfile(p); } },"
		+ "      hud: {"
		+ "        set: function(localId, spec) { return setHudItem(id + ':' + localId, spec, file); },"
		+ "        remove: function(localId) { removeHudItem(id + ':' + localId); }"
		+ "      },"
		+ "      storage: {"
		+ "        get: function(k, fallback) { try { var v = window.localStorage.getItem(storagePrefix + k); return v === null ? fallback : v; } catch (e) { return fallback; } },"
		+ "        set: function(k, v) { try { window.localStorage.setItem(storagePrefix + k, String(v)); } catch (e) {} },"
		+ "        remove: function(k) { try { window.localStorage.removeItem(storagePrefix + k); } catch (e) {} }"
		+ "      },"
		+ "      log: function() { var args = Array.prototype.slice.call(arguments); args.unshift('[mod:' + id + ']'); console.info.apply(console, args); }"
		+ "    };"
		+ "    try {"
		+ "      var runner = new Function('EaglerMods', 'mod', source + '\\n//# sourceURL=eagler-mod://' + file);"
		+ "      runner(api, modCtx);"
		+ "      currentOwner = prevOwner;"
		+ "      suppressListenerNotify = prevSuppress;"
		+ "      notifyListenersChanged();"
		+ "      return '';"
		+ "    } catch (err) {"
		+ "      currentOwner = prevOwner;"
		+ "      suppressListenerNotify = prevSuppress;"
		+ "      internal.unloadMod(file);"
		+ "      return err && err.message ? String(err.message) : String(err);"
		+ "    }"
		+ "  }"
		+ "};"
		+ "function getState() {"
		+ "  if (!internal.liveStatePushed || !internal.liveStateAutoSync) {"
		+ "    fnSyncLiveState();"
		+ "  }"
		+ "  return liveState;"
		+ "}"
		+ "var api = {"
		+ "  version: '1.0.0',"
		+ "  apiVersion: 1,"
		+ "  minecraftVersion: minecraftVersion,"
		+ "  _modListEpoch: 0,"
		+ "  _liveState: liveState,"
		+ "  _livePlayer: livePlayer,"
		+ "  _liveWorld: liveWorld,"
		+ "  _refreshHooks: notifyListenersChanged,"
		+ "  on: function(ev, fn) { return addListener(ev, fn, null); },"
		+ "  off: function(ev, fn) { removeListener(ev, fn); },"
		+ "  onTick: function(fn) { return addListener('tick', fn, null); },"
		+ "  onFrame: function(fn) { return addListener('frame', fn, null); },"
		+ "  onScreenChange: function(fn) { return addListener('screen', fn, null); },"
		+ "  onWorldJoin: function(fn) { return addListener('worldJoin', fn, null); },"
		+ "  onWorldLeave: function(fn) { return addListener('worldLeave', fn, null); },"
		+ "  onChunkLoad: function(fn) { return addListener('chunkLoad', fn, null); },"
		+ "  onChunkUnload: function(fn) { return addListener('chunkUnload', fn, null); },"
		+ "  toast: function(title, msg) { fnToast(String(title == null ? '' : title), String(msg == null ? '' : msg)); },"
		+ "  chat: function(msg) { fnChat(String(msg == null ? '' : msg)); },"
		+ "  sendChat: function(msg) { fnSendChat(String(msg == null ? '' : msg)); },"
		+ "  actionBar: function(msg) { fnActionBar(String(msg == null ? '' : msg)); },"
		+ "  reloadResources: function() { fnReloadRes(); },"
		+ "  openModsScreen: function() { fnOpenScreen(); },"
		+ "  getState: getState,"
		+ "  list: function() { return parseSafe(fnListJson(), []); },"
		+ "  status: function() { return fnStatus(); },"
		+ "  profile: function() { return parseSafe(fnProfileJson(), { selected: 'vanilla', booted: 'vanilla', needsReload: false, available: ['vanilla'] }); },"
		+ "  selectProfile: function(name) { fnSelectProfile(name == null ? '' : String(name)); },"
		+ "  addFromText: function(filename, source) { var e = fnAddText(String(filename), String(source)); return e ? e : null; },"
		+ "  enable: function(filename) { return !!fnSetEnabled(String(filename), true); },"
		+ "  disable: function(filename) { return !!fnSetEnabled(String(filename), false); },"
		+ "  remove: function(filename) { fnRemove(String(filename)); },"
		+ "  extractPack: function(filename) { return fnExtractPack(String(filename)); },"
		+ "  reload: function() { fnReloadAll(); },"
		+ "  hud: {"
		+ "    set: function(id, spec) { return setHudItem(id, spec, null); },"
		+ "    remove: function(id) { removeHudItem(id); },"
		+ "    clear: function(owner) { clearHudItems(owner || null); },"
		+ "    list: function() { return Object.keys(hudItems); }"
		+ "  }"
		+ "};"
		+ "window.__mcWebModsDrivesJvm = true;"
		+ "window.__eaglerModsInternal = internal;"
		+ "window.EaglerMods = api;")
	private static native void installRuntimeBridge(
			String minecraftVersion,
			TwoStringAction fnToast,
			OneStringAction fnChat,
			OneStringAction fnSendChat,
			OneStringAction fnActionBar,
			VoidAction fnReloadRes,
			VoidAction fnOpenScreen,
			VoidAction fnSyncLiveState,
			StringSupplier fnListJson,
			StringSupplier fnStatus,
			StringSupplier fnProfileJson,
			OneStringAction fnSelectProfile,
			TwoStringToString fnAddText,
			StringBoolToBool fnSetEnabled,
			OneStringAction fnRemove,
			StringToString fnExtractPack,
			VoidAction fnReloadAll,
			VoidAction fnOnListenersChanged);

	@JSBody(params = {"autoSync"}, script = "var rt = window.__eaglerModsInternal; if (rt) { rt.liveStateAutoSync = !!autoSync; }")
	private static native void jsSetLiveStateAutoSync(boolean autoSync);

	@JSBody(params = {
			"dimension", "screenName", "screenTitle", "mainHand", "offHand",
			"playerName", "playerUuid", "gameMode", "username", "profile"},
		script = ""
		+ "var rt = window.__eaglerModsInternal;"
		+ "if (!rt) { return; }"
		+ "var s = rt.liveState;"
		+ "var p = rt.livePlayer;"
		+ "var w = rt.liveWorld;"
		+ "if (dimension !== null) { w.dimension = dimension; if (s.world) { s.dimension = dimension; } }"
		+ "if (screenName !== null) { s.screenName = screenName; s.screen = screenName ? screenName : null; }"
		+ "if (screenTitle !== null) { s.screenTitle = screenTitle; }"
		+ "if (mainHand !== null) { p.mainHand = mainHand; if (s.player) { s.mainHand = mainHand; } }"
		+ "if (offHand !== null) { p.offHand = offHand; if (s.player) { s.offHand = offHand; } }"
		+ "if (playerName !== null) { p.name = playerName; }"
		+ "if (playerUuid !== null) { p.uuid = playerUuid; s.playerUuid = playerUuid; }"
		+ "if (gameMode !== null) { p.gameMode = gameMode; }"
		+ "if (username !== null) { s.username = username; }"
		+ "if (profile !== null) { s.profile = profile; }")
	private static native void jsPushLiveStrings(
			String dimension,
			String screenName,
			String screenTitle,
			String mainHand,
			String offHand,
			String playerName,
			String playerUuid,
			String gameMode,
			String username,
			String profile);

	@JSBody(params = {"ln"}, script = ""
		+ "var api = window.EaglerMods;"
		+ "if (api) {"
		+ "  if (!api._liveNum || api._liveNum.length < 51) { api._liveNum = new Float64Array(51); }"
		+ "  api._liveNum.set(ln);"
		+ "}"
		+ "var rt = window.__eaglerModsInternal;"
		+ "if (!rt) { return; }"
		+ "var s = rt.liveState;"
		+ "var p = rt.livePlayer;"
		+ "var w = rt.liveWorld;"
		+ "var flagsBitmask = ln[0] | 0;"
		+ "var fps = ln[1] | 0;"
		+ "var guiSizePacked = ln[2] | 0;"
		+ "var winSizePacked = ln[3] | 0;"
		+ "var uiPacked = ln[4] | 0;"
		+ "var gameTime = ln[5]; var dayTime = ln[6]; var frame = ln[7]; var tick = ln[8]; var gamma = ln[9];"
		+ "var x = ln[10]; var y = ln[11]; var z = ln[12]; var vx = ln[13]; var vy = ln[14]; var vz = ln[15];"
		+ "var yaw = ln[16]; var pitch = ln[17]; var health = ln[18]; var maxHealth = ln[19];"
		+ "var absorption = ln[20]; var saturation = ln[21]; var exhaustion = ln[22]; var xpProgress = ln[23];"
		+ "var statsPacked = ln[24] | 0; var handCountsPacked = ln[25] | 0;"
		+ "var mainDurPacked = ln[26] | 0; var offDurPacked = ln[27] | 0;"
		+ "var extFlags = ln[28] | 0;"
		+ "var inWorld = (flagsBitmask & 1) !== 0;"
		+ "var hasPlayer = (flagsBitmask & 4) !== 0;"
		+ "s.fps = fps; s.frame = frame; s.tick = tick; s.inWorld = inWorld;"
		+ "s.paused = (flagsBitmask & 2) !== 0;"
		+ "s.debugOverlay = (flagsBitmask & 8192) !== 0;"
		+ "s.windowFocused = (flagsBitmask & 32768) !== 0;"
		+ "s.guiScale = uiPacked >>> 24;"
		+ "s.renderDistance = (uiPacked >>> 16) & 255;"
		+ "s.fov = (uiPacked >>> 8) & 255;"
		+ "s.toolHighlightTimer = uiPacked & 255;"
		+ "s.guiWidth = guiSizePacked >>> 16; s.guiHeight = guiSizePacked & 65535;"
		+ "s.windowWidth = winSizePacked >>> 16; s.windowHeight = winSizePacked & 65535;"
		+ "s.mouseX = ln[48]; s.mouseY = ln[49]; s.mouseButtons = ln[50] | 0;"
		+ "s.gamma = gamma;"
		+ "s.cameraType = ln[38] | 0;"
		+ "s.smoothCamera = (extFlags & 4096) !== 0;"
		+ "if (hasPlayer) {"
		+ "  var food = statsPacked >>> 24; var armor = (statsPacked >>> 16) & 255; var xpLevel = statsPacked & 65535;"
		+ "  var mainCount = handCountsPacked >>> 16; var offCount = handCountsPacked & 65535;"
		+ "  var mainDmg = mainDurPacked >>> 16; var mainMaxDmg = mainDurPacked & 65535;"
		+ "  var offDmg = offDurPacked >>> 16; var offMaxDmg = offDurPacked & 65535;"
		+ "  p.x = x; p.y = y; p.z = z; p.vx = vx; p.vy = vy; p.vz = vz;"
		+ "  p.yaw = yaw; p.pitch = pitch; p.health = health; p.maxHealth = maxHealth;"
		+ "  p.absorption = absorption; p.food = food; p.saturation = saturation;"
		+ "  p.exhaustion = exhaustion; p.armor = armor; p.xpLevel = xpLevel; p.xpProgress = xpProgress;"
		+ "  p.sprinting = (flagsBitmask & 8) !== 0; p.sneaking = (flagsBitmask & 16) !== 0;"
		+ "  p.crouching = (flagsBitmask & 32) !== 0; p.onGround = (flagsBitmask & 64) !== 0;"
		+ "  p.inWater = (flagsBitmask & 128) !== 0; p.underWater = (flagsBitmask & 256) !== 0;"
		+ "  p.fallFlying = (flagsBitmask & 512) !== 0; p.inVehicle = (flagsBitmask & 1024) !== 0;"
		+ "  p.jumping = (flagsBitmask & 16384) !== 0;"
		+ "  p.mainHandCount = mainCount; p.mainHandDamage = mainDmg; p.mainHandMaxDamage = mainMaxDmg;"
		+ "  p.offHandCount = offCount; p.offHandDamage = offDmg; p.offHandMaxDamage = offMaxDmg;"
		+ "  p.selectedHotbarSlot = ln[37] | 0; p.entityId = ln[40] | 0; p.eyeHeight = ln[41];"
		+ "  p.walkPos = ln[45]; p.walkSpeed = ln[46]; p.walkSpeedOld = ln[47];"
		+ "  p.onFire = (extFlags & 8192) !== 0; p.isCreative = (extFlags & 16384) !== 0;"
		+ "  p.isSpectator = (extFlags & 32768) !== 0; p.isSleeping = (extFlags & 65536) !== 0;"
		+ "  p.attackStrengthScale = ln[29]; p.airSupply = ln[30] | 0; p.maxAirSupply = ln[31] | 0;"
		+ "  p.isUsingItem = (extFlags & 1) !== 0; p.useItemRemainingTicks = ln[32] | 0;"
		+ "  p.isBlocking = (extFlags & 2) !== 0; p.isFallFlying = (extFlags & 4) !== 0;"
		+ "  p.isSprinting = (extFlags & 8) !== 0; p.isCrouching = (extFlags & 16) !== 0;"
		+ "  p.mainHandEnchanted = (extFlags & 32) !== 0; p.offHandEnchanted = (extFlags & 64) !== 0;"
		+ "  var mainAlways = (extFlags & 128) !== 0; p.mainHandConsumable = (extFlags & 256) !== 0;"
		+ "  var offAlways = (extFlags & 512) !== 0; p.offHandConsumable = (extFlags & 1024) !== 0;"
		+ "  var mainFoodNut = ln[33] | 0; var mainFoodSat = ln[34];"
		+ "  if (mainFoodNut > 0 || mainAlways) {"
		+ "    var mf = p.mainHandFood; if (!mf) { mf = { nutrition: 0, saturation: 0, canAlwaysEat: false }; p.mainHandFood = mf; }"
		+ "    mf.nutrition = mainFoodNut; mf.saturation = mainFoodSat; mf.canAlwaysEat = mainAlways;"
		+ "  } else { p.mainHandFood = null; }"
		+ "  var offFoodNut = ln[35] | 0; var offFoodSat = ln[36];"
		+ "  if (offFoodNut > 0 || offAlways) {"
		+ "    var ofd = p.offHandFood; if (!ofd) { ofd = { nutrition: 0, saturation: 0, canAlwaysEat: false }; p.offHandFood = ofd; }"
		+ "    ofd.nutrition = offFoodNut; ofd.saturation = offFoodSat; ofd.canAlwaysEat = offAlways;"
		+ "  } else { p.offHandFood = null; }"
		+ "  s.player = p; s.x = x; s.y = y; s.z = z; s.vx = vx; s.vy = vy; s.vz = vz;"
		+ "  s.yaw = yaw; s.pitch = pitch; s.health = health; s.maxHealth = maxHealth;"
		+ "  s.absorption = absorption; s.food = food; s.saturation = saturation;"
		+ "  s.exhaustion = exhaustion; s.armor = armor; s.xpLevel = xpLevel; s.xpProgress = xpProgress;"
		+ "  s.sprinting = p.sprinting; s.sneaking = p.sneaking; s.onGround = p.onGround;"
		+ "  s.inWater = p.inWater; s.underWater = p.underWater; s.fallFlying = p.fallFlying;"
		+ "  s.mainHand = p.mainHand; s.mainHandCount = mainCount; s.mainHandDamage = mainDmg; s.mainHandMaxDamage = mainMaxDmg;"
		+ "  s.offHand = p.offHand; s.offHandCount = offCount;"
		+ "  s.selectedHotbarSlot = p.selectedHotbarSlot; s.playerEntityId = p.entityId; s.eyeHeight = p.eyeHeight;"
		+ "  s.attackStrengthScale = p.attackStrengthScale; s.airSupply = p.airSupply; s.maxAirSupply = p.maxAirSupply;"
		+ "  s.isUsingItem = p.isUsingItem; s.useItemRemainingTicks = p.useItemRemainingTicks;"
		+ "  s.isBlocking = p.isBlocking; s.isFallFlying = p.isFallFlying;"
		+ "  s.isSprinting = p.isSprinting; s.isCrouching = p.isCrouching;"
		+ "  s.onFire = p.onFire; s.isCreative = p.isCreative; s.isSpectator = p.isSpectator; s.isSleeping = p.isSleeping;"
		+ "} else {"
		+ "  s.player = null; s.x = 0; s.y = 0; s.z = 0; s.vx = 0; s.vy = 0; s.vz = 0;"
		+ "  s.yaw = 0; s.pitch = 0; s.health = 0; s.food = 0; s.armor = 0;"
		+ "  s.sprinting = false; s.sneaking = false; s.onGround = false;"
		+ "  s.inWater = false; s.underWater = false; s.fallFlying = false;"
		+ "  s.mainHand = 'minecraft:air'; s.mainHandCount = 0; s.mainHandDamage = 0; s.mainHandMaxDamage = 0;"
		+ "  s.offHand = 'minecraft:air'; s.offHandCount = 0; s.selectedHotbarSlot = 0; s.playerEntityId = 0; s.eyeHeight = 1.62;"
		+ "  s.attackStrengthScale = 1; s.airSupply = 300; s.maxAirSupply = 300;"
		+ "  s.isUsingItem = false; s.useItemRemainingTicks = 0; s.isBlocking = false;"
		+ "  s.isFallFlying = false; s.isSprinting = false; s.isCrouching = false;"
		+ "  s.onFire = false; s.isCreative = false; s.isSpectator = false; s.isSleeping = false;"
		+ "}"
		+ "if (inWorld) {"
		+ "  w.gameTime = gameTime; w.dayTime = dayTime; w.clockTime = dayTime;"
		+ "  w.raining = (flagsBitmask & 2048) !== 0; w.thundering = (flagsBitmask & 4096) !== 0;"
		+ "  w.difficulty = ln[39] | 0; w.spawnX = ln[42]; w.spawnY = ln[43]; w.spawnZ = ln[44];"
		+ "  s.world = w; s.gameTime = gameTime; s.dayTime = dayTime;"
		+ "  s.raining = w.raining; s.thundering = w.thundering; s.dimension = w.dimension;"
		+ "  s.difficulty = w.difficulty; s.spawnX = w.spawnX; s.spawnY = w.spawnY; s.spawnZ = w.spawnZ;"
		+ "} else {"
		+ "  s.world = null; s.gameTime = 0; s.dayTime = 0; s.raining = false; s.thundering = false;"
		+ "  s.dimension = ''; s.difficulty = 0; s.spawnX = 0; s.spawnY = 0; s.spawnZ = 0;"
		+ "}"
		+ "s.frameSeq++; rt.liveStatePushed = true;")
	private static native void jsPushLiveState(org.teavm.jso.typedarrays.Float64Array ln);

	@JSBody(script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (b && typeof b.hasAnyRealHooks === 'function') { return !!b.hasAnyRealHooks(); }"
		+ "var t = window.EaglerJvmTranslator;"
		+ "return !!(t && typeof t.hasAnyHooks === 'function' && t.hasAnyHooks());")
	private static native boolean jsJvmHasRealHooks();

	@JSBody(script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (b && typeof b.getHookBitmaskLo === 'function') { return b.getHookBitmaskLo() | 0; }"
		+ "return 0;")
	private static native int jsJvmHookBitmaskLo();

	@JSBody(script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (b && typeof b.getHookBitmaskHi === 'function') { return b.getHookBitmaskHi() | 0; }"
		+ "return 0;")
	private static native int jsJvmHookBitmaskHi();

	@JSBody(script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (b && typeof b.getHookBitmaskExt === 'function') { return b.getHookBitmaskExt() | 0; }"
		+ "return 0;")
	private static native int jsJvmHookBitmaskExt();

	@JSBody(script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "return !!(b && typeof b.hasLegacyHudOverlays === 'function' && b.hasLegacyHudOverlays());")
	private static native boolean jsHasLegacyHudOverlays();

	@JSBody(script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "return !!(b && typeof b.hasBlockChangeHooks === 'function' && b.hasBlockChangeHooks());")
	private static native boolean jsHasBlockChangeHooks();

	@JSBody(params = {"x", "y", "z"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (b && typeof b.dispatchBlockChange === 'function') {"
		+ "  try { b.dispatchBlockChange(x | 0, y | 0, z | 0); }"
		+ "  catch (e) { console.warn('[webmods] dispatchBlockChange warn:', e); }"
		+ "}")
	private static native void jsDispatchBridgeBlockChanged(int x, int y, int z);

	@JSBody(script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (b && typeof b.dispatchSimpleEvent === 'function') {"
		+ "  try { b.dispatchSimpleEvent('resourceReload', { phase: 'end' }); }"
		+ "  catch (e) { console.warn('[webmods] resourceReload warn:', e); }"
		+ "}")
	private static native void jsDispatchResourceReload();

	@JSBody(params = {"plainText", "componentJson", "senderUuid", "isSystem"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b) { return null; }"
		+ "try {"
		+ "  if (typeof b.dispatchChatReceiveEx === 'function') {"
		+ "    var r = b.dispatchChatReceiveEx(plainText || '', componentJson || '', senderUuid || '', !!isSystem);"
		+ "    return r == null ? null : String(r);"
		+ "  }"
		+ "  if (typeof b.dispatchChatReceive === 'function') {"
		+ "    return b.dispatchChatReceive(plainText || '') ? '' : null;"
		+ "  }"
		+ "} catch (e) { console.warn('[webmods] dispatchChatReceiveEx warn:', e); }"
		+ "return null;")
	private static native @Nullable String jsDispatchChatReceiveEx(String plainText, String componentJson, String senderUuid, boolean isSystem);

	@JSBody(params = {"plainText", "componentJson"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchChatLineRender !== 'function') { return null; }"
		+ "try {"
		+ "  var r = b.dispatchChatLineRender(plainText || '', componentJson || '');"
		+ "  return r == null ? null : String(r);"
		+ "} catch (e) { console.warn('[webmods] dispatchChatLineRender warn:', e); return null; }")
	private static native @Nullable String jsDispatchChatLineRender(String plainText, String componentJson);

	@JSBody(params = {"channelId", "data"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchClientPacket !== 'function') { return false; }"
		+ "try {"
		+ "  var u8 = data ? new Uint8Array(data.buffer, data.byteOffset | 0, data.byteLength | 0) : new Uint8Array(0);"
		+ "  return !!b.dispatchClientPacket(channelId || '', u8);"
		+ "} catch (e) { console.warn('[webmods] dispatchClientPacket warn:', e); return false; }")
	private static native boolean jsDispatchClientPacket(String channelId, Int8Array data);

	@JSBody(params = {"hookName", "x", "y", "z", "handOrd", "dirOrd", "hitX", "hitY", "hitZ"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchBlockAction !== 'function') { return false; }"
		+ "try { return !!b.dispatchBlockAction(hookName || '', x | 0, y | 0, z | 0, handOrd | 0, dirOrd | 0, hitX, hitY, hitZ); }"
		+ "catch (e) { console.warn('[webmods] dispatchBlockAction warn:', e); return false; }")
	private static native boolean jsDispatchBridgeBlockActionEx(
		String hookName, int x, int y, int z, int handOrd, int dirOrd, double hitX, double hitY, double hitZ);

	@JSBody(params = {"entityId", "handOrd"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchEntityAttack !== 'function') { return false; }"
		+ "try { return !!b.dispatchEntityAttack(entityId | 0, handOrd | 0); }"
		+ "catch (e) { console.warn('[webmods] dispatchEntityAttack warn:', e); return false; }")
	private static native boolean jsDispatchBridgeEntityAttack(int entityId, int handOrd);

	@JSBody(params = {"entityId", "handOrd", "hitX", "hitY", "hitZ"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchEntityInteract !== 'function') { return false; }"
		+ "try { return !!b.dispatchEntityInteract(entityId | 0, handOrd | 0, hitX, hitY, hitZ); }"
		+ "catch (e) { console.warn('[webmods] dispatchEntityInteract warn:', e); return false; }")
	private static native boolean jsDispatchBridgeEntityInteractEx(int entityId, int handOrd, double hitX, double hitY, double hitZ);

	@JSBody(params = {"containerId", "slotNum", "buttonNum", "clickTypeOrd"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchContainerInput !== 'function') { return false; }"
		+ "try { return !!b.dispatchContainerInput(containerId | 0, slotNum | 0, buttonNum | 0, clickTypeOrd | 0); }"
		+ "catch (e) { console.warn('[webmods] dispatchContainerInput warn:', e); return false; }")
	private static native boolean jsDispatchBridgeContainerInput(int containerId, int slotNum, int buttonNum, int clickTypeOrd);

	@JSBody(params = {"blockId", "x", "y", "z", "baseSpeed"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchBlockBreakSpeed !== 'function') { return NaN; }"
		+ "try {"
		+ "  var v = b.dispatchBlockBreakSpeed(blockId || '', x | 0, y | 0, z | 0, baseSpeed);"
		+ "  return (typeof v === 'number' && isFinite(v)) ? v : NaN;"
		+ "} catch (e) { console.warn('[webmods] dispatchBlockBreakSpeed warn:', e); return NaN; }")
	private static native float jsDispatchBlockBreakSpeed(String blockId, int x, int y, int z, float baseSpeed);

	@JSBody(params = {"particleId", "x", "y", "z", "vx", "vy", "vz"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchParticleAdd !== 'function') { return false; }"
		+ "try { return !!b.dispatchParticleAdd(particleId || '', x, y, z, vx, vy, vz); }"
		+ "catch (e) { console.warn('[webmods] dispatchParticleAdd warn:', e); return false; }")
	private static native boolean jsDispatchParticleAdd(String particleId, double x, double y, double z, double vx, double vy, double vz);

	@JSBody(params = {"hookName", "itemId", "count"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (b && typeof b.dispatchSimpleEvent === 'function') {"
		+ "  try { b.dispatchSimpleEvent(hookName, { itemId: itemId || '', count: count | 0 }); }"
		+ "  catch (e) { console.warn('[webmods] ' + hookName + ' warn:', e); }"
		+ "}")
	private static native void jsDispatchItemEvent(String hookName, String itemId, int count);

	@JSBody(params = {"effectType"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchSimpleEvent !== 'function') { return false; }"
		+ "try { return !!b.dispatchSimpleEvent('screenEffectRender', { effect: effectType || '' }); }"
		+ "catch (e) { console.warn('[webmods] screenEffectRender warn:', e); return false; }")
	private static native boolean jsDispatchScreenEffect(String effectType);

	@JSBody(script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (b && typeof b.getHookEpoch === 'function') { return b.getHookEpoch() | 0; }"
		+ "return 0;")
	private static native int jsJvmHookEpoch();

	@JSFunctor
	private interface BoolCallback extends JSObject {
		void call(boolean ok);
	}

	@JSBody(params = {"hasMods"}, script = ""
		+ "try {"
		+ "  if (hasMods) { window.localStorage.setItem('minecraft.webmods.hasJavaMods', '1'); }"
		+ "  else { window.localStorage.removeItem('minecraft.webmods.hasJavaMods'); }"
		+ "} catch (e) {}")
	private static native void jsSetHasJavaModsFlag(boolean hasMods);

	// ---- A site whose engine runs Java mods together with the game (window.__minecraftEngineParts): mods start
	// with the page and stop with it. minecraft-web-jvm-translator.js keeps the state these read.

	@JSBody(script = "return typeof window !== 'undefined' && !!window.__minecraftEngineParts && typeof window.__minecraftEngineParts === 'object';")
	private static native boolean jsEngineAvailable();

	@JSBody(script = ""
		+ "if (typeof window === 'undefined' || !window.__minecraftEngineParts) { return ''; }"
		+ "var s = window.__minecraftEngineSite;"
		+ "return s && s.mode ? String(s.mode) : 'none';")
	private static native String jsEngineMode();

	@JSBody(script = ""
		+ "var s = typeof window !== 'undefined' && window.__minecraftEngineParts ? window.__minecraftEngineSite : null;"
		+ "return s && s.detail ? String(s.detail) : '';")
	private static native String jsEngineDetail();

	@JSBody(script = ""
		+ "var s = typeof window !== 'undefined' && window.__minecraftEngineSite;"
		+ "if (!s) { return '[]'; }"
		+ "var names = Object.create(null);"
		+ "[s.asked, s.files, s.failedMods].forEach(function(map) {"
		+ "  Object.keys(map || {}).forEach(function(file) { names[file] = true; });"
		+ "});"
		+ "return JSON.stringify(Object.keys(names));")
	private static native String jsEngineModFiles();

	@JSBody(params = {"file"}, script = ""
		+ "var s = typeof window !== 'undefined' && window.__minecraftEngineSite;"
		+ "var f = s && s.failedMods && s.failedMods[file];"
		+ "if (!f) { return ''; }"
		+ "return String((typeof f === 'string' ? f : f.detail || f.message) || 'Failed to initialize');")
	private static native String jsEngineFailure(String file);

	@JSBody(params = {"done"}, script = ""
		+ "try {"
		+ "  var rq = globalThis.indexedDB.open('minecraft_web263');"
		+ "  rq.onupgradeneeded = function() { rq.transaction.abort(); };"
		+ "  rq.onsuccess = function() {"
		+ "    var db = rq.result;"
		+ "    try {"
		+ "      var tx = db.transaction('files', 'readonly'), os = tx.objectStore('files');"
		+ "      var names = Object.create(null);"
		+ "      var scan = function(marker) {"
		+ "        var prefix = marker + '/config/mods/';"
		+ "        var range = IDBKeyRange.bound(prefix, marker + '/config/mods0', false, true);"
		+ "        var cur = os.openKeyCursor(range);"
		+ "        cur.onsuccess = function() {"
		+ "          var c = cur.result; if (!c) { return; }"
		+ "          var name = String(c.key).slice(prefix.length);"
		+ "          if (marker) { name = name.split(marker)[0]; }"
		+ "          if (name.indexOf('/') < 0 && /\\.(jar|m?js|zip)$/i.test(name)) { names[name] = true; }"
		+ "          c.continue();"
		+ "        };"
		+ "      };"
		+ "      scan(''); scan('\\u0001');"
		+ "      tx.oncomplete = function() { done(JSON.stringify(Object.keys(names))); };"
		+ "    } catch (e) { console.warn('[webmods] Could not list stored mods', e); }"
		+ "    finally { db.close(); }"
		+ "  };"
		+ "} catch (e) {}")
	private static native void jsProbeStoredModFiles(OneStringAction done);

	@JSBody(params = {"file"}, script = ""
		+ "var s = typeof window !== 'undefined' && window.__minecraftEngineSite;"
		+ "var running = !!(s && s.mode === 'engine' && s.runs && s.runs[file]);"
		+ "if (s) {"
		+ "  [s.asked, s.files, s.failedMods, s.set, s.runs].forEach(function(map) { if (map) { delete map[file]; } });"
		+ "}"
		+ "if (globalThis.__eaglerJvmReports) { delete globalThis.__eaglerJvmReports[file]; }"
		+ "var clear = function(store, key) {"
		+ "  var raw = store.getItem(key);"
		+ "  if (!raw) { return; }"
		+ "  if (raw.indexOf(JSON.stringify(file)) >= 0) { store.removeItem(key); return; }"
		+ "  var held = JSON.parse(raw).held;"
		+ "  if (typeof held === 'string' && held.indexOf(file) >= 0) { store.removeItem(key); }"
		+ "};"
		+ "try { clear(globalThis.sessionStorage, 'minecraft.webmods.session'); } catch (e) {}"
		+ "try { clear(globalThis.localStorage, 'minecraft.webmods.session.fb'); } catch (e) {}"
		+ "return running;")
	private static native boolean jsForgetEngineFile(String file);

	/** The mod files this page start was to run, one a line; none while the mods are held back. */
	@JSBody(script = ""
		+ "var s = typeof window !== 'undefined' && window.__minecraftEngineParts ? window.__minecraftEngineSite : null;"
		+ "if (!s || !s.asked || (s.mode !== 'engine' && s.mode !== 'none')) { return ''; }"
		+ "var out = [];"
		+ "for (var k in s.asked) {"
		+ "  if (Object.prototype.hasOwnProperty.call(s.asked, k) && s.asked[k] === true) { out.push(k); }"
		+ "}"
		+ "return out.join('\\n');")
	private static native String jsEngineAsked();

	@JSBody(script = ""
		+ "var s = typeof window !== 'undefined' && window.__minecraftEngineParts ? window.__minecraftEngineSite : null;"
		+ "return !!(s && s.set && typeof s.set === 'object');")
	private static native boolean jsEngineHasSession();

	/** 1 or 0 when this page start was given its own choice for the file (a world's, a server's), else -1. */
	@JSBody(params = {"file"}, script = ""
		+ "var s = typeof window !== 'undefined' && window.__minecraftEngineParts ? window.__minecraftEngineSite : null;"
		+ "var set = s && s.set && typeof s.set === 'object' ? s.set : null;"
		+ "if (!set || !Object.prototype.hasOwnProperty.call(set, file) || typeof set[file] !== 'boolean') { return -1; }"
		+ "return set[file] ? 1 : 0;")
	private static native int jsEngineSessionState(String file);

	/** The world this page start is to go on with, once; '' when there is none. */
	@JSBody(script = ""
		+ "var s = typeof window !== 'undefined' && window.__minecraftEngineParts ? window.__minecraftEngineSite : null;"
		+ "var v = s && typeof s.open === 'string' ? s.open : '';"
		+ "if (s) { s.open = ''; }"
		+ "return v;")
	private static native String jsEngineTakeOpen();

	/**
	 * Save the engine's per-file recovery plan before a construction failure reloads the page.
	 * Older translators can only hold back the entire set for one launch.
	 */
	public static boolean engineHoldAndReload(final String why) {
		if (!jsEngineAvailable() || !"engine".equals(engineMode()) || !jsEngineLeaveHeld(why == null ? "" : why)) {
			return false;
		}
		reloadNow();
		return true;
	}

	@JSBody(params = "why", script = ""
		+ "try {"
		+ "  var t = window.EaglerJvmTranslator;"
		+ "  if (t && typeof t.engineRecoverFromFailure === 'function') {"
		+ "    var plan = t.engineRecoverFromFailure(String(why), 'Mod failed to load', { persistHeld: true });"
		+ "    return !!(plan && plan.persisted);"
		+ "  }"
		+ "  window.sessionStorage.setItem('minecraft.webmods.session', JSON.stringify({ held: String(why).slice(0, 400) }));"
		+ "  return true;"
		+ "} catch (e) { return false; }")
	private static native boolean jsEngineLeaveHeld(String why);

	/** Leaves the next start of this page its own choice of mods ('+file' and '-file' lines) and a world to open. */
	@JSBody(params = {"lines", "open"}, script = ""
		+ "try {"
		+ "  var set = {}, list = lines ? String(lines).split('\\n') : [];"
		+ "  for (var i = 0; i < list.length; i++) {"
		+ "    var e = list[i];"
		+ "    if (e.length > 1) { set[e.substring(1)] = e.charAt(0) === '+'; }"
		+ "  }"
		+ "  var v = { set: set };"
		+ "  if (open) { v.open = String(open); }"
		+ "  window.sessionStorage.setItem('minecraft.webmods.session', JSON.stringify(v));"
		+ "  return true;"
		+ "} catch (e) { return false; }")
	private static native boolean jsEngineLeaveSession(String lines, String open);

	@JSBody(script = "return !!(window.EaglerJvmTranslator && typeof window.EaglerJvmTranslator.loadJar === 'function'"
		+ " && window.EaglerJvmBridge && typeof window.EaglerJvmBridge.install === 'function');")
	private static native boolean jsHasJvmTranslator();

	@JSBody(script = "return typeof window.__minecraftEnsureJvmMods === 'function';")
	private static native boolean jsCanEnsureJvmMods();

	@JSBody(params = {"cb"}, script = ""
		+ "if (typeof window.__minecraftEnsureJvmMods !== 'function') { cb(false); return; }"
		+ "window.__minecraftEnsureJvmMods().then(function(ok) {"
		+ "  var ready = !!(ok && window.EaglerJvmTranslator && typeof window.EaglerJvmTranslator.loadJar === 'function'"
		+ "    && window.EaglerJvmBridge && typeof window.EaglerJvmBridge.install === 'function');"
		+ "  cb(ready);"
		+ "}, function() { cb(false); });")
	private static native void jsEnsureJvmMods(BoolCallback cb);

	@JSBody(script = "return !!(window.EaglerJvmTranslator && typeof window.EaglerJvmTranslator.loadJarBatch === 'function'"
		+ " && window.EaglerJvmBridge && typeof window.EaglerJvmBridge.install === 'function');")
	private static native boolean jsHasLoadJarBatch();

	@JSBody(script = "window.__eaglerJvmPendingBatch = [];")
	private static native void jsBeginJavaBatch();

	@JSBody(params = {"filename", "id", "name", "version", "int8Data"}, script = ""
		+ "var batch = window.__eaglerJvmPendingBatch || (window.__eaglerJvmPendingBatch = []);"
		+ "var u8 = (int8Data.byteOffset === 0 && int8Data.byteLength === int8Data.buffer.byteLength)"
		+ "  ? new Uint8Array(int8Data.buffer)"
		+ "  : new Uint8Array(int8Data.buffer.slice(int8Data.byteOffset, int8Data.byteOffset + int8Data.byteLength));"
		+ "batch.push({ filename: filename, bytes: u8, opts: { id: id || '', name: name || '', version: version || '', filename: filename } });")
	private static native void jsPushJavaBatchEntry(String filename, String id, String name, String version, Int8Array int8Data);

	@JSBody(script = ""
		+ "var reports = window.__eaglerJvmReports || (window.__eaglerJvmReports = {});"
		+ "var batch = window.__eaglerJvmPendingBatch || [];"
		+ "window.__eaglerJvmPendingBatch = null;"
		+ "var t = window.EaglerJvmTranslator;"
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!t || typeof t.loadJarBatch !== 'function' || !b || typeof b.install !== 'function') {"
		+ "  for (var bi = 0; bi < batch.length; bi++) {"
		+ "    var bfn = batch[bi].filename;"
		+ "    reports[bfn] = { ok: false, classesLoaded: 0, entrypointsRun: 0, mixinsAttached: 0, mixinsUnsupported: 0, summary: '', error: 'Offline Java mod runtime not fully loaded' };"
		+ "  }"
		+ "  return;"
		+ "}"
		+ "try {"
		+ "  var records = t.loadJarBatch(batch, { side: 'client' }) || [];"
		+ "  for (var ri = 0; ri < batch.length; ri++) {"
		+ "    var fn = batch[ri].filename;"
		+ "    var res = records[ri] || null;"
		+ "    var ok = !!(res && res.ok);"
		+ "    var cls = res && res.classesLoaded ? (res.classesLoaded | 0) : 0;"
		+ "    var ep = res && Array.isArray(res.entrypointsRun) ? res.entrypointsRun.length : (res && res.entrypointsRun ? (res.entrypointsRun | 0) : 0);"
		+ "    var mx = res && res.mixinsAttached ? (res.mixinsAttached | 0) : 0;"
		+ "    var mxU = res && res.mixinsUnsupported ? (res.mixinsUnsupported | 0) : 0;"
		+ "    var sum = (res && typeof res.summary === 'string') ? res.summary.trim() : '';"
		+ "    var err = '';"
		+ "    if (res && Array.isArray(res.errors) && res.errors.length) {"
		+ "      var parts = [];"
		+ "      for (var ei = 0; ei < res.errors.length && parts.length < 2; ei++) {"
		+ "        var item = res.errors[ei];"
		+ "        if (item != null && String(item).trim()) { parts.push(String(item).trim()); }"
		+ "      }"
		+ "      err = parts.join('; ');"
		+ "    } else if (res && typeof res.error === 'string') {"
		+ "      err = res.error.trim();"
		+ "    }"
		+ "    var engRec = !!(res && res.engineRecord === true);"
		+ "    var isImp = !!(res && res.impossible === true);"
		+ "    var rStatus = (res && typeof res.runtimeStatus === 'string') ? res.runtimeStatus.trim().toLowerCase() : (res && res.needsRestart ? 'restart' : '');"
		+ "    var rReason = (res && typeof res.runtimeReason === 'string') ? res.runtimeReason.trim() : '';"
		+ "    if (!ok && !err) { err = 'Java mod translation failed'; }"
		+ "    reports[fn] = { ok: ok, engineRecord: engRec, impossible: isImp, classesLoaded: cls, entrypointsRun: ep, mixinsAttached: mx, mixinsUnsupported: mxU, summary: sum, error: err, runtimeStatus: rStatus, runtimeReason: rReason };"
		+ "  }"
		+ "} catch (e) {"
		+ "  var msg = (e && e.message) ? String(e.message) : String(e);"
		+ "  console.error('[webmods] EaglerJvmTranslator.loadJarBatch error:', e);"
		+ "  for (var fi = 0; fi < batch.length; fi++) {"
		+ "    var ffn = batch[fi].filename;"
		+ "    if (!reports[ffn]) {"
		+ "      reports[ffn] = { ok: false, classesLoaded: 0, entrypointsRun: 0, mixinsAttached: 0, mixinsUnsupported: 0, summary: '', error: msg };"
		+ "    }"
		+ "  }"
		+ "}")
	private static native void jsRunJavaBatch();

	@JSBody(params = {"filename"}, script = "var r = window.__eaglerJvmReports && window.__eaglerJvmReports[filename]; return !!(r && r.ok);")
	private static native boolean jsJvmReportOk(String filename);

	@JSBody(params = {"filename", "id", "name", "version", "int8Data"}, script = ""
		+ "var reports = window.__eaglerJvmReports || (window.__eaglerJvmReports = {});"
		+ "var t = window.EaglerJvmTranslator;"
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!t || typeof t.loadJar !== 'function' || !b || typeof b.install !== 'function') {"
		+ "  reports[filename] = { ok: false, classesLoaded: 0, entrypointsRun: 0, mixinsAttached: 0, mixinsUnsupported: 0, summary: '', error: 'Offline Java mod runtime not fully loaded' };"
		+ "  return false;"
		+ "}"
		+ "try {"
		+ "  var u8 = (int8Data.byteOffset === 0 && int8Data.byteLength === int8Data.buffer.byteLength)"
		+ "    ? new Uint8Array(int8Data.buffer)"
		+ "    : new Uint8Array(int8Data.buffer.slice(int8Data.byteOffset, int8Data.byteOffset + int8Data.byteLength));"
		+ "  var res = t.loadJar(filename, u8, { id: id || '', name: name || '', version: version || '', filename: filename });"
		+ "  var ok = !!(res && res.ok);"
		+ "  var cls = res && res.classesLoaded ? (res.classesLoaded | 0) : 0;"
		+ "  var ep = res && Array.isArray(res.entrypointsRun) ? res.entrypointsRun.length : (res && res.entrypointsRun ? (res.entrypointsRun | 0) : 0);"
		+ "  var mx = res && res.mixinsAttached ? (res.mixinsAttached | 0) : 0;"
		+ "  var mxU = res && res.mixinsUnsupported ? (res.mixinsUnsupported | 0) : 0;"
		+ "  var sum = (res && typeof res.summary === 'string') ? res.summary.trim() : '';"
		+ "  var err = '';"
		+ "  if (res && Array.isArray(res.errors) && res.errors.length) {"
		+ "    var parts = [];"
		+ "    for (var i = 0; i < res.errors.length && parts.length < 2; i++) {"
		+ "      var item = res.errors[i];"
		+ "      if (item != null && String(item).trim()) { parts.push(String(item).trim()); }"
		+ "    }"
		+ "    err = parts.join('; ');"
		+ "  } else if (res && typeof res.error === 'string') {"
		+ "    err = res.error.trim();"
		+ "  }"
		+ "  var engRec = !!(res && res.engineRecord === true);"
		+ "  var isImp = !!(res && res.impossible === true);"
		+ "  var rStatus = (res && typeof res.runtimeStatus === 'string') ? res.runtimeStatus.trim().toLowerCase() : (res && res.needsRestart ? 'restart' : '');"
		+ "  var rReason = (res && typeof res.runtimeReason === 'string') ? res.runtimeReason.trim() : '';"
		+ "  if (!ok && !err) { err = 'Java mod translation failed'; }"
		+ "  reports[filename] = { ok: ok, engineRecord: engRec, impossible: isImp, classesLoaded: cls, entrypointsRun: ep, mixinsAttached: mx, mixinsUnsupported: mxU, summary: sum, error: err, runtimeStatus: rStatus, runtimeReason: rReason };"
		+ "  return ok;"
		+ "} catch (e) {"
		+ "  var msg = (e && e.message) ? String(e.message) : String(e);"
		+ "  reports[filename] = { ok: false, classesLoaded: 0, entrypointsRun: 0, mixinsAttached: 0, mixinsUnsupported: 0, summary: '', error: msg };"
		+ "  console.error('[webmods] EaglerJvmTranslator.loadJar error (' + filename + '):', e);"
		+ "  return false;"
		+ "}")
	private static native boolean jsRunJavaJar(String filename, String id, String name, String version, Int8Array int8Data);

	@JSBody(params = {"filename"}, script = ""
		+ "var reports = window.__eaglerJvmReports;"
		+ "if (reports && reports[filename]) { delete reports[filename]; }"
		+ "var t = window.EaglerJvmTranslator;"
		+ "var ok = false;"
		+ "if (t && typeof t.unloadMod === 'function') {"
		+ "  try { ok = !!t.unloadMod(filename); } catch (e) { console.error('[webmods] unloadMod error (' + filename + '):', e); }"
		+ "}"
		+ "var b = window.EaglerJvmBridge;"
		+ "if (b) {"
		+ "  if (typeof b.onModsUnloaded === 'function') {"
		+ "    try { b.onModsUnloaded([filename]); } catch (e) { console.error('[webmods] onModsUnloaded error:', e); }"
		+ "  } else if (typeof b.clearHudOverlay === 'function') {"
		+ "    try { b.clearHudOverlay(); } catch (e) {}"
		+ "  } else if (typeof b.getOverlayCanvas === 'function') {"
		+ "    try {"
		+ "      var ov = b.getOverlayCanvas();"
		+ "      if (ov) { var c2 = ov.getContext('2d'); if (c2) { c2.clearRect(0, 0, ov.width, ov.height); } }"
		+ "    } catch (e) {}"
		+ "  }"
		+ "}"
		+ "return ok;")
	private static native boolean jsUnloadJavaMod(String filename);

	@JSBody(params = {"keysJson"}, script = ""
		+ "var keys = []; try { keys = JSON.parse(keysJson || '[]'); } catch (e) {}"
		+ "if (!Array.isArray(keys) || !keys.length) { return 0; }"
		+ "var reports = window.__eaglerJvmReports;"
		+ "if (reports) {"
		+ "  for (var ri = 0; ri < keys.length; ri++) {"
		+ "    if (reports[keys[ri]]) { delete reports[keys[ri]]; }"
		+ "  }"
		+ "}"
		+ "var t = window.EaglerJvmTranslator;"
		+ "var count = 0;"
		+ "if (t) {"
		+ "  if (typeof t.unloadMods === 'function') {"
		+ "    try {"
		+ "      var res = t.unloadMods(keys);"
		+ "      count = (res && typeof res.count === 'number') ? (res.count | 0) : keys.length;"
		+ "    } catch (e) { console.error('[webmods] unloadMods batch error:', e); }"
		+ "  } else if (typeof t.unloadMod === 'function') {"
		+ "    for (var ti = 0; ti < keys.length; ti++) {"
		+ "      try { if (t.unloadMod(keys[ti])) { count++; } } catch (e) { console.error('[webmods] unloadMod error (' + keys[ti] + '):', e); }"
		+ "    }"
		+ "  }"
		+ "}"
		+ "var b = window.EaglerJvmBridge;"
		+ "if (b) {"
		+ "  if (typeof b.onModsUnloaded === 'function') {"
		+ "    try { b.onModsUnloaded(keys); } catch (e) { console.error('[webmods] onModsUnloaded batch error:', e); }"
		+ "  } else if (typeof b.clearHudOverlay === 'function') {"
		+ "    try { b.clearHudOverlay(); } catch (e) {}"
		+ "  } else if (typeof b.getOverlayCanvas === 'function') {"
		+ "    try {"
		+ "      var ov = b.getOverlayCanvas();"
		+ "      if (ov) { var c2 = ov.getContext('2d'); if (c2) { c2.clearRect(0, 0, ov.width, ov.height); } }"
		+ "    } catch (e) {}"
		+ "  }"
		+ "}"
		+ "return count | 0;")
	private static native int jsUnloadJavaModsBatch(String keysJson);

	@JSBody(params = {"filename", "modId"}, script = ""
		+ "var t = window.EaglerJvmTranslator;"
		+ "if (!t || typeof t.getModReport !== 'function') { return; }"
		+ "var res = t.getModReport(filename);"
		+ "if (!res && modId) { res = t.getModReport(modId); }"
		+ "if (!res || typeof res !== 'object') { return; }"
		+ "var reports = window.__eaglerJvmReports || (window.__eaglerJvmReports = {});"
		+ "var cur = reports[filename] || {};"
		+ "cur.engineRecord = res.engineRecord === true;"
		+ "cur.ok = !!(res.ok || cur.ok);"
		+ "cur.classesLoaded = res.classesLoaded ? (res.classesLoaded | 0) : (cur.classesLoaded | 0);"
		+ "cur.entrypointsRun = Array.isArray(res.entrypointsRun) ? res.entrypointsRun.length : (res.entrypointsRun ? (res.entrypointsRun | 0) : (cur.entrypointsRun | 0));"
		+ "cur.mixinsAttached = res.mixinsAttached ? (res.mixinsAttached | 0) : (cur.mixinsAttached | 0);"
		+ "cur.mixinsUnsupported = res.mixinsUnsupported ? (res.mixinsUnsupported | 0) : (cur.mixinsUnsupported | 0);"
		+ "if (typeof res.summary === 'string' && res.summary.trim()) { cur.summary = res.summary.trim(); }"
		+ "var sc = typeof res.softStubCount === 'number' ? (res.softStubCount | 0) : (Array.isArray(res.softStubs) ? res.softStubs.length : 0);"
		+ "cur.softStubCount = sc > 0 ? sc : 0;"
		+ "cur.hookSkips = typeof res.hookSkips === 'number' && res.hookSkips > 0 ? (res.hookSkips | 0) : 0;"
		+ "cur.hudDraws = typeof res.hudDraws === 'number' && res.hudDraws > 0 ? (res.hudDraws | 0) : 0;"
		+ "cur.needsNative3DRenderer = !!(res.needsNative3DRenderer || res.missingGpuRenderer);"
		+ "cur.impossible = !!(res.impossible === true);"
		+ "cur.runtimeStatus = typeof res.runtimeStatus === 'string' ? res.runtimeStatus.trim().toLowerCase() : '';"
		+ "cur.runtimeReason = typeof res.runtimeReason === 'string' ? res.runtimeReason.trim() : '';"
		+ "cur.lastHookError = typeof res.lastHookError === 'string' ? res.lastHookError.trim() : '';"
		+ "reports[filename] = cur;")
	private static native void jsSyncJvmReportCache(String filename, String modId);

	@JSBody(params = {"filename"}, script = "var r = window.__eaglerJvmReports && window.__eaglerJvmReports[filename]; return !!(r && r.engineRecord);")
	private static native boolean jsEngineReport(String filename);

	@JSBody(params = {"filename"}, script = "var r = window.__eaglerJvmReports && window.__eaglerJvmReports[filename]; return r && r.summary ? String(r.summary) : '';")
	private static native String jsJvmReportSummary(String filename);

	@JSBody(params = {"filename"}, script = "var r = window.__eaglerJvmReports && window.__eaglerJvmReports[filename]; return r && r.error ? String(r.error) : '';")
	private static native String jsJvmReportError(String filename);

	@JSBody(params = {"filename"}, script = "var r = window.__eaglerJvmReports && window.__eaglerJvmReports[filename]; return r ? (r.classesLoaded | 0) : 0;")
	private static native int jsJvmReportClassesLoaded(String filename);

	@JSBody(params = {"filename"}, script = "var r = window.__eaglerJvmReports && window.__eaglerJvmReports[filename]; return r ? (r.entrypointsRun | 0) : 0;")
	private static native int jsJvmReportEntrypointsRun(String filename);

	@JSBody(params = {"filename"}, script = "var r = window.__eaglerJvmReports && window.__eaglerJvmReports[filename]; return r ? (r.mixinsAttached | 0) : 0;")
	private static native int jsJvmReportMixinsAttached(String filename);

	@JSBody(params = {"filename"}, script = "var r = window.__eaglerJvmReports && window.__eaglerJvmReports[filename]; return r ? (r.mixinsUnsupported | 0) : 0;")
	private static native int jsJvmReportMixinsUnsupported(String filename);

	@JSBody(params = {"filename"}, script = "var r = window.__eaglerJvmReports && window.__eaglerJvmReports[filename]; return r ? (r.softStubCount | 0) : 0;")
	private static native int jsJvmReportSoftStubCount(String filename);

	@JSBody(params = {"filename"}, script = "var r = window.__eaglerJvmReports && window.__eaglerJvmReports[filename]; return r ? (r.hookSkips | 0) : 0;")
	private static native int jsJvmReportHookSkips(String filename);

	@JSBody(params = {"filename"}, script = "var r = window.__eaglerJvmReports && window.__eaglerJvmReports[filename]; return r ? (r.hudDraws | 0) : 0;")
	private static native int jsJvmReportHudDraws(String filename);

	@JSBody(params = {"filename"}, script = "var r = window.__eaglerJvmReports && window.__eaglerJvmReports[filename]; return !!(r && r.needsNative3DRenderer);")
	private static native boolean jsJvmReportNeedsNative3D(String filename);

	@JSBody(params = {"filename"}, script = "var r = window.__eaglerJvmReports && window.__eaglerJvmReports[filename]; return !!(r && r.impossible);")
	private static native boolean jsJvmReportImpossible(String filename);

	@JSBody(params = {"modId"}, script = "var t = window.EaglerJvmTranslator; return !!(t && typeof t.isImpossibleModId === 'function' && t.isImpossibleModId(modId));")
	private static native boolean jsIsImpossibleModId(String modId);

	@JSBody(params = {"filename"}, script = "var r = window.__eaglerJvmReports && window.__eaglerJvmReports[filename]; return r && r.runtimeStatus ? String(r.runtimeStatus) : '';")
	private static native String jsJvmReportRuntimeStatus(String filename);

	@JSBody(params = {"filename"}, script = "var r = window.__eaglerJvmReports && window.__eaglerJvmReports[filename]; return r && r.runtimeReason ? String(r.runtimeReason) : '';")
	private static native String jsJvmReportRuntimeReason(String filename);

	@JSBody(params = {"filename"}, script = "var r = window.__eaglerJvmReports && window.__eaglerJvmReports[filename]; return r && r.lastHookError ? String(r.lastHookError) : '';")
	private static native String jsJvmReportLastHookError(String filename);

	@JSBody(params = {"hookName", "val"}, script = ""
		+ "var t = window.EaglerJvmTranslator;"
		+ "if (!t || typeof t.dispatchHook !== 'function') { return val; }"
		+ "var ctx = window.__eaglerJvmNumCtx;"
		+ "if (!ctx) { ctx = { value: val, returnValue: undefined, result: undefined, cancelled: false }; window.__eaglerJvmNumCtx = ctx; }"
		+ "ctx.value = val; ctx.returnValue = undefined; ctx.result = undefined; ctx.cancelled = false;"
		+ "try {"
		+ "  var res = t.dispatchHook(hookName, ctx);"
		+ "  if (typeof res === 'number' && isFinite(res)) { return res; }"
		+ "  if (res && typeof res === 'object') {"
		+ "    if (typeof res.returnValue === 'number' && isFinite(res.returnValue)) { return res.returnValue; }"
		+ "    if (typeof res.value === 'number' && isFinite(res.value)) { return res.value; }"
		+ "    if (typeof res.result === 'number' && isFinite(res.result)) { return res.result; }"
		+ "  }"
		+ "  if (typeof ctx.returnValue === 'number' && isFinite(ctx.returnValue)) { return ctx.returnValue; }"
		+ "  if (typeof ctx.value === 'number' && isFinite(ctx.value)) { return ctx.value; }"
		+ "  if (typeof ctx.result === 'number' && isFinite(ctx.result)) { return ctx.result; }"
		+ "} catch (e) {"
		+ "  console.error('[webmods] JVM hook error (' + hookName + '):', e);"
		+ "}"
		+ "return val;")
	private static native double jsDispatchNumericHook(String hookName, double val);

	@JSBody(params = {"tick", "hasPlayer", "inWorld", "doStart", "doWorldStart", "doPlayer", "doWorldEnd", "doEnd"}, script = ""
		+ "var rt = window.__eaglerModsInternal;"
		+ "if (rt && rt.liveState) { rt.liveState.tick = tick; }"
		+ "var bridge = window.EaglerJvmBridge;"
		+ "if (bridge && typeof bridge.prepareTick === 'function') {"
		+ "  try { bridge.prepareTick(tick, rt ? rt.liveState : null); } catch (e) {}"
		+ "}"
		+ "var t = window.EaglerJvmTranslator;"
		+ "if (!t || typeof t.dispatchHook !== 'function') { return; }"
		+ "var ctx = window.__eaglerJvmTickCtx;"
		+ "if (!ctx) { ctx = { tick: 0, hasPlayer: false, inWorld: false, state: null, cancelled: false }; window.__eaglerJvmTickCtx = ctx; }"
		+ "ctx.tick = tick; ctx.hasPlayer = !!hasPlayer; ctx.inWorld = !!inWorld; ctx.state = rt ? rt.liveState : null; ctx.cancelled = false;"
		+ "if (doStart) {"
		+ "  try { t.dispatchHook('tickStart', ctx); } catch (e) { console.error('[webmods] JVM tickStart error:', e); }"
		+ "}"
		+ "if (inWorld && doWorldStart) {"
		+ "  try { t.dispatchHook('worldTickStart', ctx); } catch (e) { console.error('[webmods] JVM worldTickStart error:', e); }"
		+ "}"
		+ "if (hasPlayer && doPlayer) {"
		+ "  try { t.dispatchHook('playerTick', ctx); } catch (e) { console.error('[webmods] JVM playerTick error:', e); }"
		+ "}"
		+ "if (inWorld && doWorldEnd) {"
		+ "  try { t.dispatchHook('worldTickEnd', ctx); } catch (e) { console.error('[webmods] JVM worldTickEnd error:', e); }"
		+ "}"
		+ "if (doEnd) {"
		+ "  try { t.dispatchHook('tickEnd', ctx); } catch (e) { console.error('[webmods] JVM tickEnd error:', e); }"
		+ "}")
	private static native void jsEmitJvmTick(double tick, boolean hasPlayer, boolean inWorld,
			boolean doStart, boolean doWorldStart, boolean doPlayer, boolean doWorldEnd, boolean doEnd);

	@JSBody(params = {"guiWidth", "guiHeight", "guiScale", "partialTick", "screenOpen", "inWorld", "paused", "containerScreen"}, script = ""
		+ "var rt = window.__eaglerModsInternal;"
		+ "var ctx = window.__eaglerJvmHudCtx;"
		+ "if (!ctx) { ctx = { rt: null, state: null, guiWidth: 0, guiHeight: 0, guiScale: 1, partialTick: 1, tickDelta: 1, screenOpen: false, inWorld: false, paused: false, containerScreen: false, guiGraphics: null }; window.__eaglerJvmHudCtx = ctx; }"
		+ "ctx.guiWidth = guiWidth; ctx.guiHeight = guiHeight; ctx.guiScale = guiScale;"
		+ "ctx.partialTick = partialTick; ctx.tickDelta = partialTick;"
		+ "ctx.screenOpen = !!screenOpen; ctx.inWorld = !!inWorld; ctx.paused = !!paused; ctx.containerScreen = !!containerScreen;"
		+ "ctx.state = rt ? rt.liveState : null;"
		+ "var bridge = window.EaglerJvmBridge;"
		+ "var t = window.EaglerJvmTranslator;"
		+ "ctx.rt = (t && typeof t.getSharedRuntime === 'function') ? t.getSharedRuntime() : null;"
		+ "if (bridge && typeof bridge.renderHudOverlay === 'function') {"
		+ "  try { bridge.renderHudOverlay(ctx); } catch (e) { console.error('[webmods] renderHudOverlay error:', e); }"
		+ "}")
	private static native void jsEmitJvmHudRender(int guiWidth, int guiHeight, int guiScale, float partialTick, boolean screenOpen, boolean inWorld, boolean paused, boolean containerScreen);

	@JSBody(params = {"hookName", "screen", "prev", "title"}, script = ""
		+ "var bridge = window.EaglerJvmBridge;"
		+ "if (bridge && typeof bridge.invalidateStateCache === 'function') { try { bridge.invalidateStateCache(); } catch (e) {} }"
		+ "var screenObj = (bridge && typeof bridge.makeScreenObj === 'function') ? bridge.makeScreenObj(screen || null, title || '') : null;"
		+ "var payload = { screen: screen || null, screenName: screen || '', prev: prev || null, prevScreen: prev || null, title: title || '', screenObj: screenObj };"
		+ "if (bridge && typeof bridge.dispatchSimpleEvent === 'function') {"
		+ "  try { bridge.dispatchSimpleEvent(hookName, payload); } catch (e) { console.warn('[webmods] JVM ' + hookName + ' warn:', e); }"
		+ "  return;"
		+ "}"
		+ "var t = window.EaglerJvmTranslator;"
		+ "if (!t || typeof t.dispatchHook !== 'function') { return; }"
		+ "try { t.dispatchHook(hookName, payload); }"
		+ "catch (e) { console.warn('[webmods] JVM ' + hookName + ' warn:', e); }")
	private static native void jsDispatchJvmSimpleScreenHook(String hookName, String screen, String prev, String title);

	@JSBody(params = {"hookName", "detail"}, script = ""
		+ "var payload = { dimension: detail || '', detail: detail || '' };"
		+ "var bridge = window.EaglerJvmBridge;"
		+ "if (bridge && typeof bridge.dispatchSimpleEvent === 'function') {"
		+ "  try { bridge.dispatchSimpleEvent(hookName, payload); } catch (e) { console.warn('[webmods] JVM ' + hookName + ' warn:', e); }"
		+ "  return;"
		+ "}"
		+ "var t = window.EaglerJvmTranslator;"
		+ "if (!t || typeof t.dispatchHook !== 'function') { return; }"
		+ "try { t.dispatchHook(hookName, payload); }"
		+ "catch (e) { console.warn('[webmods] JVM ' + hookName + ' warn:', e); }")
	private static native void jsDispatchJvmSimpleHook(String hookName, String detail);

	@JSBody(params = {"drives"}, script = "window.__mcWebModsDrivesMouse = !!drives;")
	private static native void jsSetDrivesMouse(boolean drives);

	@JSBody(params = {"drives"}, script = "window.__mcWebModsDrivesKey = !!drives;")
	private static native void jsSetDrivesKey(boolean drives);

	@JSBody(params = {"msg"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b) { return msg; }"
		+ "try {"
		+ "  if (typeof b.dispatchChatSendEx === 'function') { return b.dispatchChatSendEx(msg); }"
		+ "  if (typeof b.dispatchChatSend === 'function') { return b.dispatchChatSend(msg) ? null : msg; }"
		+ "} catch (e) { console.warn('[webmods] JVM chatSend warn:', e); }"
		+ "return msg;")
	private static native String jsDispatchBridgeChatSendEx(String msg);

	@JSBody(params = {"cmd"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchCommandSendEx !== 'function') { return cmd; }"
		+ "try { return b.dispatchCommandSendEx(cmd); }"
		+ "catch (e) { console.warn('[webmods] JVM commandSend warn:', e); }"
		+ "return cmd;")
	private static native String jsDispatchBridgeCommandSendEx(String cmd);

	@JSBody(params = {"msg"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchChatReceive !== 'function') { return false; }"
		+ "try { return !!b.dispatchChatReceive(msg); }"
		+ "catch (e) { console.warn('[webmods] JVM chatReceive warn:', e); return false; }")
	private static native boolean jsDispatchBridgeChatReceive(String msg);

	@JSBody(params = {"key", "scancode", "action", "modifiers"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchKey !== 'function') { return false; }"
		+ "try { return !!b.dispatchKey(key, scancode, action, modifiers); }"
		+ "catch (e) { console.warn('[webmods] JVM key warn:', e); return false; }")
	private static native boolean jsDispatchBridgeKey(int key, int scancode, int action, int modifiers);

	@JSBody(params = {"button", "action", "modifiers"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchMouseButton !== 'function') { return false; }"
		+ "try { return !!b.dispatchMouseButton(button, action, modifiers); }"
		+ "catch (e) { console.warn('[webmods] JVM mouse warn:', e); return false; }")
	private static native boolean jsDispatchBridgeMouseButton(int button, int action, int modifiers);

	@JSBody(params = {"dx", "dy"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchMouseScroll !== 'function') { return false; }"
		+ "try { return !!b.dispatchMouseScroll(dx, dy); }"
		+ "catch (e) { console.warn('[webmods] JVM scroll warn:', e); return false; }")
	private static native boolean jsDispatchBridgeMouseScroll(double dx, double dy);

	@JSBody(params = {"sensMod"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchMouseTurn !== 'function') { return sensMod; }"
		+ "try { var out = b.dispatchMouseTurn(sensMod); return (typeof out === 'number' && isFinite(out)) ? out : sensMod; }"
		+ "catch (e) { console.warn('[webmods] JVM mouseTurn warn:', e); return sensMod; }")
	private static native double jsDispatchBridgeMouseTurn(double sensMod);

	@JSBody(params = {"timeDelta"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchMouseMovement !== 'function') { return; }"
		+ "try { b.dispatchMouseMovement(timeDelta); }"
		+ "catch (e) { console.warn('[webmods] JVM mouseMovement warn:', e); }")
	private static native void jsDispatchBridgeMouseMovement(double timeDelta);

	@JSBody(params = {"dx", "dy", "timeDelta"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchMouseTurnPlayer !== 'function') { return false; }"
		+ "try { return !!b.dispatchMouseTurnPlayer(dx, dy, timeDelta); }"
		+ "catch (e) { console.warn('[webmods] JVM mouseTurnPlayer warn:', e); return false; }")
	private static native boolean jsDispatchBridgeMouseTurnPlayer(double dx, double dy, double timeDelta);

	@JSBody(params = {"partialTicks", "yRot", "xRot", "detached", "mirrored", "sleeping"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchCameraAlign !== 'function') { return 0; }"
		+ "try { var out = b.dispatchCameraAlign(partialTicks, yRot, xRot, !!detached, !!mirrored, !!sleeping); return (typeof out === 'number' && isFinite(out)) ? out : 0; }"
		+ "catch (e) { console.warn('[webmods] JVM cameraAlign warn:', e); return 0; }")
	private static native float jsDispatchBridgeCameraAlign(float partialTicks, float yRot, float xRot, boolean detached, boolean mirrored, boolean sleeping);

	@JSBody(params = {"itemId", "count", "linesJoined", "x", "y", "damage", "maxDamage", "meta"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchTooltip !== 'function') { return null; }"
		+ "var arr = (linesJoined !== null && linesJoined !== undefined) ? String(linesJoined).split('\\u001F') : [];"
		+ "try {"
		+ "  var out = b.dispatchTooltip(itemId, count, arr, x, y, damage, maxDamage, meta || null);"
		+ "  if (!out || !Array.isArray(out)) { return null; }"
		+ "  return out.join('\\u001F');"
		+ "} catch (e) { console.warn('[webmods] JVM tooltipRender warn:', e); return null; }")
	private static native String jsDispatchBridgeTooltip(String itemId, int count, String linesJoined, int x, int y, int damage, int maxDamage, JSObject meta);

	@JSBody(params = {"modId", "filename"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.hasModConfigScreen !== 'function') { return false; }"
		+ "try { return !!b.hasModConfigScreen(modId || '', filename || ''); }"
		+ "catch (e) { return false; }")
	private static native boolean jsHasModConfigScreen(String modId, String filename);

	@JSBody(params = {"modId", "filename"}, script = ""
		+ "window.__mcWebLastConfigError = '';"
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.openModConfigScreen !== 'function') { window.__mcWebLastConfigError = 'JVM bridge not loaded'; return false; }"
		+ "try {"
		+ "  var ok = !!b.openModConfigScreen(modId || '', filename || '');"
		+ "  if (!ok && typeof b.getLastConfigError === 'function') {"
		+ "    var r = b.getLastConfigError();"
		+ "    if (r) { window.__mcWebLastConfigError = String(r); }"
		+ "  } else if (!ok && b._lastConfigError) {"
		+ "    window.__mcWebLastConfigError = String(b._lastConfigError);"
		+ "  }"
		+ "  return ok;"
		+ "} catch (e) {"
		+ "  window.__mcWebLastConfigError = (e && e.message) ? String(e.message) : String(e);"
		+ "  console.warn('[webmods] openModConfigScreen warn:', e);"
		+ "  return false;"
		+ "}")
	private static native boolean jsOpenModConfigScreen(String modId, String filename);

	@JSBody(script = ""
		+ "if (window.__mcWebLastConfigError) { return String(window.__mcWebLastConfigError); }"
		+ "var b = window.EaglerJvmBridge;"
		+ "if (b && typeof b.getLastConfigError === 'function') { try { var r = b.getLastConfigError(); if (r) { return String(r); } } catch (e) {} }"
		+ "if (b && b._lastConfigError) { return String(b._lastConfigError); }"
		+ "return '';")
	private static native String jsGetLastConfigScreenError();

	@JSBody(params = {"envStart", "envEnd", "renderDistance", "rdStart", "rdEnd", "skyEnd", "cloudEnd"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchFogSetup !== 'function') { return false; }"
		+ "try {"
		+ "  var out = b.dispatchFogSetup(envStart, envEnd, renderDistance, rdStart, rdEnd, skyEnd, cloudEnd);"
		+ "  if (!out || typeof out !== 'object') { return false; }"
		+ "  var st = window.__mcWebLastFog || (window.__mcWebLastFog = [0, 0, 0, 0, 0, 0]);"
		+ "  if (out.cancelled) { st[0] = 1000000; st[1] = 1000000; st[2] = 1000000; st[3] = 1000000; st[4] = 1000000; st[5] = 1000000; return true; }"
		+ "  st[0] = (typeof out.environmentalStart === 'number' && isFinite(out.environmentalStart)) ? out.environmentalStart : envStart;"
		+ "  st[1] = (typeof out.environmentalEnd === 'number' && isFinite(out.environmentalEnd)) ? out.environmentalEnd : envEnd;"
		+ "  st[2] = (typeof out.renderDistanceStart === 'number' && isFinite(out.renderDistanceStart)) ? out.renderDistanceStart : rdStart;"
		+ "  st[3] = (typeof out.renderDistanceEnd === 'number' && isFinite(out.renderDistanceEnd)) ? out.renderDistanceEnd : rdEnd;"
		+ "  st[4] = (typeof out.skyEnd === 'number' && isFinite(out.skyEnd)) ? out.skyEnd : skyEnd;"
		+ "  st[5] = (typeof out.cloudEnd === 'number' && isFinite(out.cloudEnd)) ? out.cloudEnd : cloudEnd;"
		+ "  return true;"
		+ "} catch (e) { console.warn('[webmods] JVM fogSetup warn:', e); return false; }")
	private static native boolean jsDispatchBridgeFogSetup(float envStart, float envEnd, float renderDistance, float rdStart, float rdEnd, float skyEnd, float cloudEnd);

	@JSBody(params = {"idx"}, script = "var st = window.__mcWebLastFog; return (st && typeof st[idx] === 'number') ? st[idx] : 0;")
	private static native float jsLastFogField(int idx);

	@JSBody(params = {"entityId", "entityType"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchEntityLoad !== 'function') { return; }"
		+ "try { b.dispatchEntityLoad(entityId, entityType); }"
		+ "catch (e) { console.warn('[webmods] JVM entityLoad warn:', e); }")
	private static native void jsDispatchBridgeEntityLoad(int entityId, String entityType);

	@JSBody(params = {"entityId", "entityType"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchEntityUnload !== 'function') { return; }"
		+ "try { b.dispatchEntityUnload(entityId, entityType); }"
		+ "catch (e) { console.warn('[webmods] JVM entityUnload warn:', e); }")
	private static native void jsDispatchBridgeEntityUnload(int entityId, String entityType);

	@JSBody(params = {"soundId", "volume", "pitch", "x", "y", "z", "sourceName"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchSoundPlay !== 'function') { return false; }"
		+ "try { return !!b.dispatchSoundPlay(soundId, volume, pitch, x, y, z, sourceName || 'MASTER'); }"
		+ "catch (e) { console.warn('[webmods] JVM soundPlay warn:', e); return false; }")
	private static native boolean jsDispatchBridgeSoundPlay(String soundId, float volume, float pitch, double x, double y, double z, String sourceName);

	@JSBody(params = {"hookName"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchSimpleEvent !== 'function') { return false; }"
		+ "try { return !!b.dispatchSimpleEvent(hookName, null); }"
		+ "catch (e) { console.warn('[webmods] JVM ' + hookName + ' warn:', e); return false; }")
	private static native boolean jsDispatchBridgeSimpleEvent(String hookName);

	@JSBody(params = {"eventId", "param"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchSimpleEvent !== 'function') { return; }"
		+ "try { b.dispatchSimpleEvent('gameEvent', { eventId: eventId | 0, param: param }); }"
		+ "catch (e) { console.warn('[webmods] JVM gameEvent warn:', e); }")
	private static native void jsDispatchBridgeGameEvent(int eventId, float param);

	@JSBody(params = {"chunkX", "chunkZ"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b) { return; }"
		+ "if (typeof b.dispatchChunkLoad === 'function') {"
		+ "  try { b.dispatchChunkLoad(chunkX | 0, chunkZ | 0); }"
		+ "  catch (e) { console.warn('[webmods] JVM chunkLoad warn:', e); }"
		+ "  return;"
		+ "}"
		+ "if (typeof b.invalidateChunk === 'function') { try { b.invalidateChunk(chunkX | 0, chunkZ | 0); } catch (e) {} }"
		+ "if (typeof b.dispatchSimpleEvent !== 'function') { return; }"
		+ "try { b.dispatchSimpleEvent('chunkLoad', { chunkX: chunkX | 0, chunkZ: chunkZ | 0 }); }"
		+ "catch (e) { console.warn('[webmods] JVM chunkLoad warn:', e); }")
	private static native void jsDispatchBridgeChunkLoad(int chunkX, int chunkZ);

	@JSBody(params = {"chunkX", "chunkZ"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b) { return; }"
		+ "if (typeof b.dispatchChunkUnload === 'function') {"
		+ "  try { b.dispatchChunkUnload(chunkX | 0, chunkZ | 0); }"
		+ "  catch (e) { console.warn('[webmods] JVM chunkUnload warn:', e); }"
		+ "  return;"
		+ "}"
		+ "if (typeof b.invalidateChunk === 'function') { try { b.invalidateChunk(chunkX | 0, chunkZ | 0); } catch (e) {} }"
		+ "if (typeof b.dispatchSimpleEvent !== 'function') { return; }"
		+ "try { b.dispatchSimpleEvent('chunkUnload', { chunkX: chunkX | 0, chunkZ: chunkZ | 0 }); }"
		+ "catch (e) { console.warn('[webmods] JVM chunkUnload warn:', e); }")
	private static native void jsDispatchBridgeChunkUnload(int chunkX, int chunkZ);

	@JSBody(params = {"hookName", "x", "y", "z"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchBlockAction !== 'function') { return false; }"
		+ "try { return !!b.dispatchBlockAction(hookName, x, y, z); }"
		+ "catch (e) { console.warn('[webmods] JVM ' + hookName + ' warn:', e); return false; }")
	private static native boolean jsDispatchBridgeBlockAction(String hookName, int x, int y, int z);

	@JSBody(params = {"entityId"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchSimpleEvent !== 'function') { return false; }"
		+ "try { return !!b.dispatchSimpleEvent('entityInteract', { entityId: entityId | 0 }); }"
		+ "catch (e) { console.warn('[webmods] JVM entityInteract warn:', e); return false; }")
	private static native boolean jsDispatchBridgeEntityInteract(int entityId);

	@JSBody(params = {"screen", "prev", "title"}, script = ""
		+ "var bridge = window.EaglerJvmBridge;"
		+ "if (bridge && typeof bridge.invalidateStateCache === 'function') { try { bridge.invalidateStateCache(); } catch (e) {} }"
		+ "var screenObj = (bridge && typeof bridge.makeScreenObj === 'function') ? bridge.makeScreenObj(screen || null, title || '') : null;"
		+ "var payload = { screen: screen || null, screenName: screen || '', prev: prev || null, prevScreen: prev || null, title: title || '', screenObj: screenObj };"
		+ "if (bridge && typeof bridge.dispatchSimpleEvent === 'function') {"
		+ "  try { bridge.dispatchSimpleEvent('screenInit', payload); }"
		+ "  catch (e) { console.error('[webmods] JVM screenInit error:', e); }"
		+ "  return;"
		+ "}"
		+ "var t = window.EaglerJvmTranslator;"
		+ "if (!t || typeof t.dispatchHook !== 'function') { return; }"
		+ "try { t.dispatchHook('screenInit', payload); }"
		+ "catch (e) { console.error('[webmods] JVM screenInit error:', e); }")
	private static native void jsDispatchJvmScreenInit(String screen, String prev, String title);

	@JSBody(params = {"dim"}, script = ""
		+ "var bridge = window.EaglerJvmBridge;"
		+ "if (bridge && typeof bridge.invalidateStateCache === 'function') { try { bridge.invalidateStateCache(); } catch (e) {} }"
		+ "var payload = { dimension: dim || '' };"
		+ "if (bridge && typeof bridge.dispatchSimpleEvent === 'function') {"
		+ "  try { bridge.dispatchSimpleEvent('worldJoin', payload); }"
		+ "  catch (e) { console.error('[webmods] JVM worldJoin error:', e); }"
		+ "  return;"
		+ "}"
		+ "var t = window.EaglerJvmTranslator;"
		+ "if (!t || typeof t.dispatchHook !== 'function') { return; }"
		+ "try { t.dispatchHook('worldJoin', payload); }"
		+ "catch (e) { console.error('[webmods] JVM worldJoin error:', e); }")
	private static native void jsDispatchJvmWorldJoin(String dim);

	@JSBody(script = ""
		+ "var bridge = window.EaglerJvmBridge;"
		+ "if (bridge && typeof bridge.invalidateStateCache === 'function') { try { bridge.invalidateStateCache(); } catch (e) {} }"
		+ "if (bridge && typeof bridge.dispatchSimpleEvent === 'function') {"
		+ "  try { bridge.dispatchSimpleEvent('worldLeave', {}); }"
		+ "  catch (e) { console.error('[webmods] JVM worldLeave error:', e); }"
		+ "} else {"
		+ "  var t = window.EaglerJvmTranslator;"
		+ "  if (t && typeof t.dispatchHook === 'function') {"
		+ "    try { t.dispatchHook('worldLeave', {}); }"
		+ "    catch (e) { console.error('[webmods] JVM worldLeave error:', e); }"
		+ "  }"
		+ "}"
		+ "if (bridge && typeof bridge.resetWorldSingletons === 'function') { try { bridge.resetWorldSingletons(); } catch (e) {} }")
	private static native void jsDispatchJvmWorldLeave();

	@JSBody(script = ""
		+ "var bridge = window.EaglerJvmBridge;"
		+ "if (bridge && typeof bridge.resetWorldSingletons === 'function') { try { bridge.resetWorldSingletons(); } catch (e) {} }")
	private static native void jsResetJvmWorldSingletons();

	@JSBody(params = {"ev"}, script = "var rt = window.__eaglerModsInternal; return !!(rt && rt.hasEventListeners(ev));")
	private static native boolean jsHasEventListeners(String ev);

	@JSBody(params = {"tick"}, script = "var rt = window.__eaglerModsInternal; if (rt) { rt.emitTick(tick); }")
	private static native void jsEmitTick(double tick);

	@JSBody(params = {"frame", "nowMs", "dtMs", "fps", "screen", "inWorld"},
		script = "var rt = window.__eaglerModsInternal; if (rt) { rt.emitFrame(frame, nowMs, dtMs, fps, screen, inWorld); }")
	private static native void jsEmitFrame(double frame, double nowMs, double dtMs, int fps, String screen, boolean inWorld);

	@JSBody(params = {"next", "prev", "title"},
		script = "var rt = window.__eaglerModsInternal; if (rt) { rt.emitScreen(next, prev, title); }")
	private static native void jsEmitScreenChange(String next, String prev, String title);

	@JSBody(params = {"dim"}, script = "var rt = window.__eaglerModsInternal; if (rt) { rt.emitWorldJoin(dim); }")
	private static native void jsEmitWorldJoin(String dim);

	@JSBody(script = "var rt = window.__eaglerModsInternal; if (rt) { rt.emitWorldLeave(); }")
	private static native void jsEmitWorldLeave();

	@JSBody(params = {"cx", "cz"}, script = "var rt = window.__eaglerModsInternal; if (rt) { rt.emitChunkLoad(cx | 0, cz | 0); }")
	private static native void jsEmitChunkLoad(int cx, int cz);

	@JSBody(params = {"cx", "cz"}, script = "var rt = window.__eaglerModsInternal; if (rt) { rt.emitChunkUnload(cx | 0, cz | 0); }")
	private static native void jsEmitChunkUnload(int cx, int cz);

	@JSBody(params = {"file"}, script = "var rt = window.__eaglerModsInternal; if (rt) { rt.unloadMod(file); }")
	private static native void jsUnloadMod(String file);

	@JSBody(params = {"file"}, script = "var rt = window.__eaglerModsInternal; if (rt) { if (typeof rt.unloadModQuiet === 'function') { rt.unloadModQuiet(file); } else { rt.unloadMod(file); } }")
	private static native void jsUnloadModQuiet(String file);

	@JSBody(params = {"file", "id", "name", "version", "source"},
		script = "var rt = window.__eaglerModsInternal; return rt ? rt.evalMod(file, id, name, version, source) : 'runtime not installed';")
	private static native String jsEvalMod(String file, String id, String name, String version, String source);

	@JSBody(params = {"fnGetGamma", "fnSetGamma", "fnGetFov", "fnSetFov", "fnSetSprinting", "fnSetRotation", "fnTurnPlayer", "fnSetVelocity", "fnReloadNow", "fnBuildProfile"},
		script = ""
		+ "var api = window.EaglerMods;"
		+ "if (!api) { return; }"
		+ "api.reloadMods = api.reload;"
		+ "api.reload = function() { fnReloadNow(); };"
		+ "api.beginBatch = function() { if (window.__mcWebModsBeginBatch) { window.__mcWebModsBeginBatch(); } };"
		+ "api.endBatch = function() { if (window.__mcWebModsEndBatch) { window.__mcWebModsEndBatch(); } };"
		+ "api.getGamma = function() { return fnGetGamma(); };"
		+ "api.setGamma = function(val) { var n = Number(val); return isNaN(n) ? fnGetGamma() : fnSetGamma(n); };"
		+ "api.getFov = function() { return fnGetFov(); };"
		+ "api.setFov = function(val) { var n = Number(val); return isNaN(n) ? fnGetFov() : fnSetFov(Math.round(n) | 0); };"
		+ "api.setSprinting = function(val) { return !!fnSetSprinting(!!val); };"
		+ "api.setRotation = function(yaw, pitch) {"
		+ "  var y = (yaw == null) ? NaN : Number(yaw); var p = (pitch == null) ? NaN : Number(pitch);"
		+ "  if (isFinite(y) || isFinite(p)) { fnSetRotation(isFinite(y) ? y : NaN, isFinite(p) ? p : NaN); }"
		+ "};"
		+ "api.turnPlayer = function(dy, dx) {"
		+ "  var y = Number(dy); var x = Number(dx);"
		+ "  if (isFinite(y) && isFinite(x)) { fnTurnPlayer(y, x); }"
		+ "};"
		+ "api.setVelocity = function(vx, vy, vz) {"
		+ "  var x = Number(vx); var y = Number(vy); var z = Number(vz);"
		+ "  if (isFinite(x) && isFinite(y) && isFinite(z)) { fnSetVelocity(x, y, z); }"
		+ "};"
		+ "api.getJvmReport = function(key) {"
		+ "  var t = window.EaglerJvmTranslator;"
		+ "  return (t && typeof t.getModReport === 'function') ? t.getModReport(key) : null;"
		+ "};"
		+ "api.buildProfile = function(profile) { fnBuildProfile(profile == null ? '' : String(profile)); };"
		+ "api.getBuilderStatus = function() {"
		+ "  var b = window.__eaglerModBuilder;"
		+ "  return b ? b.getStatusSnapshot() : { connected: false, building: false, readyForReload: false, state: 'idle', status: '', progress: 0, elapsedSec: 0, error: '' };"
		+ "};")
	private static native void installExtendedJsApi(
			DoubleSupplierJs fnGetGamma,
			DoubleToDouble fnSetGamma,
			IntSupplierJs fnGetFov,
			IntToInt fnSetFov,
			BoolToBool fnSetSprinting,
			TwoDoubleAction fnSetRotation,
			TwoDoubleAction fnTurnPlayer,
			ThreeDoubleAction fnSetVelocity,
			VoidAction fnReloadNow,
			OneStringAction fnBuildProfile);

	@JSBody(params = {"active", "x", "y", "z", "yaw", "pitch", "roll", "detached"},
		script = ""
		+ "return {"
		+ "  active: !!active, x: x, y: y, z: z,"
		+ "  yaw: yaw, pitch: pitch, roll: roll, detached: !!detached"
		+ "};")
	private static native JSObject jsMakeCameraOverride(
			boolean active, double x, double y, double z,
			float yaw, float pitch, float roll, boolean detached);

	@JSBody(params = {"fnSetCameraOverride", "fnGetCameraOverride", "fnSetVirtualScreenOpen", "fnIsVirtualScreenOpen"},
		script = ""
		+ "var api = window.EaglerMods;"
		+ "if (!api) { return; }"
		+ "api.setCameraOverride = function(active, x, y, z, yaw, pitch, roll, detached) {"
		+ "  var act = !!active;"
		+ "  if (!act) { fnSetCameraOverride(false, NaN, NaN, NaN, NaN, NaN, 0, false); return; }"
		+ "  var px = (x == null) ? NaN : Number(x);"
		+ "  var py = (y == null) ? NaN : Number(y);"
		+ "  var pz = (z == null) ? NaN : Number(z);"
		+ "  var pyaw = (yaw == null) ? NaN : Number(yaw);"
		+ "  var ppitch = (pitch == null) ? NaN : Number(pitch);"
		+ "  var proll = (roll == null) ? 0 : Number(roll);"
		+ "  fnSetCameraOverride(true,"
		+ "    isFinite(px) ? px : NaN,"
		+ "    isFinite(py) ? py : NaN,"
		+ "    isFinite(pz) ? pz : NaN,"
		+ "    isFinite(pyaw) ? pyaw : NaN,"
		+ "    isFinite(ppitch) ? ppitch : NaN,"
		+ "    isFinite(proll) ? proll : 0,"
		+ "    !!detached);"
		+ "};"
		+ "api.getCameraOverride = function() {"
		+ "  return fnGetCameraOverride();"
		+ "};"
		+ "api.setVirtualScreenOpen = function(open, grabsMouse) {"
		+ "  fnSetVirtualScreenOpen(!!open, grabsMouse === undefined ? true : !!grabsMouse);"
		+ "};"
		+ "api.isVirtualScreenOpen = function() {"
		+ "  return !!fnIsVirtualScreenOpen();"
		+ "};")
	private static native void installCameraAndScreenApi(
			CameraOverrideFn fnSetCameraOverride,
			ObjectSupplierJs fnGetCameraOverride,
			TwoBoolAction fnSetVirtualScreenOpen,
			BooleanSupplierJs fnIsVirtualScreenOpen);

	@JSBody(params = {"fnOpenHost", "fnCloseHost", "fnIsHostActive", "fnMeasureWidth", "fnPlayClick"},
		script = ""
		+ "var api = window.EaglerMods;"
		+ "if (!api) { return; }"
		+ "api.openModHostScreen = function(title) {"
		+ "  return !!fnOpenHost(title == null ? '' : String(title));"
		+ "};"
		+ "api.closeModHostScreen = function() {"
		+ "  fnCloseHost();"
		+ "};"
		+ "api.isModHostScreenActive = function() {"
		+ "  return !!fnIsHostActive();"
		+ "};"
		+ "api.measureMcTextWidth = function(str) {"
		+ "  if (str == null || str === '') { return 0; }"
		+ "  return fnMeasureWidth(String(str)) | 0;"
		+ "};"
		+ "api.playUiClickSound = function() {"
		+ "  fnPlayClick();"
		+ "};")
	private static native void installModScreenHostApi(
			StringToBool fnOpenHost,
			VoidAction fnCloseHost,
			BooleanSupplierJs fnIsHostActive,
			StringToInt fnMeasureWidth,
			VoidAction fnPlayClick);

	@JSBody(params = {"guiWidth", "guiHeight", "mouseX", "mouseY", "partialTick"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.renderModScreenNative !== 'function') { return -1; }"
		+ "try { return b.renderModScreenNative(guiWidth | 0, guiHeight | 0, mouseX | 0, mouseY | 0, partialTick) | 0; }"
		+ "catch (e) { console.warn('[webmods] renderModScreenNative warn:', e); return 0; }")
	static native int renderModScreenNative(int guiWidth, int guiHeight, int mouseX, int mouseY, float partialTick);

	@Nullable
	@JSBody(script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "return (b && b._modScreenCmdNum) ? b._modScreenCmdNum : null;")
	static native Float64Array getModScreenCmdNum();

	@Nullable
	@JSBody(script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "var p = b && b._modScreenCmdStrPacked;"
		+ "return (typeof p === 'string') ? p : null;")
	static native String getModScreenCmdStrPacked();

	@JSBody(params = {"index"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "var arr = b && b._modScreenCmdStr;"
		+ "if (!arr || index < 0 || index >= arr.length) { return ''; }"
		+ "var v = arr[index];"
		+ "return v == null ? '' : String(v);")
	static native String getModScreenCmdStr(int index);

	@JSBody(params = {"type", "gx", "gy", "button", "dx", "dy"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchModScreenMouse !== 'function') { return false; }"
		+ "try { return !!b.dispatchModScreenMouse(type, gx, gy, button | 0, dx, dy); }"
		+ "catch (e) { console.warn('[webmods] dispatchModScreenMouse warn:', e); return false; }")
	static native boolean dispatchModScreenMouse(String type, double gx, double gy, int button, double dx, double dy);

	@JSBody(params = {"type", "key", "scancode", "mods", "ch", "isSdlPrimary"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchModScreenKey !== 'function') { return false; }"
		+ "try { return !!b.dispatchModScreenKey(type, key | 0, scancode | 0, mods | 0, ch || '', !!isSdlPrimary); }"
		+ "catch (e) { console.warn('[webmods] dispatchModScreenKey warn:', e); return false; }")
	static native boolean dispatchModScreenKey(String type, int key, int scancode, int mods, String ch, boolean isSdlPrimary);

	@JSBody(params = {"width", "height"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.resizeModScreen !== 'function') { return; }"
		+ "try { b.resizeModScreen(width | 0, height | 0); }"
		+ "catch (e) { console.warn('[webmods] resizeModScreen warn:', e); }")
	static native void resizeModScreen(int width, int height);

	@JSBody(script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b) { return; }"
		+ "if (typeof b.closeModScreenFromHost === 'function') {"
		+ "  try { b.closeModScreenFromHost(); } catch (e) { console.warn('[webmods] closeModScreenFromHost warn:', e); }"
		+ "  return;"
		+ "}"
		+ "if (typeof b.setModScreen === 'function') {"
		+ "  try { b.setModScreen(null); } catch (e) {}"
		+ "}")
	static native void closeModScreenFromHost();

	@JSBody(script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b) { return false; }"
		+ "if (typeof b.isModScreenActive === 'function') { try { return !!b.isModScreenActive(); } catch (e) { return false; } }"
		+ "if (typeof b.getActiveModScreen === 'function') { try { return !!b.getActiveModScreen(); } catch (e) { return false; } }"
		+ "return false;")
	static native boolean isBridgeModScreenActive();

	@JSBody(script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (b && typeof b.clearHudOverlay === 'function') { try { b.clearHudOverlay(); } catch (e) {} }")
	static native void clearHudOverlayFromHost();

	@JSBody(script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.hasNativeHudOverlays !== 'function' || typeof b.renderModHudNative !== 'function') { return false; }"
		+ "try { return !!b.hasNativeHudOverlays(); } catch (e) { return false; }")
	private static native boolean jsHasNativeHudOverlays();

	@JSBody(script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.hasNativeScreenOverlays !== 'function' || typeof b.renderModScreenOverlayNative !== 'function') { return false; }"
		+ "try { return !!b.hasNativeScreenOverlays(); } catch (e) { return false; }")
	private static native boolean jsHasNativeScreenOverlays();

	@JSBody(params = {"guiWidth", "guiHeight", "tickDelta"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.renderModHudNative !== 'function') { return 0; }"
		+ "try { return b.renderModHudNative(guiWidth | 0, guiHeight | 0, tickDelta) | 0; }"
		+ "catch (e) { console.warn('[webmods] renderModHudNative warn:', e); return 0; }")
	private static native int jsRenderModHudNative(int guiWidth, int guiHeight, float tickDelta);

	@JSBody(script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "return !!(b && b._modHudSuppressCrosshair);")
	private static native boolean jsIsModHudCrosshairSuppressed();

	@JSBody(script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "return !!(b && (b._modHudHasCustomOverlay || b._modScreenHasCustomOverlay));")
	private static native boolean jsModHudHasCustomOverlay();

	@JSBody(params = {
			"screenClass", "guiW", "guiH", "mouseX", "mouseY", "tickDelta",
			"leftPos", "topPos", "imageW", "imageH",
			"hoveredSlotIdx", "hoveredItemId", "hoveredItemCount", "hoveredItemDamage", "hoveredItemMaxDamage",
			"hoveredFoodNut", "hoveredFoodSat", "hoveredFoodAlways", "hoveredConsumable"},
		script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.renderModScreenOverlayNative !== 'function') { return 0; }"
		+ "try {"
		+ "  return b.renderModScreenOverlayNative("
		+ "    screenClass || '', guiW | 0, guiH | 0, mouseX | 0, mouseY | 0, tickDelta,"
		+ "    leftPos | 0, topPos | 0, imageW | 0, imageH | 0,"
		+ "    hoveredSlotIdx | 0, hoveredItemId || '', hoveredItemCount | 0, hoveredItemDamage | 0, hoveredItemMaxDamage | 0,"
		+ "    hoveredFoodNut | 0, hoveredFoodSat, !!hoveredFoodAlways, !!hoveredConsumable) | 0;"
		+ "} catch (e) { console.warn('[webmods] renderModScreenOverlayNative warn:', e); return 0; }")
	private static native int jsRenderModScreenOverlayNative(
			String screenClass, int guiW, int guiH, int mouseX, int mouseY, float tickDelta,
			int leftPos, int topPos, int imageW, int imageH,
			int hoveredSlotIdx, String hoveredItemId, int hoveredItemCount, int hoveredItemDamage, int hoveredItemMaxDamage,
			int hoveredFoodNut, float hoveredFoodSat, boolean hoveredFoodAlways, boolean hoveredConsumable);

	@JSBody(script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (b && typeof b.clearOverlayScreen === 'function') { try { b.clearOverlayScreen(); } catch (e) {} }")
	private static native void jsClearModOverlayScreen();

	@JSBody(params = {"type", "gx", "gy", "button", "dx", "dy", "modifiers", "screenClass"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchModOverlayMouse !== 'function') { return false; }"
		+ "try { return !!b.dispatchModOverlayMouse(type, gx, gy, button | 0, dx, dy, modifiers | 0, screenClass || ''); }"
		+ "catch (e) { console.warn('[webmods] dispatchModOverlayMouse warn:', e); return false; }")
	private static native boolean jsDispatchModOverlayMouse(
			String type, double gx, double gy, int button, double dx, double dy, int modifiers, String screenClass);

	@JSBody(params = {"type", "key", "scancode", "mods", "ch", "isSdlPrimary", "screenClass"}, script = ""
		+ "var b = window.EaglerJvmBridge;"
		+ "if (!b || typeof b.dispatchModOverlayKey !== 'function') { return false; }"
		+ "try { return !!b.dispatchModOverlayKey(type, key | 0, scancode | 0, mods | 0, ch || '', !!isSdlPrimary, screenClass || ''); }"
		+ "catch (e) { console.warn('[webmods] dispatchModOverlayKey warn:', e); return false; }")
	private static native boolean jsDispatchModOverlayKey(
			String type, int key, int scancode, int mods, String ch, boolean isSdlPrimary, String screenClass);

	@JSBody(params = {
			"fnGetRegisteredItemIds", "fnGetInventoryJson", "fnGetFoodPropsJson",
			"fnGetRegistryIds", "fnGetRegistryTagsJson", "fnGetRecipesJson",
			"fnGetItemMetaJson", "fnGetDiagnosticsJson"},
		script = ""
		+ "var api = window.EaglerMods;"
		+ "if (!api) { return; }"
		+ "api.getRegisteredItemIds = function() {"
		+ "  try { return fnGetRegisteredItemIds() || ''; } catch (e) { return ''; }"
		+ "};"
		+ "api.getInventory = function() {"
		+ "  try { var raw = fnGetInventoryJson(); return raw ? JSON.parse(raw) : []; } catch (e) { return []; }"
		+ "};"
		+ "api.getFoodProperties = function(itemId) {"
		+ "  try {"
		+ "    var raw = fnGetFoodPropsJson(itemId == null ? '' : String(itemId));"
		+ "    return raw ? JSON.parse(raw) : null;"
		+ "  } catch (e) { return null; }"
		+ "};"
		+ "api.getRegistryIds = function(name) {"
		+ "  try { return fnGetRegistryIds(name == null ? '' : String(name)) || ''; } catch (e) { return ''; }"
		+ "};"
		+ "api.getRegistryTags = function(name) {"
		+ "  try {"
		+ "    var raw = fnGetRegistryTagsJson(name == null ? '' : String(name));"
		+ "    return raw ? JSON.parse(raw) : {};"
		+ "  } catch (e) { return {}; }"
		+ "};"
		+ "api.getRecipesJson = function() {"
		+ "  try { return fnGetRecipesJson() || '[]'; } catch (e) { return '[]'; }"
		+ "};"
		+ "api.getRecipes = function() {"
		+ "  try { var raw = fnGetRecipesJson(); return raw ? JSON.parse(raw) : []; } catch (e) { return []; }"
		+ "};"
		+ "api.getItemMeta = function(itemId) {"
		+ "  try {"
		+ "    var raw = fnGetItemMetaJson(itemId == null ? '' : String(itemId));"
		+ "    return raw ? JSON.parse(raw) : null;"
		+ "  } catch (e) { return null; }"
		+ "};"
		+ "function buildDiag() {"
		+ "  var out = null;"
		+ "  try { var raw = fnGetDiagnosticsJson(); out = raw ? JSON.parse(raw) : {}; } catch (e) { out = { error: String(e) }; }"
		+ "  out.bridgeReports = window.__eaglerJvmReports || {};"
		+ "  var b = window.EaglerJvmBridge;"
		+ "  if (b && typeof b.getSkippedHooks === 'function') {"
		+ "    try { out.skippedHooks = b.getSkippedHooks(); } catch (e) { out.skippedHooks = []; }"
		+ "  } else if (b && b._skippedHooks) {"
		+ "    out.skippedHooks = b._skippedHooks;"
		+ "  }"
		+ "  if (b && typeof b.getDiagnostics === 'function') {"
		+ "    try { out.bridgeDiagnostics = b.getDiagnostics(); } catch (e) {}"
		+ "  }"
		+ "  return out;"
		+ "}"
		+ "api.getDiagnostics = buildDiag;"
		+ "window.__webcraftModDiagnostics = buildDiag;")
	private static native void installOverlayDataApi(
			StringSupplier fnGetRegisteredItemIds,
			StringSupplier fnGetInventoryJson,
			StringToString fnGetFoodPropsJson,
			StringToString fnGetRegistryIds,
			StringToString fnGetRegistryTagsJson,
			StringSupplier fnGetRecipesJson,
			StringToString fnGetItemMetaJson,
			StringSupplier fnGetDiagnosticsJson);

	@JSBody(params = {"fnSetEnabled", "fnSetAutoEnabled", "fnIsEnabled", "fnSetDistance", "fnGetDistance", "fnSetGenEnabled", "fnIsGenEnabled", "fnGetStatsJson"},
		script = ""
		+ "var api = window.EaglerMods;"
		+ "if (!api) { return; }"
		+ "api.lod = {"
		+ "  setEnabled: function(v) { return !!fnSetEnabled(!!v); },"
		+ "  setAutoEnabled: function(v) { return !!fnSetAutoEnabled(!!v); },"
		+ "  isEnabled: function() { return !!fnIsEnabled(); },"
		+ "  setDistance: function(chunks) {"
		+ "    var n = Number(chunks);"
		+ "    return isFinite(n) ? (fnSetDistance(Math.round(n) | 0) | 0) : (fnGetDistance() | 0);"
		+ "  },"
		+ "  getDistance: function() { return fnGetDistance() | 0; },"
		+ "  setGenEnabled: function(v) { return !!fnSetGenEnabled(!!v); },"
		+ "  isGenEnabled: function() { return !!fnIsGenEnabled(); },"
		+ "  getStats: function() {"
		+ "    try {"
		+ "      var raw = fnGetStatsJson();"
		+ "      return raw ? JSON.parse(raw) : { enabled: !!fnIsEnabled(), distanceChunks: fnGetDistance() | 0, proceduralGenEnabled: !!fnIsGenEnabled() };"
		+ "    } catch (e) {"
		+ "      return { enabled: !!fnIsEnabled(), distanceChunks: fnGetDistance() | 0, proceduralGenEnabled: !!fnIsGenEnabled() };"
		+ "    }"
		+ "  }"
		+ "};")
	private static native void installLodApi(
			BoolToBool fnSetEnabled,
			BoolToBool fnSetAutoEnabled,
			BooleanSupplierJs fnIsEnabled,
			IntToInt fnSetDistance,
			IntSupplierJs fnGetDistance,
			BoolToBool fnSetGenEnabled,
			BooleanSupplierJs fnIsGenEnabled,
			StringSupplier fnGetStatsJson);

	@JSBody(params = {"fnRemoveBatchJson", "fnApplyPendingJson", "fnListModpacksJson", "fnExportManifestJson"},
		script = ""
		+ "var api = window.EaglerMods;"
		+ "if (!api) { return; }"
		+ "api.removeBatch = function(files) {"
		+ "  var arr = Array.isArray(files) ? files : [];"
		+ "  return fnRemoveBatchJson(JSON.stringify(arr)) | 0;"
		+ "};"
		+ "api.applyPendingChanges = function(removals, enabledMap) {"
		+ "  var rem = Array.isArray(removals) ? removals : [];"
		+ "  var map = (enabledMap && typeof enabledMap === 'object') ? enabledMap : {};"
		+ "  return fnApplyPendingJson(JSON.stringify(rem), JSON.stringify(map)) | 0;"
		+ "};"
		+ "api.listModpacks = function() {"
		+ "  try { return JSON.parse(fnListModpacksJson() || '[]'); } catch (e) { return []; }"
		+ "};"
		+ "api.exportActiveModManifest = function() {"
		+ "  try { return JSON.parse(fnExportManifestJson() || '[]'); } catch (e) { return []; }"
		+ "};")
	private static native void installBatchAndManifestApi(
			StringToInt fnRemoveBatchJson,
			TwoStringToInt fnApplyPendingJson,
			StringSupplier fnListModpacksJson,
			StringSupplier fnExportManifestJson);

	@JSBody(params = {
			"fnToast", "fnIsSafeAutoReload", "fnIsInWorld", "fnReloadNow",
			"fnFlushSaves", "fnBootedProfile", "fnSelectedProfile"},
		script = ""
		+ "var state = {"
		+ "  connected: false, probed: false, baseUrl: '', building: false, readyForReload: false,"
		+ "  buildState: 'idle', statusText: '', activeProfile: 'dropped', jobId: '', stage: '',"
		+ "  progress: 0, elapsedSec: 0, lastError: '', lastToastStage: '', rev: 0,"
		+ "  fileStates: {}, fileErrors: {}, profileMods: {},"
		+ "  pollTimer: null, pollFailures: 0, autoReloadTimer: null, autoHideTimer: null, probePromise: null"
		+ "};"
		+ "function bump() { state.rev = (state.rev + 1) | 0; }"
		+ "function lsGetSafe(k) { try { return window.localStorage.getItem(k); } catch (e) { return null; } }"
		+ "function lsSetSafe(k, v) { try { if (!v) { window.localStorage.removeItem(k); } else { window.localStorage.setItem(k, v); } } catch (e) {} }"
		+ "function trimSlash(u) { return String(u || '').replace(/\\/+$/, ''); }"
		+ "function shortText(s, max) { var t = String(s == null ? '' : s); return t.length > max ? (t.substring(0, max - 3) + '...') : t; }"
		+ "function clearAutoHide() {"
		+ "  if (state.autoHideTimer) { clearTimeout(state.autoHideTimer); state.autoHideTimer = null; }"
		+ "}"
		+ "function cancelAutoReload() {"
		+ "  if (state.autoReloadTimer) { clearTimeout(state.autoReloadTimer); state.autoReloadTimer = null; }"
		+ "}"
		+ "function hideToastEl() {"
		+ "  clearAutoHide();"
		+ "  var el = document.getElementById('eagler-mod-build-toast');"
		+ "  if (el && el.parentNode) { el.parentNode.removeChild(el); }"
		+ "}"
		+ "function renderMcToast(mode, title, detail, showBar, pct, buttons, dismissible, autoHideMs) {"
		+ "  clearAutoHide();"
		+ "  hideToastEl();"
		+ "  if (title || detail) {"
		+ "    fnToast(title || 'Mods', shortText(detail || '', 140));"
		+ "  }"
		+ "}"
		+ "if (window.MinecraftWeb) {"
		+ "  window.MinecraftWeb._inGameToast = function(t, m) { fnToast(t, m); };"
		+ "  if (typeof window.MinecraftWeb._flushGameToasts === 'function') {"
		+ "    try { window.MinecraftWeb._flushGameToasts(); } catch (eFl) {}"
		+ "  }"
		+ "}"
		+ "function normalizePct(val, fallback) {"
		+ "  if (typeof val !== 'number' || isNaN(val)) { return fallback; }"
		+ "  if (val > 0 && val < 1) { return Math.round(val * 100); }"
		+ "  return Math.max(0, Math.min(100, Math.round(val)));"
		+ "}"
		+ "function stageTitle(st, stage) {"
		+ "  if (stage && String(stage).trim()) { return String(stage).trim(); }"
		+ "  if (st === 'debouncing') { return 'Waiting for dropped mods...'; }"
		+ "  if (st === 'scanning') { return 'Scanning Fabric JARs...'; }"
		+ "  if (st === 'baking') { return 'Baking Fabric Mixins...'; }"
		+ "  if (st === 'linking') { return 'Linking WebAssembly...'; }"
		+ "  if (st === 'splitting') { return 'Optimizing WASM chunks...'; }"
		+ "  return 'Preparing mod engine...';"
		+ "}"
		+ "function extractReason(res) {"
		+ "  if (!res || typeof res !== 'object') { return ''; }"
		+ "  if (res.error && String(res.error).trim()) { return String(res.error).trim(); }"
		+ "  if (res.message && String(res.message).trim()) { return String(res.message).trim(); }"
		+ "  if (Array.isArray(res.issues) && res.issues.length) {"
		+ "    var first = res.issues[0];"
		+ "    if (typeof first === 'string' && first.trim()) { return first.trim(); }"
		+ "    if (first && typeof first === 'object') {"
		+ "      var m = first.message || first.reason || first.detail || first.summary;"
		+ "      if (m) { return String(m).trim(); }"
		+ "    }"
		+ "  }"
		+ "  return '';"
		+ "}"
		+ "function lastLogLine(logTail) {"
		+ "  if (!logTail) { return ''; }"
		+ "  var lines = Array.isArray(logTail) ? logTail : String(logTail).split(/\\r?\\n/);"
		+ "  for (var i = lines.length - 1; i >= 0; i--) {"
		+ "    var t = String(lines[i] || '').trim();"
		+ "    if (t) { return t; }"
		+ "  }"
		+ "  return '';"
		+ "}"
		+ "function recordProfileMods(profiles) {"
		+ "  if (!profiles) { return; }"
		+ "  var list = [];"
		+ "  if (Array.isArray(profiles)) { list = profiles; }"
		+ "  else if (typeof profiles === 'object') {"
		+ "    var keys = Object.keys(profiles);"
		+ "    for (var ki = 0; ki < keys.length; ki++) {"
		+ "      var entry = profiles[keys[ki]];"
		+ "      if (entry && typeof entry === 'object') {"
		+ "        var copy = { id: entry.id || entry.name || keys[ki] };"
		+ "        var eKeys = Object.keys(entry);"
		+ "        for (var eki = 0; eki < eKeys.length; eki++) { copy[eKeys[eki]] = entry[eKeys[eki]]; }"
		+ "        list.push(copy);"
		+ "      }"
		+ "    }"
		+ "  }"
		+ "  if (!list.length) { return; }"
		+ "  var existing = Array.isArray(window.__eaglerModProfiles) ? window.__eaglerModProfiles.slice() : [];"
		+ "  for (var i = 0; i < list.length; i++) {"
		+ "    var item = list[i];"
		+ "    var pid = typeof item === 'string' ? item : (item && (item.id || item.name));"
		+ "    if (!pid) { continue; }"
		+ "    var modEntries = [];"
		+ "    var sources = [item && item.mods, item && item.files, item && item.source && item.source.mods, item && item.source && item.source.files];"
		+ "    for (var si = 0; si < sources.length; si++) {"
		+ "      var arr = sources[si];"
		+ "      if (!Array.isArray(arr)) { continue; }"
		+ "      for (var ai = 0; ai < arr.length; ai++) {"
		+ "        var m = arr[ai];"
		+ "        if (typeof m === 'string') { modEntries.push(m.toLowerCase()); }"
		+ "        else if (m && typeof m === 'object') {"
		+ "          if (m.filename) { modEntries.push(String(m.filename).toLowerCase()); }"
		+ "          if (m.file) { modEntries.push(String(m.file).toLowerCase()); }"
		+ "          if (m.id) { modEntries.push(String(m.id).toLowerCase()); }"
		+ "          if (m.modId) { modEntries.push(String(m.modId).toLowerCase()); }"
		+ "        }"
		+ "      }"
		+ "    }"
		+ "    state.profileMods[pid] = modEntries;"
		+ "    var found = false;"
		+ "    for (var ei = 0; ei < existing.length; ei++) {"
		+ "      var exId = typeof existing[ei] === 'string' ? existing[ei] : (existing[ei] && (existing[ei].id || existing[ei].name));"
		+ "      if (exId === pid) { found = true; break; }"
		+ "    }"
		+ "    if (!found) { existing.push(typeof item === 'object' ? item : { id: pid }); }"
		+ "  }"
		+ "  window.__eaglerModProfiles = existing;"
		+ "}"
		+ "function candidateBases() {"
		+ "  var configured = lsGetSafe('minecraft.modbuilder.url');"
		+ "  if (configured && configured.trim()) { return [trimSlash(configured.trim())]; }"
		+ "  if (window.__minecraftOffline) { return []; }"
		+ "  var proto = String(window.location && window.location.protocol || '');"
		+ "  if (proto !== 'http:' && proto !== 'https:') { return []; }"
		+ "  var host = String(window.location && window.location.hostname || '').toLowerCase();"
		+ "  if (host !== '127.0.0.1' && host !== 'localhost' && host !== '::1' && host !== '[::1]') { return []; }"
		+ "  return [''];"
		+ "}"
		+ "function probeCandidates(bases, idx) {"
		+ "  if (idx >= bases.length) {"
		+ "    state.connected = false; state.baseUrl = ''; state.probed = true; bump();"
		+ "    return Promise.resolve(null);"
		+ "  }"
		+ "  var base = bases[idx];"
		+ "  return fetch(base + '/api/mods/status', { method: 'GET', cache: 'no-store' }).then(function(resp) {"
		+ "    if (!resp.ok) { return probeCandidates(bases, idx + 1); }"
		+ "    return resp.json().then(function(data) {"
		+ "      if (!data || data.available === false) { return probeCandidates(bases, idx + 1); }"
		+ "      state.connected = true; state.baseUrl = base; state.probed = true;"
		+ "      if (data.profiles) { recordProfileMods(data.profiles); }"
		+ "      if (data.activeJob) {"
		+ "        if (typeof data.activeJob === 'object') { applyJobPayload(data.activeJob, false); }"
		+ "        else if (typeof data.activeJob === 'string') { startPolling(data.activeJob, true); }"
		+ "      } else if (data.busy) {"
		+ "        startPolling('latest', true);"
		+ "      }"
		+ "      bump();"
		+ "      return base;"
		+ "    }, function() { return probeCandidates(bases, idx + 1); });"
		+ "  }, function() { return probeCandidates(bases, idx + 1); });"
		+ "}"
		+ "function discoverBase(forceRetry) {"
		+ "  if (state.connected && !forceRetry) { return Promise.resolve(state.baseUrl); }"
		+ "  if (state.probed && !forceRetry) { return Promise.resolve(null); }"
		+ "  if (state.probePromise) { return state.probePromise; }"
		+ "  var bases = candidateBases();"
		+ "  if (!bases.length) {"
		+ "    state.connected = false; state.baseUrl = ''; state.probed = true;"
		+ "    return Promise.resolve(null);"
		+ "  }"
		+ "  var p = probeCandidates(bases, 0).then(function(res) { state.probePromise = null; return res; });"
		+ "  state.probePromise = p;"
		+ "  return p;"
		+ "}"
		+ "function stopPolling() {"
		+ "  if (state.pollTimer) { clearTimeout(state.pollTimer); state.pollTimer = null; }"
		+ "  state.pollFailures = 0;"
		+ "}"
		+ "function showReadyState(title, detail, allowAutoCountdown, reloadLabelOverride) {"
		+ "  cancelAutoReload();"
		+ "  var inWorld = !!fnIsInWorld();"
		+ "  var btnLabel = reloadLabelOverride || (inWorld ? 'Save & Reload' : 'Reload Now');"
		+ "  var doReload = function() { cancelAutoReload(); fnReloadNow(); };"
		+ "  if (allowAutoCountdown && !inWorld && fnIsSafeAutoReload()) {"
		+ "    var countdownDetail = detail + ' (reloading in 1.5s...)';"
		+ "    renderMcToast('ready', title, countdownDetail, true, 100, ["
		+ "      { label: btnLabel, onClick: doReload },"
		+ "      { label: 'Cancel', onClick: function() { cancelAutoReload(); renderMcToast('ready', title, detail, true, 100, [{ label: btnLabel, onClick: doReload }], true, 0); } }"
		+ "    ], true, 0);"
		+ "    state.autoReloadTimer = setTimeout(function() {"
		+ "      state.autoReloadTimer = null;"
		+ "      if (fnIsSafeAutoReload()) { fnFlushSaves(); fnReloadNow(); }"
		+ "      else { renderMcToast('ready', title, detail, true, 100, [{ label: fnIsInWorld() ? 'Save & Reload' : btnLabel, onClick: doReload }], true, 0); }"
		+ "    }, 1500);"
		+ "    return;"
		+ "  }"
		+ "  renderMcToast('ready', title, detail, true, 100, [{ label: btnLabel, onClick: doReload }], true, 0);"
		+ "}"
		+ "function markBuildingFiles(newState, errMsg, jobMods) {"
		+ "  var keys = Object.keys(state.fileStates);"
		+ "  for (var i = 0; i < keys.length; i++) {"
		+ "    if (state.fileStates[keys[i]] === 'building') {"
		+ "      state.fileStates[keys[i]] = newState;"
		+ "      if (errMsg) { state.fileErrors[keys[i]] = errMsg; } else { delete state.fileErrors[keys[i]]; }"
		+ "    }"
		+ "  }"
		+ "  if (Array.isArray(jobMods)) {"
		+ "    for (var j = 0; j < jobMods.length; j++) {"
		+ "      var m = jobMods[j];"
		+ "      var fn = typeof m === 'string' ? m : (m && (m.filename || m.file));"
		+ "      if (fn) {"
		+ "        state.fileStates[fn] = newState;"
		+ "        if (errMsg) { state.fileErrors[fn] = errMsg; } else { delete state.fileErrors[fn]; }"
		+ "      }"
		+ "    }"
		+ "  }"
		+ "}"
		+ "function applyJobPayload(job, fromPoll) {"
		+ "  if (!job || typeof job !== 'object') { return; }"
		+ "  var jState = String(job.state || '').toLowerCase();"
		+ "  if (job.id) { state.jobId = String(job.id); }"
		+ "  if (job.profile) { state.activeProfile = String(job.profile); }"
		+ "  var pct = normalizePct(job.progress, state.progress);"
		+ "  var elapsed = typeof job.elapsedSec === 'number' && !isNaN(job.elapsedSec) ? Math.max(0, Math.round(job.elapsedSec)) : state.elapsedSec;"
		+ "  state.progress = pct; state.elapsedSec = elapsed; state.buildState = jState;"
		+ "  if (jState === 'ready') {"
		+ "    stopPolling();"
		+ "    var prof = state.activeProfile || 'dropped';"
		+ "    lsSetSafe('minecraft.modprofile.selected', prof);"
		+ "    state.building = false; state.readyForReload = true; state.progress = 100; state.lastError = '';"
		+ "    markBuildingFiles('ready', '', job.mods);"
		+ "    state.statusText = 'Mods ready! Click Reload Now to activate';"
		+ "    bump();"
		+ "    if (fromPoll || fnSelectedProfile() !== fnBootedProfile()) {"
		+ "      showReadyState('Mods ready!', fnIsInWorld() ? 'Baked engine ready. Save & Reload when ready.' : 'Baked engine ready. Click Reload Now to activate.', false, null);"
		+ "    }"
		+ "    return;"
		+ "  }"
		+ "  if (jState === 'failed') {"
		+ "    stopPolling();"
		+ "    var errMsg = (job.error && String(job.error).trim()) || lastLogLine(job.logTail) || 'Fabric WASM build failed';"
		+ "    state.building = false; state.readyForReload = false; state.lastError = errMsg;"
		+ "    markBuildingFiles('failed', errMsg, job.mods);"
		+ "    state.statusText = 'Build failed: ' + errMsg;"
		+ "    bump();"
		+ "    renderMcToast('error', 'Mod Build Failed', shortText(errMsg, 160), false, 0, ["
		+ "      { label: 'Retry', onClick: function() { triggerBuild(state.activeProfile || 'dropped'); } }"
		+ "    ], true, 0);"
		+ "    return;"
		+ "  }"
		+ "  if (jState === 'debouncing' || jState === 'scanning' || jState === 'baking' || jState === 'linking' || jState === 'splitting' || jState === 'queued' || jState === 'building') {"
		+ "    var stageText = stageTitle(jState, job.stage);"
		+ "    state.building = true; state.readyForReload = false; state.stage = stageText;"
		+ "    var elapsedSuffix = elapsed > 0 ? (' (' + elapsed + 's)') : '';"
		+ "    state.statusText = 'Building mods (' + pct + '%): ' + stageText + elapsedSuffix;"
		+ "    markBuildingFiles('building', '', job.mods);"
		+ "    bump();"
		+ "    if (state.lastToastStage !== jState) {"
		+ "      state.lastToastStage = jState;"
		+ "      fnToast('Building Fabric Mods', shortText(stageText + ' (' + pct + '%)', 90));"
		+ "    }"
		+ "    if (!fromPoll) { startPolling(state.jobId || 'latest', false); }"
		+ "  }"
		+ "}"
		+ "function pollOnce() {"
		+ "  state.pollTimer = null;"
		+ "  if (!state.connected) { stopPolling(); return; }"
		+ "  var path = state.jobId ? ('/api/mods/jobs/' + encodeURIComponent(state.jobId)) : '/api/mods/jobs/latest';"
		+ "  fetch(state.baseUrl + path, { method: 'GET', cache: 'no-store' }).then(function(resp) {"
		+ "    if (!resp.ok) { throw new Error('HTTP ' + resp.status); }"
		+ "    return resp.json();"
		+ "  }).then(function(job) {"
		+ "    state.pollFailures = 0;"
		+ "    applyJobPayload(job, true);"
		+ "    if (state.building) { state.pollTimer = setTimeout(pollOnce, 2000); }"
		+ "  }, function() {"
		+ "    state.pollFailures++;"
		+ "    if (state.pollFailures >= 3) {"
		+ "      stopPolling();"
		+ "      state.connected = false; state.building = false; state.buildState = 'offline';"
		+ "      state.statusText = 'Lost connection to local mod builder';"
		+ "      bump();"
		+ "      renderMcToast('offline', 'Builder Offline', 'Lost connection to serve_minecraft_web.py.', false, 0, [], true, 7000);"
		+ "    } else {"
		+ "      state.pollTimer = setTimeout(pollOnce, 2000);"
		+ "    }"
		+ "  });"
		+ "}"
		+ "function startPolling(jobId, immediate) {"
		+ "  stopPolling();"
		+ "  state.jobId = (jobId && jobId !== 'latest') ? String(jobId) : '';"
		+ "  state.pollTimer = setTimeout(pollOnce, immediate ? 50 : 2000);"
		+ "}"
		+ "function handleOfflineImport(filename) {"
		+ "  state.connected = false; state.building = false; state.buildState = 'offline';"
		+ "  if (filename) { state.fileStates[filename] = 'offline'; }"
		+ "  state.statusText = 'Stored locally (run serve_minecraft_web.py to auto-build Fabric JARs)';"
		+ "  bump();"
		+ "  renderMcToast('offline', 'Fabric Mod Stored Locally', 'Run serve_minecraft_web.py to auto-build Fabric JARs. Assets/data active now.', false, 0, [], true, 8000);"
		+ "}"
		+ "function importFabricJar(filename, displayTitle, int8Data) {"
		+ "  cancelAutoReload();"
		+ "  var payload = new Uint8Array(int8Data.buffer.slice(int8Data.byteOffset, int8Data.byteOffset + int8Data.byteLength));"
		+ "  state.fileStates[filename] = 'building';"
		+ "  delete state.fileErrors[filename];"
		+ "  state.building = true; state.readyForReload = false; state.buildState = 'uploading'; state.lastToastStage = '';"
		+ "  state.progress = 5; state.elapsedSec = 0;"
		+ "  state.statusText = 'Preparing ' + displayTitle + '...';"
		+ "  bump();"
		+ "  renderMcToast('building', 'Installing Fabric Mod', displayTitle + ' - preparing engine...', true, 5, [], false, 0);"
		+ "  discoverBase(!state.connected).then(function(base) {"
		+ "    if (base === null) { handleOfflineImport(filename); return; }"
		+ "    var url = base + '/api/mods/import?filename=' + encodeURIComponent(filename) + '&profile=dropped&autobuild=1&side=client';"
		+ "    return fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/octet-stream' }, body: payload }).then(function(resp) {"
		+ "      return resp.json().then(function(res) { return { ok: resp.ok, status: resp.status, data: res }; }, function() { return { ok: resp.ok, status: resp.status, data: null }; });"
		+ "    }).then(function(out) {"
		+ "      var res = out.data;"
		+ "      if (!res) { throw new Error('HTTP ' + out.status); }"
		+ "      var st = String(res.state || (res.ok ? 'queued' : 'failed')).toLowerCase();"
		+ "      var prof = String(res.profile || 'dropped');"
		+ "      var reason = extractReason(res);"
		+ "      state.activeProfile = prof; state.buildState = st;"
		+ "      if (st === 'ready') {"
		+ "        stopPolling();"
		+ "        lsSetSafe('minecraft.modprofile.selected', prof);"
		+ "        state.building = false; state.readyForReload = true; state.progress = 100; state.lastError = '';"
		+ "        state.fileStates[filename] = 'ready'; delete state.fileErrors[filename];"
		+ "        var readyDetail = res.cached ? (displayTitle + ' (cached build ready)') : (displayTitle + ' is ready to load');"
		+ "        state.statusText = 'Mod ready! ' + readyDetail;"
		+ "        bump();"
		+ "        showReadyState('Mod ready!', readyDetail, false, null);"
		+ "      } else if (st === 'queued' || st === 'building' || st === 'debouncing' || st === 'scanning' || st === 'baking' || st === 'linking' || st === 'splitting') {"
		+ "        state.building = true; state.readyForReload = false; state.fileStates[filename] = 'building';"
		+ "        var extra = (Array.isArray(res.fetchedDeps) && res.fetchedDeps.length) ? (' (+ ' + res.fetchedDeps.join(', ') + ')') : '';"
		+ "        var bMsg = (reason || ('Building ' + displayTitle + '...')) + extra;"
		+ "        state.statusText = bMsg; state.progress = Math.max(state.progress, 10);"
		+ "        bump();"
		+ "        renderMcToast('building', 'Building Fabric Mods', bMsg, true, state.progress, [], false, 0);"
		+ "        startPolling(res.jobId || 'latest', false);"
		+ "      } else if (st === 'blocked' || st === 'conflict') {"
		+ "        stopPolling();"
		+ "        var blockReason = reason || (st === 'conflict' ? 'Mixin conflict with browser runtime' : 'Mod is incompatible with browser runtime');"
		+ "        state.building = false; state.readyForReload = false; state.lastError = blockReason;"
		+ "        state.fileStates[filename] = st; state.fileErrors[filename] = blockReason;"
		+ "        state.statusText = blockReason;"
		+ "        bump();"
		+ "        var errTitle = st === 'conflict' ? 'Mixin Conflict' : 'Mod Incompatible';"
		+ "        renderMcToast('error', errTitle, shortText(blockReason, 180), false, 0, [], true, 0);"
		+ "      } else if (st === 'runtime_only') {"
		+ "        state.building = false; delete state.fileStates[filename];"
		+ "        state.statusText = reason || (displayTitle + ' runs directly in browser');"
		+ "        bump();"
		+ "        if (!state.readyForReload) { hideToastEl(); }"
		+ "      } else {"
		+ "        stopPolling();"
		+ "        var failMsg = reason || ('Import failed (HTTP ' + out.status + ')');"
		+ "        state.building = false; state.buildState = 'failed'; state.lastError = failMsg;"
		+ "        state.fileStates[filename] = 'failed'; state.fileErrors[filename] = failMsg;"
		+ "        state.statusText = 'Build error: ' + failMsg;"
		+ "        bump();"
		+ "        renderMcToast('error', 'Mod Build Failed', shortText(failMsg, 160), false, 0, ["
		+ "          { label: 'Retry', onClick: function() { triggerBuild(prof); } }"
		+ "        ], true, 0);"
		+ "      }"
		+ "    });"
		+ "  }).catch(function() { handleOfflineImport(filename); });"
		+ "}"
		+ "function removeFabricJar(filename) {"
		+ "  cancelAutoReload();"
		+ "  delete state.fileStates[filename]; delete state.fileErrors[filename];"
		+ "  bump();"
		+ "  discoverBase(false).then(function(base) {"
		+ "    if (base === null) { return; }"
		+ "    return fetch(base + '/api/mods/remove', {"
		+ "      method: 'POST',"
		+ "      headers: { 'Content-Type': 'application/json' },"
		+ "      body: JSON.stringify({ profile: 'dropped', filename: filename, autobuild: true })"
		+ "    }).then(function(resp) { return resp.json(); }).then(function(res) {"
		+ "      if (!res) { return; }"
		+ "      var st = String(res.state || '').toLowerCase();"
		+ "      if (st === 'vanilla' || res.remainingCodeMods === 0) {"
		+ "        stopPolling();"
		+ "        lsSetSafe('minecraft.modprofile.selected', '');"
		+ "        state.building = false; state.buildState = 'vanilla';"
		+ "        if (fnBootedProfile()) {"
		+ "          state.readyForReload = true;"
		+ "          state.statusText = 'All Fabric mods removed - reload to return to Vanilla';"
		+ "          bump();"
		+ "          showReadyState('Switched to Vanilla', 'All Fabric mods removed. Reload to boot Vanilla.', false, fnIsInWorld() ? 'Save & Reload' : 'Reload to Vanilla');"
		+ "        } else {"
		+ "          state.readyForReload = false; state.buildState = 'idle'; state.statusText = '';"
		+ "          bump(); hideToastEl();"
		+ "        }"
		+ "      } else if (st === 'ready') {"
		+ "        stopPolling();"
		+ "        lsSetSafe('minecraft.modprofile.selected', String(res.profile || 'dropped'));"
		+ "        state.building = false; state.readyForReload = true; state.buildState = 'ready';"
		+ "        state.statusText = extractReason(res) || 'Updated mod engine ready! Click Reload Now';"
		+ "        bump();"
		+ "        showReadyState('Mods updated!', state.statusText, false, null);"
		+ "      } else if (st === 'queued' || st === 'building') {"
		+ "        state.building = true; state.readyForReload = false; state.buildState = st; state.progress = 10;"
		+ "        state.statusText = extractReason(res) || 'Rebuilding remaining Fabric mods...';"
		+ "        bump();"
		+ "        renderMcToast('building', 'Rebuilding Fabric Mods', state.statusText, true, 10, [], false, 0);"
		+ "        startPolling(res.jobId || 'latest', false);"
		+ "      }"
		+ "    });"
		+ "  }).catch(function() {});"
		+ "}"
		+ "function removeFabricJarsBatch(files) {"
		+ "  if (!Array.isArray(files) || !files.length) { return; }"
		+ "  if (files.length === 1) { removeFabricJar(files[0]); return; }"
		+ "  cancelAutoReload();"
		+ "  for (var ri = 0; ri < files.length; ri++) {"
		+ "    delete state.fileStates[files[ri]]; delete state.fileErrors[files[ri]];"
		+ "  }"
		+ "  bump();"
		+ "  discoverBase(false).then(function(base) {"
		+ "    if (base === null) { return; }"
		+ "    var chain = Promise.resolve(null);"
		+ "    var enqueueRemove = function(fname, isLast) {"
		+ "      chain = chain.then(function() {"
		+ "        return fetch(base + '/api/mods/remove', {"
		+ "          method: 'POST',"
		+ "          headers: { 'Content-Type': 'application/json' },"
		+ "          body: JSON.stringify({ profile: 'dropped', filename: fname, autobuild: isLast })"
		+ "        }).then(function(resp) { return resp.json(); });"
		+ "      });"
		+ "    };"
		+ "    for (var i = 0; i < files.length; i++) {"
		+ "      enqueueRemove(files[i], i === files.length - 1);"
		+ "    }"
		+ "    return chain.then(function(res) {"
		+ "      if (!res) { return; }"
		+ "      var st = String(res.state || '').toLowerCase();"
		+ "      if (st === 'vanilla' || res.remainingCodeMods === 0) {"
		+ "        stopPolling();"
		+ "        lsSetSafe('minecraft.modprofile.selected', '');"
		+ "        state.building = false; state.buildState = 'vanilla';"
		+ "        if (fnBootedProfile()) {"
		+ "          state.readyForReload = true;"
		+ "          state.statusText = 'All Fabric mods removed - reload to return to Vanilla';"
		+ "          bump();"
		+ "          showReadyState('Switched to Vanilla', 'All Fabric mods removed. Reload to boot Vanilla.', false, fnIsInWorld() ? 'Save & Reload' : 'Reload to Vanilla');"
		+ "        } else {"
		+ "          state.readyForReload = false; state.buildState = 'idle'; state.statusText = '';"
		+ "          bump(); hideToastEl();"
		+ "        }"
		+ "      } else if (st === 'ready') {"
		+ "        stopPolling();"
		+ "        lsSetSafe('minecraft.modprofile.selected', String(res.profile || 'dropped'));"
		+ "        state.building = false; state.readyForReload = true; state.buildState = 'ready';"
		+ "        state.statusText = extractReason(res) || 'Updated mod engine ready! Click Reload Now';"
		+ "        bump();"
		+ "        showReadyState('Mods updated!', state.statusText, false, null);"
		+ "      } else if (st === 'queued' || st === 'building') {"
		+ "        state.building = true; state.readyForReload = false; state.buildState = st; state.progress = 10;"
		+ "        state.statusText = extractReason(res) || 'Rebuilding remaining Fabric mods...';"
		+ "        bump();"
		+ "        renderMcToast('building', 'Rebuilding Fabric Mods', state.statusText, true, 10, [], false, 0);"
		+ "        startPolling(res.jobId || 'latest', false);"
		+ "      }"
		+ "    });"
		+ "  }).catch(function() {});"
		+ "}"
		+ "function triggerBuild(profile) {"
		+ "  cancelAutoReload();"
		+ "  var prof = profile || 'dropped';"
		+ "  state.building = true; state.readyForReload = false; state.buildState = 'queued'; state.lastToastStage = ''; state.progress = 5;"
		+ "  state.statusText = 'Starting Fabric build (' + prof + ')...';"
		+ "  bump();"
		+ "  renderMcToast('building', 'Building Fabric Mods', state.statusText, true, 5, [], false, 0);"
		+ "  discoverBase(true).then(function(base) {"
		+ "    if (base === null) { handleOfflineImport(''); return; }"
		+ "    return fetch(base + '/api/mods/build', {"
		+ "      method: 'POST',"
		+ "      headers: { 'Content-Type': 'application/json' },"
		+ "      body: JSON.stringify({ profile: prof, side: 'client' })"
		+ "    }).then(function(resp) { return resp.json(); }).then(function(res) {"
		+ "      if (!res) { throw new Error('Empty response'); }"
		+ "      var st = String(res.state || (res.ok ? 'queued' : 'failed')).toLowerCase();"
		+ "      var reason = extractReason(res);"
		+ "      state.activeProfile = String(res.profile || prof); state.buildState = st;"
		+ "      if (st === 'ready') {"
		+ "        stopPolling();"
		+ "        lsSetSafe('minecraft.modprofile.selected', state.activeProfile);"
		+ "        state.building = false; state.readyForReload = true; state.progress = 100;"
		+ "        state.statusText = reason || 'Mods ready! Click Reload Now';"
		+ "        bump();"
		+ "        showReadyState('Mods ready!', state.statusText, false, null);"
		+ "      } else if (st === 'queued' || st === 'building') {"
		+ "        state.building = true; state.statusText = reason || 'Building Fabric mods...';"
		+ "        bump();"
		+ "        startPolling(res.jobId || 'latest', false);"
		+ "      } else {"
		+ "        stopPolling();"
		+ "        var msg = reason || 'Build failed';"
		+ "        state.building = false; state.lastError = msg; state.statusText = msg;"
		+ "        bump();"
		+ "        renderMcToast('error', 'Mod Build Failed', shortText(msg, 160), false, 0, [{ label: 'Retry', onClick: function() { triggerBuild(prof); } }], true, 0);"
		+ "      }"
		+ "    });"
		+ "  }).catch(function() { handleOfflineImport(''); });"
		+ "}"
		+ "function isModInProfile(profileName, filename, modId) {"
		+ "  if (!profileName) { return false; }"
		+ "  var fLow = String(filename || '').toLowerCase();"
		+ "  var idLow = String(modId || '').toLowerCase();"
		+ "  var arr = state.profileMods[profileName];"
		+ "  if (Array.isArray(arr)) {"
		+ "    for (var i = 0; i < arr.length; i++) {"
		+ "      if ((fLow && arr[i] === fLow) || (idLow && arr[i] === idLow)) { return true; }"
		+ "    }"
		+ "  }"
		+ "  var wArr = window.__eaglerModProfiles;"
		+ "  if (Array.isArray(wArr)) {"
		+ "    for (var wi = 0; wi < wArr.length; wi++) {"
		+ "      var pe = wArr[wi];"
		+ "      var pid = typeof pe === 'string' ? pe : (pe && (pe.id || pe.name));"
		+ "      if (pid !== profileName || !pe || typeof pe !== 'object') { continue; }"
		+ "      var modsArr = pe.mods || pe.files;"
		+ "      if (Array.isArray(modsArr)) {"
		+ "        for (var mi = 0; mi < modsArr.length; mi++) {"
		+ "          var entry = modsArr[mi];"
		+ "          if (typeof entry === 'string') {"
		+ "            var elow = entry.toLowerCase();"
		+ "            if ((fLow && elow === fLow) || (idLow && elow === idLow)) { return true; }"
		+ "          } else if (entry && typeof entry === 'object') {"
		+ "            var ef = String(entry.filename || entry.file || '').toLowerCase();"
		+ "            var eid = String(entry.id || entry.modId || '').toLowerCase();"
		+ "            if ((fLow && ef === fLow) || (idLow && eid === idLow)) { return true; }"
		+ "          }"
		+ "        }"
		+ "      }"
		+ "    }"
		+ "  }"
		+ "  return false;"
		+ "}"
		+ "window.__eaglerModBuilder = {"
		+ "  state: state,"
		+ "  probe: function(force) { setTimeout(function() { discoverBase(!!force); }, 0); },"
		+ "  importJar: importFabricJar,"
		+ "  removeJar: removeFabricJar,"
		+ "  removeJarsBatch: removeFabricJarsBatch,"
		+ "  triggerBuild: triggerBuild,"
		+ "  isModInProfile: isModInProfile,"
		+ "  setSavingState: function() {"
		+ "    cancelAutoReload();"
		+ "    state.statusText = 'Saving world before reloading...';"
		+ "    bump();"
		+ "    renderMcToast('building', 'Saving World...', 'Flushing saves to browser storage before reload.', true, 100, [], false, 0);"
		+ "  },"
		+ "  getStatusSnapshot: function() {"
		+ "    var sel = fnSelectedProfile(); var booted = fnBootedProfile();"
		+ "    return {"
		+ "      connected: !!state.connected, baseUrl: state.baseUrl || '', building: !!state.building,"
		+ "      readyForReload: !!(state.readyForReload || sel !== booted), state: state.buildState,"
		+ "      status: state.statusText, profile: state.activeProfile, bootedProfile: booted || 'vanilla',"
		+ "      selectedProfile: sel || 'vanilla', needsReload: sel !== booted, jobId: state.jobId,"
		+ "      stage: state.stage, progress: state.progress, elapsedSec: state.elapsedSec, error: state.lastError"
		+ "    };"
		+ "  }"
		+ "};")
	private static native void installBuilderBridge(
			TwoStringAction fnToast,
			BooleanSupplierJs fnIsSafeAutoReload,
			BooleanSupplierJs fnIsInWorld,
			VoidAction fnReloadNow,
			VoidAction fnFlushSaves,
			StringSupplier fnBootedProfile,
			StringSupplier fnSelectedProfile);

	@JSBody(script = "var b = window.__eaglerModBuilder; if (b) { b.probe(); }")
	private static native void jsProbeBuilderStatus();

	@JSBody(params = {"filename", "displayTitle", "data"},
		script = "var b = window.__eaglerModBuilder; if (b) { b.importJar(filename, displayTitle, data); }")
	private static native void jsImportFabricJar(String filename, String displayTitle, Int8Array data);

	@JSBody(params = {"filename"},
		script = "var b = window.__eaglerModBuilder; if (b) { b.removeJar(filename); }")
	private static native void jsRemoveFabricJar(String filename);

	@JSBody(params = {"filesJson"},
		script = ""
		+ "var b = window.__eaglerModBuilder;"
		+ "if (!b) { return; }"
		+ "var arr = []; try { arr = JSON.parse(filesJson || '[]'); } catch (e) {}"
		+ "if (typeof b.removeJarsBatch === 'function') { b.removeJarsBatch(arr); }"
		+ "else { for (var i = 0; i < arr.length; i++) { b.removeJar(arr[i]); } }")
	private static native void jsRemoveFabricJarsBatch(String filesJson);

	@JSBody(params = {"profile"},
		script = "var b = window.__eaglerModBuilder; if (b) { b.triggerBuild(profile); }")
	private static native void jsTriggerBuild(String profile);

	@JSBody(script = "var b = window.__eaglerModBuilder; return b ? (b.state.rev | 0) : 0;")
	private static native int jsBuilderRev();

	@JSBody(script = "var b = window.__eaglerModBuilder; return b ? (b.state.statusText || '') : '';")
	private static native String jsGetBuildStatus();

	@JSBody(script = "var b = window.__eaglerModBuilder; return !!(b && b.state.building);")
	private static native boolean jsIsBuilding();

	@JSBody(script = "var b = window.__eaglerModBuilder; return !!(b && b.state.readyForReload);")
	private static native boolean jsIsBuildReadyForReload();

	@JSBody(script = "var b = window.__eaglerModBuilder; return !!(b && b.state.connected);")
	private static native boolean jsIsBuilderConnected();

	@JSBody(params = {"filename"},
		script = "var b = window.__eaglerModBuilder; return (b && b.state.fileStates[filename]) ? String(b.state.fileStates[filename]) : '';")
	private static native String jsGetModBuildState(String filename);

	@JSBody(params = {"filename"},
		script = "var b = window.__eaglerModBuilder; return (b && b.state.fileErrors[filename]) ? String(b.state.fileErrors[filename]) : '';")
	private static native String jsGetModBuildError(String filename);

	@JSBody(params = {"profileName", "filename", "modId"},
		script = "var b = window.__eaglerModBuilder; return !!(b && b.isModInProfile(profileName, filename, modId));")
	private static native boolean jsIsModInProfile(String profileName, String filename, String modId);

	@JSBody(script = "var b = window.__eaglerModBuilder; if (b) { b.setSavingState(); }")
	private static native void jsSetSavingReloadState();

	@JSBody(params = {"message", "retry", "backup"}, script = """
		var box = document.createElement('div');
		box.setAttribute('role', 'alert');
		box.style.cssText = 'position:fixed;inset:0;z-index:2147483647;background:#151515ed;color:white;padding:15vh 15vw;font:18px/1.5 sans-serif';
		box.textContent = message;
		var button = document.createElement('button');
		button.textContent = 'Retry save and reload';
		button.style.cssText = 'display:block;margin-top:1em;padding:0.6em 1em;font:inherit';
		button.onclick = function() { box.parentNode.removeChild(box); retry(); };
		box.appendChild(button);
		if (backup) {
			var copy = document.createElement('button');
			copy.textContent = 'Download available world data (may be incomplete)';
			copy.style.cssText = button.style.cssText;
			copy.onclick = function() { backup(); };
			box.appendChild(copy);
		}
		var host = document.fullscreenElement;
		if (host && host.tagName === 'CANVAS') {
			if (document.exitFullscreen) { document.exitFullscreen(); }
			host = null;
		}
		(host || document.body || document.documentElement).appendChild(box);
		if (document.exitPointerLock) { document.exitPointerLock(); }
		button.focus();
		""")
	private static native void jsReloadError(String message, VoidAction retry, VoidAction backup);

	// Invoked synchronously from the successful final flush, with no intervening timer.
	@JSBody(params = {"url"}, script = """
		if (url) {
			if (window.MinecraftWeb && window.MinecraftWeb.allowUnload) { window.MinecraftWeb.allowUnload(); }
			else { window.__minecraftUnloadArmed = false; }
			window.location.replace(url);
		} else {
			if (window.MinecraftWeb && window.MinecraftWeb.allowUnload) { window.MinecraftWeb.allowUnload(); }
			else { window.__minecraftUnloadArmed = false; }
			window.location.reload();
		}
		""")
	private static native void jsReloadPage(String url);
}
