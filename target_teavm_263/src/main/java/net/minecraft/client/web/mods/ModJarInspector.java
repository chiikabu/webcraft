package net.minecraft.client.web.mods;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Pure-Java inspector and pack extractor for browser mods ({@code .js}, {@code .mcmod.zip},
 * {@code .jar}).
 *
 * <p>Deliberately carries ZERO TeaVM, Minecraft, or third-party imports so it can be compiled and
 * unit-tested directly on JDK 25 ({@code scripts/ModJarInspectorSelfCheck.java}) as well as linked
 * into the TeaVM browser build.
 */
public final class ModJarInspector {
	private static final int MAX_NESTED_JARS = 128;
	private static final int MAX_HEADER_SCAN_BYTES = 4096;
	/** Format revision stamped into extracted mod datapack {@code pack.mcmeta} for cache auto-healing. */
	public static final int DATA_PACK_REVISION = 19;
	/** Format revision stamped into extracted mod resource-pack {@code pack.mcmeta} for cache auto-healing. */
	public static final int ASSET_PACK_REVISION = 19;

	private static boolean isNestedJarPath(final String pathLower) {
		return pathLower != null
			&& (pathLower.startsWith("meta-inf/jars/") || pathLower.startsWith("meta-inf/jarjar/"))
			&& pathLower.endsWith(".jar");
	}

	private static final int MAX_INFERRED_BLOCK_STATES = 2048;

	// Exact MC 26.3 vanilla ID_MAPPER allowlists (prevents both custom-namespace AND unqualified custom IDs).
	private static final Set<String> VANILLA_ITEM_MODEL_TYPES = Set.of(
		"empty", "model", "range_dispatch", "special", "composite",
		"bundle/selected_item", "select", "condition"
	);
	private static final Set<String> VANILLA_ITEM_TINT_TYPES = Set.of(
		"custom_model_data", "constant", "dye", "grass", "firework", "potion", "team"
	);
	private static final Set<String> VANILLA_SPECIAL_MODEL_TYPES = Set.of(
		"bell", "banner", "book", "conduit", "chest", "copper_golem_statue",
		"head", "player_head", "shulker_box", "shield", "trident", "decorated_pot", "end_cube"
	);
	private static final Set<String> VANILLA_CONDITIONAL_ITEM_PROPS = Set.of(
		"custom_model_data", "using_item", "broken", "damaged", "fishing_rod/cast",
		"has_component", "bundle/has_selected_item", "selected", "carried",
		"extended_view", "keybind_down", "view_entity", "component"
	);
	private static final Set<String> VANILLA_RANGE_ITEM_PROPS = Set.of(
		"custom_model_data", "bundle/fullness", "damage", "cooldown", "time",
		"compass", "crossbow/pull", "use_cycle", "use_duration", "count"
	);
	private static final Set<String> VANILLA_SELECT_ITEM_PROPS = Set.of(
		"custom_model_data", "main_hand", "charge_type", "trim_material", "block_state",
		"display_context", "local_time", "context_entity_type", "context_dimension", "component"
	);
	private static final Set<String> VANILLA_SPRITE_SOURCE_TYPES = Set.of(
		"single", "directory", "filter", "unstitch", "paletted_permutations"
	);
	private static final Set<String> VANILLA_SKULL_TYPES = Set.of(
		"skeleton", "wither_skeleton", "player", "zombie", "creeper", "piglin", "dragon"
	);
	private static final Set<String> VANILLA_CHUNK_GENERATOR_TYPES = Set.of(
		"noise", "flat", "debug"
	);
	private static final Set<String> VANILLA_BIOME_SOURCE_TYPES = Set.of(
		"fixed", "multi_noise", "checkerboard", "the_end"
	);
	private static final Set<String> ADVANCEMENT_CONDITION_FIELDS = Set.of(
		"player", "entity", "victim", "source_entity", "direct_entity",
		"parent", "partner", "child", "villager", "zombie",
		"bystander", "lightning", "projectile", "source", "target"
	);

	private ModJarInspector() {
	}

	/** High-level classification of an uploaded or stored mod artifact. */
	public enum ModKind {
		JS_SCRIPT("[JS]", 0xFF55FF55, true),
		JS_BUNDLE("[JS]", 0xFF55FF55, true),
		DATA_ASSET_MOD("[Data/Assets]", 0xFF55FFFF, true),
		FABRIC_NEEDS_BAKE("[Fabric - Needs Bake]", 0xFFFFAA00, false),
		FORGE_JVM("[Forge/NeoForge]", 0xFFFFAA00, false),
		UNKNOWN_JAR("[JAR - Unsupported]", 0xFFA0A0A0, false),
		INVALID("[Invalid]", 0xFFFF5555, false);

		private final String badge;
		private final int badgeColor;
		private final boolean runnableInBrowser;

		ModKind(final String badge, final int badgeColor, final boolean runnableInBrowser) {
			this.badge = badge;
			this.badgeColor = badgeColor;
			this.runnableInBrowser = runnableInBrowser;
		}

		public String badge() {
			return this.badge;
		}

		public int badgeColor() {
			return this.badgeColor;
		}

		public boolean canRunInBrowser() {
			return this.runnableInBrowser;
		}

		public boolean isJavaScript() {
			return this == JS_SCRIPT || this == JS_BUNDLE;
		}

		public boolean isDataAssetMod() {
			return this == DATA_ASSET_MOD;
		}
	}

	/** Immutable inspection report produced by {@link #inspect(String, byte[])}. */
	public static final class ModInfo {
		public final String filename;
		public final ModKind kind;
		public final String id;
		public final String name;
		public final String version;
		public final String description;
		public final String author;
		public final String loader;
		public final String jsEntrypoint;
		public final int classCount;
		public final int assetFileCount;
		public final int dataFileCount;
		public final int nestedJarCount;
		public final boolean hasPackMcmeta;
		public final boolean hasMixins;
		public final List<String> entrypoints;
		public final String compatibilitySummary;
		public final List<String> depends;
		public final List<String> provides;
		public final List<String> embeddedIds;
		public final String environment;

		public ModInfo(
				final String filename,
				final ModKind kind,
				final String id,
				final String name,
				final String version,
				final String description,
				final String author,
				final String loader,
				final String jsEntrypoint,
				final int classCount,
				final int assetFileCount,
				final int dataFileCount,
				final int nestedJarCount,
				final boolean hasPackMcmeta,
				final boolean hasMixins,
				final List<String> entrypoints,
				final String compatibilitySummary) {
			this(filename, kind, id, name, version, description, author, loader, jsEntrypoint,
				classCount, assetFileCount, dataFileCount, nestedJarCount, hasPackMcmeta, hasMixins,
				entrypoints, compatibilitySummary, Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), "*");
		}

		public ModInfo(
				final String filename,
				final ModKind kind,
				final String id,
				final String name,
				final String version,
				final String description,
				final String author,
				final String loader,
				final String jsEntrypoint,
				final int classCount,
				final int assetFileCount,
				final int dataFileCount,
				final int nestedJarCount,
				final boolean hasPackMcmeta,
				final boolean hasMixins,
				final List<String> entrypoints,
				final String compatibilitySummary,
				final List<String> depends,
				final List<String> provides,
				final List<String> embeddedIds) {
			this(filename, kind, id, name, version, description, author, loader, jsEntrypoint,
				classCount, assetFileCount, dataFileCount, nestedJarCount, hasPackMcmeta, hasMixins,
				entrypoints, compatibilitySummary, depends, provides, embeddedIds, "*");
		}

		public ModInfo(
				final String filename,
				final ModKind kind,
				final String id,
				final String name,
				final String version,
				final String description,
				final String author,
				final String loader,
				final String jsEntrypoint,
				final int classCount,
				final int assetFileCount,
				final int dataFileCount,
				final int nestedJarCount,
				final boolean hasPackMcmeta,
				final boolean hasMixins,
				final List<String> entrypoints,
				final String compatibilitySummary,
				final List<String> depends,
				final List<String> provides,
				final List<String> embeddedIds,
				final String environment) {
			this.filename = filename == null ? "" : filename;
			this.kind = kind;
			this.id = id == null ? "" : id;
			this.name = name == null ? "" : name;
			this.version = version == null ? "" : version;
			this.description = description == null ? "" : description;
			this.author = author == null ? "" : author;
			this.loader = loader == null ? "unknown" : loader;
			this.jsEntrypoint = jsEntrypoint == null ? "" : jsEntrypoint;
			this.classCount = classCount;
			this.assetFileCount = assetFileCount;
			this.dataFileCount = dataFileCount;
			this.nestedJarCount = nestedJarCount;
			this.hasPackMcmeta = hasPackMcmeta;
			this.hasMixins = hasMixins;
			this.entrypoints = entrypoints == null
				? Collections.emptyList()
				: Collections.unmodifiableList(new ArrayList<>(entrypoints));
			this.compatibilitySummary = compatibilitySummary == null ? "" : compatibilitySummary;
			this.depends = depends == null || depends.isEmpty()
				? Collections.emptyList()
				: Collections.unmodifiableList(new ArrayList<>(depends));
			this.provides = provides == null || provides.isEmpty()
				? Collections.emptyList()
				: Collections.unmodifiableList(new ArrayList<>(provides));
			this.embeddedIds = embeddedIds == null || embeddedIds.isEmpty()
				? Collections.emptyList()
				: Collections.unmodifiableList(new ArrayList<>(embeddedIds));
			this.environment = normalizeEnvironment(environment);
		}

		/**
		 * Returns true when this mod is strictly client-side-only (declares {@code environment: "client"},
		 * only has client/modmenu entrypoints with no server/main entrypoints and no data pack files,
		 * is a pure resourcepack, or matches a well-known client-only mod ID).
		 */
		public boolean isClientSideOnly() {
			if ("client".equals(this.environment)) {
				return true;
			}
			if ("server".equals(this.environment)) {
				return false;
			}
			if ("resourcepack".equals(this.loader) && this.dataFileCount == 0) {
				return true;
			}
			if (isKnownClientOnlyModId(this.id)) {
				return true;
			}
			if (this.dataFileCount == 0 && !this.entrypoints.isEmpty()) {
				boolean hasClientEp = false;
				boolean hasMainOrServerEp = false;
				for (String ep : this.entrypoints) {
					if (ep == null) {
						continue;
					}
					String low = ep.toLowerCase(Locale.ROOT);
					if (low.startsWith("client:") || low.startsWith("modmenu:") || low.startsWith("client_init:")
							|| low.startsWith("yumi:client_init:")) {
						hasClientEp = true;
					} else if (isMainOrServerEntrypoint(ep)) {
						hasMainOrServerEp = true;
					}
				}
				if (hasClientEp && !hasMainOrServerEp) {
					return true;
				}
			}
			return false;
		}

		public boolean isServerOnly() {
			return "server".equals(this.environment);
		}

		public boolean isServerSideCapable() {
			return !this.isClientSideOnly();
		}

		/**
		 * Returns true when this mod is a pure support library / API (e.g. Fabric API, Cloth Config,
		 * Balm, Architectury) that provides shared hooks for other mods without adding standalone
		 * world content on its own.
		 */
		public boolean isSupportLibrary() {
			if (this.isServerOnly()) {
				return false;
			}
			return isKnownSupportLibraryId(this.id);
		}

		/**
		 * Returns true when this mod adds or alters server/world content on its own (neither
		 * strictly client-side-only nor a standalone support library).
		 */
		public boolean isWorldContentMod() {
			return !this.isClientSideOnly() && !this.isSupportLibrary();
		}

		public boolean canRunInBrowser() {
			return this.kind.canRunInBrowser();
		}

		public boolean isJavaScript() {
			return this.kind.isJavaScript();
		}

		public boolean hasAssets() {
			return this.assetFileCount > 0;
		}

		public boolean hasData() {
			return this.dataFileCount > 0;
		}

		public boolean canExtractPack() {
			return this.kind != ModKind.INVALID && (this.assetFileCount > 0 || this.dataFileCount > 0);
		}

		public String displayTitle() {
			if (this.version.isEmpty()) {
				return this.name;
			}
			return this.name + " " + this.version;
		}
	}

	/** Inspect a {@code .js}, {@code .mjs}, {@code .mcmod.zip}, {@code .zip}, or {@code .jar} mod. */
	public static ModInfo inspect(final String rawFilename, final byte[] bytes) {
		String filename = rawFilename == null ? "" : rawFilename.trim();
		String fallbackName = stripExtension(filename.isEmpty() ? "unnamed" : filename);
		String fallbackId = slugify(fallbackName);

		if (bytes == null || bytes.length == 0) {
			return invalid(filename, fallbackId, fallbackName, "Empty file.");
		}

		String lower = filename.toLowerCase(Locale.ROOT);
		if (lower.endsWith(".js") || lower.endsWith(".mjs")) {
			return inspectJsScript(filename, fallbackId, fallbackName, bytes);
		}

		if (!isZipMagic(bytes)) {
			// Allow extensionless plain text only if explicitly .js/.mjs; otherwise reject cleanly.
			return invalid(filename, fallbackId, fallbackName, "Not a valid .js script or .jar/.zip archive.");
		}

		Map<String, LazyZipEntry> rawEntries = indexZipSafe(bytes);
		if (rawEntries == null || rawEntries.isEmpty()) {
			return invalid(filename, fallbackId, fallbackName, "Unreadable or empty .jar/.zip archive.");
		}

		String rootPrefix = detectOptionalSingleRoot(rawEntries.keySet());
		Map<String, LazyZipEntry> entries = stripRootPrefixLazy(rawEntries, rootPrefix);

		// 1. Check for JS bundle (.mcmod.zip or zip with eagler.mod.json / mod.json + JS)
		ModInfo jsBundle = tryInspectJsBundle(filename, fallbackId, fallbackName, lower, bytes, entries, rootPrefix);
		if (jsBundle != null) {
			return jsBundle;
		}

		// 2. Inspect archive structure (classes, nested jars, assets, data, mixins, loader descriptors)
		int classCount = 0;
		int assetCount = 0;
		int dataCount = 0;
		int[] nestedJarCountRef = new int[]{0};
		NestedJarStats nestedStats = new NestedJarStats();
		byte[] packMcmetaBytes = null;
		boolean hasMixins = false;

		byte[] fabricJson = null;
		byte[] quiltJson = null;
		byte[] neoforgeToml = null;
		byte[] forgeToml = null;
		byte[] mcmodInfo = null;
		boolean hasFmlAnnotation = false;

		for (Map.Entry<String, LazyZipEntry> entry : entries.entrySet()) {
			String path = entry.getKey();
			String pathLower = path.toLowerCase(Locale.ROOT);

			if (path.equals("fabric.mod.json")) {
				fabricJson = readLazyEntry(bytes, entry.getValue());
			} else if (path.equals("quilt.mod.json")) {
				quiltJson = readLazyEntry(bytes, entry.getValue());
			} else if (path.equals("META-INF/neoforge.mods.toml")) {
				neoforgeToml = readLazyEntry(bytes, entry.getValue());
			} else if (path.equals("META-INF/mods.toml")) {
				forgeToml = readLazyEntry(bytes, entry.getValue());
			} else if (path.equals("mcmod.info")) {
				mcmodInfo = readLazyEntry(bytes, entry.getValue());
			} else if (path.equals("META-INF/fml_cache_annotation.json")) {
				hasFmlAnnotation = true;
			} else if (path.equals("pack.mcmeta")) {
				packMcmetaBytes = readLazyEntry(bytes, entry.getValue());
			}

			if (pathLower.endsWith(".class") && !isNonExecutableClass(pathLower)) {
				classCount++;
			} else if (path.startsWith("assets/") && path.length() > "assets/".length()) {
				assetCount++;
			} else if (path.startsWith("data/") && path.length() > "data/".length()) {
				dataCount++;
			} else if (isNestedJarPath(pathLower)) {
				nestedJarCountRef[0]++;
				if (nestedJarCountRef[0] <= MAX_NESTED_JARS) {
					byte[] nestedBytes = readLazyEntry(bytes, entry.getValue());
					if (nestedBytes != null) {
						inspectNestedJar(nestedBytes, nestedStats, nestedJarCountRef, 1, false);
					}
				}
			}

			if ((pathLower.endsWith(".mixins.json") || pathLower.contains("mixins.") && pathLower.endsWith(".json"))
					&& !path.startsWith("assets/") && !path.startsWith("data/")) {
				hasMixins = true;
			}
		}

		boolean hasPackMcmeta = packMcmetaBytes != null;
		int nestedJarCount = nestedJarCountRef[0];
		int totalClasses = classCount + nestedStats.classCount;
		int topLevelAssetCount = assetCount;
		assetCount += nestedStats.assetCount;
		int topLevelDataCount = dataCount;
		dataCount += nestedStats.dataCount;
		if (nestedStats.hasMixins) {
			hasMixins = true;
		}

		// 3. Parse loader metadata (prefer Fabric/Quilt, then NeoForge/Forge/mcmod.info, then pack.mcmeta)
		ParsedMeta meta = new ParsedMeta(fallbackId, fallbackName);
		boolean hasFabric = fabricJson != null;
		boolean hasQuilt = quiltJson != null;
		boolean hasNeoForge = neoforgeToml != null;
		boolean hasForge = forgeToml != null || mcmodInfo != null || hasFmlAnnotation;

		if (hasFabric) {
			parseFabricJson(fabricJson, meta);
			if (meta.hasMixins) {
				hasMixins = true;
			}
		} else if (hasQuilt) {
			parseQuiltJson(quiltJson, meta);
			if (meta.hasMixins) {
				hasMixins = true;
			}
		} else if (hasNeoForge) {
			parseModsToml(neoforgeToml, meta);
		} else if (forgeToml != null) {
			parseModsToml(forgeToml, meta);
		} else if (mcmodInfo != null) {
			parseMcmodInfo(mcmodInfo, meta);
		} else if (packMcmetaBytes != null) {
			parsePackMcmeta(packMcmetaBytes, meta);
		}

		// When top-level data/ is empty, check vanilla pack.mcmeta overlays and (if still empty)
		// a single primary builtin datapack under resourcepacks/<pack>/ (e.g. Tectonic) without
		// activating optional/alternative builtin packs alongside existing data/.
		if (topLevelDataCount == 0) {
			int extraData = packMcmetaBytes != null ? countOverlayDataEntries(entries, "", packMcmetaBytes) : 0;
			if (extraData == 0) {
				String primaryBp = selectPrimaryBuiltinDataPackPrefix(entries, bytes, meta.id);
				if (primaryBp != null) {
					extraData = countBuiltinDataPackEntries(entries, bytes, primaryBp);
				}
			}
			dataCount += extraData;
		}
		if (topLevelAssetCount == 0) {
			assetCount += countAdditionalAssets(entries, bytes, meta.id, packMcmetaBytes);
		}

		// Umbrella JiJ bundles (e.g. outer environment "*" with only a modmenu config entrypoint,
		// wrapping nested META-INF/jars/*.jar server/common modules) execute their nested main/server
		// entrypoints at runtime — propagate them so isClientSideOnly() and WorldModProfile keep them
		// on the server worker while keeping strictly client-only JiJ wrappers excluded.
		if ((hasFabric || hasQuilt) && !"client".equals(meta.environment) && !nestedStats.serverEntrypoints.isEmpty()) {
			for (String ep : nestedStats.serverEntrypoints) {
				if (!meta.entrypoints.contains(ep)) {
					meta.entrypoints.add(ep);
				}
			}
		}

		String loader;
		if (hasFabric) {
			loader = "fabric";
		} else if (hasQuilt) {
			loader = "quilt";
		} else if (hasNeoForge) {
			loader = "neoforge";
		} else if (hasForge) {
			loader = "forge";
		} else if (assetCount > 0 && dataCount == 0) {
			loader = "resourcepack";
		} else if (dataCount > 0 || hasPackMcmeta) {
			loader = "datapack";
		} else {
			loader = "unknown";
		}

		// 4. Classify: Pure Data/Asset mod vs Fabric/Quilt bytecode vs Forge/NeoForge bytecode vs Unknown JAR
		if (totalClasses == 0 && (assetCount > 0 || dataCount > 0 || hasPackMcmeta) && meta.entrypoints.isEmpty()) {
			String summary = buildDataAssetSummary(assetCount, dataCount, loader);
			return new ModInfo(
				filename, ModKind.DATA_ASSET_MOD, meta.id, meta.name, meta.version, meta.description,
				meta.author, loader, "", 0, assetCount, dataCount, nestedJarCount,
				hasPackMcmeta, false, Collections.emptyList(), summary);
		}

		if (hasFabric || hasQuilt) {
			StringBuilder s = new StringBuilder();
			s.append(hasQuilt ? "Quilt" : "Fabric").append(" mod (");
			s.append(totalClasses).append(totalClasses == 1 ? " class" : " classes");
			if (hasMixins) {
				s.append(", mixins");
			}
			if (nestedJarCount > 0) {
				s.append(", ").append(nestedJarCount).append(" nested jar").append(nestedJarCount == 1 ? "" : "s");
			}
			s.append(") - requires ahead-of-time WASM bake");
			if (assetCount > 0 || dataCount > 0) {
				s.append("; assets/data extractable");
			}
			return new ModInfo(
				filename, ModKind.FABRIC_NEEDS_BAKE, meta.id, meta.name, meta.version, meta.description,
				meta.author, loader, "", totalClasses, assetCount, dataCount, nestedJarCount,
				hasPackMcmeta, hasMixins, meta.entrypoints, s.toString(),
				new ArrayList<>(meta.depends), new ArrayList<>(meta.provides), new ArrayList<>(nestedStats.embeddedIds),
				meta.environment);
		}

		if (hasNeoForge || hasForge) {
			String forgeLoader = hasNeoForge ? "neoforge" : "forge";
			String loaderLabel = hasNeoForge ? "NeoForge" : "Forge";
			StringBuilder s = new StringBuilder();
			s.append(loaderLabel).append(" mod (").append(totalClasses)
				.append(totalClasses == 1 ? " class" : " classes");
			if (nestedJarCount > 0) {
				s.append(", ").append(nestedJarCount).append(" nested jar").append(nestedJarCount == 1 ? "" : "s");
			}
			s.append(") - runs via JVM translator shim");
			if (assetCount > 0 || dataCount > 0) {
				s.append("; assets/data extractable");
			}
			return new ModInfo(
				filename, ModKind.FORGE_JVM, meta.id, meta.name, meta.version, meta.description,
				meta.author, forgeLoader, "", totalClasses, assetCount, dataCount, nestedJarCount,
				hasPackMcmeta, hasMixins, meta.entrypoints, s.toString(),
				new ArrayList<>(meta.depends), new ArrayList<>(meta.provides), new ArrayList<>(nestedStats.embeddedIds),
				meta.environment);
		}

		if (totalClasses > 0) {
			String summary = "Java archive (" + totalClasses + (totalClasses == 1 ? " class" : " classes")
				+ ") with no recognized mod metadata - cannot run in browser";
			return new ModInfo(
				filename, ModKind.UNKNOWN_JAR, meta.id, meta.name, meta.version, meta.description,
				meta.author, "unknown", "", totalClasses, assetCount, dataCount, nestedJarCount,
				hasPackMcmeta, hasMixins, Collections.emptyList(), summary);
		}

		return invalid(filename, meta.id, meta.name, "Archive has no JS entrypoint, assets, data, or mod metadata.");
	}

	/** Quick check for Modrinth {@code .mrpack} modpack filename extension. */
	public static boolean looksLikeModpackFilename(final String filename) {
		if (filename == null) {
			return false;
		}
		return filename.toLowerCase(Locale.ROOT).endsWith(".mrpack");
	}

	/** True when {@code filename}/{@code bytes} is a Modrinth {@code .mrpack} modpack archive. */
	public static boolean looksLikeModpack(final String filename, final byte[] bytes) {
		if (looksLikeModpackFilename(filename)) {
			return bytes == null || bytes.length == 0 || isZipMagic(bytes);
		}
		if (bytes == null || !isZipMagic(bytes)) {
			return false;
		}
		Map<String, LazyZipEntry> raw = indexZipSafe(bytes);
		if (raw == null || raw.isEmpty()) {
			return false;
		}
		if (raw.containsKey("modrinth.index.json")) {
			return true;
		}
		for (String k : raw.keySet()) {
			if (k.endsWith("/modrinth.index.json")) {
				return true;
			}
		}
		return false;
	}

	/** Summary of an inspected local {@code .mrpack} archive. */
	public static final class MrpackInfo {
		public final boolean valid;
		public final String error;
		public final String name;
		public final String versionId;
		public final String summary;
		public final String mcVersion;
		public final String loader;
		public final int modCount;
		public final int totalClientFiles;
		public final int overrideCount;

		MrpackInfo(final boolean valid, final String error, final String name, final String versionId,
				final String summary, final String mcVersion, final String loader,
				final int modCount, final int totalClientFiles, final int overrideCount) {
			this.valid = valid;
			this.error = error == null ? "" : error;
			this.name = name == null ? "" : name;
			this.versionId = versionId == null ? "" : versionId;
			this.summary = summary == null ? "" : summary;
			this.mcVersion = mcVersion == null ? "" : mcVersion;
			this.loader = loader == null ? "unknown" : loader;
			this.modCount = modCount;
			this.totalClientFiles = totalClientFiles;
			this.overrideCount = overrideCount;
		}
	}

	/** Pure-Java inspection of a Modrinth {@code .mrpack} archive. */
	public static MrpackInfo inspectMrpack(final String filename, final byte[] bytes) {
		if (bytes == null || bytes.length < 22 || !isZipMagic(bytes)) {
			return new MrpackInfo(false, "Not a valid .mrpack ZIP archive", "", "", "", "", "unknown", 0, 0, 0);
		}
		Map<String, LazyZipEntry> raw = indexZipSafe(bytes);
		if (raw == null || raw.isEmpty()) {
			return new MrpackInfo(false, "Unreadable .mrpack ZIP archive", "", "", "", "", "unknown", 0, 0, 0);
		}
		String prefix = "";
		LazyZipEntry idx = raw.get("modrinth.index.json");
		if (idx == null) {
			for (Map.Entry<String, LazyZipEntry> e : raw.entrySet()) {
				if (e.getKey().endsWith("/modrinth.index.json")) {
					prefix = e.getKey().substring(0, e.getKey().length() - "modrinth.index.json".length());
					idx = e.getValue();
					break;
				}
			}
		}
		if (idx == null) {
			return new MrpackInfo(false, "Missing modrinth.index.json", "", "", "", "", "unknown", 0, 0, 0);
		}
		byte[] idxBytes = readLazyEntry(bytes, idx);
		if (idxBytes == null || idxBytes.length == 0) {
			return new MrpackInfo(false, "Could not read modrinth.index.json", "", "", "", "", "unknown", 0, 0, 0);
		}
		Object parsed = parseJson(new String(idxBytes, StandardCharsets.UTF_8));
		if (!(parsed instanceof Map<?, ?> root)) {
			return new MrpackInfo(false, "Malformed modrinth.index.json", "", "", "", "", "unknown", 0, 0, 0);
		}
		String name = asString(root.get("name"));
		if (name.isEmpty()) {
			name = stripExtension(filename == null ? "modpack" : filename);
		}
		String ver = asString(root.get("versionId"));
		String summary = asString(root.get("summary"));
		String mcVer = "";
		String loader = "unknown";
		Object depsObj = root.get("dependencies");
		if (depsObj instanceof Map<?, ?> deps) {
			mcVer = asString(deps.get("minecraft"));
			if (deps.containsKey("fabric-loader")) {
				loader = "fabric";
			} else if (deps.containsKey("quilt-loader")) {
				loader = "quilt";
			} else if (deps.containsKey("neoforge")) {
				loader = "neoforge";
			} else if (deps.containsKey("forge")) {
				loader = "forge";
			}
		}
		int modsCnt = 0;
		int clientFiles = 0;
		Object filesObj = root.get("files");
		if (filesObj instanceof List<?> flist) {
			for (Object item : flist) {
				if (!(item instanceof Map<?, ?> fm)) {
					continue;
				}
				String path = normalizeZipPath(asString(fm.get("path")));
				if (path.isEmpty()) {
					continue;
				}
				Object envObj = fm.get("env");
				if (envObj instanceof Map<?, ?> env && "unsupported".equalsIgnoreCase(asString(env.get("client")))) {
					continue;
				}
				clientFiles++;
				if (path.toLowerCase(Locale.ROOT).startsWith("mods/")) {
					modsCnt++;
				}
			}
		}
		int overridesCnt = 0;
		String ovPref = prefix + "overrides/";
		String covPref = prefix + "client-overrides/";
		for (String k : raw.keySet()) {
			if (k.startsWith(ovPref) || k.startsWith(covPref)) {
				overridesCnt++;
			}
		}
		return new MrpackInfo(true, "", name, ver, summary, mcVer, loader, modsCnt, clientFiles, overridesCnt);
	}

	/** Quick filename heuristic for routing dropped or picked files to the Mod Manager. */
	public static boolean looksLikeModFilename(final String filename) {
		if (filename == null) {
			return false;
		}
		String lower = filename.toLowerCase(Locale.ROOT);
		return lower.endsWith(".js") || lower.endsWith(".mjs")
			|| lower.endsWith(".jar") || lower.endsWith(".mcmod.zip")
			|| lower.endsWith(".mrpack");
	}

	/**
	 * Quick check used by {@code WebPacks} drag-and-drop routing: true when the dropped file is a
	 * browser mod ({@code .js}, {@code .mcmod.zip}, {@code .jar}), a Modrinth modpack
	 * ({@code .mrpack}), or a {@code .zip} carrying mod descriptors ({@code eagler.mod.json},
	 * {@code fabric.mod.json}, {@code META-INF/mods.toml}, {@code META-INF/neoforge.mods.toml},
	 * {@code quilt.mod.json}, {@code modrinth.index.json}).
	 */
	public static boolean looksLikeMod(final String filename, final byte[] bytes) {
		if (looksLikeModFilename(filename)) {
			return true;
		}
		if (looksLikeModpack(filename, bytes)) {
			return true;
		}
		if (bytes == null || !isZipMagic(bytes)) {
			return false;
		}
		ModInfo info = inspect(filename, bytes);
		return info.kind == ModKind.JS_BUNDLE
			|| info.kind == ModKind.FABRIC_NEEDS_BAKE
			|| info.kind == ModKind.FORGE_JVM
			|| (info.kind == ModKind.DATA_ASSET_MOD
				&& !"datapack".equals(info.loader)
				&& !"resourcepack".equals(info.loader));
	}

	/** Pure-Java SHA-1 hex digest (works identically on JDK and TeaVM WasmGC with zero dependencies). */
	public static String sha1Hex(final byte[] data) {
		byte[] src = data == null ? new byte[0] : data;
		int len = src.length;
		long bitLen = (long) len * 8L;
		int rem = len & 63;
		int tailLen = rem < 56 ? 64 : 128;
		byte[] tail = new byte[tailLen];
		int fullEnd = len & ~63;
		System.arraycopy(src, fullEnd, tail, 0, rem);
		tail[rem] = (byte) 0x80;
		for (int i = 0; i < 8; i++) {
			tail[tailLen - 1 - i] = (byte) ((bitLen >>> (i * 8)) & 0xFFL);
		}
		int h0 = 0x67452301;
		int h1 = 0xEFCDAB89;
		int h2 = 0x98BADCFE;
		int h3 = 0x10325476;
		int h4 = 0xC3D2E1F0;
		int[] w = new int[80];
		byte[] cur = src;
		int off = 0;
		int end = fullEnd;
		for (int pass = 0; pass < 2; pass++) {
			for (; off < end; off += 64) {
				for (int i = 0; i < 16; i++) {
					int p = off + (i << 2);
					w[i] = ((cur[p] & 0xFF) << 24)
						| ((cur[p + 1] & 0xFF) << 16)
						| ((cur[p + 2] & 0xFF) << 8)
						| (cur[p + 3] & 0xFF);
				}
				for (int j = 16; j < 80; j++) {
					int x = w[j - 3] ^ w[j - 8] ^ w[j - 14] ^ w[j - 16];
					w[j] = (x << 1) | (x >>> 31);
				}
				int a = h0, b = h1, c = h2, d = h3, e = h4;
				for (int r = 0; r < 80; r++) {
					int f, k;
					if (r < 20) {
						f = (b & c) | ((~b) & d);
						k = 0x5A827999;
					} else if (r < 40) {
						f = b ^ c ^ d;
						k = 0x6ED9EBA1;
					} else if (r < 60) {
						f = (b & c) | (b & d) | (c & d);
						k = 0x8F1BBCDC;
					} else {
						f = b ^ c ^ d;
						k = 0xCA62C1D6;
					}
					int temp = ((a << 5) | (a >>> 27)) + f + e + k + w[r];
					e = d;
					d = c;
					c = (b << 30) | (b >>> 2);
					b = a;
					a = temp;
				}
				h0 += a;
				h1 += b;
				h2 += c;
				h3 += d;
				h4 += e;
			}
			cur = tail;
			off = 0;
			end = tailLen;
		}
		StringBuilder sb = new StringBuilder(40);
		appendHex32(sb, h0);
		appendHex32(sb, h1);
		appendHex32(sb, h2);
		appendHex32(sb, h3);
		appendHex32(sb, h4);
		return sb.toString();
	}

	private static void appendHex32(final StringBuilder sb, final int v) {
		final char[] hex = "0123456789abcdef".toCharArray();
		for (int i = 28; i >= 0; i -= 4) {
			sb.append(hex[(v >>> i) & 0xF]);
		}
	}

	private static String normalizeEnvironment(final String raw) {
		if (raw == null) {
			return "*";
		}
		String s = raw.trim().toLowerCase(Locale.ROOT);
		if ("client".equals(s)) {
			return "client";
		}
		if ("server".equals(s) || "dedicated_server".equals(s)) {
			return "server";
		}
		return "*";
	}

	private static final Set<String> KNOWN_CLIENT_ONLY_IDS = Set.of(
		"sodium", "sodium-extra", "sodium_extra", "reeses-sodium-options", "reeses_sodium_options",
		"iris", "indium", "modmenu", "mod-menu", "mod_menu",
		"xaerominimap", "xaerominimapfair", "xaerosminimap", "xaeros-minimap", "xaero-minimap",
		"xaeros-fairplay-minimap", "xaeroworldmap", "xaerosworldmap", "xaeros-world-map",
		"xaeros-worldmap", "xaero-worldmap", "xaerolib",
		"journeymap", "voxelmap",
		"zoomify", "ok_zoomer", "ok-zoomer", "okzoomer", "wi_zoom", "wi-zoom", "wizoom",
		"zume", "logical_zoom", "logical-zoom", "justzoom",
		"entityculling", "entity-culling", "entity-texture-features", "entity_texture_features",
		"entity-model-features", "entity_model_features", "emf", "etf",
		"fullbright", "fullbright-ub", "gammautils", "gamma-utils", "boostedbrightness",
		"lambdynlights", "lambdynamiclights", "dynamic-fps", "dynamicfps", "dynamic_fps",
		"immediatelyfast", "immediately-fast", "continuity", "moreculling", "more-culling",
		"betterf3", "better-f3", "blur", "chat-heads", "chat_heads",
		"controlling", "controlify", "detailab", "eatinganimationid", "fabrishot", "fancymenu", "fpsdisplay",
		"held-item-info", "invmove", "itemscroller", "litematica", "malilib", "minihud", "tweakeroo",
		"notenoughanimations", "presencefootsteps", "replaymod", "flashback", "screenshot-to-clipboard",
		"shulkerboxtooltip", "shulker-box-tooltip",
		"visuality", "waveycapes", "freecam", "distanthorizons", "distant-horizons", "distant_horizons",
		"voxy", "bobby", "farsight", "appleskin",
		"bettergrass", "bettergrassify", "bettermounthud", "capes", "cape-provider",
		"cullleaves", "cull-less-leaves", "culllessleaves", "fadeless", "nochatreports",
		"paginatedadvancements", "puzzle", "respackopts", "animatica", "citresewn", "optigui",
		"polytone", "ebe", "enhancedblockentities", "modelgapfix", "modelfix", "fastquit",
		"smoothboot", "main-menu-credits", "isxander-main-menu-credits",
		"yosbr", "rrls", "ixeris", "fabricskyboxes", "fsb-interop", "mixintrace",
		"crash-assistant", "e4mc", "3dskinlayers", "skinlayers3d", "firstperson",
		"fallingleaves", "falling-leaves", "sound-physics-remastered", "sound_physics_remastered",
		"emi", "rei", "roughlyenoughitems", "jei", "jade", "wthit"
	);

	private static final Set<String> KNOWN_SUPPORT_LIBRARY_IDS = Set.of(
		"fabric-api", "fabric", "fabric-api-base",
		"fabric-language-kotlin", "fabric-language-scala",
		"cloth-config", "cloth-config2", "cloth-basic-math",
		"yet-another-config-lib-v3", "yet_another_config_lib_v3", "yacl",
		"midnightlib", "placeholder-api", "owo", "owo-lib",
		"architectury", "puzzleslib", "balm", "collective",
		"bookshelf", "forgeconfigapiport", "forge-config-api-port",
		"resourcefullib", "resourcefulconfig",
		"fzzy-config", "fzzy_config",
		"supermartijn642corelib", "supermartijn642configlib",
		"cupboard", "cristellib", "cicada",
		"yumi-mc-core", "yumi_mc_core",
		"obsidianui", "iceberg", "prism", "mixinextras",
		"ferritecore", "badoptimizations", "krypton",
		"packetfixer", "packet-fixer", "debugify",
		"cardinal-components", "cardinal-components-base"
	);

	/** True when {@code modId} is a well-known client-side-only mod (minimap, HUD, graphics, QoL). */
	public static boolean isKnownClientOnlyModId(final String modId) {
		if (modId == null || modId.isEmpty()) {
			return false;
		}
		String low = modId.trim().toLowerCase(Locale.ROOT);
		if (KNOWN_CLIENT_ONLY_IDS.contains(low)) {
			return true;
		}
		String dash = low.replace('_', '-');
		return KNOWN_CLIENT_ONLY_IDS.contains(dash);
	}

	/**
	 * True when {@code modId} is a pure support library / API (such as Fabric API or Cloth Config)
	 * that should not mark a world as modded on its own when no content mod requires it.
	 */
	public static boolean isKnownSupportLibraryId(final String modId) {
		if (modId == null || modId.isEmpty()) {
			return false;
		}
		String low = modId.trim().toLowerCase(Locale.ROOT);
		String dash = low.replace('_', '-');
		if (KNOWN_SUPPORT_LIBRARY_IDS.contains(low) || KNOWN_SUPPORT_LIBRARY_IDS.contains(dash)) {
			return true;
		}
		return isFabricApiModuleId(dash);
	}

	private static boolean isFabricApiModuleId(final String dashId) {
		if (!dashId.startsWith("fabric-") || dashId.length() < 11) {
			return false;
		}
		int vIdx = dashId.lastIndexOf("-v");
		if (vIdx <= 7 || vIdx + 2 >= dashId.length()) {
			return false;
		}
		for (int i = vIdx + 2; i < dashId.length(); i++) {
			char c = dashId.charAt(i);
			if (c < '0' || c > '9') {
				return false;
			}
		}
		return true;
	}

	/** Sanitize an uploaded filename for safe flat storage under {@code /config/mods/}. */
	public static String sanitizeFilename(final String filename) {
		String raw = filename == null ? "" : filename.trim();
		String rawLower = raw.toLowerCase(Locale.ROOT);
		String ext = ".jar";
		String rawStem = raw;
		if (rawLower.endsWith(".mcmod.zip")) {
			ext = ".mcmod.zip";
			rawStem = raw.substring(0, raw.length() - ext.length());
		} else if (rawLower.endsWith(".jar")) {
			ext = ".jar";
			rawStem = raw.substring(0, raw.length() - ext.length());
		} else if (rawLower.endsWith(".zip")) {
			ext = ".zip";
			rawStem = raw.substring(0, raw.length() - ext.length());
		} else if (rawLower.endsWith(".mjs")) {
			ext = ".mjs";
			rawStem = raw.substring(0, raw.length() - ext.length());
		} else if (rawLower.endsWith(".js")) {
			ext = ".js";
			rawStem = raw.substring(0, raw.length() - ext.length());
		}
		int maxStem = Math.max(16, 120 - ext.length());
		StringBuilder out = new StringBuilder();
		for (int i = 0; i < rawStem.length() && out.length() < maxStem; i++) {
			char c = rawStem.charAt(i);
			if (c == '/' || c == '\\' || c == ':' || c == '?' || c == '*' || c == '"'
					|| c == '<' || c == '>' || c == '|' || c < ' ' || c == 0x7F) {
				out.append('_');
			} else {
				out.append(c);
			}
		}
		String stem = out.toString();
		while (stem.contains("..")) {
			stem = stem.replace("..", "_");
		}
		while (stem.startsWith(".")) {
			stem = stem.substring(1);
		}
		while (stem.endsWith(".")) {
			stem = stem.substring(0, stem.length() - 1);
		}
		if (stem.isEmpty()) {
			stem = "mod";
		}
		return stem + ext;
	}

	/** Stable filesystem-safe stem for extracted {@code mod_<stem>_assets.zip} / {@code _data.zip}. */
	public static String stemForPack(final String filename) {
		String base = stripExtension(filename == null ? "mod" : filename);
		String slug = slugify(base);
		return slug.length() > 40 ? slug.substring(0, 40) : slug;
	}

	/** Read the JavaScript source for a {@link ModKind#JS_SCRIPT} or {@link ModKind#JS_BUNDLE}. */
	public static String extractJsSource(final String filename, final byte[] bytes, final ModInfo info) {
		if (bytes == null || info == null) {
			return null;
		}
		if (info.kind == ModKind.JS_SCRIPT) {
			return new String(bytes, StandardCharsets.UTF_8);
		}
		if (info.kind == ModKind.JS_BUNDLE) {
			Map<String, LazyZipEntry> entries = indexZipSafe(bytes);
			if (entries == null || entries.isEmpty()) {
				return null;
			}
			LazyZipEntry scriptEntry = entries.get(info.jsEntrypoint);
			if (scriptEntry == null && !info.jsEntrypoint.isEmpty()) {
				String root = detectOptionalSingleRoot(entries.keySet());
				if (!root.isEmpty()) {
					scriptEntry = entries.get(root + info.jsEntrypoint);
				}
			}
			byte[] script = scriptEntry == null ? null : readLazyEntry(bytes, scriptEntry);
			return script == null ? null : new String(script, StandardCharsets.UTF_8);
		}
		return null;
	}

	/**
	 * Build a Minecraft 26.3 resource pack {@code .zip} from a mod archive's {@code assets/} files.
	 * Returns {@code null} if the archive contains no {@code assets/} entries.
	 */
	public static byte[] buildResourcePackZip(final byte[] modArchive, final ModInfo info, final int resourceMajor) {
		return buildResourcePackZip(modArchive, info, resourceMajor, true);
	}

	/**
	 * Build a Minecraft 26.3 resource pack {@code .zip} from a mod archive's {@code assets/} files.
	 * Always normalizes lenient JSON (UTF-8 BOM, {@code //} and {@code /* *&#47;} comments, trailing
	 * commas, raw control characters inside strings) to strict RFC 8259 JSON. When
	 * {@code sanitizeUnbakedMod} is true, also sanitizes unregistered custom item model definitions
	 * ({@code assets/<ns>/items/*.json}) and unknown atlas sprite sources
	 * ({@code assets/<ns>/atlases/*.json}) down to valid vanilla MC 26.3 schemas while preserving
	 * the mod's real model and texture references.
	 */
	public static byte[] buildResourcePackZip(
			final byte[] modArchive, final ModInfo info, final int resourceMajor, final boolean sanitizeUnbakedMod) {
		return buildResourcePackZip(modArchive, info, resourceMajor, 0, sanitizeUnbakedMod);
	}

	public static byte[] buildResourcePackZip(
			final byte[] modArchive,
			final ModInfo info,
			final int resourceMajor,
			final int resourceMinor,
			final boolean sanitizeUnbakedMod) {
		return buildExtractedPackZip(modArchive, info, "assets/", "Mod Assets", resourceMajor, resourceMinor, sanitizeUnbakedMod);
	}

	/**
	 * Returns true when an extracted mod resource pack zip carries the current {@link #ASSET_PACK_REVISION}
	 * stamp in its {@code pack.mcmeta}. Used on startup to auto-regenerate stale pre-fix packs stored
	 * in IndexedDB.
	 */
	public static boolean hasCurrentResourcePackRevision(final byte[] zipBytes) {
		return hasPackRevision(zipBytes, "mcweb_ap_rev", ASSET_PACK_REVISION);
	}

	/**
	 * Build a Minecraft 26.3 data pack {@code .zip} from a mod archive's {@code data/} files.
	 * Returns {@code null} if the archive contains no {@code data/} entries.
	 */
	public static byte[] buildDataPackZip(final byte[] modArchive, final ModInfo info, final int dataMajor) {
		return buildDataPackZip(modArchive, info, dataMajor, false);
	}

	/**
	 * Build a Minecraft 26.3 data pack {@code .zip} from a mod archive's {@code data/} files.
	 * When {@code sanitizeUnbakedMod} is true (unbaked Fabric bytecode mod running via the
	 * page-realm JS translator without server-side WasmGC registry entries), rewrites non-vanilla
	 * tag entries to {@code "required": false} and prunes dynamic registry JSONs that reference
	 * unregistered custom blocks, items, features, entities, or sounds so world creation never
	 * crashes with {@code ReportedException: Registry Loading}.
	 */
	public static byte[] buildDataPackZip(
			final byte[] modArchive, final ModInfo info, final int dataMajor, final boolean sanitizeUnbakedMod) {
		return buildDataPackZip(modArchive, info, dataMajor, 0, sanitizeUnbakedMod);
	}

	public static byte[] buildDataPackZip(
			final byte[] modArchive, final ModInfo info, final int dataMajor, final int dataMinor, final boolean sanitizeUnbakedMod) {
		return buildExtractedPackZip(modArchive, info, "data/", "Mod Data", dataMajor, dataMinor, sanitizeUnbakedMod);
	}

	/**
	 * Returns true when an extracted mod data pack zip carries the current {@link #DATA_PACK_REVISION}
	 * stamp in its {@code pack.mcmeta}. Used on startup to auto-regenerate stale pre-fix packs stored
	 * in IndexedDB.
	 */
	public static boolean hasCurrentDataPackRevision(final byte[] zipBytes) {
		return hasPackRevision(zipBytes, "mcweb_dp_rev", DATA_PACK_REVISION);
	}

	/** The name of the data pack that is extracted from the mod file {@code modFile}. */
	public static String dataPackFileNameFor(final String modFile) {
		return "mod_" + stemForPack(modFile) + "_data.zip";
	}

	/**
	 * A pack that holds nothing. It takes the place of a mod's extracted pack while the game gets the mod's
	 * files from the mod itself, so that no trimmed copy lies on top of them. It carries the current revision
	 * stamp, and {@code mcweb_engine} tells it from a real one.
	 */
	public static byte[] buildPlaceholderPackZip(final ModInfo info, final boolean dataPack, final int formatMajor) {
		String label = (info != null && !info.name.isEmpty() ? info.name : "Browser Mod") + " (loaded from the mod itself)";
		String meta = buildPackMcmetaJson(label, formatMajor, dataPack, !dataPack);
		meta = meta.substring(0, meta.length() - 1) + ",\"mcweb_engine\":1}";
		ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
		try (ZipOutputStream zos = new ZipOutputStream(baos)) {
			writePackEntry(zos, "pack.mcmeta", meta.getBytes(StandardCharsets.UTF_8));
		} catch (IOException e) {
			return null;
		}
		return baos.toByteArray();
	}

	/** True for a pack made by {@link #buildPlaceholderPackZip}. */
	public static boolean isPlaceholderPack(final byte[] zipBytes) {
		return hasPackRevision(zipBytes, "mcweb_engine", 1);
	}

	private static boolean hasPackRevision(final byte[] zipBytes, final String key, final int minRev) {
		if (zipBytes == null || !isZipMagic(zipBytes)) {
			return false;
		}
		Map<String, LazyZipEntry> entries = indexZipSafe(zipBytes);
		if (entries == null) {
			return false;
		}
		LazyZipEntry mcmeta = entries.get("pack.mcmeta");
		if (mcmeta == null) {
			return false;
		}
		byte[] data = readLazyEntry(zipBytes, mcmeta);
		if (data == null) {
			return false;
		}
		try {
			Object parsed = parseJson(new String(data, StandardCharsets.UTF_8));
			if (parsed instanceof Map<?, ?> root) {
				Object rev = root.get(key);
				return rev instanceof Number num && num.intValue() >= minRev;
			}
		} catch (Throwable ignored) {
		}
		return false;
	}

	/** Build a valid Minecraft 26.3 {@code pack.mcmeta} using {@code min_format} / {@code max_format}. */
	public static String buildPackMcmetaJson(final String description, final int formatMajor) {
		return buildPackMcmetaJson(description, formatMajor, false, false);
	}

	private static String buildPackMcmetaJson(final String description, final int formatMajor, final boolean stampDataRev) {
		return buildPackMcmetaJson(description, formatMajor, stampDataRev, false);
	}

	private static String buildPackMcmetaJson(
			final String description, final int formatMajor, final boolean stampDataRev, final boolean stampAssetRev) {
		int major = Math.max(1, formatMajor);
		StringBuilder sb = new StringBuilder();
		sb.append("{\"pack\":{\"description\":\"").append(escapeJson(description))
			.append("\",\"min_format\":[").append(major).append(",0],\"max_format\":[").append(major).append(",999]}");
		if (stampDataRev) {
			sb.append(",\"mcweb_dp_rev\":").append(DATA_PACK_REVISION);
		}
		if (stampAssetRev) {
			sb.append(",\"mcweb_ap_rev\":").append(ASSET_PACK_REVISION);
		}
		sb.append('}');
		return sb.toString();
	}

	/** Escape a string for safe embedding inside a JSON double-quoted literal. */
	public static String escapeJson(final String value) {
		if (value == null) {
			return "";
		}
		StringBuilder sb = new StringBuilder(value.length() + 8);
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			switch (c) {
				case '\\': sb.append("\\\\"); break;
				case '"': sb.append("\\\""); break;
				case '\n': sb.append("\\n"); break;
				case '\r': sb.append("\\r"); break;
				case '\t': sb.append("\\t"); break;
				case '\b': sb.append("\\b"); break;
				case '\f': sb.append("\\f"); break;
				default:
					if (c < 0x20) {
						String hex = Integer.toHexString(c);
						sb.append("\\u");
						for (int z = hex.length(); z < 4; z++) {
							sb.append('0');
						}
						sb.append(hex);
					} else {
						sb.append(c);
					}
					break;
			}
		}
		return sb.toString();
	}

	private static byte[] buildExtractedPackZip(
			final byte[] modArchive,
			final ModInfo info,
			final String folderPrefix,
			final String suffixLabel,
			final int formatMajor,
			final boolean sanitizeUnbakedMod) {
		return buildExtractedPackZip(modArchive, info, folderPrefix, suffixLabel, formatMajor, 0, sanitizeUnbakedMod);
	}

	private static byte[] buildExtractedPackZip(
			final byte[] modArchive,
			final ModInfo info,
			final String folderPrefix,
			final String suffixLabel,
			final int formatMajor,
			final int formatMinor,
			final boolean sanitizeUnbakedMod) {
		if (modArchive == null || !isZipMagic(modArchive)) {
			return null;
		}
		Map<String, LazyZipEntry> rawEntries = indexZipSafe(modArchive);
		if (rawEntries == null || rawEntries.isEmpty()) {
			return null;
		}
		String rootPrefix = detectOptionalSingleRoot(rawEntries.keySet());
		Map<String, LazyZipEntry> entries = stripRootPrefixLazy(rawEntries, rootPrefix);

		boolean isDataPack = "data/".equals(folderPrefix);
		if (!isDataPack) {
			return buildStreamedAssetPackZip(modArchive, entries, info, folderPrefix, suffixLabel, formatMajor, formatMinor, sanitizeUnbakedMod);
		}

		Map<String, byte[]> outEntries = new LinkedHashMap<>();
		for (Map.Entry<String, LazyZipEntry> e : entries.entrySet()) {
			String path = e.getKey();
			if (path.startsWith(folderPrefix) && path.length() > folderPrefix.length() && !path.endsWith("/")) {
				byte[] data = readLazyEntry(modArchive, e.getValue());
				if (data != null) {
					if (isJsonLikePath(path)) {
						data = normalizeStrictJsonBytes(data);
					}
					outEntries.put(path, data);
				}
			}
		}
		// Apply matching vanilla pack.mcmeta "overlays" (e.g., Geophilic's MC 26.3 f26-3 & biomes_26_3
		// overlays) on top of base data/ entries before upgrading or sanitizing.
		byte[] existingMeta = readLazyEntry(modArchive, entries.get("pack.mcmeta"));
		if (existingMeta != null) {
			applyMatchingDataOverlays(modArchive, entries, "", existingMeta, formatMajor, formatMinor, outEntries);
		}
		// Only when top-level data/ (and top-level overlays) are empty, extract a single primary
		// Fabric/Quilt builtin datapack (e.g., Tectonic's resourcepacks/tectonic/data/...) without
		// force-enabling optional/alternative builtin packs alongside existing data/.
		if (outEntries.isEmpty()) {
			String primaryBp = selectPrimaryBuiltinDataPackPrefix(entries, modArchive, info != null ? info.id : null);
			if (primaryBp != null) {
				extractBuiltinDataPackEntries(modArchive, entries, primaryBp, formatMajor, formatMinor, outEntries);
			}
		}
		int[] nestedPackCount = new int[]{0};
		for (Map.Entry<String, LazyZipEntry> e : entries.entrySet()) {
			String pathLower = e.getKey().toLowerCase(Locale.ROOT);
			if (isNestedJarPath(pathLower)) {
				nestedPackCount[0]++;
				if (nestedPackCount[0] <= MAX_NESTED_JARS) {
					byte[] nestedBytes = readLazyEntry(modArchive, e.getValue());
					if (nestedBytes != null) {
						collectNestedPackEntries(nestedBytes, folderPrefix, formatMajor, formatMinor, outEntries, nestedPackCount, 1);
					}
				}
			}
		}
		if (outEntries.isEmpty()) {
			return null;
		}

		// Always upgrade pre-26.3 datapack schemas (BlockState Name/Properties -> id/properties,
		// advancement LootItemCondition arrays & "condition" -> "type") for both pure datapacks
		// and Fabric bytecode mods.
		upgradeLegacyDataEntries(outEntries);

		if (sanitizeUnbakedMod) {
			sanitizeUnbakedModDataEntries(outEntries);
			if (outEntries.isEmpty()) {
				return null;
			}
		}

		// Preserve pack icon when present.
		LazyZipEntry iconEntry = entries.get("pack.png");
		if (iconEntry != null) {
			byte[] icon = readLazyEntry(modArchive, iconEntry);
			if (icon != null) {
				outEntries.put("pack.png", icon);
			}
		}

		// Preserve existing pack.mcmeta only when it already declares 26.3 min_format & max_format;
		// otherwise synthesize a valid 26.3 pack.mcmeta so Minecraft accepts the pack without errors.
		String existingDesc = null;
		boolean keepExistingMeta = false;
		Map<?, ?> parsedExistingMeta = null;
		if (existingMeta != null) {
			String text = new String(existingMeta, StandardCharsets.UTF_8);
			Object parsed = parseJson(text);
			if (parsed instanceof Map<?, ?> root) {
				parsedExistingMeta = root;
				Object packObj = root.get("pack");
				if (packObj instanceof Map<?, ?> pack) {
					if (packFormatRangeCovers(pack.get("min_format"), pack.get("max_format"), formatMajor, formatMinor)) {
						keepExistingMeta = true;
					}
					existingDesc = extractPackDescription(pack.get("description"));
				}
			}
		}

		if (keepExistingMeta) {
			if (isDataPack && parsedExistingMeta != null) {
				Map<String, Object> stamped = new LinkedHashMap<>();
				for (Map.Entry<?, ?> me : parsedExistingMeta.entrySet()) {
					String key = String.valueOf(me.getKey());
					// Matching vanilla overlays are already flattened into data/ above; strip
					// loader-conditional overlays too so un-copied overlay dirs never leak.
					if ("overlays".equals(key) || "fabric:overlays".equals(key) || "neoforge:overlays".equals(key)) {
						continue;
					}
					stamped.put(key, me.getValue());
				}
				stamped.put("mcweb_dp_rev", DATA_PACK_REVISION);
				outEntries.put("pack.mcmeta", writeJson(stamped).getBytes(StandardCharsets.UTF_8));
			} else {
				outEntries.put("pack.mcmeta", existingMeta);
			}
		} else {
			String label = existingDesc != null
				? existingDesc
				: ((info != null && !info.name.isEmpty() ? info.name : "Browser Mod") + " (" + suffixLabel + ")");
			outEntries.put("pack.mcmeta", buildPackMcmetaJson(label, formatMajor, isDataPack).getBytes(StandardCharsets.UTF_8));
		}

		ByteArrayOutputStream baos = new ByteArrayOutputStream();
		try (ZipOutputStream zos = new ZipOutputStream(baos)) {
			zos.setLevel(1);
			for (Map.Entry<String, byte[]> e : outEntries.entrySet()) {
				writePackEntry(zos, e.getKey(), e.getValue());
			}
		} catch (IOException e) {
			return null;
		}
		return baos.toByteArray();
	}

	private static void writePackEntry(final ZipOutputStream zos, final String path, final byte[] bytes) throws IOException {
		ZipEntry entry = new ZipEntry(path);
		int dot = path.lastIndexOf('.');
		if (dot >= 0) {
			switch (path.substring(dot).toLowerCase(Locale.ROOT)) {
				case ".ogg", ".png", ".jpg", ".jpeg", ".webp", ".mp3", ".zip", ".jar", ".gz" -> {
					CRC32 crc = new CRC32();
					crc.update(bytes, 0, bytes.length);
					entry.setMethod(ZipEntry.STORED);
					entry.setSize(bytes.length);
					entry.setCompressedSize(bytes.length);
					entry.setCrc(crc.getValue());
				}
			}
		}
		zos.putNextEntry(entry);
		zos.write(bytes);
		zos.closeEntry();
	}

	/**
	 * Maps a Fabric/Quilt builtin data-pack entry ({@code resourcepacks/<pack>/data/<ns>/...})
	 * to its canonical data-pack path ({@code data/<ns>/...}). Returns {@code null} for
	 * non-data entries (such as {@code pack.mcmeta}, {@code assets/...}, or directories).
	 */
	private static String extractBuiltinResourcePackDataPath(final String path) {
		if (path == null || !path.startsWith("resourcepacks/") || path.endsWith("/")) {
			return null;
		}
		int afterPrefix = "resourcepacks/".length();
		int nextSlash = path.indexOf('/', afterPrefix);
		if (nextSlash <= afterPrefix) {
			return null;
		}
		String rel = path.substring(nextSlash + 1);
		if (!rel.startsWith("data/") || rel.length() <= "data/".length()) {
			return null;
		}
		int nsEnd = rel.indexOf('/', "data/".length());
		if (nsEnd <= "data/".length() || nsEnd + 1 >= rel.length()) {
			return null;
		}
		return rel;
	}

	private static List<String> findBuiltinResourcePackPrefixes(final Map<String, LazyZipEntry> entries) {
		Set<String> prefixes = new LinkedHashSet<>();
		int afterPrefix = "resourcepacks/".length();
		for (String path : entries.keySet()) {
			if (path == null || !path.startsWith("resourcepacks/")) {
				continue;
			}
			int nextSlash = path.indexOf('/', afterPrefix);
			if (nextSlash > afterPrefix) {
				prefixes.add(path.substring(0, nextSlash + 1));
			}
		}
		return prefixes.isEmpty() ? Collections.emptyList() : new ArrayList<>(prefixes);
	}

	private static String sanitizeOverlayDirectory(final Object dirObj) {
		if (!(dirObj instanceof String raw)) {
			return null;
		}
		String dir = raw.trim();
		while (dir.startsWith("/")) {
			dir = dir.substring(1);
		}
		while (dir.endsWith("/")) {
			dir = dir.substring(0, dir.length() - 1);
		}
		if (dir.isEmpty() || dir.indexOf('\\') >= 0 || dir.contains("..")) {
			return null;
		}
		return dir;
	}

	private static String normalizePackSegment(final String raw) {
		if (raw == null) {
			return "";
		}
		return raw.trim().toLowerCase(Locale.ROOT).replace('_', '-');
	}

	private static int countBuiltinDataPackEntries(
			final Map<String, LazyZipEntry> entries,
			final byte[] archiveBytes,
			final String bpPrefix) {
		int count = 0;
		String bpDataPrefix = bpPrefix + "data/";
		for (String path : entries.keySet()) {
			if (path.startsWith(bpDataPrefix) && path.length() > bpDataPrefix.length() && !path.endsWith("/")) {
				if (extractBuiltinResourcePackDataPath(path) != null) {
					count++;
				}
			}
		}
		if (count == 0) {
			LazyZipEntry bpMeta = entries.get(bpPrefix + "pack.mcmeta");
			if (bpMeta != null) {
				byte[] bpMetaBytes = readLazyEntry(archiveBytes, bpMeta);
				if (bpMetaBytes != null) {
					count += countOverlayDataEntries(entries, bpPrefix, bpMetaBytes);
				}
			}
		}
		return count;
	}

	/**
	 * Selects a single primary builtin datapack under {@code resourcepacks/<pack>/} only when it
	 * either matches the mod's own ID (e.g. {@code resourcepacks/tectonic/} for {@code tectonic})
	 * or is the sole builtin datapack in the archive. Avoids merging mutually exclusive or optional
	 * preset packs into the default world datapack.
	 */
	private static String selectPrimaryBuiltinDataPackPrefix(
			final Map<String, LazyZipEntry> entries,
			final byte[] archiveBytes,
			final String modId) {
		List<String> prefixes = findBuiltinResourcePackPrefixes(entries);
		if (prefixes.isEmpty()) {
			return null;
		}
		List<String> dataPacks = new ArrayList<>();
		for (String bpPrefix : prefixes) {
			if (countBuiltinDataPackEntries(entries, archiveBytes, bpPrefix) > 0) {
				dataPacks.add(bpPrefix);
			}
		}
		return primaryPackPrefix(dataPacks, modId);
	}

	private static String primaryPackPrefix(final List<String> packs, final String modId) {
		if (packs.isEmpty()) {
			return null;
		}
		String normModId = normalizePackSegment(modId);
		if (!normModId.isEmpty()) {
			for (String bpPrefix : packs) {
				String packName = bpPrefix.substring("resourcepacks/".length(), bpPrefix.length() - 1);
				if (normModId.equals(normalizePackSegment(packName))) {
					return bpPrefix;
				}
			}
		}
		return packs.size() == 1 ? packs.get(0) : null;
	}

	private static void extractBuiltinDataPackEntries(
			final byte[] archiveBytes,
			final Map<String, LazyZipEntry> entries,
			final String bpPrefix,
			final int formatMajor,
			final int formatMinor,
			final Map<String, byte[]> outEntries) {
		String bpDataPrefix = bpPrefix + "data/";
		for (Map.Entry<String, LazyZipEntry> e : entries.entrySet()) {
			String rawPath = e.getKey();
			if (rawPath.startsWith(bpDataPrefix) && rawPath.length() > bpDataPrefix.length() && !rawPath.endsWith("/")) {
				String mappedPath = extractBuiltinResourcePackDataPath(rawPath);
				if (mappedPath != null) {
					byte[] data = readLazyEntry(archiveBytes, e.getValue());
					if (data != null) {
						if (isJsonLikePath(mappedPath)) {
							data = normalizeStrictJsonBytes(data);
						}
						outEntries.put(mappedPath, data);
					}
				}
			}
		}
		LazyZipEntry bpMetaEntry = entries.get(bpPrefix + "pack.mcmeta");
		if (bpMetaEntry != null) {
			byte[] bpMetaBytes = readLazyEntry(archiveBytes, bpMetaEntry);
			if (bpMetaBytes != null) {
				applyMatchingDataOverlays(archiveBytes, entries, bpPrefix, bpMetaBytes, formatMajor, formatMinor, outEntries);
			}
		}
	}

	private static boolean overlayEntryMatchesFormat(final Map<?, ?> entry, final int targetMajor, final int targetMinor) {
		Object minFmt = entry.get("min_format");
		Object maxFmt = entry.get("max_format");
		if (minFmt != null || maxFmt != null) {
			return packFormatRangeCovers(minFmt, maxFmt, targetMajor, targetMinor);
		}
		Object formats = entry.get("formats");
		if (formats instanceof Number n) {
			return n.intValue() == targetMajor;
		}
		if (formats instanceof List<?> list && list.size() >= 2
				&& list.get(0) instanceof Number minN && list.get(1) instanceof Number maxN) {
			return minN.intValue() <= targetMajor && targetMajor <= maxN.intValue();
		}
		if (formats instanceof Map<?, ?> m) {
			Object minObj = m.get("min_inclusive");
			Object maxObj = m.get("max_inclusive");
			if (minObj instanceof Number minN && maxObj instanceof Number maxN) {
				return minN.intValue() <= targetMajor && targetMajor <= maxN.intValue();
			}
		}
		return false;
	}

	private static List<String> parseVanillaOverlayDirs(
			final byte[] packMcmetaBytes,
			final int targetMajor,
			final int targetMinor,
			final boolean matchAllFormats) {
		if (packMcmetaBytes == null) {
			return Collections.emptyList();
		}
		Object parsed = parseJson(new String(packMcmetaBytes, StandardCharsets.UTF_8));
		if (!(parsed instanceof Map<?, ?> root)) {
			return Collections.emptyList();
		}
		// Only read vanilla "overlays" (never loader-conditional "fabric:overlays" / "neoforge:overlays").
		Object overlaysObj = root.get("overlays");
		if (!(overlaysObj instanceof Map<?, ?> overlays)) {
			return Collections.emptyList();
		}
		Object entriesObj = overlays.get("entries");
		if (!(entriesObj instanceof List<?> list) || list.isEmpty()) {
			return Collections.emptyList();
		}
		List<String> dirs = new ArrayList<>();
		for (Object item : list) {
			if (!(item instanceof Map<?, ?> entry)) {
				continue;
			}
			String dir = sanitizeOverlayDirectory(entry.get("directory"));
			if (dir == null) {
				continue;
			}
			if (matchAllFormats || overlayEntryMatchesFormat(entry, targetMajor, targetMinor)) {
				dirs.add(dir);
			}
		}
		return dirs;
	}

	private static int countOverlayDataEntries(
			final Map<String, LazyZipEntry> entries,
			final String packPrefix,
			final byte[] packMcmetaBytes) {
		List<String> dirs = parseVanillaOverlayDirs(packMcmetaBytes, 0, 0, true);
		if (dirs.isEmpty()) {
			return 0;
		}
		int count = 0;
		for (String dir : dirs) {
			String dataPrefix = packPrefix + dir + "/data/";
			for (String path : entries.keySet()) {
				if (path.startsWith(dataPrefix) && path.length() > dataPrefix.length() && !path.endsWith("/")) {
					count++;
				}
			}
		}
		return count;
	}

	private static int countAdditionalAssets(final Map<String, LazyZipEntry> entries,
			final byte[] archive, final String modId, final byte[] meta) {
		List<String> overlays = parseVanillaOverlayDirs(meta, 0, 0, true);
		Map<String, LazyZipEntry> selected = primaryAssets(entries, archive, modId, overlays, 0, 0);
		if (selected != entries) {
			return selected.size() - entries.size();
		}
		int count = 0;
		for (String dir : overlays) {
			String prefix = dir + "/assets/";
			for (String path : entries.keySet()) {
				if (path.startsWith(prefix) && !path.endsWith("/")) {
					count++;
				}
			}
		}
		return count;
	}

	private static void applyMatchingDataOverlays(
			final byte[] modArchive,
			final Map<String, LazyZipEntry> entries,
			final String packPrefix,
			final byte[] packMcmetaBytes,
			final int formatMajor,
			final int formatMinor,
			final Map<String, byte[]> outEntries) {
		List<String> matchingDirs = parseVanillaOverlayDirs(packMcmetaBytes, formatMajor, formatMinor, false);
		if (matchingDirs.isEmpty()) {
			return;
		}
		for (String dir : matchingDirs) {
			String dataPrefix = packPrefix + dir + "/data/";
			for (Map.Entry<String, LazyZipEntry> e : entries.entrySet()) {
				String rawPath = e.getKey();
				if (rawPath.startsWith(dataPrefix) && rawPath.length() > dataPrefix.length() && !rawPath.endsWith("/")) {
					String targetPath = "data/" + rawPath.substring(dataPrefix.length());
					byte[] data = readLazyEntry(modArchive, e.getValue());
					if (data != null) {
						if (isJsonLikePath(targetPath)) {
							data = normalizeStrictJsonBytes(data);
						}
						outEntries.put(targetPath, data);
					}
				}
			}
		}
	}

	// Resolve the pack once per archive, before indexing models and streaming assets.
	// Reuse the lazy entries so this never inflates media just to select a pack.
	private static Map<String, LazyZipEntry> primaryAssets(
			final Map<String, LazyZipEntry> entries, final byte[] archive, final String modId,
			final List<String> overlays, final int major, final int minor) {
		Map<String, List<String>> builtin = new LinkedHashMap<>();
		for (String path : entries.keySet()) {
			if (path.startsWith("assets/")) {
				return entries;
			}
			if (path.startsWith("resourcepacks/")) {
				int slash = path.indexOf('/', "resourcepacks/".length());
				if (slash > "resourcepacks/".length()) {
					builtin.computeIfAbsent(path.substring(0, slash + 1), k -> new ArrayList<>()).add(path);
				}
			}
		}
		if (builtin.isEmpty()) {
			return entries;
		}
		for (String dir : overlays) {
			String prefix = dir + "/assets/";
			for (String path : entries.keySet()) {
				if (path.startsWith(prefix)) {
					return entries;
				}
			}
		}
		Map<String, Map<String, LazyZipEntry>> candidates = new LinkedHashMap<>();
		for (String prefix : builtin.keySet()) {
			List<String> roots = new ArrayList<>();
			roots.add(prefix);
			byte[] meta = readLazyEntry(archive, entries.get(prefix + "pack.mcmeta"));
			for (String dir : parseVanillaOverlayDirs(meta, major, minor, major == 0)) {
				roots.add(prefix + dir + "/");
			}
			for (String root : roots) {
				String assets = root + "assets/";
				for (String path : builtin.get(prefix)) {
					if (!path.startsWith(assets) || path.endsWith("/")) {
						continue;
					}
					int nsEnd = path.indexOf('/', assets.length());
					if (nsEnd > assets.length() && nsEnd + 1 < path.length()) {
						candidates.computeIfAbsent(prefix, k -> new LinkedHashMap<>())
							.put(path.substring(root.length()), entries.get(path));
					}
				}
			}
		}
		String primary = primaryPackPrefix(new ArrayList<>(candidates.keySet()),
			modId != null ? modId : resolveNestedModId(archive, entries));
		if (primary == null) {
			return entries;
		}
		Map<String, LazyZipEntry> selected = new LinkedHashMap<>(entries);
		selected.putAll(candidates.get(primary));
		return selected;
	}

	private static Set<String> buildAssetKnownPaths(
			final Map<String, LazyZipEntry> entries, final List<String> matchingOverlayDirs) {
		Set<String> extra = null;
		if (matchingOverlayDirs != null && !matchingOverlayDirs.isEmpty()) {
			for (String dir : matchingOverlayDirs) {
				String assetPrefix = dir + "/assets/";
				for (String p : entries.keySet()) {
					if (p.startsWith(assetPrefix) && p.length() > assetPrefix.length() && !p.endsWith("/")) {
						String mapped = "assets/" + p.substring(assetPrefix.length());
						if (!entries.containsKey(mapped)) {
							if (extra == null) {
								extra = new HashSet<>();
							}
							extra.add(mapped);
						}
					}
				}
			}
		}
		if (extra == null) {
			return entries.keySet();
		}
		Set<String> merged = new HashSet<>(entries.size() + extra.size());
		merged.addAll(entries.keySet());
		merged.addAll(extra);
		return merged;
	}

	private static void collectNestedAssetKnownPaths(
			final byte[] jarBytes,
			final int formatMajor,
			final int formatMinor,
			final Set<String> outKnown,
			final int[] nestedCountRef,
			final int depth) {
		if (jarBytes == null || !isZipMagic(jarBytes) || depth > 2) {
			return;
		}
		Map<String, LazyZipEntry> nestedEntries = indexZipSafe(jarBytes);
		if (nestedEntries == null || nestedEntries.isEmpty()) {
			return;
		}
		byte[] nestedMeta = readLazyEntry(jarBytes, nestedEntries.get("pack.mcmeta"));
		List<String> nestedOverlays = nestedMeta != null
			? parseVanillaOverlayDirs(nestedMeta, formatMajor, formatMinor, false)
			: Collections.emptyList();
		nestedEntries = primaryAssets(nestedEntries, jarBytes, null, nestedOverlays, formatMajor, formatMinor);
		for (String p : buildAssetKnownPaths(nestedEntries, nestedOverlays)) {
			if (p.startsWith("assets/") && !p.endsWith("/")) {
				outKnown.add(p);
			}
		}
		if (depth < 2) {
			for (Map.Entry<String, LazyZipEntry> e : nestedEntries.entrySet()) {
				if (isNestedJarPath(e.getKey().toLowerCase(Locale.ROOT))) {
					nestedCountRef[0]++;
					if (nestedCountRef[0] <= MAX_NESTED_JARS) {
						byte[] subJar = readLazyEntry(jarBytes, e.getValue());
						if (subJar != null) {
							collectNestedAssetKnownPaths(subJar, formatMajor, formatMinor, outKnown, nestedCountRef, depth + 1);
						}
					}
				}
			}
		}
	}

	private static final class SpecialItemFallbackContext {
		final byte[] archiveBytes;
		final Map<String, LazyZipEntry> entries;
		final Set<String> knownPaths;
		final List<String> matchingOverlayDirs;
		Map<String, byte[]> syntheticAssets;

		SpecialItemFallbackContext(
				final byte[] archiveBytes,
				final Map<String, LazyZipEntry> entries,
				final Set<String> knownPaths) {
			this(archiveBytes, entries, knownPaths, Collections.emptyList());
		}

		SpecialItemFallbackContext(
				final byte[] archiveBytes,
				final Map<String, LazyZipEntry> entries,
				final Set<String> knownPaths,
				final List<String> matchingOverlayDirs) {
			this.archiveBytes = archiveBytes;
			this.entries = entries;
			this.knownPaths = knownPaths;
			this.matchingOverlayDirs = matchingOverlayDirs != null ? matchingOverlayDirs : Collections.emptyList();
		}

		void putSynthetic(final String path, final byte[] bytes) {
			if (syntheticAssets == null) {
				syntheticAssets = new LinkedHashMap<>();
			}
			syntheticAssets.putIfAbsent(path, bytes);
		}
	}

	private static void writeSyntheticAssets(
			final SpecialItemFallbackContext ctx,
			final ZipOutputStream zos,
			final Set<String> written) throws IOException {
		if (ctx == null || ctx.syntheticAssets == null || ctx.syntheticAssets.isEmpty()) {
			return;
		}
		for (Map.Entry<String, byte[]> se : ctx.syntheticAssets.entrySet()) {
			String path = se.getKey();
			byte[] bytes = se.getValue();
			if (path != null && bytes != null && written.add(path)) {
				writePackEntry(zos, path, bytes);
			}
		}
	}

	private static final String BLOCKS_ATLAS_PATH = "assets/minecraft/atlases/blocks.json";

	private static byte[] readCompanionPngBytes(
			final byte[] archiveBytes,
			final Map<String, LazyZipEntry> entries,
			final String rawMcmetaPath,
			final String canonicalMcmetaPath,
			final byte[] mcmetaBytes) {
		if (canonicalMcmetaPath == null || !canonicalMcmetaPath.startsWith("assets/")
				|| !canonicalMcmetaPath.endsWith(".png.mcmeta")) {
			return null;
		}
		if (!containsAsciiBytes(mcmetaBytes, "\"width\"") && !containsAsciiBytes(mcmetaBytes, "\"height\"")) {
			return null;
		}
		LazyZipEntry pngEntry = entries.get(rawMcmetaPath.substring(0, rawMcmetaPath.length() - 7));
		if (pngEntry == null && !rawMcmetaPath.equals(canonicalMcmetaPath)) {
			pngEntry = entries.get(canonicalMcmetaPath.substring(0, canonicalMcmetaPath.length() - 7));
		}
		return pngEntry != null ? readLazyEntry(archiveBytes, pngEntry) : null;
	}

	private static void collectExtraBlockAtlasSpritesFromModel(
			final String canonicalPath,
			final byte[] modelBytes,
			final Set<String> knownPaths,
			final Set<String> outExtraSprites) {
		if (outExtraSprites == null || knownPaths == null || modelBytes == null || modelBytes.length < 2
				|| canonicalPath == null || !canonicalPath.startsWith("assets/") || !canonicalPath.endsWith(".json")) {
			return;
		}
		int nsEnd = canonicalPath.indexOf('/', 7);
		if (nsEnd <= 7 || !canonicalPath.startsWith("/models/", nsEnd)) {
			return;
		}
		if (!containsAsciiBytes(modelBytes, "\"textures\"")) {
			return;
		}
		Object parsed = parseJson(new String(modelBytes, StandardCharsets.UTF_8));
		if (!(parsed instanceof Map<?, ?> root)) {
			return;
		}
		if (!(root.get("textures") instanceof Map<?, ?> texMap) || texMap.isEmpty()) {
			return;
		}
		for (Object v : texMap.values()) {
			if (!(v instanceof String raw)) {
				continue;
			}
			String texId = raw.trim();
			if (texId.isEmpty() || texId.charAt(0) == '#') {
				continue;
			}
			int colon = texId.indexOf(':');
			if (colon <= 0 || colon >= texId.length() - 1) {
				continue;
			}
			String tNs = texId.substring(0, colon);
			if ("minecraft".equals(tNs)) {
				continue;
			}
			String tPath = texId.substring(colon + 1);
			if (tPath.startsWith("block/") || tPath.startsWith("item/")) {
				continue;
			}
			if (isValidConcreteTextureId(texId)
					&& knownPaths.contains("assets/" + tNs + "/textures/" + tPath + ".png")) {
				outExtraSprites.add(texId);
			}
		}
	}

	@SuppressWarnings("unchecked")
	private static byte[] mergeExtraSpritesIntoBlocksAtlas(
			final byte[] existingBlocksAtlas, final Set<String> extraSprites) {
		if (extraSprites == null || extraSprites.isEmpty()) {
			return existingBlocksAtlas;
		}
		Map<String, Object> root = null;
		List<Object> sources = null;
		Set<String> coveredResources = new HashSet<>();
		Set<String> coveredPrefixes = new HashSet<>();
		if (existingBlocksAtlas != null && existingBlocksAtlas.length >= 2) {
			Object parsed = parseJson(new String(existingBlocksAtlas, StandardCharsets.UTF_8));
			if (parsed instanceof Map<?, ?> rawRoot) {
				root = (Map<String, Object>) rawRoot;
				if (root.get("sources") instanceof List<?> rawSources) {
					sources = (List<Object>) rawSources;
					for (Object item : sources) {
						if (!(item instanceof Map<?, ?> src)) {
							continue;
						}
						String type = stripMinecraftPrefix(asString(src.get("type")));
						if ("single".equals(type) && src.get("resource") instanceof String res) {
							coveredResources.add(res.trim());
						} else if ("directory".equals(type) && src.get("prefix") instanceof String pref) {
							coveredPrefixes.add(pref.trim());
						}
					}
				}
			}
		}
		if (root == null) {
			root = new LinkedHashMap<>();
		}
		if (sources == null) {
			sources = new ArrayList<>();
			root.put("sources", sources);
		}
		boolean added = false;
		for (String spriteId : extraSprites) {
			if (coveredResources.contains(spriteId)) {
				continue;
			}
			int colon = spriteId.indexOf(':');
			String rel = colon > 0 ? spriteId.substring(colon + 1) : spriteId;
			boolean coveredByDir = false;
			for (String pref : coveredPrefixes) {
				if (!pref.isEmpty() && rel.startsWith(pref)) {
					coveredByDir = true;
					break;
				}
			}
			if (coveredByDir) {
				continue;
			}
			Map<String, Object> single = new LinkedHashMap<>(2);
			single.put("type", "minecraft:single");
			single.put("resource", spriteId);
			sources.add(single);
			coveredResources.add(spriteId);
			added = true;
		}
		return added ? writeJson(root).getBytes(StandardCharsets.UTF_8) : existingBlocksAtlas;
	}

	/**
	 * Stream {@code assets/} entries straight from the source JAR into the output resource-pack zip
	 * without materializing all uncompressed assets in a Map simultaneously (saves >120 MB peak RAM
	 * on huge mods such as Cobblemon).
	 */
	private static byte[] buildStreamedAssetPackZip(
			final byte[] modArchive,
			final Map<String, LazyZipEntry> archiveEntries,
			final ModInfo info,
			final String folderPrefix,
			final String suffixLabel,
			final int formatMajor,
			final int formatMinor,
			final boolean sanitizeUnbakedMod) {
		ByteArrayOutputStream baos = new ByteArrayOutputStream();
		Set<String> written = new HashSet<>();
		byte[] existingMeta = readLazyEntry(modArchive, archiveEntries.get("pack.mcmeta"));
		List<String> matchingOverlayDirs = ("assets/".equals(folderPrefix) && existingMeta != null)
			? parseVanillaOverlayDirs(existingMeta, formatMajor, formatMinor, false)
			: Collections.emptyList();
		Map<String, LazyZipEntry> entries = primaryAssets(archiveEntries, modArchive, info != null ? info.id : null,
			matchingOverlayDirs, formatMajor, formatMinor);
		Set<String> knownPaths = new HashSet<>(buildAssetKnownPaths(entries, matchingOverlayDirs));
		if ("assets/".equals(folderPrefix)) {
			int[] preScanNested = new int[]{0};
			for (Map.Entry<String, LazyZipEntry> e : entries.entrySet()) {
				if (isNestedJarPath(e.getKey().toLowerCase(Locale.ROOT))) {
					preScanNested[0]++;
					if (preScanNested[0] <= MAX_NESTED_JARS) {
						byte[] nestedBytes = readLazyEntry(modArchive, e.getValue());
						if (nestedBytes != null) {
							collectNestedAssetKnownPaths(nestedBytes, formatMajor, formatMinor, knownPaths, preScanNested, 1);
						}
					}
				}
			}
		}
		SpecialItemFallbackContext fallbackCtx = (sanitizeUnbakedMod && "assets/".equals(folderPrefix))
			? new SpecialItemFallbackContext(modArchive, entries, knownPaths, matchingOverlayDirs)
			: null;
		Set<String> extraBlockAtlasSprites = ("assets/".equals(folderPrefix) && sanitizeUnbakedMod)
			? new LinkedHashSet<>()
			: null;
		byte[][] deferredBlocksAtlas = new byte[1][];
		try (ZipOutputStream zos = new ZipOutputStream(baos)) {
			zos.setLevel(1);
			// Apply matching vanilla pack.mcmeta "overlays" in reverse priority order before base
			// assets/ so higher-priority overlays win while preserving low-RAM streaming.
			if ("assets/".equals(folderPrefix) && !matchingOverlayDirs.isEmpty()) {
				for (int oi = matchingOverlayDirs.size() - 1; oi >= 0; oi--) {
					String overlayAssetPrefix = matchingOverlayDirs.get(oi) + "/assets/";
					for (Map.Entry<String, LazyZipEntry> e : entries.entrySet()) {
						String rawPath = e.getKey();
						if (rawPath.startsWith(overlayAssetPrefix) && rawPath.length() > overlayAssetPrefix.length()
								&& !rawPath.endsWith("/")) {
							String targetPath = "assets/" + rawPath.substring(overlayAssetPrefix.length());
							if (!written.contains(targetPath)) {
								byte[] data = readLazyEntry(modArchive, e.getValue());
								if (data != null && written.add(targetPath)) {
									byte[] pngBytes = readCompanionPngBytes(modArchive, entries, rawPath, targetPath, data);
									data = sanitizeAssetEntryBytes(targetPath, data, knownPaths, sanitizeUnbakedMod, pngBytes, fallbackCtx);
									collectExtraBlockAtlasSpritesFromModel(targetPath, data, knownPaths, extraBlockAtlasSprites);
									if (BLOCKS_ATLAS_PATH.equals(targetPath)) {
										deferredBlocksAtlas[0] = data;
									} else {
										writePackEntry(zos, targetPath, data);
									}
								}
							}
						}
					}
				}
			}
			for (Map.Entry<String, LazyZipEntry> e : entries.entrySet()) {
				String path = e.getKey();
				if (path.startsWith(folderPrefix) && path.length() > folderPrefix.length() && !path.endsWith("/")) {
					if (!written.contains(path)) {
						byte[] data = readLazyEntry(modArchive, e.getValue());
						if (data != null && written.add(path)) {
							byte[] pngBytes = readCompanionPngBytes(modArchive, entries, path, path, data);
							data = sanitizeAssetEntryBytes(path, data, knownPaths, sanitizeUnbakedMod, pngBytes, fallbackCtx);
							collectExtraBlockAtlasSpritesFromModel(path, data, knownPaths, extraBlockAtlasSprites);
							if (BLOCKS_ATLAS_PATH.equals(path)) {
								deferredBlocksAtlas[0] = data;
							} else {
								writePackEntry(zos, path, data);
							}
						}
					}
				}
			}
			if ("assets/".equals(folderPrefix)) {
				writeSyntheticAssets(fallbackCtx, zos, written);
			}
			int[] nestedPackCount = new int[]{0};
			for (Map.Entry<String, LazyZipEntry> e : entries.entrySet()) {
				String pathLower = e.getKey().toLowerCase(Locale.ROOT);
				if (isNestedJarPath(pathLower)) {
					nestedPackCount[0]++;
					if (nestedPackCount[0] <= MAX_NESTED_JARS) {
						byte[] nestedBytes = readLazyEntry(modArchive, e.getValue());
						if (nestedBytes != null) {
							streamNestedPackEntries(
								nestedBytes, folderPrefix, formatMajor, formatMinor, zos, written,
								knownPaths, extraBlockAtlasSprites, deferredBlocksAtlas, nestedPackCount, 1, sanitizeUnbakedMod);
						}
					}
				}
			}
			if (written.isEmpty()) {
				return null;
			}
			if ("assets/".equals(folderPrefix) && sanitizeUnbakedMod) {
				synthesizeMissingItemDefinitions(modArchive, entries, fallbackCtx, zos, written);
				synthesizeMissingBlockstates(modArchive, entries, fallbackCtx, zos, written);
			}
			if ("assets/".equals(folderPrefix)) {
				byte[] mergedBlocksAtlas = mergeExtraSpritesIntoBlocksAtlas(deferredBlocksAtlas[0], extraBlockAtlasSprites);
				if (mergedBlocksAtlas != null) {
					writePackEntry(zos, BLOCKS_ATLAS_PATH, mergedBlocksAtlas);
					written.add(BLOCKS_ATLAS_PATH);
				}
			}
			LazyZipEntry iconEntry = entries.get("pack.png");
			if (iconEntry != null) {
				byte[] icon = readLazyEntry(modArchive, iconEntry);
				if (icon != null && written.add("pack.png")) {
					writePackEntry(zos, "pack.png", icon);
				}
			}
			String existingDesc = null;
			boolean keepExistingMeta = false;
			Map<?, ?> parsedExistingMeta = null;
			if (existingMeta != null) {
				Object parsed = parseJson(new String(existingMeta, StandardCharsets.UTF_8));
				if (parsed instanceof Map<?, ?> root) {
					parsedExistingMeta = root;
					Object packObj = root.get("pack");
					if (packObj instanceof Map<?, ?> pack) {
						if (packFormatRangeCovers(pack.get("min_format"), pack.get("max_format"), formatMajor, formatMinor)) {
							keepExistingMeta = true;
						}
						existingDesc = extractPackDescription(pack.get("description"));
					}
				}
			}
			byte[] metaBytes;
			if (keepExistingMeta && parsedExistingMeta != null) {
				Map<String, Object> stamped = new LinkedHashMap<>();
				for (Map.Entry<?, ?> me : parsedExistingMeta.entrySet()) {
					String key = String.valueOf(me.getKey());
					if ("overlays".equals(key) || "fabric:overlays".equals(key) || "neoforge:overlays".equals(key)) {
						continue;
					}
					stamped.put(key, me.getValue());
				}
				stamped.put("mcweb_ap_rev", ASSET_PACK_REVISION);
				metaBytes = writeJson(stamped).getBytes(StandardCharsets.UTF_8);
			} else {
				String label = existingDesc != null
					? existingDesc
					: ((info != null && !info.name.isEmpty() ? info.name : "Browser Mod") + " (" + suffixLabel + ")");
				metaBytes = buildPackMcmetaJson(label, formatMajor, false, true).getBytes(StandardCharsets.UTF_8);
			}
			writePackEntry(zos, "pack.mcmeta", metaBytes);
		} catch (IOException e) {
			return null;
		}
		return baos.toByteArray();
	}

	/**
	 * Synthesizes MC 26.3 {@code assets/<ns>/items/<rel>.json} client item definitions for
	 * standalone renderable {@code assets/<ns>/models/item/<rel>.json} models (such as pre-1.21.4
	 * item models or JarJar submod variant items like {@code handbook:book_purple}) that lack an
	 * explicit {@code items/<rel>.json}, avoiding missing-model magenta checkerboards while
	 * skipping {@code builtin/entity}, display-only, and textureless parent templates.
	 */
	private static String mapToCanonicalAssetPath(final String rawPath, final SpecialItemFallbackContext ctx) {
		if (rawPath == null || rawPath.endsWith("/")) {
			return null;
		}
		if (rawPath.startsWith("assets/")) {
			return rawPath;
		}
		if (ctx != null && !ctx.matchingOverlayDirs.isEmpty()) {
			for (int i = ctx.matchingOverlayDirs.size() - 1; i >= 0; i--) {
				String pref = ctx.matchingOverlayDirs.get(i) + "/assets/";
				if (rawPath.startsWith(pref) && rawPath.length() > pref.length()) {
					return "assets/" + rawPath.substring(pref.length());
				}
			}
		}
		return null;
	}

	private static void synthesizeMissingItemDefinitions(
			final byte[] archiveBytes,
			final Map<String, LazyZipEntry> entries,
			final SpecialItemFallbackContext ctx,
			final ZipOutputStream zos,
			final Set<String> written) throws IOException {
		if (ctx == null || entries == null || entries.isEmpty()) {
			return;
		}
		for (Map.Entry<String, LazyZipEntry> e : entries.entrySet()) {
			String rawPath = e.getKey();
			String path = mapToCanonicalAssetPath(rawPath, ctx);
			if (path == null || !path.startsWith("assets/") || !path.endsWith(".json")) {
				continue;
			}
			int nsEnd = path.indexOf('/', "assets/".length());
			if (nsEnd <= "assets/".length()) {
				continue;
			}
			String ns = path.substring("assets/".length(), nsEnd);
			if ("minecraft".equals(ns)) {
				continue;
			}
			String rest = path.substring(nsEnd + 1);
			if (!rest.startsWith("models/item/") || rest.length() <= "models/item/.json".length()) {
				continue;
			}
			String rel = rest.substring("models/item/".length(), rest.length() - ".json".length());
			if (rel.isEmpty() || rel.endsWith("_web_fallback") || rel.endsWith("_mcweb_fallback")) {
				continue;
			}
			String itemDefPath = "assets/" + ns + "/items/" + rel + ".json";
			if (written.contains(itemDefPath)) {
				continue;
			}
			byte[] raw = readLazyEntry(archiveBytes, e.getValue());
			if (raw == null || raw.length < 2) {
				continue;
			}
			Object parsed = parseJson(new String(normalizeStrictJsonBytes(raw), StandardCharsets.UTF_8));
			if (!(parsed instanceof Map<?, ?> modelMap)) {
				continue;
			}
			String modelId = ns + ":item/" + rel;
			// Like synthFiles in the translator, bypass the removed, textureless egg template
			// before the normal standalone geometry checks would reject the legacy model.
			Object parent = modelMap.get("parent");
			if ("minecraft:item/template_spawn_egg".equals(parent) || "item/template_spawn_egg".equals(parent)) {
				modelId = "minecraft:item/silverfish_spawn_egg";
			} else if (!itemBaseModelHasRenderableGeometry(modelId, ns, ctx)
					|| !isStandaloneRenderableItemModel(modelMap, ns, ctx)) {
				continue;
			}
			if (written.add(itemDefPath)) {
				String json = "{\"model\":{\"type\":\"minecraft:model\",\"model\":\"" + escapeJson(modelId) + "\"}}";
				writePackEntry(zos, itemDefPath, json.getBytes(StandardCharsets.UTF_8));
			}
		}
	}

	private static boolean isStandaloneRenderableItemModel(
			final Map<?, ?> modelMap,
			final String defaultNs,
			final SpecialItemFallbackContext ctx) {
		if (modelMap == null || ctx == null) {
			return false;
		}
		Map<?, ?> cur = modelMap;
		Set<String> visited = null;
		for (int depth = 0; depth < 5 && cur != null; depth++) {
			if (pickUsableTextureFromModelMap(cur, ctx.knownPaths) != null) {
				return true;
			}
			if (cur.get("elements") instanceof List<?> elems && !elems.isEmpty()) {
				return true;
			}
			String parent = firstNonEmptyString(cur.get("parent"));
			if (parent == null) {
				return false;
			}
			String p = parent.trim();
			int colon = p.indexOf(':');
			String pNs = colon >= 0 ? p.substring(0, colon) : "minecraft";
			String pPath = colon >= 0 ? p.substring(colon + 1) : p;
			if ("minecraft".equals(pNs)) {
				// Bare vanilla template parents like minecraft:item/generated without textures are templates, not standalone items.
				return false;
			}
			if (pPath.startsWith("block/")) {
				return itemBaseModelHasRenderableGeometry(pNs + ":" + pPath, defaultNs, ctx);
			}
			if (pPath.startsWith("item/")) {
				String key = pNs + ":" + pPath;
				if (visited == null) {
					visited = new HashSet<>();
				}
				if (!visited.add(key)) {
					return false;
				}
				cur = readModelJsonMapFromCtx(pNs, pPath, ctx);
				continue;
			}
			return false;
		}
		return false;
	}

	/**
	 * Synthesizes minimal fallback {@code assets/<ns>/blockstates/<path>.json} entries for blocks
	 * (such as {@code BaseEntityBlock}s) that ship an item model referencing a real mod block model
	 * (or an {@code items/<path>.json} paired with a real {@code models/block/<path>.json}) without
	 * shipping a {@code blockstates/<path>.json}, preventing giant magenta missing-model cubes.
	 */
	@SuppressWarnings("unchecked")
	private static void synthesizeMissingBlockstates(
			final byte[] modArchive,
			final Map<String, LazyZipEntry> entries,
			final SpecialItemFallbackContext ctx,
			final ZipOutputStream zos,
			final Set<String> written) throws IOException {
		for (Map.Entry<String, LazyZipEntry> e : entries.entrySet()) {
			String path = mapToCanonicalAssetPath(e.getKey(), ctx);
			if (path == null || !path.startsWith("assets/") || !path.endsWith(".json")) {
				continue;
			}
			int nsEnd = path.indexOf('/', "assets/".length());
			if (nsEnd <= "assets/".length()) {
				continue;
			}
			String ns = path.substring("assets/".length(), nsEnd);
			String rest = path.substring(nsEnd + 1);
			String rel;
			boolean isItemModelJson;
			if (rest.startsWith("models/item/")) {
				rel = rest.substring("models/item/".length(), rest.length() - ".json".length());
				isItemModelJson = true;
			} else if (rest.startsWith("items/")) {
				rel = rest.substring("items/".length(), rest.length() - ".json".length());
				isItemModelJson = false;
			} else {
				continue;
			}
			if (rel.isEmpty()) {
				continue;
			}
			String bsPath = "assets/" + ns + "/blockstates/" + rel + ".json";
			if (written.contains(bsPath)) {
				continue;
			}
			String resolvedBlockModel = null;
			if (isItemModelJson) {
				byte[] raw = readLazyEntry(modArchive, e.getValue());
				if (raw != null && containsAsciiBytes(raw, "block/")) {
					Object parsed = parseJson(new String(raw, StandardCharsets.UTF_8));
					if (parsed instanceof Map<?, ?> rawMap) {
						String parent = firstNonEmptyString(rawMap.get("parent"));
						if (parent != null) {
							String normalized = normalizeModBlockModelRef(parent, ns);
							if (normalized != null && modBlockModelHasGeometryOrParent(modArchive, entries, ctx, normalized)) {
								resolvedBlockModel = normalized;
							}
						}
					}
				}
			} else {
				String directModel = ns + ":block/" + rel;
				if (modBlockModelHasGeometryOrParent(modArchive, entries, ctx, directModel)) {
					resolvedBlockModel = directModel;
				}
			}
			if (resolvedBlockModel != null && written.add(bsPath)) {
				String json = "{\"variants\":{\"\":{\"model\":\"" + escapeJson(resolvedBlockModel) + "\"}}}";
				writePackEntry(zos, bsPath, json.getBytes(StandardCharsets.UTF_8));
			}
		}
	}

	private static String normalizeModBlockModelRef(final String rawParent, final String defaultNs) {
		if (rawParent == null) {
			return null;
		}
		String p = rawParent.trim();
		if (p.isEmpty()) {
			return null;
		}
		int colon = p.indexOf(':');
		String pNs;
		String pPath;
		if (colon < 0) {
			pNs = defaultNs;
			pPath = p;
		} else {
			pNs = p.substring(0, colon);
			pPath = p.substring(colon + 1);
		}
		if ("minecraft".equals(pNs) || !pPath.startsWith("block/") || pPath.length() <= "block/".length()) {
			return null;
		}
		return pNs + ":" + pPath;
	}

	private static boolean modBlockModelHasGeometryOrParent(
			final byte[] modArchive,
			final Map<String, LazyZipEntry> entries,
			final SpecialItemFallbackContext ctx,
			final String blockModelId) {
		int colon = blockModelId.indexOf(':');
		if (colon <= 0) {
			return false;
		}
		String mNs = blockModelId.substring(0, colon);
		String mPath = blockModelId.substring(colon + 1);
		Map<?, ?> map = ctx != null ? readModelJsonMapFromCtx(mNs, mPath, ctx) : null;
		if (map == null) {
			LazyZipEntry target = entries.get("assets/" + mNs + "/models/" + mPath + ".json");
			if (target == null) {
				return false;
			}
			byte[] bytes = readLazyEntry(modArchive, target);
			if (bytes == null || bytes.length == 0) {
				return false;
			}
			Object parsed = parseJson(new String(bytes, StandardCharsets.UTF_8));
			if (!(parsed instanceof Map<?, ?> m)) {
				return false;
			}
			map = m;
		}
		if (map.get("elements") instanceof List<?> elems && !elems.isEmpty()) {
			return true;
		}
		String parent = firstNonEmptyString(map.get("parent"));
		if (parent == null) {
			return false;
		}
		String lowParent = parent.trim().toLowerCase(Locale.ROOT);
		return !"builtin/entity".equals(lowParent)
			&& !"minecraft:builtin/entity".equals(lowParent)
			&& !"builtin/generated".equals(lowParent)
			&& !"minecraft:builtin/generated".equals(lowParent);
	}

	private static boolean packFormatRangeCovers(final Object minFmt, final Object maxFmt, final int targetMajor) {
		return packFormatRangeCovers(minFmt, maxFmt, targetMajor, 0);
	}

	private static boolean packFormatRangeCovers(
			final Object minFmt, final Object maxFmt, final int targetMajor, final int targetMinor) {
		int minMajor = parsePackFormatMajor(minFmt);
		int maxMajor = parsePackFormatMajor(maxFmt);
		if (minMajor < 0 || maxMajor < 0) {
			return false;
		}
		int minMinor = parsePackFormatMinor(minFmt, 0);
		int maxMinor = parsePackFormatMinor(maxFmt, Integer.MAX_VALUE);
		boolean aboveMin = targetMajor > minMajor || (targetMajor == minMajor && targetMinor >= minMinor);
		boolean belowMax = targetMajor < maxMajor || (targetMajor == maxMajor && targetMinor <= maxMinor);
		return aboveMin && belowMax;
	}

	private static int parsePackFormatMajor(final Object val) {
		if (val instanceof Number n) {
			return n.intValue();
		}
		if (val instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Number n) {
			return n.intValue();
		}
		return -1;
	}

	private static int parsePackFormatMinor(final Object val, final int defaultMinor) {
		if (val instanceof List<?> list && list.size() >= 2 && list.get(1) instanceof Number n) {
			return n.intValue();
		}
		return defaultMinor;
	}

	private static String extractPackDescription(final Object descObj) {
		if (descObj instanceof String s) {
			String t = s.trim();
			return t.isEmpty() ? null : t;
		}
		if (descObj instanceof Map<?, ?> m) {
			Object txt = m.get("text");
			if (txt instanceof String s) {
				String t = s.trim();
				if (!t.isEmpty()) {
					return t;
				}
			}
		}
		return null;
	}

	private static void streamNestedPackEntries(
			final byte[] jarBytes,
			final String folderPrefix,
			final int formatMajor,
			final int formatMinor,
			final ZipOutputStream zos,
			final Set<String> written,
			final Set<String> sharedKnownPaths,
			final Set<String> extraBlockAtlasSprites,
			final byte[][] deferredBlocksAtlas,
			final int[] nestedCountRef,
			final int depth,
			final boolean sanitizeUnbakedMod) throws IOException {
		if (jarBytes == null || !isZipMagic(jarBytes) || depth > 2) {
			return;
		}
		Map<String, LazyZipEntry> nestedEntries = indexZipSafe(jarBytes);
		if (nestedEntries == null || nestedEntries.isEmpty()) {
			return;
		}
		byte[] nestedMeta = readLazyEntry(jarBytes, nestedEntries.get("pack.mcmeta"));
		List<String> nestedOverlays = ("assets/".equals(folderPrefix) && nestedMeta != null)
			? parseVanillaOverlayDirs(nestedMeta, formatMajor, formatMinor, false)
			: Collections.emptyList();
		nestedEntries = primaryAssets(nestedEntries, jarBytes, null, nestedOverlays, formatMajor, formatMinor);
		Set<String> nestedKnown;
		if (sharedKnownPaths != null) {
			nestedKnown = sharedKnownPaths;
		} else {
			nestedKnown = buildAssetKnownPaths(nestedEntries, nestedOverlays);
		}
		SpecialItemFallbackContext nestedFallbackCtx = (sanitizeUnbakedMod && "assets/".equals(folderPrefix))
			? new SpecialItemFallbackContext(jarBytes, nestedEntries, nestedKnown, nestedOverlays)
			: null;
		if ("assets/".equals(folderPrefix) && !nestedOverlays.isEmpty()) {
			for (int oi = nestedOverlays.size() - 1; oi >= 0; oi--) {
				String overlayAssetPrefix = nestedOverlays.get(oi) + "/assets/";
				for (Map.Entry<String, LazyZipEntry> e : nestedEntries.entrySet()) {
					String rawPath = e.getKey();
					if (rawPath.startsWith(overlayAssetPrefix) && rawPath.length() > overlayAssetPrefix.length()
							&& !rawPath.endsWith("/")) {
						String targetPath = "assets/" + rawPath.substring(overlayAssetPrefix.length());
						if (!written.contains(targetPath)) {
							byte[] data = readLazyEntry(jarBytes, e.getValue());
							if (data != null && written.add(targetPath)) {
								byte[] pngBytes = readCompanionPngBytes(jarBytes, nestedEntries, rawPath, targetPath, data);
								data = sanitizeAssetEntryBytes(targetPath, data, nestedKnown, sanitizeUnbakedMod, pngBytes, nestedFallbackCtx);
								collectExtraBlockAtlasSpritesFromModel(targetPath, data, nestedKnown, extraBlockAtlasSprites);
								if (BLOCKS_ATLAS_PATH.equals(targetPath) && deferredBlocksAtlas != null) {
									if (deferredBlocksAtlas[0] == null) {
										deferredBlocksAtlas[0] = data;
									}
								} else {
									writePackEntry(zos, targetPath, data);
								}
							}
						}
					}
				}
			}
		}
		for (Map.Entry<String, LazyZipEntry> e : nestedEntries.entrySet()) {
			String p = e.getKey();
			if (p.startsWith(folderPrefix) && p.length() > folderPrefix.length() && !p.endsWith("/")) {
				if (!written.contains(p)) {
					byte[] data = readLazyEntry(jarBytes, e.getValue());
					if (data != null && written.add(p)) {
						byte[] pngBytes = readCompanionPngBytes(jarBytes, nestedEntries, p, p, data);
						data = sanitizeAssetEntryBytes(p, data, nestedKnown, sanitizeUnbakedMod, pngBytes, nestedFallbackCtx);
						collectExtraBlockAtlasSpritesFromModel(p, data, nestedKnown, extraBlockAtlasSprites);
						if (BLOCKS_ATLAS_PATH.equals(p) && deferredBlocksAtlas != null) {
							if (deferredBlocksAtlas[0] == null) {
								deferredBlocksAtlas[0] = data;
							}
						} else {
							writePackEntry(zos, p, data);
						}
					}
				}
			} else if (depth < 2) {
				String pLower = p.toLowerCase(Locale.ROOT);
				if (isNestedJarPath(pLower)) {
					nestedCountRef[0]++;
					if (nestedCountRef[0] <= MAX_NESTED_JARS) {
						byte[] subJar = readLazyEntry(jarBytes, e.getValue());
						if (subJar != null) {
							streamNestedPackEntries(
								subJar, folderPrefix, formatMajor, formatMinor, zos, written,
								nestedKnown, extraBlockAtlasSprites, deferredBlocksAtlas, nestedCountRef, depth + 1, sanitizeUnbakedMod);
						}
					}
				}
			}
		}
		if ("assets/".equals(folderPrefix)) {
			writeSyntheticAssets(nestedFallbackCtx, zos, written);
			if (sanitizeUnbakedMod) {
				synthesizeMissingItemDefinitions(jarBytes, nestedEntries, nestedFallbackCtx, zos, written);
				synthesizeMissingBlockstates(jarBytes, nestedEntries, nestedFallbackCtx, zos, written);
			}
		}
	}

	private static boolean isJsonLikePath(final String path) {
		if (path == null) {
			return false;
		}
		String low = path.toLowerCase(Locale.ROOT);
		return low.endsWith(".json") || low.endsWith(".mcmeta");
	}

	/**
	 * Fast-path strict RFC 8259 JSON byte normalizer. Returns {@code data} unchanged with zero
	 * allocations when already strict JSON; otherwise strips UTF-8 BOM, string-literal-safe
	 * {@code //} and {@code /* *&#47;} comments, trailing commas before {@code &#125;}/{@code ]},
	 * and escapes unescaped ASCII control chars ({@code < 0x20}) inside string literals.
	 */
	public static byte[] normalizeStrictJsonBytes(final byte[] data) {
		if (data == null || data.length == 0 || !needsStrictJsonNormalization(data)) {
			return data;
		}
		String normalized = normalizeStrictJsonString(new String(data, StandardCharsets.UTF_8));
		return normalized.getBytes(StandardCharsets.UTF_8);
	}

	private static boolean needsStrictJsonNormalization(final byte[] data) {
		int len = data.length;
		if (len >= 3 && (data[0] & 0xFF) == 0xEF && (data[1] & 0xFF) == 0xBB && (data[2] & 0xFF) == 0xBF) {
			return true;
		}
		boolean inStr = false;
		boolean esc = false;
		int rootOpen = 0;
		int depth = 0;
		for (int i = 0; i < len; i++) {
			int b = data[i] & 0xFF;
			if (inStr) {
				if (esc) {
					esc = false;
				} else if (b == '\\') {
					esc = true;
				} else if (b == '"') {
					inStr = false;
				} else if (b < 0x20) {
					return true;
				}
			} else {
				if (b == '"') {
					inStr = true;
				} else if (b == '/' && i + 1 < len && (data[i + 1] == '/' || data[i + 1] == '*')) {
					return true;
				} else if (b == '{' || b == '[') {
					if (rootOpen == 0) {
						rootOpen = b;
					}
					depth++;
				} else if (b == '}' || b == ']') {
					if (depth > 0) {
						depth--;
						if (depth == 0 && ((rootOpen == '{' && b == '}') || (rootOpen == '[' && b == ']'))) {
							for (int k = i + 1; k < len; k++) {
								int tb = data[k] & 0xFF;
								if (tb != ' ' && tb != '\t' && tb != '\r' && tb != '\n') {
									return true;
								}
							}
							return false;
						}
					}
				} else if (b == ',') {
					int j = i + 1;
					while (j < len) {
						int nb = data[j] & 0xFF;
						if (nb == ' ' || nb == '\t' || nb == '\r' || nb == '\n') {
							j++;
						} else {
							break;
						}
					}
					if (j < len) {
						int nb = data[j] & 0xFF;
						if (nb == '}' || nb == ']' || nb == '/') {
							return true;
						}
					}
				}
			}
		}
		return false;
	}

	private static boolean needsStrictJsonNormalization(final String text) {
		int len = text.length();
		if (len == 0) {
			return false;
		}
		if (text.charAt(0) == '\uFEFF') {
			return true;
		}
		boolean inStr = false;
		boolean esc = false;
		char rootOpen = 0;
		int depth = 0;
		for (int i = 0; i < len; i++) {
			char c = text.charAt(i);
			if (inStr) {
				if (esc) {
					esc = false;
				} else if (c == '\\') {
					esc = true;
				} else if (c == '"') {
					inStr = false;
				} else if (c < 0x20) {
					return true;
				}
			} else {
				if (c == '"') {
					inStr = true;
				} else if (c == '/' && i + 1 < len && (text.charAt(i + 1) == '/' || text.charAt(i + 1) == '*')) {
					return true;
				} else if (c == '{' || c == '[') {
					if (rootOpen == 0) {
						rootOpen = c;
					}
					depth++;
				} else if (c == '}' || c == ']') {
					if (depth > 0) {
						depth--;
						if (depth == 0 && ((rootOpen == '{' && c == '}') || (rootOpen == '[' && c == ']'))) {
							for (int k = i + 1; k < len; k++) {
								char tc = text.charAt(k);
								if (tc != ' ' && tc != '\t' && tc != '\r' && tc != '\n') {
									return true;
								}
							}
							return false;
						}
					}
				} else if (c == ',') {
					int j = i + 1;
					while (j < len) {
						char nc = text.charAt(j);
						if (nc == ' ' || nc == '\t' || nc == '\r' || nc == '\n') {
							j++;
						} else {
							break;
						}
					}
					if (j < len) {
						char nc = text.charAt(j);
						if (nc == '}' || nc == ']' || nc == '/') {
							return true;
						}
					}
				}
			}
		}
		return false;
	}

	public static String normalizeStrictJsonString(final String text) {
		if (text == null || text.isEmpty()) {
			return text == null ? "" : text;
		}
		int n = text.length();
		int start = 0;
		while (start < n && text.charAt(start) == '\uFEFF') {
			start++;
		}
		StringBuilder sb = new StringBuilder(n - start + 8);
		boolean inStr = false;
		boolean esc = false;
		char rootOpen = 0;
		int depth = 0;
		for (int i = start; i < n; i++) {
			char c = text.charAt(i);
			if (inStr) {
				if (esc) {
					sb.append(c);
					esc = false;
				} else if (c == '\\') {
					sb.append(c);
					esc = true;
				} else if (c == '"') {
					sb.append(c);
					inStr = false;
				} else if (c < 0x20) {
					switch (c) {
						case '\n' -> sb.append("\\n");
						case '\r' -> sb.append("\\r");
						case '\t' -> sb.append("\\t");
						case '\b' -> sb.append("\\b");
						case '\f' -> sb.append("\\f");
						default -> {
							sb.append("\\u00");
							if (c < 0x10) {
								sb.append('0');
							}
							sb.append(Integer.toHexString(c));
						}
					}
				} else {
					sb.append(c);
				}
			} else {
				if (c == '"') {
					sb.append(c);
					inStr = true;
				} else if (c == '/' && i + 1 < n && text.charAt(i + 1) == '/') {
					i += 2;
					while (i < n && text.charAt(i) != '\n' && text.charAt(i) != '\r') {
						i++;
					}
					if (i < n) {
						sb.append(text.charAt(i));
					}
				} else if (c == '/' && i + 1 < n && text.charAt(i + 1) == '*') {
					i += 2;
					while (i + 1 < n && !(text.charAt(i) == '*' && text.charAt(i + 1) == '/')) {
						i++;
					}
					if (i + 1 < n) {
						i++;
					}
					sb.append(' ');
				} else if (c == ',') {
					int j = skipJsonWsAndComments(text, i + 1, n);
					if (j < n && (text.charAt(j) == '}' || text.charAt(j) == ']')) {
						// Drop trailing comma before closing bracket/brace.
					} else {
						sb.append(',');
					}
				} else if (c == '{' || c == '[') {
					if (rootOpen == 0) {
						rootOpen = c;
					}
					depth++;
					sb.append(c);
				} else if (c == '}' || c == ']') {
					sb.append(c);
					if (depth > 0) {
						depth--;
						if (depth == 0 && ((rootOpen == '{' && c == '}') || (rootOpen == '[' && c == ']'))) {
							// Trim any trailing stray characters/comments after balanced root container.
							break;
						}
					}
				} else {
					sb.append(c);
				}
			}
		}
		return sb.toString();
	}

	private static int skipJsonWsAndComments(final String text, int j, final int n) {
		while (j < n) {
			char c = text.charAt(j);
			if (c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\uFEFF') {
				j++;
			} else if (c == '/' && j + 1 < n && text.charAt(j + 1) == '/') {
				j += 2;
				while (j < n && text.charAt(j) != '\n' && text.charAt(j) != '\r') {
					j++;
				}
			} else if (c == '/' && j + 1 < n && text.charAt(j + 1) == '*') {
				j += 2;
				while (j + 1 < n && !(text.charAt(j) == '*' && text.charAt(j + 1) == '/')) {
					j++;
				}
				j = (j + 1 < n) ? (j + 2) : n;
			} else {
				break;
			}
		}
		return j;
	}

	private static byte[] sanitizeAssetEntryBytes(
			final String path,
			final byte[] rawData,
			final Set<String> knownPaths,
			final boolean sanitizeUnbakedMod) {
		return sanitizeAssetEntryBytes(path, rawData, knownPaths, sanitizeUnbakedMod, null, null);
	}

	private static byte[] sanitizeAssetEntryBytes(
			final String path,
			final byte[] rawData,
			final Set<String> knownPaths,
			final boolean sanitizeUnbakedMod,
			final byte[] companionPngBytes) {
		return sanitizeAssetEntryBytes(path, rawData, knownPaths, sanitizeUnbakedMod, companionPngBytes, null);
	}

	private static byte[] sanitizeAssetEntryBytes(
			final String path,
			final byte[] rawData,
			final Set<String> knownPaths,
			final boolean sanitizeUnbakedMod,
			final byte[] companionPngBytes,
			final SpecialItemFallbackContext fallbackCtx) {
		if (rawData == null || !isJsonLikePath(path)) {
			return rawData;
		}
		byte[] data = normalizeStrictJsonBytes(rawData);
		if (path.startsWith("assets/") && path.endsWith(".png.mcmeta")) {
			byte[] cleaned = sanitizeTextureMcmetaJson(data, companionPngBytes);
			return cleaned != null ? cleaned : data;
		}
		if (!sanitizeUnbakedMod || !path.endsWith(".json") || !path.startsWith("assets/")) {
			return data;
		}
		int nsEnd = path.indexOf('/', 7);
		if (nsEnd <= 7 || nsEnd + 1 >= path.length()) {
			return data;
		}
		String ns = path.substring(7, nsEnd);
		String rest = path.substring(nsEnd + 1);
		if (rest.startsWith("items/") && rest.length() > "items/.json".length()) {
			String itemPath = rest.substring(6, rest.length() - 5);
			byte[] cleaned = sanitizeItemDefinitionJson(data, ns, itemPath, knownPaths, fallbackCtx);
			return cleaned != null ? cleaned : data;
		}
		if (rest.startsWith("atlases/") && rest.length() > "atlases/.json".length()) {
			byte[] cleaned = sanitizeAtlasDefinitionJson(data);
			return cleaned != null ? cleaned : data;
		}
		if (rest.startsWith("models/") && rest.length() > "models/.json".length()) {
			String modelRel = rest.substring(7, rest.length() - 5);
			byte[] cleaned = sanitizeModelJson(data, ns, modelRel, knownPaths);
			return cleaned != null ? cleaned : data;
		}
		if (rest.startsWith("blockstates/") && rest.length() > "blockstates/.json".length()) {
			String blockPath = rest.substring(12, rest.length() - 5);
			byte[] cleaned = sanitizeBlockstateDefinitionJson(data, ns, blockPath, knownPaths);
			return cleaned != null ? cleaned : data;
		}
		if (rest.startsWith("lang/") && rest.length() > "lang/.json".length()) {
			return repairMissingCommasInFlatLangJson(repairSmartQuotesInFlatLangJson(data));
		}
		return data;
	}

	/**
	 * Repairs typographic smart-quote JSON delimiters ({@code U+201C}/{@code U+201D}) emitted outside
	 * ASCII {@code "..."} string literals in flat {@code assets/<ns>/lang/*.json} files (e.g.
	 * word-processor edits by translators), along with illegal {@code \“}/{@code \”} escapes inside
	 * strings. Returns {@code data} untouched (zero allocations) when no smart quotes appear outside
	 * ASCII strings (leaving typographic quotes inside valid {@code "..."} values intact).
	 */
	private static byte[] repairSmartQuotesInFlatLangJson(final byte[] data) {
		if (data == null || data.length < 6) {
			return data;
		}
		int len = data.length;
		boolean needsRepair = false;
		boolean inStr = false;
		boolean esc = false;
		for (int i = 0; i < len; i++) {
			int b = data[i] & 0xFF;
			if (inStr) {
				if (esc) {
					if (b == 0xE2 && i + 2 < len && (data[i + 1] & 0xFF) == 0x80
							&& ((data[i + 2] & 0xFF) == 0x9C || (data[i + 2] & 0xFF) == 0x9D)) {
						needsRepair = true;
						break;
					}
					esc = false;
				} else if (b == '\\') {
					esc = true;
				} else if (b == '"') {
					inStr = false;
				}
			} else if (b == '"') {
				inStr = true;
			} else if (b == 0xE2 && i + 2 < len && (data[i + 1] & 0xFF) == 0x80
					&& ((data[i + 2] & 0xFF) == 0x9C || (data[i + 2] & 0xFF) == 0x9D)) {
				needsRepair = true;
				break;
			}
		}
		if (!needsRepair) {
			return data;
		}
		String text = new String(data, StandardCharsets.UTF_8);
		int n = text.length();
		StringBuilder sb = new StringBuilder(n + 16);
		inStr = false;
		boolean inCurly = false;
		boolean curlyAfterColon = false;
		char lastDelim = 0;
		esc = false;
		for (int i = 0; i < n; i++) {
			char c = text.charAt(i);
			if (inStr) {
				if (esc) {
					sb.append((c == '\u201C' || c == '\u201D') ? '"' : c);
					esc = false;
				} else if (c == '\\') {
					sb.append(c);
					esc = true;
				} else if (c == '"') {
					sb.append(c);
					inStr = false;
					lastDelim = '"';
				} else {
					sb.append(c);
				}
			} else if (inCurly) {
				if (esc) {
					sb.append((c == '\u201C' || c == '\u201D') ? '"' : c);
					esc = false;
				} else if (c == '\\') {
					sb.append(c);
					esc = true;
				} else if (c == '\u201D' || c == '\u201C') {
					if (isCurlyStringClose(text, i + 1, n, curlyAfterColon)) {
						sb.append('"');
						inCurly = false;
						lastDelim = '"';
					} else {
						sb.append(c);
					}
				} else if (c == '"') {
					if (isCurlyStringClose(text, i + 1, n, curlyAfterColon)) {
						sb.append('"');
						inCurly = false;
						lastDelim = '"';
					} else {
						sb.append("\\\"");
					}
				} else {
					sb.append(c);
				}
			} else if (c == '"') {
				sb.append(c);
				inStr = true;
			} else if (c == '\u201C' || c == '\u201D') {
				sb.append('"');
				curlyAfterColon = (lastDelim == ':');
				inCurly = true;
			} else {
				if (c != ' ' && c != '\t' && c != '\r' && c != '\n') {
					lastDelim = c;
				}
				sb.append(c);
			}
		}
		return sb.toString().getBytes(StandardCharsets.UTF_8);
	}

	private static boolean isCurlyStringClose(
			final String text, int j, final int n, final boolean isValue) {
		boolean sawNewline = false;
		while (j < n) {
			char c = text.charAt(j);
			if (c == ' ' || c == '\t') {
				j++;
			} else if (c == '\r' || c == '\n') {
				sawNewline = true;
				j++;
			} else {
				if (c == ':') {
					return !isValue;
				}
				if (c == ',') {
					return isCommaEndingCurlyEntry(text, j + 1, n, isValue);
				}
				if (c == '}' || c == ']') {
					return isBraceEndingCurlyEntry(text, j + 1, n);
				}
				if (isValue && sawNewline && (c == '"' || c == '\u201C' || c == '\u201D')) {
					return isQuotedKeyBeforeColon(text, j, n);
				}
				return false;
			}
		}
		return false;
	}

	private static boolean isCommaEndingCurlyEntry(
			final String text, int k, final int n, final boolean isValue) {
		while (k < n) {
			char c = text.charAt(k);
			if (c == ' ' || c == '\t') {
				k++;
			} else {
				if (c == '\r' || c == '\n' || c == '}' || c == ']') {
					return true;
				}
				if (isValue) {
					return (c == '"' || c == '\u201C' || c == '\u201D')
						&& isQuotedKeyBeforeColon(text, k, n);
				}
				return c == '"' || c == '\u201C' || c == '\u201D'
					|| c == '{' || c == '[' || c == '-' || (c >= '0' && c <= '9')
					|| c == 't' || c == 'f' || c == 'n';
			}
		}
		return false;
	}

	private static boolean isQuotedKeyBeforeColon(final String text, final int start, final int n) {
		boolean esc = false;
		int k = start + 1;
		while (k < n) {
			char c = text.charAt(k);
			if (esc) {
				esc = false;
			} else if (c == '\\') {
				esc = true;
			} else if (c == '\r' || c == '\n') {
				return false;
			} else if (c == '"' || c == '\u201C' || c == '\u201D') {
				int m = k + 1;
				while (m < n && (text.charAt(m) == ' ' || text.charAt(m) == '\t')) {
					m++;
				}
				if (m >= n || text.charAt(m) != ':') {
					return false;
				}
				m++;
				while (m < n && (text.charAt(m) == ' ' || text.charAt(m) == '\t')) {
					m++;
				}
				if (m >= n) {
					return false;
				}
				char v = text.charAt(m);
				return v == '"' || v == '\u201C' || v == '\u201D';
			}
			k++;
		}
		return false;
	}

	private static boolean isBraceEndingCurlyEntry(final String text, int k, final int n) {
		while (k < n) {
			char c = text.charAt(k);
			if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
				k++;
			} else {
				return c == ',' || c == '}' || c == ']';
			}
		}
		return true;
	}

	/**
	 * Repairs missing trailing commas between adjacent {@code "key": "value"} lines in flat
	 * {@code assets/<ns>/lang/*.json} files (e.g. upstream translator typos). Strictly requires
	 * {@code depth == 1}, a value string directly preceded by {@code :}, a newline between the
	 * closing {@code "} and the next {@code "}, and a {@code :} immediately after that next string
	 * token so valid JSON and malformed single-line strings are never altered. Returns {@code data}
	 * untouched (zero allocations) on well-formed files.
	 */
	private static byte[] repairMissingCommasInFlatLangJson(final byte[] data) {
		if (data == null || data.length < 8) {
			return data;
		}
		int firstInsert = findNextMissingLangComma(data, 0);
		if (firstInsert < 0) {
			return data;
		}
		ByteArrayOutputStream out = new ByteArrayOutputStream(data.length + 8);
		int len = data.length;
		boolean inStr = false;
		boolean esc = false;
		int depth = 0;
		byte lastDelim = 0;
		byte strPrevDelim = 0;
		for (int i = 0; i < len; i++) {
			byte b = data[i];
			out.write(b);
			if (inStr) {
				if (esc) {
					esc = false;
				} else if (b == '\\') {
					esc = true;
				} else if (b == '"') {
					inStr = false;
					if (depth == 1 && strPrevDelim == ':' && isFollowedByNewlineJsonKey(data, i + 1, len)) {
						out.write(',');
						lastDelim = ',';
					} else {
						lastDelim = '"';
					}
				}
			} else {
				if (b == '"') {
					inStr = true;
					strPrevDelim = lastDelim;
				} else if (b == '{' || b == '[') {
					depth++;
					lastDelim = b;
				} else if (b == '}' || b == ']') {
					if (depth > 0) {
						depth--;
					}
					lastDelim = b;
				} else if (b != ' ' && b != '\t' && b != '\r' && b != '\n') {
					lastDelim = b;
				}
			}
		}
		return out.toByteArray();
	}

	private static int findNextMissingLangComma(final byte[] data, final int start) {
		int len = data.length;
		boolean inStr = false;
		boolean esc = false;
		int depth = 0;
		byte lastDelim = 0;
		byte strPrevDelim = 0;
		for (int i = start; i < len; i++) {
			byte b = data[i];
			if (inStr) {
				if (esc) {
					esc = false;
				} else if (b == '\\') {
					esc = true;
				} else if (b == '"') {
					inStr = false;
					if (depth == 1 && strPrevDelim == ':' && isFollowedByNewlineJsonKey(data, i + 1, len)) {
						return i;
					}
					lastDelim = '"';
				}
			} else {
				if (b == '"') {
					inStr = true;
					strPrevDelim = lastDelim;
				} else if (b == '{' || b == '[') {
					depth++;
					lastDelim = b;
				} else if (b == '}' || b == ']') {
					if (depth > 0) {
						depth--;
					}
					lastDelim = b;
				} else if (b != ' ' && b != '\t' && b != '\r' && b != '\n') {
					lastDelim = b;
				}
			}
		}
		return -1;
	}

	private static boolean isFollowedByNewlineJsonKey(final byte[] data, int j, final int len) {
		boolean sawNewline = false;
		while (j < len) {
			byte b = data[j];
			if (b == '\n' || b == '\r') {
				sawNewline = true;
				j++;
			} else if (b == ' ' || b == '\t') {
				j++;
			} else {
				break;
			}
		}
		if (!sawNewline || j >= len || data[j] != '"') {
			return false;
		}
		// Confirm the next line starts with a complete quoted string key followed by ':'.
		j++;
		boolean esc = false;
		while (j < len) {
			byte b = data[j];
			if (esc) {
				esc = false;
			} else if (b == '\\') {
				esc = true;
			} else if (b == '"') {
				j++;
				break;
			} else if (b == '\n' || b == '\r') {
				return false;
			}
			j++;
		}
		while (j < len) {
			byte b = data[j];
			if (b == ' ' || b == '\t' || b == '\r' || b == '\n') {
				j++;
			} else {
				return b == ':';
			}
		}
		return false;
	}

	private static boolean containsAsciiBytes(final byte[] haystack, final String needle) {
		int nLen = needle.length();
		int limit = haystack.length - nLen;
		if (limit < 0) {
			return false;
		}
		char first = needle.charAt(0);
		for (int i = 0; i <= limit; i++) {
			if ((haystack[i] & 0xFF) == first) {
				boolean match = true;
				for (int j = 1; j < nLen; j++) {
					if ((haystack[i + j] & 0xFF) != needle.charAt(j)) {
						match = false;
						break;
					}
				}
				if (match) {
					return true;
				}
			}
		}
		return false;
	}

	private static boolean isValidConcreteTextureId(final String s) {
		if (s == null || s.length() < 3 || s.startsWith("#")) {
			return false;
		}
		int slash = s.indexOf('/');
		if (slash <= 0 || slash >= s.length() - 1) {
			return false;
		}
		int colon = s.indexOf(':');
		if (colon == 0 || (colon > 0 && colon > slash)) {
			return false;
		}
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
					|| c == '_' || c == '-' || c == '.' || c == '/' || (c == ':' && i == colon))) {
				return false;
			}
		}
		return true;
	}

	private static String pickTextureFromMap(final Map<?, ?> texMap) {
		if (texMap == null || texMap.isEmpty()) {
			return null;
		}
		String[] preferred = { "particle", "all", "front", "top", "side", "bottom", "0", "layer0" };
		for (String pk : preferred) {
			Object v = texMap.get(pk);
			if (v instanceof String s && isValidConcreteTextureId(s)) {
				return s;
			}
		}
		for (Object v : texMap.values()) {
			if (v instanceof String s && isValidConcreteTextureId(s)) {
				return s;
			}
		}
		return null;
	}

	private static String findNestedConcreteTexture(final Object node, final int depth) {
		if (node == null || depth > 5) {
			return null;
		}
		if (node instanceof Map<?, ?> map) {
			Object texObj = map.get("textures");
			if (texObj instanceof Map<?, ?> tm) {
				String hit = pickTextureFromMap(tm);
				if (hit != null) {
					return hit;
				}
			}
			Object partObj = map.get("particle");
			if (partObj instanceof String ps && isValidConcreteTextureId(ps)) {
				return ps;
			}
			for (Map.Entry<?, ?> e : map.entrySet()) {
				String k = asString(e.getKey());
				if ("textures".equals(k)) {
					continue;
				}
				String hit = findNestedConcreteTexture(e.getValue(), depth + 1);
				if (hit != null) {
					return hit;
				}
			}
		} else if (node instanceof List<?> list) {
			for (Object item : list) {
				String hit = findNestedConcreteTexture(item, depth + 1);
				if (hit != null) {
					return hit;
				}
			}
		}
		return null;
	}

	private static boolean isPngHeader(final byte[] b) {
		return b != null && b.length >= 24
			&& (b[0] & 0xFF) == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47
			&& b[4] == 0x0D && b[5] == 0x0A && b[6] == 0x1A && b[7] == 0x0A;
	}

	private static int readBeInt(final byte[] b, final int off) {
		return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
			| ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
	}

	@SuppressWarnings("unchecked")
	private static byte[] sanitizeTextureMcmetaJson(final byte[] data, final byte[] companionPngBytes) {
		if (!containsAsciiBytes(data, "\"animation\"")) {
			return null;
		}
		if (!containsAsciiBytes(data, "\"width\"") && !containsAsciiBytes(data, "\"height\"")
				&& !containsAsciiBytes(data, "\"frametime\"") && !containsAsciiBytes(data, "\"frames\"")) {
			return null;
		}
		Object parsed = parseJson(new String(data, StandardCharsets.UTF_8));
		if (!(parsed instanceof Map<?, ?> rawRoot)) {
			return null;
		}
		Map<String, Object> root = (Map<String, Object>) rawRoot;
		if (!(root.get("animation") instanceof Map<?, ?> rawAnim)) {
			return null;
		}
		Map<String, Object> anim = (Map<String, Object>) rawAnim;
		int pngW = 0;
		int pngH = 0;
		if (isPngHeader(companionPngBytes)) {
			pngW = readBeInt(companionPngBytes, 16);
			pngH = readBeInt(companionPngBytes, 20);
		}
		boolean changed = false;
		if (anim.get("width") instanceof Number wn) {
			int w = wn.intValue();
			if (w <= 0 || (pngW > 0 && (w > pngW || (pngW % w) != 0))) {
				anim.remove("width");
				changed = true;
			}
		}
		if (anim.get("height") instanceof Number hn) {
			int h = hn.intValue();
			if (h <= 0 || (pngH > 0 && (h > pngH || (pngH % h) != 0))) {
				anim.remove("height");
				changed = true;
			}
		}
		if (anim.get("frametime") instanceof Number fn && fn.intValue() < 1) {
			anim.put("frametime", Integer.valueOf(1));
			changed = true;
		}
		if (anim.get("frames") instanceof List<?> rawFrames) {
			List<Object> frames = (List<Object>) rawFrames;
			Iterator<Object> it = frames.iterator();
			while (it.hasNext()) {
				Object f = it.next();
				if (f instanceof Map<?, ?> rawFm) {
					Map<String, Object> fm = (Map<String, Object>) rawFm;
					if (fm.get("index") instanceof Number idxN && idxN.intValue() < 0) {
						it.remove();
						changed = true;
						continue;
					}
					if (fm.get("time") instanceof Number tN && tN.intValue() < 1) {
						fm.put("time", Integer.valueOf(1));
						changed = true;
					}
				} else if (f instanceof Number idxN && idxN.intValue() < 0) {
					it.remove();
					changed = true;
				}
			}
			// SpriteContents treats Optional.of(List.of()) differently from Optional.empty(),
			// leaving animatedTexture=null on multi-frame sprite sheets and breaking atlas upload.
			if (frames.isEmpty()) {
				anim.remove("frames");
				changed = true;
			}
		}
		return changed ? writeJson(root).getBytes(StandardCharsets.UTF_8) : null;
	}

	private static boolean isValidMcNamespaceChar(final int c) {
		return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-';
	}

	private static boolean isValidMcPathChar(final int c) {
		return isValidMcNamespaceChar(c) || c == '/';
	}

	private static boolean isValidMcTextureIdentifier(final String s) {
		if (s == null || s.isEmpty() || s.charAt(s.length() - 1) == '/') {
			return false;
		}
		int colon = s.indexOf(':');
		if (colon == 0 || colon == s.length() - 1) {
			return false;
		}
		int pathStart = 0;
		if (colon > 0) {
			for (int i = 0; i < colon; i++) {
				if (!isValidMcNamespaceChar(s.charAt(i))) {
					return false;
				}
			}
			pathStart = colon + 1;
		}
		for (int i = pathStart; i < s.length(); i++) {
			if (!isValidMcPathChar(s.charAt(i))) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Sanitizes an invalid concrete texture {@code Identifier} string inside a model JSON's
	 * {@code "textures"} map (lowercasing uppercase ASCII like {@code "POTATO1"} -&gt; {@code "potato1"},
	 * normalizing backslashes/spaces, and stripping non-{@code [a-z0-9/._-]} characters) while leaving
	 * {@code #var} texture variable references untouched. Returns {@code null} when the resulting path
	 * is empty or ends with {@code '/'} (e.g. stray Blockbench/MCreator {@code "ns:block/"}).
	 */
	private static String sanitizeModelTextureRef(final String raw) {
		if (raw == null || raw.startsWith("#")) {
			return raw;
		}
		if (isValidMcTextureIdentifier(raw)) {
			return raw;
		}
		String trimmed = raw.trim().toLowerCase(Locale.ROOT).replace('\\', '/');
		if (trimmed.isEmpty()) {
			return null;
		}
		int colon = trimmed.indexOf(':');
		String rawNs = colon >= 0 ? trimmed.substring(0, colon) : "";
		String rawPath = colon >= 0 ? trimmed.substring(colon + 1) : trimmed;
		StringBuilder nsOut = new StringBuilder(rawNs.length());
		for (int i = 0; i < rawNs.length(); i++) {
			char c = rawNs.charAt(i);
			if (c == ' ') {
				nsOut.append('_');
			} else if (isValidMcNamespaceChar(c)) {
				nsOut.append(c);
			}
		}
		StringBuilder pathOut = new StringBuilder(rawPath.length());
		for (int i = 0; i < rawPath.length(); i++) {
			char c = rawPath.charAt(i);
			if (c == ' ') {
				pathOut.append('_');
			} else if (isValidMcPathChar(c)) {
				if (c == '/' && (pathOut.length() == 0 || pathOut.charAt(pathOut.length() - 1) == '/')) {
					continue;
				}
				pathOut.append(c);
			}
		}
		if (pathOut.length() == 0 || pathOut.charAt(pathOut.length() - 1) == '/') {
			return null;
		}
		return nsOut.length() > 0 ? (nsOut + ":" + pathOut) : pathOut.toString();
	}

	@SuppressWarnings("unchecked")
	private static boolean sanitizeModelTextureMap(final Map<String, Object> textures) {
		boolean changed = false;
		Iterator<Map.Entry<String, Object>> it = textures.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<String, Object> e = it.next();
			Object val = e.getValue();
			if (val instanceof String s) {
				if (s.startsWith("#")) {
					continue;
				}
				String cleaned = sanitizeModelTextureRef(s);
				if (cleaned == null) {
					it.remove();
					changed = true;
				} else if (!cleaned.equals(s)) {
					e.setValue(cleaned);
					changed = true;
				}
			} else if (val instanceof Map<?, ?> rawSub && rawSub.get("sprite") instanceof String sp) {
				if (sp.startsWith("#")) {
					continue;
				}
				String cleaned = sanitizeModelTextureRef(sp);
				if (cleaned == null) {
					it.remove();
					changed = true;
				} else if (!cleaned.equals(sp)) {
					((Map<String, Object>) rawSub).put("sprite", cleaned);
					changed = true;
				}
			}
		}
		return changed;
	}

	/** Zero-allocation fast-path scan for top-level {@code "textures": { ... }} entries violating MC Identifier rules. */
	private static boolean maybeHasInvalidModelTextureRef(final byte[] data) {
		int len = data.length;
		boolean inStr = false;
		boolean esc = false;
		int depth = 0;
		for (int i = 0; i < len; i++) {
			int b = data[i] & 0xFF;
			if (inStr) {
				if (esc) {
					esc = false;
				} else if (b == '\\') {
					esc = true;
				} else if (b == '"') {
					inStr = false;
				}
				continue;
			}
			if (b == '"') {
				if (depth == 1 && i + 10 <= len
						&& data[i + 1] == 't' && data[i + 2] == 'e' && data[i + 3] == 'x'
						&& data[i + 4] == 't' && data[i + 5] == 'u' && data[i + 6] == 'r'
						&& data[i + 7] == 'e' && data[i + 8] == 's' && data[i + 9] == '"') {
					int j = i + 10;
					while (j < len && (data[j] == ' ' || data[j] == '\t' || data[j] == '\r' || data[j] == '\n')) {
						j++;
					}
					if (j < len && data[j] == ':') {
						j++;
						while (j < len && (data[j] == ' ' || data[j] == '\t' || data[j] == '\r' || data[j] == '\n')) {
							j++;
						}
						if (j < len && data[j] == '{') {
							return scanTexturesObjectForInvalidRef(data, j + 1, len);
						}
					}
				}
				inStr = true;
			} else if (b == '{' || b == '[') {
				depth++;
			} else if (b == '}' || b == ']') {
				if (depth > 0) {
					depth--;
				}
			}
		}
		return false;
	}

	private static boolean scanTexturesObjectForInvalidRef(final byte[] data, int i, final int len) {
		int tDepth = 1;
		int lastDelim = '{';
		while (i < len && tDepth > 0) {
			int b = data[i] & 0xFF;
			if (b == '"') {
				boolean isValue = (lastDelim == ':');
				i++;
				int valStart = i;
				int colons = 0;
				int lastByte = -1;
				boolean isRef = (i < len && data[i] == '#');
				boolean bad = false;
				boolean esc = false;
				while (i < len) {
					int sb = data[i] & 0xFF;
					if (esc) {
						esc = false;
						if (isValue && !isRef) {
							bad = true;
						}
					} else if (sb == '\\') {
						esc = true;
						if (isValue && !isRef) {
							bad = true;
						}
					} else if (sb == '"') {
						break;
					} else if (isValue && !isRef) {
						if (sb == ':') {
							colons++;
							if (colons > 1 || i == valStart) {
								bad = true;
							}
						} else if (!isValidMcPathChar(sb)) {
							bad = true;
						}
						lastByte = sb;
					}
					i++;
				}
				if (isValue && !isRef) {
					if (bad || i == valStart || lastByte == '/' || lastByte == ':') {
						return true;
					}
					if (colons == 1) {
						for (int k = valStart; k < i && data[k] != ':'; k++) {
							if (!isValidMcNamespaceChar(data[k] & 0xFF)) {
								return true;
							}
						}
					}
				}
				lastDelim = '"';
			} else if (b == '{' || b == '[') {
				tDepth++;
				lastDelim = b;
			} else if (b == '}' || b == ']') {
				tDepth--;
				lastDelim = b;
			} else if (b != ' ' && b != '\t' && b != '\r' && b != '\n') {
				lastDelim = b;
			}
			i++;
		}
		return false;
	}

	@SuppressWarnings("unchecked")
	private static byte[] sanitizeModelJson(
			final byte[] data, final String ns, final String modelRel, final Set<String> knownPaths) {
		boolean maybeCustomLoader = containsAsciiBytes(data, "\"fabric:type\"")
			|| containsAsciiBytes(data, "\"loader\"")
			|| containsAsciiBytes(data, "\"neoforge:loader\"")
			|| containsAsciiBytes(data, "\"forge:loader\"");
		boolean maybeForgeBucketParent = containsAsciiBytes(data, "forge:item/bucket")
			|| containsAsciiBytes(data, "neoforge:item/bucket");
		boolean hasTexturesKey = containsAsciiBytes(data, "\"textures\"");
		boolean maybeStandaloneBlockNoParticle = modelRel.startsWith("block/")
			&& hasTexturesKey
			&& !containsAsciiBytes(data, "\"particle\"");
		boolean maybeParticleOnlyBlock = modelRel.startsWith("block/")
			&& hasTexturesKey
			&& !containsAsciiBytes(data, "\"parent\"")
			&& !containsAsciiBytes(data, "\"elements\"");
		boolean maybeInvalidTexRef = hasTexturesKey && maybeHasInvalidModelTextureRef(data);
		if (!maybeCustomLoader && !maybeForgeBucketParent && !maybeStandaloneBlockNoParticle && !maybeParticleOnlyBlock && !maybeInvalidTexRef) {
			return null;
		}
		Object parsed = parseJson(new String(data, StandardCharsets.UTF_8));
		if (!(parsed instanceof Map<?, ?> rawRoot)) {
			return null;
		}
		Map<String, Object> root = (Map<String, Object>) rawRoot;
		String loader = maybeCustomLoader ? firstNonEmptyString(
			root.get("fabric:type"), root.get("loader"), root.get("neoforge:loader"), root.get("forge:loader")) : null;
		boolean isCustomLoader = loader != null && isNonVanillaCodecId(loader);
		Map<String, Object> textures = (root.get("textures") instanceof Map<?, ?> tm)
			? (Map<String, Object>) tm : null;
		boolean texChanged = maybeInvalidTexRef && textures != null && sanitizeModelTextureMap(textures);
		if (maybeForgeBucketParent) {
			String rawParent = firstNonEmptyString(root.get("parent"));
			if (rawParent != null) {
				String lowParent = rawParent.trim().toLowerCase(Locale.ROOT);
				if ("forge:item/bucket".equals(lowParent) || "neoforge:item/bucket".equals(lowParent)
						|| "forge:item/bucket_drip".equals(lowParent) || "neoforge:item/bucket_drip".equals(lowParent)) {
					root.put("parent", "minecraft:item/generated");
					if (textures == null) {
						textures = new LinkedHashMap<>();
						root.put("textures", textures);
					}
					Object existingLayer0 = textures.get("layer0");
					if (!(existingLayer0 instanceof String s0) || s0.trim().isEmpty()) {
						String ownItemTex = "assets/" + ns + "/textures/" + modelRel + ".png";
						if (knownPaths != null && knownPaths.contains(ownItemTex)) {
							textures.put("layer0", ns + ":" + modelRel);
						} else {
							textures.put("layer0", "minecraft:item/bucket");
						}
					}
					texChanged = true;
				}
			}
		}
		if (maybeParticleOnlyBlock && textures != null
				&& !root.containsKey("parent") && !root.containsKey("elements")) {
			Object pObj = textures.get("particle");
			if (pObj instanceof String ps && isValidConcreteTextureId(ps.trim())) {
				root.put("parent", "minecraft:block/cube_all");
				if (!textures.containsKey("all")) {
					textures.put("all", ps.trim());
				}
				texChanged = true;
			}
		}
		if (textures != null) {
			Object existingParticle = textures.get("particle");
			if (existingParticle instanceof String ep && !ep.trim().isEmpty()) {
				if (!ep.startsWith("#") || textures.containsKey(ep.substring(1))) {
					if (isCustomLoader && modelRel.startsWith("block/")
							&& !root.containsKey("parent") && !root.containsKey("elements")) {
						String concrete = !ep.startsWith("#") && isValidConcreteTextureId(ep.trim())
							? ep.trim()
							: pickTextureFromMap(textures);
						if (concrete != null) {
							root.put("parent", "minecraft:block/cube_all");
							if (!textures.containsKey("all")) {
								textures.put("all", concrete);
							}
							texChanged = true;
						}
					}
					return texChanged ? writeJson(root).getBytes(StandardCharsets.UTF_8) : null;
				}
			}
		}
		if (!isCustomLoader) {
			if (!maybeStandaloneBlockNoParticle || textures == null || textures.isEmpty()) {
				return texChanged ? writeJson(root).getBytes(StandardCharsets.UTF_8) : null;
			}
			String parent = firstNonEmptyString(root.get("parent"));
			boolean parentProvidesNoTextures = parent == null
				|| "block/block".equals(parent)
				|| "minecraft:block/block".equals(parent);
			if (!parentProvidesNoTextures) {
				return texChanged ? writeJson(root).getBytes(StandardCharsets.UTF_8) : null;
			}
			String found = pickTextureFromMap(textures);
			if (found == null) {
				return texChanged ? writeJson(root).getBytes(StandardCharsets.UTF_8) : null;
			}
			textures.put("particle", found);
			return writeJson(root).getBytes(StandardCharsets.UTF_8);
		}
		String found = null;
		Object topParticle = root.get("particle");
		if (topParticle instanceof String tp && isValidConcreteTextureId(tp.trim())) {
			found = tp.trim();
		}
		if (found == null && textures != null) {
			found = pickTextureFromMap(textures);
		}
		if (found == null) {
			for (Map.Entry<String, Object> e : root.entrySet()) {
				String k = asString(e.getKey());
				if ("fabric:type".equals(k) || "loader".equals(k) || "neoforge:loader".equals(k)
						|| "forge:loader".equals(k) || "parent".equals(k) || "render_type".equals(k)
						|| "credit".equals(k) || "gui_light".equals(k) || "particle".equals(k)) {
					continue;
				}
				if (e.getValue() instanceof String s && isValidConcreteTextureId(s.trim())) {
					found = s.trim();
					break;
				}
			}
		}
		if (found == null) {
			found = findNestedConcreteTexture(root, 0);
		}
		if (found == null && knownPaths != null
				&& knownPaths.contains("assets/" + ns + "/textures/" + modelRel + ".png")) {
			found = ns + ":" + modelRel;
		}
		if (found == null) {
			return texChanged ? writeJson(root).getBytes(StandardCharsets.UTF_8) : null;
		}
		if (textures == null) {
			textures = new LinkedHashMap<>();
			root.put("textures", textures);
		}
		textures.put("particle", found);
		if (modelRel.startsWith("block/") && !root.containsKey("parent") && !root.containsKey("elements")) {
			root.put("parent", "minecraft:block/cube_all");
			if (!textures.containsKey("all")) {
				textures.put("all", found);
			}
		}
		return writeJson(root).getBytes(StandardCharsets.UTF_8);
	}

	private static boolean isValidBlockModelRef(final String s) {
		return isValidConcreteTextureId(s) && (s.startsWith("block/") || s.contains(":block/"));
	}

	private static boolean isKnownOrVanillaModelRef(final String ref, final Set<String> knownPaths) {
		int colon = ref.indexOf(':');
		if (colon < 0 || "minecraft".equals(ref.substring(0, colon))) {
			return true;
		}
		if (knownPaths == null) {
			return false;
		}
		String refNs = ref.substring(0, colon);
		String refPath = ref.substring(colon + 1);
		return knownPaths.contains("assets/" + refNs + "/models/" + refPath + ".json");
	}

	private static void copyVanillaVariantFields(final Map<?, ?> src, final Map<String, Object> dst) {
		if (src == null) {
			return;
		}
		String[] keys = { "x", "y", "z", "uvlock", "weight" };
		for (String k : keys) {
			if (!dst.containsKey(k) && src.containsKey(k) && src.get(k) != null) {
				dst.put(k, src.get(k));
			}
		}
	}

	@SuppressWarnings("unchecked")
	private static Object sanitizeBlockstateApplyNode(
			final Object node, final String fallbackModelId, final Set<String> knownPaths, final boolean[] changed) {
		if (node instanceof List<?> rawList) {
			List<Object> list = (List<Object>) rawList;
			for (int i = 0; i < list.size(); i++) {
				list.set(i, sanitizeBlockstateApplyNode(list.get(i), fallbackModelId, knownPaths, changed));
			}
			return list;
		}
		if (!(node instanceof Map<?, ?> rawMap)) {
			return node;
		}
		String customType = firstNonEmptyString(
			rawMap.get("type"), rawMap.get("fabric:type"),
			rawMap.get("loader"), rawMap.get("neoforge:loader"), rawMap.get("forge:loader"));
		if (customType == null || !isNonVanillaCodecId(customType)) {
			return node;
		}
		changed[0] = true;
		Map<?, ?> stateMap = (rawMap.get("state") instanceof Map<?, ?> sm) ? sm : null;
		Map<String, Object> clean = new LinkedHashMap<>();
		if (rawMap.get("model") instanceof String ms && !ms.trim().isEmpty()) {
			clean.put("model", ms.trim());
			copyVanillaVariantFields(stateMap, clean);
			copyVanillaVariantFields(rawMap, clean);
			return clean;
		}
		Map<?, ?> nestedHit = null;
		String[] preferredMaps = { "model", "base", "frame", "box", "knot", "overlay" };
		for (String pk : preferredMaps) {
			Object sub = rawMap.get(pk);
			if (sub instanceof Map<?, ?> sm && sm.get("model") instanceof String ms && !ms.trim().isEmpty()) {
				nestedHit = sm;
				break;
			}
		}
		if (nestedHit == null) {
			for (Object sub : rawMap.values()) {
				if (sub instanceof Map<?, ?> sm && sm.get("model") instanceof String ms && !ms.trim().isEmpty()) {
					nestedHit = sm;
					break;
				}
			}
		}
		if (nestedHit != null) {
			clean.put("model", ((String) nestedHit.get("model")).trim());
			copyVanillaVariantFields(nestedHit, clean);
			copyVanillaVariantFields(stateMap, clean);
			copyVanillaVariantFields(rawMap, clean);
			return clean;
		}
		String directRef = null;
		String firstAnyRef = null;
		String[] preferredStrings = { "unopened", "stage_0", "base", "vanilla", "opened", "closed", "default", "overlay" };
		for (String pk : preferredStrings) {
			if (rawMap.get(pk) instanceof String s) {
				String t = s.trim();
				if (isValidBlockModelRef(t)) {
					if (isKnownOrVanillaModelRef(t, knownPaths)) {
						directRef = t;
						break;
					}
					if (firstAnyRef == null) {
						firstAnyRef = t;
					}
				}
			}
		}
		if (directRef == null) {
			for (Map.Entry<?, ?> e : rawMap.entrySet()) {
				String k = asString(e.getKey());
				if ("type".equals(k) || "fabric:type".equals(k) || "loader".equals(k)
						|| "neoforge:loader".equals(k) || "forge:loader".equals(k)) {
					continue;
				}
				if (e.getValue() instanceof String s) {
					String t = s.trim();
					if (isValidBlockModelRef(t)) {
						if (isKnownOrVanillaModelRef(t, knownPaths)) {
							directRef = t;
							break;
						}
						if (firstAnyRef == null) {
							firstAnyRef = t;
						}
					}
				}
			}
		}
		clean.put("model", directRef != null ? directRef : (firstAnyRef != null ? firstAnyRef : fallbackModelId));
		copyVanillaVariantFields(stateMap, clean);
		copyVanillaVariantFields(rawMap, clean);
		return clean;
	}

	/**
	 * Necessary (zero-false-negative, zero-allocation) byte-level prefilter for
	 * {@link #exceedsInferredBlockStateCap}: since {@code max(2, k) <= 2^k} for all {@code k >= 1},
	 * {@code prod(max(2, k_i)) > MAX_INFERRED_BLOCK_STATES (2048 = 2^11)} implies
	 * {@code sum(k_i) >= 12}. Every distinct variant assignment contributes at least one
	 * {@code '='} byte and every multipart {@code "when"} condition value contributes at least one
	 * {@code ':'} or {@code '|'} byte.
	 */
	private static boolean maybeExceedsInferredBlockStates(
			final byte[] data, final boolean maybeHasMultipart) {
		if (data.length < 64) {
			return false;
		}
		boolean countColons = maybeHasMultipart && containsAsciiBytes(data, "\"when\"");
		int hits = 0;
		for (int i = 0; i < data.length; i++) {
			byte b = data[i];
			if (b == '=' || b == '|' || (countColons && b == ':')) {
				hits++;
				if (hits >= 12) {
					return true;
				}
			}
		}
		return false;
	}

	private static String extractModelFromApplyNode(final Object applyObj) {
		if (applyObj instanceof Map<?, ?> m) {
			if (m.get("model") instanceof String s) {
				String t = s.trim();
				return isValidConcreteTextureId(t) ? t : null;
			}
			return null;
		}
		if (applyObj instanceof List<?> list) {
			for (Object item : list) {
				String hit = extractModelFromApplyNode(item);
				if (hit != null) {
					return hit;
				}
			}
		}
		return null;
	}

	private static String pickFallbackBlockstateModel(
			final Map<String, Object> root, final Set<String> knownPaths, final String fallbackModelId) {
		String firstAny = null;
		if (root.get("variants") instanceof Map<?, ?> vars) {
			String defM = extractModelFromApplyNode(vars.get(""));
			if (defM != null) {
				if (isKnownOrVanillaModelRef(defM, knownPaths)) {
					return defM;
				}
				firstAny = defM;
			}
			for (Object val : vars.values()) {
				String m = extractModelFromApplyNode(val);
				if (m != null) {
					if (isKnownOrVanillaModelRef(m, knownPaths)) {
						return m;
					}
					if (firstAny == null) {
						firstAny = m;
					}
				}
			}
		}
		if (root.get("multipart") instanceof List<?> mpList) {
			for (int pass = 0; pass < 2; pass++) {
				for (Object partObj : mpList) {
					if (!(partObj instanceof Map<?, ?> part)) {
						continue;
					}
					boolean hasWhen = part.get("when") != null;
					if ((pass == 0) == hasWhen) {
						continue;
					}
					String m = extractModelFromApplyNode(part.get("apply"));
					if (m != null) {
						if (isKnownOrVanillaModelRef(m, knownPaths)) {
							return m;
						}
						if (firstAny == null) {
							firstAny = m;
						}
					}
				}
			}
		}
		if (!"minecraft:block/air".equals(fallbackModelId)) {
			return fallbackModelId;
		}
		return firstAny != null ? firstAny : "minecraft:block/air";
	}

	@SuppressWarnings("unchecked")
	private static byte[] sanitizeBlockstateDefinitionJson(
			final byte[] data, final String ns, final String blockPath, final Set<String> knownPaths) {
		boolean maybeHasVariants = containsAsciiBytes(data, "\"variants\"");
		boolean maybeHasMultipart = containsAsciiBytes(data, "\"multipart\"");
		boolean checkStateCap = !"minecraft".equals(ns)
			&& (maybeHasVariants || maybeHasMultipart)
			&& maybeExceedsInferredBlockStates(data, maybeHasMultipart);
		if ((maybeHasVariants || maybeHasMultipart)
				&& !checkStateCap
				&& !containsAsciiBytes(data, "\"neoforge:definition_type\"")
				&& !containsAsciiBytes(data, "\"type\"") && !containsAsciiBytes(data, "\"fabric:type\"")
				&& !containsAsciiBytes(data, "\"loader\"") && !containsAsciiBytes(data, "\"neoforge:loader\"")
				&& !containsAsciiBytes(data, "\"forge:loader\"")) {
			return null;
		}
		Object parsed = parseJson(new String(data, StandardCharsets.UTF_8));
		if (!(parsed instanceof Map<?, ?> rawRoot) || rawRoot.containsKey("forge_marker")) {
			return null;
		}
		Map<String, Object> root = (Map<String, Object>) rawRoot;
		boolean hasVariants = root.get("variants") instanceof Map<?, ?>;
		boolean hasMultipart = root.get("multipart") instanceof List<?>;
		if (!hasVariants && !hasMultipart) {
			// NeoForge "neoforge:definition_type" or other custom blockstate definitions lacking both
			// "variants" and "multipart" throw JsonParseException in vanilla BlockModelDefinition.
			// Emit a minimal valid definition pointing at minecraft:block/air so we neither crash nor
			// reference unresolved legacy template models (e.g. {"all":"#txt"}).
			return "{\"variants\":{\"\":{\"model\":\"minecraft:block/air\"}}}".getBytes(StandardCharsets.UTF_8);
		}
		String fallbackModelId = (knownPaths != null
				&& knownPaths.contains("assets/" + ns + "/models/block/" + blockPath + ".json"))
			? (ns + ":block/" + blockPath)
			: "minecraft:block/air";
		boolean[] changed = new boolean[]{false};
		if (root.remove("neoforge:definition_type") != null) {
			changed[0] = true;
		}
		if (root.get("variants") instanceof Map<?, ?> rawVars) {
			Map<String, Object> vars = (Map<String, Object>) rawVars;
			for (Map.Entry<String, Object> e : vars.entrySet()) {
				e.setValue(sanitizeBlockstateApplyNode(e.getValue(), fallbackModelId, knownPaths, changed));
			}
			if (changed[0] && vars.isEmpty() && !hasMultipart) {
				Map<String, Object> defApply = new LinkedHashMap<>();
				defApply.put("model", "minecraft:block/air");
				vars.put("", defApply);
			}
		}
		if (root.get("multipart") instanceof List<?> mpList) {
			for (Object partObj : mpList) {
				if (partObj instanceof Map<?, ?> rawPart && rawPart.containsKey("apply")) {
					Map<String, Object> part = (Map<String, Object>) rawPart;
					part.put("apply", sanitizeBlockstateApplyNode(part.get("apply"), fallbackModelId, knownPaths, changed));
				}
			}
		}
		if (checkStateCap) {
			// Placeholder WebModBlocks skip inferred properties when the Cartesian state space
			// exceeds MAX_INFERRED_BLOCK_STATES (staying safely inside the 16-bit mesh snapshot
			// budget and avoiding multi-thousand-state allocations). Collapse the blockstate to
			// a single unconditional variant pointing at a valid model so BlockStateModelLoader
			// never fails with Unknown property or logs a missing-model warning.
			Map<String, Set<String>> inferred = new TreeMap<>();
			collectBlockstateProperties(root, inferred);
			if (exceedsInferredBlockStateCap(inferred)) {
				String chosenModel = pickFallbackBlockstateModel(root, knownPaths, fallbackModelId);
				Map<String, Object> defApply = new LinkedHashMap<>(1);
				defApply.put("model", chosenModel);
				Map<String, Object> singleVar = new LinkedHashMap<>(1);
				singleVar.put("", defApply);
				Map<String, Object> collapsed = new LinkedHashMap<>(1);
				collapsed.put("variants", singleVar);
				return writeJson(collapsed).getBytes(StandardCharsets.UTF_8);
			}
		}
		return changed[0] ? writeJson(root).getBytes(StandardCharsets.UTF_8) : null;
	}

	private static boolean isVanillaAllowlistedId(final String raw, final Set<String> allowlist) {
		if (raw == null || raw.isEmpty()) {
			return false;
		}
		int colon = raw.indexOf(':');
		String pathPart;
		if (colon < 0) {
			pathPart = raw;
		} else if ("minecraft".equals(raw.substring(0, colon))) {
			pathPart = raw.substring(colon + 1);
		} else {
			return false;
		}
		return allowlist.contains(pathPart);
	}

	private static String stripMinecraftPrefix(final String raw) {
		if (raw == null) {
			return "";
		}
		return raw.startsWith("minecraft:") ? raw.substring("minecraft:".length()) : raw;
	}

	private static Map<String, Object> makePlainItemModelNode(final String modelId) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("type", "minecraft:model");
		m.put("model", (modelId != null && !modelId.isEmpty()) ? modelId : "minecraft:item/generated");
		return m;
	}

	private static Map<String, Object> makeSpecialTransform(
			final double sx, final double sy, final double sz,
			final double tx, final double ty, final double tz) {
		Map<String, Object> t = new LinkedHashMap<>();
		t.put("left_rotation", Arrays.asList(0.0, 0.0, 0.0, 1.0));
		t.put("right_rotation", Arrays.asList(0.0, 0.0, 0.0, 1.0));
		t.put("scale", Arrays.asList(sx, sy, sz));
		t.put("translation", Arrays.asList(tx, ty, tz));
		return t;
	}

	/**
	 * Maps an unsupported custom {@code minecraft:special} renderer (whose {@code base} model
	 * typically has 0 geometry elements and only provides display transforms) to a matching
	 * vanilla MC 26.3 special model so custom shields/chests/tridents/banners/shulkers render
	 * visibly instead of as invisible/blank slots.
	 */
	private static Map<String, Object> makeFallbackSpecialItemModelNode(
			final String subType, final String subLoc, final String base, final String fallbackModelId) {
		String hint = ((subType == null ? "" : subType) + " "
			+ (subLoc == null ? "" : subLoc) + " "
			+ (base == null ? "" : base) + " "
			+ (fallbackModelId == null ? "" : fallbackModelId)).toLowerCase(Locale.ROOT);
		Map<String, Object> special = new LinkedHashMap<>();
		special.put("type", "minecraft:special");
		Map<String, Object> model = new LinkedHashMap<>();
		if (hint.contains("shield") || hint.contains("buckler") || hint.contains("pavese")
				|| hint.contains("pavise") || hint.contains("targe")) {
			special.put("base", "minecraft:item/shield");
			model.put("type", "minecraft:shield");
			special.put("model", model);
			special.put("transformation", makeSpecialTransform(1.0, -1.0, -1.0, 0.0, 0.0, 0.0));
			return special;
		}
		if (hint.contains("trident")) {
			special.put("base", "minecraft:item/trident_in_hand");
			model.put("type", "minecraft:trident");
			special.put("model", model);
			special.put("transformation", makeSpecialTransform(1.0, -1.0, -1.0, 0.0, 0.0, 0.0));
			return special;
		}
		if (hint.contains("banner")) {
			special.put("base", "minecraft:item/template_banner");
			model.put("type", "minecraft:banner");
			model.put("color", "white");
			special.put("model", model);
			special.put("transformation", makeSpecialTransform(0.6666667, -0.6666667, -0.6666667, 0.5, 0.0, 0.5));
			return special;
		}
		if (hint.contains("shulker")) {
			special.put("base", "minecraft:item/shulker_box");
			model.put("type", "minecraft:shulker_box");
			model.put("texture", "minecraft:shulker");
			special.put("model", model);
			special.put("transformation", makeSpecialTransform(0.9995, 0.9995, 0.9995, 0.5, 1.4995, 0.5));
			return special;
		}
		if (hint.contains("chest")) {
			special.put("base", "minecraft:item/chest");
			model.put("type", "minecraft:chest");
			model.put("texture", "minecraft:normal");
			special.put("model", model);
			return special;
		}
		return null;
	}

	@SuppressWarnings("unchecked")
	private static void sanitizeItemTintsInPlace(final Map<String, Object> node, final boolean[] changed) {
		Object tintsObj = node.get("tints");
		if (!(tintsObj instanceof List<?> rawTints)) {
			return;
		}
		List<Object> tints = (List<Object>) rawTints;
		int before = tints.size();
		tints.removeIf(item -> {
			if (!(item instanceof Map<?, ?> tm)) {
				return true;
			}
			String tType = asString(tm.get("type"));
			return !isVanillaAllowlistedId(tType, VANILLA_ITEM_TINT_TYPES);
		});
		if (tints.size() != before) {
			changed[0] = true;
			if (tints.isEmpty()) {
				node.remove("tints");
			}
		}
	}

	private static Map<?, ?> readModelJsonMapFromCtx(
			final String modelNs, final String modelPath, final SpecialItemFallbackContext ctx) {
		if (ctx == null || modelNs == null || modelPath == null) {
			return null;
		}
		String entryPath = "assets/" + modelNs + "/models/" + modelPath + ".json";
		LazyZipEntry entry = null;
		if (!ctx.matchingOverlayDirs.isEmpty()) {
			for (int i = ctx.matchingOverlayDirs.size() - 1; i >= 0; i--) {
				entry = ctx.entries.get(ctx.matchingOverlayDirs.get(i) + "/" + entryPath);
				if (entry != null) {
					break;
				}
			}
		}
		if (entry == null) {
			entry = ctx.entries.get(entryPath);
		}
		if (entry == null) {
			return null;
		}
		byte[] raw = readLazyEntry(ctx.archiveBytes, entry);
		if (raw == null || raw.length < 2) {
			return null;
		}
		Object parsed = parseJson(new String(normalizeStrictJsonBytes(raw), StandardCharsets.UTF_8));
		return (parsed instanceof Map<?, ?> m) ? m : null;
	}

	private static boolean isNonGeometricVanillaModel(final String vanillaModelPath) {
		String low = vanillaModelPath.toLowerCase(Locale.ROOT);
		return "builtin/entity".equals(low)
			|| "block/block".equals(low)
			|| "item/chest".equals(low)
			|| "item/shulker_box".equals(low)
			|| "item/shield".equals(low)
			|| "item/template_banner".equals(low)
			|| "item/trident_in_hand".equals(low);
	}

	/**
	 * Checks whether a model referenced as the {@code base} of an unsupported custom
	 * {@code minecraft:special} item resolves to real renderable geometry (either explicit
	 * {@code elements} or a geometric vanilla parent) rather than a removed {@code builtin/entity}
	 * or display-only zero-element template.
	 */
	private static boolean itemBaseModelHasRenderableGeometry(
			final String modelId, final String itemNs, final SpecialItemFallbackContext ctx) {
		if (modelId == null || modelId.isEmpty() || ctx == null) {
			return false;
		}
		String cur = modelId.trim();
		Set<String> visited = null;
		for (int depth = 0; depth < 6; depth++) {
			if (cur.isEmpty()) {
				return false;
			}
			int colon = cur.indexOf(':');
			String mNs = colon >= 0 ? cur.substring(0, colon) : "minecraft";
			String mPath = colon >= 0 ? cur.substring(colon + 1) : cur;
			String canon = mNs + ":" + mPath;
			if (visited != null && !visited.add(canon)) {
				return false;
			}
			if ("minecraft".equals(mNs)) {
				return !isNonGeometricVanillaModel(mPath);
			}
			Map<?, ?> modelMap = readModelJsonMapFromCtx(mNs, mPath, ctx);
			if (modelMap == null) {
				// Same-mod missing model cannot render; leave cross-mod dependency models untouched.
				return itemNs != null && !mNs.equals(itemNs);
			}
			if (modelMap.get("elements") instanceof List<?> elems && !elems.isEmpty()) {
				return true;
			}
			String parent = firstNonEmptyString(modelMap.get("parent"));
			if (parent == null) {
				return false;
			}
			if (visited == null) {
				visited = new HashSet<>();
				visited.add(canon);
			}
			cur = parent;
		}
		return false;
	}

	private static boolean isUsableTextureId(final String texId, final Set<String> knownPaths) {
		if (!isValidConcreteTextureId(texId)) {
			return false;
		}
		int colon = texId.indexOf(':');
		if (colon < 0 || "minecraft".equals(texId.substring(0, colon))) {
			return true;
		}
		if (knownPaths == null) {
			return false;
		}
		String tNs = texId.substring(0, colon);
		String tPath = texId.substring(colon + 1);
		return knownPaths.contains("assets/" + tNs + "/textures/" + tPath + ".png");
	}

	private static String pickUsableTextureFromModelMap(final Map<?, ?> modelMap, final Set<String> knownPaths) {
		if (modelMap == null) {
			return null;
		}
		Object texObj = modelMap.get("textures");
		if (!(texObj instanceof Map<?, ?> texMap) || texMap.isEmpty()) {
			return null;
		}
		String[] preferred = { "particle", "all", "front", "top", "side", "bottom", "0", "layer0" };
		for (String pk : preferred) {
			Object v = texMap.get(pk);
			if (v instanceof String s && isUsableTextureId(s.trim(), knownPaths)) {
				return s.trim();
			}
		}
		for (Object v : texMap.values()) {
			if (v instanceof String s && isUsableTextureId(s.trim(), knownPaths)) {
				return s.trim();
			}
		}
		return null;
	}

	private static boolean isItemTextureId(final String texId) {
		return texId != null && (texId.startsWith("item/") || texId.contains(":item/"));
	}

	/**
	 * Synthesizes a valid MC 26.3 fallback item model ({@code minecraft:block/cube_all} or
	 * {@code minecraft:item/generated}) for an unsupported custom {@code minecraft:special} item
	 * whose {@code base} model lacks geometry (e.g. {@code builtin/entity}), falling back to
	 * {@code minecraft:block/iron_block} when no usable texture exists in the archive.
	 */
	private static String synthesizeSpecialItemFallbackModel(
			final String ns,
			final String itemPath,
			final String candidateBase,
			final SpecialItemFallbackContext ctx) {
		String blockTex = null;
		String itemTex = null;
		if (ctx.knownPaths != null && ctx.knownPaths.contains("assets/" + ns + "/textures/block/" + itemPath + ".png")) {
			blockTex = ns + ":block/" + itemPath;
		}
		if (blockTex == null) {
			Map<?, ?> blockModel = readModelJsonMapFromCtx(ns, "block/" + itemPath, ctx);
			String found = pickUsableTextureFromModelMap(blockModel, ctx.knownPaths);
			if (found != null) {
				if (isItemTextureId(found)) {
					itemTex = found;
				} else {
					blockTex = found;
				}
			}
		}
		if (blockTex == null && candidateBase != null && !candidateBase.isEmpty()) {
			int colon = candidateBase.indexOf(':');
			if (colon > 0) {
				String bNs = candidateBase.substring(0, colon);
				String bPath = candidateBase.substring(colon + 1);
				if (!"minecraft".equals(bNs)) {
					Map<?, ?> baseModel = readModelJsonMapFromCtx(bNs, bPath, ctx);
					String found = pickUsableTextureFromModelMap(baseModel, ctx.knownPaths);
					if (found != null) {
						if (isItemTextureId(found)) {
							if (itemTex == null) {
								itemTex = found;
							}
						} else {
							blockTex = found;
						}
					}
				}
			}
		}
		if (blockTex == null && itemTex == null
				&& ctx.knownPaths != null && ctx.knownPaths.contains("assets/" + ns + "/textures/item/" + itemPath + ".png")) {
			itemTex = ns + ":item/" + itemPath;
		}
		if (blockTex == null && itemTex == null) {
			return "minecraft:block/iron_block";
		}
		String synthRel = itemPath + "_web_fallback";
		String synthPath = "assets/" + ns + "/models/item/" + synthRel + ".json";
		if (ctx.entries.containsKey(synthPath)) {
			synthRel = itemPath + "_mcweb_fallback";
			synthPath = "assets/" + ns + "/models/item/" + synthRel + ".json";
		}
		String json;
		if (blockTex != null) {
			json = "{\"parent\":\"minecraft:block/cube_all\",\"textures\":{\"all\":\""
				+ escapeJson(blockTex) + "\"}}";
		} else {
			json = "{\"parent\":\"minecraft:item/generated\",\"textures\":{\"layer0\":\""
				+ escapeJson(itemTex) + "\"}}";
		}
		ctx.putSynthetic(synthPath, json.getBytes(StandardCharsets.UTF_8));
		return ns + ":item/" + synthRel;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> sanitizeItemModelNode(
			final Object rawNode,
			final String fallbackModelId,
			final boolean[] changed,
			final String itemNs,
			final String itemPath,
			final SpecialItemFallbackContext fallbackCtx) {
		if (!(rawNode instanceof Map<?, ?> rawMap)) {
			changed[0] = true;
			return makePlainItemModelNode(fallbackModelId);
		}
		Map<String, Object> node = (Map<String, Object>) rawMap;
		String rawType = asString(node.get("type"));
		if (!isVanillaAllowlistedId(rawType, VANILLA_ITEM_MODEL_TYPES)) {
			changed[0] = true;
			String picked = firstNonEmptyString(node.get("model"), node.get("base"), node.get("flat_top_model"));
			Map<String, Object> repl = makePlainItemModelNode(picked != null ? picked : fallbackModelId);
			if (node.get("tints") instanceof List<?> rawTints) {
				repl.put("tints", new ArrayList<>(rawTints));
				sanitizeItemTintsInPlace(repl, changed);
			}
			return repl;
		}
		String shortType = stripMinecraftPrefix(rawType);
		if ("model".equals(shortType)) {
			sanitizeItemTintsInPlace(node, changed);
			return node;
		}
		if ("special".equals(shortType)) {
			Object subObj = node.get("model");
			String subType = (subObj instanceof Map<?, ?> sm) ? asString(sm.get("type")) : "";
			if (!isVanillaAllowlistedId(subType, VANILLA_SPECIAL_MODEL_TYPES)) {
				changed[0] = true;
				String base = firstNonEmptyString(node.get("base"));
				String subLoc = (subObj instanceof Map<?, ?> sm) ? asString(sm.get("location")) : "";
				Map<String, Object> fallbackSpecial = makeFallbackSpecialItemModelNode(subType, subLoc, base, fallbackModelId);
				if (fallbackSpecial != null) {
					return fallbackSpecial;
				}
				String candidateModel = base != null ? base : fallbackModelId;
				if (fallbackCtx != null
						&& itemNs != null && itemPath != null
						&& !itemBaseModelHasRenderableGeometry(candidateModel, itemNs, fallbackCtx)) {
					return makePlainItemModelNode(
						synthesizeSpecialItemFallbackModel(itemNs, itemPath, candidateModel, fallbackCtx));
				}
				return makePlainItemModelNode(candidateModel);
			}
			if ("head".equals(stripMinecraftPrefix(subType)) && subObj instanceof Map<?, ?> smRaw) {
				String kind = asString(smRaw.get("kind"));
				if (!kind.isEmpty() && !VANILLA_SKULL_TYPES.contains(kind)) {
					((Map<String, Object>) smRaw).put("kind", "player");
					changed[0] = true;
				}
			}
			return node;
		}
		if ("condition".equals(shortType)) {
			String prop = asString(node.get("property"));
			String shortProp = stripMinecraftPrefix(prop);
			boolean invalidProp = !isVanillaAllowlistedId(prop, VANILLA_CONDITIONAL_ITEM_PROPS);
			if (!invalidProp && ("has_component".equals(shortProp) || "component".equals(shortProp))) {
				String comp = asString(node.get("component"));
				if (!comp.isEmpty() && isNonVanillaCodecId(comp)) {
					invalidProp = true;
				}
			}
			if (invalidProp) {
				changed[0] = true;
				Object chosen = node.get("on_false") instanceof Map<?, ?> ? node.get("on_false") : node.get("on_true");
				return sanitizeItemModelNode(chosen, fallbackModelId, changed, itemNs, itemPath, fallbackCtx);
			}
			node.put("on_true", sanitizeItemModelNode(node.get("on_true"), fallbackModelId, changed, itemNs, itemPath, fallbackCtx));
			node.put("on_false", sanitizeItemModelNode(node.get("on_false"), fallbackModelId, changed, itemNs, itemPath, fallbackCtx));
			return node;
		}
		if ("range_dispatch".equals(shortType)) {
			String prop = asString(node.get("property"));
			if (!isVanillaAllowlistedId(prop, VANILLA_RANGE_ITEM_PROPS)) {
				changed[0] = true;
				Object chosen = node.get("fallback") instanceof Map<?, ?> ? node.get("fallback") : null;
				if (chosen == null && node.get("entries") instanceof List<?> entries && !entries.isEmpty()) {
					Object first = entries.get(0);
					if (first instanceof Map<?, ?> fm) {
						chosen = fm.get("model");
					}
				}
				return sanitizeItemModelNode(chosen, fallbackModelId, changed, itemNs, itemPath, fallbackCtx);
			}
			if (node.get("fallback") != null) {
				node.put("fallback", sanitizeItemModelNode(node.get("fallback"), fallbackModelId, changed, itemNs, itemPath, fallbackCtx));
			}
			if (node.get("entries") instanceof List<?> entries) {
				for (Object eo : entries) {
					if (eo instanceof Map<?, ?> emRaw) {
						Map<String, Object> em = (Map<String, Object>) emRaw;
						em.put("model", sanitizeItemModelNode(em.get("model"), fallbackModelId, changed, itemNs, itemPath, fallbackCtx));
					}
				}
			}
			return node;
		}
		if ("select".equals(shortType)) {
			String prop = asString(node.get("property"));
			String shortProp = stripMinecraftPrefix(prop);
			boolean invalidProp = !isVanillaAllowlistedId(prop, VANILLA_SELECT_ITEM_PROPS);
			if (!invalidProp && "component".equals(shortProp)) {
				String comp = asString(node.get("component"));
				if (!comp.isEmpty() && isNonVanillaCodecId(comp)) {
					invalidProp = true;
				}
			}
			if (invalidProp) {
				changed[0] = true;
				Object chosen = node.get("fallback") instanceof Map<?, ?> ? node.get("fallback") : null;
				if (chosen == null && node.get("cases") instanceof List<?> cases && !cases.isEmpty()) {
					Object first = cases.get(0);
					if (first instanceof Map<?, ?> cm) {
						chosen = cm.get("model");
					}
				}
				return sanitizeItemModelNode(chosen, fallbackModelId, changed, itemNs, itemPath, fallbackCtx);
			}
			if (node.get("fallback") != null) {
				node.put("fallback", sanitizeItemModelNode(node.get("fallback"), fallbackModelId, changed, itemNs, itemPath, fallbackCtx));
			}
			if (node.get("cases") instanceof List<?> cases) {
				for (Object co : cases) {
					if (co instanceof Map<?, ?> cmRaw) {
						Map<String, Object> cm = (Map<String, Object>) cmRaw;
						cm.put("model", sanitizeItemModelNode(cm.get("model"), fallbackModelId, changed, itemNs, itemPath, fallbackCtx));
					}
				}
			}
			return node;
		}
		if ("composite".equals(shortType)) {
			if (node.get("models") instanceof List<?> rawModels) {
				List<Object> models = (List<Object>) rawModels;
				for (int i = 0; i < models.size(); i++) {
					models.set(i, sanitizeItemModelNode(models.get(i), fallbackModelId, changed, itemNs, itemPath, fallbackCtx));
				}
			}
			return node;
		}
		return node;
	}

	private static String firstNonEmptyString(final Object... values) {
		for (Object v : values) {
			if (v instanceof String s) {
				String t = s.trim();
				if (!t.isEmpty()) {
					return t;
				}
			}
		}
		return null;
	}

	@SuppressWarnings("unchecked")
	private static byte[] sanitizeItemDefinitionJson(
			final byte[] data,
			final String ns,
			final String itemPath,
			final Set<String> knownPaths,
			final SpecialItemFallbackContext fallbackCtx) {
		Object parsed = parseJson(new String(data, StandardCharsets.UTF_8));
		if (!(parsed instanceof Map<?, ?> rawRoot)) {
			return null;
		}
		Map<String, Object> root = (Map<String, Object>) rawRoot;
		if (!root.containsKey("model")) {
			return null;
		}
		String fallbackModelId = "minecraft:item/generated";
		if (knownPaths != null) {
			if (knownPaths.contains("assets/" + ns + "/models/item/" + itemPath + ".json")) {
				fallbackModelId = ns + ":item/" + itemPath;
			} else if (knownPaths.contains("assets/" + ns + "/models/block/" + itemPath + ".json")) {
				fallbackModelId = ns + ":block/" + itemPath;
			}
		}
		boolean[] changed = new boolean[]{false};
		Map<String, Object> sanitized = sanitizeItemModelNode(
			root.get("model"), fallbackModelId, changed, ns, itemPath, fallbackCtx);
		if (!changed[0]) {
			return null;
		}
		root.put("model", sanitized);
		return writeJson(root).getBytes(StandardCharsets.UTF_8);
	}

	@SuppressWarnings("unchecked")
	private static byte[] sanitizeAtlasDefinitionJson(final byte[] data) {
		Object parsed = parseJson(new String(data, StandardCharsets.UTF_8));
		if (!(parsed instanceof Map<?, ?> rawRoot)) {
			return null;
		}
		Map<String, Object> root = (Map<String, Object>) rawRoot;
		Object sourcesObj = root.get("sources");
		if (!(sourcesObj instanceof List<?> rawSources)) {
			return null;
		}
		List<Object> sources = (List<Object>) rawSources;
		boolean changed = false;
		Iterator<Object> it = sources.iterator();
		while (it.hasNext()) {
			Object item = it.next();
			if (!(item instanceof Map<?, ?> rawSrc)) {
				continue;
			}
			Map<String, Object> src = (Map<String, Object>) rawSrc;
			String type = asString(src.get("type"));
			if (isVanillaAllowlistedId(type, VANILLA_SPRITE_SOURCE_TYPES)) {
				continue;
			}
			if (src.get("source") instanceof String && src.get("prefix") instanceof String) {
				Map<String, Object> lowered = new LinkedHashMap<>(3);
				lowered.put("type", "minecraft:directory");
				lowered.put("source", src.get("source"));
				lowered.put("prefix", src.get("prefix"));
				src.clear();
				src.putAll(lowered);
				changed = true;
			} else if (src.get("resource") instanceof String) {
				Map<String, Object> lowered = new LinkedHashMap<>(3);
				lowered.put("type", "minecraft:single");
				lowered.put("resource", src.get("resource"));
				if (src.get("sprite") instanceof String) {
					lowered.put("sprite", src.get("sprite"));
				}
				src.clear();
				src.putAll(lowered);
				changed = true;
			} else if (src.get("textures") instanceof List<?>
					&& src.get("palette_key") instanceof String
					&& src.get("permutations") instanceof Map<?, ?>) {
				src.put("type", "minecraft:paletted_permutations");
				changed = true;
			} else {
				it.remove();
				changed = true;
			}
		}
		return changed ? writeJson(root).getBytes(StandardCharsets.UTF_8) : null;
	}

	/**
	 * Generically scan {@code assets/<ns>/blockstates/<path>.json} (including up to depth-2 nested
	 * {@code META-INF/jars/*.jar}) and collect sorted property names and sorted values per block ID.
	 * Skips legacy {@code forge_marker} definitions and blocks whose Cartesian state space exceeds
	 * {@link #MAX_INFERRED_BLOCK_STATES}.
	 */
	public static void extractBlockstateProperties(
			final byte[] modArchive, final Map<String, Map<String, Set<String>>> outProps) {
		if (modArchive == null || outProps == null || !isZipMagic(modArchive)) {
			return;
		}
		int[] nestedCount = new int[]{0};
		extractBlockstatePropertiesRec(modArchive, outProps, nestedCount, 0);
	}

	private static void extractBlockstatePropertiesRec(
			final byte[] jarBytes,
			final Map<String, Map<String, Set<String>>> outProps,
			final int[] nestedCountRef,
			final int depth) {
		if (jarBytes == null || !isZipMagic(jarBytes) || depth > 2) {
			return;
		}
		Map<String, LazyZipEntry> rawEntries = indexZipSafe(jarBytes);
		if (rawEntries == null || rawEntries.isEmpty()) {
			return;
		}
		Map<String, LazyZipEntry> entries = depth == 0
			? stripRootPrefixLazy(rawEntries, detectOptionalSingleRoot(rawEntries.keySet()))
			: rawEntries;
		for (Map.Entry<String, LazyZipEntry> e : entries.entrySet()) {
			String p = e.getKey();
			if (p.startsWith("assets/") && p.endsWith(".json")) {
				int nsEnd = p.indexOf('/', 7);
				if (nsEnd > 7 && p.startsWith("/blockstates/", nsEnd)) {
					int nameStart = nsEnd + "/blockstates/".length();
					int nameEnd = p.length() - 5;
					if (nameEnd > nameStart) {
						byte[] data = readLazyEntry(jarBytes, e.getValue());
						if (data != null && data.length > 2) {
							String blockId = p.substring(7, nsEnd) + ":" + p.substring(nameStart, nameEnd);
							parseBlockstatePropertiesInto(blockId, data, outProps);
						}
					}
				}
			} else if (depth < 2) {
				String pLower = p.toLowerCase(Locale.ROOT);
				if (isNestedJarPath(pLower)) {
					nestedCountRef[0]++;
					if (nestedCountRef[0] <= MAX_NESTED_JARS) {
						byte[] subJar = readLazyEntry(jarBytes, e.getValue());
						if (subJar != null) {
							extractBlockstatePropertiesRec(subJar, outProps, nestedCountRef, depth + 1);
						}
					}
				}
			}
		}
	}

	private static void parseBlockstatePropertiesInto(
			final String blockId, final byte[] rawData, final Map<String, Map<String, Set<String>>> outProps) {
		Object parsed = parseJson(new String(normalizeStrictJsonBytes(rawData), StandardCharsets.UTF_8));
		if (!(parsed instanceof Map<?, ?> root) || root.containsKey("forge_marker")) {
			return;
		}
		Map<String, Set<String>> local = new TreeMap<>();
		collectBlockstateProperties(root, local);
		if (local.isEmpty() || exceedsInferredBlockStateCap(local)) {
			return;
		}
		Map<String, Set<String>> target = outProps.computeIfAbsent(blockId, k -> new TreeMap<>());
		for (Map.Entry<String, Set<String>> pe : local.entrySet()) {
			target.computeIfAbsent(pe.getKey(), k -> new TreeSet<>()).addAll(pe.getValue());
		}
	}

	private static void collectBlockstateProperties(
			final Map<?, ?> root, final Map<String, Set<String>> local) {
		Set<String> boolHintKeys = new HashSet<>();
		Object variantsObj = root.get("variants");
		if (variantsObj instanceof Map<?, ?> variants) {
			for (Object keyObj : variants.keySet()) {
				if (!(keyObj instanceof String rawKey)) {
					continue;
				}
				String trimmed = rawKey.trim();
				if (trimmed.isEmpty()) {
					continue;
				}
				String[] pairs = trimmed.split(",");
				for (String pair : pairs) {
					int eq = pair.indexOf('=');
					if (eq <= 0 || eq >= pair.length() - 1) {
						continue;
					}
					String pk = pair.substring(0, eq).trim();
					String pv = pair.substring(eq + 1).trim();
					if (isValidBlockstateToken(pk) && isValidBlockstateToken(pv)) {
						local.computeIfAbsent(pk, k -> new TreeSet<>()).add(pv);
					}
				}
			}
		}
		Object multipartObj = root.get("multipart");
		if (multipartObj instanceof List<?> multipart) {
			for (Object partObj : multipart) {
				if (partObj instanceof Map<?, ?> pm && pm.get("when") != null) {
					collectMultipartWhenProps(pm.get("when"), local, boolHintKeys);
				}
			}
		}
		// Ensure single-value boolean properties (e.g. multipart only matching "north": true) include both values.
		for (Map.Entry<String, Set<String>> pe : local.entrySet()) {
			Set<String> vals = pe.getValue();
			if (boolHintKeys.contains(pe.getKey())
					|| (vals.size() == 1 && (vals.contains("true") || vals.contains("false")))) {
				boolean allBool = true;
				for (String v : vals) {
					if (!"true".equals(v) && !"false".equals(v)) {
						allBool = false;
						break;
					}
				}
				if (allBool) {
					vals.add("false");
					vals.add("true");
				}
			}
		}
	}

	private static boolean exceedsInferredBlockStateCap(final Map<String, Set<String>> local) {
		long product = 1L;
		for (Set<String> vals : local.values()) {
			if (vals == null || vals.isEmpty()) {
				return false;
			}
			// Match WebModDynamicRegistry.buildInferredProperties() which pads single-value properties
			// to 2 values because MC 26.3 StateDefinition.Builder.validateProperty requires >= 2 values.
			product *= Math.max(2, vals.size());
			if (product > MAX_INFERRED_BLOCK_STATES) {
				return true;
			}
		}
		return false;
	}

	private static void collectMultipartWhenProps(
			final Object whenObj, final Map<String, Set<String>> out, final Set<String> boolHintKeys) {
		if (whenObj instanceof List<?> list) {
			for (Object item : list) {
				collectMultipartWhenProps(item, out, boolHintKeys);
			}
			return;
		}
		if (!(whenObj instanceof Map<?, ?> map)) {
			return;
		}
		for (Map.Entry<?, ?> e : map.entrySet()) {
			String k = asString(e.getKey()).trim();
			Object v = e.getValue();
			if (k.isEmpty() || v == null) {
				continue;
			}
			if ("AND".equalsIgnoreCase(k) || "OR".equalsIgnoreCase(k)) {
				collectMultipartWhenProps(v, out, boolHintKeys);
				continue;
			}
			if (!isValidBlockstateToken(k)) {
				continue;
			}
			String rawVal;
			if (v instanceof Boolean b) {
				boolHintKeys.add(k);
				rawVal = b.booleanValue() ? "true" : "false";
			} else if (v instanceof Number num) {
				double dv = num.doubleValue();
				rawVal = (dv == Math.rint(dv) && !Double.isInfinite(dv))
					? Long.toString((long) dv)
					: num.toString();
			} else if (v instanceof String s) {
				rawVal = s;
			} else {
				continue;
			}
			String[] alts = rawVal.split("\\|");
			for (String alt : alts) {
				String tok = alt.trim();
				if (tok.startsWith("!")) {
					tok = tok.substring(1).trim();
				}
				if (isValidBlockstateToken(tok)) {
					out.computeIfAbsent(k, x -> new TreeSet<>()).add(tok);
				}
			}
		}
	}

	private static boolean isValidBlockstateToken(final String s) {
		if (s == null || s.isEmpty() || s.length() > 64) {
			return false;
		}
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_')) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Fast O(1) Central-Directory extraction of a mod's PNG icon without inflating the rest of a
	 * large JAR (e.g. 133 MB Cobblemon JAR with 43K entries).
	 */
	public static byte[] extractIconPng(final byte[] archive, final String modId, final int maxIconBytes) {
		if (archive == null || archive.length < 22 || !isZipMagic(archive)) {
			return null;
		}
		int cap = maxIconBytes > 0 ? maxIconBytes : (2 * 1024 * 1024);
		Map<String, LazyZipEntry> entries = indexZipSafe(archive);
		if (entries == null || entries.isEmpty()) {
			return null;
		}
		String declaredIcon = null;
		LazyZipEntry fmj = findEntryIgnoreCase(entries, "fabric.mod.json");
		if (fmj != null && fmj.uncompSize <= 256 * 1024) {
			byte[] jsonBytes = readLazyEntry(archive, fmj);
			if (jsonBytes != null) {
				declaredIcon = parseIconPathFromFabricJsonBytes(jsonBytes);
			}
		}
		if (declaredIcon != null && !declaredIcon.isEmpty()) {
			byte[] png = readBoundedPngEntry(archive, findEntryIgnoreCase(entries, declaredIcon), cap);
			if (png != null) {
				return png;
			}
		}
		if (modId != null && !modId.isEmpty()) {
			byte[] png = readBoundedPngEntry(archive,
				findEntryIgnoreCase(entries, "assets/" + modId.toLowerCase(Locale.ROOT) + "/icon.png"), cap);
			if (png != null) {
				return png;
			}
		}
		byte[] rootIcon = readBoundedPngEntry(archive, findEntryIgnoreCase(entries, "icon.png"), cap);
		if (rootIcon != null) {
			return rootIcon;
		}
		byte[] packIcon = readBoundedPngEntry(archive, findEntryIgnoreCase(entries, "pack.png"), cap);
		if (packIcon != null) {
			return packIcon;
		}
		for (Map.Entry<String, LazyZipEntry> e : entries.entrySet()) {
			String low = e.getKey().toLowerCase(Locale.ROOT);
			if (low.startsWith("assets/") && low.endsWith("/icon.png")) {
				byte[] png = readBoundedPngEntry(archive, e.getValue(), cap);
				if (png != null) {
					return png;
				}
			}
		}
		return null;
	}

	private static LazyZipEntry findEntryIgnoreCase(final Map<String, LazyZipEntry> entries, final String target) {
		LazyZipEntry exact = entries.get(target);
		if (exact != null) {
			return exact;
		}
		for (Map.Entry<String, LazyZipEntry> e : entries.entrySet()) {
			if (e.getKey().equalsIgnoreCase(target)) {
				return e.getValue();
			}
		}
		return null;
	}

	private static byte[] readBoundedPngEntry(final byte[] archive, final LazyZipEntry entry, final int maxBytes) {
		if (entry == null || entry.uncompSize <= 8 || entry.uncompSize > maxBytes) {
			return null;
		}
		byte[] b = readLazyEntry(archive, entry);
		if (b == null || b.length < 8 || b.length > maxBytes) {
			return null;
		}
		if ((b[0] & 0xFF) == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47
				&& b[4] == 0x0D && b[5] == 0x0A && b[6] == 0x1A && b[7] == 0x0A) {
			return b;
		}
		return null;
	}

	private static String parseIconPathFromFabricJsonBytes(final byte[] jsonBytes) {
		Object parsed = parseJson(new String(jsonBytes, StandardCharsets.UTF_8));
		if (!(parsed instanceof Map<?, ?> root)) {
			return null;
		}
		Object iconObj = root.get("icon");
		if (iconObj instanceof String s) {
			String t = s.trim();
			while (t.startsWith("/")) {
				t = t.substring(1);
			}
			return t.isEmpty() ? null : t;
		}
		if (iconObj instanceof Map<?, ?> sizes) {
			String best = null;
			int bestScore = Integer.MAX_VALUE;
			for (Map.Entry<?, ?> e : sizes.entrySet()) {
				if (!(e.getValue() instanceof String rawVal)) {
					continue;
				}
				String p = rawVal.trim();
				while (p.startsWith("/")) {
					p = p.substring(1);
				}
				if (p.isEmpty()) {
					continue;
				}
				int sz = 64;
				try {
					sz = Integer.parseInt(String.valueOf(e.getKey()));
				} catch (NumberFormatException ignored) {
				}
				int score = Math.abs(sz - 64);
				if (score < bestScore) {
					bestScore = score;
					best = p;
				}
			}
			return best;
		}
		return null;
	}

	private static boolean isValidBlockStateNameId(final String s) {
		if (s == null || s.isEmpty()) {
			return false;
		}
		int colon = s.indexOf(':');
		if (colon == 0 || colon == s.length() - 1) {
			return false;
		}
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
					|| c == '_' || c == '-' || c == '.' || c == '/' || (c == ':' && i == colon))) {
				return false;
			}
		}
		return true;
	}

	private static Object deepCopyJsonValue(final Object v) {
		if (v instanceof Map<?, ?> m) {
			Map<String, Object> copy = new LinkedHashMap<>(m.size());
			for (Map.Entry<?, ?> e : m.entrySet()) {
				copy.put(asString(e.getKey()), deepCopyJsonValue(e.getValue()));
			}
			return copy;
		}
		if (v instanceof List<?> l) {
			List<Object> copy = new ArrayList<>(l.size());
			for (Object item : l) {
				copy.add(deepCopyJsonValue(item));
			}
			return copy;
		}
		return v;
	}

	@SuppressWarnings("unchecked")
	private static boolean normalizeLegacyWorldgenNodes(final Object node, final int depth) {
		if (node == null || depth > 48) {
			return false;
		}
		boolean changed = false;
		if (node instanceof Map<?, ?> rawMap) {
			Map<String, Object> m = (Map<String, Object>) rawMap;
			if (!m.containsKey("id") && m.get("Name") instanceof String nameStr
					&& (m.size() == 1 || (m.size() == 2 && m.get("Properties") instanceof Map<?, ?>))
					&& isValidBlockStateNameId(nameStr)) {
				Object props = m.remove("Properties");
				m.remove("Name");
				m.put("id", nameStr);
				if (props != null) {
					m.put("properties", props);
				}
				return true;
			}
			if (m.get("type") instanceof String typeStr) {
				String shortType = stripMinecraftPrefix(typeStr);
				if ("random_offset".equals(shortType)) {
					m.put("type", "minecraft:offset");
					Object xz = m.remove("xz_spread");
					Object y = m.remove("y_spread");
					if (!m.containsKey("x")) {
						m.put("x", xz != null ? xz : Integer.valueOf(0));
					}
					if (!m.containsKey("y")) {
						m.put("y", y != null ? y : Integer.valueOf(0));
					}
					if (!m.containsKey("z")) {
						m.put("z", xz != null ? deepCopyJsonValue(xz) : Integer.valueOf(0));
					}
					changed = true;
				}
				if (!m.containsKey("count") && (m.get("minCount") instanceof Number || m.get("maxCount") instanceof Number)) {
					Object minObj = m.remove("minCount");
					Object maxObj = m.remove("maxCount");
					int minC = (minObj instanceof Number n) ? Math.max(1, n.intValue())
						: Math.max(1, ((Number) maxObj).intValue());
					int maxC = (maxObj instanceof Number n) ? Math.max(1, n.intValue()) : minC;
					if (maxC < minC) {
						int tmp = minC;
						minC = maxC;
						maxC = tmp;
					}
					if (minC == maxC) {
						m.put("count", Integer.valueOf(minC));
					} else {
						Map<String, Object> uniform = new LinkedHashMap<>(3);
						uniform.put("type", "minecraft:uniform");
						uniform.put("min_inclusive", Integer.valueOf(minC));
						uniform.put("max_inclusive", Integer.valueOf(maxC));
						m.put("count", uniform);
					}
					changed = true;
				}
			}
			for (Object v : m.values()) {
				if (normalizeLegacyWorldgenNodes(v, depth + 1)) {
					changed = true;
				}
			}
		} else if (node instanceof List<?> list) {
			for (Object item : list) {
				if (normalizeLegacyWorldgenNodes(item, depth + 1)) {
					changed = true;
				}
			}
		}
		return changed;
	}

	@SuppressWarnings("unchecked")
	private static boolean normalizeLegacyEntityPredicateMap(final Map<String, Object> pred, final int depth) {
		if (pred == null || depth > 16) {
			return false;
		}
		boolean changed = false;
		if (pred.containsKey("type") && !pred.containsKey("entity_type")) {
			Object t = pred.remove("type");
			pred.put("entity_type", t);
			changed = true;
		}
		String[] nestedKeys = { "vehicle", "passenger", "targeted_entity" };
		for (String nk : nestedKeys) {
			if (pred.get(nk) instanceof Map<?, ?> sub) {
				if (normalizeLegacyEntityPredicateMap((Map<String, Object>) sub, depth + 1)) {
					changed = true;
				}
			}
		}
		return changed;
	}

	@SuppressWarnings("unchecked")
	private static boolean normalizeLegacyLootConditionMap(final Map<String, Object> cond, final int depth) {
		if (cond == null || depth > 24) {
			return false;
		}
		boolean changed = false;
		if (!cond.containsKey("type") && cond.get("condition") instanceof String cs && !cs.isEmpty()) {
			cond.remove("condition");
			cond.put("type", cs);
			changed = true;
		}
		String shortType = stripMinecraftPrefix(asString(cond.get("type")));
		if (("all_of".equals(shortType) || "any_of".equals(shortType))
				&& cond.get("terms") instanceof List<?> terms) {
			for (Object term : terms) {
				if (term instanceof Map<?, ?> tm) {
					if (normalizeLegacyLootConditionMap((Map<String, Object>) tm, depth + 1)) {
						changed = true;
					}
				}
			}
		} else if ("inverted".equals(shortType) && cond.get("term") instanceof Map<?, ?> tm) {
			if (normalizeLegacyLootConditionMap((Map<String, Object>) tm, depth + 1)) {
				changed = true;
			}
		} else if ("entity_properties".equals(shortType) && cond.get("predicate") instanceof Map<?, ?> pm) {
			if (normalizeLegacyEntityPredicateMap((Map<String, Object>) pm, depth + 1)) {
				changed = true;
			}
		}
		return changed;
	}

	private static boolean isLegacyConditionList(final List<?> list) {
		for (Object item : list) {
			if (!(item instanceof Map<?, ?> m)) {
				return false;
			}
			if (!(m.get("condition") instanceof String) && !(m.get("type") instanceof String)) {
				return false;
			}
		}
		return true;
	}

	@SuppressWarnings("unchecked")
	private static Object collapseLegacyConditionList(final List<?> rawList) {
		List<Object> normalized = new ArrayList<>(rawList.size());
		for (Object item : rawList) {
			Map<String, Object> cm = (Map<String, Object>) item;
			normalizeLegacyLootConditionMap(cm, 0);
			normalized.add(cm);
		}
		if (normalized.size() == 1) {
			return normalized.get(0);
		}
		Map<String, Object> allOf = new LinkedHashMap<>();
		allOf.put("type", "minecraft:all_of");
		allOf.put("terms", normalized);
		return allOf;
	}

	@SuppressWarnings("unchecked")
	private static boolean upgradeLegacyAdvancementMap(final Map<String, Object> root) {
		if (!(root.get("criteria") instanceof Map<?, ?> rawCriteria)) {
			return false;
		}
		boolean changed = false;
		for (Object critObj : rawCriteria.values()) {
			if (!(critObj instanceof Map<?, ?> critMap)) {
				continue;
			}
			if (!(critMap.get("conditions") instanceof Map<?, ?> rawConds)) {
				continue;
			}
			Map<String, Object> conds = (Map<String, Object>) rawConds;
			Iterator<Map.Entry<String, Object>> it = conds.entrySet().iterator();
			while (it.hasNext()) {
				Map.Entry<String, Object> ce = it.next();
				String fk = ce.getKey();
				Object fv = ce.getValue();
				if (ADVANCEMENT_CONDITION_FIELDS.contains(fk)) {
					if (fv instanceof List<?> rawList) {
						if (rawList.isEmpty()) {
							it.remove();
							changed = true;
						} else if (isLegacyConditionList(rawList)) {
							ce.setValue(collapseLegacyConditionList(rawList));
							changed = true;
						}
					} else if (fv instanceof Map<?, ?> fmRaw
							&& (fmRaw.get("condition") instanceof String || fmRaw.get("type") instanceof String)) {
						if (normalizeLegacyLootConditionMap((Map<String, Object>) fmRaw, 0)) {
							changed = true;
						}
					}
				} else if ("victims".equals(fk) && fv instanceof List<?> rawVictims) {
					List<Object> victims = (List<Object>) rawVictims;
					for (int i = 0; i < victims.size(); i++) {
						Object vi = victims.get(i);
						if (vi instanceof List<?> vList && !vList.isEmpty() && isLegacyConditionList(vList)) {
							victims.set(i, collapseLegacyConditionList(vList));
							changed = true;
						} else if (vi instanceof Map<?, ?> vmRaw
								&& (vmRaw.get("condition") instanceof String || vmRaw.get("type") instanceof String)) {
							if (normalizeLegacyLootConditionMap((Map<String, Object>) vmRaw, 0)) {
								changed = true;
							}
						}
					}
				}
			}
		}
		return changed;
	}

	/**
	 * Upgrade pre-26.3 JSON datapack schemas across all extracted mod datapacks (both pure
	 * datapacks and Fabric bytecode mods):
	 * <ul>
	 *   <li>{@code worldgen/**}: legacy {@code BlockState} {@code {"Name":...,"Properties":...}}
	 *       -> MC 26.3 {@code {"id":...,"properties":...}}</li>
	 *   <li>{@code advancement/**}: legacy {@code LootItemCondition} list predicates -> single
	 *       object / {@code minecraft:all_of}, {@code "condition"} -> {@code "type"}, and
	 *       {@code entity_properties.predicate.type} -> {@code entity_type}</li>
	 * </ul>
	 */
	@SuppressWarnings("unchecked")
	private static boolean remapNonVanillaExplorationMapDecorations(final Object node, final int depth) {
		if (node == null || depth > 48) {
			return false;
		}
		boolean changed = false;
		if (node instanceof Map<?, ?> rawMap) {
			Map<String, Object> m = (Map<String, Object>) rawMap;
			String fnType = firstNonEmptyString(m.get("type"), m.get("function"));
			if (fnType != null && "exploration_map".equals(stripMinecraftPrefix(fnType))
					&& m.get("decoration") instanceof String dec && isNonVanillaCodecId(dec.trim())) {
				m.put("decoration", "minecraft:target_x");
				changed = true;
			}
			for (Object v : m.values()) {
				if (remapNonVanillaExplorationMapDecorations(v, depth + 1)) {
					changed = true;
				}
			}
		} else if (node instanceof List<?> list) {
			for (Object item : list) {
				if (remapNonVanillaExplorationMapDecorations(item, depth + 1)) {
					changed = true;
				}
			}
		}
		return changed;
	}

	private static boolean isTypelessUniformRangeMap(final Map<?, ?> m) {
		if (m == null || m.size() != 2 || m.containsKey("type")) {
			return false;
		}
		Object minV = m.get("min");
		Object maxV = m.get("max");
		return (minV instanceof Number || minV instanceof Map<?, ?>)
			&& (maxV instanceof Number || maxV instanceof Map<?, ?>);
	}

	// Only enter this recursion from a ContextIntProvider / ContextFloatProvider
	// field. A pair of bounds in an item predicate is not a random distribution.
	@SuppressWarnings("unchecked")
	private static boolean upgradeLootNumber(final Object node, final int depth) {
		if (depth > 48 || !(node instanceof Map<?, ?> map)) {
			return false;
		}
		boolean changed = false;
		if (isTypelessUniformRangeMap(map)) {
			((Map<String, Object>) map).put("type", "minecraft:uniform");
			changed = true;
		}
		for (Map.Entry<?, ?> entry : map.entrySet()) {
			Object value = entry.getValue();
			switch (String.valueOf(entry.getKey())) {
				case "min", "max", "n", "p", "input", "left", "right", "base", "exponent",
						"on_true", "on_false", "fallback", "default" -> changed |= upgradeLootNumber(value, depth + 1);
				case "inputs", "cases" -> {
					if (value instanceof List<?> list) {
						for (Object child : list) {
							Object input = "cases".equals(entry.getKey()) && child instanceof Map<?, ?> row
								? row.get("value") : child;
							changed |= upgradeLootNumber(input, depth + 1);
						}
					}
				}
			}
		}
		return changed;
	}

	private static boolean upgradeLootNumberFields(final Map<String, Object> map, final int depth) {
		if (map.get("entries") instanceof List<?>) {
			boolean changed = upgradeLootNumber(map.get("rolls"), depth);
			changed |= upgradeLootNumber(map.get("bonus_rolls"), depth);
			return changed;
		}
		// In 26.3 set_count/set_damage.add is boolean. limit_count.limit is
		// IntLimit, and value checks use range predicates: only their endpoints
		// are providers. EnchantedCountIncrease.limit is a plain integer.
		String type = stripMinecraftPrefix(asString(map.get("type")));
		return switch (type) {
			case "set_count", "enchanted_count_increase", "looting_enchant" -> upgradeLootNumber(map.get("count"), depth);
			case "set_damage" -> upgradeLootNumber(map.get("damage"), depth);
			case "enchant_with_levels" -> upgradeLootNumber(map.get("levels"), depth);
			case "set_ominous_bottle_amplifier" -> upgradeLootNumber(map.get("amplifier"), depth);
			case "set_random_dyes" -> upgradeLootNumber(map.get("number_of_dyes"), depth);
			case "random_chance" -> upgradeLootNumber(map.get("chance"), depth);
			case "set_enchantments" -> {
				boolean changed = false;
				if (map.get("enchantments") instanceof Map<?, ?> levels) {
					for (Object level : levels.values()) {
						changed |= upgradeLootNumber(level, depth);
					}
				}
				yield changed;
			}
			case "set_attributes", "set_stew_effect" -> {
				boolean attributes = "set_attributes".equals(type);
				boolean changed = false;
				if (map.get(attributes ? "modifiers" : "effects") instanceof List<?> rows) {
					for (Object row : rows) {
						if (row instanceof Map<?, ?> fields) {
							changed |= upgradeLootNumber(fields.get(attributes ? "amount" : "duration"), depth);
						}
					}
				}
				yield changed;
			}
			case "limit_count", "int_value_check", "float_value_check", "value_check" -> {
				boolean limit = "limit_count".equals(type);
				boolean changed = !limit && upgradeLootNumber(map.get("value"), depth);
				Object bounds = limit ? map.get("limit") : map.getOrDefault("test", map.get("range"));
				if (bounds instanceof Map<?, ?> range) {
					changed |= upgradeLootNumber(range.get("min"), depth);
					changed |= upgradeLootNumber(range.get("max"), depth);
				}
				yield changed;
			}
			default -> false;
		};
	}

	@SuppressWarnings("unchecked")
	private static boolean upgradeLegacyLootDataNode(final Object node, final int depth) {
		if (node == null || depth > 48) {
			return false;
		}
		boolean changed = false;
		if (node instanceof Map<?, ?> rawMap) {
			Map<String, Object> m = (Map<String, Object>) rawMap;
			if (!m.containsKey("type") && m.get("function") instanceof String fnStr && !fnStr.isEmpty()) {
				m.remove("function");
				m.put("type", fnStr);
				changed = true;
			}
			if (!m.containsKey("type") && m.get("condition") instanceof String condStr && !condStr.isEmpty()) {
				if (normalizeLegacyLootConditionMap(m, 0)) {
					changed = true;
				}
			}
			if (m.get("conditions") instanceof List<?> rawConds) {
				m.remove("conditions");
				changed = true;
				if (!rawConds.isEmpty() && !m.containsKey("condition") && isLegacyConditionList(rawConds)) {
					m.put("condition", collapseLegacyConditionList(rawConds));
				}
			}
			if (m.get("functions") instanceof List<?> rawFns) {
				m.remove("functions");
				changed = true;
				if (!rawFns.isEmpty() && !m.containsKey("modifier")) {
					m.put("modifier", rawFns.size() == 1 ? rawFns.get(0) : rawFns);
				}
			}
			changed |= upgradeLootNumberFields(m, depth);
			for (Object v : m.values()) {
				if (upgradeLegacyLootDataNode(v, depth + 1)) {
					changed = true;
				}
			}
		} else if (node instanceof List<?> list) {
			for (Object item : list) {
				if (upgradeLegacyLootDataNode(item, depth + 1)) {
					changed = true;
				}
			}
		}
		return changed;
	}

	private static String singularizeLegacyDataPath(final String path) {
		if (path == null || !path.startsWith("data/")) {
			return null;
		}
		int nsEnd = path.indexOf('/', 5);
		if (nsEnd <= 5 || nsEnd + 1 >= path.length()) {
			return null;
		}
		int catEnd = path.indexOf('/', nsEnd + 1);
		if (catEnd <= nsEnd + 1) {
			return null;
		}
		String cat = path.substring(nsEnd + 1, catEnd);
		String singularCat = switch (cat) {
			case "recipes" -> "recipe";
			case "loot_tables" -> "loot_table";
			case "advancements" -> "advancement";
			case "structures" -> "structure";
			case "functions" -> "function";
			case "predicates" -> "predicate";
			case "item_modifiers" -> "item_modifier";
			default -> null;
		};
		if (singularCat != null) {
			return path.substring(0, nsEnd + 1) + singularCat + path.substring(catEnd);
		}
		if ("tags".equals(cat)) {
			int tagCatEnd = path.indexOf('/', catEnd + 1);
			if (tagCatEnd <= catEnd + 1) {
				return null;
			}
			String tagCat = path.substring(catEnd + 1, tagCatEnd);
			String singularTagCat = switch (tagCat) {
				case "blocks" -> "block";
				case "items" -> "item";
				case "entity_types" -> "entity_type";
				case "fluids" -> "fluid";
				case "game_events" -> "game_event";
				default -> null;
			};
			if (singularTagCat != null) {
				return path.substring(0, catEnd + 1) + singularTagCat + path.substring(tagCatEnd);
			}
		}
		return null;
	}

	@SuppressWarnings("unchecked")
	private static boolean upgradeLegacyRecipeMap(final Map<String, Object> root) {
		if (root == null) {
			return false;
		}
		Object resultObj = root.get("result");
		if (resultObj instanceof Map<?, ?> rawResult) {
			Map<String, Object> resultMap = (Map<String, Object>) rawResult;
			if (!resultMap.containsKey("id") && resultMap.get("item") instanceof String itemId && !itemId.isEmpty()) {
				resultMap.remove("item");
				resultMap.put("id", itemId);
				return true;
			}
			return false;
		}
		if (resultObj instanceof String resultStr && !resultStr.isEmpty()) {
			Map<String, Object> resultMap = new LinkedHashMap<>();
			resultMap.put("id", resultStr);
			if ("stonecutting".equals(stripMinecraftPrefix(asString(root.get("type"))))) {
				Object countObj = root.get("count");
				if (countObj instanceof Long || countObj instanceof Integer) {
					root.remove("count");
					resultMap.put("count", countObj);
				}
			}
			root.put("result", resultMap);
			return true;
		}
		return false;
	}

	@SuppressWarnings("unchecked")
	private static void upgradeLegacyDataEntries(final Map<String, byte[]> entries) {
		// Pass 1: singularize 1.20.x plural datapack directories before JSON schema upgrades.
		// Only move plural -> singular when the singular target path does not already exist.
		List<String> pluralPaths = null;
		for (String path : entries.keySet()) {
			if (singularizeLegacyDataPath(path) != null) {
				if (pluralPaths == null) {
					pluralPaths = new ArrayList<>();
				}
				pluralPaths.add(path);
			}
		}
		if (pluralPaths != null) {
			for (String oldPath : pluralPaths) {
				String newPath = singularizeLegacyDataPath(oldPath);
				byte[] val = entries.remove(oldPath);
				if (val != null && newPath != null && !entries.containsKey(newPath)) {
					entries.put(newPath, val);
				}
			}
		}

		// Pass 2: upgrade legacy JSON schemas.
		for (Map.Entry<String, byte[]> e : entries.entrySet()) {
			String path = e.getKey();
			if (!path.startsWith("data/") || !path.endsWith(".json")) {
				continue;
			}
			int nsEnd = path.indexOf('/', 5);
			if (nsEnd <= 5 || nsEnd + 1 >= path.length()) {
				continue;
			}
			int catEnd = path.indexOf('/', nsEnd + 1);
			if (catEnd <= nsEnd + 1) {
				continue;
			}
			String cat = path.substring(nsEnd + 1, catEnd);
			byte[] raw = e.getValue();
			if (raw == null || raw.length < 2) {
				continue;
			}
			if ("worldgen".equals(cat) && (containsAsciiBytes(raw, "\"Name\"")
					|| containsAsciiBytes(raw, "random_offset")
					|| containsAsciiBytes(raw, "\"minCount\"")
					|| containsAsciiBytes(raw, "\"maxCount\""))) {
				Object doc = parseJson(new String(raw, StandardCharsets.UTF_8));
				if (doc != null && normalizeLegacyWorldgenNodes(doc, 0)) {
					e.setValue(writeJson(doc).getBytes(StandardCharsets.UTF_8));
				}
			} else if (("advancement".equals(cat) || "advancements".equals(cat))
					&& containsAsciiBytes(raw, "\"criteria\"")
					&& (containsAsciiBytes(raw, "\"condition\"") || containsAsciiBytes(raw, "["))) {
				Object doc = parseJson(new String(raw, StandardCharsets.UTF_8));
				if (doc instanceof Map<?, ?> rawRoot && upgradeLegacyAdvancementMap((Map<String, Object>) rawRoot)) {
					e.setValue(writeJson(rawRoot).getBytes(StandardCharsets.UTF_8));
				}
			} else if ("loot_table".equals(cat) || "loot_tables".equals(cat)
					|| "item_modifier".equals(cat) || "item_modifiers".equals(cat)
					|| "predicate".equals(cat) || "predicates".equals(cat)
					|| "villager_trade".equals(cat)) {
				boolean maybeLegacyLoot = containsAsciiBytes(raw, "\"functions\"")
					|| containsAsciiBytes(raw, "\"function\"")
					|| containsAsciiBytes(raw, "\"conditions\"")
					|| containsAsciiBytes(raw, "\"condition\"")
					|| (containsAsciiBytes(raw, "\"min\"") && containsAsciiBytes(raw, "\"max\""));
				boolean maybeExplMap = containsAsciiBytes(raw, "exploration_map")
					&& containsAsciiBytes(raw, "\"decoration\"");
				if (maybeLegacyLoot || maybeExplMap) {
					Object doc = parseJson(new String(raw, StandardCharsets.UTF_8));
					if (doc != null) {
						boolean changed = false;
						if (maybeLegacyLoot && upgradeLegacyLootDataNode(doc, 0)) {
							changed = true;
						}
						if (maybeExplMap && remapNonVanillaExplorationMapDecorations(doc, 0)) {
							changed = true;
						}
						if (changed) {
							e.setValue(writeJson(doc).getBytes(StandardCharsets.UTF_8));
						}
					}
				}
			} else if ("recipe".equals(cat) && containsAsciiBytes(raw, "\"result\"")) {
				Object doc = parseJson(new String(raw, StandardCharsets.UTF_8));
				if (doc instanceof Map<?, ?> rawRoot && upgradeLegacyRecipeMap((Map<String, Object>) rawRoot)) {
					e.setValue(writeJson(rawRoot).getBytes(StandardCharsets.UTF_8));
				}
			}
		}
	}

	/**
	 * Sanitize extracted {@code data/} entries for unbaked Fabric bytecode mods running via the
	 * page-realm JS translator (whose custom blocks, items, features, entities, and sounds are not
	 * registered in the server worker's {@code BuiltInRegistries}).
	 *
	 * <p>Pure vanilla-compatible worldgen datapacks (like Terralith/Tectonic/Incendium/Nullscape)
	 * and convention tags (like Fabric API {@code c:tags}) stay intact; missing custom-namespace
	 * tag entries become optional ({@code "required": false}) so vanilla tags are never poisoned,
	 * and dynamic registry JSONs referencing unregistered custom static-registry IDs are pruned
	 * along with any downstream references so {@code RegistryDataLoader} never crashes.
	 */
	@SuppressWarnings("unchecked")
	private static void sanitizeUnbakedModDataEntries(final Map<String, byte[]> entries) {
		Set<String> definedConfiguredFeatures = new HashSet<>();
		Set<String> definedPlacedFeatures = new HashSet<>();
		Set<String> definedCarvers = new HashSet<>();
		Set<String> definedBiomes = new HashSet<>();
		Set<String> definedDensityFunctions = new HashSet<>();
		Set<String> definedMaterialRules = new HashSet<>();
		Set<String> definedProcessorLists = new HashSet<>();
		Set<String> definedTemplatePools = new HashSet<>();
		Set<String> definedStructures = new HashSet<>();
		Set<String> definedNoiseSettings = new HashSet<>();
		Set<String> definedMultiNoisePresets = new HashSet<>();
		Set<String> definedDimensionTypes = new HashSet<>();
		Set<String> definedTimelines = new HashSet<>();
		Set<String> definedRecipes = new HashSet<>();
		Set<String> definedLootTables = new HashSet<>();
		Set<String> definedAdvancements = new HashSet<>();
		Set<String> definedPredicates = new HashSet<>();
		Set<String> definedItemModifiers = new HashSet<>();
		Set<String> definedVillagerTrades = new HashSet<>();

		// Pass 1: sanitize all tag JSONs and index datapack-defined dynamic worldgen/content IDs.
		List<String> allPaths = new ArrayList<>(entries.keySet());
		for (String path : allPaths) {
			if (!path.endsWith(".json")) {
				continue;
			}
			String[] parts = path.split("/");
			if (parts.length < 4 || !"data".equals(parts[0])) {
				continue;
			}
			String ns = parts[1];
			String cat = parts[2];
			if ("tags".equals(cat)) {
				String tagRegistry = parts.length >= 5 ? parts[3] : "";
				byte[] raw = entries.get(path);
				byte[] cleaned = sanitizeTagJson(raw, "minecraft".equals(ns), tagRegistry);
				if (cleaned != null) {
					entries.put(path, cleaned);
				}
			} else if ("worldgen".equals(cat) && parts.length >= 5) {
				String sub = parts[3];
				String id = ns + ":" + joinRange(parts, 4, parts.length);
				id = id.substring(0, id.length() - 5); // strip ".json"
				// Only index MC 26.3 active worldgen registries ("feature" / "carver");
				// pre-26.3 "configured_feature" / "configured_carver" directories are ignored by RegistryDataLoader.
				if ("feature".equals(sub)) {
					definedConfiguredFeatures.add(id);
				} else if ("placed_feature".equals(sub)) {
					definedPlacedFeatures.add(id);
				} else if ("carver".equals(sub)) {
					definedCarvers.add(id);
				} else if ("biome".equals(sub)) {
					definedBiomes.add(id);
				} else if ("density_function".equals(sub)) {
					definedDensityFunctions.add(id);
				} else if ("material_rule".equals(sub)) {
					definedMaterialRules.add(id);
				} else if ("processor_list".equals(sub)) {
					definedProcessorLists.add(id);
				} else if ("template_pool".equals(sub)) {
					definedTemplatePools.add(id);
				} else if ("structure".equals(sub)) {
					definedStructures.add(id);
				} else if ("noise_settings".equals(sub)) {
					definedNoiseSettings.add(id);
				} else if ("multi_noise_biome_source_parameter_list".equals(sub)) {
					definedMultiNoisePresets.add(id);
				}
			} else if ("dimension_type".equals(cat) || "timeline".equals(cat)) {
				String id = ns + ":" + joinRange(parts, 3, parts.length);
				id = id.substring(0, id.length() - 5);
				if ("dimension_type".equals(cat)) {
					definedDimensionTypes.add(id);
				} else {
					definedTimelines.add(id);
				}
			} else if ("recipe".equals(cat) || "loot_table".equals(cat) || "advancement".equals(cat)
					|| "predicate".equals(cat) || "item_modifier".equals(cat) || "villager_trade".equals(cat)) {
				String id = ns + ":" + joinRange(parts, 3, parts.length);
				id = id.substring(0, id.length() - 5); // strip ".json"
				switch (cat) {
					case "recipe" -> definedRecipes.add(id);
					case "loot_table" -> definedLootTables.add(id);
					case "advancement" -> definedAdvancements.add(id);
					case "predicate" -> definedPredicates.add(id);
					case "item_modifier" -> definedItemModifiers.add(id);
					case "villager_trade" -> definedVillagerTrades.add(id);
					default -> { }
				}
			}
		}

		// Pass 2: parse and validate dynamic registry JSONs with fixed-point transitive pruning.
		Set<String> droppedConfigured = new HashSet<>();
		Set<String> droppedPlaced = new HashSet<>();
		Set<String> droppedBiomes = new HashSet<>();
		Set<String> droppedDensityFunctions = new HashSet<>();
		Set<String> droppedMaterialRules = new HashSet<>();
		Set<String> droppedProcessorLists = new HashSet<>();
		Set<String> droppedTemplatePools = new HashSet<>();
		Set<String> droppedStructures = new HashSet<>();
		Set<String> droppedNoiseSettings = new HashSet<>();
		Set<String> droppedMultiNoisePresets = new HashSet<>();
		Set<String> droppedDimensionTypes = new HashSet<>();
		Set<String> droppedTimelines = new HashSet<>();
		Set<String> droppedRecipes = new HashSet<>();
		Set<String> droppedLootTables = new HashSet<>();
		Set<String> droppedAdvancements = new HashSet<>();
		Set<String> droppedPredicates = new HashSet<>();
		Set<String> droppedItemModifiers = new HashSet<>();
		Set<String> droppedVillagerTrades = new HashSet<>();
		Set<String> droppedContextProviders = new HashSet<>();
		Map<String, Object> parsedCache = new LinkedHashMap<>();

		for (int round = 0; round < 8; round++) {
			boolean changed = false;
			Iterator<Map.Entry<String, byte[]>> it = entries.entrySet().iterator();
			while (it.hasNext()) {
				Map.Entry<String, byte[]> e = it.next();
				String path = e.getKey();
				if (!path.endsWith(".json")) {
					continue;
				}
				String[] parts = path.split("/");
				if (parts.length < 4 || !"data".equals(parts[0])) {
					continue;
				}
				String ns = parts[1];
				String cat = parts[2];
				if ("tags".equals(cat) || "fabric".equals(cat)) {
					continue;
				}
				String sub = ("worldgen".equals(cat) && parts.length >= 5) ? parts[3] : "";
				String fullId = ("worldgen".equals(cat) && parts.length >= 5)
					? (ns + ":" + joinRange(parts, 4, parts.length))
					: (ns + ":" + joinRange(parts, 3, parts.length));
				if (fullId.endsWith(".json")) {
					fullId = fullId.substring(0, fullId.length() - 5);
				}

				Object doc;
				if (parsedCache.containsKey(path)) {
					doc = parsedCache.get(path);
				} else {
					doc = parseJson(new String(e.getValue(), StandardCharsets.UTF_8));
					parsedCache.put(path, doc);
				}
				if (!(doc instanceof Map<?, ?> rawRoot)) {
					continue;
				}
				Map<String, Object> root = (Map<String, Object>) rawRoot;

				boolean drop = false;
				boolean modified = false;
				if (round == 0 && stripTopLevelLoaderConditions(root)) {
					modified = true;
				}
				if ("worldgen".equals(cat)) {
					if ("feature".equals(sub)) {
						if (round == 0 && tryLowerCustomFeatureToVanilla(root)) {
							modified = true;
						}
						if (hasUnregisteredFeatureRef(root, droppedConfigured, droppedPlaced, definedConfiguredFeatures, definedPlacedFeatures)) {
							drop = true;
							droppedConfigured.add(fullId);
							definedConfiguredFeatures.remove(fullId);
						} else if (round == 0 && sanitizeDynamicBlockStateProperties(root)) {
							modified = true;
						}
					} else if ("configured_feature".equals(sub)) {
						drop = true;
						if (!definedConfiguredFeatures.contains(fullId)) {
							droppedConfigured.add(fullId);
						}
					} else if ("configured_carver".equals(sub)) {
						drop = true;
					} else if ("placed_feature".equals(sub)) {
						if (hasUnregisteredPlacedFeatureRef(root, droppedConfigured, droppedPlaced, definedConfiguredFeatures, definedPlacedFeatures)) {
							drop = true;
							droppedPlaced.add(fullId);
							definedPlacedFeatures.remove(fullId);
						} else if (round == 0 && sanitizeDynamicBlockStateProperties(root)) {
							modified = true;
						}
					} else if ("biome".equals(sub)) {
						if (sanitizeBiomeOptionalRefs(root, definedCarvers)) {
							modified = true;
						}
						if (hasUnregisteredBiomeCoreRef(root, definedCarvers)) {
							drop = true;
							droppedBiomes.add(fullId);
						} else if (pruneBiomeDroppedFeatures(root, droppedPlaced, definedPlacedFeatures)) {
							modified = true;
						}
					} else if ("world_preset".equals(sub)) {
						if (hasUnregisteredWorldPresetRef(root, droppedDimensionTypes, definedDimensionTypes,
								droppedTimelines, definedTimelines, droppedNoiseSettings,
								droppedMultiNoisePresets, definedMultiNoisePresets, droppedBiomes,
								droppedConfigured, droppedPlaced, definedConfiguredFeatures, definedPlacedFeatures,
								droppedDensityFunctions, definedDensityFunctions,
								droppedProcessorLists, definedProcessorLists,
								droppedTemplatePools, definedTemplatePools,
								droppedStructures, definedStructures)) {
							drop = true;
						}
					} else if ("flat_level_generator_preset".equals(sub)) {
						if (hasUnregisteredFlatPresetRef(root, droppedBiomes, droppedStructures)) {
							drop = true;
						}
					} else if ("carver".equals(sub) || "density_function".equals(sub)
							|| "material_rule".equals(sub)
							|| "noise_settings".equals(sub) || "structure".equals(sub)
							|| "structure_set".equals(sub) || "processor_list".equals(sub)
							|| "template_pool".equals(sub)
							|| "multi_noise_biome_source_parameter_list".equals(sub)) {
						if (round == 0 && ("density_function".equals(sub) || "noise_settings".equals(sub))
								&& tryLowerCustomDensityFunctions(root, 0)) {
							modified = true;
						}
						if (hasUnregisteredWorldgenStaticRef(root, sub, droppedBiomes,
								droppedConfigured, droppedPlaced, definedConfiguredFeatures, definedPlacedFeatures,
								droppedDensityFunctions, definedDensityFunctions,
								droppedMaterialRules, definedMaterialRules,
								droppedProcessorLists, definedProcessorLists,
								droppedTemplatePools, definedTemplatePools,
								droppedStructures, definedStructures)) {
							drop = true;
							switch (sub) {
								case "carver" -> definedCarvers.remove(fullId);
								case "density_function" -> {
									droppedDensityFunctions.add(fullId);
									definedDensityFunctions.remove(fullId);
								}
								case "material_rule" -> {
									droppedMaterialRules.add(fullId);
									definedMaterialRules.remove(fullId);
								}
								case "noise_settings" -> {
									droppedNoiseSettings.add(fullId);
									definedNoiseSettings.remove(fullId);
								}
								case "multi_noise_biome_source_parameter_list" -> {
									droppedMultiNoisePresets.add(fullId);
									definedMultiNoisePresets.remove(fullId);
								}
								case "processor_list" -> {
									droppedProcessorLists.add(fullId);
									definedProcessorLists.remove(fullId);
								}
								case "template_pool" -> {
									droppedTemplatePools.add(fullId);
									definedTemplatePools.remove(fullId);
								}
								case "structure" -> {
									droppedStructures.add(fullId);
									definedStructures.remove(fullId);
								}
								default -> { }
							}
						}
					}
				} else if ("dimension".equals(cat)) {
					if (hasUnregisteredDimensionStemRef(root, droppedDimensionTypes, definedDimensionTypes,
							droppedTimelines, definedTimelines, droppedNoiseSettings,
							droppedMultiNoisePresets, definedMultiNoisePresets, droppedBiomes,
							droppedConfigured, droppedPlaced, definedConfiguredFeatures, definedPlacedFeatures,
							droppedDensityFunctions, definedDensityFunctions,
							droppedProcessorLists, definedProcessorLists,
							droppedTemplatePools, definedTemplatePools,
							droppedStructures, definedStructures)) {
						drop = true;
					}
				} else if ("dimension_type".equals(cat)) {
					if (hasUnregisteredDimensionTypeRef(root, droppedTimelines, definedTimelines)) {
						drop = true;
						droppedDimensionTypes.add(fullId);
						definedDimensionTypes.remove(fullId);
					}
				} else if ("villager_trade".equals(cat) || "trade_set".equals(cat) || "timeline".equals(cat)
						|| "jukebox_song".equals(cat) || "trim_material".equals(cat) || "trim_pattern".equals(cat)
						|| "banner_pattern".equals(cat) || "damage_type".equals(cat)
						|| "enchantment".equals(cat) || "recipe".equals(cat) || "loot_table".equals(cat)
						|| "predicate".equals(cat) || "item_modifier".equals(cat)
						|| "advancement".equals(cat) || "trial_spawner".equals(cat) || "instrument".equals(cat)
						|| "context_int_provider".equals(cat) || "context_float_provider".equals(cat)
						|| "enchantment_provider".equals(cat) || "slot_source".equals(cat)
						|| "block_transformer".equals(cat) || "block_state_provider".equals(cat)
						|| "sulfur_cube_archetype".equals(cat)) {
					boolean dropRootCopyComponents = false;
					if (round == 0) {
						boolean[] compChanged = new boolean[]{false};
						dropRootCopyComponents = sanitizeDataComponentsAndCopyModifiers(root, compChanged);
						if (compChanged[0]) {
							modified = true;
						}
					}
					if ("enchantment".equals(cat) && sanitizeEnchantmentEffects(root, droppedBiomes, droppedStructures,
							droppedRecipes, definedRecipes, droppedLootTables, definedLootTables,
							droppedAdvancements, definedAdvancements, droppedPredicates, definedPredicates,
							droppedItemModifiers, definedItemModifiers, droppedVillagerTrades, definedVillagerTrades)) {
						modified = true;
					}
					boolean emptyShapeless = "recipe".equals(cat)
						&& "crafting_shapeless".equals(stripMinecraftPrefix(asString(root.get("type"))))
						&& root.get("ingredients") instanceof List<?> ingList && ingList.isEmpty();
					if (dropRootCopyComponents || emptyShapeless
							|| referencesAnyId(root, droppedContextProviders)
							|| hasUnregisteredContentStaticRef(root, cat, true, droppedBiomes, droppedStructures,
								droppedRecipes, definedRecipes, droppedLootTables, definedLootTables,
								droppedAdvancements, definedAdvancements, droppedPredicates, definedPredicates,
								droppedItemModifiers, definedItemModifiers, droppedVillagerTrades, definedVillagerTrades)) {
						drop = true;
						switch (cat) {
							case "recipe" -> {
								droppedRecipes.add(fullId);
								definedRecipes.remove(fullId);
							}
							case "loot_table" -> {
								droppedLootTables.add(fullId);
								definedLootTables.remove(fullId);
							}
							case "advancement" -> {
								droppedAdvancements.add(fullId);
								definedAdvancements.remove(fullId);
							}
							case "predicate" -> {
								droppedPredicates.add(fullId);
								definedPredicates.remove(fullId);
							}
							case "item_modifier" -> {
								droppedItemModifiers.add(fullId);
								definedItemModifiers.remove(fullId);
							}
							case "villager_trade" -> {
								droppedVillagerTrades.add(fullId);
								definedVillagerTrades.remove(fullId);
							}
							case "context_int_provider", "context_float_provider" -> droppedContextProviders.add(fullId);
							case "timeline" -> {
								droppedTimelines.add(fullId);
								definedTimelines.remove(fullId);
							}
							default -> { }
						}
					}
				} else if (cat.endsWith("_variant")) {
					if (referencesAnyId(root, droppedBiomes)) {
						drop = true;
					}
				}

				if (drop) {
					it.remove();
					parsedCache.remove(path);
					changed = true;
				} else if (modified) {
					entries.put(path, writeJson(root).getBytes(StandardCharsets.UTF_8));
				}
			}
			if (!changed) {
				break;
			}
		}

		// Drop empty-only data/ packs if nothing useful remains beyond metadata.
		boolean hasAnyContent = false;
		for (String p : entries.keySet()) {
			if (p.startsWith("data/")) {
				hasAnyContent = true;
				break;
			}
		}
		if (!hasAnyContent) {
			entries.clear();
		}
	}

	@SuppressWarnings("unchecked")
	private static byte[] sanitizeTagJson(
			final byte[] raw, final boolean isVanillaNamespace, final String tagRegistry) {
		if (raw == null || raw.length == 0) {
			return null;
		}
		Object parsed = parseJson(new String(raw, StandardCharsets.UTF_8));
		if (!(parsed instanceof Map<?, ?> rawMap)) {
			return null;
		}
		Map<String, Object> root = (Map<String, Object>) rawMap;
		boolean modified = false;
		if (isVanillaNamespace && Boolean.TRUE.equals(root.get("replace"))) {
			root.put("replace", Boolean.FALSE);
			modified = true;
		}
		Object valuesObj = root.get("values");
		if (valuesObj instanceof List<?> rawList) {
			List<Object> list = (List<Object>) rawList;
			for (int i = 0; i < list.size(); i++) {
				Object item = list.get(i);
				if (item instanceof String s) {
					if (isUnregisteredTagEntry(tagRegistry, s)) {
						Map<String, Object> opt = new LinkedHashMap<>();
						opt.put("id", s);
						opt.put("required", Boolean.FALSE);
						list.set(i, opt);
						modified = true;
					}
				} else if (item instanceof Map<?, ?> m) {
					Map<String, Object> entry = (Map<String, Object>) m;
					String id = asString(entry.get("id"));
					if (isUnregisteredTagEntry(tagRegistry, id) && !Boolean.FALSE.equals(entry.get("required"))) {
						entry.put("required", Boolean.FALSE);
						modified = true;
					}
				}
			}
		}
		return modified ? writeJson(root).getBytes(StandardCharsets.UTF_8) : null;
	}

	/**
	 * Returns true when a datapack tag entry must be marked {@code "required": false}.
	 * Non-vanilla {@code #ns:tag} references are always marked optional, and direct non-vanilla IDs
	 * stay required only when dynamically registered in the exact target {@code tagRegistry}.
	 */
	private static boolean isUnregisteredTagEntry(final String tagRegistry, final String s) {
		if (s == null || s.isEmpty()) {
			return false;
		}
		boolean isTagRef = s.startsWith("#");
		String clean = isTagRef ? s.substring(1) : s;
		if (!isNonVanillaCodecId(clean)) {
			return false;
		}
		if (isTagRef) {
			return true;
		}
		return !WebModDynamicRegistry.isRegisteredIdForTagRegistry(tagRegistry, clean);
	}

	private static boolean isUnregisteredBlockId(final String s) {
		return isNonVanillaCodecId(s) && !WebModDynamicRegistry.isRegisteredBlockId(s);
	}

	private static boolean isUnregisteredItemId(final String s) {
		return isNonVanillaCodecId(s) && !WebModDynamicRegistry.isRegisteredItemId(s);
	}

	private static boolean isUnregisteredSoundId(final String s) {
		return isNonVanillaCodecId(s) && !WebModDynamicRegistry.isRegisteredSoundId(s);
	}

	/**
	 * Strict non-vanilla check for static codec/registry keys ({@code recipe_type},
	 * {@code enchantment_effect_component_type}, {@code data_component_type}, loot/worldgen codecs,
	 * advancement triggers, entities, potions, fluids) that are NEVER populated by
	 * {@link WebModDynamicRegistry} (preventing collisions when a mod shares an ID across a block/item
	 * and a custom codec).
	 */
	private static boolean isNonVanillaCodecId(final String s) {
		if (s == null || s.isEmpty() || s.startsWith("#")) {
			return false;
		}
		int colon = s.indexOf(':');
		if (colon <= 0 || colon >= s.length() - 1) {
			return false;
		}
		String ns = s.substring(0, colon);
		if ("minecraft".equals(ns)) {
			return false;
		}
		for (int i = 0; i < ns.length(); i++) {
			char c = ns.charAt(i);
			if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.')) {
				return false;
			}
		}
		for (int i = colon + 1; i < s.length(); i++) {
			char c = s.charAt(i);
			if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.' || c == '/')) {
				return false;
			}
		}
		return true;
	}

	private static boolean isNonVanillaAttributeId(final String s) {
		return isNonVanillaCodecId(s) && !WebModDynamicRegistry.isRegisteredAttributeId(s);
	}

	private static boolean stripTopLevelLoaderConditions(final Map<String, Object> root) {
		boolean removed = false;
		if (root.remove("fabric:load_conditions") != null) removed = true;
		if (root.remove("neoforge:conditions") != null) removed = true;
		if (root.remove("forge:conditions") != null) removed = true;
		return removed;
	}

	private static boolean isUnregisteredDataComponentId(final String s) {
		if (s == null || s.isEmpty() || s.startsWith("#")) {
			return false;
		}
		return isNonVanillaCodecId(s) || !WebModDynamicRegistry.isKnownDataComponentType(s);
	}

	private static boolean isUnregisteredPotionId(final String s) {
		if (s == null || s.isEmpty() || s.startsWith("#")) {
			return false;
		}
		return isNonVanillaCodecId(s) || !WebModDynamicRegistry.isKnownPotion(s);
	}

	private static boolean isUnregisteredMobEffectId(final String s) {
		if (s == null || s.isEmpty() || s.startsWith("#")) {
			return false;
		}
		return isNonVanillaCodecId(s) || !WebModDynamicRegistry.isKnownMobEffect(s);
	}

	/**
	 * Strips unregistered {@code minecraft:data_component_type} entries from {@code components} maps
	 * and {@code minecraft:copy_components} {@code include}/{@code exclude} lists in place.
	 *
	 * @return {@code true} when {@code node} itself is a {@code copy_components} modifier whose
	 *         non-empty {@code include} list became empty and should be removed from its parent.
	 */
	@SuppressWarnings("unchecked")
	private static boolean sanitizeDataComponentsAndCopyModifiers(final Object node, final boolean[] changed) {
		if (node instanceof Map<?, ?> rawMap) {
			Map<String, Object> map = (Map<String, Object>) rawMap;
			String fnType = stripMinecraftPrefix(firstNonEmptyString(map.get("type"), map.get("function")));
			if ("copy_components".equals(fnType)) {
				if (map.get("include") instanceof List<?> rawInc) {
					List<Object> inc = (List<Object>) rawInc;
					int before = inc.size();
					inc.removeIf(item -> item instanceof String s && isUnregisteredDataComponentId(s));
					if (inc.size() != before) {
						changed[0] = true;
						if (inc.isEmpty()) {
							return true;
						}
					}
				}
				if (map.get("exclude") instanceof List<?> rawExc) {
					List<Object> exc = (List<Object>) rawExc;
					int before = exc.size();
					exc.removeIf(item -> item instanceof String s && isUnregisteredDataComponentId(s));
					if (exc.size() != before) {
						changed[0] = true;
						if (exc.isEmpty()) {
							map.remove("exclude");
						}
					}
				}
			}
			Iterator<Map.Entry<String, Object>> it = map.entrySet().iterator();
			while (it.hasNext()) {
				Map.Entry<String, Object> e = it.next();
				String k = asString(e.getKey());
				Object v = e.getValue();
				if ("components".equals(k) && v instanceof Map<?, ?> rawComp) {
					Map<String, Object> comp = (Map<String, Object>) rawComp;
					Iterator<Map.Entry<String, Object>> cit = comp.entrySet().iterator();
					while (cit.hasNext()) {
						String ck = asString(cit.next().getKey());
						String cleanCk = ck.startsWith("!") ? ck.substring(1) : ck;
						if (isUnregisteredDataComponentId(cleanCk)) {
							cit.remove();
							changed[0] = true;
						}
					}
				}
				if (v instanceof Map<?, ?>) {
					boolean dropChild = sanitizeDataComponentsAndCopyModifiers(v, changed);
					if (dropChild && ("modifier".equals(k) || "function".equals(k)
							|| "on_pass".equals(k) || "on_fail".equals(k))) {
						it.remove();
						changed[0] = true;
					}
				} else if (v instanceof List<?> rawList) {
					List<Object> list = (List<Object>) rawList;
					Iterator<Object> lit = list.iterator();
					int before = list.size();
					while (lit.hasNext()) {
						Object item = lit.next();
						if (sanitizeDataComponentsAndCopyModifiers(item, changed)) {
							lit.remove();
							changed[0] = true;
						}
					}
					if (list.size() != before && list.isEmpty()
							&& ("modifier".equals(k) || "functions".equals(k) || "modifiers".equals(k))) {
						it.remove();
						changed[0] = true;
					}
				}
			}
		} else if (node instanceof List<?> rawList) {
			List<Object> list = (List<Object>) rawList;
			Iterator<Object> lit = list.iterator();
			while (lit.hasNext()) {
				if (sanitizeDataComponentsAndCopyModifiers(lit.next(), changed)) {
					lit.remove();
					changed[0] = true;
				}
			}
		}
		return false;
	}

	@SuppressWarnings("unchecked")
	private static boolean sanitizeEnchantmentEffects(
			final Map<String, Object> root,
			final Set<String> droppedBiomes, final Set<String> droppedStructures,
			final Set<String> droppedRecipes, final Set<String> definedRecipes,
			final Set<String> droppedLootTables, final Set<String> definedLootTables,
			final Set<String> droppedAdvancements, final Set<String> definedAdvancements,
			final Set<String> droppedPredicates, final Set<String> definedPredicates,
			final Set<String> droppedItemModifiers, final Set<String> definedItemModifiers,
			final Set<String> droppedVillagerTrades, final Set<String> definedVillagerTrades) {
		Object effObj = root.get("effects");
		if (!(effObj instanceof Map<?, ?> rawEff)) {
			return false;
		}
		Map<String, Object> eff = (Map<String, Object>) rawEff;
		boolean modified = false;
		Iterator<Map.Entry<String, Object>> it = eff.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<String, Object> e = it.next();
			String compKey = asString(e.getKey());
			if (isNonVanillaCodecId(compKey)) {
				it.remove();
				modified = true;
				continue;
			}
			Object val = e.getValue();
			if (val instanceof List<?> rawList) {
				List<Object> list = (List<Object>) rawList;
				int before = list.size();
				list.removeIf(item -> hasUnregisteredContentStaticRef(item, "enchantment", false, droppedBiomes, droppedStructures,
					droppedRecipes, definedRecipes, droppedLootTables, definedLootTables,
					droppedAdvancements, definedAdvancements, droppedPredicates, definedPredicates,
					droppedItemModifiers, definedItemModifiers, droppedVillagerTrades, definedVillagerTrades));
				if (list.size() != before) {
					modified = true;
					if (list.isEmpty()) {
						it.remove();
					}
				}
			} else if (hasUnregisteredContentStaticRef(val, "enchantment", false, droppedBiomes, droppedStructures,
					droppedRecipes, definedRecipes, droppedLootTables, definedLootTables,
					droppedAdvancements, definedAdvancements, droppedPredicates, definedPredicates,
					droppedItemModifiers, definedItemModifiers, droppedVillagerTrades, definedVillagerTrades)) {
				it.remove();
				modified = true;
			}
		}
		return modified;
	}

	private static boolean isLoaderConditionKey(final String key) {
		return "fabric:load_conditions".equals(key) || "neoforge:conditions".equals(key) || "forge:conditions".equals(key);
	}

	@SuppressWarnings("unchecked")
	private static boolean sanitizeDynamicBlockStateProperties(final Object node) {
		if (node instanceof Map<?, ?> rawMap) {
			Map<String, Object> map = (Map<String, Object>) rawMap;
			boolean changed = false;
			Object idObj = map.get("id");
			if (!(idObj instanceof String)) {
				idObj = map.get("Name");
			}
			if (idObj instanceof String blockId && isNonVanillaCodecId(blockId)
					&& WebModDynamicRegistry.isRegisteredBlockId(blockId)) {
				String propKey = map.containsKey("properties") ? "properties"
					: (map.containsKey("Properties") ? "Properties" : null);
				if (propKey != null && map.get(propKey) instanceof Map<?, ?> rawProps) {
					Map<String, Object> props = (Map<String, Object>) rawProps;
					Iterator<Map.Entry<String, Object>> pit = props.entrySet().iterator();
					while (pit.hasNext()) {
						Map.Entry<String, Object> pe = pit.next();
						String pk = asString(pe.getKey());
						String pv = pe.getValue() != null ? String.valueOf(pe.getValue()) : "";
						if (!WebModDynamicRegistry.isValidBlockStatePropertyValue(blockId, pk, pv)) {
							pit.remove();
							changed = true;
						}
					}
					if (props.isEmpty()) {
						map.remove(propKey);
						changed = true;
					}
				}
			}
			for (Object v : map.values()) {
				if (sanitizeDynamicBlockStateProperties(v)) {
					changed = true;
				}
			}
			return changed;
		} else if (node instanceof List<?> list) {
			boolean changed = false;
			for (Object item : list) {
				if (sanitizeDynamicBlockStateProperties(item)) {
					changed = true;
				}
			}
			return changed;
		}
		return false;
	}

	private static boolean hasUnregisteredFeatureRef(
			final Object node,
			final Set<String> droppedConfigured,
			final Set<String> droppedPlaced,
			final Set<String> definedConfigured,
			final Set<String> definedPlaced) {
		if (node instanceof Map<?, ?> map) {
			Object typeObj = map.get("type");
			if (typeObj instanceof String typeStr) {
				String shortType = stripMinecraftPrefix(typeStr);
				if ("multiface_growth".equals(shortType)) {
					// MC 26.3 MultifaceGrowthFeature.validateBlock rejects any Block that is not a
					// MultifaceSpreadeableBlock, so non-vanilla dynamic WebModBlock placeholders fail codec validation.
					Object blockObj = map.get("block");
					if (blockObj == null && map.get("config") instanceof Map<?, ?> cfgMap) {
						blockObj = cfgMap.get("block");
					}
					if (blockObj instanceof String blockStr && isNonVanillaCodecId(blockStr)) {
						return true;
					}
				} else if ("spring_feature".equals(shortType)) {
					Object stateObj = map.get("state");
					if (stateObj == null && map.get("config") instanceof Map<?, ?> cfgMap) {
						stateObj = cfgMap.get("state");
					}
					if (stateObj instanceof String fluidStr && isNonVanillaCodecId(fluidStr)
							&& !WebModDynamicRegistry.isRegisteredFluidId(fluidStr)) {
						return true;
					}
					if (stateObj instanceof Map<?, ?> sm) {
						Object fId = sm.get("id");
						if (fId == null) {
							fId = sm.get("Name");
						}
						if (fId instanceof String fluidStr && isNonVanillaCodecId(fluidStr)
								&& !WebModDynamicRegistry.isRegisteredFluidId(fluidStr)) {
							return true;
						}
					}
				}
			}
			for (Map.Entry<?, ?> e : map.entrySet()) {
				String k = asString(e.getKey());
				if (isLoaderConditionKey(k) || "tag".equals(k)) {
					continue;
				}
				Object v = e.getValue();
				if ("type".equals(k) || "predicate_type".equals(k)) {
					if (v instanceof String s && isNonVanillaCodecId(s)) {
						return true;
					}
				} else if ("fluid".equals(k)) {
					if (v instanceof String s && isNonVanillaCodecId(s)
							&& !WebModDynamicRegistry.isRegisteredFluidId(s)) {
						return true;
					}
				} else if ("entity".equals(k)) {
					if (v instanceof String s && isNonVanillaCodecId(s)
							&& !WebModDynamicRegistry.isRegisteredEntityId(s)) {
						return true;
					}
				} else if ("Name".equals(k) || "id".equals(k)
						|| "state".equals(k) || "block".equals(k) || "valid_blocks".equals(k)) {
					if (v instanceof String s && isUnregisteredBlockId(s)) {
						return true;
					}
					if (v instanceof List<?> list && "valid_blocks".equals(k)) {
						for (Object item : list) {
							if (item instanceof String s && isUnregisteredBlockId(s)) {
								return true;
							}
						}
					}
				} else if ("sound".equals(k)) {
					if (v instanceof String s && isUnregisteredSoundId(s)) {
						return true;
					}
				} else if ("data".equals(k)) {
					// Weighted entries can hold either a block ID ("biomesoplenty:maple_leaf_litter") or a feature ref ("terralith:skylands/mega_tree").
					if (v instanceof String s && isUnregisteredBlockId(s)) {
						if (droppedConfigured.contains(s) || droppedPlaced.contains(s)
								|| (!definedConfigured.contains(s) && !definedPlaced.contains(s))) {
							return true;
						}
					}
				} else if ("blocks".equals(k) || "can_be_placed_on".equals(k)) {
					if (v instanceof String s && isUnregisteredBlockId(s)) {
						return true;
					}
					if (v instanceof List<?> list) {
						for (Object item : list) {
							if (item instanceof String s && isUnregisteredBlockId(s)) {
								return true;
							}
						}
					}
				} else if ("feature".equals(k) || "default".equals(k)) {
					if (v instanceof String s) {
						if (droppedConfigured.contains(s) || droppedPlaced.contains(s)) {
							return true;
						}
						if (isNonVanillaCodecId(s) && !definedConfigured.contains(s) && !definedPlaced.contains(s)) {
							return true;
						}
					}
				} else if ("features".equals(k) && v instanceof List<?> list) {
					for (Object item : list) {
						if (item instanceof String s) {
							if (droppedConfigured.contains(s) || droppedPlaced.contains(s)) {
								return true;
							}
							if (isNonVanillaCodecId(s) && !definedConfigured.contains(s) && !definedPlaced.contains(s)) {
								return true;
							}
						}
					}
				}
				if (hasUnregisteredFeatureRef(v, droppedConfigured, droppedPlaced, definedConfigured, definedPlaced)) {
					return true;
				}
			}
		} else if (node instanceof List<?> list) {
			for (Object item : list) {
				if (hasUnregisteredFeatureRef(item, droppedConfigured, droppedPlaced, definedConfigured, definedPlaced)) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * Generically lowers common custom mod feature JSON schemas (custom tree features that carry
	 * {@code trunk_provider} + {@code foliage_provider}, and custom lake features that carry
	 * {@code fluid} + {@code barrier}) into standard vanilla MC 26.3 {@code minecraft:tree} and
	 * {@code minecraft:lake} configurations so modded biomes generate their real trees and fluid lakes.
	 */
	@SuppressWarnings("unchecked")
	private static boolean tryLowerCustomFeatureToVanilla(final Map<String, Object> root) {
		Object typeObj = root.get("type");
		if (!(typeObj instanceof String typeStr) || !isNonVanillaCodecId(typeStr)) {
			return false;
		}
		Map<String, Object> src = root;
		if (root.get("config") instanceof Map<?, ?> cfgMap) {
			src = (Map<String, Object>) cfgMap;
		}
		String lowerType = typeStr.toLowerCase(Locale.ROOT);
		Object trunkProv = src.get("trunk_provider");
		Object foliageProv = src.get("foliage_provider");
		if (trunkProv instanceof Map<?, ?> && foliageProv instanceof Map<?, ?>) {
			Map<String, Object> trunkState = unwrapStateProviderBlockState((Map<?, ?>) trunkProv);
			Map<String, Object> foliageState = unwrapStateProviderBlockState((Map<?, ?>) foliageProv);
			if (trunkState != null && foliageState != null) {
				int minH = readIntField(src, "min_height", 4);
				int maxH = readIntField(src, "max_height", Math.max(minH + 2, 7));
				int baseH = Math.max(3, Math.min(20, minH));
				int randA = Math.max(0, Math.min(12, maxH - baseH));
				int radius = lowerType.contains("mega") || lowerType.contains("redwood") || lowerType.contains("giant") ? 3 : 2;
				int fHeight = lowerType.contains("pine") || lowerType.contains("fir") || lowerType.contains("spruce") || lowerType.contains("cypress") ? 4 : 3;

				Map<String, Object> trunkPlacer = new LinkedHashMap<>();
				trunkPlacer.put("type", "minecraft:straight_trunk_placer");
				trunkPlacer.put("base_height", baseH);
				trunkPlacer.put("height_rand_a", randA);
				trunkPlacer.put("height_rand_b", 0);

				Map<String, Object> foliagePlacer = new LinkedHashMap<>();
				foliagePlacer.put("type", "minecraft:blob_foliage_placer");
				foliagePlacer.put("radius", radius);
				foliagePlacer.put("offset", 0);
				foliagePlacer.put("height", fHeight);

				Map<String, Object> minSize = new LinkedHashMap<>();
				minSize.put("type", "minecraft:two_layers_feature_size");
				minSize.put("limit", 1);
				minSize.put("lower_size", 0);
				minSize.put("upper_size", 1);

				root.clear();
				root.put("type", "minecraft:tree");
				root.put("below_trunk_provider", "minecraft:soil_beneath_tree");
				root.put("decorators", new ArrayList<>());
				root.put("foliage_placer", foliagePlacer);
				root.put("foliage_provider", foliageState);
				root.put("ignore_vines", Boolean.TRUE);
				root.put("minimum_size", minSize);
				root.put("trunk_placer", trunkPlacer);
				root.put("trunk_provider", trunkState);
				return true;
			}
		}
		if (lowerType.contains("lake") && src.get("fluid") instanceof Map<?, ?> fluidMap
				&& src.get("barrier") instanceof Map<?, ?> barrierMap) {
			Map<String, Object> fluidState = unwrapStateProviderBlockState(fluidMap);
			Map<String, Object> barrierState = unwrapStateProviderBlockState(barrierMap);
			if (fluidState != null && barrierState != null) {
				Map<String, Object> canPlace = new LinkedHashMap<>();
				canPlace.put("type", "minecraft:true");

				Map<String, Object> featTag = new LinkedHashMap<>();
				featTag.put("type", "minecraft:matching_block_tag");
				featTag.put("tag", "minecraft:features_cannot_replace");
				Map<String, Object> canRepAir = new LinkedHashMap<>();
				canRepAir.put("type", "minecraft:not");
				canRepAir.put("predicate", featTag);

				Map<String, Object> barTag = new LinkedHashMap<>();
				barTag.put("type", "minecraft:matching_block_tag");
				barTag.put("tag", "minecraft:lava_pool_stone_cannot_replace");
				Map<String, Object> canRepBar = new LinkedHashMap<>();
				canRepBar.put("type", "minecraft:not");
				canRepBar.put("predicate", barTag);

				root.clear();
				root.put("type", "minecraft:lake");
				root.put("fluid", fluidState);
				root.put("barrier", barrierState);
				root.put("can_place_feature", canPlace);
				root.put("can_replace_with_air_or_fluid", canRepAir);
				root.put("can_replace_with_barrier", canRepBar);
				return true;
			}
		}
		return false;
	}

	private static Map<String, Object> unwrapStateProviderBlockState(final Map<?, ?> m) {
		if (m == null) {
			return null;
		}
		if (m.get("id") instanceof String s && !s.isEmpty() && !isUnregisteredBlockId(s)) {
			Map<String, Object> out = new LinkedHashMap<>();
			out.put("id", s);
			if (m.get("properties") instanceof Map<?, ?> props && !props.isEmpty()) {
				Map<String, Object> cp = new LinkedHashMap<>();
				for (Map.Entry<?, ?> pe : props.entrySet()) {
					cp.put(String.valueOf(pe.getKey()), String.valueOf(pe.getValue()));
				}
				out.put("properties", cp);
			}
			return out;
		}
		if (m.get("state") instanceof Map<?, ?> inner) {
			return unwrapStateProviderBlockState(inner);
		}
		return null;
	}

	private static int readIntField(final Map<String, Object> m, final String key, final int defVal) {
		Object v = m.get(key);
		if (v instanceof Number n) {
			return n.intValue();
		}
		return defVal;
	}

	private static boolean hasUnregisteredPlacedFeatureRef(
			final Map<?, ?> root,
			final Set<String> droppedConfigured,
			final Set<String> droppedPlaced,
			final Set<String> definedConfigured,
			final Set<String> definedPlaced) {
		Object feat = root.get("feature");
		if (feat instanceof String s) {
			if (droppedConfigured.contains(s) || droppedPlaced.contains(s)) {
				return true;
			}
			if (isNonVanillaCodecId(s) && !definedConfigured.contains(s)) {
				return true;
			}
		} else if (feat != null && hasUnregisteredFeatureRef(feat, droppedConfigured, droppedPlaced, definedConfigured, definedPlaced)) {
			return true;
		}
		Object placement = root.get("placement");
		return placement != null && hasUnregisteredFeatureRef(placement, droppedConfigured, droppedPlaced, definedConfigured, definedPlaced);
	}

	/**
	 * Strip unregistered optional biome attributes (custom music/ambient sounds, custom ambient
	 * particles, custom carvers, custom spawner entity types) in place so unbaked biome mods like
	 * Biomes O' Plenty keep 100% of their biomes instead of dropping biomes over custom audio/particles.
	 */
	@SuppressWarnings("unchecked")
	private static boolean sanitizeBiomeOptionalRefs(final Map<String, Object> root, final Set<String> definedCarvers) {
		boolean modified = false;
		// 1. MC 26.3 environment attributes map (background_music, ambient_sounds, ambient_particles, etc.)
		Object attrsObj = root.get("attributes");
		if (attrsObj instanceof Map<?, ?> rawAttrs) {
			Map<String, Object> attrs = (Map<String, Object>) rawAttrs;
			Iterator<Map.Entry<String, Object>> ait = attrs.entrySet().iterator();
			while (ait.hasNext()) {
				Map.Entry<String, Object> ae = ait.next();
				String attrKey = asString(ae.getKey());
				Object attrVal = ae.getValue();
				if (isNonVanillaCodecId(attrKey)) {
					ait.remove();
					modified = true;
					continue;
				}
				if ("minecraft:visual/ambient_particles".equals(attrKey) && attrVal instanceof List<?> rawList) {
					List<Object> plist = (List<Object>) rawList;
					int before = plist.size();
					plist.removeIf(item -> hasUnregisteredBiomeCoreRef(item, definedCarvers));
					if (plist.size() != before) {
						modified = true;
						if (plist.isEmpty()) {
							ait.remove();
						}
					}
				} else if (hasUnregisteredBiomeCoreRef(attrVal, definedCarvers)) {
					ait.remove();
					modified = true;
				}
			}
		}
		// 2. Legacy effects map (music, ambient_sound, mood_sound, additions_sound, particle)
		Object effectsObj = root.get("effects");
		if (effectsObj instanceof Map<?, ?> rawEffects) {
			Map<String, Object> effects = (Map<String, Object>) rawEffects;
			String[] optKeys = { "music", "ambient_sound", "mood_sound", "additions_sound", "particle" };
			for (String ok : optKeys) {
				if (effects.containsKey(ok) && hasUnregisteredBiomeCoreRef(effects.get(ok), definedCarvers)) {
					effects.remove(ok);
					modified = true;
				}
			}
		}
		// 3. Carvers (strip unregistered non-vanilla carvers instead of dropping the whole biome)
		Object carversObj = root.get("carvers");
		if (carversObj instanceof String cs) {
			if (isNonVanillaCodecId(cs) && !definedCarvers.contains(cs)) {
				root.put("carvers", new ArrayList<>());
				modified = true;
			}
		} else if (carversObj instanceof List<?> rawCarvers) {
			List<Object> clist = (List<Object>) rawCarvers;
			int before = clist.size();
			clist.removeIf(item -> item instanceof String s && isNonVanillaCodecId(s) && !definedCarvers.contains(s));
			if (clist.size() != before) {
				modified = true;
			}
		} else if (carversObj instanceof Map<?, ?> rawCarverMap) {
			for (Object stepVal : rawCarverMap.values()) {
				if (stepVal instanceof List<?> rawStep) {
					List<Object> step = (List<Object>) rawStep;
					int before = step.size();
					step.removeIf(item -> item instanceof String s && isNonVanillaCodecId(s) && !definedCarvers.contains(s));
					if (step.size() != before) {
						modified = true;
					}
				}
			}
		}
		// 4. Spawners (strip custom unregistered entity types so vanilla mobs in the biome still spawn)
		Object spawnersObj = root.get("spawners");
		if (spawnersObj instanceof Map<?, ?> rawSpawners) {
			for (Object catVal : rawSpawners.values()) {
				if (catVal instanceof List<?> rawSpawns) {
					List<Object> spawns = (List<Object>) rawSpawns;
					int before = spawns.size();
					spawns.removeIf(item -> item instanceof Map<?, ?> sm
						&& sm.get("type") instanceof String t && isNonVanillaCodecId(t));
					if (spawns.size() != before) {
						modified = true;
					}
				}
			}
		}
		// 5. Spawn costs (strip custom entity keys)
		Object costsObj = root.get("spawn_costs");
		if (costsObj instanceof Map<?, ?> rawCosts) {
			Map<String, Object> costs = (Map<String, Object>) rawCosts;
			int before = costs.size();
			costs.keySet().removeIf(ModJarInspector::isNonVanillaCodecId);
			if (costs.size() != before) {
				modified = true;
			}
		}
		return modified;
	}

	private static boolean hasUnregisteredBiomeCoreRef(final Object node, final Set<String> definedCarvers) {
		if (node instanceof Map<?, ?> map) {
			for (Map.Entry<?, ?> e : map.entrySet()) {
				String k = asString(e.getKey());
				if (isLoaderConditionKey(k) || "features".equals(k)) {
					continue;
				}
				Object v = e.getValue();
				if ("sound".equals(k) || "sound_event".equals(k)) {
					if (v instanceof String s && isUnregisteredSoundId(s)) {
						return true;
					}
				} else if ("carvers".equals(k)) {
					if (v instanceof String s && isNonVanillaCodecId(s) && !definedCarvers.contains(s)) {
						return true;
					}
					if (v instanceof List<?> list) {
						for (Object item : list) {
							if (item instanceof String s && isNonVanillaCodecId(s) && !definedCarvers.contains(s)) {
								return true;
							}
						}
					}
				} else if ("type".equals(k)) {
					if (v instanceof String s && isNonVanillaCodecId(s)) {
						return true;
					}
				} else if ("particle".equals(k) && v instanceof Map<?, ?> pm) {
					Object pt = pm.get("type");
					if (pt instanceof String s && isNonVanillaCodecId(s)) {
						return true;
					}
				}
				if (hasUnregisteredBiomeCoreRef(v, definedCarvers)) {
					return true;
				}
			}
		} else if (node instanceof List<?> list) {
			for (Object item : list) {
				if (hasUnregisteredBiomeCoreRef(item, definedCarvers)) {
					return true;
				}
			}
		}
		return false;
	}

	@SuppressWarnings("unchecked")
	private static boolean pruneBiomeDroppedFeatures(
			final Map<String, Object> root, final Set<String> droppedPlaced, final Set<String> definedPlaced) {
		Object featuresObj = root.get("features");
		if (!(featuresObj instanceof List<?> steps)) {
			return false;
		}
		boolean modified = false;
		for (Object stepObj : steps) {
			if (!(stepObj instanceof List<?> rawStep)) {
				continue;
			}
			List<Object> step = (List<Object>) rawStep;
			Iterator<Object> it = step.iterator();
			while (it.hasNext()) {
				Object item = it.next();
				if (item instanceof String s) {
					if (droppedPlaced.contains(s) || (isNonVanillaCodecId(s) && !definedPlaced.contains(s))) {
						it.remove();
						modified = true;
					}
				}
			}
		}
		return modified;
	}

	private static final Set<String> DENSITY_FUNCTION_REF_KEYS = Set.of(
		"argument", "argument1", "argument2", "input", "density_function",
		"left", "right", "coordinate", "value", "min", "max",
		"shift_x", "shift_y", "shift_z", "when_in_range", "when_out_of_range",
		"density", "upper_bound", "lower_bound", "function",
		"first", "second", "alpha",
		"barrier", "exclusion", "fluid_level_floodedness", "fluid_level_spread", "lava", "surface_level",
		"initial_density_without_jaggedness", "final_density",
		"temperature", "vegetation", "continents", "erosion", "depth", "ridges",
		"vein_toggle", "vein_ridged", "vein_gap"
	);

	private static Double defaultTectonicConfigConstant(final String key) {
		if (key == null) {
			return null;
		}
		return switch (key) {
			case "vertical_scale" -> 1.125;
			case "elevation_boost" -> 0.0;
			case "min_y" -> -64.0;
			case "max_y" -> 320.0;
			case "lava_tunnels" -> 1.0;
			case "ocean_offset" -> -0.8;
			case "alternate_erosion_scale" -> 1.0;
			case "underground_rivers" -> -1.0;
			case "flat_terrain_skew" -> 0.1;
			case "rolling_hills" -> 1.0;
			case "jungle_pillars" -> 1.0;
			case "ocean_depth" -> -0.22;
			case "deep_ocean_depth" -> -0.45;
			case "depth_cutoff_start" -> 0.1;
			case "depth_cutoff_size" -> 0.1;
			case "cheese_enabled" -> 1.0;
			case "cheese_additive" -> 0.27;
			case "noodle_enabled" -> 1.0;
			case "noodle_additive" -> -0.075;
			case "spaghetti_enabled" -> 1.0;
			default -> null;
		};
	}

	private static Double defaultTectonicConfigNoiseScale(final String key) {
		if (key == null) {
			return null;
		}
		return switch (key) {
			case "continents" -> 0.13;
			case "erosion", "ridge", "temperature", "vegetation", "island" -> 0.25;
			default -> null;
		};
	}

	/**
	 * Lowers Tectonic's config-backed custom density functions ({@code tectonic:config_constant},
	 * {@code tectonic:config_noise}, {@code tectonic:config_clamp}) into vanilla MC 26.3 density
	 * functions using Tectonic's default config values so Tectonic's overworld terrain generates
	 * cleanly without requiring server-side custom codec registration.
	 */
	@SuppressWarnings("unchecked")
	private static boolean tryLowerCustomDensityFunctions(final Object node, final int depth) {
		if (node == null || depth > 48) {
			return false;
		}
		boolean changed = false;
		if (node instanceof Map<?, ?> rawMap) {
			Map<String, Object> m = (Map<String, Object>) rawMap;
			String type = asString(m.get("type"));
			if ("tectonic:config_constant".equals(type)) {
				Double val = defaultTectonicConfigConstant(asString(m.get("key")));
				if (val != null) {
					m.clear();
					m.put("type", "minecraft:constant");
					m.put("value", val);
					return true;
				}
			} else if ("tectonic:config_noise".equals(type)) {
				Double xzScale = defaultTectonicConfigNoiseScale(asString(m.get("key")));
				Object noise = m.get("noise");
				Object shiftX = m.get("shift_x");
				Object shiftZ = m.get("shift_z");
				if (xzScale != null && noise instanceof String) {
					m.clear();
					m.put("type", "minecraft:noise");
					m.put("noise", noise);
					m.put("shift_x", shiftX != null ? shiftX : Integer.valueOf(0));
					m.put("shift_z", shiftZ != null ? shiftZ : Integer.valueOf(0));
					m.put("xz_scale", xzScale);
					m.put("y_scale", Double.valueOf(0.0));
					changed = true;
				}
			} else if ("tectonic:config_clamp".equals(type) && m.containsKey("input")) {
				Object input = m.get("input");
				Object minObj = m.get("min");
				Object maxObj = m.get("max");
				double minVal = (minObj instanceof Number n) ? n.doubleValue() : -0.6942;
				double maxVal = (maxObj instanceof Number n) ? n.doubleValue() : 1.872;
				m.clear();
				m.put("type", "minecraft:clamp");
				m.put("input", input);
				m.put("min", Double.valueOf(minVal));
				m.put("max", Double.valueOf(maxVal));
				changed = true;
			} else if ("lithostitched:cellular".equals(type)) {
				double fallbackVal = 0.0;
				if (m.get("condition") instanceof Map<?, ?> condMap && condMap.get("fallback_value") instanceof Number fn) {
					fallbackVal = fn.doubleValue();
				}
				m.clear();
				m.put("type", "minecraft:constant");
				m.put("value", Double.valueOf(fallbackVal));
				return true;
			} else if ("lithostitched:shift".equals(type) && m.containsKey("input")) {
				Object input = m.get("input");
				m.clear();
				m.put("type", "minecraft:cache");
				m.put("input", input);
				changed = true;
			}
			for (Object v : m.values()) {
				if (tryLowerCustomDensityFunctions(v, depth + 1)) {
					changed = true;
				}
			}
		} else if (node instanceof List<?> list) {
			for (Object item : list) {
				if (tryLowerCustomDensityFunctions(item, depth + 1)) {
					changed = true;
				}
			}
		}
		return changed;
	}

	private static boolean hasUnregisteredWorldgenStaticRef(
			final Object node, final String sub, final Set<String> droppedBiomes,
			final Set<String> droppedConfigured, final Set<String> droppedPlaced,
			final Set<String> definedConfigured, final Set<String> definedPlaced,
			final Set<String> droppedDensity, final Set<String> definedDensity,
			final Set<String> droppedMaterialRules, final Set<String> definedMaterialRules,
			final Set<String> droppedProcessors, final Set<String> definedProcessors,
			final Set<String> droppedPools, final Set<String> definedPools,
			final Set<String> droppedStructures, final Set<String> definedStructures) {
		if (node instanceof Map<?, ?> map) {
			for (Map.Entry<?, ?> e : map.entrySet()) {
				String k = asString(e.getKey());
				if (isLoaderConditionKey(k)) {
					continue;
				}
				Object v = e.getValue();
				if ("Name".equals(k) || "block".equals(k)
						|| ("id".equals(k) && (map.size() == 1 || (map.size() == 2 && map.get("properties") instanceof Map<?, ?>)))) {
					if (v instanceof String s && isUnregisteredBlockId(s)) {
						return true;
					}
				} else if ("fluid".equals(k) || "entity".equals(k) || "entity_type".equals(k)) {
					if (v instanceof String s && isNonVanillaCodecId(s)) {
						return true;
					}
				} else if ("type".equals(k) || "predicate_type".equals(k) || "processor_type".equals(k)
						|| "element_type".equals(k) || "enhanced_terrain_adaptation".equals(k)) {
					if (v instanceof String s && isNonVanillaCodecId(s)) {
						return true;
					}
				} else if ("processors".equals(k)) {
					if (v instanceof String s && isDroppedOrMissingDynamicId(s, droppedProcessors, definedProcessors)) {
						return true;
					}
				} else if ("start_pool".equals(k) || ("fallback".equals(k) && "template_pool".equals(sub)) || "pool".equals(k)) {
					if (v instanceof String s && isDroppedOrMissingDynamicId(s, droppedPools, definedPools)) {
						return true;
					}
				} else if ("structure".equals(k) && "structure_set".equals(sub)) {
					if (v instanceof String s && isDroppedOrMissingDynamicId(s, droppedStructures, definedStructures)) {
						return true;
					}
				} else if ("feature".equals(k) && "template_pool".equals(sub)) {
					if (v instanceof String s && (droppedConfigured.contains(s) || droppedPlaced.contains(s)
							|| (isNonVanillaCodecId(s) && !definedConfigured.contains(s) && !definedPlaced.contains(s)))) {
						return true;
					}
				} else if (DENSITY_FUNCTION_REF_KEYS.contains(k)
						&& ("density_function".equals(sub) || "noise_settings".equals(sub))) {
					if (v instanceof String s && isDroppedOrMissingDynamicId(s, droppedDensity, definedDensity)) {
						return true;
					}
				} else if (("surface_rule".equals(k) || "material_rule".equals(k) || "rule".equals(k)
						|| "then_run".equals(k) || "sequence".equals(k))
						&& ("material_rule".equals(sub) || "noise_settings".equals(sub))) {
					if (v instanceof String s && isDroppedOrMissingDynamicId(s, droppedMaterialRules, definedMaterialRules)) {
						return true;
					}
					if (v instanceof List<?> list) {
						for (Object item : list) {
							if (item instanceof String s && isDroppedOrMissingDynamicId(s, droppedMaterialRules, definedMaterialRules)) {
								return true;
							}
						}
					}
				} else if ("biome".equals(k) || "biomes".equals(k)) {
					if (v instanceof String s && droppedBiomes.contains(s)) {
						return true;
					}
					if (v instanceof List<?> list) {
						for (Object item : list) {
							if (item instanceof String s && droppedBiomes.contains(s)) {
								return true;
							}
						}
					}
				} else if ("multi_noise_biome_source_parameter_list".equals(sub) && "preset".equals(k)) {
					if (v instanceof String s && isNonVanillaCodecId(s)) {
						return true;
					}
				}
				if (hasUnregisteredWorldgenStaticRef(v, sub, droppedBiomes,
						droppedConfigured, droppedPlaced, definedConfigured, definedPlaced,
						droppedDensity, definedDensity, droppedMaterialRules, definedMaterialRules,
						droppedProcessors, definedProcessors,
						droppedPools, definedPools, droppedStructures, definedStructures)) {
					return true;
				}
			}
		} else if (node instanceof List<?> list) {
			for (Object item : list) {
				if (hasUnregisteredWorldgenStaticRef(item, sub, droppedBiomes,
						droppedConfigured, droppedPlaced, definedConfigured, definedPlaced,
						droppedDensity, definedDensity, droppedMaterialRules, definedMaterialRules,
						droppedProcessors, definedProcessors,
						droppedPools, definedPools, droppedStructures, definedStructures)) {
					return true;
				}
			}
		}
		return false;
	}

	private static boolean hasUnregisteredDimensionTypeRef(
			final Map<?, ?> dt, final Set<String> droppedTimelines, final Set<String> definedTimelines) {
		Object clock = dt.get("default_clock");
		if (clock instanceof String s && isNonVanillaCodecId(s)) {
			return true;
		}
		Object timelines = dt.get("timelines");
		if (timelines instanceof String s && isDroppedOrMissingDynamicId(s, droppedTimelines, definedTimelines)) {
			return true;
		}
		if (timelines instanceof List<?> list) {
			for (Object item : list) {
				if (item instanceof String s && isDroppedOrMissingDynamicId(s, droppedTimelines, definedTimelines)) {
					return true;
				}
			}
		}
		Object attrs = dt.get("attributes");
		if (attrs instanceof Map<?, ?> attrMap) {
			for (Map.Entry<?, ?> e : attrMap.entrySet()) {
				String key = asString(e.getKey());
				if (isNonVanillaCodecId(key)) {
					return true;
				}
				if (e.getValue() instanceof Map<?, ?> am) {
					Object mod = am.get("modifier");
					if (mod instanceof String ms && isNonVanillaCodecId(ms)) {
						return true;
					}
				}
			}
		}
		return false;
	}

	private static boolean hasUnregisteredDimensionStemRef(
			final Map<?, ?> stem,
			final Set<String> droppedDimensionTypes, final Set<String> definedDimensionTypes,
			final Set<String> droppedTimelines, final Set<String> definedTimelines,
			final Set<String> droppedNoiseSettings,
			final Set<String> droppedMultiNoisePresets, final Set<String> definedMultiNoisePresets,
			final Set<String> droppedBiomes,
			final Set<String> droppedConfigured, final Set<String> droppedPlaced,
			final Set<String> definedConfigured, final Set<String> definedPlaced,
			final Set<String> droppedDensity, final Set<String> definedDensity,
			final Set<String> droppedProcessors, final Set<String> definedProcessors,
			final Set<String> droppedPools, final Set<String> definedPools,
			final Set<String> droppedStructures, final Set<String> definedStructures) {
		Object dimType = stem.get("type");
		if (dimType instanceof String s) {
			if (isDroppedOrMissingDynamicId(s, droppedDimensionTypes, definedDimensionTypes)) {
				return true;
			}
		} else if (dimType instanceof Map<?, ?> inlineDt
				&& hasUnregisteredDimensionTypeRef(inlineDt, droppedTimelines, definedTimelines)) {
			return true;
		}
		Object genObj = stem.get("generator");
		if (!(genObj instanceof Map<?, ?> gen)) {
			return false;
		}
		Object genType = gen.get("type");
		if (genType instanceof String gs && !VANILLA_CHUNK_GENERATOR_TYPES.contains(stripMinecraftPrefix(gs))) {
			return true;
		}
		Object settings = gen.get("settings");
		if (settings instanceof String ss && droppedNoiseSettings.contains(ss)) {
			return true;
		}
		Object bsObj = gen.get("biome_source");
		if (bsObj instanceof Map<?, ?> bs) {
			Object bsType = bs.get("type");
			if (bsType instanceof String bst && !VANILLA_BIOME_SOURCE_TYPES.contains(stripMinecraftPrefix(bst))) {
				return true;
			}
			Object preset = bs.get("preset");
			if (preset instanceof String ps
					&& isDroppedOrMissingDynamicId(ps, droppedMultiNoisePresets, definedMultiNoisePresets)) {
				return true;
			}
		}
		return hasUnregisteredWorldgenStaticRef(gen, "dimension", droppedBiomes,
			droppedConfigured, droppedPlaced, definedConfigured, definedPlaced,
			droppedDensity, definedDensity, Collections.emptySet(), Collections.emptySet(),
			droppedProcessors, definedProcessors,
			droppedPools, definedPools, droppedStructures, definedStructures);
	}

	private static boolean hasUnregisteredWorldPresetRef(
			final Map<?, ?> root,
			final Set<String> droppedDimensionTypes, final Set<String> definedDimensionTypes,
			final Set<String> droppedTimelines, final Set<String> definedTimelines,
			final Set<String> droppedNoiseSettings,
			final Set<String> droppedMultiNoisePresets, final Set<String> definedMultiNoisePresets,
			final Set<String> droppedBiomes,
			final Set<String> droppedConfigured, final Set<String> droppedPlaced,
			final Set<String> definedConfigured, final Set<String> definedPlaced,
			final Set<String> droppedDensity, final Set<String> definedDensity,
			final Set<String> droppedProcessors, final Set<String> definedProcessors,
			final Set<String> droppedPools, final Set<String> definedPools,
			final Set<String> droppedStructures, final Set<String> definedStructures) {
		Object dimsObj = root.get("dimensions");
		if (!(dimsObj instanceof Map<?, ?> dims)) {
			return false;
		}
		for (Object dv : dims.values()) {
			if (dv instanceof Map<?, ?> stem && hasUnregisteredDimensionStemRef(
					stem, droppedDimensionTypes, definedDimensionTypes,
					droppedTimelines, definedTimelines, droppedNoiseSettings,
					droppedMultiNoisePresets, definedMultiNoisePresets, droppedBiomes,
					droppedConfigured, droppedPlaced, definedConfigured, definedPlaced,
					droppedDensity, definedDensity, droppedProcessors, definedProcessors,
					droppedPools, definedPools, droppedStructures, definedStructures)) {
				return true;
			}
		}
		return false;
	}

	private static boolean hasUnregisteredFlatPresetRef(
			final Map<?, ?> root, final Set<String> droppedBiomes, final Set<String> droppedStructures) {
		Object disp = root.get("display");
		if (disp instanceof String s && isUnregisteredItemId(s)) {
			return true;
		}
		Object settingsObj = root.get("settings");
		if (settingsObj instanceof Map<?, ?> st) {
			Object biome = st.get("biome");
			if (biome instanceof String s && droppedBiomes.contains(s)) {
				return true;
			}
			Object layers = st.get("layers");
			if (layers instanceof List<?> list) {
				for (Object item : list) {
					if (item instanceof Map<?, ?> lm && lm.get("block") instanceof String bs && isUnregisteredBlockId(bs)) {
						return true;
					}
				}
			}
			Object overrides = st.get("structure_overrides");
			if (overrides instanceof String s && droppedStructures.contains(s)) {
				return true;
			}
			if (overrides instanceof List<?> list) {
				for (Object item : list) {
					if (item instanceof String s && droppedStructures.contains(s)) {
						return true;
					}
				}
			}
		}
		return false;
	}

	private static boolean isDroppedOrMissingDynamicId(
			final String id, final Set<String> dropped, final Set<String> defined) {
		return dropped.contains(id) || (isNonVanillaCodecId(id) && !defined.contains(id));
	}

	private static boolean hasUnregisteredContentStaticRef(
			final Object node, final String cat, final boolean isRoot,
			final Set<String> droppedBiomes, final Set<String> droppedStructures,
			final Set<String> droppedRecipes, final Set<String> definedRecipes,
			final Set<String> droppedLootTables, final Set<String> definedLootTables,
			final Set<String> droppedAdvancements, final Set<String> definedAdvancements,
			final Set<String> droppedPredicates, final Set<String> definedPredicates,
			final Set<String> droppedItemModifiers, final Set<String> definedItemModifiers,
			final Set<String> droppedVillagerTrades, final Set<String> definedVillagerTrades) {
		if (node instanceof Map<?, ?> map) {
			String parentType = asString(map.get("type"));
			for (Map.Entry<?, ?> e : map.entrySet()) {
				String k = asString(e.getKey());
				if (isLoaderConditionKey(k) || "translate".equals(k) || "fallback".equals(k)
						|| "palette_id".equals(k) || "asset_id".equals(k) || "baby_asset_id".equals(k)
						|| "texture".equals(k) || "background".equals(k)
						|| "group".equals(k) || "random_sequence".equals(k)) {
					continue;
				}
				Object v = e.getValue();
				if ("parent".equals(k)) {
					if ("advancement".equals(cat) && v instanceof String s
							&& isDroppedOrMissingDynamicId(s, droppedAdvancements, definedAdvancements)) {
						return true;
					}
					continue;
				}
				if ("recipe".equals(k) || "recipes".equals(k)) {
					if (v instanceof String s && isDroppedOrMissingDynamicId(s, droppedRecipes, definedRecipes)) {
						return true;
					}
					if (v instanceof List<?> list) {
						for (Object item : list) {
							if (item instanceof String s && isDroppedOrMissingDynamicId(s, droppedRecipes, definedRecipes)) {
								return true;
							}
						}
					}
				} else if ("loot".equals(k) || "loot_table".equals(k)
						|| ("value".equals(k) && "loot_table".equals(cat)
								&& ("minecraft:loot_table".equals(parentType) || "loot_table".equals(parentType)))) {
					if (v instanceof String s && isDroppedOrMissingDynamicId(s, droppedLootTables, definedLootTables)) {
						return true;
					}
					if (v instanceof List<?> list) {
						for (Object item : list) {
							if (item instanceof String s && isDroppedOrMissingDynamicId(s, droppedLootTables, definedLootTables)) {
								return true;
							}
						}
					}
				} else if ("predicate".equals(k) && ("loot_table".equals(cat) || "predicate".equals(cat)
						|| "item_modifier".equals(cat) || "enchantment".equals(cat))) {
					if (v instanceof String s && isDroppedOrMissingDynamicId(s, droppedPredicates, definedPredicates)) {
						return true;
					}
				} else if ("modifier".equals(k) && ("loot_table".equals(cat) || "item_modifier".equals(cat))) {
					if (v instanceof String s && isDroppedOrMissingDynamicId(s, droppedItemModifiers, definedItemModifiers)) {
						return true;
					}
				} else if ("trades".equals(k) && "trade_set".equals(cat)) {
					if (v instanceof String s && !s.startsWith("#")
							&& isDroppedOrMissingDynamicId(s, droppedVillagerTrades, definedVillagerTrades)) {
						return true;
					}
					if (v instanceof List<?> list) {
						for (Object item : list) {
							if (item instanceof String s && !s.startsWith("#")
									&& isDroppedOrMissingDynamicId(s, droppedVillagerTrades, definedVillagerTrades)) {
								return true;
							}
						}
					}
				} else if ("sound_event".equals(k) || "sound".equals(k)) {
					if (v instanceof String s && isUnregisteredSoundId(s)) {
						return true;
					}
					if (v instanceof List<?> list) {
						for (Object item : list) {
							if (item instanceof String s && isUnregisteredSoundId(s)) {
								return true;
							}
						}
					}
				} else if ("block".equals(k) || "blocks".equals(k) || "Name".equals(k) || "state".equals(k)) {
					if (v instanceof String s && isUnregisteredBlockId(s)) {
						return true;
					}
					if (v instanceof List<?> list && "blocks".equals(k)) {
						for (Object item : list) {
							if (item instanceof String s && isUnregisteredBlockId(s)) {
								return true;
							}
						}
					}
				} else if ("item".equals(k) || "items".equals(k)
						|| "ingredient".equals(k) || "ingredients".equals(k)
						|| "base".equals(k) || "template".equals(k) || "addition".equals(k)
						|| "supported_items".equals(k) || "primary_items".equals(k)) {
					if (v instanceof String s && isUnregisteredItemId(s)) {
						return true;
					}
					if (v instanceof List<?> list && ("supported_items".equals(k) || "primary_items".equals(k)
							|| "items".equals(k) || "ingredients".equals(k))) {
						for (Object item : list) {
							if (item instanceof String s && isUnregisteredItemId(s)) {
								return true;
							}
						}
					}
				} else if ("attribute".equals(k)) {
					if (v instanceof String s && isNonVanillaAttributeId(s)) {
						return true;
					}
				} else if ("to_apply".equals(k) && "enchantment".equals(cat)) {
					if (v instanceof String s && isUnregisteredMobEffectId(s)) {
						return true;
					}
					if (v instanceof List<?> list) {
						for (Object item : list) {
							if (item instanceof String s && isUnregisteredMobEffectId(s)) {
								return true;
							}
						}
					}
				} else if ("effects".equals(k) && v instanceof Map<?, ?> effMap
						&& !(isRoot && "enchantment".equals(cat))) {
					for (Object ek : effMap.keySet()) {
						if (ek instanceof String s && isUnregisteredMobEffectId(s)) {
							return true;
						}
					}
				} else if ("potion".equals(k) || "potions".equals(k)) {
					if (v instanceof String s && isUnregisteredPotionId(s)) {
						return true;
					}
					if (v instanceof List<?> list && "potions".equals(k)) {
						for (Object item : list) {
							if (item instanceof String s && isUnregisteredPotionId(s)) {
								return true;
							}
						}
					}
				} else if ("effect".equals(k)) {
					if (v instanceof String s && isUnregisteredMobEffectId(s)) {
						return true;
					}
				} else if ("entity".equals(k) || "entity_type".equals(k) || "minecraft:entity_type".equals(k)
						|| "trigger".equals(k) || "fabric:type".equals(k)
						|| "neoforge:ingredient_type".equals(k) || "forge:type".equals(k)
						|| "condition".equals(k) || "function".equals(k)
						|| "fluid".equals(k)) {
					if (v instanceof String s && isNonVanillaCodecId(s)) {
						return true;
					}
					if (v instanceof List<?> list && "entity".equals(k)) {
						for (Object item : list) {
							if (item instanceof String s && isNonVanillaCodecId(s)) {
								return true;
							}
						}
					}
				} else if ("key".equals(k) && "recipe".equals(cat) && v instanceof Map<?, ?> keyMap) {
					if (containsAnyUnregisteredItemId(keyMap)) {
						return true;
					}
				} else if ("biomes".equals(k) && !droppedBiomes.isEmpty()) {
					if (v instanceof String s && droppedBiomes.contains(s)) {
						return true;
					}
					if (v instanceof List<?> list) {
						for (Object item : list) {
							if (item instanceof String s && droppedBiomes.contains(s)) {
								return true;
							}
						}
					}
				} else if ("structures".equals(k) && !droppedStructures.isEmpty()) {
					if (v instanceof String s && droppedStructures.contains(s)) {
						return true;
					}
					if (v instanceof List<?> list) {
						for (Object item : list) {
							if (item instanceof String s && droppedStructures.contains(s)) {
								return true;
							}
						}
					}
				} else if ("id".equals(k) && ("villager_trade".equals(cat) || "recipe".equals(cat)
						|| "advancement".equals(cat) || "loot_table".equals(cat) || "trial_spawner".equals(cat))) {
					if (v instanceof String s) {
						if (map.containsKey("operation") && map.containsKey("amount")) {
							// AttributeModifier id is an arbitrary unique identifier; attribute/type is validated separately.
						} else if ("trial_spawner".equals(cat) || map.containsKey("duration") || map.containsKey("amplifier")) {
							if (isNonVanillaCodecId(s)) {
								return true;
							}
						} else if (map.get("properties") instanceof Map<?, ?>) {
							if (isUnregisteredBlockId(s)) {
								return true;
							}
						} else if (isUnregisteredItemId(s)) {
							return true;
						}
					}
				} else if ("name".equals(k) && "loot_table".equals(cat)) {
					if (parentType.isEmpty() || "minecraft:item".equals(parentType) || "item".equals(parentType)) {
						if (v instanceof String s && isUnregisteredItemId(s)) {
							return true;
						}
					} else if ("minecraft:loot_table".equals(parentType) || "loot_table".equals(parentType)) {
						if (v instanceof String s && isDroppedOrMissingDynamicId(s, droppedLootTables, definedLootTables)) {
							return true;
						}
					}
				} else if ("type".equals(k) && ("recipe".equals(cat) || "enchantment".equals(cat)
						|| "loot_table".equals(cat) || "villager_trade".equals(cat) || "trade_set".equals(cat)
						|| "predicate".equals(cat) || "item_modifier".equals(cat) || "timeline".equals(cat)
						|| "advancement".equals(cat)
						|| "context_int_provider".equals(cat) || "context_float_provider".equals(cat)
						|| "enchantment_provider".equals(cat) || "slot_source".equals(cat)
						|| "block_transformer".equals(cat) || "block_state_provider".equals(cat)
						|| "sulfur_cube_archetype".equals(cat))) {
					boolean isAttrModEntry = map.containsKey("operation") && map.containsKey("amount");
					if (v instanceof String s) {
						if ("context_int_provider".equals(cat)) {
							if (isNonVanillaCodecId(s)
									|| (!WebModDynamicRegistry.isKnownContextIntProviderType(s)
										&& !WebModDynamicRegistry.isKnownContextFloatProviderType(s)
										&& !WebModDynamicRegistry.isKnownLootConditionType(s))) {
								return true;
							}
						} else if ("context_float_provider".equals(cat)) {
							if (isNonVanillaCodecId(s)
									|| (!WebModDynamicRegistry.isKnownContextFloatProviderType(s)
										&& !WebModDynamicRegistry.isKnownContextIntProviderType(s)
										&& !WebModDynamicRegistry.isKnownLootConditionType(s))) {
								return true;
							}
						} else if (isAttrModEntry ? isNonVanillaAttributeId(s) : isNonVanillaCodecId(s)) {
							return true;
						}
					}
				}
				if (hasUnregisteredContentStaticRef(v, cat, false, droppedBiomes, droppedStructures,
						droppedRecipes, definedRecipes, droppedLootTables, definedLootTables,
						droppedAdvancements, definedAdvancements, droppedPredicates, definedPredicates,
						droppedItemModifiers, definedItemModifiers, droppedVillagerTrades, definedVillagerTrades)) {
					return true;
				}
			}
		} else if (node instanceof List<?> list) {
			for (Object item : list) {
				if (hasUnregisteredContentStaticRef(item, cat, false, droppedBiomes, droppedStructures,
						droppedRecipes, definedRecipes, droppedLootTables, definedLootTables,
						droppedAdvancements, definedAdvancements, droppedPredicates, definedPredicates,
						droppedItemModifiers, definedItemModifiers, droppedVillagerTrades, definedVillagerTrades)) {
					return true;
				}
			}
		}
		return false;
	}

	private static boolean containsAnyUnregisteredItemId(final Object node) {
		if (node instanceof String s) {
			return isUnregisteredItemId(s);
		}
		if (node instanceof List<?> list) {
			for (Object item : list) {
				if (containsAnyUnregisteredItemId(item)) {
					return true;
				}
			}
		} else if (node instanceof Map<?, ?> map) {
			for (Object v : map.values()) {
				if (containsAnyUnregisteredItemId(v)) {
					return true;
				}
			}
		}
		return false;
	}

	private static boolean referencesAnyId(final Object node, final Set<String> targets) {
		if (targets.isEmpty() || node == null) {
			return false;
		}
		if (node instanceof String s) {
			return targets.contains(s);
		}
		if (node instanceof List<?> list) {
			for (Object item : list) {
				if (referencesAnyId(item, targets)) {
					return true;
				}
			}
		} else if (node instanceof Map<?, ?> map) {
			for (Object v : map.values()) {
				if (referencesAnyId(v, targets)) {
					return true;
				}
			}
		}
		return false;
	}

	private static String joinRange(final String[] parts, final int from, final int to) {
		StringBuilder sb = new StringBuilder();
		for (int i = from; i < to; i++) {
			if (i > from) {
				sb.append('/');
			}
			sb.append(parts[i]);
		}
		return sb.toString();
	}

	private static String writeJson(final Object value) {
		StringBuilder sb = new StringBuilder(256);
		appendJson(sb, value);
		return sb.toString();
	}

	private static void appendJson(final StringBuilder sb, final Object value) {
		if (value == null) {
			sb.append("null");
		} else if (value instanceof Boolean b) {
			sb.append(b.booleanValue() ? "true" : "false");
		} else if (value instanceof Number n) {
			if (n instanceof Double d) {
				double dv = d.doubleValue();
				if (Double.isNaN(dv) || Double.isInfinite(dv)) {
					sb.append("0");
				} else {
					sb.append(d);
				}
			} else {
				sb.append(n);
			}
		} else if (value instanceof String s) {
			sb.append('"').append(escapeJson(s)).append('"');
		} else if (value instanceof List<?> list) {
			sb.append('[');
			for (int i = 0; i < list.size(); i++) {
				if (i > 0) {
					sb.append(',');
				}
				appendJson(sb, list.get(i));
			}
			sb.append(']');
		} else if (value instanceof Map<?, ?> map) {
			sb.append('{');
			boolean first = true;
			for (Map.Entry<?, ?> e : map.entrySet()) {
				if (!first) {
					sb.append(',');
				}
				first = false;
				sb.append('"').append(escapeJson(String.valueOf(e.getKey()))).append("\":");
				appendJson(sb, e.getValue());
			}
			sb.append('}');
		} else {
			sb.append('"').append(escapeJson(String.valueOf(value))).append('"');
		}
	}

	private static ModInfo inspectJsScript(
			final String filename, final String fallbackId, final String fallbackName, final byte[] bytes) {
		int checkLen = Math.min(bytes.length, MAX_HEADER_SCAN_BYTES);
		for (int i = 0; i < checkLen; i++) {
			if (bytes[i] == 0) {
				return invalid(filename, fallbackId, fallbackName, "Binary data in .js file.");
			}
		}
		String fullText = new String(bytes, StandardCharsets.UTF_8);
		if (fullText.trim().isEmpty()) {
			return invalid(filename, fallbackId, fallbackName, "Empty JavaScript file.");
		}

		String header = fullText.length() > MAX_HEADER_SCAN_BYTES
			? fullText.substring(0, MAX_HEADER_SCAN_BYTES)
			: fullText;
		String id = fallbackId;
		String name = fallbackName;
		String version = "";
		String author = "";
		String description = "";

		String[] lines = header.split("\\r?\\n");
		for (String rawLine : lines) {
			String line = rawLine.trim();
			if (line.startsWith("//")) {
				line = line.substring(2).trim();
			} else if (line.startsWith("/*")) {
				line = line.substring(2).trim();
			} else if (line.startsWith("*")) {
				line = line.substring(1).trim();
			} else {
				continue;
			}
			if (line.endsWith("*/")) {
				line = line.substring(0, line.length() - 2).trim();
			}
			if (!line.startsWith("@")) {
				continue;
			}
			int split = -1;
			for (int i = 1; i < line.length(); i++) {
				char c = line.charAt(i);
				if (c == ' ' || c == '\t' || c == ':') {
					split = i;
					break;
				}
			}
			if (split <= 1) {
				continue;
			}
			String tag = line.substring(1, split).toLowerCase(Locale.ROOT);
			String val = line.substring(split + 1).trim();
			if (val.startsWith(":")) {
				val = val.substring(1).trim();
			}
			if (val.isEmpty()) {
				continue;
			}
			if ("id".equals(tag) || "modid".equals(tag)) {
				id = slugify(val);
			} else if ("name".equals(tag) || "title".equals(tag)) {
				name = val;
			} else if ("version".equals(tag)) {
				version = val;
			} else if ("author".equals(tag) || "authors".equals(tag)) {
				author = val;
			} else if ("description".equals(tag) || "desc".equals(tag)) {
				description = val;
			}
		}

		return new ModInfo(
			filename, ModKind.JS_SCRIPT, id, name, version, description, author,
			"js", filename, 0, 0, 0, 0, false, false,
			Collections.singletonList(filename),
			"Runs live via window.EaglerMods JS runtime");
	}

	private static ModInfo tryInspectJsBundle(
			final String filename,
			final String fallbackId,
			final String fallbackName,
			final String lowerFilename,
			final byte[] archiveBytes,
			final Map<String, LazyZipEntry> entries,
			final String rootPrefix) {
		LazyZipEntry manifestEntry = entries.get("eagler.mod.json");
		if (manifestEntry == null) {
			manifestEntry = entries.get("mod.json");
		}
		boolean isExplicitMcmodZip = lowerFilename.endsWith(".mcmod.zip");
		if (manifestEntry == null && !isExplicitMcmodZip) {
			return null;
		}
		byte[] manifestBytes = manifestEntry == null ? null : readLazyEntry(archiveBytes, manifestEntry);

		String id = fallbackId;
		String name = fallbackName;
		String version = "";
		String description = "";
		String author = "";
		String entryPath = "";

		if (manifestBytes != null) {
			Object parsed = parseJson(new String(manifestBytes, StandardCharsets.UTF_8));
			if (parsed instanceof Map<?, ?> map) {
				String s;
				if (!(s = asString(map.get("id"))).isEmpty()) {
					id = slugify(s);
				}
				if (!(s = asString(map.get("name"))).isEmpty()) {
					name = s;
				}
				if (!(s = asString(map.get("version"))).isEmpty()) {
					version = s;
				}
				if (!(s = asString(map.get("description"))).isEmpty()) {
					description = s;
				}
				author = extractAuthors(map.get("authors"), map.get("author"));
				entryPath = asString(map.get("main"));
				if (entryPath.isEmpty()) {
					entryPath = asString(map.get("entrypoint"));
				}
				if (entryPath.isEmpty()) {
					entryPath = asString(map.get("entry"));
				}
				while (entryPath.startsWith("./")) {
					entryPath = entryPath.substring(2);
				}
				while (entryPath.startsWith("/")) {
					entryPath = entryPath.substring(1);
				}
			}
		}

		if (entryPath.isEmpty() || !entries.containsKey(entryPath)) {
			entryPath = findDefaultJsEntrypoint(entries.keySet());
		}
		if (entryPath.isEmpty()) {
			if (isExplicitMcmodZip) {
				return invalid(filename, id, name, "No .js entrypoint found inside .mcmod.zip.");
			}
			return null;
		}

		int assetCount = 0;
		int dataCount = 0;
		boolean hasPackMcmeta = entries.containsKey("pack.mcmeta");
		for (String p : entries.keySet()) {
			if (p.startsWith("assets/") && p.length() > "assets/".length()) {
				assetCount++;
			} else if (p.startsWith("data/") && p.length() > "data/".length()) {
				dataCount++;
			}
		}

		String storedEntry = rootPrefix.isEmpty() ? entryPath : rootPrefix + entryPath;
		StringBuilder summary = new StringBuilder("JS bundle (").append(entryPath).append(") - runs via window.EaglerMods");
		if (assetCount > 0 || dataCount > 0) {
			summary.append(" + ").append(assetCount).append(" assets, ").append(dataCount).append(" data");
		}
		return new ModInfo(
			filename, ModKind.JS_BUNDLE, id, name, version, description, author,
			"js", storedEntry, 0, assetCount, dataCount, 0, hasPackMcmeta, false,
			Collections.singletonList(entryPath), summary.toString());
	}

	private static String findDefaultJsEntrypoint(final Set<String> entryNames) {
		if (entryNames.contains("main.js")) {
			return "main.js";
		}
		if (entryNames.contains("index.js")) {
			return "index.js";
		}
		if (entryNames.contains("mod.js")) {
			return "mod.js";
		}
		String singleTopLevelJs = null;
		for (String p : entryNames) {
			String pl = p.toLowerCase(Locale.ROOT);
			if (!p.contains("/") && (pl.endsWith(".js") || pl.endsWith(".mjs"))) {
				if (singleTopLevelJs != null) {
					return singleTopLevelJs;
				}
				singleTopLevelJs = p;
			}
		}
		return singleTopLevelJs == null ? "" : singleTopLevelJs;
	}

	private static final class ParsedMeta {
		String id;
		String name;
		String version = "";
		String description = "";
		String author = "";
		String environment = "*";
		boolean hasMixins;
		final List<String> entrypoints = new ArrayList<>();
		final Set<String> depends = new LinkedHashSet<>();
		final Set<String> provides = new LinkedHashSet<>();

		ParsedMeta(final String fallbackId, final String fallbackName) {
			this.id = fallbackId;
			this.name = fallbackName;
		}
	}

	private static boolean isBuiltinDepId(final String id) {
		return id.isEmpty() || "minecraft".equals(id) || "java".equals(id)
			|| "fabricloader".equals(id) || "quilt_loader".equals(id)
			|| "modloader".equals(id) || "forge".equals(id) || "neoforge".equals(id);
	}

	private static void addNormalizedDep(final Set<String> target, final String raw) {
		if (raw == null) {
			return;
		}
		String id = raw.trim().toLowerCase(Locale.ROOT);
		if (!isBuiltinDepId(id)) {
			target.add(id);
		}
	}

	private static void addNormalizedProvide(final Set<String> target, final String raw) {
		if (raw == null) {
			return;
		}
		String id = raw.trim().toLowerCase(Locale.ROOT);
		if (!id.isEmpty()) {
			target.add(id);
		}
	}

	private static void parseFabricJson(final byte[] bytes, final ParsedMeta out) {
		Object parsed = parseJson(new String(bytes, StandardCharsets.UTF_8));
		if (!(parsed instanceof Map<?, ?> map)) {
			return;
		}
		String id = asString(map.get("id"));
		if (!id.isEmpty()) {
			out.id = id;
		}
		String name = asString(map.get("name"));
		if (!name.isEmpty()) {
			out.name = name;
		} else if (!id.isEmpty()) {
			out.name = id;
		}
		String version = asString(map.get("version"));
		if (!version.isEmpty()) {
			out.version = version;
		}
		String desc = asString(map.get("description"));
		if (!desc.isEmpty()) {
			out.description = desc;
		}
		out.author = extractAuthors(map.get("authors"), map.get("author"));
		String env = asString(map.get("environment"));
		if (!env.isEmpty()) {
			out.environment = normalizeEnvironment(env);
		}

		Object mixins = map.get("mixins");
		if (mixins instanceof List<?> list && !list.isEmpty()) {
			out.hasMixins = true;
		} else if (mixins instanceof String s && !s.isEmpty()) {
			out.hasMixins = true;
		}

		Object epObj = map.get("entrypoints");
		if (epObj instanceof Map<?, ?> epMap) {
			for (Map.Entry<?, ?> e : epMap.entrySet()) {
				String key = asString(e.getKey());
				Object val = e.getValue();
				if (val instanceof List<?> list) {
					for (Object item : list) {
						String cls = item instanceof Map<?, ?> m ? asString(m.get("value")) : asString(item);
						if (!cls.isEmpty()) {
							out.entrypoints.add(key + ":" + cls);
						}
					}
				} else if (val instanceof String s && !s.isEmpty()) {
					out.entrypoints.add(key + ":" + s);
				}
			}
		}

		Object depsObj = map.get("depends");
		if (depsObj instanceof Map<?, ?> depMap) {
			for (Object k : depMap.keySet()) {
				addNormalizedDep(out.depends, asString(k));
			}
		}

		Object provObj = map.get("provides");
		if (provObj instanceof List<?> provList) {
			for (Object item : provList) {
				addNormalizedProvide(out.provides, asString(item));
			}
		} else if (provObj instanceof String s) {
			addNormalizedProvide(out.provides, s);
		}
	}

	private static void parseQuiltJson(final byte[] bytes, final ParsedMeta out) {
		Object parsed = parseJson(new String(bytes, StandardCharsets.UTF_8));
		if (!(parsed instanceof Map<?, ?> root)) {
			return;
		}
		Object loaderObj = root.get("quilt_loader");
		if (loaderObj instanceof Map<?, ?> loader) {
			String id = asString(loader.get("id"));
			if (!id.isEmpty()) {
				out.id = id;
				out.name = id;
			}
			String version = asString(loader.get("version"));
			if (!version.isEmpty()) {
				out.version = version;
			}
			Object metaObj = loader.get("metadata");
			if (metaObj instanceof Map<?, ?> meta) {
				String name = asString(meta.get("name"));
				if (!name.isEmpty()) {
					out.name = name;
				}
				String desc = asString(meta.get("description"));
				if (!desc.isEmpty()) {
					out.description = desc;
				}
				Object contributors = meta.get("contributors");
				if (contributors instanceof Map<?, ?> cmap && !cmap.isEmpty()) {
					List<String> names = new ArrayList<>();
					for (Object k : cmap.keySet()) {
						String s = asString(k);
						if (!s.isEmpty()) {
							names.add(s);
						}
					}
					out.author = String.join(", ", names);
				}
			}
			Object epObj = loader.get("entrypoints");
			if (epObj instanceof Map<?, ?> epMap) {
				for (Map.Entry<?, ?> e : epMap.entrySet()) {
					String key = asString(e.getKey());
					Object val = e.getValue();
					if (val instanceof List<?> list) {
						for (Object item : list) {
							String cls = asString(item);
							if (!cls.isEmpty()) {
								out.entrypoints.add(key + ":" + cls);
							}
						}
					} else if (val instanceof String s && !s.isEmpty()) {
						out.entrypoints.add(key + ":" + s);
					}
				}
			}
			Object depsObj = loader.get("depends");
			if (depsObj instanceof List<?> depList) {
				for (Object item : depList) {
					if (item instanceof String s) {
						addNormalizedDep(out.depends, s);
					} else if (item instanceof Map<?, ?> dm) {
						Object opt = dm.get("optional");
						if (opt instanceof Boolean b && b.booleanValue()) {
							continue;
						}
						addNormalizedDep(out.depends, asString(dm.get("id")));
					}
				}
			}
			Object provObj = loader.get("provides");
			if (provObj instanceof List<?> provList) {
				for (Object item : provList) {
					if (item instanceof String s) {
						addNormalizedProvide(out.provides, s);
					} else if (item instanceof Map<?, ?> pm) {
						addNormalizedProvide(out.provides, asString(pm.get("id")));
					}
				}
			}
		}
		Object mcObj = root.get("minecraft");
		if (mcObj instanceof Map<?, ?> mcMap) {
			String qEnv = asString(mcMap.get("environment"));
			if (!qEnv.isEmpty()) {
				out.environment = normalizeEnvironment(qEnv);
			}
		}
		Object mixinObj = root.get("mixin");
		if ((mixinObj instanceof List<?> list && !list.isEmpty())
				|| (mixinObj instanceof String s && !s.isEmpty())) {
			out.hasMixins = true;
		}
	}

	private static void parseModsToml(final byte[] bytes, final ParsedMeta out) {
		String text = new String(bytes, StandardCharsets.UTF_8);
		String[] lines = text.split("\\r?\\n");
		boolean inModsSection = false;
		boolean parsedFirstMod = false;
		boolean inDepSection = false;
		String depModId = "";
		boolean depRequired = false;
		String multilineKey = null;
		String multilineDelim = null;
		StringBuilder multilineVal = null;

		for (String rawLine : lines) {
			if (multilineKey != null) {
				int endIdx = rawLine.indexOf(multilineDelim);
				if (endIdx >= 0) {
					multilineVal.append(rawLine, 0, endIdx);
					applyTomlField(multilineKey, multilineVal.toString().trim(), out);
					multilineKey = null;
					multilineDelim = null;
					multilineVal = null;
				} else {
					if (multilineVal.length() > 0) {
						multilineVal.append(' ');
					}
					multilineVal.append(rawLine.trim());
				}
				continue;
			}

			String line = stripTomlComment(rawLine).trim();
			if (line.isEmpty()) {
				continue;
			}
			if (line.startsWith("[[") && line.endsWith("]]")) {
				if (inDepSection) {
					recordTomlDependency(depModId, depRequired, out);
					inDepSection = false;
					depModId = "";
					depRequired = false;
				}
				String sec = line.substring(2, line.length() - 2).trim();
				if ("mods".equals(sec)) {
					if (!parsedFirstMod) {
						inModsSection = true;
					} else {
						inModsSection = false;
					}
				} else {
					if (inModsSection) {
						parsedFirstMod = true;
					}
					inModsSection = false;
					if (sec.startsWith("dependencies.")) {
						inDepSection = true;
					}
				}
				continue;
			}
			if (line.startsWith("[") && line.endsWith("]")) {
				if (inDepSection) {
					recordTomlDependency(depModId, depRequired, out);
					inDepSection = false;
					depModId = "";
					depRequired = false;
				}
				if (inModsSection) {
					parsedFirstMod = true;
				}
				inModsSection = false;
				continue;
			}
			int eq = line.indexOf('=');
			if (eq <= 0) {
				continue;
			}
			String key = line.substring(0, eq).trim();
			String val = line.substring(eq + 1).trim();
			if (inDepSection) {
				String cleanVal = unquoteToml(val);
				if ("modId".equals(key)) {
					depModId = cleanVal;
				} else if ("mandatory".equals(key)) {
					depRequired = "true".equalsIgnoreCase(cleanVal);
				} else if ("type".equals(key)) {
					depRequired = "required".equalsIgnoreCase(cleanVal);
				}
				continue;
			}
			if (!inModsSection) {
				continue;
			}
			if (val.startsWith("'''") || val.startsWith("\"\"\"")) {
				String delim = val.substring(0, 3);
				String rest = val.substring(3);
				int endIdx = rest.indexOf(delim);
				if (endIdx >= 0) {
					applyTomlField(key, rest.substring(0, endIdx).trim(), out);
				} else {
					multilineKey = key;
					multilineDelim = delim;
					multilineVal = new StringBuilder(rest.trim());
				}
			} else {
				applyTomlField(key, unquoteToml(val), out);
			}
		}
		if (inDepSection) {
			recordTomlDependency(depModId, depRequired, out);
		}
	}

	private static void recordTomlDependency(final String depModId, final boolean required, final ParsedMeta out) {
		if (!required || depModId == null || depModId.isEmpty()) {
			return;
		}
		String norm = depModId.trim().toLowerCase(Locale.ROOT);
		if (norm.isEmpty() || "minecraft".equals(norm) || "neoforge".equals(norm)
				|| "forge".equals(norm) || "java".equals(norm) || norm.equalsIgnoreCase(out.id)) {
			return;
		}
		out.depends.add(norm);
	}

	private static void applyTomlField(final String key, final String value, final ParsedMeta out) {
		if (value.isEmpty() || "${file.jarVersion}".equals(value)) {
			return;
		}
		if ("modId".equals(key)) {
			out.id = value;
			if (out.name.isEmpty()) {
				out.name = value;
			}
		} else if ("displayName".equals(key)) {
			out.name = value;
		} else if ("version".equals(key)) {
			out.version = value;
		} else if ("authors".equals(key)) {
			out.author = value;
		} else if ("description".equals(key)) {
			out.description = value;
		}
	}

	private static String stripTomlComment(final String line) {
		boolean inDouble = false;
		boolean inSingle = false;
		for (int i = 0; i < line.length(); i++) {
			char c = line.charAt(i);
			if (c == '\\' && inDouble && i + 1 < line.length()) {
				i++;
				continue;
			}
			if (c == '"' && !inSingle) {
				inDouble = !inDouble;
			} else if (c == '\'' && !inDouble) {
				inSingle = !inSingle;
			} else if (c == '#' && !inDouble && !inSingle) {
				return line.substring(0, i);
			}
		}
		return line;
	}

	private static String unquoteToml(final String raw) {
		if (raw.length() >= 2 && ((raw.startsWith("\"") && raw.endsWith("\""))
				|| (raw.startsWith("'") && raw.endsWith("'")))) {
			String inner = raw.substring(1, raw.length() - 1);
			if (raw.startsWith("\"")) {
				return inner.replace("\\\"", "\"").replace("\\n", " ").replace("\\\\", "\\");
			}
			return inner;
		}
		return raw;
	}

	private static void parseMcmodInfo(final byte[] bytes, final ParsedMeta out) {
		Object parsed = parseJson(new String(bytes, StandardCharsets.UTF_8));
		Map<?, ?> first = null;
		if (parsed instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> m) {
			first = m;
		} else if (parsed instanceof Map<?, ?> root) {
			Object modList = root.get("modList");
			if (modList instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> m) {
				first = m;
			} else {
				first = root;
			}
		}
		if (first == null) {
			return;
		}
		String id = asString(first.get("modid"));
		if (!id.isEmpty()) {
			out.id = id;
		}
		String name = asString(first.get("name"));
		if (!name.isEmpty()) {
			out.name = name;
		}
		String version = asString(first.get("version"));
		if (!version.isEmpty()) {
			out.version = version;
		}
		String desc = asString(first.get("description"));
		if (!desc.isEmpty()) {
			out.description = desc;
		}
		out.author = extractAuthors(first.get("authorList"), first.get("authors"));
	}

	private static boolean isZipMagic(final byte[] bytes) {
		return bytes.length >= 4 && bytes[0] == 0x50 && bytes[1] == 0x4B
			&& (bytes[2] == 0x03 || bytes[2] == 0x05 || bytes[2] == 0x07);
	}

	private static final int MAX_ZIP_ENTRIES = 131072;
	private static final long MAX_UNCOMPRESSED_BYTES = 768L * 1024L * 1024L;
	private static final int MAX_ENTRY_BYTES = 256 * 1024 * 1024;
	private static final long ZIP_BOMB_ENTRY_THRESHOLD = 16L * 1024L * 1024L;
	private static final long ZIP_BOMB_MAX_ENTRY_RATIO = 128L;
	private static final long ZIP_BOMB_ARCHIVE_THRESHOLD = 64L * 1024L * 1024L;
	private static final long ZIP_BOMB_MAX_ARCHIVE_RATIO = 64L;
	private static final byte[] DUMMY_INFLATE_TRAILER = new byte[]{0};
	private static byte[] cachedIndexSource;
	private static Map<String, LazyZipEntry> cachedIndexEntries;

	private static final class LazyZipEntry {
		final int method; // 0 = STORED, 8 = DEFLATED, -1 = materialized
		final int localHeaderOffset;
		final int compSize;
		final int uncompSize;
		final byte[] materialized;

		LazyZipEntry(final int method, final int localHeaderOffset, final int compSize, final int uncompSize) {
			this.method = method;
			this.localHeaderOffset = localHeaderOffset;
			this.compSize = compSize;
			this.uncompSize = uncompSize;
			this.materialized = null;
		}

		LazyZipEntry(final byte[] materialized) {
			this.method = -1;
			this.localHeaderOffset = -1;
			this.compSize = materialized.length;
			this.uncompSize = materialized.length;
			this.materialized = materialized;
		}
	}

	/** Release any cached archive directory index after batch inspection/extraction completes. */
	public static void clearUnzipCache() {
		cachedIndexSource = null;
		cachedIndexEntries = null;
	}

	private static int readU16LE(final byte[] data, final int off) {
		return (data[off] & 0xFF) | ((data[off + 1] & 0xFF) << 8);
	}

	private static long readU32LE(final byte[] data, final int off) {
		return (data[off] & 0xFFL)
			| ((data[off + 1] & 0xFFL) << 8)
			| ((data[off + 2] & 0xFFL) << 16)
			| ((data[off + 3] & 0xFFL) << 24);
	}

	private static Map<String, LazyZipEntry> indexZipSafe(final byte[] archive) {
		if (archive == null) {
			return null;
		}
		if (archive == cachedIndexSource && cachedIndexEntries != null) {
			return cachedIndexEntries;
		}
		boolean[] rejected = new boolean[]{false};
		Map<String, LazyZipEntry> indexed = indexZipFromCentralDirectory(archive, rejected);
		if (rejected[0]) {
			return null;
		}
		if (indexed != null) {
			cachedIndexSource = archive;
			cachedIndexEntries = indexed;
			return indexed;
		}
		// Fallback for non-standard / Zip64 / streaming archives without a standard EOCD.
		Map<String, LazyZipEntry> entries = new LinkedHashMap<>();
		int entryCount = 0;
		long totalBytes = 0L;
		try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(archive))) {
			ZipEntry entry;
			byte[] buffer = new byte[8192];
			while ((entry = in.getNextEntry()) != null) {
				if (entry.isDirectory()) {
					continue;
				}
				if (++entryCount > MAX_ZIP_ENTRIES) {
					return null;
				}
				String name = normalizeZipPath(entry.getName());
				if (name.isEmpty()) {
					continue;
				}
				ByteArrayOutputStream out = new ByteArrayOutputStream();
				int entryBytes = 0;
				int n;
				while ((n = in.read(buffer, 0, buffer.length)) > 0) {
					entryBytes += n;
					totalBytes += n;
					if (entryBytes > MAX_ENTRY_BYTES || totalBytes > MAX_UNCOMPRESSED_BYTES) {
						return null;
					}
					if (totalBytes > ZIP_BOMB_ARCHIVE_THRESHOLD && totalBytes > (long) archive.length * ZIP_BOMB_MAX_ARCHIVE_RATIO) {
						return null;
					}
					out.write(buffer, 0, n);
				}
				entries.put(name, new LazyZipEntry(out.toByteArray()));
			}
		} catch (Throwable e) {
			return null;
		}
		return entries;
	}

	private static Map<String, LazyZipEntry> indexZipFromCentralDirectory(final byte[] archive, final boolean[] rejected) {
		int len = archive.length;
		if (len < 22) {
			return null;
		}
		int minPos = Math.max(0, len - 22 - 65535);
		int eocd = -1;
		for (int pos = len - 22; pos >= minPos; pos--) {
			if (archive[pos] == 0x50 && archive[pos + 1] == 0x4B
					&& archive[pos + 2] == 0x05 && archive[pos + 3] == 0x06) {
				int commentLen = readU16LE(archive, pos + 20);
				if (pos + 22 + commentLen == len) {
					eocd = pos;
					break;
				}
			}
		}
		if (eocd < 0) {
			return null;
		}
		int diskNo = readU16LE(archive, eocd + 4);
		int cdDisk = readU16LE(archive, eocd + 6);
		if (diskNo != 0 || cdDisk != 0) {
			return null;
		}
		int cdEntries = readU16LE(archive, eocd + 10);
		long cdSize = readU32LE(archive, eocd + 12);
		long cdOffset = readU32LE(archive, eocd + 16);
		if (cdEntries == 0xFFFF || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) {
			return null;
		}
		if (cdOffset + cdSize > eocd) {
			return null;
		}
		int p = (int) cdOffset;
		int cdEnd = (int) (cdOffset + cdSize);
		Map<String, LazyZipEntry> entries = new LinkedHashMap<>(Math.min(cdEntries + 16, 65536));
		int entryCount = 0;
		long totalBytes = 0L;
		while (p < cdEnd) {
			if (p + 46 > cdEnd || readU32LE(archive, p) != 0x02014B50L) {
				return null;
			}
			int flags = readU16LE(archive, p + 8);
			if ((flags & 1) != 0) {
				return null;
			}
			int method = readU16LE(archive, p + 10);
			if (method != 0 && method != 8) {
				return null;
			}
			long compSize = readU32LE(archive, p + 20);
			long uncompSize = readU32LE(archive, p + 24);
			int nameLen = readU16LE(archive, p + 28);
			int extraLen = readU16LE(archive, p + 30);
			int commentLen = readU16LE(archive, p + 32);
			long localOffset = readU32LE(archive, p + 42);
			if (compSize == 0xFFFFFFFFL || uncompSize == 0xFFFFFFFFL || localOffset == 0xFFFFFFFFL) {
				return null;
			}
			int next = p + 46 + nameLen + extraLen + commentLen;
			if (next > cdEnd) {
				return null;
			}
			String rawName = new String(archive, p + 46, nameLen, StandardCharsets.UTF_8);
			p = next;
			if (rawName.endsWith("/")) {
				continue;
			}
			if (++entryCount > MAX_ZIP_ENTRIES) {
				rejected[0] = true;
				return null;
			}
			if (uncompSize > MAX_ENTRY_BYTES || (totalBytes += uncompSize) > MAX_UNCOMPRESSED_BYTES) {
				rejected[0] = true;
				return null;
			}
			if (method == 8 && uncompSize > ZIP_BOMB_ENTRY_THRESHOLD
					&& (compSize == 0L || uncompSize > compSize * ZIP_BOMB_MAX_ENTRY_RATIO)) {
				rejected[0] = true;
				return null;
			}
			if (totalBytes > ZIP_BOMB_ARCHIVE_THRESHOLD && totalBytes > (long) len * ZIP_BOMB_MAX_ARCHIVE_RATIO) {
				rejected[0] = true;
				return null;
			}
			if (localOffset + 30 > len || readU32LE(archive, (int) localOffset) != 0x04034B50L) {
				return null;
			}
			String name = normalizeZipPath(rawName);
			if (name.isEmpty()) {
				continue;
			}
			entries.put(name, new LazyZipEntry(method, (int) localOffset, (int) compSize, (int) uncompSize));
		}
		return entries;
	}

	private static Inflater pooledRawInflater;

	private static byte[] readLazyEntry(final byte[] archive, final LazyZipEntry entry) {
		if (entry == null) {
			return null;
		}
		if (entry.materialized != null) {
			return entry.materialized;
		}
		if (archive == null || entry.localHeaderOffset < 0 || entry.localHeaderOffset + 30 > archive.length) {
			return null;
		}
		int off = entry.localHeaderOffset;
		if (readU32LE(archive, off) != 0x04034B50L) {
			return null;
		}
		int nameLen = readU16LE(archive, off + 26);
		int extraLen = readU16LE(archive, off + 28);
		long dataOffLong = (long) off + 30L + nameLen + extraLen;
		if (dataOffLong < 0L || entry.compSize < 0 || dataOffLong + entry.compSize > archive.length) {
			return null;
		}
		int dataOff = (int) dataOffLong;
		if (entry.method == 0) {
			if (entry.compSize > MAX_ENTRY_BYTES) {
				return null;
			}
			return Arrays.copyOfRange(archive, dataOff, dataOff + entry.compSize);
		}
		if (entry.method != 8) {
			return null;
		}
		Inflater inf = pooledRawInflater;
		pooledRawInflater = null;
		if (inf == null) {
			inf = new Inflater(true);
		} else {
			inf.reset();
		}
		boolean returnToPool = true;
		try {
			inf.setInput(archive, dataOff, entry.compSize);
			boolean fedTrailer = false;
			int expected = entry.uncompSize;
			if (expected >= 0 && expected <= MAX_ENTRY_BYTES) {
				byte[] exact = new byte[expected];
				int filled = 0;
				while (!inf.finished()) {
					if (filled == expected) {
						byte[] probe = new byte[1];
						int extra = inf.inflate(probe, 0, 1);
						if (extra > 0) {
							ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(MAX_ENTRY_BYTES, expected + 4096));
							baos.write(exact, 0, filled);
							baos.write(probe, 0, extra);
							return finishInflateToStream(inf, baos, filled + extra, fedTrailer);
						}
						if (inf.finished()) {
							break;
						}
						if (inf.needsInput() && !fedTrailer) {
							fedTrailer = true;
							inf.setInput(DUMMY_INFLATE_TRAILER, 0, 1);
							continue;
						}
						return null;
					}
					int n = inf.inflate(exact, filled, expected - filled);
					if (n > 0) {
						filled += n;
					} else if (inf.finished()) {
						break;
					} else if (inf.needsInput() && !fedTrailer) {
						fedTrailer = true;
						inf.setInput(DUMMY_INFLATE_TRAILER, 0, 1);
					} else {
						return null;
					}
				}
				return filled == expected ? exact : Arrays.copyOf(exact, filled);
			}
			return finishInflateToStream(inf, new ByteArrayOutputStream(), 0, false);
		} catch (DataFormatException e) {
			returnToPool = false;
			return null;
		} finally {
			if (returnToPool && pooledRawInflater == null) {
				inf.reset();
				pooledRawInflater = inf;
			} else {
				inf.end();
			}
		}
	}

	private static byte[] finishInflateToStream(
			final Inflater inf,
			final ByteArrayOutputStream out,
			int total,
			boolean fedTrailer) throws DataFormatException {
		byte[] chunk = new byte[8192];
		while (!inf.finished()) {
			int n = inf.inflate(chunk, 0, chunk.length);
			if (n > 0) {
				total += n;
				if (total > MAX_ENTRY_BYTES) {
					return null;
				}
				out.write(chunk, 0, n);
			} else if (inf.finished()) {
				break;
			} else if (inf.needsInput() && !fedTrailer) {
				fedTrailer = true;
				inf.setInput(DUMMY_INFLATE_TRAILER, 0, 1);
			} else {
				return null;
			}
		}
		return out.toByteArray();
	}

	private static boolean isMainOrServerEntrypoint(final String ep) {
		if (ep == null) {
			return false;
		}
		String low = ep.trim().toLowerCase(Locale.ROOT);
		return low.startsWith("main:") || low.startsWith("server:")
			|| low.startsWith("init:") || low.startsWith("dedicated_server:")
			|| low.startsWith("yumi:init:") || low.startsWith("yumi:dedicated_server:");
	}

	private static void collectNestedServerEntrypoints(final ParsedMeta nestedMeta, final NestedJarStats stats) {
		if (nestedMeta == null || "client".equals(nestedMeta.environment)) {
			return;
		}
		for (String ep : nestedMeta.entrypoints) {
			if (isMainOrServerEntrypoint(ep)) {
				stats.serverEntrypoints.add(ep);
			}
		}
	}

	private static final class NestedJarStats {
		int classCount;
		int assetCount;
		int dataCount;
		boolean hasMixins;
		final Set<String> embeddedIds = new LinkedHashSet<>();
		final Set<String> serverEntrypoints = new LinkedHashSet<>();
	}

	private static void inspectNestedJar(
			final byte[] jarBytes,
			final NestedJarStats stats,
			final int[] nestedCountRef,
			final int depth,
			final boolean parentIsClient) {
		if (jarBytes == null || !isZipMagic(jarBytes) || depth > 3) {
			return;
		}
		Map<String, LazyZipEntry> nestedIndex = indexZipSafe(jarBytes);
		if (nestedIndex == null || nestedIndex.isEmpty()) {
			return;
		}
		// Resolve nested descriptor environment BEFORE iterating entries so parentIsClient propagation
		// into depth+1 META-INF/jars/*.jar is independent of ZIP central-directory entry order.
		ParsedMeta fabricMeta = null;
		LazyZipEntry fEntry = nestedIndex.get("fabric.mod.json");
		if (fEntry != null) {
			byte[] fBytes = readLazyEntry(jarBytes, fEntry);
			if (fBytes != null) {
				fabricMeta = new ParsedMeta("", "");
				parseFabricJson(fBytes, fabricMeta);
				addNormalizedProvide(stats.embeddedIds, fabricMeta.id);
				for (String prov : fabricMeta.provides) {
					addNormalizedProvide(stats.embeddedIds, prov);
				}
			}
		}
		ParsedMeta quiltMeta = null;
		LazyZipEntry qEntry = nestedIndex.get("quilt.mod.json");
		if (qEntry != null) {
			byte[] qBytes = readLazyEntry(jarBytes, qEntry);
			if (qBytes != null) {
				quiltMeta = new ParsedMeta("", "");
				parseQuiltJson(qBytes, quiltMeta);
				addNormalizedProvide(stats.embeddedIds, quiltMeta.id);
				for (String prov : quiltMeta.provides) {
					addNormalizedProvide(stats.embeddedIds, prov);
				}
			}
		}
		LazyZipEntry tomlEntry = nestedIndex.get("META-INF/neoforge.mods.toml");
		if (tomlEntry == null) {
			tomlEntry = nestedIndex.get("META-INF/mods.toml");
		}
		String tomlModId = "";
		if (tomlEntry != null) {
			byte[] tBytes = readLazyEntry(jarBytes, tomlEntry);
			if (tBytes != null) {
				ParsedMeta tomlMeta = new ParsedMeta("", "");
				parseModsToml(tBytes, tomlMeta);
				tomlModId = tomlMeta.id;
				addNormalizedProvide(stats.embeddedIds, tomlMeta.id);
			}
		}
		boolean selfIsClient = fabricMeta != null
			? "client".equals(fabricMeta.environment)
			: (quiltMeta != null && "client".equals(quiltMeta.environment));
		boolean effectiveIsClient = parentIsClient || selfIsClient;
		if (!effectiveIsClient) {
			if (fabricMeta != null) {
				collectNestedServerEntrypoints(fabricMeta, stats);
			}
			if (quiltMeta != null) {
				collectNestedServerEntrypoints(quiltMeta, stats);
			}
		}
		int localDataCount = 0;
		int localAssetCount = 0;
		for (Map.Entry<String, LazyZipEntry> entry : nestedIndex.entrySet()) {
			String p = entry.getKey();
			String pLower = p.toLowerCase(Locale.ROOT);
			if (pLower.endsWith(".class") && !isNonExecutableClass(pLower)) {
				stats.classCount++;
			} else if (p.startsWith("assets/") && p.length() > "assets/".length()) {
				localAssetCount++;
			} else if (p.startsWith("data/") && p.length() > "data/".length()) {
				localDataCount++;
			} else if (depth < 3 && isNestedJarPath(pLower)) {
				nestedCountRef[0]++;
				if (nestedCountRef[0] <= MAX_NESTED_JARS) {
					byte[] subJar = readLazyEntry(jarBytes, entry.getValue());
					if (subJar != null) {
						inspectNestedJar(subJar, stats, nestedCountRef, depth + 1, effectiveIsClient);
					}
				}
			}
			if ((pLower.endsWith(".mixins.json") || (pLower.contains("mixins.") && pLower.endsWith(".json")))
					&& !p.startsWith("assets/") && !p.startsWith("data/")) {
				stats.hasMixins = true;
			}
		}
		if (localAssetCount == 0) {
			localAssetCount = countAdditionalAssets(nestedIndex, jarBytes, null,
				readLazyEntry(jarBytes, nestedIndex.get("pack.mcmeta")));
		}
		stats.assetCount += localAssetCount;
		if (localDataCount == 0) {
			LazyZipEntry nestedMeta = nestedIndex.get("pack.mcmeta");
			if (nestedMeta != null) {
				byte[] metaBytes = readLazyEntry(jarBytes, nestedMeta);
				if (metaBytes != null) {
					localDataCount += countOverlayDataEntries(nestedIndex, "", metaBytes);
				}
			}
		}
		if (localDataCount == 0) {
			String nestedModId = fabricMeta != null && !fabricMeta.id.isEmpty()
				? fabricMeta.id
				: (quiltMeta != null && !quiltMeta.id.isEmpty() ? quiltMeta.id : tomlModId);
			String primaryBp = selectPrimaryBuiltinDataPackPrefix(nestedIndex, jarBytes, nestedModId);
			if (primaryBp != null) {
				localDataCount += countBuiltinDataPackEntries(nestedIndex, jarBytes, primaryBp);
			}
		}
		stats.dataCount += localDataCount;
	}

	/** Canonical dependency alias matching {@code minecraft-web-modrinth.js} topological sort. */
	public static String canonicalDepAlias(final String rawId) {
		if (rawId == null) {
			return "";
		}
		String id = rawId.trim().toLowerCase(Locale.ROOT);
		if (id.isEmpty()) {
			return "";
		}
		String dash = id.replace('_', '-');
		if (dash.equals("fabric") || dash.equals("fabric-api") || dash.equals("fabric-api-base")
				|| (dash.startsWith("fabric-") && !dash.startsWith("fabric-language-"))) {
			return "fabric-api";
		}
		if (dash.equals("fabric-language-kotlin") || dash.equals("flk")) {
			return "fabric-language-kotlin";
		}
		if (dash.equals("cloth-config") || dash.equals("cloth-config2") || dash.equals("cloth-basic-math")) {
			return "cloth-config";
		}
		if (dash.equals("yacl") || dash.equals("yet-another-config-lib")
				|| dash.equals("yet-another-config-lib-v3") || dash.startsWith("yet-another-config-lib")) {
			return "yacl";
		}
		if (dash.equals("architectury") || dash.equals("architectury-api")) {
			return "architectury";
		}
		if (dash.equals("cicada") || dash.equals("cicada-lib")) {
			return "cicada";
		}
		if (dash.equals("malilib") || dash.equals("ma-li-lib")) {
			return "malilib";
		}
		if (dash.equals("placeholder-api")) {
			return "placeholder-api";
		}
		if (dash.equals("owo") || dash.equals("owo-lib")) {
			return "owo";
		}
		if (dash.equals("cardinal-components") || dash.startsWith("cardinal-components-")) {
			return "cardinal-components";
		}
		if (dash.equals("badpackets") || dash.equals("bad-packets")) {
			return "badpackets";
		}
		if (dash.equals("xaerominimap") || dash.equals("xaerominimapfair") || dash.equals("xaeros-minimap")) {
			return "xaerominimap";
		}
		if (dash.equals("xaeroworldmap") || dash.equals("xaeros-world-map")) {
			return "xaeroworldmap";
		}
		if (dash.equals("midnightlib") || dash.equals("midnight-lib")) {
			return "midnightlib";
		}
		if (dash.equals("fzzy-config")) {
			return "fzzy_config";
		}
		if (dash.equals("forgeconfigapiport") || dash.equals("forge-config-api-port")) {
			return "forgeconfigapiport";
		}
		if (dash.equals("puzzleslib") || dash.equals("puzzles-lib")) {
			return "puzzleslib";
		}
		if (dash.equals("resourcefullib") || dash.equals("resourceful-lib")) {
			return "resourcefullib";
		}
		if (dash.equals("completeconfig") || dash.equals("complete-config")) {
			return "completeconfig";
		}
		if (dash.equals("supermartijn642configlib") || dash.equals("supermartijn642-config-lib")) {
			return "supermartijn642configlib";
		}
		if (dash.equals("supermartijn642corelib") || dash.equals("supermartijn642-core-lib")) {
			return "supermartijn642corelib";
		}
		return id;
	}

	private static int libraryTier(final ModInfo info, final boolean isDependedOn) {
		if (info == null) {
			return 2;
		}
		String id = info.id == null ? "" : info.id.trim().toLowerCase(Locale.ROOT);
		if (id.equals("fabric-api") || id.equals("fabric") || id.startsWith("fabric-language-")) {
			return 0;
		}
		if (isDependedOn
				|| id.equals("glitchcore") || id.equals("terrablender") || id.equals("balm")
				|| id.equals("lithostitched") || id.equals("shogi") || id.equals("sodium")
				|| id.equals("entity_texture_features") || id.equals("cloth-config") || id.startsWith("cloth-config")
				|| id.equals("architectury") || id.startsWith("yet_another_config_lib")
				|| id.equals("yacl") || id.equals("malilib") || id.equals("collective")
				|| id.startsWith("owo") || id.equals("midnightlib") || id.equals("fzzy_config")
				|| id.startsWith("cardinal-components") || id.equals("trinkets") || id.equals("cicada")
				|| id.equals("searchables") || id.equals("bookshelf") || id.equals("badpackets")
				|| id.equals("creativecore") || id.equals("libipn") || id.equals("placeholder-api")
				|| id.equals("prickle") || id.equals("supermartijn642configlib")
				|| info.nestedJarCount > 0) {
			return 1;
		}
		return 2;
	}

	/**
	 * Deterministic, cycle-safe Kahn topological sort of mod indices so dependencies (including
	 * {@code provides}, {@code embeddedIds}, and Fabric/Cloth/YACL aliases) always activate before
	 * their dependents.
	 */
	public static List<Integer> topoSortIndices(final List<ModInfo> infos) {
		int n = infos == null ? 0 : infos.size();
		List<Integer> result = new ArrayList<>(n);
		if (n == 0) {
			return result;
		}
		if (n == 1) {
			result.add(0);
			return result;
		}

		// Map every provided/embedded mod ID (and canonical alias) -> list of provider indices
		Map<String, List<Integer>> providers = new LinkedHashMap<>();
		for (int i = 0; i < n; i++) {
			ModInfo info = infos.get(i);
			if (info == null) {
				continue;
			}
			registerProviderToken(providers, info.id, i);
			for (String p : info.provides) {
				registerProviderToken(providers, p, i);
			}
			for (String emb : info.embeddedIds) {
				registerProviderToken(providers, emb, i);
			}
		}

		// Build dependency DAG edges: provider -> dependent
		List<Set<Integer>> adj = new ArrayList<>(n);
		int[] inDegree = new int[n];
		boolean[] dependedOn = new boolean[n];
		for (int i = 0; i < n; i++) {
			adj.add(new LinkedHashSet<>());
		}
		for (int depIdx = 0; depIdx < n; depIdx++) {
			ModInfo info = infos.get(depIdx);
			if (info == null || info.depends.isEmpty()) {
				continue;
			}
			// Collect self-provided tokens so a mod that embeds its own lib doesn't depend on external copies unnecessarily
			Set<String> selfTokens = new HashSet<>();
			addSelfToken(selfTokens, info.id);
			for (String p : info.provides) {
				addSelfToken(selfTokens, p);
			}
			for (String emb : info.embeddedIds) {
				addSelfToken(selfTokens, emb);
			}
			for (String rawDep : info.depends) {
				String depId = rawDep == null ? "" : rawDep.trim().toLowerCase(Locale.ROOT);
				if (isBuiltinDepId(depId) || selfTokens.contains(depId)) {
					continue;
				}
				String alias = canonicalDepAlias(depId);
				if (selfTokens.contains(alias)) {
					continue;
				}
				List<Integer> matched = providers.get(depId);
				if (matched == null || matched.isEmpty()) {
					matched = providers.get(alias);
				}
				if (matched == null) {
					continue;
				}
				for (int provIdx : matched) {
					if (provIdx != depIdx && adj.get(provIdx).add(depIdx)) {
						inDegree[depIdx]++;
						dependedOn[provIdx] = true;
					}
				}
			}
		}

		int[] tiers = new int[n];
		for (int i = 0; i < n; i++) {
			tiers[i] = libraryTier(infos.get(i), dependedOn[i]);
		}

		boolean[] emitted = new boolean[n];
		PriorityQueue<Integer> ready = new PriorityQueue<>((a, b) -> {
			int cmp = Integer.compare(tiers[a], tiers[b]);
			return cmp != 0 ? cmp : Integer.compare(a, b);
		});
		for (int i = 0; i < n; i++) {
			if (inDegree[i] == 0) {
				ready.add(i);
			}
		}

		while (result.size() < n) {
			if (ready.isEmpty()) {
				// Cycle fallback: pick unemitted node with lowest (inDegree, tier, index)
				int pick = -1;
				for (int i = 0; i < n; i++) {
					if (emitted[i]) {
						continue;
					}
					if (pick < 0
							|| inDegree[i] < inDegree[pick]
							|| (inDegree[i] == inDegree[pick] && tiers[i] < tiers[pick])) {
						pick = i;
					}
				}
				if (pick < 0) {
					break;
				}
				ready.add(pick);
			}
			int u = ready.poll();
			if (emitted[u]) {
				continue;
			}
			emitted[u] = true;
			result.add(u);
			for (int v : adj.get(u)) {
				if (!emitted[v]) {
					inDegree[v]--;
					if (inDegree[v] <= 0) {
						ready.add(v);
					}
				}
			}
		}
		return result;
	}

	/**
	 * Cycle-safe transitive required dependency resolver over {@code infos} starting at
	 * {@code targetIndex}. Prefers primary providers ({@code id}/{@code provides}) over nested
	 * {@code embeddedIds} so standalone libraries are chosen without pulling unrelated mods that
	 * merely embed a copy. Returns dependency indices in topological activation order (excluding
	 * {@code targetIndex}).
	 */
	public static List<Integer> resolveTransitiveRequiredDepIndices(final List<ModInfo> infos, final int targetIndex) {
		int n = infos == null ? 0 : infos.size();
		if (n <= 1 || targetIndex < 0 || targetIndex >= n || infos.get(targetIndex) == null) {
			return Collections.emptyList();
		}

		Map<String, List<Integer>> primaryProviders = new LinkedHashMap<>();
		Map<String, List<Integer>> embeddedProviders = new LinkedHashMap<>();
		for (int i = 0; i < n; i++) {
			ModInfo info = infos.get(i);
			if (info == null) {
				continue;
			}
			registerProviderToken(primaryProviders, info.id, i);
			for (String p : info.provides) {
				registerProviderToken(primaryProviders, p, i);
			}
			for (String emb : info.embeddedIds) {
				registerProviderToken(embeddedProviders, emb, i);
			}
		}

		boolean[] visited = new boolean[n];
		int[] queue = new int[n];
		int head = 0;
		int tail = 0;
		visited[targetIndex] = true;
		queue[tail++] = targetIndex;

		Set<Integer> depIndices = new LinkedHashSet<>();
		while (head < tail) {
			int cur = queue[head++];
			ModInfo info = infos.get(cur);
			if (info == null || info.depends.isEmpty()) {
				continue;
			}
			Set<String> selfTokens = new HashSet<>();
			addSelfToken(selfTokens, info.id);
			for (String p : info.provides) {
				addSelfToken(selfTokens, p);
			}
			for (String emb : info.embeddedIds) {
				addSelfToken(selfTokens, emb);
			}
			for (String rawDep : info.depends) {
				String depId = rawDep == null ? "" : rawDep.trim().toLowerCase(Locale.ROOT);
				if (isBuiltinDepId(depId) || selfTokens.contains(depId)) {
					continue;
				}
				String dash = depId.replace('_', '-');
				String alias = canonicalDepAlias(depId);
				if (selfTokens.contains(dash) || selfTokens.contains(alias)) {
					continue;
				}
				List<Integer> matched = lookupProviders(primaryProviders, depId, dash, alias);
				if (matched == null || matched.isEmpty()) {
					matched = lookupProviders(embeddedProviders, depId, dash, alias);
				}
				if (matched == null) {
					continue;
				}
				for (int provIdx : matched) {
					if (provIdx != cur && !visited[provIdx]) {
						visited[provIdx] = true;
						queue[tail++] = provIdx;
						if (provIdx != targetIndex) {
							depIndices.add(provIdx);
						}
					}
				}
			}
		}

		if (depIndices.isEmpty()) {
			return Collections.emptyList();
		}
		if (depIndices.size() == 1) {
			return new ArrayList<>(depIndices);
		}
		List<Integer> subsetIndices = new ArrayList<>(depIndices);
		List<ModInfo> subsetInfos = new ArrayList<>(subsetIndices.size());
		for (int idx : subsetIndices) {
			subsetInfos.add(infos.get(idx));
		}
		List<Integer> sortedLocal = topoSortIndices(subsetInfos);
		List<Integer> ordered = new ArrayList<>(sortedLocal.size());
		for (int localIdx : sortedLocal) {
			if (localIdx >= 0 && localIdx < subsetIndices.size()) {
				ordered.add(subsetIndices.get(localIdx));
			}
		}
		return ordered;
	}

	private static List<Integer> lookupProviders(
			final Map<String, List<Integer>> providers,
			final String depId,
			final String dash,
			final String alias) {
		List<Integer> matched = providers.get(depId);
		if (matched != null && !matched.isEmpty()) {
			return matched;
		}
		if (!dash.equals(depId)) {
			matched = providers.get(dash);
			if (matched != null && !matched.isEmpty()) {
				return matched;
			}
		}
		if (!alias.isEmpty() && !alias.equals(depId) && !alias.equals(dash)) {
			matched = providers.get(alias);
			if (matched != null && !matched.isEmpty()) {
				return matched;
			}
		}
		return null;
	}

	private static void registerProviderToken(final Map<String, List<Integer>> map, final String raw, final int idx) {
		if (raw == null) {
			return;
		}
		String id = raw.trim().toLowerCase(Locale.ROOT);
		if (id.isEmpty()) {
			return;
		}
		addProviderIndex(map, id, idx);
		String dash = id.replace('_', '-');
		if (!dash.equals(id)) {
			addProviderIndex(map, dash, idx);
		}
		String alias = canonicalDepAlias(id);
		if (!alias.isEmpty() && !alias.equals(id) && !alias.equals(dash)) {
			addProviderIndex(map, alias, idx);
		}
	}

	private static void addProviderIndex(final Map<String, List<Integer>> map, final String key, final int idx) {
		List<Integer> list = map.get(key);
		if (list == null) {
			list = new ArrayList<>(2);
			map.put(key, list);
		}
		if (!list.contains(idx)) {
			list.add(idx);
		}
	}

	private static void addSelfToken(final Set<String> set, final String raw) {
		if (raw == null) {
			return;
		}
		String id = raw.trim().toLowerCase(Locale.ROOT);
		if (!id.isEmpty()) {
			set.add(id);
			String dash = id.replace('_', '-');
			if (!dash.equals(id)) {
				set.add(dash);
			}
			String alias = canonicalDepAlias(id);
			if (!alias.isEmpty()) {
				set.add(alias);
			}
		}
	}

	private static String resolveNestedModId(final byte[] jarBytes, final Map<String, LazyZipEntry> nestedEntries) {
		LazyZipEntry fabricEntry = nestedEntries.get("fabric.mod.json");
		if (fabricEntry != null) {
			byte[] b = readLazyEntry(jarBytes, fabricEntry);
			if (b != null) {
				ParsedMeta m = new ParsedMeta("", "");
				parseFabricJson(b, m);
				if (!m.id.isEmpty()) {
					return m.id;
				}
			}
		}
		LazyZipEntry quiltEntry = nestedEntries.get("quilt.mod.json");
		if (quiltEntry != null) {
			byte[] b = readLazyEntry(jarBytes, quiltEntry);
			if (b != null) {
				ParsedMeta m = new ParsedMeta("", "");
				parseQuiltJson(b, m);
				if (!m.id.isEmpty()) {
					return m.id;
				}
			}
		}
		LazyZipEntry tomlEntry = nestedEntries.get("META-INF/neoforge.mods.toml");
		if (tomlEntry == null) {
			tomlEntry = nestedEntries.get("META-INF/mods.toml");
		}
		if (tomlEntry != null) {
			byte[] b = readLazyEntry(jarBytes, tomlEntry);
			if (b != null) {
				ParsedMeta m = new ParsedMeta("", "");
				parseModsToml(b, m);
				if (!m.id.isEmpty()) {
					return m.id;
				}
			}
		}
		return "";
	}

	private static void collectNestedPackEntries(
			final byte[] jarBytes,
			final String folderPrefix,
			final int formatMajor,
			final int formatMinor,
			final Map<String, byte[]> outEntries,
			final int[] nestedCountRef,
			final int depth) {
		if (jarBytes == null || !isZipMagic(jarBytes) || depth > 2) {
			return;
		}
		Map<String, LazyZipEntry> nestedEntries = indexZipSafe(jarBytes);
		if (nestedEntries == null || nestedEntries.isEmpty()) {
			return;
		}
		Map<String, byte[]> localEntries = new LinkedHashMap<>();
		for (Map.Entry<String, LazyZipEntry> e : nestedEntries.entrySet()) {
			String p = e.getKey();
			if (p.startsWith(folderPrefix) && p.length() > folderPrefix.length() && !p.endsWith("/")) {
				byte[] data = readLazyEntry(jarBytes, e.getValue());
				if (data != null) {
					if (isJsonLikePath(p)) {
						data = normalizeStrictJsonBytes(data);
					}
					localEntries.put(p, data);
				}
			}
		}
		if ("data/".equals(folderPrefix)) {
			LazyZipEntry nestedMeta = nestedEntries.get("pack.mcmeta");
			if (nestedMeta != null) {
				byte[] metaBytes = readLazyEntry(jarBytes, nestedMeta);
				if (metaBytes != null) {
					applyMatchingDataOverlays(jarBytes, nestedEntries, "", metaBytes, formatMajor, formatMinor, localEntries);
				}
			}
			if (localEntries.isEmpty()) {
				String primaryBp = selectPrimaryBuiltinDataPackPrefix(nestedEntries, jarBytes, resolveNestedModId(jarBytes, nestedEntries));
				if (primaryBp != null) {
					extractBuiltinDataPackEntries(jarBytes, nestedEntries, primaryBp, formatMajor, formatMinor, localEntries);
				}
			}
		}
		for (Map.Entry<String, byte[]> le : localEntries.entrySet()) {
			outEntries.putIfAbsent(le.getKey(), le.getValue());
		}
		if (depth < 2) {
			for (Map.Entry<String, LazyZipEntry> e : nestedEntries.entrySet()) {
				String pLower = e.getKey().toLowerCase(Locale.ROOT);
				if (isNestedJarPath(pLower)) {
					nestedCountRef[0]++;
					if (nestedCountRef[0] <= MAX_NESTED_JARS) {
						byte[] subJar = readLazyEntry(jarBytes, e.getValue());
						if (subJar != null) {
							collectNestedPackEntries(subJar, folderPrefix, formatMajor, formatMinor, outEntries, nestedCountRef, depth + 1);
						}
					}
				}
			}
		}
	}

	private static void parsePackMcmeta(final byte[] bytes, final ParsedMeta out) {
		Object parsed = parseJson(new String(bytes, StandardCharsets.UTF_8));
		if (!(parsed instanceof Map<?, ?> root)) {
			return;
		}
		Object packObj = root.get("pack");
		if (!(packObj instanceof Map<?, ?> pack)) {
			return;
		}
		String desc = extractTextComponent(pack.get("description"));
		if (!desc.isEmpty()) {
			out.description = desc;
		}
	}

	private static String extractTextComponent(final Object obj) {
		if (obj instanceof String s) {
			return s.trim();
		}
		if (obj instanceof Map<?, ?> map) {
			StringBuilder sb = new StringBuilder();
			String text = asString(map.get("text"));
			if (!text.isEmpty()) {
				sb.append(text);
			}
			Object extra = map.get("extra");
			if (extra instanceof List<?> list) {
				for (Object item : list) {
					String part = extractTextComponent(item);
					if (!part.isEmpty()) {
						sb.append(part);
					}
				}
			}
			return sb.toString().trim();
		}
		if (obj instanceof List<?> list) {
			StringBuilder sb = new StringBuilder();
			for (Object item : list) {
				String part = extractTextComponent(item);
				if (!part.isEmpty()) {
					sb.append(part);
				}
			}
			return sb.toString().trim();
		}
		return "";
	}

	private static boolean isNonExecutableClass(final String lowerPath) {
		return lowerPath.equals("module-info.class")
			|| lowerPath.endsWith("/module-info.class")
			|| lowerPath.equals("package-info.class")
			|| lowerPath.endsWith("/package-info.class");
	}

	private static String normalizeZipPath(final String raw) {
		if (raw == null) {
			return "";
		}
		String p = raw.replace('\\', '/');
		while (p.startsWith("/")) {
			p = p.substring(1);
		}
		if (p.contains("../") || p.equals("..")) {
			return "";
		}
		return p;
	}

	/**
	 * When a zip wraps its entire contents in one top-level folder (and does NOT already have
	 * standard root descriptors/folders at root), return that folder prefix (with trailing '/').
	 */
	private static String detectOptionalSingleRoot(final Set<String> entryNames) {
		String common = null;
		for (String name : entryNames) {
			int slash = name.indexOf('/');
			if (slash <= 0) {
				return "";
			}
			String first = name.substring(0, slash + 1);
			if (first.equals("assets/") || first.equals("data/") || first.equals("META-INF/")) {
				return "";
			}
			if (common == null) {
				common = first;
			} else if (!common.equals(first)) {
				return "";
			}
		}
		return common == null ? "" : common;
	}

	private static Map<String, LazyZipEntry> stripRootPrefixLazy(
			final Map<String, LazyZipEntry> raw,
			final String prefix) {
		if (prefix.isEmpty()) {
			return raw;
		}
		Map<String, LazyZipEntry> out = new LinkedHashMap<>(raw.size());
		for (Map.Entry<String, LazyZipEntry> e : raw.entrySet()) {
			String key = e.getKey();
			if (key.startsWith(prefix) && key.length() > prefix.length()) {
				out.put(key.substring(prefix.length()), e.getValue());
			}
		}
		return out;
	}

	private static ModInfo invalid(final String filename, final String id, final String name, final String reason) {
		return new ModInfo(
			filename, ModKind.INVALID, id, name, "", "", "", "invalid", "",
			0, 0, 0, 0, false, false, Collections.emptyList(), reason);
	}

	private static String buildDataAssetSummary(final int assetCount, final int dataCount, final String loader) {
		StringBuilder sb = new StringBuilder("Pure ");
		if (assetCount > 0 && dataCount > 0) {
			sb.append("asset+data mod (").append(assetCount).append(" assets, ").append(dataCount).append(" data)");
		} else if (assetCount > 0) {
			sb.append("asset mod (").append(assetCount).append(" assets)");
		} else if (dataCount > 0) {
			sb.append("data mod (").append(dataCount).append(" data files)");
		} else {
			sb.append("pack mod");
		}
		if (!"datapack".equals(loader) && !"unknown".equals(loader)) {
			sb.append(" [").append(loader).append("]");
		}
		sb.append(" - loads directly in browser");
		return sb.toString();
	}

	private static String stripExtension(final String filename) {
		String lower = filename.toLowerCase(Locale.ROOT);
		if (lower.endsWith(".mcmod.zip")) {
			return filename.substring(0, filename.length() - ".mcmod.zip".length());
		}
		int dot = filename.lastIndexOf('.');
		return dot > 0 ? filename.substring(0, dot) : filename;
	}

	private static String slugify(final String text) {
		StringBuilder sb = new StringBuilder();
		boolean prevDash = false;
		for (int i = 0; i < text.length(); i++) {
			char c = Character.toLowerCase(text.charAt(i));
			if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
				sb.append(c);
				prevDash = false;
			} else if (!prevDash && sb.length() > 0) {
				sb.append('-');
				prevDash = true;
			}
		}
		int end = sb.length();
		while (end > 0 && sb.charAt(end - 1) == '-') {
			end--;
		}
		return end == 0 ? "mod" : sb.substring(0, end);
	}

	private static String asString(final Object o) {
		if (o instanceof String s) {
			return s.trim();
		}
		if (o instanceof Number || o instanceof Boolean) {
			return String.valueOf(o);
		}
		return "";
	}

	private static String extractAuthors(final Object primary, final Object secondary) {
		String out = extractAuthorsOne(primary);
		return out.isEmpty() ? extractAuthorsOne(secondary) : out;
	}

	private static String extractAuthorsOne(final Object obj) {
		if (obj instanceof String s) {
			return s.trim();
		}
		if (obj instanceof List<?> list) {
			List<String> names = new ArrayList<>();
			for (Object item : list) {
				if (item instanceof String s && !s.trim().isEmpty()) {
					names.add(s.trim());
				} else if (item instanceof Map<?, ?> m) {
					String n = asString(m.get("name"));
					if (!n.isEmpty()) {
						names.add(n);
					}
				}
			}
			return String.join(", ", names);
		}
		return "";
	}

	static Object parseJson(final String text) {
		if (text == null) {
			return null;
		}
		String clean = needsStrictJsonNormalization(text) ? normalizeStrictJsonString(text) : text;
		JsonReader r = new JsonReader(clean);
		try {
			return r.readValue();
		} catch (RuntimeException e) {
			return null;
		}
	}

	private static final class JsonReader {
		private final String src;
		private final int len;
		private int pos;

		JsonReader(final String src) {
			this.src = src;
			this.len = src.length();
		}

		Object readValue() {
			skipWs();
			if (this.pos >= this.len) {
				return null;
			}
			char c = this.src.charAt(this.pos);
			if (c == '{') {
				return readObject();
			}
			if (c == '[') {
				return readArray();
			}
			if (c == '"') {
				return readString();
			}
			if (c == 't' && this.src.startsWith("true", this.pos)) {
				this.pos += 4;
				return Boolean.TRUE;
			}
			if (c == 'f' && this.src.startsWith("false", this.pos)) {
				this.pos += 5;
				return Boolean.FALSE;
			}
			if (c == 'n' && this.src.startsWith("null", this.pos)) {
				this.pos += 4;
				return null;
			}
			if (c == '-' || (c >= '0' && c <= '9')) {
				return readNumber();
			}
			throw new IllegalArgumentException("Unexpected char at " + this.pos);
		}

		private Map<String, Object> readObject() {
			Map<String, Object> map = new LinkedHashMap<>();
			this.pos++; // '{'
			skipWs();
			if (this.pos < this.len && this.src.charAt(this.pos) == '}') {
				this.pos++;
				return map;
			}
			while (this.pos < this.len) {
				skipWs();
				if (this.pos >= this.len || this.src.charAt(this.pos) == '}') {
					if (this.pos < this.len) {
						this.pos++;
					}
					break;
				}
				if (this.src.charAt(this.pos) != '"') {
					break;
				}
				String key = readString();
				skipWs();
				if (this.pos >= this.len || this.src.charAt(this.pos) != ':') {
					break;
				}
				this.pos++;
				Object val = readValue();
				map.put(key, val);
				skipWs();
				if (this.pos < this.len && this.src.charAt(this.pos) == ',') {
					this.pos++;
					continue;
				}
				if (this.pos < this.len && this.src.charAt(this.pos) == '}') {
					this.pos++;
				}
				break;
			}
			return map;
		}

		private List<Object> readArray() {
			List<Object> list = new ArrayList<>();
			this.pos++;
			skipWs();
			if (this.pos < this.len && this.src.charAt(this.pos) == ']') {
				this.pos++;
				return list;
			}
			while (this.pos < this.len) {
				skipWs();
				if (this.pos >= this.len || this.src.charAt(this.pos) == ']') {
					if (this.pos < this.len) {
						this.pos++;
					}
					break;
				}
				list.add(readValue());
				skipWs();
				if (this.pos < this.len && this.src.charAt(this.pos) == ',') {
					this.pos++;
					continue;
				}
				if (this.pos < this.len && this.src.charAt(this.pos) == ']') {
					this.pos++;
				}
				break;
			}
			return list;
		}

		private String readString() {
			this.pos++; // opening '"'
			StringBuilder sb = new StringBuilder();
			while (this.pos < this.len) {
				char c = this.src.charAt(this.pos++);
				if (c == '"') {
					return sb.toString();
				}
				if (c == '\\' && this.pos < this.len) {
					char esc = this.src.charAt(this.pos++);
					switch (esc) {
						case '"': sb.append('"'); break;
						case '\\': sb.append('\\'); break;
						case '/': sb.append('/'); break;
						case 'b': sb.append('\b'); break;
						case 'f': sb.append('\f'); break;
						case 'n': sb.append('\n'); break;
						case 'r': sb.append('\r'); break;
						case 't': sb.append('\t'); break;
						case 'u':
							if (this.pos + 4 <= this.len) {
								try {
									sb.append((char) Integer.parseInt(this.src.substring(this.pos, this.pos + 4), 16));
								} catch (NumberFormatException ignored) {
									sb.append('?');
								}
								this.pos += 4;
							}
							break;
						default:
							sb.append(esc);
							break;
					}
				} else {
					sb.append(c);
				}
			}
			return sb.toString();
		}

		private Number readNumber() {
			int start = this.pos;
			if (this.src.charAt(this.pos) == '-') {
				this.pos++;
			}
			boolean fp = false;
			while (this.pos < this.len) {
				char c = this.src.charAt(this.pos);
				if (c >= '0' && c <= '9') {
					this.pos++;
				} else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
					fp = true;
					this.pos++;
				} else {
					break;
				}
			}
			String token = this.src.substring(start, this.pos);
			try {
				if (fp) {
					return Double.valueOf(token);
				}
				return Long.valueOf(token);
			} catch (NumberFormatException e) {
				return 0;
			}
		}

		private void skipWs() {
			while (this.pos < this.len) {
				char c = this.src.charAt(this.pos);
				if (c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\uFEFF') {
					this.pos++;
				} else if (c == '/' && this.pos + 1 < this.len && this.src.charAt(this.pos + 1) == '/') {
					this.pos += 2;
					while (this.pos < this.len && this.src.charAt(this.pos) != '\n') {
						this.pos++;
					}
				} else if (c == '/' && this.pos + 1 < this.len && this.src.charAt(this.pos + 1) == '*') {
					this.pos += 2;
					while (this.pos + 1 < this.len && !(this.src.charAt(this.pos) == '*' && this.src.charAt(this.pos + 1) == '/')) {
						this.pos++;
					}
					this.pos = Math.min(this.len, this.pos + 2);
				} else {
					break;
				}
			}
		}
	}
}
