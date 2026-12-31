// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web.mods;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.NativeImage;
import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.client.web.WebPacks;
import net.minecraft.client.web.WebSaves;
import net.minecraft.client.web.shaderpack.ShaderPacks;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Int8Array;

/**
 * Java bridge to {@code window.MinecraftWebModrinth} (Modrinth v2 API &amp; CDN tunneled end-to-end
 * over WISP Relays via TLS 1.3 + HTTP/1.1 keep-alive). Manages thumbnail {@link TextureResources}
 * caching, search/project/version queries, and 1-click installation into {@link WebMods},
 * {@link ShaderPacks}, and {@link WebPacks}.
 */
public final class ModrinthClient {
	public static final int THUMB_SIZE = 64;
	private static final int MAX_THUMB_TEXTURES = 160;
	private static final String LS_INSTALLED_MAP = "minecraft_web:modrinth.installed";
	private static final String LS_INSTALLED_META = "minecraft_web:modrinth.meta";
	private static final String RESOURCEPACKS_DIR = "/resourcepacks";

	private static final Map<Identifier, TextureResources> THUMB_RESOURCES = new HashMap<>();
	private static final Map<String, Identifier> THUMB_TEXTURES = new LinkedHashMap<>(64, 0.75F, true) {
		@Override
		protected boolean removeEldestEntry(final Map.Entry<String, Identifier> eldest) {
			if (this.size() > MAX_THUMB_TEXTURES) {
				Identifier evicted = eldest.getValue();
				if (evicted != null) {
					Minecraft mc = Minecraft.getInstance();
					if (mc != null && mc.getTextureManager() != null) {
						try {
							mc.getTextureManager().release(evicted);
						} catch (Throwable ignored) {
						}
					}
					TextureResources res = THUMB_RESOURCES.remove(evicted);
					if (res != null) {
						try {
							res.close();
						} catch (Throwable ignored) {
						}
					}
				}
				return true;
			}
			return false;
		}
	};
	private static final Set<String> THUMB_INFLIGHT = new HashSet<>();
	private static final Set<String> THUMB_FAILED = new HashSet<>();
	private static final Set<String> SESSION_INSTALLED_IDS = new HashSet<>();
	private static final Set<String> SESSION_INSTALLED_SLUGS = new HashSet<>();
	private static final Map<String, String> SESSION_FILE_TO_SLUG = new HashMap<>();
	private static final Map<String, String> INSTALLED_PROJECT_FILES = new HashMap<>();
	private static final Map<String, InstalledMeta> INSTALLED_META_BY_FILE = new HashMap<>();
	private static boolean installedMapLoaded;

	/** Persisted Modrinth source metadata for an installed mod or modpack file. */
	public static final class InstalledMeta {
		public final String projectId;
		public final String slug;
		public final String versionId;
		public final String filename;
		public final String downloadUrl;
		public final String sha1;
		public final String sha512;
		public final String projectType;
		public final String clientSide;
		public final String serverSide;

		public InstalledMeta(
				final String projectId, final String slug, final String versionId, final String filename,
				final String downloadUrl, final String sha1, final String sha512,
				final String projectType, final String clientSide, final String serverSide) {
			this.projectId = projectId == null ? "" : projectId;
			this.slug = slug == null ? "" : slug;
			this.versionId = versionId == null ? "" : versionId;
			this.filename = filename == null ? "" : filename;
			this.downloadUrl = downloadUrl == null ? "" : downloadUrl;
			this.sha1 = sha1 == null ? "" : sha1;
			this.sha512 = sha512 == null ? "" : sha512;
			this.projectType = projectType == null ? "mod" : projectType;
			this.clientSide = clientSide == null ? "" : clientSide;
			this.serverSide = serverSide == null ? "" : serverSide;
		}

		public boolean isServerUnsupported() {
			return "unsupported".equalsIgnoreCase(this.serverSide);
		}
	}

	private static int searchGeneration;
	private static int installRevision;
	private static boolean installInProgress;

	private ModrinthClient() {
	}

	/** True while a Modrinth mod, modpack, or LAN sync install is currently running. */
	public static boolean isInstallInProgress() {
		return installInProgress;
	}

	@Nullable
	private static BiConsumer<Boolean, String> acquireInstallSlot(
			final BiConsumer<Boolean, String> onDone, final String project, final String version, final String type) {
		if (installInProgress) {
			if (onDone != null) {
				onDone.accept(false, "Another mod install is already in progress");
			}
			return null;
		}
		installInProgress = true;
		final boolean[] released = new boolean[] { false };
		return (ok, msg) -> {
			if (!released[0]) {
				released[0] = true;
				installInProgress = false;
				if (!ok && ("mod".equals(type) || "modpack".equals(type))) {
					WebMods.reportModFailure(project, version, "Installing " + type, msg);
				}
			}
			if (onDone != null) {
				onDone.accept(ok, msg);
			}
		};
	}

	/** Monotonic revision bumped whenever an install or uninstall mutates tracked Modrinth state. */
	public static int installRevision() {
		return installRevision;
	}

	/** Notify UI caches that installed mods or packs changed outside ModrinthClient. */
	public static void bumpInstallRevision() {
		installRevision++;
	}

	public static final class ProjectHit {
		public final String id;
		public final String slug;
		public final String title;
		public final String description;
		public final String author;
		public final String projectType;
		public final String iconUrl;
		public final long downloads;
		public final long follows;
		public final String latestVersion;
		public final String latestGameVersion;
		public final boolean supportsTarget;
		public final String clientSide;
		public final String serverSide;
		public final List<String> categories;
		public final List<String> loaders;
		public final List<String> gameVersions;

		ProjectHit(
				final String id, final String slug, final String title, final String description,
				final String author, final String projectType, final String iconUrl,
				final long downloads, final long follows, final String latestVersion,
				final String latestGameVersion, final boolean supportsTarget,
				final String clientSide, final String serverSide,
				final List<String> categories, final List<String> gameVersions) {
			this(id, slug, title, description, author, projectType, iconUrl, downloads, follows,
				latestVersion, latestGameVersion, supportsTarget, clientSide, serverSide,
				categories, Collections.emptyList(), gameVersions);
		}

		ProjectHit(
				final String id, final String slug, final String title, final String description,
				final String author, final String projectType, final String iconUrl,
				final long downloads, final long follows, final String latestVersion,
				final String latestGameVersion, final boolean supportsTarget,
				final String clientSide, final String serverSide,
				final List<String> categories, final List<String> loaders, final List<String> gameVersions) {
			this.id = id;
			this.slug = slug;
			this.title = title;
			this.description = description;
			this.author = author;
			this.projectType = projectType;
			this.iconUrl = iconUrl;
			this.downloads = downloads;
			this.follows = follows;
			this.latestVersion = latestVersion;
			this.latestGameVersion = latestGameVersion != null ? latestGameVersion : "";
			this.supportsTarget = supportsTarget;
			this.clientSide = clientSide;
			this.serverSide = serverSide;
			this.categories = categories;
			this.loaders = loaders == null ? Collections.emptyList() : loaders;
			this.gameVersions = gameVersions;
		}

		public boolean isModpack() {
			return "modpack".equals(this.projectType);
		}

		public boolean isFabricCompatible() {
			if (this.loaders.isEmpty()) {
				return true;
			}
			for (String l : this.loaders) {
				if ("fabric".equalsIgnoreCase(l) || "quilt".equalsIgnoreCase(l) || "datapack".equalsIgnoreCase(l)) {
					return true;
				}
			}
			return false;
		}

		public String loaderLabel() {
			if (this.loaders.isEmpty()) {
				return "";
			}
			boolean hasFabric = false;
			boolean hasQuilt = false;
			boolean hasForge = false;
			boolean hasNeo = false;
			boolean hasDp = false;
			for (String l : this.loaders) {
				if ("fabric".equalsIgnoreCase(l)) hasFabric = true;
				else if ("quilt".equalsIgnoreCase(l)) hasQuilt = true;
				else if ("forge".equalsIgnoreCase(l)) hasForge = true;
				else if ("neoforge".equalsIgnoreCase(l)) hasNeo = true;
				else if ("datapack".equalsIgnoreCase(l)) hasDp = true;
			}
			if (hasFabric) return "Fabric";
			if (hasQuilt) return "Quilt";
			if (hasDp) return "Datapack";
			if (hasNeo && hasForge) return "Forge/Neo";
			if (hasNeo) return "NeoForge";
			if (hasForge) return "Forge";
			return capitalize(this.loaders.get(0));
		}

		public boolean supportsTarget() {
			return this.supportsTarget;
		}

		public String latestMcVersion() {
			if (!this.latestGameVersion.isEmpty()) {
				return this.latestGameVersion;
			}
			return this.gameVersions.isEmpty() ? "" : this.gameVersions.get(this.gameVersions.size() - 1);
		}

		public boolean isOutdatedMcVersion() {
			return !this.supportsTarget && !latestMcVersion().isEmpty();
		}

		public String outdatedWarningBadge() {
			if (!isOutdatedMcVersion()) {
				return "";
			}
			return "! MC " + latestMcVersion() + " - outdated, may have issues";
		}

		public String formattedDownloads() {
			return formatCount(this.downloads);
		}

		public String typeBadge() {
			if ("modpack".equals(this.projectType)) {
				return "[Modpack]";
			}
			if ("shader".equals(this.projectType)) {
				return "[Shader]";
			}
			if ("resourcepack".equals(this.projectType)) {
				return "[Resource]";
			}
			if ("datapack".equals(this.projectType)) {
				return "[Data]";
			}
			String ll = this.loaderLabel();
			return ll.isEmpty() ? "[Fabric]" : ("[" + ll + "]");
		}

		public int typeBadgeColor() {
			if ("modpack".equals(this.projectType)) {
				return 0xFFAA77FF;
			}
			if ("shader".equals(this.projectType)) {
				return 0xFFFF77FF;
			}
			if ("resourcepack".equals(this.projectType)) {
				return 0xFF55FFFF;
			}
			if ("datapack".equals(this.projectType)) {
				return 0xFFFFAA00;
			}
			if (!this.isFabricCompatible()) {
				return 0xFFFFAA00;
			}
			return 0xFF55FF55;
		}

		public int accentColor() {
			int h = this.slug.hashCode();
			int r = 70 + ((h >>> 16) & 0x7F);
			int g = 70 + ((h >>> 8) & 0x7F);
			int b = 70 + (h & 0x7F);
			return 0xFF000000 | (r << 16) | (g << 8) | b;
		}

		public String monogram() {
			String s = this.title.isEmpty() ? this.slug : this.title;
			return s.isEmpty() ? "M" : s.substring(0, 1).toUpperCase(Locale.ROOT);
		}

		public String metaSummary() {
			StringBuilder sb = new StringBuilder();
			int added = 0;
			for (String cat : this.categories) {
				if ("fabric".equalsIgnoreCase(cat) || "quilt".equalsIgnoreCase(cat)
						|| "forge".equalsIgnoreCase(cat) || "neoforge".equalsIgnoreCase(cat)
						|| "iris".equalsIgnoreCase(cat) || "optifine".equalsIgnoreCase(cat)) {
					continue;
				}
				if (added > 0) {
					sb.append(" · ");
				}
				sb.append(capitalize(cat));
				if (++added >= 3) {
					break;
				}
			}
			if (!this.gameVersions.isEmpty()) {
				String latest = this.gameVersions.get(this.gameVersions.size() - 1);
				if (sb.length() > 0) {
					sb.append(" · ");
				}
				sb.append("MC ").append(latest);
			}
			if ("required".equals(this.clientSide) || "optional".equals(this.clientSide)) {
				if (sb.length() > 0) {
					sb.append(" · ");
				}
				sb.append("Client");
			}
			return sb.toString();
		}
	}

	public static final class SearchResult {
		public final List<ProjectHit> hits;
		public final int offset;
		public final int limit;
		public final int rawHitCount;
		public final int nextOffset;
		public final int totalHits;
		public final String appliedLoader;
		public final String appliedMcVersion;
		public final String fallbackNote;
		public final String relayLabel;
		public final String transport;

		SearchResult(final List<ProjectHit> hits, final int offset, final int limit, final int totalHits,
				final String relayLabel, final String transport) {
			this(hits, offset, limit, hits.size(), offset + hits.size(), totalHits, "", "any", "", relayLabel, transport);
		}

		SearchResult(final List<ProjectHit> hits, final int offset, final int limit,
				final int rawHitCount, final int nextOffset, final int totalHits,
				final String appliedLoader, final String appliedMcVersion, final String fallbackNote,
				final String relayLabel, final String transport) {
			this.hits = hits;
			this.offset = offset;
			this.limit = limit;
			this.rawHitCount = rawHitCount;
			this.nextOffset = nextOffset;
			this.totalHits = totalHits;
			this.appliedLoader = appliedLoader == null ? "" : appliedLoader;
			this.appliedMcVersion = appliedMcVersion == null ? "any" : appliedMcVersion;
			this.fallbackNote = fallbackNote == null ? "" : fallbackNote;
			this.relayLabel = relayLabel;
			this.transport = transport;
		}

		public boolean hasMore() {
			return this.rawHitCount > 0 && this.nextOffset < this.totalHits;
		}
	}

	/** Manifest summary of a Modrinth {@code .mrpack} modpack version. */
	public static final class ModpackSummary {
		public final String name;
		public final String versionId;
		public final String summary;
		public final String mcVersion;
		public final String loader;
		public final int modCount;
		public final int resourcePackCount;
		public final int shaderPackCount;
		public final int dataPackCount;
		public final int overrideCount;
		public final int clientFileCount;
		public final int skippedServerOnlyCount;
		public final long totalDownloadBytes;
		public final List<String> modNames;

		ModpackSummary(final String name, final String versionId, final String summary,
				final String mcVersion, final String loader, final int modCount,
				final int resourcePackCount, final int shaderPackCount, final int dataPackCount,
				final int overrideCount, final int clientFileCount, final int skippedServerOnlyCount,
				final long totalDownloadBytes, final List<String> modNames) {
			this.name = name == null ? "" : name;
			this.versionId = versionId == null ? "" : versionId;
			this.summary = summary == null ? "" : summary;
			this.mcVersion = mcVersion == null ? "" : mcVersion;
			this.loader = loader == null ? "unknown" : loader;
			this.modCount = modCount;
			this.resourcePackCount = resourcePackCount;
			this.shaderPackCount = shaderPackCount;
			this.dataPackCount = dataPackCount;
			this.overrideCount = overrideCount;
			this.clientFileCount = clientFileCount;
			this.skippedServerOnlyCount = skippedServerOnlyCount;
			this.totalDownloadBytes = totalDownloadBytes;
			this.modNames = modNames == null ? Collections.emptyList() : modNames;
		}

		public String formattedTotalSize() {
			if (this.totalDownloadBytes <= 0L) {
				return "";
			}
			if (this.totalDownloadBytes >= 1024L * 1024L) {
				long tenths = (this.totalDownloadBytes * 10L) / (1024L * 1024L);
				return (tenths / 10L) + "." + (tenths % 10L) + " MB";
			}
			return Math.max(1L, this.totalDownloadBytes / 1024L) + " KB";
		}

		public String shortStats() {
			List<String> parts = new ArrayList<>();
			if (this.modCount > 0) {
				parts.add(this.modCount + (this.modCount == 1 ? " mod" : " mods"));
			}
			int packCount = this.resourcePackCount + this.shaderPackCount + this.dataPackCount;
			if (packCount > 0) {
				parts.add(packCount + (packCount == 1 ? " pack" : " packs"));
			}
			if (this.overrideCount > 0) {
				parts.add(this.overrideCount + (this.overrideCount == 1 ? " override" : " overrides"));
			}
			String size = this.formattedTotalSize();
			if (!size.isEmpty()) {
				parts.add(size);
			}
			return String.join(" · ", parts);
		}
	}

	/** Verified mod download spec used by LAN mod sync ({@code @lan-modsync}). */
	public static final class SyncModSpec {
		public final String projectId;
		public final String slug;
		public final String versionId;
		public final String title;
		public final String filename;
		public final String downloadUrl;
		public final String sha1;
		public final String sha512;
		public final long fileSize;
		public final boolean required;

		public SyncModSpec(final String projectId, final String slug, final String versionId,
				final String title, final String filename, final String downloadUrl,
				final String sha1, final String sha512, final long fileSize, final boolean required) {
			this.projectId = projectId == null ? "" : projectId;
			this.slug = slug == null ? "" : slug;
			this.versionId = versionId == null ? "" : versionId;
			this.title = title == null ? "" : title;
			this.filename = filename == null ? "" : filename;
			this.downloadUrl = downloadUrl == null ? "" : downloadUrl;
			this.sha1 = sha1 == null ? "" : sha1;
			this.sha512 = sha512 == null ? "" : sha512;
			this.fileSize = Math.max(0L, fileSize);
			this.required = required;
		}
	}

	public static final class ProjectDetail {
		public final String id;
		public final String slug;
		public final String title;
		public final String description;
		public final String body;
		public final String projectType;
		public final String iconUrl;
		public final long downloads;
		public final long followers;
		public final String license;
		public final String clientSide;
		public final String serverSide;
		public final List<String> categories;
		public final List<String> loaders;
		public final List<String> gameVersions;

		ProjectDetail(
				final String id, final String slug, final String title, final String description,
				final String body, final String projectType, final String iconUrl,
				final long downloads, final long followers, final String license,
				final String clientSide, final String serverSide,
				final List<String> categories, final List<String> loaders, final List<String> gameVersions) {
			this.id = id;
			this.slug = slug;
			this.title = title;
			this.description = description;
			this.body = body;
			this.projectType = projectType;
			this.iconUrl = iconUrl;
			this.downloads = downloads;
			this.followers = followers;
			this.license = license;
			this.clientSide = clientSide;
			this.serverSide = serverSide;
			this.categories = categories;
			this.loaders = loaders;
			this.gameVersions = gameVersions;
		}
	}

	public static final String TARGET_MC_VERSION = SharedConstants.getCurrentVersion().name();
	private static final String TARGET_MC_FAMILY = mcFamily(TARGET_MC_VERSION);
	public static final String TARGET_MC_LABEL = "MC " + TARGET_MC_FAMILY;

	private static String mcFamily(final String version) {
		String release = version.split("-", 2)[0];
		int patch = release.indexOf('.', release.indexOf('.') + 1);
		return patch < 0 ? release : release.substring(0, patch);
	}

	/** Preference order for downloads; older releases remain selectable. */
	enum McCompatibility {
		EXACT, FAMILY, OTHER;

		static McCompatibility of(final List<String> versions) {
			McCompatibility match = OTHER;
			for (String version : versions) {
				if (TARGET_MC_VERSION.equals(version)) {
					return EXACT;
				}
				if (version != null && (TARGET_MC_FAMILY.equals(version)
						|| version.startsWith(TARGET_MC_FAMILY + ".") || version.startsWith(TARGET_MC_FAMILY + "-"))) {
					match = FAMILY;
				}
			}
			return match;
		}
	}

	public static final class ProjectVersion {
		public final String id;
		public final String name;
		public final String versionNumber;
		public final String versionType;
		public final String datePublished;
		public final long downloads;
		public final List<String> gameVersions;
		public final List<String> loaders;
		public final String fileUrl;
		public final String filename;
		public final long fileSize;
		public final String sha1;
		public final String sha512;
		public final int requiredDepCount;
		public final List<String> requiredDepIds;
		final McCompatibility compatibility;

		ProjectVersion(
				final String id, final String name, final String versionNumber, final String versionType,
				final String datePublished, final long downloads, final List<String> gameVersions,
				final List<String> loaders, final String fileUrl, final String filename,
				final long fileSize, final String sha1, final String sha512, final int requiredDepCount,
				final List<String> requiredDepIds) {
			this.id = id;
			this.name = name;
			this.versionNumber = versionNumber;
			this.versionType = versionType;
			this.datePublished = datePublished;
			this.downloads = downloads;
			this.gameVersions = gameVersions;
			this.loaders = loaders;
			this.fileUrl = fileUrl;
			this.filename = filename;
			this.fileSize = fileSize;
			this.sha1 = sha1;
			this.sha512 = sha512 == null ? "" : sha512;
			this.requiredDepCount = requiredDepCount;
			this.requiredDepIds = requiredDepIds;
			this.compatibility = McCompatibility.of(gameVersions);
		}

		public String formattedSize() {
			if (this.fileSize <= 0L) {
				return "";
			}
			if (this.fileSize >= 1024L * 1024L) {
				long tenths = (this.fileSize * 10L) / (1024L * 1024L);
				return (tenths / 10L) + "." + (tenths % 10L) + " MB";
			}
			return Math.max(1L, this.fileSize / 1024L) + " KB";
		}

		public String channelBadge() {
			if ("beta".equalsIgnoreCase(this.versionType)) {
				return "[Beta]";
			}
			if ("alpha".equalsIgnoreCase(this.versionType)) {
				return "[Alpha]";
			}
			return "[Release]";
		}

		public int channelColor() {
			if ("beta".equalsIgnoreCase(this.versionType)) {
				return 0xFFFFAA00;
			}
			if ("alpha".equalsIgnoreCase(this.versionType)) {
				return 0xFFFF5555;
			}
			return 0xFF55FF55;
		}

		public String mcVersionsShort() {
			if (this.gameVersions.isEmpty()) {
				return "";
			}
			if (this.gameVersions.size() == 1) {
				return this.gameVersions.get(0);
			}
			return this.gameVersions.get(0) + ".." + this.gameVersions.get(this.gameVersions.size() - 1);
		}

		public boolean supportsTarget() {
			return this.compatibility != McCompatibility.OTHER;
		}

		public boolean isOutdatedMcVersion() {
			return !this.gameVersions.isEmpty() && !this.supportsTarget();
		}
	}

	public static boolean isAvailable() {
		return jsAvailable();
	}

	private static int thumbGeneration;

	public static void clearFailedThumbnails() {
		THUMB_FAILED.clear();
	}

	/** Cancel queued thumbnail fetches when switching tabs or starting a new search. */
	public static void cancelPendingThumbnails() {
		thumbGeneration++;
		THUMB_INFLIGHT.clear();
		if (jsAvailable()) {
			jsCancelPendingThumbnails();
		}
	}

	public static void clearSearchCache() {
		if (jsAvailable()) {
			jsClearSearchCache();
		}
	}

	private static void ensureInstalledMapLoaded() {
		if (installedMapLoaded) {
			return;
		}
		installedMapLoaded = true;
		String raw = jsLsGet(LS_INSTALLED_MAP);
		if (raw != null && !raw.isEmpty()) {
			try {
				JsonElement el = JsonParser.parseString(raw);
				if (el != null && el.isJsonObject()) {
					for (Map.Entry<String, JsonElement> entry : el.getAsJsonObject().entrySet()) {
						if (entry.getValue() != null && !entry.getValue().isJsonNull()) {
							String pid = entry.getKey();
							String fn = entry.getValue().getAsString();
							if (pid != null && !pid.isEmpty() && fn != null && !fn.isEmpty()) {
								INSTALLED_PROJECT_FILES.put(pid, fn);
							}
						}
					}
				}
			} catch (Throwable ignored) {
			}
		}
		String rawMeta = jsLsGet(LS_INSTALLED_META);
		if (rawMeta != null && !rawMeta.isEmpty()) {
			try {
				JsonElement el = JsonParser.parseString(rawMeta);
				if (el != null && el.isJsonObject()) {
					for (Map.Entry<String, JsonElement> entry : el.getAsJsonObject().entrySet()) {
						if (entry.getValue() != null && entry.getValue().isJsonObject()) {
							JsonObject o = entry.getValue().getAsJsonObject();
							String fn = strOf(o, "filename");
							if (fn.isEmpty()) {
								fn = entry.getKey();
							}
							if (!fn.isEmpty()) {
								INSTALLED_META_BY_FILE.put(fn.toLowerCase(Locale.ROOT), new InstalledMeta(
									strOf(o, "projectId"), strOf(o, "slug"), strOf(o, "versionId"), fn,
									strOf(o, "downloadUrl"), strOf(o, "sha1"), strOf(o, "sha512"),
									strOf(o, "projectType"), strOf(o, "clientSide"), strOf(o, "serverSide")));
							}
						}
					}
				}
			} catch (Throwable ignored) {
			}
		}
	}

	private static void saveInstalledMap() {
		try {
			JsonObject obj = new JsonObject();
			for (Map.Entry<String, String> entry : INSTALLED_PROJECT_FILES.entrySet()) {
				obj.addProperty(entry.getKey(), entry.getValue());
			}
			jsLsSet(LS_INSTALLED_MAP, obj.size() == 0 ? "" : obj.toString());
		} catch (Throwable ignored) {
		}
		try {
			JsonObject metaObj = new JsonObject();
			for (Map.Entry<String, InstalledMeta> entry : INSTALLED_META_BY_FILE.entrySet()) {
				InstalledMeta m = entry.getValue();
				if (m == null || m.filename.isEmpty()) {
					continue;
				}
				JsonObject o = new JsonObject();
				if (!m.projectId.isEmpty()) o.addProperty("projectId", m.projectId);
				if (!m.slug.isEmpty()) o.addProperty("slug", m.slug);
				if (!m.versionId.isEmpty()) o.addProperty("versionId", m.versionId);
				o.addProperty("filename", m.filename);
				if (!m.downloadUrl.isEmpty()) o.addProperty("downloadUrl", m.downloadUrl);
				if (!m.sha1.isEmpty()) o.addProperty("sha1", m.sha1);
				if (!m.sha512.isEmpty()) o.addProperty("sha512", m.sha512);
				if (!m.projectType.isEmpty()) o.addProperty("projectType", m.projectType);
				if (!m.clientSide.isEmpty()) o.addProperty("clientSide", m.clientSide);
				if (!m.serverSide.isEmpty()) o.addProperty("serverSide", m.serverSide);
				metaObj.add(entry.getKey(), o);
			}
			jsLsSet(LS_INSTALLED_META, metaObj.size() == 0 ? "" : metaObj.toString());
		} catch (Throwable ignored) {
		}
	}

	private static void recordInstalledMeta(final InstalledMeta meta, final boolean saveNow) {
		if (meta == null || meta.filename.isEmpty()) {
			return;
		}
		ensureInstalledMapLoaded();
		String fileLow = meta.filename.toLowerCase(Locale.ROOT);
		INSTALLED_META_BY_FILE.put(fileLow, meta);
		if (!meta.projectId.isEmpty()) {
			SESSION_INSTALLED_IDS.add(meta.projectId);
			INSTALLED_PROJECT_FILES.put(meta.projectId, meta.filename);
		}
		if (!meta.slug.isEmpty()) {
			String slugLow = meta.slug.toLowerCase(Locale.ROOT);
			SESSION_INSTALLED_SLUGS.add(slugLow);
			SESSION_FILE_TO_SLUG.put(fileLow, slugLow);
		}
		if (saveNow) {
			saveInstalledMap();
		}
	}

	/** Look up persisted Modrinth metadata (projectId, versionId, URL, hashes, clientSide/serverSide) for an installed file. */
	@Nullable
	public static InstalledMeta findInstalledMeta(final String filename, final String modId) {
		ensureInstalledMapLoaded();
		if (filename != null && !filename.isEmpty()) {
			InstalledMeta exact = INSTALLED_META_BY_FILE.get(filename.toLowerCase(Locale.ROOT));
			if (exact != null) {
				return exact;
			}
		}
		String idFlat = normalizeToken(modId);
		if (!idFlat.isEmpty()) {
			for (InstalledMeta m : INSTALLED_META_BY_FILE.values()) {
				if (normalizeToken(m.slug).equals(idFlat) || normalizeToken(m.projectId).equals(idFlat)) {
					return m;
				}
			}
		}
		return null;
	}

	/** True when Modrinth metadata for this installed file explicitly marks {@code server_side == "unsupported"}. */
	public static boolean isModrinthServerUnsupported(final String filename, final String modId) {
		InstalledMeta meta = findInstalledMeta(filename, modId);
		return meta != null && meta.isServerUnsupported();
	}

	private static String normalizeToken(final String s) {
		return s == null ? "" : s.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
	}

	private static String stripExtension(final String filename) {
		if (filename == null || filename.isEmpty()) {
			return "";
		}
		String low = filename.toLowerCase(Locale.ROOT);
		if (low.endsWith(".mcmod.zip")) {
			return low.substring(0, low.length() - ".mcmod.zip".length());
		}
		int dot = low.lastIndexOf('.');
		return dot > 0 ? low.substring(0, dot) : low;
	}

	private static boolean fileStemMatchesSlug(final String filename, final String slugFlat) {
		if (filename == null || filename.isEmpty() || slugFlat.isEmpty()) {
			return false;
		}
		String stem = stripExtension(filename);
		String stemFlat = normalizeToken(stem);
		if (stemFlat.equals(slugFlat)) {
			return true;
		}
		// Match "<slug>-<version>" / "<slug>_<version>" / "<slug>+<version>" without false positives like "api" in "fabric-api"
		int n = stem.length();
		StringBuilder prefix = new StringBuilder(n);
		for (int i = 0; i < n; i++) {
			char c = stem.charAt(i);
			if (c == '-' || c == '_') {
				if (prefix.length() == slugFlat.length() && prefix.toString().equals(slugFlat)) {
					return true;
				}
				continue;
			}
			if (c == '+' || c == ' ') {
				break;
			}
			prefix.append(c);
		}
		return prefix.length() == slugFlat.length() && prefix.toString().equals(slugFlat);
	}

	private static String stripShaderSuffix(final String slugFlat) {
		if (slugFlat == null || slugFlat.isEmpty()) {
			return "";
		}
		if (slugFlat.endsWith("shaders") && slugFlat.length() > "shaders".length()) {
			return slugFlat.substring(0, slugFlat.length() - "shaders".length());
		}
		if (slugFlat.endsWith("shader") && slugFlat.length() > "shader".length()) {
			return slugFlat.substring(0, slugFlat.length() - "shader".length());
		}
		return slugFlat;
	}

	private static List<String> listResourcePackFiles() {
		return WebPacks.listResourcePacks();
	}

	private static boolean trackedFileExists(final String filename) {
		if (filename == null || filename.isEmpty()) {
			return false;
		}
		String targetLow = filename.toLowerCase(Locale.ROOT);
		String targetFlat = normalizeToken(filename);
		String rpSanitized = WebPacks.sanitizeFilename(filename);
		for (WebMods.InstalledMod mod : WebMods.listMods()) {
			if (mod.file.equalsIgnoreCase(filename) || normalizeToken(mod.file).equals(targetFlat)) {
				return true;
			}
		}
		for (WebMods.InstalledModpack pack : WebMods.listModpacks()) {
			if (pack.filename.equalsIgnoreCase(filename) || normalizeToken(pack.filename).equals(targetFlat)
					|| pack.id.equalsIgnoreCase(filename) || normalizeToken(pack.slug).equals(targetFlat)) {
				return true;
			}
		}
		for (String sp : ShaderPacks.list()) {
			if (sp.equalsIgnoreCase(filename) || normalizeToken(sp).equals(targetFlat)
					|| (!targetLow.endsWith(".zip") && sp.equalsIgnoreCase(filename + ".zip"))) {
				return true;
			}
		}
		for (String rp : listResourcePackFiles()) {
			if (rp.equalsIgnoreCase(filename) || rp.equalsIgnoreCase(rpSanitized)
					|| (!targetLow.endsWith(".zip") && rp.equalsIgnoreCase(filename + ".zip"))) {
				return true;
			}
		}
		return false;
	}

	/** Forget cached/persisted Modrinth install state when a mod/pack is removed from disk. */
	public static void forgetInstalled(final String modId, final String filename) {
		ensureInstalledMapLoaded();
		boolean mapChanged = forgetInstalledInternal(modId, filename);
		if (mapChanged) {
			saveInstalledMap();
		}
		installRevision++;
	}

	/** Batch-forget persisted Modrinth state for multiple removed mods with a single storage write. */
	public static void forgetInstalledBatch(final Collection<String> modIds, final Collection<String> filenames) {
		ensureInstalledMapLoaded();
		boolean mapChanged = false;
		if (filenames != null) {
			for (String fn : filenames) {
				if (forgetInstalledInternal("", fn)) {
					mapChanged = true;
				}
			}
		}
		if (modIds != null) {
			for (String id : modIds) {
				if (forgetInstalledInternal(id, "")) {
					mapChanged = true;
				}
			}
		}
		if (mapChanged) {
			saveInstalledMap();
		}
		installRevision++;
	}

	private static boolean forgetInstalledInternal(final String modId, final String filename) {
		String idLow = modId == null ? "" : modId.toLowerCase(Locale.ROOT);
		String idFlat = normalizeToken(modId);
		String fileLow = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
		String fileFlat = normalizeToken(filename);

		if (!idLow.isEmpty()) {
			SESSION_INSTALLED_IDS.remove(modId);
			SESSION_INSTALLED_SLUGS.remove(idLow);
		}
		boolean mapChanged = false;
		if (!fileLow.isEmpty()) {
			String mappedSlug = SESSION_FILE_TO_SLUG.remove(fileLow);
			if (mappedSlug != null) {
				SESSION_INSTALLED_SLUGS.remove(mappedSlug);
			}
			if (INSTALLED_META_BY_FILE.remove(fileLow) != null) {
				mapChanged = true;
			}
		}
		Iterator<Map.Entry<String, String>> it = INSTALLED_PROJECT_FILES.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<String, String> e = it.next();
			String pid = e.getKey();
			String fn = e.getValue();
			boolean matchFile = !fileLow.isEmpty() && fn.equalsIgnoreCase(filename);
			boolean matchId = !idLow.isEmpty() && (pid.equalsIgnoreCase(modId) || normalizeToken(pid).equals(idFlat));
			if (matchFile || matchId) {
				SESSION_INSTALLED_IDS.remove(pid);
				it.remove();
				mapChanged = true;
			}
		}
		if (!idFlat.isEmpty() || !fileFlat.isEmpty()) {
			Iterator<String> slugIt = SESSION_INSTALLED_SLUGS.iterator();
			while (slugIt.hasNext()) {
				String s = slugIt.next();
				String sf = normalizeToken(s);
				if ((!idFlat.isEmpty() && sf.equals(idFlat))
						|| (!fileFlat.isEmpty() && sf.length() >= 3 && fileStemMatchesSlug(filename, sf))) {
					slugIt.remove();
				}
			}
		}
		return mapChanged;
	}

	public static void fetchProjectNames(final List<String> ids, final Consumer<List<String>> onDone) {
		if (!jsAvailable() || ids == null || ids.isEmpty()) {
			onDone.accept(Collections.emptyList());
			return;
		}
		JsonArray arr = new JsonArray();
		for (String id : ids) {
			if (id != null && !id.isEmpty()) {
				arr.add(id);
			}
		}
		if (arr.isEmpty()) {
			onDone.accept(Collections.emptyList());
			return;
		}
		jsGetProjectNames(arr.toString(), (ok, payload) -> {
			if (!ok || payload == null || payload.isEmpty()) {
				onDone.accept(Collections.emptyList());
				return;
			}
			try {
				JsonArray outArr = JsonParser.parseString(payload).getAsJsonArray();
				List<String> names = new ArrayList<>(outArr.size());
				for (JsonElement el : outArr) {
					if (el != null && !el.isJsonNull()) {
						names.add(el.getAsString());
					}
				}
				onDone.accept(names);
			} catch (Throwable e) {
				onDone.accept(Collections.emptyList());
			}
		});
	}

	@Nullable
	public static String findInstalledShaderFile(final ProjectHit hit) {
		if (hit == null || !"shader".equals(hit.projectType)) {
			return null;
		}
		ensureInstalledMapLoaded();
		List<String> stored = ShaderPacks.list();
		if (stored.isEmpty()) {
			return null;
		}
		if (hit.id != null && !hit.id.isEmpty()) {
			String mapped = INSTALLED_PROJECT_FILES.get(hit.id);
			if (mapped != null && !mapped.isEmpty()) {
				String mappedFlat = normalizeToken(mapped);
				for (String s : stored) {
					if (s.equalsIgnoreCase(mapped) || normalizeToken(s).equals(mappedFlat)
							|| (!mapped.toLowerCase(Locale.ROOT).endsWith(".zip") && s.equalsIgnoreCase(mapped + ".zip"))) {
						return s;
					}
				}
			}
		}
		String slugLow = hit.slug == null ? "" : hit.slug.toLowerCase(Locale.ROOT);
		String slugFlat = normalizeToken(slugLow);
		String slugBase = stripShaderSuffix(slugFlat);
		for (String s : stored) {
			String sl = normalizeToken(s);
			if ((!slugFlat.isEmpty() && sl.contains(slugFlat))
					|| (slugBase.length() >= 3 && sl.contains(slugBase))) {
				return s;
			}
		}
		return null;
	}

	@Nullable
	public static String findInstalledResourcePackFile(final ProjectHit hit) {
		if (hit == null || !"resourcepack".equals(hit.projectType)) {
			return null;
		}
		ensureInstalledMapLoaded();
		String mapped = INSTALLED_PROJECT_FILES.get(hit.id);
		for (String file : listResourcePackFiles()) {
			if (mapped != null && file.equalsIgnoreCase(mapped)) return file;
			InstalledMeta meta = INSTALLED_META_BY_FILE.get(file.toLowerCase(Locale.ROOT));
			if (meta != null && "resourcepack".equals(meta.projectType)
					&& (!hit.id.isEmpty() ? hit.id.equals(meta.projectId) : hit.slug.equalsIgnoreCase(meta.slug))) return file;
		}
		return null;
	}

	public static boolean isInstalled(final ProjectHit hit) {
		if (hit == null) {
			return false;
		}
		if ("resourcepack".equals(hit.projectType)) return findInstalledResourcePackFile(hit) != null;
		ensureInstalledMapLoaded();
		if (hit.id != null && !hit.id.isEmpty()) {
			String mappedFile = INSTALLED_PROJECT_FILES.get(hit.id);
			if (mappedFile != null) {
				if (trackedFileExists(mappedFile)) {
					return true;
				}
				INSTALLED_PROJECT_FILES.remove(hit.id);
				SESSION_INSTALLED_IDS.remove(hit.id);
				if (hit.slug != null && !hit.slug.isEmpty()) {
					SESSION_INSTALLED_SLUGS.remove(hit.slug.toLowerCase(Locale.ROOT));
				}
				String mappedLow = mappedFile.toLowerCase(Locale.ROOT);
				String mappedSlug = SESSION_FILE_TO_SLUG.remove(mappedLow);
				if (mappedSlug != null) {
					SESSION_INSTALLED_SLUGS.remove(mappedSlug);
				}
				INSTALLED_META_BY_FILE.remove(mappedLow);
				saveInstalledMap();
			}
		}
		if (SESSION_INSTALLED_IDS.contains(hit.id) || SESSION_INSTALLED_SLUGS.contains(hit.slug.toLowerCase(Locale.ROOT))) {
			return true;
		}
		String slugLow = hit.slug.toLowerCase(Locale.ROOT);
		String slugFlat = normalizeToken(slugLow);
		if ("modpack".equals(hit.projectType)) {
			for (WebMods.InstalledModpack pack : WebMods.listModpacks()) {
				if ((!hit.id.isEmpty() && hit.id.equalsIgnoreCase(pack.id))
						|| (!slugLow.isEmpty() && slugLow.equalsIgnoreCase(pack.slug))
						|| (!slugFlat.isEmpty() && normalizeToken(pack.name).equals(slugFlat))) {
					return true;
				}
			}
			return false;
		}
		if ("shader".equals(hit.projectType)) {
			String slugBase = stripShaderSuffix(slugFlat);
			for (String s : ShaderPacks.list()) {
				String sl = normalizeToken(s);
				if ((!slugFlat.isEmpty() && sl.contains(slugFlat))
						|| (slugBase.length() >= 3 && sl.contains(slugBase))) {
					return true;
				}
			}
			return false;
		}
		for (WebMods.InstalledMod mod : WebMods.listMods()) {
			String idLow = mod.info.id.toLowerCase(Locale.ROOT);
			if (idLow.equals(slugLow) || normalizeToken(idLow).equals(slugFlat)
					|| fileStemMatchesSlug(mod.file, slugFlat)) {
				return true;
			}
		}
		return false;
	}

	public static int nextSearchGeneration() {
		return ++searchGeneration;
	}

	public static void search(
			final int gen,
			final String query,
			final String projectType,
			final String mcVersion,
			final String sort,
			final int offset,
			final int limit,
			final Consumer<SearchResult> onSuccess,
			final Consumer<String> onError) {
		search(gen, query, projectType, mcVersion, "", sort, offset, limit, false, onSuccess, onError);
	}

	public static void search(
			final int gen,
			final String query,
			final String projectType,
			final String mcVersion,
			final String loader,
			final String sort,
			final int offset,
			final int limit,
			final boolean forceRefresh,
			final Consumer<SearchResult> onSuccess,
			final Consumer<String> onError) {
		search(gen, query, projectType, mcVersion, loader, "", sort, offset, limit, forceRefresh, onSuccess, onError);
	}

	public static void search(
			final int gen,
			final String query,
			final String projectType,
			final String mcVersion,
			final String loader,
			final String category,
			final String sort,
			final int offset,
			final int limit,
			final boolean forceRefresh,
			final Consumer<SearchResult> onSuccess,
			final Consumer<String> onError) {
		if (!jsAvailable()) {
			onError.accept("Modrinth client script not loaded");
			return;
		}
		jsSearchEx(
			query == null ? "" : query,
			projectType == null ? "mod" : projectType,
			mcVersion == null ? "any" : mcVersion,
			loader == null ? "" : loader,
			category == null ? "" : category,
			sort == null ? "relevance" : sort,
			offset,
			limit,
			forceRefresh,
			(ok, payload) -> {
				if (gen != searchGeneration) {
					return;
				}
				if (!ok) {
					onError.accept(friendlyError(payload));
					return;
				}
				try {
					onSuccess.accept(parseSearchResult(payload));
				} catch (Throwable e) {
					onError.accept("Failed to parse Modrinth results: " + e.getMessage());
				}
			});
	}

	public static void fetchProject(
			final String idOrSlug,
			final Consumer<ProjectDetail> onSuccess,
			final Consumer<String> onError) {
		if (!jsAvailable()) {
			onError.accept("Modrinth client script not loaded");
			return;
		}
		jsGetProject(idOrSlug, (ok, payload) -> {
			if (!ok) {
				onError.accept(friendlyError(payload));
				return;
			}
			try {
				onSuccess.accept(parseProjectDetail(payload));
			} catch (Throwable e) {
				onError.accept("Failed to parse project details: " + e.getMessage());
			}
		});
	}

	public static void fetchVersions(
			final String idOrSlug,
			final String loader,
			final Consumer<List<ProjectVersion>> onSuccess,
			final Consumer<String> onError) {
		if (!jsAvailable()) {
			onError.accept("Modrinth client script not loaded");
			return;
		}
		jsGetVersions(idOrSlug, loader == null ? "" : loader, (ok, payload) -> {
			if (!ok) {
				onError.accept(friendlyError(payload));
				return;
			}
			try {
				onSuccess.accept(parseVersions(payload));
			} catch (Throwable e) {
				onError.accept("Failed to parse versions: " + e.getMessage());
			}
		});
	}

	@Nullable
	public static Identifier getOrRequestThumbnail(final String iconUrl, final @Nullable Runnable onLoaded) {
		if (iconUrl == null || iconUrl.isEmpty() || !jsAvailable()) {
			return null;
		}
		Identifier existing = THUMB_TEXTURES.get(iconUrl);
		if (existing != null) {
			return existing;
		}
		if (THUMB_FAILED.contains(iconUrl) || !THUMB_INFLIGHT.add(iconUrl)) {
			return null;
		}
		final int reqGen = thumbGeneration;
		jsFetchThumb(iconUrl, THUMB_SIZE, (ok, rgba) -> {
			THUMB_INFLIGHT.remove(iconUrl);
			if (!ok || rgba == null || rgba.getLength() < THUMB_SIZE * THUMB_SIZE * 4) {
				// Do not poison THUMB_FAILED if the thumbnail was simply cancelled by a tab switch
				if (reqGen == thumbGeneration) {
					THUMB_FAILED.add(iconUrl);
				}
				return;
			}
			try {
				byte[] pixels = rgba.copyToJavaArray();
				NativeImage image = new NativeImage(THUMB_SIZE, THUMB_SIZE, false);
				int idx = 0;
				for (int y = 0; y < THUMB_SIZE; y++) {
					for (int x = 0; x < THUMB_SIZE; x++) {
						int r = pixels[idx++] & 0xFF;
						int g = pixels[idx++] & 0xFF;
						int b = pixels[idx++] & 0xFF;
						int a = pixels[idx++] & 0xFF;
						int abgr = (a << 24) | (b << 16) | (g << 8) | r;
						image.setPixelABGR(x, y, abgr);
					}
				}
				String hex = Integer.toHexString(iconUrl.hashCode()) + "_" + Integer.toHexString(iconUrl.length());
				Identifier tex = Identifier.fromNamespaceAndPath("minecraft_web", "modrinth/thumb/" + hex);
				Minecraft mc = Minecraft.getInstance();
				if (mc != null && mc.getTextureManager() != null) {
					TextureResources resources;
					try (NativeImage img = image) {
						resources = TextureResources.from2dImage(() -> "modrinth_thumb_" + hex, img);
					}
					TextureResources prev = THUMB_RESOURCES.put(tex, resources);
					mc.getTextureManager().registerProvider(tex, new ExternalTextureProvider(resources));
					if (prev != null && prev != resources) {
						try {
							prev.close();
						} catch (Throwable ignored) {
						}
					}
					THUMB_TEXTURES.put(iconUrl, tex);
					if (onLoaded != null) {
						onLoaded.run();
					}
				} else {
					image.close();
				}
			} catch (Throwable e) {
				THUMB_FAILED.add(iconUrl);
			}
		});
		return null;
	}

	public interface InstallProgressListener {
		void onProgress(String label, int stepIndex, int totalSteps, int loadedBytes, int totalBytes);
	}

	private static final class PlanItem {
		final String projectId;
		final String slug;
		final String title;
		final String projectType;
		final String clientSide;
		final String serverSide;
		final String versionId;
		final String versionNumber;
		final String filename;
		final String fileUrl;
		final long fileSize;
		final String sha1;
		final String sha512;
		final boolean isDependency;

		PlanItem(final String projectId, final String slug, final String title, final String projectType,
				final String clientSide, final String serverSide, final String versionId,
				final String versionNumber, final String filename, final String fileUrl,
				final long fileSize, final String sha1, final String sha512, final boolean isDependency) {
			this.projectId = projectId;
			this.slug = slug;
			this.title = title;
			this.projectType = projectType;
			this.clientSide = clientSide == null ? "" : clientSide;
			this.serverSide = serverSide == null ? "" : serverSide;
			this.versionId = versionId == null ? "" : versionId;
			this.versionNumber = versionNumber;
			this.filename = filename;
			this.fileUrl = fileUrl;
			this.fileSize = fileSize;
			this.sha1 = sha1;
			this.sha512 = sha512;
			this.isDependency = isDependency;
		}
	}

	private static JsonObject installedFile(String file, String type, boolean enabled, boolean running) {
		JsonObject obj = new JsonObject();
		obj.addProperty("projectType", type);
		obj.addProperty("filename", file);
		obj.addProperty("enabled", enabled);
		obj.addProperty("running", running);
		InstalledMeta meta = INSTALLED_META_BY_FILE.get(file.toLowerCase(Locale.ROOT));
		if (meta != null && type.equals(meta.projectType)) {
			obj.addProperty("projectId", meta.projectId);
			obj.addProperty("slug", meta.slug);
		} else {
			for (var entry : INSTALLED_PROJECT_FILES.entrySet()) {
				if (file.equals(entry.getValue())) obj.addProperty("projectId", entry.getKey());
			}
		}
		return obj;
	}

	private static boolean running(WebMods.InstalledMod mod) {
		return mod.enabled && !mod.jvmImpossible && mod.runtimeError.isEmpty()
			&& !"error".equals(mod.jvmRuntimeStatus) && !"inactive".equals(mod.jvmRuntimeStatus)
			&& !"restart".equals(mod.jvmRuntimeStatus) && !"elsewhere".equals(mod.jvmRuntimeStatus)
			&& WebMods.engineRowState(mod, true) == WebMods.ENGINE_ROW_NONE
			&& (mod.jsRunning || mod.jvmTranslated || WebMods.isModInBootedProfile(mod.file, mod.info.id)
				|| (!mod.canRunViaTranslator() && !mod.canRunInBrowser() && mod.canExtractPack()));
	}

	private static JsonArray strings(Collection<String> values) {
		JsonArray array = new JsonArray();
		for (String value : values) array.add(value);
		return array;
	}

	private static void addModIds(JsonObject entry, ModJarInspector.ModInfo info) {
		entry.addProperty("modId", info.id);
		entry.add("provides", strings(info.provides));
		entry.add("embeddedIds", strings(info.embeddedIds));
	}

	private static String buildInstalledTokensJson() {
		ensureInstalledMapLoaded();
		JsonArray arr = new JsonArray();
		for (WebMods.InstalledMod mod : WebMods.listMods()) {
			if (mod.jvmImpossible) continue;
			JsonObject entry = installedFile(mod.file, "mod", mod.enabled, running(mod));
			addModIds(entry, mod.info);
			arr.add(entry);
		}
		for (String sp : ShaderPacks.list()) {
			arr.add(installedFile(sp, "shader", true, true));
			String stem = sp.toLowerCase(Locale.ROOT).endsWith(".zip") ? sp.substring(0, sp.length() - 4) : sp;
			String flat = normalizeToken(stem);
			String stripped = stripShaderSuffix(flat);
			if (stripped.length() >= 3 && !stripped.equals(flat)) arr.add(stripped);
		}
		for (String rp : listResourcePackFiles()) {
			boolean selected = WebPacks.isResourcePackSelected(rp);
			arr.add(installedFile(rp, "resourcepack", selected, selected));
		}
		return arr.toString();
	}

	private static final String[] FEATURE_IDS = {"entity_texture_features", "entity_model_features"};
	private static final String[] FEATURE_SLUGS = {"entitytexturefeatures", "entity-model-features"};
	private static final String[] FEATURE_NAMES = {"Entity Texture Features (ETF)", "Entity Model Features (EMF)"};

	private static WebMods.@Nullable InstalledMod feature(int i) {
		for (var mod : WebMods.listMods()) {
			if (FEATURE_IDS[i].equals(mod.info.id)) return mod;
		}
		return null;
	}

	public static void enableEntityFeatures() {
		for (int i = 0; i < FEATURE_IDS.length; i++) {
			var mod = feature(i);
			if (mod != null && !mod.enabled && !mod.jvmImpossible) WebMods.setEnabled(mod.file, true);
		}
	}

	public static boolean entityFeaturesRunning() {
		for (int i = 0; i < FEATURE_IDS.length; i++) {
			var mod = feature(i);
			if (mod == null || !running(mod)) return false;
		}
		return true;
	}

	public static boolean entityFeaturesNeedReload() {
		for (int i = 0; i < FEATURE_IDS.length; i++) {
			var mod = feature(i);
			if (mod != null && mod.enabled && !mod.jvmImpossible && !running(mod)
					&& (WebMods.engineRowState(mod, true) == WebMods.ENGINE_ROW_STARTS
						|| "restart".equals(mod.jvmRuntimeStatus) || WebMods.profileNeedsReload())) return true;
		}
		return false;
	}

	public static String entityFeatureNotice() {
		String names = "Entity Model Features (EMF) and Entity Texture Features (ETF)";
		for (int i = 0; i < FEATURE_IDS.length; i++) {
			var mod = feature(i);
			if (mod == null || !mod.enabled) return "Install and enable " + names + " in Mods.";
		}
		return entityFeaturesNeedReload() ? "Reload in Mods to start " + names + "."
			: "Check Mods for errors. Fresh Animations requires " + names + ".";
	}

	// The pack is already durable. Resolve each missing mod in the current install slot
	// so a failed download cannot discard the pack or prevent trying the other mod.
	private static void ensureEntityFeatures(int i, InstallProgressListener progress, List<String> problems, Runnable done) {
		if (i == FEATURE_IDS.length) {
			enableEntityFeatures();
			done.run();
			return;
		}
		Runnable next = () -> ensureEntityFeatures(i + 1, progress, problems, done);
		var installed = feature(i);
		if (installed != null) {
			if (!installed.enabled) problems.add("Could not enable " + FEATURE_NAMES[i]);
			next.run();
			return;
		}
		try {
			resolveAndInstallInternal("", FEATURE_SLUGS[i], FEATURE_NAMES[i], "mod", "", "required", "",
				progress, (ok, message) -> {
					if (!ok || feature(i) == null) problems.add(FEATURE_NAMES[i] + ": " + message);
					next.run();
				});
		} catch (RuntimeException failure) {
			problems.add(FEATURE_NAMES[i] + ": " + failure.getMessage());
			next.run();
		}
	}

	/** Return tracked Modrinth {@code server_side} value for an installed filename, or empty string if unknown. */
	public static String getTrackedServerSide(final String filename) {
		InstalledMeta meta = findInstalledMeta(filename, "");
		return meta == null ? "" : meta.serverSide;
	}

	public static void quickInstall(
			final ProjectHit project,
			final InstallProgressListener onProgress,
			final BiConsumer<Boolean, String> onDone) {
		BiConsumer<Boolean, String> guarded = acquireInstallSlot(onDone, project.title == null || project.title.isEmpty() ? project.slug : project.title, "", project.projectType);
		if (guarded == null) {
			return;
		}
		try {
			if ("modpack".equals(project.projectType)) {
				quickInstallModpackInternal(project, onProgress, guarded);
				return;
			}
			resolveAndInstallInternal(project.id, project.slug, project.title, project.projectType, "",
				project.clientSide, project.serverSide, onProgress, guarded);
		} catch (Throwable e) {
			guarded.accept(false, "Install error: " + e.getMessage());
		}
	}

	public static void downloadAndInstall(
			final String projectId,
			final String projectSlug,
			final String projectTitle,
			final String projectType,
			final ProjectVersion version,
			final InstallProgressListener onProgress,
			final BiConsumer<Boolean, String> onDone) {
		downloadAndInstall(projectId, projectSlug, projectTitle, projectType, "", "", version, onProgress, onDone);
	}

	public static void downloadAndInstall(
			final String projectId,
			final String projectSlug,
			final String projectTitle,
			final String projectType,
			final String clientSide,
			final String serverSide,
			final ProjectVersion version,
			final InstallProgressListener onProgress,
			final BiConsumer<Boolean, String> onDone) {
		BiConsumer<Boolean, String> guarded = acquireInstallSlot(onDone, projectTitle, version.versionNumber, projectType);
		if (guarded == null) {
			return;
		}
		try {
			if ("modpack".equals(projectType)) {
				installModpackFromUrlInternal(projectId, projectSlug, projectTitle, version.id,
					version.fileUrl, version.filename, version.sha1, version.sha512, onProgress, guarded);
				return;
			}
			resolveAndInstallInternal(projectId, projectSlug, projectTitle, projectType, version.id,
				clientSide, serverSide, onProgress, guarded);
		} catch (Throwable e) {
			guarded.accept(false, "Install error: " + e.getMessage());
		}
	}

	private static void quickInstallModpackInternal(
			final ProjectHit project,
			final InstallProgressListener onProgress,
			final BiConsumer<Boolean, String> onDone) {
		String title = (project.title == null || project.title.isEmpty()) ? project.slug : project.title;
		if (onProgress != null) {
			onProgress.onProgress("Finding compatible version for " + title + "...", 0, 1, 0, 0);
		}
		fetchVersions(project.id, "compatible", list -> {
			if (list.isEmpty()) {
				fetchVersions(project.id, "", allList -> {
					ProjectVersion best = pickBestModpackVersion(allList);
					if (best == null) {
						onDone.accept(false, "No downloadable .mrpack found for " + title);
						return;
					}
					installModpackFromUrlInternal(project.id, project.slug, title, best.id,
						best.fileUrl, best.filename, best.sha1, best.sha512, onProgress, onDone);
				}, err -> onDone.accept(false, err));
				return;
			}
			ProjectVersion best = pickBestModpackVersion(list);
			if (best == null) {
				onDone.accept(false, "No downloadable .mrpack found for " + title);
				return;
			}
			installModpackFromUrlInternal(project.id, project.slug, title, best.id,
				best.fileUrl, best.filename, best.sha1, best.sha512, onProgress, onDone);
		}, err -> onDone.accept(false, err));
	}

	@Nullable
	private static ProjectVersion pickBestModpackVersion(final List<ProjectVersion> list) {
		if (list == null || list.isEmpty()) {
			return null;
		}
		ProjectVersion best = null;
		int bestScore = Integer.MAX_VALUE;
		for (int i = 0; i < list.size(); i++) {
			ProjectVersion v = list.get(i);
			if (v == null || v.fileUrl.isEmpty()) {
				continue;
			}
			int chScore = "release".equalsIgnoreCase(v.versionType) ? 0
				: ("beta".equalsIgnoreCase(v.versionType) ? 100 : 200);
			// Compare separately so a long release history cannot outweigh MC compatibility.
			int score = chScore + i;
			if (best == null || v.compatibility.compareTo(best.compatibility) < 0
					|| (v.compatibility == best.compatibility && score < bestScore)) {
				bestScore = score;
				best = v;
			}
		}
		return best;
	}

	/** Inspect a Modrinth {@code .mrpack} version (via fast HTTP Range peek) to preview its mod count & contents. */
	public static void inspectModpack(
			final String fileUrl,
			final String sha1,
			final String sha512,
			final String filename,
			final Consumer<ModpackSummary> onSuccess,
			final Consumer<String> onError) {
		inspectModpack(fileUrl, sha1, sha512, filename, 0L, onSuccess, onError);
	}

	/** Inspect a Modrinth {@code .mrpack} version using a known {@code fileSize} hint for single-step HTTP Range peek. */
	public static void inspectModpack(
			final String fileUrl,
			final String sha1,
			final String sha512,
			final String filename,
			final long fileSize,
			final Consumer<ModpackSummary> onSuccess,
			final Consumer<String> onError) {
		if (!jsAvailable()) {
			onError.accept("Modrinth client script not loaded");
			return;
		}
		jsInspectModpack(fileUrl == null ? "" : fileUrl, sha1 == null ? "" : sha1,
			sha512 == null ? "" : sha512, filename == null ? "modpack.mrpack" : filename,
			(double) Math.max(0L, fileSize),
			(ok, payload) -> {
				if (!ok) {
					onError.accept(friendlyError(payload));
					return;
				}
				try {
					onSuccess.accept(parseModpackSummary(payload));
				} catch (Throwable e) {
					onError.accept("Failed to parse modpack manifest: " + e.getMessage());
				}
			});
	}

	/** Download, hash-verify, extract overrides, and install a Modrinth {@code .mrpack} in ONE atomic batch. */
	public static void installModpackFromUrl(
			final String projectId,
			final String slug,
			final String title,
			final String versionId,
			final String fileUrl,
			final String filename,
			final String sha1,
			final String sha512,
			final InstallProgressListener onProgress,
			final BiConsumer<Boolean, String> onDone) {
		BiConsumer<Boolean, String> guarded = acquireInstallSlot(onDone, title, "", "modpack");
		if (guarded == null) {
			return;
		}
		try {
			installModpackFromUrlInternal(projectId, slug, title, versionId, fileUrl, filename, sha1, sha512, onProgress, guarded);
		} catch (Throwable e) {
			guarded.accept(false, "Modpack install error: " + e.getMessage());
		}
	}

	private static void installModpackFromUrlInternal(
			final String projectId,
			final String slug,
			final String title,
			final String versionId,
			final String fileUrl,
			final String filename,
			final String sha1,
			final String sha512,
			final InstallProgressListener onProgress,
			final BiConsumer<Boolean, String> onDone) {
		if (!jsAvailable()) {
			onDone.accept(false, "Modrinth client script not loaded");
			return;
		}
		final String packTitle = (title == null || title.isEmpty())
			? (slug != null && !slug.isEmpty() ? slug : (filename == null ? "Modpack" : filename))
			: title;
		if (onProgress != null) {
			onProgress.onProgress("Downloading " + packTitle + " (.mrpack)...", 0, 1, 0, 0);
		}
		jsDownloadAndPrepareModpack(
			fileUrl == null ? "" : fileUrl,
			filename == null ? (packTitle + ".mrpack") : filename,
			packTitle,
			sha1 == null ? "" : sha1,
			sha512 == null ? "" : sha512,
			(msg, done, total, loaded, totalBytes) -> {
				if (onProgress != null) {
					int stepShown = total > 0 ? Math.min(total, Math.max(1, done)) : 0;
					onProgress.onProgress(msg == null ? ("Installing " + packTitle + "...") : msg,
						stepShown, Math.max(1, total), loaded, totalBytes);
				}
			},
			batchId -> commitPreparedModpackBatch(batchId, projectId, slug, packTitle, versionId, filename, onDone));
	}

	/** Install a local dropped or picked {@code .mrpack} archive in ONE atomic batch. */
	public static void installLocalMrpack(
			final String filename,
			final byte[] bytes,
			final InstallProgressListener onProgress,
			final BiConsumer<Boolean, String> onDone) {
		BiConsumer<Boolean, String> guarded = acquireInstallSlot(onDone, filename, "", "modpack");
		if (guarded == null) {
			return;
		}
		try {
			if (!jsAvailable()) {
				guarded.accept(false, "Modrinth client script not loaded");
				return;
			}
			if (bytes == null || bytes.length < 22) {
				guarded.accept(false, "Invalid or empty .mrpack file");
				return;
			}
			final String packName = filename == null ? "modpack.mrpack" : filename;
			if (onProgress != null) {
				onProgress.onProgress("Parsing " + packName + "...", 0, 1, 0, bytes.length);
			}
			jsPrepareLocalModpack(
				packName,
				Int8Array.copyFromJavaArray(bytes),
				(msg, done, total, loaded, totalBytes) -> {
					if (onProgress != null) {
						int stepShown = total > 0 ? Math.min(total, Math.max(1, done)) : 0;
						onProgress.onProgress(msg == null ? ("Installing " + packName + "...") : msg,
							stepShown, Math.max(1, total), loaded, totalBytes);
					}
				},
				batchId -> commitPreparedModpackBatch(batchId, "", "", packName, "", packName, guarded));
		} catch (Throwable e) {
			guarded.accept(false, "Modpack install error: " + e.getMessage());
		}
	}

	private static void commitPreparedModpackBatch(
			final int batchId,
			final String projectId,
			final String slug,
			final String fallbackTitle,
			final String versionId,
			final String mrpackFilename,
			final BiConsumer<Boolean, String> onDone) {
		try {
			boolean ok = jsMrpackBatchOk(batchId);
			if (!ok) {
				String err = jsMrpackBatchError(batchId);
				onDone.accept(false, friendlyError(err.isEmpty() ? "Modpack install failed" : err));
				return;
			}
			String metaJson = jsMrpackBatchManifestJson(batchId);
			ModpackSummary summary = metaJson.isEmpty() ? null : parseModpackSummary(metaJson);
			String packName = (summary != null && !summary.name.isEmpty()) ? summary.name : fallbackTitle;
			String packVer = (summary != null && !summary.versionId.isEmpty()) ? summary.versionId : versionId;
			String mcVer = summary != null ? summary.mcVersion : "";
			String loader = summary != null ? summary.loader : "fabric";
			String packSlug = (slug != null && !slug.isEmpty()) ? slug : normalizeToken(packName);
			String packId = (projectId != null && !projectId.isEmpty()) ? projectId : packSlug;
			String storedMrName = (mrpackFilename != null && !mrpackFilename.isEmpty()) ? mrpackFilename : (packSlug + ".mrpack");

			int count = jsMrpackEntryCount(batchId);
			int modsInstalled = 0;
			int rpsInstalled = 0;
			int shadersInstalled = 0;
			boolean shaderOptionsWritten = false;
			int dpsInstalled = 0;
			int configsApplied = 0;
			int entryErrors = 0;
			List<String> packModFiles = new ArrayList<>();
			List<String> packRpFiles = new ArrayList<>();
			List<String> packDpFiles = new ArrayList<>();
			WebMods.InstalledModpack previousPack = WebMods.findInstalledModpack(packId);
			if (previousPack == null && !packSlug.isEmpty()) {
				previousPack = WebMods.findInstalledModpack(packSlug);
			}
			Set<String> preExistingMods = new HashSet<>();
			for (WebMods.InstalledMod existing : WebMods.listMods()) {
				preExistingMods.add(existing.file);
			}
			Set<String> preExistingRps = new HashSet<>(listResourcePackFiles());
			Set<String> preExistingDps = new HashSet<>();
			String[] existingDpNames = new File(WebMods.DATAPACKS_DIR).list();
			if (existingDpNames != null) {
				for (String dp : existingDpNames) {
					if (dp != null && !dp.isEmpty()) preExistingDps.add(dp);
				}
			}
			List<String> newlyAddedMods = new ArrayList<>();
			List<String> newlyAddedRps = new ArrayList<>();
			List<String> newlyAddedDps = new ArrayList<>();
			int obsoleteCleaned = 0;
			boolean committedOk = false;

			WebMods.beginBatch();
			try {
				ensureInstalledMapLoaded();
				for (int i = 0; i < count; i++) {
					String relPath = jsMrpackEntryPath(batchId, i);
					String dir = jsMrpackEntryDir(batchId, i);
					String entryFile = jsMrpackEntryFilename(batchId, i);
					String fileUrl = jsMrpackEntryFileUrl(batchId, i);
					String sha1 = jsMrpackEntrySha1(batchId, i);
					String sha512 = jsMrpackEntrySha512(batchId, i);
					String envClient = jsMrpackEntryEnvClient(batchId, i);
					String envServer = jsMrpackEntryEnvServer(batchId, i);
					Int8Array data = jsMrpackEntryBytes(batchId, i);
					if (data == null || data.getLength() == 0 || relPath.isEmpty()) {
						jsReleaseMrpackEntryBytes(batchId, i);
						continue;
					}
					byte[] raw = data.copyToJavaArray();
					jsReleaseMrpackEntryBytes(batchId, i);
					if ("mods".equals(dir)) {
						String err = WebMods.accept(entryFile, raw);
						if (err == null || err.isEmpty()) {
							String sanitized = ModJarInspector.sanitizeFilename(entryFile);
							packModFiles.add(sanitized);
							if (!preExistingMods.contains(sanitized)) {
								newlyAddedMods.add(sanitized);
							}
							recordInstalledMeta(new InstalledMeta(
								"", "", "", sanitized, fileUrl, sha1, sha512, "mod", envClient, envServer), false);
							modsInstalled++;
						} else {
							entryErrors++;
						}
					} else if ("resourcepacks".equals(dir) && entryFile.toLowerCase(Locale.ROOT).endsWith(".zip")) {
						String rpName = sanitizeFlatZipName(entryFile);
						if (!rpName.isEmpty()) {
							try {
								WebSaves.mkdirs(RESOURCEPACKS_DIR);
								WebSaves.writeFile(RESOURCEPACKS_DIR + "/" + rpName, raw);
								WebMods.queueBatchResourcePack("file/" + rpName);
								packRpFiles.add(rpName);
								if (!preExistingRps.contains(rpName)) {
									newlyAddedRps.add(rpName);
								}
								rpsInstalled++;
							} catch (Throwable ignored) {
								entryErrors++;
							}
						}
					} else if ("shaderpacks".equals(dir) && entryFile.toLowerCase(Locale.ROOT).endsWith(".zip")) {
						String err = ShaderPacks.accept(entryFile, raw);
						if (err == null || err.isEmpty()) {
							shadersInstalled++;
						} else {
							entryErrors++;
						}
					} else if ("shaderpacks".equals(dir) && entryFile.toLowerCase(Locale.ROOT).endsWith(".txt")) {
						String safeTxt = sanitizeFlatZipName(entryFile);
						if (!safeTxt.isEmpty()) {
							try {
								WebSaves.mkdirs("/config/shaderpacks");
								WebSaves.writeFile("/config/shaderpacks/" + safeTxt, raw);
								shaderOptionsWritten = true;
								configsApplied++;
							} catch (Throwable ignored) {
							}
						}
					} else if ("datapacks".equals(dir) && entryFile.toLowerCase(Locale.ROOT).endsWith(".zip")) {
						String dpName = sanitizeFlatZipName(entryFile);
						if (!dpName.isEmpty()) {
							try {
								WebSaves.mkdirs(WebMods.DATAPACKS_DIR);
								WebSaves.writeFile(WebMods.DATAPACKS_DIR + "/" + dpName, raw);
								packDpFiles.add(dpName);
								if (!preExistingDps.contains(dpName)) {
									newlyAddedDps.add(dpName);
								}
								dpsInstalled++;
							} catch (Throwable ignored) {
								entryErrors++;
							}
						}
					} else if ("config".equals(dir)) {
						if (writeSafeConfigOverride(relPath, raw)) {
							configsApplied++;
						}
					}
				}
				// Upgrade / reinstall cleanup: remove exclusive obsolete JARs & RPs/DPs from the previous pack version
				if (previousPack != null) {
					List<String> obsoleteMods = WebMods.getExclusiveObsoleteModpackFiles(previousPack, packModFiles);
					if (!obsoleteMods.isEmpty()) {
						obsoleteCleaned = WebMods.removeBatch(obsoleteMods);
					}
					WebMods.cleanupObsoleteModpackPacks(previousPack, packRpFiles, packDpFiles);
				}
				WebMods.recordInstalledModpack(
					packId, packSlug, packName, packVer, storedMrName, mcVer, loader,
					packModFiles, packRpFiles, packDpFiles);
				recordInstalledMeta(new InstalledMeta(
					packId, packSlug, packVer, storedMrName, "", "", "", "modpack", "required", "optional"), true);
				installRevision++;
				committedOk = true;
			} finally {
				if (!committedOk) {
					// Roll back newly staged mods and packs if an unexpected exception aborted commit mid-batch
					if (!newlyAddedMods.isEmpty()) {
						try {
							WebMods.removeBatch(newlyAddedMods);
						} catch (Throwable ignored) {
						}
					}
					for (String addedRp : newlyAddedRps) {
						try { new File(RESOURCEPACKS_DIR + "/" + addedRp).delete(); } catch (Throwable ignored) {}
					}
					for (String addedDp : newlyAddedDps) {
						try { new File(WebMods.DATAPACKS_DIR + "/" + addedDp).delete(); } catch (Throwable ignored) {}
					}
				}
				WebMods.endBatch();
			}

			int failedDownloads = jsMrpackBatchFailedCount(batchId);
			StringBuilder msg = new StringBuilder();
			msg.append(previousPack != null ? "Updated modpack " : "Installed modpack ").append(packName);
			List<String> parts = new ArrayList<>();
			if (modsInstalled > 0) parts.add(modsInstalled + (modsInstalled == 1 ? " mod" : " mods"));
			if (obsoleteCleaned > 0) parts.add("replaced " + obsoleteCleaned + " old");
			if (rpsInstalled > 0) parts.add(rpsInstalled + (rpsInstalled == 1 ? " resourcepack" : " resourcepacks"));
			if (shadersInstalled > 0) parts.add(shadersInstalled + (shadersInstalled == 1 ? " shader" : " shaders"));
			if (dpsInstalled > 0) parts.add(dpsInstalled + (dpsInstalled == 1 ? " datapack" : " datapacks"));
			if (configsApplied > 0) parts.add(configsApplied + " config(s)");
			if (!parts.isEmpty()) {
				msg.append(" (").append(String.join(", ", parts)).append(')');
			}
			if (failedDownloads > 0 || entryErrors > 0) {
				msg.append(" [").append(failedDownloads + entryErrors).append(" skipped/failed]");
			}
			if (shadersInstalled > 0 || shaderOptionsWritten) {
				WebSaves.flushFinal(true, saved -> onDone.accept(saved,
					saved ? msg.toString() : "Could not save modpack shaders. " + WebSaves.saveFailureReason()));
			} else {
				onDone.accept(true, msg.toString());
			}
		} catch (Throwable e) {
			onDone.accept(false, "Modpack install error: " + e.getMessage());
		} finally {
			jsClearMrpackBatch(batchId);
		}
	}

	private static String sanitizeFlatZipName(final String raw) {
		if (raw == null || raw.isEmpty()) {
			return "";
		}
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < raw.length() && sb.length() < 96; i++) {
			char c = raw.charAt(i);
			if (c == '/' || c == '\\' || c == ':' || c == '?' || c == '*' || c == '"'
					|| c == '<' || c == '>' || c == '|' || c < ' ') {
				sb.append('_');
			} else {
				sb.append(c);
			}
		}
		String out = sb.toString().replace("..", "_");
		while (out.startsWith(".")) {
			out = out.substring(1);
		}
		return out;
	}

	private static boolean writeSafeConfigOverride(final String relPath, final byte[] bytes) {
		if (relPath == null || !relPath.startsWith("config/") || relPath.contains("..") || relPath.contains("\\")
				|| relPath.contains(":") || relPath.length() > 240) {
			return false;
		}
		for (int i = 0; i < relPath.length(); i++) {
			if (relPath.charAt(i) < ' ') {
				return false;
			}
		}
		String target = "/" + relPath;
		String low = target.toLowerCase(Locale.ROOT);
		// Protect Webcraft internal state directories/files (mods, world-mods profiles, shaderpacks selection)
		// from being overwritten or poisoned by untrusted .mrpack overrides
		if (low.equals("/config/mods")
				|| low.startsWith("/config/mods/")
				|| low.equals("/config/world-mods")
				|| low.startsWith("/config/world-mods/")
				|| low.equals("/config/shaderpacks")
				|| low.startsWith("/config/shaderpacks/")) {
			return false;
		}
		int lastSlash = target.lastIndexOf('/');
		if (lastSlash <= 0) {
			return false;
		}
		String parentDir = target.substring(0, lastSlash);
		try {
			WebSaves.mkdirs(parentDir);
			WebSaves.writeFile(target, bytes);
			return true;
		} catch (Throwable ignored) {
			return false;
		}
	}

	/**
	 * Hash-verified parallel batch downloader and single-batch installer for LAN mod sync.
	 * Validates URLs against Modrinth / official mrpack hosts, enforces SHA-1/SHA-512 verification,
	 * skips already-installed matching files (enabling them in the same batch), and installs all
	 * required mods atomically inside one {@link WebMods#beginBatch()} / {@link WebMods#endBatch()}.
	 */
	public static void installVerifiedModList(
			final List<SyncModSpec> specs,
			final boolean requireHash,
			final InstallProgressListener onProgress,
			final BiConsumer<Boolean, String> onDone) {
		if (specs == null || specs.isEmpty()) {
			onDone.accept(true, "No mods required");
			return;
		}
		BiConsumer<Boolean, String> guarded = acquireInstallSlot(onDone, "Multiplayer mods", "", "modpack");
		if (guarded == null) {
			return;
		}
		try {
			installVerifiedModListInternal(specs, requireHash, onProgress, guarded);
		} catch (Throwable e) {
			guarded.accept(false, "Mod sync error: " + e.getMessage());
		}
	}

	private static void installVerifiedModListInternal(
			final List<SyncModSpec> specs,
			final boolean requireHash,
			final InstallProgressListener onProgress,
			final BiConsumer<Boolean, String> onDone) {
		if (!jsAvailable()) {
			onDone.accept(false, "Modrinth client script not loaded");
			return;
		}
		List<SyncModSpec> toDownload = new ArrayList<>();
		List<String> toEnableExisting = new ArrayList<>();
		Map<String, WebMods.InstalledMod> installedByName = new HashMap<>();
		for (WebMods.InstalledMod m : WebMods.listMods()) {
			installedByName.put(m.file.toLowerCase(Locale.ROOT), m);
		}
		for (SyncModSpec spec : specs) {
			if (spec == null || spec.filename.isEmpty()) {
				continue;
			}
			String cleanFile = ModJarInspector.sanitizeFilename(spec.filename);
			WebMods.InstalledMod existing = installedByName.get(cleanFile.toLowerCase(Locale.ROOT));
			if (existing != null) {
				boolean hashMatches = true;
				if (!spec.sha1.isEmpty()) {
					byte[] stored = WebMods.readStoredModBytes(existing.file);
					hashMatches = stored != null && ModJarInspector.sha1Hex(stored).equalsIgnoreCase(spec.sha1);
				}
				if (hashMatches) {
					if (!existing.enabled) {
						toEnableExisting.add(existing.file);
					}
					continue;
				}
			}
			if (spec.downloadUrl.isEmpty()) {
				if (spec.required) {
					onDone.accept(false, "Missing download URL for required mod " + (spec.title.isEmpty() ? cleanFile : spec.title));
					return;
				}
				continue;
			}
			toDownload.add(spec);
		}
		if (toDownload.isEmpty()) {
			if (!toEnableExisting.isEmpty()) {
				WebMods.enableModsBatch(toEnableExisting);
			}
			onDone.accept(true, toEnableExisting.isEmpty()
				? "All required mods already installed"
				: ("Enabled " + toEnableExisting.size() + " installed mod(s)"));
			return;
		}
		JsonArray reqArr = new JsonArray();
		long totalEst = 0L;
		for (SyncModSpec s : toDownload) {
			JsonObject o = new JsonObject();
			o.addProperty("fileUrl", s.downloadUrl);
			o.addProperty("filename", ModJarInspector.sanitizeFilename(s.filename));
			o.addProperty("title", s.title.isEmpty() ? s.filename : s.title);
			o.addProperty("fileSize", s.fileSize);
			o.addProperty("sha1", s.sha1);
			o.addProperty("sha512", s.sha512);
			o.addProperty("allowExternalMrpack", true);
			reqArr.add(o);
			totalEst += s.fileSize;
		}
		final int totalSteps = toDownload.size();
		final int estCap = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, totalEst));
		if (onProgress != null) {
			onProgress.onProgress("Downloading " + totalSteps + " LAN mod(s)...", 1, totalSteps, 0, estCap);
		}
		jsDownloadVerifiedBatch(
			reqArr.toString(),
			requireHash,
			(doneCount, totalCount, loaded, total) -> {
				if (onProgress != null) {
					int stepShown = Math.min(totalSteps, Math.max(1, doneCount + 1));
					int tot = total > 0 ? total : estCap;
					onProgress.onProgress("Syncing LAN mods (" + doneCount + "/" + totalCount + ")", stepShown, totalSteps, loaded, tot);
				}
			},
			batchId -> {
				String fatalErr = null;
				int installedCnt = 0;
				WebMods.beginBatch();
				try {
					ensureInstalledMapLoaded();
					boolean metaDirty = false;
					if (!toEnableExisting.isEmpty()) {
						WebMods.enableModsBatch(toEnableExisting);
					}
					for (int i = 0; i < toDownload.size(); i++) {
						SyncModSpec spec = toDownload.get(i);
						boolean ok = jsBatchResultOk(batchId, i);
						Int8Array data = ok ? jsBatchResultBytes(batchId, i) : null;
						String dlErr = ok ? "" : jsBatchResultErr(batchId, i);
						if (!ok || data == null || data.getLength() == 0) {
							if (spec.required) {
								fatalErr = dlErr.isEmpty() ? ("Download failed for " + spec.filename) : friendlyError(dlErr);
								break;
							}
							continue;
						}
						String cleanFile = ModJarInspector.sanitizeFilename(spec.filename);
						byte[] raw = data.copyToJavaArray();
						jsReleaseBatchResultBytes(batchId, i);
						String err = WebMods.accept(cleanFile, raw);
						if (err != null && !err.isEmpty()) {
							if (spec.required) {
								fatalErr = err;
								break;
							}
							continue;
						}
						recordInstalledMeta(new InstalledMeta(
							spec.projectId, spec.slug, spec.versionId, cleanFile,
							spec.downloadUrl, spec.sha1, spec.sha512, "mod", "", ""), false);
						metaDirty = true;
						installedCnt++;
					}
					if (metaDirty) {
						saveInstalledMap();
					}
					installRevision++;
				} finally {
					jsClearBatch(batchId);
					WebMods.endBatch();
				}
				if (fatalErr != null) {
					onDone.accept(false, fatalErr);
					return;
				}
				onDone.accept(true, "Synced " + installedCnt + " LAN mod(s)"
					+ (toEnableExisting.isEmpty() ? "" : (" + enabled " + toEnableExisting.size())));
			});
	}

	/** Resolve only missing requirements. The local files have already been persisted. */
	public static void resolveAndInstallMissingDependencies(
			List<WebMods.InstalledMod> targetMods, @Nullable List<String> extraMissingDepIds,
			@Nullable InstallProgressListener onProgress, @Nullable BiConsumer<Boolean, String> onDone) {
		WebMods.DependencyCheck check = new WebMods.DependencyCheck();
		JsonArray jars = new JsonArray();
		for (WebMods.InstalledMod mod : targetMods) {
			List<String> missing = check.missing(mod, extraMissingDepIds);
			if (missing.isEmpty()) continue;
			ModJarInspector.ModInfo info = mod.info;
			JsonObject meta = new JsonObject();
			addModIds(meta, info);
			meta.addProperty("ok", true);
			meta.addProperty("name", info.name);
			meta.addProperty("loader", info.loader);
			JsonArray provided = new JsonArray();
			provided.add(info.id);
			provided.addAll(meta.getAsJsonArray("provides"));
			provided.addAll(meta.getAsJsonArray("embeddedIds"));
			meta.add("allProvidedIds", provided);
			JsonArray external = strings(missing);
			meta.add("externalDepends", external);
			meta.add("rootExternalDepends", external);
			// ModInfo retains required IDs, but not their version predicates.
			meta.add("rawDepends", new JsonObject());
			JsonObject jar = new JsonObject();
			jar.addProperty("filename", mod.file);
			jar.add("modMeta", meta);
			jars.add(jar);
		}
		String skipped = check.skippedRenderers.isEmpty() ? ""
			: "Skipped " + String.join(", ", check.skippedRenderers) + " (unused by the browser renderer)";
		// Do not even lazy-load the resolver for a self-contained import.
		if (jars.size() == 0) {
			if (onDone != null) onDone.accept(true, skipped);
			return;
		}
		BiConsumer<Boolean, String> done = acquireInstallSlot(onDone, "", "", "dependencies");
		if (done == null) return;
		try {
			if (onProgress != null) onProgress.onProgress("Checking Modrinth for missing dependencies...", 0, 1, 0, 0);
			jsResolveMissingJarDependencies(jars.toString(), buildInstalledTokensJson(),
				(label, step, count, loaded, total) -> {
					if (onProgress != null) onProgress.onProgress(label, step, count, loaded, total);
				},
				(ok, payload) -> {
					if (!ok) {
						done.accept(false, friendlyError(payload));
						return;
					}
					try {
						JsonObject result = JsonParser.parseString(payload).getAsJsonObject();
						InstallPlan plan = new InstallPlan(result, true, onProgress, done);
						if (!skipped.isEmpty()) plan.warnings.add(skipped);
						executeInstallPlan(plan, "Downloading missing dependencies");
					} catch (Throwable e) {
						done.accept(false, "Could not install dependencies: " + friendlyError(e.getMessage()));
					}
				});
		} catch (Throwable e) {
			done.accept(false, "Could not check dependencies: " + friendlyError(e.getMessage()));
		}
	}

	private static void resolveAndInstallInternal(
			final String projectId,
			final String projectSlug,
			final String projectTitle,
			final String projectType,
			final String versionId,
			final String clientSide,
			final String serverSide,
			final InstallProgressListener onProgress,
			final BiConsumer<Boolean, String> onDone) {
		if (!jsAvailable()) {
			onDone.accept(false, "Modrinth client script not loaded");
			return;
		}
		String title = (projectTitle == null || projectTitle.isEmpty()) ? projectSlug : projectTitle;
		if (onProgress != null) {
			onProgress.onProgress("Resolving dependencies for " + title + "...", 0, 1, 0, 0);
		}
		String loader = "mod".equals(projectType) ? "fabric" : "";
		jsResolveInstallPlan(
			projectId, projectSlug, title, projectType, versionId == null ? "" : versionId,
			loader, clientSide == null ? "" : clientSide, serverSide == null ? "" : serverSide,
			buildInstalledTokensJson(),
			(msg, done, total, loaded, totalBytes) -> {
				if (onProgress != null) {
					String label = (msg == null || msg.isEmpty()) ? ("Resolving dependencies for " + title + "...") : msg;
					onProgress.onProgress(label, done, total > 0 ? total : 1, loaded, totalBytes);
				}
			},
			(ok, payload) -> {
				if (!ok) {
					onDone.accept(false, friendlyError(payload));
					return;
				}
				try {
					JsonObject root = JsonParser.parseString(payload).getAsJsonObject();
					InstallPlan plan = new InstallPlan(root, false, onProgress, onDone);
					if (plan.items.isEmpty()) {
						onDone.accept(false, "No downloadable files found for " + title);
						return;
					}
					executeInstallPlan(plan, title);
				} catch (Throwable e) {
					onDone.accept(false, "Dependency resolution parse error: " + e.getMessage());
				}
			});
	}

	private static void executeInstallPlan(InstallPlan plan, String rootTitle) {
		List<PlanItem> items = plan.items;
		if (items.isEmpty()) {
			// Only disabled files or unresolved IDs. No download batch is needed.
			plan.apply(0);
			return;
		}
		InstallProgressListener onProgress = plan.progress;
		JsonArray reqArr = new JsonArray();
		long totalEst = 0L;
		for (PlanItem item : items) {
			JsonObject o = new JsonObject();
			o.addProperty("fileUrl", item.fileUrl);
			o.addProperty("filename", item.filename);
			o.addProperty("title", item.title);
			o.addProperty("fileSize", item.fileSize);
			o.addProperty("sha1", item.sha1);
			o.addProperty("sha512", item.sha512);
			reqArr.add(o);
			if (item.fileSize > 0L) {
				totalEst += item.fileSize;
			}
		}
		final int totalSteps = items.size();
		final int estCap = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, totalEst));
		if (onProgress != null) {
			onProgress.onProgress(plan.dependenciesOnly || totalSteps == 1 ? rootTitle : rootTitle + " + " + (totalSteps - 1) + " dep(s)", 1, totalSteps, 0, estCap);
		}
		jsDownloadFilesBatch(
			reqArr.toString(),
			(doneCount, totalCount, loaded, total) -> {
				if (onProgress != null) {
					int stepShown = Math.min(totalSteps, Math.max(1, doneCount + 1));
					int tot = total > 0 ? total : estCap;
					onProgress.onProgress(rootTitle + " (" + doneCount + "/" + totalCount + " files)", stepShown, totalSteps, loaded, tot);
				}
			},
			plan::apply);
	}

	// All downloads (including a single root) use the same hash-checked batch. Apply
	// in dependency order, pausing at each ZIP until its IndexedDB transaction finishes.
	private static final class InstallPlan {
		final List<PlanItem> items = new ArrayList<>();
		final boolean dependenciesOnly;
		final InstallProgressListener progress;
		final BiConsumer<Boolean, String> done;
		final List<String> failures = new ArrayList<>();
		final List<String> warnings = new ArrayList<>();
		final List<String> dependencies = new ArrayList<>();
		final List<String> reenabled = new ArrayList<>();
		final List<JsonObject> local = new ArrayList<>();
		boolean needsFeatures;
		boolean needsReload;
		int index;

		InstallPlan(JsonObject result, boolean dependenciesOnly, InstallProgressListener progress, BiConsumer<Boolean, String> done) {
			this.dependenciesOnly = dependenciesOnly;
			this.progress = progress;
			this.done = done;
			for (JsonElement el : result.getAsJsonArray("items")) {
				JsonObject o = el.getAsJsonObject();
				items.add(new PlanItem(
					strOf(o, "projectId"), strOf(o, "slug"), strOf(o, "title"), strOf(o, "projectType"),
					strOf(o, "clientSide"), strOf(o, "serverSide"), strOf(o, "versionId"), strOf(o, "versionNumber"),
					strOf(o, "filename"), strOf(o, "fileUrl"), longOf(o, "fileSize"),
					strOf(o, "sha1"), strOf(o, "sha512"), dependenciesOnly || boolOf(o, "isDependency")));
			}
			warnings.addAll(strList(result, "warnings"));
			for (String missing : strList(result, "missingUnresolved")) {
				failures.add(dependenciesOnly ? "Could not find " + missing + " on Modrinth" : "Missing " + missing);
			}
			if (result.has("requiredInstalled")) {
				for (JsonElement entry : result.getAsJsonArray("requiredInstalled")) local.add(entry.getAsJsonObject());
			}
		}

		void enableRequired() {
			if (local.isEmpty()) return;
			Map<String, WebMods.InstalledMod> byFile = new HashMap<>();
			for (WebMods.InstalledMod mod : WebMods.listMods()) byFile.put(mod.file, mod);
			for (JsonObject entry : local) {
				String file = strOf(entry, "filename");
				if ("resourcepack".equals(strOf(entry, "projectType"))) {
					if (!WebPacks.enableResourcePack(file)) failures.add("Could not enable " + file);
					else needsFeatures |= WebPacks.needsEntityFeatures(file);
				} else {
					WebMods.InstalledMod mod = byFile.get(file);
					boolean disabled = mod != null && !mod.enabled;
					if (mod == null || (disabled && !WebMods.setEnabled(file, true))) {
						failures.add("Could not enable " + file);
						continue;
					}
					if (disabled) {
						reenabled.add(mod.info.name);
						installRevision++;
					}
					if (!dependenciesOnly && !running(mod)) {
						if (!mod.runtimeError.isEmpty() || WebMods.engineRowState(mod, true) == WebMods.ENGINE_ROW_ASIDE) {
							failures.add("Not running: " + file + " " + mod.runtimeError);
						} else {
							needsReload = true;
						}
					}
				}
			}
		}

		void apply(int batchId) {
			if (!dependenciesOnly && index == 0 && !jsBatchResultOk(batchId, items.size() - 1)) {
				String message = jsBatchResultErr(batchId, items.size() - 1);
				for (int i = 0; i + 1 < items.size(); i++) {
					if (!jsBatchResultOk(batchId, i)) failures.add(items.get(i).title + ": " + friendlyError(jsBatchResultErr(batchId, i)));
				}
				jsClearBatch(batchId);
				done.accept(false, friendlyError(message) + details());
				return;
			}
			String fatal = null;
			WebMods.beginBatch();
			try {
				if (index == 0) enableRequired();
				while (index < items.size()) {
					PlanItem item = items.get(index);
					if (("resourcepack".equals(item.projectType) || "shader".equals(item.projectType))
							&& jsBatchResultOk(batchId, index)) break;
					int i = index++;
					String error;
					try {
						byte[] raw = bytes(batchId, i);
						String file = ModJarInspector.sanitizeFilename(item.filename);
						error = dependenciesOnly
							? WebMods.accept(item.filename, raw, WebMods.ImportSource.MISSING_DEPENDENCY)
							: WebMods.accept(item.filename, raw);
						String previous = INSTALLED_PROJECT_FILES.get(item.projectId);
						if (!dependenciesOnly && (error == null || error.isEmpty()) && previous != null && !previous.equalsIgnoreCase(file)) {
							WebMods.removeBatch(Collections.singletonList(previous));
						}
						if (error == null || error.isEmpty()) {
							record(item, file);
							continue;
						}
					} catch (Throwable e) {
						error = "Install failed: " + e.getMessage();
					}
					if (item.isDependency) failures.add(item.title + ": " + error);
					else fatal = error;
				}
			} catch (Throwable e) {
				fatal = "Install failed: " + e.getMessage();
			} finally {
				try {
					WebMods.endBatch();
				} catch (Throwable e) {
					fatal = "Could not finish installing mods: " + e.getMessage();
				}
			}
			if (fatal != null) {
				jsClearBatch(batchId);
				done.accept(false, fatal + details());
			} else if (index < items.size()) {
				installPack(batchId, index++);
			} else if (dependenciesOnly) {
				if (!items.isEmpty()) jsClearBatch(batchId);
				finishDependencies();
			} else {
				jsClearBatch(batchId);
				PlanItem root = items.get(items.size() - 1);
				if (needsFeatures && "resourcepack".equals(root.projectType)) {
					enableEntityFeatures();
					ensureEntityFeatures(0, progress, failures, () -> finish(root));
				} else {
					finish(root);
				}
			}
		}

		byte[] bytes(int batchId, int i) throws java.io.IOException {
			Int8Array data = jsBatchResultOk(batchId, i) ? jsBatchResultBytes(batchId, i) : null;
			if (data == null || data.getLength() == 0) {
				String error = jsBatchResultErr(batchId, i);
				throw new java.io.IOException(error == null || error.isEmpty() ? "No download for " + items.get(i).filename : friendlyError(error));
			}
			byte[] raw = data.copyToJavaArray();
			jsReleaseBatchResultBytes(batchId, i);
			return raw;
		}

		void installPack(int batchId, int i) {
			PlanItem item = items.get(i);
			if ("shader".equals(item.projectType)) {
				byte[] shader;
				try {
					shader = bytes(batchId, i);
				} catch (Throwable e) {
					packFailed(batchId, item, "Download failed: " + e.getMessage());
					return;
				}
				ShaderPacks.accept(item.filename, shader, (error, stored) -> {
					if (error != null) {
						packFailed(batchId, item, error);
						return;
					}
					record(item, stored);
					apply(batchId);
				});
				return;
			}
			// Retain a tracked project's on-disk ID across versioned downloads. The
			// parent pack selection model also uses that ID for its unsaved ordering.
			String previous = INSTALLED_PROJECT_FILES.get(item.projectId);
			List<String> files = listResourcePackFiles();
			String name = WebPacks.sanitizeFilename(item.filename);
			String supersede = null;
			boolean taken = files.stream().anyMatch(name::equalsIgnoreCase);
			if (previous != null && files.contains(previous)) {
				if (WebPacks.isResourcePackSelected(previous) || taken) name = previous;
				else supersede = previous;
			} else if (taken) {
				name = WebPacks.sanitizeFilename(item.projectId + "-" + name);
				if (files.stream().anyMatch(name::equalsIgnoreCase)) {
					packFailed(batchId, item, "Pack name already in use: " + name);
					return;
				}
			}
			String file = name;
			byte[] raw;
			try {
				raw = bytes(batchId, i);
			} catch (Throwable e) {
				packFailed(batchId, item, "Download failed: " + e.getMessage());
				return;
			}
			WebPacks.installResourcePack(file, raw, supersede, (error, features) -> {
				if (error != null) {
					packFailed(batchId, item, error);
					return;
				}
				needsFeatures |= features.needsFeatures();
				if (previous != null && !previous.equals(file)) forgetInstalled("", previous);
				record(item, file);
				apply(batchId);
			});
		}

		void packFailed(int batchId, PlanItem item, String error) {
			if (item.isDependency) {
				failures.add(item.title + ": " + error);
				apply(batchId);
			} else {
				jsClearBatch(batchId);
				done.accept(false, error + details());
			}
		}

		void record(PlanItem item, String file) {
			recordInstalledMeta(new InstalledMeta(item.projectId, item.slug, item.versionId, file,
				item.fileUrl, item.sha1, item.sha512, item.projectType, item.clientSide, item.serverSide), true);
			installRevision++;
			if (item.isDependency) dependencies.add(item.title);
		}

		String details() {
			String problems = failures.isEmpty() ? "" : " Required dependencies: " + String.join(", ", failures);
			return warnings.isEmpty() ? problems : problems + " " + String.join(" ", warnings);
		}

		void finishDependencies() {
			List<String> parts = new ArrayList<>();
			if (!failures.isEmpty()) parts.add(joinShort(failures, 2));
			if (!dependencies.isEmpty()) parts.add("Installed missing dependencies: " + joinShort(dependencies, 3));
			if (!reenabled.isEmpty()) parts.add("Re-enabled: " + joinShort(reenabled, 3));
			if (failures.isEmpty() && !warnings.isEmpty()) parts.add(joinShort(warnings, 1));
			String message = parts.isEmpty() ? "All required dependencies are installed" : String.join(". ", parts);
			done.accept(failures.isEmpty(), message);
		}

		void finish(PlanItem root) {
			String message = "Installed " + root.title;
			if (!dependencies.isEmpty()) message += " + " + joinShort(dependencies, 2);
			if (needsFeatures && !entityFeaturesRunning()) {
				if (!entityFeaturesNeedReload() && failures.isEmpty()) failures.add("EMF or ETF is not running");
				message = entityFeatureNotice() + " " + message;
			} else if (needsReload) {
				message = "Reload in Mods to start dependencies. " + message;
			}
			done.accept(failures.isEmpty(), message + details());
		}
	}

	private static String joinShort(final List<String> names, final int maxShow) {
		StringBuilder sb = new StringBuilder();
		int limit = Math.min(names.size(), maxShow);
		for (int i = 0; i < limit; i++) {
			if (i > 0) {
				sb.append(", ");
			}
			sb.append(names.get(i));
		}
		if (names.size() > maxShow) {
			sb.append(" +").append(names.size() - maxShow);
		}
		return sb.toString();
	}

	public static String formatCount(final long n) {
		if (n >= 1_000_000L) {
			long tenths = n / 100_000L;
			return (tenths / 10L) + "." + (tenths % 10L) + "M";
		}
		if (n >= 1_000L) {
			long tenths = n / 100L;
			return (tenths / 10L) + "." + (tenths % 10L) + "K";
		}
		return Long.toString(Math.max(0L, n));
	}

	private static String capitalize(final String s) {
		if (s == null || s.isEmpty()) {
			return "";
		}
		String clean = s.replace('-', ' ').replace('_', ' ');
		return Character.toUpperCase(clean.charAt(0)) + clean.substring(1);
	}

	private static String friendlyError(final String raw) {
		if (raw == null || raw.isEmpty()) {
			return "Modrinth request failed";
		}
		if (raw.contains("NO_RELAY")) {
			return "Could not reach Modrinth - check your connection and retry";
		}
		return raw.length() > 140 ? raw.substring(0, 140) + "..." : raw;
	}

	private static SearchResult parseSearchResult(final String json) {
		JsonObject root = JsonParser.parseString(json).getAsJsonObject();
		List<ProjectHit> hits = new ArrayList<>();
		JsonArray arr = root.has("hits") && root.get("hits").isJsonArray() ? root.getAsJsonArray("hits") : null;
		if (arr != null) {
			for (JsonElement el : arr) {
				if (!el.isJsonObject()) {
					continue;
				}
				JsonObject o = el.getAsJsonObject();
				List<String> cats = strList(o, "displayCategories");
				if (cats.isEmpty()) {
					cats = strList(o, "categories");
				}
				List<String> loaders = strList(o, "loaders");
				List<String> vers = strList(o, "versions");
				String latestGv = strOf(o, "latestGameVersion");
				if (latestGv.isEmpty() && !vers.isEmpty()) {
					latestGv = vers.get(vers.size() - 1);
				}
				// The legacy wire flag covers the full list; the bridge sends only the last six versions.
				boolean supportsTarget = o.has("supports263") ? boolOf(o, "supports263")
					: McCompatibility.of(vers.isEmpty() ? List.of(latestGv) : vers) != McCompatibility.OTHER;
				hits.add(new ProjectHit(
					strOf(o, "id"),
					strOf(o, "slug"),
					strOf(o, "title"),
					strOf(o, "description"),
					strOf(o, "author"),
					strOf(o, "projectType"),
					strOf(o, "iconUrl"),
					longOf(o, "downloads"),
					longOf(o, "follows"),
					strOf(o, "latestVersion"),
					latestGv,
					supportsTarget,
					strOf(o, "clientSide"),
					strOf(o, "serverSide"),
					cats,
					loaders,
					vers));
			}
		}
		int offset = intOf(root, "offset");
		int rawCount = root.has("rawHitCount") ? intOf(root, "rawHitCount") : hits.size();
		int nextOff = root.has("nextOffset") ? intOf(root, "nextOffset") : (offset + rawCount);
		return new SearchResult(
			hits,
			offset,
			intOf(root, "limit"),
			rawCount,
			nextOff,
			intOf(root, "totalHits"),
			strOf(root, "appliedLoader"),
			strOf(root, "appliedMcVersion"),
			strOf(root, "fallbackNote"),
			strOf(root, "relayLabel"),
			strOf(root, "transport"));
	}

	private static ModpackSummary parseModpackSummary(final String json) {
		JsonObject o = JsonParser.parseString(json).getAsJsonObject();
		return new ModpackSummary(
			strOf(o, "name"),
			strOf(o, "versionId"),
			strOf(o, "summary"),
			strOf(o, "mcVersion"),
			strOf(o, "loader"),
			intOf(o, "modCount"),
			intOf(o, "resourcePackCount"),
			intOf(o, "shaderPackCount"),
			intOf(o, "dataPackCount"),
			intOf(o, "overrideCount"),
			intOf(o, "clientFileCount"),
			intOf(o, "skippedServerOnlyCount"),
			longOf(o, "totalDownloadBytes"),
			strList(o, "modNames"));
	}

	private static ProjectDetail parseProjectDetail(final String json) {
		JsonObject o = JsonParser.parseString(json).getAsJsonObject();
		return new ProjectDetail(
			strOf(o, "id"),
			strOf(o, "slug"),
			strOf(o, "title"),
			strOf(o, "description"),
			strOf(o, "body"),
			strOf(o, "projectType"),
			strOf(o, "iconUrl"),
			longOf(o, "downloads"),
			longOf(o, "followers"),
			strOf(o, "license"),
			strOf(o, "clientSide"),
			strOf(o, "serverSide"),
			strList(o, "categories"),
			strList(o, "loaders"),
			strList(o, "gameVersions"));
	}

	private static List<ProjectVersion> parseVersions(final String json) {
		JsonArray arr = JsonParser.parseString(json).getAsJsonArray();
		List<ProjectVersion> out = new ArrayList<>();
		for (JsonElement el : arr) {
			if (!el.isJsonObject()) {
				continue;
			}
			JsonObject o = el.getAsJsonObject();
			List<String> reqDepIds = new ArrayList<>();
			if (o.has("dependencies") && o.get("dependencies").isJsonArray()) {
				for (JsonElement de : o.getAsJsonArray("dependencies")) {
					if (de != null && de.isJsonObject()) {
						JsonObject dObj = de.getAsJsonObject();
						if ("required".equals(strOf(dObj, "dependencyType"))) {
							String pid = strOf(dObj, "projectId");
							if (!pid.isEmpty() && !reqDepIds.contains(pid)) {
								reqDepIds.add(pid);
							}
						}
					}
				}
			}
			out.add(new ProjectVersion(
				strOf(o, "id"),
				strOf(o, "name"),
				strOf(o, "versionNumber"),
				strOf(o, "versionType"),
				strOf(o, "datePublished"),
				longOf(o, "downloads"),
				strList(o, "gameVersions"),
				strList(o, "loaders"),
				strOf(o, "fileUrl"),
				strOf(o, "filename"),
				longOf(o, "fileSize"),
				strOf(o, "sha1"),
				strOf(o, "sha512"),
				intOf(o, "requiredDepCount"),
				reqDepIds));
		}
		return out;
	}

	private static String strOf(final JsonObject o, final String k) {
		JsonElement e = o.get(k);
		return (e != null && !e.isJsonNull()) ? e.getAsString() : "";
	}

	private static int intOf(final JsonObject o, final String k) {
		JsonElement e = o.get(k);
		return (e != null && !e.isJsonNull()) ? e.getAsInt() : 0;
	}

	private static long longOf(final JsonObject o, final String k) {
		JsonElement e = o.get(k);
		return (e != null && !e.isJsonNull()) ? e.getAsLong() : 0L;
	}

	private static boolean boolOf(final JsonObject o, final String k) {
		JsonElement e = o.get(k);
		return e != null && !e.isJsonNull() && e.getAsBoolean();
	}

	private static List<String> strList(final JsonObject o, final String k) {
		JsonElement e = o.get(k);
		if (e == null || !e.isJsonArray()) {
			return Collections.emptyList();
		}
		JsonArray a = e.getAsJsonArray();
		List<String> out = new ArrayList<>(a.size());
		for (JsonElement item : a) {
			if (item != null && !item.isJsonNull()) {
				out.add(item.getAsString());
			}
		}
		return out;
	}

	// Strict ES5 @JSBody bindings

	@JSFunctor
	private interface TextCallback extends JSObject {
		void done(boolean ok, String payload);
	}

	@JSFunctor
	private interface BytesCallback extends JSObject {
		void done(boolean ok, Int8Array data);
	}

	@JSFunctor
	private interface BatchProgressCallback extends JSObject {
		void progress(int completed, int totalItems, int loaded, int total);
	}

	@JSFunctor
	private interface PlanProgressCallback extends JSObject {
		void progress(String msg, int done, int total, int loaded, int totalBytes);
	}

	@JSFunctor
	private interface BatchDoneCallback extends JSObject {
		void done(int batchId);
	}

	@JSBody(params = {"k"}, script = "try { return window.localStorage.getItem(k) || ''; } catch (e) { return ''; }")
	private static native String jsLsGet(String k);

	@JSBody(params = {"k", "v"}, script = "try { if (!v) { window.localStorage.removeItem(k); } else { window.localStorage.setItem(k, v); } } catch (e) {}")
	private static native void jsLsSet(String k, String v);

	@JSBody(script = "return !!(window.MinecraftWebModrinth && typeof window.MinecraftWebModrinth.search === 'function')"
		+ " || typeof window.__minecraftEnsureModrinth === 'function';")
	private static native boolean jsAvailable();

	@JSBody(params = {"idsJson", "cb"}, script = ""
		+ "var ids = []; try { ids = JSON.parse(idsJson || '[]'); } catch (e) {}"
		+ "var run = function(m) {"
		+ "  if (!m || typeof m.getProjectNames !== 'function') { cb(false, '[]'); return; }"
		+ "  m.getProjectNames(ids).then(function(res) { cb(true, JSON.stringify(res || [])); }, function() { cb(false, '[]'); });"
		+ "};"
		+ "if (window.MinecraftWebModrinth) { run(window.MinecraftWebModrinth); return; }"
		+ "if (typeof window.__minecraftEnsureModrinth === 'function') {"
		+ "  window.__minecraftEnsureModrinth().then(function() { run(window.MinecraftWebModrinth); }, function() { cb(false, '[]'); });"
		+ "  return;"
		+ "}"
		+ "cb(false, '[]');")
	private static native void jsGetProjectNames(String idsJson, TextCallback cb);

	@JSBody(script = "try { if (window.MinecraftWebModrinth && typeof window.MinecraftWebModrinth.clearSearchCache === 'function') { window.MinecraftWebModrinth.clearSearchCache(); } } catch (e) {}")
	private static native void jsClearSearchCache();

	@JSBody(script = "try { if (window.MinecraftWebModrinth && typeof window.MinecraftWebModrinth.cancelPendingThumbnails === 'function') { window.MinecraftWebModrinth.cancelPendingThumbnails(); } } catch (e) {}")
	private static native void jsCancelPendingThumbnails();

	@JSBody(params = {"query", "projectType", "mcVersion", "loader", "category", "sort", "offset", "limit", "forceRefresh", "cb"}, script = ""
		+ "var run = function(m) {"
		+ "  if (!m) { cb(false, 'Modrinth wrapper unavailable'); return; }"
		+ "  m.search({"
		+ "    query: query, projectType: projectType, mcVersion: mcVersion,"
		+ "    loader: loader, category: category, sort: sort, offset: offset, limit: limit,"
		+ "    forceRefresh: !!forceRefresh"
		+ "  })"
		+ "  .then(function(res) { cb(true, JSON.stringify(res)); }, function(err) { cb(false, String(err && err.message ? err.message : err)); });"
		+ "};"
		+ "if (window.MinecraftWebModrinth) { run(window.MinecraftWebModrinth); return; }"
		+ "if (typeof window.__minecraftEnsureModrinth === 'function') {"
		+ "  window.__minecraftEnsureModrinth().then(function() { run(window.MinecraftWebModrinth); }, function() { cb(false, 'Modrinth wrapper unavailable'); });"
		+ "  return;"
		+ "}"
		+ "cb(false, 'Modrinth wrapper unavailable');")
	private static native void jsSearchEx(
		String query, String projectType, String mcVersion, String loader, String category,
		String sort, int offset, int limit, boolean forceRefresh, TextCallback cb);

	@JSBody(params = {"idOrSlug", "cb"}, script = ""
		+ "var run = function(m) {"
		+ "  if (!m) { cb(false, 'Modrinth wrapper unavailable'); return; }"
		+ "  m.getProject(idOrSlug)"
		+ "  .then(function(res) { cb(true, JSON.stringify(res)); }, function(err) { cb(false, String(err && err.message ? err.message : err)); });"
		+ "};"
		+ "if (window.MinecraftWebModrinth) { run(window.MinecraftWebModrinth); return; }"
		+ "if (typeof window.__minecraftEnsureModrinth === 'function') {"
		+ "  window.__minecraftEnsureModrinth().then(function() { run(window.MinecraftWebModrinth); }, function() { cb(false, 'Modrinth wrapper unavailable'); });"
		+ "  return;"
		+ "}"
		+ "cb(false, 'Modrinth wrapper unavailable');")
	private static native void jsGetProject(String idOrSlug, TextCallback cb);

	@JSBody(params = {"idOrSlug", "loader", "cb"}, script = ""
		+ "var run = function(m) {"
		+ "  if (!m) { cb(false, 'Modrinth wrapper unavailable'); return; }"
		+ "  m.getVersions(idOrSlug, loader ? { loader: loader } : {})"
		+ "  .then(function(res) { cb(true, JSON.stringify(res)); }, function(err) { cb(false, String(err && err.message ? err.message : err)); });"
		+ "};"
		+ "if (window.MinecraftWebModrinth) { run(window.MinecraftWebModrinth); return; }"
		+ "if (typeof window.__minecraftEnsureModrinth === 'function') {"
		+ "  window.__minecraftEnsureModrinth().then(function() { run(window.MinecraftWebModrinth); }, function() { cb(false, 'Modrinth wrapper unavailable'); });"
		+ "  return;"
		+ "}"
		+ "cb(false, 'Modrinth wrapper unavailable');")
	private static native void jsGetVersions(String idOrSlug, String loader, TextCallback cb);

	@JSBody(params = {"projectId", "slug", "title", "projectType", "versionId", "loader", "clientSide", "serverSide", "installedJson", "onProg", "cb"}, script = ""
		+ "var inst = []; try { inst = JSON.parse(installedJson || '[]'); } catch (e) {}"
		+ "var run = function(m) {"
		+ "  if (!m || typeof m.resolveInstallPlan !== 'function') { cb(false, 'Modrinth dependency resolver unavailable'); return; }"
		+ "  m.resolveInstallPlan({"
		+ "    projectId: projectId, slug: slug, title: title, projectType: projectType,"
		+ "    versionId: versionId, loader: loader, clientSide: clientSide, serverSide: serverSide, installed: inst, inspectJars: true,"
		+ "    onProgress: function(msg, done, total, loaded, totalBytes) {"
		+ "      if (onProg) { onProg(msg == null ? '' : String(msg), done | 0, total | 0, loaded | 0, totalBytes | 0); }"
		+ "    }"
		+ "  })"
		+ "  .then(function(res) { cb(true, JSON.stringify(res)); }, function(err) { cb(false, String(err && err.message ? err.message : err)); });"
		+ "};"
		+ "if (window.MinecraftWebModrinth) { run(window.MinecraftWebModrinth); return; }"
		+ "if (typeof window.__minecraftEnsureModrinth === 'function') {"
		+ "  window.__minecraftEnsureModrinth().then(function() { run(window.MinecraftWebModrinth); }, function() { cb(false, 'Modrinth dependency resolver unavailable'); });"
		+ "  return;"
		+ "}"
		+ "cb(false, 'Modrinth dependency resolver unavailable');")
	private static native void jsResolveInstallPlan(
		String projectId, String slug, String title, String projectType,
		String versionId, String loader, String clientSide, String serverSide,
		String installedJson, PlanProgressCallback onProg, TextCallback cb);

	@JSBody(params = {"jarItemsJson", "installedJson", "onProg", "cb"}, script = ""
		+ "var run = function() {"
		+ "  var m = window.MinecraftWebModrinth;"
		+ "  if (!m || typeof m.resolveMissingJarDependencies !== 'function') { throw new Error('Modrinth dependency resolver unavailable'); }"
		+ "  return m.resolveMissingJarDependencies(JSON.parse(jarItemsJson), {"
		+ "    loader: 'fabric', inspectJars: true, installed: JSON.parse(installedJson),"
		+ "    onProgress: function(msg, done, total, loaded, totalBytes) {"
		+ "      if (onProg) { onProg(msg == null ? '' : String(msg), done | 0, total | 0, loaded | 0, totalBytes | 0); }"
		+ "    }"
		+ "  });"
		+ "};"
		+ "Promise.resolve().then(function() {"
		+ "  if (!window.MinecraftWebModrinth && typeof window.__minecraftEnsureModrinth === 'function') {"
		+ "    return window.__minecraftEnsureModrinth();"
		+ "  }"
		+ "}).then(run).then(function(res) { return JSON.stringify(res); })"
		+ ".then(function(json) { cb(true, json); }, function(err) { cb(false, String(err && err.message ? err.message : err)); });")
	private static native void jsResolveMissingJarDependencies(
		String jarItemsJson, String installedJson, PlanProgressCallback onProg, TextCallback cb);

	@JSBody(params = {"fileUrl", "sha1", "sha512", "filename", "fileSize", "cb"}, script = ""
		+ "var run = function(m) {"
		+ "  if (!m || typeof m.inspectModpackVersion !== 'function') { cb(false, 'Modpack inspector unavailable'); return; }"
		+ "  m.inspectModpackVersion(fileUrl, sha1 || '', sha512 || '', filename || 'modpack.mrpack', fileSize > 0 ? fileSize : 0)"
		+ "  .then(function(res) { cb(true, JSON.stringify(res)); }, function(err) { cb(false, String(err && err.message ? err.message : err)); });"
		+ "};"
		+ "if (window.MinecraftWebModrinth) { run(window.MinecraftWebModrinth); return; }"
		+ "if (typeof window.__minecraftEnsureModrinth === 'function') {"
		+ "  window.__minecraftEnsureModrinth().then(function() { run(window.MinecraftWebModrinth); }, function() { cb(false, 'Modpack inspector unavailable'); });"
		+ "  return;"
		+ "}"
		+ "cb(false, 'Modpack inspector unavailable');")
	private static native void jsInspectModpack(String fileUrl, String sha1, String sha512, String filename, double fileSize, TextCallback cb);

	@JSBody(params = {"fileUrl", "filename", "title", "sha1", "sha512", "onProg", "cb"}, script = ""
		+ "var store = window.__mcModrinthPackBatches || (window.__mcModrinthPackBatches = {});"
		+ "var seq = (window.__mcModrinthPackSeq || 0) + 1;"
		+ "window.__mcModrinthPackSeq = seq;"
		+ "var run = function(m) {"
		+ "  if (!m || typeof m.downloadAndPrepareModpack !== 'function') {"
		+ "    store[seq] = { ok: false, error: 'Modpack installer unavailable', entries: [], failedFiles: [] }; cb(seq); return;"
		+ "  }"
		+ "  m.downloadAndPrepareModpack(fileUrl, filename, sha1 || '', sha512 || '', { title: title }, function(msg, done, total, loaded, totalBytes) {"
		+ "    if (onProg) {"
		+ "      var l = loaded || 0; var t = totalBytes || 0;"
		+ "      if (l > 2000000000 || t > 2000000000) { l = Math.floor(l / 1024); t = Math.floor(t / 1024); }"
		+ "      onProg(msg == null ? '' : String(msg), done | 0, total | 0, l | 0, t | 0);"
		+ "    }"
		+ "  }).then(function(res) {"
		+ "    store[seq] = res || { ok: false, error: 'Empty modpack result', entries: [], failedFiles: [] };"
		+ "    cb(seq);"
		+ "  }, function(err) {"
		+ "    store[seq] = { ok: false, error: String(err && err.message ? err.message : err), entries: [], failedFiles: [] };"
		+ "    cb(seq);"
		+ "  });"
		+ "};"
		+ "if (window.MinecraftWebModrinth) { run(window.MinecraftWebModrinth); return; }"
		+ "if (typeof window.__minecraftEnsureModrinth === 'function') {"
		+ "  window.__minecraftEnsureModrinth().then(function() { run(window.MinecraftWebModrinth); }, function() { store[seq] = { ok: false, error: 'Modpack installer unavailable', entries: [], failedFiles: [] }; cb(seq); });"
		+ "  return;"
		+ "}"
		+ "store[seq] = { ok: false, error: 'Modpack installer unavailable', entries: [], failedFiles: [] }; cb(seq);")
	private static native void jsDownloadAndPrepareModpack(
		String fileUrl, String filename, String title, String sha1, String sha512,
		PlanProgressCallback onProg, BatchDoneCallback cb);

	@JSBody(params = {"filename", "data", "onProg", "cb"}, script = ""
		+ "var store = window.__mcModrinthPackBatches || (window.__mcModrinthPackBatches = {});"
		+ "var seq = (window.__mcModrinthPackSeq || 0) + 1;"
		+ "window.__mcModrinthPackSeq = seq;"
		+ "var run = function(m) {"
		+ "  if (!m || typeof m.prepareModpackInstall !== 'function') {"
		+ "    store[seq] = { ok: false, error: 'Modpack installer unavailable', entries: [], failedFiles: [] }; cb(seq); return;"
		+ "  }"
		+ "  m.prepareModpackInstall(data, filename || 'modpack.mrpack', {}, function(msg, done, total, loaded, totalBytes) {"
		+ "    if (onProg) {"
		+ "      var l = loaded || 0; var t = totalBytes || 0;"
		+ "      if (l > 2000000000 || t > 2000000000) { l = Math.floor(l / 1024); t = Math.floor(t / 1024); }"
		+ "      onProg(msg == null ? '' : String(msg), done | 0, total | 0, l | 0, t | 0);"
		+ "    }"
		+ "  }).then(function(res) {"
		+ "    store[seq] = res || { ok: false, error: 'Empty modpack result', entries: [], failedFiles: [] };"
		+ "    cb(seq);"
		+ "  }, function(err) {"
		+ "    store[seq] = { ok: false, error: String(err && err.message ? err.message : err), entries: [], failedFiles: [] };"
		+ "    cb(seq);"
		+ "  });"
		+ "};"
		+ "if (window.MinecraftWebModrinth) { run(window.MinecraftWebModrinth); return; }"
		+ "if (typeof window.__minecraftEnsureModrinth === 'function') {"
		+ "  window.__minecraftEnsureModrinth().then(function() { run(window.MinecraftWebModrinth); }, function() { store[seq] = { ok: false, error: 'Modpack installer unavailable', entries: [], failedFiles: [] }; cb(seq); });"
		+ "  return;"
		+ "}"
		+ "store[seq] = { ok: false, error: 'Modpack installer unavailable', entries: [], failedFiles: [] }; cb(seq);")
	private static native void jsPrepareLocalModpack(
		String filename, Int8Array data, PlanProgressCallback onProg, BatchDoneCallback cb);

	@JSBody(params = {"batchId"}, script = "var b = window.__mcModrinthPackBatches && window.__mcModrinthPackBatches[batchId]; return !!(b && b.ok);")
	private static native boolean jsMrpackBatchOk(int batchId);

	@JSBody(params = {"batchId"}, script = "var b = window.__mcModrinthPackBatches && window.__mcModrinthPackBatches[batchId]; return (b && b.error) ? String(b.error) : '';")
	private static native String jsMrpackBatchError(int batchId);

	@JSBody(params = {"batchId"}, script = "var b = window.__mcModrinthPackBatches && window.__mcModrinthPackBatches[batchId]; return (b && b.manifest) ? JSON.stringify(b.manifest) : '';")
	private static native String jsMrpackBatchManifestJson(int batchId);

	@JSBody(params = {"batchId"}, script = "var b = window.__mcModrinthPackBatches && window.__mcModrinthPackBatches[batchId]; return (b && Array.isArray(b.failedFiles)) ? b.failedFiles.length : 0;")
	private static native int jsMrpackBatchFailedCount(int batchId);

	@JSBody(params = {"batchId"}, script = "var b = window.__mcModrinthPackBatches && window.__mcModrinthPackBatches[batchId]; return (b && Array.isArray(b.entries)) ? b.entries.length : 0;")
	private static native int jsMrpackEntryCount(int batchId);

	@JSBody(params = {"batchId", "index"}, script = "var b = window.__mcModrinthPackBatches && window.__mcModrinthPackBatches[batchId]; var e = b && b.entries && b.entries[index]; return (e && e.path) ? String(e.path) : '';")
	private static native String jsMrpackEntryPath(int batchId, int index);

	@JSBody(params = {"batchId", "index"}, script = "var b = window.__mcModrinthPackBatches && window.__mcModrinthPackBatches[batchId]; var e = b && b.entries && b.entries[index]; return (e && e.dir) ? String(e.dir) : '';")
	private static native String jsMrpackEntryDir(int batchId, int index);

	@JSBody(params = {"batchId", "index"}, script = "var b = window.__mcModrinthPackBatches && window.__mcModrinthPackBatches[batchId]; var e = b && b.entries && b.entries[index]; return (e && e.filename) ? String(e.filename) : '';")
	private static native String jsMrpackEntryFilename(int batchId, int index);

	@JSBody(params = {"batchId", "index"}, script = "var b = window.__mcModrinthPackBatches && window.__mcModrinthPackBatches[batchId]; var e = b && b.entries && b.entries[index]; return (e && e.fileUrl) ? String(e.fileUrl) : '';")
	private static native String jsMrpackEntryFileUrl(int batchId, int index);

	@JSBody(params = {"batchId", "index"}, script = "var b = window.__mcModrinthPackBatches && window.__mcModrinthPackBatches[batchId]; var e = b && b.entries && b.entries[index]; return (e && e.sha1) ? String(e.sha1) : '';")
	private static native String jsMrpackEntrySha1(int batchId, int index);

	@JSBody(params = {"batchId", "index"}, script = "var b = window.__mcModrinthPackBatches && window.__mcModrinthPackBatches[batchId]; var e = b && b.entries && b.entries[index]; return (e && e.sha512) ? String(e.sha512) : '';")
	private static native String jsMrpackEntrySha512(int batchId, int index);

	@JSBody(params = {"batchId", "index"}, script = "var b = window.__mcModrinthPackBatches && window.__mcModrinthPackBatches[batchId]; var e = b && b.entries && b.entries[index]; return (e && e.envClient) ? String(e.envClient) : '';")
	private static native String jsMrpackEntryEnvClient(int batchId, int index);

	@JSBody(params = {"batchId", "index"}, script = "var b = window.__mcModrinthPackBatches && window.__mcModrinthPackBatches[batchId]; var e = b && b.entries && b.entries[index]; return (e && e.envServer) ? String(e.envServer) : '';")
	private static native String jsMrpackEntryEnvServer(int batchId, int index);

	@JSBody(params = {"batchId", "index"}, script = "var b = window.__mcModrinthPackBatches && window.__mcModrinthPackBatches[batchId]; var e = b && b.entries && b.entries[index]; return (e && e.bytes) ? e.bytes : null;")
	private static native Int8Array jsMrpackEntryBytes(int batchId, int index);

	@JSBody(params = {"batchId", "index"}, script = "var b = window.__mcModrinthPackBatches && window.__mcModrinthPackBatches[batchId]; if (b && b.entries && b.entries[index]) { b.entries[index].bytes = null; }")
	private static native void jsReleaseMrpackEntryBytes(int batchId, int index);

	@JSBody(params = {"batchId"}, script = "if (window.__mcModrinthPackBatches) { delete window.__mcModrinthPackBatches[batchId]; }")
	private static native void jsClearMrpackBatch(int batchId);

	@JSBody(params = {"url", "size", "cb"}, script = ""
		+ "var run = function(m) {"
		+ "  if (!m) { cb(false, null); return; }"
		+ "  m.fetchThumbnailRgba(url, size)"
		+ "  .then(function(rgba) { cb(true, rgba); }, function() { cb(false, null); });"
		+ "};"
		+ "if (window.MinecraftWebModrinth) { run(window.MinecraftWebModrinth); return; }"
		+ "if (typeof window.__minecraftEnsureModrinth === 'function') {"
		+ "  window.__minecraftEnsureModrinth().then(function() { run(window.MinecraftWebModrinth); }, function() { cb(false, null); });"
		+ "  return;"
		+ "}"
		+ "cb(false, null);")
	private static native void jsFetchThumb(String url, int size, BytesCallback cb);

	@JSBody(params = {"itemsJson", "onProg", "cb"}, script = ""
		+ "var store = window.__mcModrinthDlBatches || (window.__mcModrinthDlBatches = {});"
		+ "var seq = (window.__mcModrinthDlSeq || 0) + 1;"
		+ "window.__mcModrinthDlSeq = seq;"
		+ "var items = []; try { items = JSON.parse(itemsJson || '[]'); } catch (e) {}"
		+ "var run = function(m) {"
		+ "  if (!m || typeof m.downloadFiles !== 'function') {"
		+ "    store[seq] = []; cb(seq); return;"
		+ "  }"
		+ "  m.downloadFiles(items, function(doneCount, totalCount, loaded, total) {"
		+ "    onProg(doneCount | 0, totalCount | 0, loaded | 0, total | 0);"
		+ "  }).then(function(results) {"
		+ "    store[seq] = results || [];"
		+ "    cb(seq);"
		+ "  }, function(err) {"
		+ "    var msg = String(err && err.message ? err.message : err);"
		+ "    var failArr = [];"
		+ "    for (var i = 0; i < items.length; i++) { failArr.push({ ok: false, bytes: null, error: msg }); }"
		+ "    store[seq] = failArr;"
		+ "    cb(seq);"
		+ "  });"
		+ "};"
		+ "if (window.MinecraftWebModrinth) { run(window.MinecraftWebModrinth); return; }"
		+ "if (typeof window.__minecraftEnsureModrinth === 'function') {"
		+ "  window.__minecraftEnsureModrinth().then(function() { run(window.MinecraftWebModrinth); }, function() { store[seq] = []; cb(seq); });"
		+ "  return;"
		+ "}"
		+ "store[seq] = []; cb(seq);")
	private static native void jsDownloadFilesBatch(String itemsJson, BatchProgressCallback onProg, BatchDoneCallback cb);

	@JSBody(params = {"itemsJson", "requireHash", "onProg", "cb"}, script = ""
		+ "var store = window.__mcModrinthDlBatches || (window.__mcModrinthDlBatches = {});"
		+ "var seq = (window.__mcModrinthDlSeq || 0) + 1;"
		+ "window.__mcModrinthDlSeq = seq;"
		+ "var items = []; try { items = JSON.parse(itemsJson || '[]'); } catch (e) {}"
		+ "var run = function(m) {"
		+ "  if (!m || typeof m.downloadFiles !== 'function') {"
		+ "    store[seq] = []; cb(seq); return;"
		+ "  }"
		+ "  m.downloadFiles(items, function(doneCount, totalCount, loaded, total) {"
		+ "    onProg(doneCount | 0, totalCount | 0, loaded | 0, total | 0);"
		+ "  }, { requireHash: !!requireHash, allowExternalMrpack: true }).then(function(results) {"
		+ "    store[seq] = results || [];"
		+ "    cb(seq);"
		+ "  }, function(err) {"
		+ "    var msg = String(err && err.message ? err.message : err);"
		+ "    var failArr = [];"
		+ "    for (var i = 0; i < items.length; i++) { failArr.push({ ok: false, bytes: null, error: msg }); }"
		+ "    store[seq] = failArr;"
		+ "    cb(seq);"
		+ "  });"
		+ "};"
		+ "if (window.MinecraftWebModrinth) { run(window.MinecraftWebModrinth); return; }"
		+ "if (typeof window.__minecraftEnsureModrinth === 'function') {"
		+ "  window.__minecraftEnsureModrinth().then(function() { run(window.MinecraftWebModrinth); }, function() { store[seq] = []; cb(seq); });"
		+ "  return;"
		+ "}"
		+ "store[seq] = []; cb(seq);")
	private static native void jsDownloadVerifiedBatch(String itemsJson, boolean requireHash, BatchProgressCallback onProg, BatchDoneCallback cb);

	@JSBody(params = {"batchId", "index"}, script = "var b = window.__mcModrinthDlBatches && window.__mcModrinthDlBatches[batchId]; return !!(b && b[index] && b[index].ok);")
	private static native boolean jsBatchResultOk(int batchId, int index);

	@JSBody(params = {"batchId", "index"}, script = "var b = window.__mcModrinthDlBatches && window.__mcModrinthDlBatches[batchId]; return (b && b[index] && b[index].bytes) ? b[index].bytes : null;")
	private static native Int8Array jsBatchResultBytes(int batchId, int index);

	@JSBody(params = {"batchId", "index"}, script = "var b = window.__mcModrinthDlBatches && window.__mcModrinthDlBatches[batchId]; if (b && b[index]) { b[index].bytes = null; }")
	private static native void jsReleaseBatchResultBytes(int batchId, int index);

	@JSBody(params = {"batchId", "index"}, script = "var b = window.__mcModrinthDlBatches && window.__mcModrinthDlBatches[batchId]; return (b && b[index] && b[index].error) ? String(b[index].error) : '';")
	private static native String jsBatchResultErr(int batchId, int index);

	@JSBody(params = {"batchId"}, script = "if (window.__mcModrinthDlBatches) { delete window.__mcModrinthDlBatches[batchId]; }")
	private static native void jsClearBatch(int batchId);
}
