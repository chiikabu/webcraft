// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.gui.screens.worldselection.EditWorldScreen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import net.minecraft.client.gui.screens.worldselection.WorldSelectionList;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.Component;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Int8Array;

public final class WebWorlds {
	private static final String SAVES = WebSaves.SAVES;

	private static final String LOCK = "session.lock";

	/** Optional hook registered at boot to purge persisted LOD cache when a world is deleted or recreated. */
	public static java.util.function.Consumer<String> onWorldLodPurgeHook;

	private WebWorlds() {
	}

	private static void purgeWorldLod(final String levelId) {
		java.util.function.Consumer<String> hook = onWorldLodPurgeHook;
		if (hook != null && levelId != null && !levelId.isEmpty()) {
			hook.accept(levelId);
		}
	}

	public static void install() {
		installWorldInput(WebWorlds::acceptImport, WebZipPack.MAX_ARCHIVE_BYTES);
		SelectWorldScreen.importWorldOverride = WebWorlds::importWorld;
		SelectWorldScreen.importWorldTitleOverride = Component.literal("Import World");
		SelectWorldScreen.editWorldModsOverride = WebWorlds::openExistingWorldMods;
		SelectWorldScreen.showWorldModsHook = () -> WorldModProfile.hasEligibleWorldMods() || WorldModProfile.hasAnySavedModdedWorld();
		EditWorldScreen.openWorldFolderOverride = WebWorlds::exportWorld;
		EditWorldScreen.openWorldFolderTitleOverride = Component.literal("Download World (.zip)");
		// The worlds live with the worker: until it has listed them, "no worlds" is not known, and no new one is started.
		WorldSelectionList.worldListPendingHook = () -> WebWorkerNet.savesOwnedByWorker() && !WebSavesIpc.listKnown();
		installWorldModHooks();
	}

	private static void installWorldModHooks() {
		CreateWorldScreen.openWorldModsHook = WebWorlds::openCreateWorldMods;
		CreateWorldScreen.worldModsLabelHook = screen -> {
			WorldModProfile draft = draftProfileOf(screen);
			if (!draft.isModded() && !WorldModProfile.hasEligibleWorldMods()) {
				return null;
			}
			Component label = Component.literal(draft.createButtonLabel());
			if (draft.hasModpack()) {
				return label.copy().withColor(0xFFD48BFF);
			}
			if (draft.isModded()) {
				return label.copy().withColor(0xFFFFCC44);
			}
			return label;
		};
		CreateWorldScreen.worldModsTooltipHook = screen -> {
			WorldModProfile draft = draftProfileOf(screen);
			return draft.isModded() ? Component.literal(draft.tooltipText()) : null;
		};
		CreateWorldScreen.onWorldCreatingHook = (screen, worldFolder) -> {
			purgeWorldLod(worldFolder);
			WorldModProfile draft = draftProfileOf(screen);
			WorldModProfile.saveForWorld(worldFolder, draft);
			// In split worker mode, WebWorkerLifecycle.requestOpen activates the profile after verifying
			// worker readiness and clearing any prior LAN mod session, avoiding double-apply & duplicate toasts.
			if (!WebWorkerLifecycle.hosted()) {
				WorldModProfile.setActiveWorldProfile(worldFolder);
			}
		};
		CreateWorldScreen.onRecreateInitHook = (screen, sourceWorldFolder) -> {
			WorldModProfile source = WorldModProfile.loadForWorld(sourceWorldFolder);
			screen.webWorldModsState = source != null ? source : WorldModProfile.empty();
		};

		WorldSelectionList.worldBadgeHook = levelId -> {
			restoreClientModsIfAtMenu();
			WorldModProfile profile = WorldModProfile.loadForWorld(levelId);
			if (!profile.isModded()) {
				return null;
			}
			String text = profile.badgeText();
			if (text.isEmpty()) {
				return null;
			}
			Minecraft mc = Minecraft.getInstance();
			if (mc != null && mc.font != null) {
				text = fitBadgeText(mc.font, text, 116);
			}
			return Component.literal(text).withColor(profile.hasModpack() ? 0xFFD48BFF : 0xFFFFCC44);
		};
		WorldSelectionList.worldBadgeTooltipHook = levelId -> {
			WorldModProfile profile = WorldModProfile.loadForWorld(levelId);
			return profile.isModded() ? Component.literal(profile.tooltipText()) : null;
		};
		WorldSelectionList.worldBadgeBgColorHook = levelId -> {
			WorldModProfile profile = WorldModProfile.loadForWorld(levelId);
			return profile.hasModpack() ? 0xB8281640 : 0xB8362508;
		};
		WorldSelectionList.onWorldJoinHook = levelId -> {
			if (!WebWorkerLifecycle.hosted()) {
				WorldModProfile.setActiveWorldProfile(levelId);
			}
		};
		WorldSelectionList.onWorldDeletedHook = levelId -> {
			WorldModProfile.deleteForWorld(levelId);
			purgeWorldLod(levelId);
		};
	}

	private static void restoreClientModsIfAtMenu() {
		if (!WorldModProfile.hasActiveClientModOverride() && LanServers.activeLanModSessionId() == 0L) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc != null && mc.level == null && !WebWorkerLifecycle.active()) {
			LanServers.endLanModSession(0L);
			WorldModProfile.clearActiveWorldProfile();
		}
	}

	/** Pixel-width-safe badge clamping so wide/Unicode modpack names never overflow the pill. */
	static String fitBadgeText(final net.minecraft.client.gui.Font font, final String text, final int maxPixels) {
		if (font == null || text == null || text.isEmpty() || maxPixels <= 0 || font.width(text) <= maxPixels) {
			return text == null ? "" : text;
		}
		boolean bracketed = text.startsWith("[") && text.endsWith("]") && text.length() > 2;
		String suffix = bracketed ? "...]" : "...";
		int suffixW = font.width(suffix);
		if (maxPixels <= suffixW) {
			return font.plainSubstrByWidth(text, maxPixels);
		}
		String body = bracketed ? text.substring(0, text.length() - 1) : text;
		return font.plainSubstrByWidth(body, maxPixels - suffixW) + suffix;
	}

	private static WorldModProfile draftProfileOf(final CreateWorldScreen screen) {
		if (screen != null && screen.webWorldModsState instanceof WorldModProfile profile) {
			return profile;
		}
		restoreClientModsIfAtMenu();
		WorldModProfile defaults = WorldModProfile.defaultForNewWorld();
		if (screen != null) {
			screen.webWorldModsState = defaults;
		}
		return defaults;
	}

	private static void openCreateWorldMods(final CreateWorldScreen screen) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.gui == null || screen == null) {
			return;
		}
		WorldModProfile initial = draftProfileOf(screen);
		mc.gui.setScreen(WorldModsScreen.forNewWorld(screen, initial, updated -> {
			screen.webWorldModsState = updated;
		}));
	}

	private static void openExistingWorldMods(final SelectWorldScreen screen, final net.minecraft.world.level.storage.LevelSummary summary) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.gui == null || screen == null || summary == null) {
			return;
		}
		mc.gui.setScreen(WorldModsScreen.forExistingWorld(
			screen,
			summary.getLevelId(),
			summary.getLevelName(),
			screen::reloadWorldList));
	}

	public static void importWorld() {
		clickWorldPicker();
	}

	private static void acceptImport(final String filename, final Int8Array data) {
		byte[] archive = data.copyToJavaArray();
		if (WebSaves.isSplit()) {
			watchImport(filename, archive.length);
			WebSavesIpc.request(WebSavesIpc.importRequest(filename, archive));
			return;
		}
		String problem = importArchive(filename, archive);
		if (problem != null) {
			fail(problem);
			showImportError(problem);
			return;
		}
		refreshWorldList();
	}

	public static String importArchive(final String filename, final byte[] archive) {
		String problem;
		try {
			problem = writeArchive(filename, readArchive(archive));
		} catch (IOException e) {
			problem = e.getMessage();
			if (problem == null || problem.isEmpty()) {
				problem = "Truncated world archive";
			}
		} catch (RuntimeException e) {
			problem = "Invalid world archive or corrupt world data";
		}
		if (WebSaves.isSplit() && archive != null) {
			reportImport(filename, archive.length, problem);
		}
		return problem;
	}

	/** Finish validating and converting before touching /saves in either realm. */
	static Map<String, byte[]> readArchive(final byte[] archive) throws IOException {
		if (archive == null || archive.length < 4) {
			throw new IOException("Truncated world archive");
		}
		if (archive.length > WebZipPack.MAX_ARCHIVE_BYTES) {
			throw new IOException("World archive is larger than 160 MiB");
		}
		Map<String, byte[]> entries;
		if (WebEpkPack.matches(archive)) {
			entries = WebEpkPack.unpack(archive);
		} else if (WebRarPack.matches(archive)) {
			entries = WebRarPack.unpack(archive);
		} else {
			entries = WebZipPack.unzip(archive, true);
		}
		if (entries == null) {
			throw new IOException("Unreadable, unsafe or oversized world archive. Choose a ZIP, EPK or RAR file.");
		}
		String root = levelRoot(entries.keySet());
		if (root == null) {
			throw new IOException("No level.dat found in the world archive");
		}
		CompoundTag level = WebEpkPack.readLevel(entries.get(root + "level.dat"));
		int version = level.getIntOr("DataVersion", -1);
		if (version == SharedConstants.WORLD_VERSION) {
			return entries;
		}
		if (version < 1451 && (version >= 0 || !level.contains("DataVersion"))) {
			return WebEpkPack.convert(entries, root, level);
		}
		throw new IOException("Unsupported world data version " + version + ". This client uses " + SharedConstants.WORLD_VERSION);
	}

	private static String writeArchive(String filename, Map<String, byte[]> entries) {
		String root = levelRoot(entries.keySet());
		String folder = freeFolder(folderName(filename, root), WebWorlds::exists);
		// Clear any orphaned page-realm config tombstone for this newly allocated folder name.
		WorldModProfile.deleteConfigOnly(folder);
		purgeWorldLod(folder);
		int written = 0;
		long bytes = 0;
		try {
			for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
				String relative = safeEntry(root, entry.getKey());
				if (relative == null || relative.equals(LOCK)) {
					continue;
				}
				byte[] payload = entry.getValue();
				if (WorldModProfile.FILE_NAME.equalsIgnoreCase(relative)) {
					relative = WorldModProfile.FILE_NAME;
					payload = WorldModProfile.sanitizeImportedJson(payload);
					if (payload == null) {
						continue;
					}
				}
				WebSaves.writeFile(SAVES + "/" + folder + "/" + relative, payload);
				written++;
				bytes += payload.length;
			}
		} catch (Throwable e) {
			return "could not write " + folder + ": " + e;
		}
		WorldModProfile.invalidateWorld(folder);
		System.out.println("[26.3-web] imported world " + folder + " (" + written + " files, " + bytes + " bytes)");
		WebSaves.flush();
		return null;
	}

	static void refreshWorldList() {
		restoreClientModsIfAtMenu();
		WorldModProfile.invalidateCache();
		Screen screen = currentScreen();
		if (screen instanceof SelectWorldScreen selectWorld) {
			selectWorld.reloadWorldList();
		}
	}

	static String levelRoot(final Collection<String> names) {
		String best = null;
		for (String name : names) {
			String normalized = name.replace('\\', '/');
			if (!normalized.equals("level.dat") && !normalized.endsWith("/level.dat")) {
				continue;
			}
			String prefix = normalized.substring(0, normalized.length() - "level.dat".length());
			if (best == null || prefix.length() < best.length()) {
				best = prefix;
			}
		}
		return best;
	}

	static String safeEntry(final String root, final String name) {
		String normalized = name.replace('\\', '/');
		if (!normalized.startsWith(root)) {
			return null;
		}
		String relative = normalized.substring(root.length());
		if (relative.isEmpty() || relative.startsWith("/") || relative.endsWith("/") || relative.contains("//")
			|| relative.contains(":") || relative.indexOf('\0') >= 0) {
			return null;
		}
		for (String segment : relative.split("/")) {
			if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
				return null;
			}
		}
		return relative;
	}

	static String folderName(final String filename, final String root) {
		String candidate = root.isEmpty() ? filename : root.substring(0, root.length() - 1);
		int slash = Math.max(candidate.lastIndexOf('/'), candidate.lastIndexOf('\\'));
		candidate = candidate.substring(slash + 1);
		String lower = candidate.toLowerCase(Locale.ROOT);
		if (lower.endsWith(".zip") || lower.endsWith(".epk") || lower.endsWith(".rar")) {
			candidate = candidate.substring(0, candidate.length() - 4);
		}
		StringBuilder out = new StringBuilder();
		for (int i = 0; i < candidate.length() && out.length() < 48; i++) {
			char c = candidate.charAt(i);
			out.append(c == '/' || c == '\\' || c == ':' || c == '.' || c < ' ' ? '_' : c);
		}
		String name = out.toString().trim();
		return name.isEmpty() ? "Imported World" : name;
	}

	static String freeFolder(final String name, final Predicate<String> taken) {
		if (!taken.test(name)) {
			return name;
		}
		for (int i = 1; i < 1000; i++) {
			String candidate = name + " (" + i + ")";
			if (!taken.test(candidate)) {
				return candidate;
			}
		}
		return name + " (" + System.currentTimeMillis() + ")";
	}

	private static boolean exists(final String folder) {
		return WebSaves.readFile(SAVES + "/" + folder + "/level.dat") != null;
	}

	public static void exportWorld(final String levelId) {
		if (WebSaves.isSplit()) {
			WebSavesIpc.request(WebSavesIpc.exportRequest(levelId));
			return;
		}
		byte[] zip = buildArchive(levelId);
		if (zip == null) {
			fail("nothing to export for " + levelId);
			return;
		}
		download(levelId + ".zip", zip);
	}

	public static byte[] buildArchive(final String levelId) {
		String dir = SAVES + "/" + levelId;
		Map<String, long[]> found = new TreeMap<>();
		WebSaves.walk(dir, found);
		Map<String, byte[]> entries = new LinkedHashMap<>();
		for (String path : found.keySet()) {
			if (path.endsWith("/" + LOCK)) {
				continue;
			}
			byte[] content = WebSaves.readFile(path);
			if (content != null) {
				entries.put(levelId + path.substring(dir.length()), content);
			}
		}
		if (entries.isEmpty()) {
			System.out.println("[26.3-web] nothing to export: " + dir + " is empty");
			return null;
		}
		byte[] zip = zipEntries(entries);
		if (zip != null) {
			System.out.println("[26.3-web] built archive for " + levelId + " ("
				+ entries.size() + " files, " + zip.length + " bytes)");
		}
		return zip;
	}

	public static void download(final String name, final byte[] zip) {
		byte[] payload = zip;
		if (!WebWorkerTransport.inWorker() && name != null && name.toLowerCase(Locale.ROOT).endsWith(".zip")
				&& zip != null && zip.length > 0) {
			String levelId = name.substring(0, name.length() - 4);
			if (WorldModProfile.isValidWorldFolder(levelId)) {
				WorldModProfile profile = WorldModProfile.loadForWorld(levelId);
				byte[] desired = profile.isModded() ? profile.toJson().getBytes(StandardCharsets.UTF_8) : null;
				payload = syncArchiveWithProfileBytes(levelId, zip, desired);
			}
		}
		downloadFile(name, Int8Array.copyFromJavaArray(payload));
	}

	/**
	 * Ensure an exported world {@code .zip} contains the exact authoritative {@code webcraft-world-mods.json}
	 * bytes (or omits any stale one when reset to Vanilla). Performs zero re-compression when the
	 * archive already matches {@code desiredProfileBytes}.
	 */
	public static byte[] syncArchiveWithProfileBytes(
			final String levelId, final byte[] zipBytes, final byte[] desiredProfileBytes) {
		if (zipBytes == null || zipBytes.length == 0 || !WorldModProfile.isValidWorldFolder(levelId)) {
			return zipBytes;
		}
		String expectedEntry = levelId + "/" + WorldModProfile.FILE_NAME;
		String detectedRoot = null;
		Map<String, byte[]> profileCandidates = new LinkedHashMap<>();
		try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
			ZipEntry ze;
			while ((ze = zis.getNextEntry()) != null) {
				String entryName = ze.getName().replace('\\', '/');
				if (entryName.equals("level.dat") || entryName.endsWith("/level.dat")) {
					String root = entryName.substring(0, entryName.length() - "level.dat".length());
					if (detectedRoot == null || root.length() < detectedRoot.length()) {
						detectedRoot = root;
					}
				}
				if (entryName.equalsIgnoreCase(WorldModProfile.FILE_NAME)
						|| entryName.toLowerCase(Locale.ROOT).endsWith("/" + WorldModProfile.FILE_NAME)) {
					profileCandidates.put(entryName, readZipEntryLimited(zis, 256 * 1024));
				}
			}
		} catch (Throwable e) {
			return zipBytes;
		}
		if (detectedRoot == null) {
			detectedRoot = levelId + "/";
		}

		String targetProfileEntry = detectedRoot + WorldModProfile.FILE_NAME;
		byte[] existing = null;
		boolean foundEntry = false;
		boolean hasMisplacedDuplicate = false;
		for (Map.Entry<String, byte[]> cand : profileCandidates.entrySet()) {
			String name = cand.getKey();
			if (name.equals(targetProfileEntry)) {
				foundEntry = true;
				existing = cand.getValue();
			} else if (name.equalsIgnoreCase(targetProfileEntry) || name.equalsIgnoreCase(expectedEntry)) {
				hasMisplacedDuplicate = true;
			}
		}

		boolean matches = !hasMisplacedDuplicate
			&& ((!foundEntry && desiredProfileBytes == null)
				|| (foundEntry && desiredProfileBytes != null && Arrays.equals(existing, desiredProfileBytes)));
		if (matches) {
			return zipBytes;
		}

		ByteArrayOutputStream out = new ByteArrayOutputStream(zipBytes.length + 512);
		try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes));
				ZipOutputStream zos = new ZipOutputStream(out)) {
			zos.setLevel(1);
			byte[] buf = new byte[8192];
			ZipEntry ze;
			while ((ze = zis.getNextEntry()) != null) {
				String entryName = ze.getName().replace('\\', '/');
				if (entryName.equalsIgnoreCase(expectedEntry) || entryName.equalsIgnoreCase(targetProfileEntry)) {
					continue;
				}
				zos.putNextEntry(new ZipEntry(entryName));
				if (!ze.isDirectory()) {
					int n;
					while ((n = zis.read(buf)) > 0) {
						zos.write(buf, 0, n);
					}
				}
				zos.closeEntry();
			}
			if (desiredProfileBytes != null && desiredProfileBytes.length > 0) {
				zos.putNextEntry(new ZipEntry(targetProfileEntry));
				zos.write(desiredProfileBytes);
				zos.closeEntry();
			}
		} catch (Throwable e) {
			return zipBytes;
		}
		return out.toByteArray();
	}

	private static byte[] readZipEntryLimited(final ZipInputStream zis, final int maxBytes) throws java.io.IOException {
		ByteArrayOutputStream baos = new ByteArrayOutputStream();
		byte[] buf = new byte[4096];
		int total = 0;
		int n;
		while ((n = zis.read(buf)) > 0) {
			total += n;
			if (total > maxBytes) {
				return null;
			}
			baos.write(buf, 0, n);
		}
		return baos.toByteArray();
	}

	static byte[] zipEntries(final Map<String, byte[]> entries) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(out)) {
			zip.setLevel(1);
			for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
				zip.putNextEntry(new ZipEntry(entry.getKey()));
				zip.write(entry.getValue());
				zip.closeEntry();
			}
		} catch (Throwable e) {
			System.out.println("[26.3-web] could not write zip: " + e);
			return null;
		}
		return out.toByteArray();
	}

	private static void fail(final String message) {
		System.out.println("[26.3-web] world import/export failed: " + message);
	}

	private static Screen currentScreen() {
		Minecraft minecraft = Minecraft.getInstance();
		return minecraft == null ? null : minecraft.gui.screen();
	}

	public static List<String> levelIds() {
		Map<String, long[]> found = new TreeMap<>();
		WebSaves.walk(SAVES, found);
		List<String> ids = new ArrayList<>();
		for (String path : found.keySet()) {
			if (path.endsWith("/level.dat")) {
				ids.add(path.substring(SAVES.length() + 1, path.length() - "/level.dat".length()));
			}
		}
		return ids;
	}

	public static byte[] levelDat(final String levelId) {
		return WebSaves.readFile(SAVES + "/" + levelId + "/level.dat");
	}

	public static final String[] SHADOW_FILES = {
		"data/minecraft/world_gen_settings.dat",
		"data/minecraft/game_rules.dat",
		WorldModProfile.FILE_NAME
	};

	public static byte[] levelFile(final String levelId, final String relative) {
		byte[] bytes = WebSaves.readFile(SAVES + "/" + levelId + "/" + relative);
		return bytes == null || bytes.length > (1 << 20) ? null : bytes;
	}

	private static boolean plainLevelId(final String levelId) {
		return levelId != null && !levelId.isEmpty() && !levelId.startsWith(".")
			&& levelId.indexOf('/') < 0 && levelId.indexOf('\\') < 0 && !levelId.contains("..");
	}

	public static boolean deleteLevel(final String levelId) {
		if (!plainLevelId(levelId) || levelDat(levelId) == null) {
			return false;
		}
		deleteTree(SAVES + "/" + levelId);
		WorldModProfile.deleteForWorld(levelId);
		purgeWorldLod(levelId);
		WebSaves.flush();
		return levelDat(levelId) == null;
	}

	public static boolean renameLevel(final String levelId, final String name) {
		byte[] dat = plainLevelId(levelId) ? levelDat(levelId) : null;
		if (dat == null || name == null || name.trim().isEmpty()) {
			return false;
		}
		try {
			net.minecraft.nbt.CompoundTag root = net.minecraft.nbt.NbtIo.readCompressed(
				new java.io.ByteArrayInputStream(dat), net.minecraft.nbt.NbtAccounter.unlimitedHeap());
			root.getCompoundOrEmpty("Data").putString("LevelName", name.trim());
			java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
			net.minecraft.nbt.NbtIo.writeCompressed(root, out);
			WebSaves.writeFile(SAVES + "/" + levelId + "/level.dat", out.toByteArray());
			WebSaves.flush();
			return true;
		} catch (java.io.IOException | RuntimeException e) {
			System.out.println("[26.3-web] could not rename " + levelId + ": " + e);
			return false;
		}
	}

	public static String levelName(final byte[] levelDat) {
		try {
			net.minecraft.nbt.CompoundTag root = net.minecraft.nbt.NbtIo.readCompressed(
				new java.io.ByteArrayInputStream(levelDat), net.minecraft.nbt.NbtAccounter.unlimitedHeap());
			String name = root.getCompoundOrEmpty("Data").getStringOr("LevelName", "");
			return name.isEmpty() ? null : name;
		} catch (java.io.IOException | RuntimeException e) {
			return null;
		}
	}

	public static void deleteTree(final String path) {
		if (path != null && path.startsWith(SAVES + "/")) {
			String folder = path.substring(SAVES.length() + 1);
			if (WorldModProfile.isValidWorldFolder(folder)) {
				WorldModProfile.deleteConfigOnly(folder);
			}
		}
		java.io.File file = new java.io.File(path);
		java.io.File[] children = file.listFiles();
		if (children != null) {
			for (java.io.File child : children) {
				deleteTree(child.getPath().replace('\\', '/'));
			}
		}
		file.delete();
	}

	@JSFunctor
	private interface WorldHandler extends JSObject {
		void world(String filename, Int8Array data);
	}

	@JSBody(params = {"onWorld", "maxBytes"}, script = ""
		+ "if (document.getElementById('minecraft-world-file')) { return; }"
		+ "var input = document.createElement('input');"
		+ "input.type = 'file'; input.accept = '.zip,.epk,.rar,application/zip,application/x-rar-compressed,application/vnd.rar';"
		+ "input.id = 'minecraft-world-file'; input.style.display = 'none';"
		+ "input.onchange = function() {"
		+ "  var f = input.files && input.files[0];"
		+ "  input.value = '';"
		+ "  if (!f) { return; }"
		+ "  if (f.size > maxBytes) { window.alert('World archive is larger than 160 MiB.'); return; }"
		+ "  var fr = new FileReader();"
		+ "  fr.onerror = function() { window.alert('Could not read the world archive.'); };"
		+ "  fr.onload = function() { onWorld(f.name, new Int8Array(fr.result)); };"
		+ "  fr.readAsArrayBuffer(f);"
		+ "};"
		+ "document.body.appendChild(input);")
	private static native void installWorldInput(WorldHandler onWorld, int maxBytes);

	@JSBody(params = {"message"}, script = "window.alert('World import failed. ' + message);")
	private static native void showImportError(String message);

	// SAV replies are logged by WebSavesIpc. Also surface failures on the picking page.
	@JSBody(params = {"name", "size"}, script = ""
		+ "try { var c = new BroadcastChannel('webcraft-import-' + size + '-' + name);"
		+ "  var timer = setTimeout(function() { c.close(); }, 300000);"
		+ "  c.onmessage = function(e) { clearTimeout(timer); c.close();"
		+ "    if (e.data) { window.alert('World import failed. ' + e.data); } };"
		+ "} catch (e) {}")
	private static native void watchImport(String name, int size);

	@JSBody(params = {"name", "size", "problem"}, script = ""
		+ "try { var c = new BroadcastChannel('webcraft-import-' + size + '-' + name);"
		+ "  c.postMessage(problem); c.close(); } catch (e) {}")
	private static native void reportImport(String name, int size, String problem);

	@JSBody(params = {}, script = ""
		+ "var input = document.getElementById('minecraft-world-file');"
		+ "if (!input) { console.error('[26.3-web] world file input missing'); return; }"
		+ "if (navigator.userActivation && !navigator.userActivation.isActive) {"
		+ "  console.error('[26.3-web] the browser will not open a file dialog here: no user activation');"
		+ "}"
		+ "input.click();")
	private static native void clickWorldPicker();

	@JSBody(params = {"name", "data"}, script = ""
		+ "try {"
		+ "  var blob = new Blob([data.buffer.slice(data.byteOffset, data.byteOffset + data.byteLength)],"
		+ "    {type: 'application/zip'});"
		+ "  var url = URL.createObjectURL(blob);"
		+ "  var a = document.createElement('a');"
		+ "  a.href = url; a.download = name; a.style.display = 'none';"
		+ "  document.body.appendChild(a);"
		+ "  a.click();"
		+ "  setTimeout(function() { document.body.removeChild(a); URL.revokeObjectURL(url); }, 1000);"
		+ "} catch (e) { console.error('[26.3-web] download failed', e); }")
	private static native void downloadFile(String name, Int8Array data);
}
