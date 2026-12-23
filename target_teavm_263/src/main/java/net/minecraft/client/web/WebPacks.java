// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.mojang.serialization.JsonOps;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import java.util.zip.ZipEntry;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.gui.screens.packs.PackSelectionScreen;
import net.minecraft.client.web.mods.ModrinthClient;
import net.minecraft.client.web.mods.WebMods;
import net.minecraft.server.packs.FilePackResources;
import net.minecraft.server.packs.OverlayMetadataSection;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.metadata.pack.PackMetadataSection;
import net.minecraft.server.packs.repository.PackRepository;
import org.jspecify.annotations.Nullable;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Int8Array;

public final class WebPacks {
	private static final String DIR = "/resourcepacks";
	private static final String FILE_PACK_PREFIX = "file/";
	private static final List<String> pendingInstalledPackIds = new ArrayList<>();

	private static final Map<String, Long> modified = new HashMap<>();
	private static long revision;
	private static boolean writing;
	private static java.util.function.Supplier<String> saveFailure = () -> "Check browser storage and free space.";
	private static final java.util.ArrayDeque<Runnable> queued = new java.util.ArrayDeque<>();

	private WebPacks() {
	}

	public static void install() {
		saveFailure = WebSaves::saveFailureReason;
		Options.web263PacksChanged = WebPacks::selectionChanged;
		installFileInput(WebPacks::accept, WebMods::beginBatch, WebMods::endBatch);
		PackSelectionScreen.openPackFolderOverride = WebPacks::choosePack;
		PackSelectionScreen.openPackFolderTitleOverride =
			net.minecraft.network.chat.Component.literal("Add Pack...");
		PackSelectionScreen.canBrowseModrinthOverride = WebPacks::isResourcePackDir;
		PackSelectionScreen.browseModrinthOverride = WebPacks::openModrinthBrowser;
		PackSelectionScreen.isPackRemovableOverride = WebPacks::isRemovablePack;
		PackSelectionScreen.removePackOverride = WebPacks::removePack;
		PackSelectionScreen.drainPendingInstalledPacksOverride = WebPacks::drainPendingInstalledPacks;
		WebWorlds.install();
		CreditsScreen.install();
		net.minecraft.client.web.shaderpack.ShaderPacks.install();
		WebMods.install();
		net.minecraft.client.gui.screens.TitleScreen.modsScreen = net.minecraft.client.web.mods.ModsScreen::create;
		net.minecraft.client.gui.screens.PauseScreen.modsScreen = net.minecraft.client.web.mods.ModsScreen::create;
	}

	public static void choosePack() {
		clickPicker();
	}

	public static boolean isResourcePackDir(final @Nullable Path dir) {
		if (dir == null) {
			return false;
		}
		String p = dir.toString().replace('\\', '/');
		while (p.length() > 1 && p.endsWith("/")) {
			p = p.substring(0, p.length() - 1);
		}
		return DIR.equals(p);
	}

	public static void openModrinthBrowser(final PackSelectionScreen parent) {
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null || parent == null || !isResourcePackDir(parent.packDir())) {
			return;
		}
		pendingInstalledPackIds.clear();
		minecraft.gui.setScreen(new ModrinthResourcePackScreen(parent));
	}

	public static List<String> drainPendingInstalledPacks() {
		if (pendingInstalledPackIds.isEmpty()) {
			return Collections.emptyList();
		}
		List<String> copy = new ArrayList<>(pendingInstalledPackIds);
		pendingInstalledPackIds.clear();
		return copy;
	}

	/** List user-stored resource pack filenames under {@code /resourcepacks} (excluding internal mod asset packs). */
	public static List<String> listResourcePacks() {
		File dir = new File(DIR);
		String[] names = dir.list();
		if (names == null || names.length == 0) {
			return Collections.emptyList();
		}
		List<String> out = new ArrayList<>(names.length);
		for (String n : names) {
			if (n == null || n.isEmpty() || n.startsWith("__mcweb_mod_")) {
				continue;
			}
			out.add(n);
		}
		Collections.sort(out, String.CASE_INSENSITIVE_ORDER);
		return out;
	}

	/** True when {@code filename} under {@code /resourcepacks} is currently selected in the resource pack repository. */
	public static boolean isResourcePackSelected(final @Nullable String filename) {
		if (filename == null || filename.isEmpty()) {
			return false;
		}
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null || minecraft.getResourcePackRepository() == null) {
			return false;
		}
		String want = FILE_PACK_PREFIX + filename;
		for (String id : minecraft.getResourcePackRepository().getSelectedIds()) {
			if (want.equals(id) || want.equalsIgnoreCase(id)) {
				return true;
			}
		}
		return false;
	}

	@Nullable
	private static String removableFileName(final @Nullable String packId) {
		if (packId == null || !packId.startsWith(FILE_PACK_PREFIX)) {
			return null;
		}
		String rel = packId.substring(FILE_PACK_PREFIX.length());
		if (rel.isEmpty() || ".".equals(rel) || "..".equals(rel)
				|| rel.indexOf('/') >= 0 || rel.indexOf('\\') >= 0
				|| rel.startsWith("__mcweb_mod_")) {
			return null;
		}
		return rel;
	}

	/** True when {@code packId} refers to a user-added file or folder inside {@code packDir} that can be deleted. */
	public static boolean isRemovablePack(final @Nullable Path packDir, final @Nullable String packId) {
		if (packDir == null) {
			return false;
		}
		String rel = removableFileName(packId);
		if (rel == null) {
			return false;
		}
		File target = new File(packDir.toFile(), rel);
		return target.exists();
	}

	/** Delete a user-added resource/data pack from {@code packDir} (mirrored to IndexedDB) and forget Modrinth tracking. */
	public static boolean removePack(final @Nullable Path packDir, final @Nullable String packId) {
		if (!isRemovablePack(packDir, packId)) {
			return false;
		}
		String rel = removableFileName(packId);
		if (rel == null) {
			return false;
		}
		if (isResourcePackDir(packDir)) return removeResourcePack(rel, false);
		if (deleteRecursive(new File(packDir.toFile(), rel))) return true;
		toast("Could not remove pack", rel);
		return false;
	}

	public static boolean removeResourcePack(final @Nullable String filename, final boolean reloadRepository) {
		String id = FILE_PACK_PREFIX + filename;
		if (filename == null || removableFileName(id) == null) return false;
		if (writing) {
			toast("Still saving packs", "Please try removing " + filename + " again.");
			return false;
		}
		File target = new File(DIR, filename);
		if (!target.exists()) return false;
		Minecraft mc = Minecraft.getInstance();
		PackRepository repo = mc.getResourcePackRepository();
		List<String> before = List.copyOf(repo.getSelectedIds());
		byte[] previous = target.isFile() ? WebSaves.readFile(target.getPath()) : null;
		if ((target.isFile() && previous == null) || !deleteRecursive(target)) {
			toast("Could not remove pack", filename);
			return false;
		}
		writing = true;
		persist(ok -> {
			try {
				if (!ok) {
					String reason = saveFailure.get();
					if (previous != null) {
						String error = restore(repo, before, target, previous, null, null);
						PackSelectionScreen screen = openPackScreen();
						if (screen != null && isResourcePackDir(screen.packDir())) {
							if (before.contains(id)) pendingInstalledPackIds.add(id);
							screen.reload();
						}
						toast("Could not save pack removal", error == null ? reason : error);
					} else {
						toast("Could not save pack removal", reason);
					}
					return;
				}
				pendingInstalledPackIds.remove(id);
				modified.remove(id);
				capabilities.remove(id);
				ModrinthClient.forgetInstalled("", filename);
				if (reloadRepository) {
					repo.reload();
					if (before.contains(id)) mc.options.updateResourcePacks(repo);
				}
			} finally {
				nextWrite();
			}
		});
		return true;
	}

	private static void persist(Consumer<Boolean> done) {
		boolean[] delivered = {false};
		try {
			WebSaves.flushFinal(true, ok -> {
				delivered[0] = true;
				done.accept(ok);
			});
		} catch (RuntimeException failure) {
			if (delivered[0]) throw failure;
			done.accept(false);
		}
	}

	private static void nextWrite() {
		writing = false;
		if (!queued.isEmpty()) queued.removeFirst().run();
	}

	private static boolean deleteRecursive(final File file) {
		if (file == null || !file.exists()) {
			return false;
		}
		if (file.isDirectory()) {
			File[] children = file.listFiles();
			if (children != null) {
				for (File child : children) {
					deleteRecursive(child);
				}
			}
		}
		return file.delete();
	}

	public static boolean enableResourcePack(String file) {
		String id = FILE_PACK_PREFIX + file;
		if (removableFileName(id) == null) return false;
		Minecraft mc = Minecraft.getInstance();
		PackRepository repo = mc.getResourcePackRepository();
		if (!repo.getSelectedIds().contains(id)) {
			repo.reload();
			if (!repo.addPack(id) || !repo.getSelectedIds().contains(id)) return false;
			if (!pendingInstalledPackIds.contains(id)) pendingInstalledPackIds.add(id);
			mc.options.updateResourcePacks(repo);
		}
		return true;
	}

	public static boolean needsEntityFeatures(String file) {
		String id = FILE_PACK_PREFIX + file;
		if (removableFileName(id) == null) return false;
		Capabilities features = capabilities.get(id);
		if (features == null) {
			try {
				features = inspect(WebSaves.readFile(DIR + "/" + file), PackType.CLIENT_RESOURCES, false);
				capabilities.put(id, features);
			} catch (IOException | RuntimeException ignored) {
				return false;
			}
		}
		return features.needsFeatures();
	}

	/** A null error is delivered only after discovery, selection and durable storage succeed. */
	public static void installResourcePack(String filename, byte[] bytes, @Nullable String supersede,
			BiConsumer<@Nullable String, Capabilities> done) {
		installZip(sanitizeFilename(filename), bytes, supersede, null, done);
	}

	private static void installZip(String name, byte[] bytes, @Nullable String supersede,
			@Nullable PackSelectionScreen screen, BiConsumer<@Nullable String, Capabilities> done) {
		if (writing) {
			queued.addLast(() -> installZip(name, bytes, supersede, screen, done));
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		String id = FILE_PACK_PREFIX + name;
		if (mc == null || mc.getResourcePackRepository() == null || removableFileName(id) == null) {
			done.accept("Cannot install pack " + name, NONE);
			return;
		}
		Capabilities features;
		try {
			features = inspect(bytes);
		} catch (IOException | RuntimeException invalid) {
			done.accept(invalid.getMessage() == null ? "Invalid resource pack" : invalid.getMessage(), NONE);
			return;
		}
		PackRepository repo = mc.getResourcePackRepository();
		List<String> before = List.copyOf(repo.getSelectedIds());
		String oldId = FILE_PACK_PREFIX + supersede;
		int index = supersede == null || removableFileName(oldId) == null ? -1 : before.indexOf(oldId);
		List<String> selected = new ArrayList<>(before);
		File target = new File(DIR, name);
		File old = supersede != null && !name.equals(supersede) && removableFileName(oldId) != null
			? new File(DIR, supersede) : null;
		if (target.isDirectory() || (old != null && (target.exists() || old.isDirectory()))) {
			done.accept("Another pack already uses " + name, NONE);
			return;
		}
		byte[] previous = target.exists() ? WebSaves.readFile(target.getPath()) : null;
		byte[] replaced = old != null && old.exists() ? WebSaves.readFile(old.getPath()) : null;
		if ((target.exists() && previous == null) || (old != null && old.exists() && replaced == null)) {
			done.accept("Could not back up the previous resource pack", NONE);
			return;
		}
		if (index >= 0) selected.set(index, id);
		else if (screen == null && !selected.contains(id)) selected.add(id);
		writing = true;
		try {
			WebSaves.mkdirs(DIR);
			WebSaves.writeFile(target.getPath(), bytes);
			if (replaced != null && !old.delete()) throw new IOException("Could not replace " + supersede);
			repo.reload();
			if (!repo.getAvailableIds().contains(id)) throw new IOException("Pack discovery failed for " + name);
			repo.setSelected(selected);
			if (!List.copyOf(repo.getSelectedIds()).equals(selected)) throw new IOException("Pack selection failed for " + name);
		} catch (Throwable failure) {
			String rollback = restore(repo, before, target, previous, old, replaced);
			nextWrite();
			done.accept("Install failed: " + failure.getMessage() + (rollback == null ? "" : ". " + rollback), NONE);
			return;
		}
		persist(ok -> {
			try {
				if (!ok) {
					String reason = saveFailure.get();
					String rollback = restore(repo, before, target, previous, old, replaced);
					done.accept("IndexedDB could not save " + name + ". " + reason + (rollback == null ? "" : " " + rollback), NONE);
					return;
				}
				if (old != null) {
					pendingInstalledPackIds.remove(oldId);
					modified.remove(oldId);
					capabilities.remove(oldId);
				}
				capabilities.put(id, features);
				modified.put(id, ++revision);
				if (screen != null && screen == openPackScreen()) {
					screen.reload();
				} else {
					if (!pendingInstalledPackIds.contains(id)) pendingInstalledPackIds.add(id);
					mc.options.updateResourcePacks(repo);
				}
				ModrinthClient.bumpInstallRevision();
				done.accept(null, features);
			} finally {
				nextWrite();
			}
		});
	}

	private static @Nullable String restore(PackRepository repo, List<String> before, File target,
			byte @Nullable [] previous, @Nullable File old, byte @Nullable [] replaced) {
		try {
			if (replaced != null) WebSaves.writeFile(old.getPath(), replaced);
			if (previous != null) WebSaves.writeFile(target.getPath(), previous);
			else if (target.exists() && !target.delete()) throw new IOException("Cannot delete incomplete ZIP");
			repo.reload();
			repo.setSelected(before);
			WebSaves.flush();
			if (!List.copyOf(repo.getSelectedIds()).equals(before)) return "Could not restore pack selection";
			return null;
		} catch (Throwable failure) {
			return "Rollback failed: " + failure.getMessage();
		}
	}

	private static boolean selectionChanged(List<String> before, List<String> selected) {
		boolean changed = false;
		boolean needsFeatures = false;
		for (String id : selected) {
			String name = removableFileName(id);
			if (name == null) continue;
			boolean updated = modified.remove(id) != null;
			changed |= updated;
			if (updated || !before.contains(id)) {
				needsFeatures |= needsEntityFeatures(name);
			}
		}
		if (needsFeatures && !ModrinthClient.isInstallInProgress()) notifyLocalFeatures();
		return changed;
	}

	private static void notifyLocalFeatures() {
		ModrinthClient.enableEntityFeatures();
		if (!ModrinthClient.entityFeaturesRunning()) {
			toast("Custom Entity Models / Fresh Animations", ModrinthClient.entityFeatureNotice());
		}
	}

	private static void accept(final String filename, final Int8Array data) {
		byte[] bytes = data.copyToJavaArray();
		if (WebMods.looksLikeMod(filename, bytes)) {
			WebMods.acceptLocal(filename, bytes);
			return;
		}
		String name = sanitizeFilename(filename);
		PackSelectionScreen screen = openPackScreen();
		if (screen != null && !isResourcePackDir(screen.packDir())) {
			try {
				inspect(bytes, PackType.SERVER_DATA, true);
				String dir = screen.packDir().toString();
				WebSaves.mkdirs(dir);
				WebSaves.writeFile(dir + "/" + name, bytes);
				screen.reload();
			} catch (IOException | RuntimeException failure) {
				toast("Could not add " + name, String.valueOf(failure.getMessage()));
			}
			return;
		}
		installZip(name, bytes, null, screen, (error, features) -> {
			if (SHADER_PACK.equals(error)) {
				net.minecraft.client.web.shaderpack.ShaderPacks.accept(filename, bytes, (problem, stored) -> {
					if (problem != null) return;
					ModrinthClient.bumpInstallRevision();
					toast("Added shader pack " + stored, "Turn it on in Options > Video Settings > Shader Packs.");
				});
			} else if (error != null) {
				toast("Could not add " + filename, error);
			} else {
				ModrinthClient.forgetInstalled("", name);
				if (screen != null && features.needsFeatures()) notifyLocalFeatures();
			}
		});
	}

	private static void toast(final String title, final String message) {
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null) {
			return;
		}
		net.minecraft.client.gui.components.toasts.SystemToast.addOrUpdate(
			minecraft.gui.toastManager(),
			net.minecraft.client.gui.components.toasts.SystemToast.SystemToastId.PACK_LOAD_FAILURE,
			net.minecraft.network.chat.Component.literal(title),
			net.minecraft.network.chat.Component.literal(message));
	}

	private static final String SHADER_PACK = "This is an OptiFine/Iris shader pack. Add it in Video Settings > Shader Packs.";

	public record Capabilities(boolean needsEmf, boolean needsEtf) {
		public boolean needsFeatures() {
			return needsEmf || needsEtf;
		}
	}

	private static final Capabilities NONE = new Capabilities(false, false);
	private static final Map<String, Capabilities> capabilities = new HashMap<>();

	private static Capabilities detect(Iterable<String> names, String prefix, List<String> overlays) {
		boolean cem = false, etf = false;
		for (String name : names) {
			if (!name.startsWith(prefix)) continue;
			String path = name.substring(prefix.length());
			int slash = path.indexOf('/');
			if (slash > 0 && overlays.contains(path.substring(0, slash))) path = path.substring(slash + 1);
			if (!path.startsWith("assets/")) continue;
			int ns = path.indexOf('/', 7);
			if (ns <= 7) continue;
			path = path.substring(ns + 1);
			cem |= path.startsWith("optifine/cem/") && (path.endsWith(".jem") || path.endsWith(".jpm"));
			etf |= path.startsWith("optifine/random/entity/") || path.equals("optifine/emissive.properties")
				|| (path.startsWith("textures/entity/") && path.endsWith("_e.png"));
			if (cem && etf) break;
		}
		return new Capabilities(cem, etf);
	}

	public static Capabilities inspect(byte[] zip) throws IOException {
		return inspect(zip, PackType.CLIENT_RESOURCES, true);
	}

	private static Capabilities inspect(byte[] zip, PackType type, boolean verifyAll) throws IOException {
		Map<String, Integer> entries = directory(zip);
		String root = FilePackResources.findRootPrefix(entries.keySet());
		if (root == null) {
			if (net.minecraft.client.web.shaderpack.ShaderPack.findRoot(entries.keySet()) != null) {
				throw new IOException(SHADER_PACK);
			}
			if (entries.containsKey("manifest.json")) throw new IOException("Bedrock packs are unsupported.");
			if (entries.containsKey("fabric.mod.json") || entries.containsKey("META-INF/mods.toml")) {
				throw new IOException("This is a mod, not a pack.");
			}
			if (entries.keySet().stream().anyMatch(name -> name.endsWith(".class"))) {
				throw new IOException("This is a mod, not a pack.");
			}
			throw new IOException("Expected one unambiguous pack.mcmeta in the ZIP.");
		}
		String prefix = root.isEmpty() ? "" : root + "/";
		String metadata = prefix + "pack.mcmeta";
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		byte[] scratch = new byte[32768];
		checkEntry(zip, entries.get(metadata), scratch, bytes);
		List<String> overlays;
		try (JsonReader reader = new JsonReader(new StringReader(bytes.toString(StandardCharsets.UTF_8)))) {
			reader.setStrictness(Strictness.STRICT);
			JsonObject json = JsonParser.parseReader(reader).getAsJsonObject();
			if (reader.peek() != JsonToken.END_DOCUMENT || !json.has("pack") || !json.get("pack").isJsonObject()) {
				throw new IOException("Invalid pack.mcmeta pack section");
			}
			PackMetadataSection.forPackType(type).codec().parse(JsonOps.INSTANCE, json.get("pack")).getOrThrow();
			overlays = json.has("overlays")
				? OverlayMetadataSection.codecForPackType(type).parse(JsonOps.INSTANCE, json.get("overlays"))
					.getOrThrow().overlaysForVersion(SharedConstants.getCurrentVersion().packVersion(type))
				: List.of();
		} catch (RuntimeException malformed) {
			throw new IOException("Invalid pack.mcmeta: " + malformed.getMessage(), malformed);
		}
		if (verifyAll) {
			for (var entry : entries.entrySet()) {
				if (!entry.getKey().equals(metadata)) checkEntry(zip, entry.getValue(), scratch, null);
			}
		}
		return detect(entries.keySet(), prefix, overlays);
	}

	// Match the browser ZipFile reader's central-directory offsets. A streaming ZIP
	// read alone would also accept missing directories and stale central records.
	private static Map<String, Integer> directory(byte[] zip) throws IOException {
		if (zip == null) throw new IOException("Missing ZIP data");
		int end = zip.length - 22;
		int stop = Math.max(0, end - 65535);
		while (end >= stop && (u32(zip, end) != 0x06054b50L || end + 22 + u16(zip, end + 20) != zip.length)) end--;
		if (end < stop) throw new IOException("Missing ZIP directory");
		int count = u16(zip, end + 10);
		long start = u32(zip, end + 16);
		if (count == 0 || count == 65535 || u32(zip, end + 4) != 0 || count != u16(zip, end + 8)
				|| start + u32(zip, end + 12) != end) throw new IOException("Invalid or unsupported ZIP directory");
		Map<String, Integer> entries = new LinkedHashMap<>();
		int at = (int)start;
		long total = 0;
		for (int i = 0; i < count; i++) {
			if (at > end - 46 || u32(zip, at) != 0x02014b50L) throw new IOException("Invalid ZIP entry");
			int length = u16(zip, at + 28);
			long next = at + 46L + length + u16(zip, at + 30) + u16(zip, at + 32);
			int method = u16(zip, at + 10);
			if (method != ZipEntry.STORED && method != ZipEntry.DEFLATED) {
				throw new IOException("Unsupported ZIP compression method " + method);
			}
			if ((u16(zip, at + 8) & 1) != 0) throw new IOException("Encrypted ZIP files are unsupported");
			long offset = u32(zip, at + 42);
			int local = (int)offset;
			if (next > end || length == 0 || offset + 30 + length > start || u32(zip, local) != 0x04034b50L
					|| u16(zip, local + 6) != u16(zip, at + 8) || u16(zip, local + 8) != method
					|| u16(zip, local + 26) != length || offset + 30 + length + u16(zip, local + 28) + u32(zip, at + 20) > start) {
				throw new IOException("Invalid ZIP local header");
			}
			for (int k = 0; k < length; k++) {
				if (zip[local + 30 + k] != zip[at + 46 + k]) throw new IOException("Inconsistent ZIP paths");
			}
			if ((u16(zip, at + 8) & 8) == 0 && (u32(zip, local + 14) != u32(zip, at + 16)
					|| u32(zip, local + 18) != u32(zip, at + 20) || u32(zip, local + 22) != u32(zip, at + 24))) {
				throw new IOException("Inconsistent ZIP sizes or CRC");
			}
			String name = new String(zip, at + 46, length, StandardCharsets.UTF_8).replace('\\', '/');
			if (name.startsWith("/") || name.contains("//") || name.indexOf('\0') >= 0
					|| ("/" + name + "/").contains("/../") || entries.put(name, at) != null) {
				throw new IOException("Unsafe or duplicate ZIP path");
			}
			total += u32(zip, at + 24);
			if (total > 1024L * 1024 * 1024) throw new IOException("Expanded pack exceeds 1 GiB");
			at = (int)next;
		}
		if (at != end) throw new IOException("Inconsistent ZIP directory length");
		return entries;
	}

	private static void checkEntry(byte[] zip, int at, byte[] scratch, @Nullable ByteArrayOutputStream metadata) throws IOException {
		int local = (int)u32(zip, at + 42);
		int data = local + 30 + u16(zip, local + 26) + u16(zip, local + 28);
		int compressed = (int)u32(zip, at + 20);
		int size = (int)u32(zip, at + 24);
		if (metadata != null && size > 4 * 1024 * 1024) throw new IOException("pack.mcmeta exceeds 4 MiB");
		CRC32 crc = new CRC32();
		if (u16(zip, at + 10) == ZipEntry.STORED) {
			if (size != compressed) throw new IOException("Invalid stored ZIP length");
			crc.update(zip, data, size);
			if (metadata != null) metadata.write(zip, data, size);
		} else {
			Inflater inflater = new Inflater(true);
			try {
				inflater.setInput(zip, data, compressed);
				boolean padded = false;
				int remaining = size;
				while (!inflater.finished()) {
					int n = inflater.inflate(scratch);
					if (n == 0 && !inflater.finished()) {
						// Raw DEFLATE may need a final zero byte, as in TeaVM's TZipFile.
						if (padded || !inflater.needsInput()) throw new IOException("Truncated ZIP entry");
						inflater.setInput(new byte[1]);
						padded = true;
						continue;
					}
					if ((remaining -= n) < 0) throw new IOException("Expanded ZIP size mismatch");
					crc.update(scratch, 0, n);
					if (metadata != null) metadata.write(scratch, 0, n);
				}
				if (remaining != 0 || (!padded && inflater.getRemaining() != 0)) throw new IOException("Bad ZIP length");
			} catch (DataFormatException bad) {
				throw new IOException("Corrupt ZIP data", bad);
			} finally {
				inflater.end();
			}
		}
		if (crc.getValue() != u32(zip, at + 16)) throw new IOException("ZIP checksum mismatch");
	}

	private static int u16(final byte[] b, final int at) {
		return (b[at] & 0xFF) | (b[at + 1] & 0xFF) << 8;
	}

	private static long u32(final byte[] b, final int at) {
		return (u16(b, at) | (long) u16(b, at + 2) << 16) & 0xFFFFFFFFL;
	}

	private static PackSelectionScreen openPackScreen() {
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null) {
			return null;
		}
		return minecraft.gui.screen() instanceof PackSelectionScreen screen
			? screen : null;
	}

	public static String sanitizeFilename(final @Nullable String filename) {
		if (filename == null || filename.isEmpty()) {
			return "pack.zip";
		}
		StringBuilder out = new StringBuilder();
		for (int i = 0; i < filename.length(); i++) {
			char c = filename.charAt(i);
			out.append(c == '/' || c == '\\' || c == ':' || c < ' ' ? '_' : c);
		}
		String name = out.toString().trim();
		if (name.isEmpty() || ".".equals(name) || "..".equals(name)) {
			name = "pack";
		}
		return name.toLowerCase(Locale.ROOT).endsWith(".zip") ? name : name + ".zip";
	}

	@JSFunctor
	private interface PackHandler extends JSObject {
		void pack(String filename, Int8Array data);
	}

	@JSFunctor
	private interface BatchHook extends JSObject {
		void run();
	}

	@JSBody(params = {"onPack", "onBatchStart", "onBatchEnd"}, script = ""
		+ "if (document.getElementById('minecraft-pack-file')) { return; }"
		+ "var input = document.createElement('input');"
		+ "input.type = 'file'; input.accept = '.zip,application/zip';"
		+ "input.id = 'minecraft-pack-file'; input.style.display = 'none';"
		+ "input.onchange = function() {"
		+ "  var f = input.files && input.files[0];"
		+ "  input.value = '';"
		+ "  if (!f) { return; }"
		+ "  var fr = new FileReader();"
		+ "  fr.onload = function() { onPack(f.name, new Int8Array(fr.result)); };"
		+ "  fr.readAsArrayBuffer(f);"
		+ "};"
		+ "document.body.appendChild(input);"
		+ "document.addEventListener('dragover', function(e) { e.preventDefault(); });"
		+ "document.addEventListener('drop', function(e) {"
		+ "  e.preventDefault();"
		+ "  var files = e.dataTransfer && e.dataTransfer.files;"
		+ "  if (!files || !files.length) { return; }"
		+ "  if (files.length === 1) {"
		+ "    var single = files[0];"
		+ "    var sfr = new FileReader();"
		+ "    sfr.onload = function() { onPack(single.name, new Int8Array(sfr.result)); };"
		+ "    sfr.readAsArrayBuffer(single);"
		+ "    return;"
		+ "  }"
		+ "  var loaded = new Array(files.length);"
		+ "  var remaining = files.length;"
		+ "  var finish = function() {"
		+ "    if (--remaining > 0) { return; }"
		+ "    onBatchStart();"
		+ "    try {"
		+ "      for (var j = 0; j < loaded.length; j++) {"
		+ "        if (loaded[j]) { onPack(loaded[j].name, loaded[j].data); }"
		+ "      }"
		+ "    } finally { onBatchEnd(); }"
		+ "  };"
		+ "  function readOne(idx, f) {"
		+ "    var fr = new FileReader();"
		+ "    fr.onload = function() { loaded[idx] = { name: f.name, data: new Int8Array(fr.result) }; finish(); };"
		+ "    fr.onerror = finish;"
		+ "    fr.readAsArrayBuffer(f);"
		+ "  }"
		+ "  for (var i = 0; i < files.length; i++) { readOne(i, files[i]); }"
		+ "});")
	private static native void installFileInput(PackHandler onPack, BatchHook onBatchStart, BatchHook onBatchEnd);

	@JSBody(params = {}, script = ""
		+ "var input = document.getElementById('minecraft-pack-file');"
		+ "if (!input) { console.error('[26.3-web] pack file input missing'); return; }"
		+ "if (navigator.userActivation && !navigator.userActivation.isActive) {"
		+ "  console.error('[26.3-web] the browser will not open a file dialog here: no user activation');"
		+ "}"
		+ "input.click();")
	private static native void clickPicker();
}
