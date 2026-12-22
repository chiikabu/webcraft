// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionsStorage;
import net.minecraft.client.web.mods.WebMods;
import org.jspecify.annotations.Nullable;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Int8Array;

/** A portable offline profile. Only explicitly named storage keys and files cross the archive boundary. */
final class WebProfilePack {
	private static final String MANIFEST = "webcraft-profile.json";
	private static final String TYPE = "webcraft-profile";
	private static final String CONFIG = "config/";
	private static final String MODS = "config/mods/";
	private static final String STATE = MODS + "state.txt";
	private static final String MODPACKS = MODS + "modpacks.json";
	private static final String SHADER = "minecraft.shaderpack.selected";
	private static final String INSTALLED = "minecraft_web:modrinth.installed";
	private static final String META = "minecraft_web:modrinth.meta";
	private static final String INVALID = "Not a valid Webcraft profile .epk file.";
	private static final String WORLD = "This .epk is a world save — import it in Singleplayer > Import World.";
	private static final int MIB = 1024 * 1024;
	private static final int MAX_ARCHIVE = 512 * MIB;
	private static final int MAX_ENTRY = 128 * MIB;
	private static final int MAX_MODS = 480 * MIB;
	private static final int MAX_CONFIG = 8 * MIB;
	private static final int MAX_CONFIGS = 64 * MIB;
	private static final int MAX_SKIN = 4 * MIB;
	private static final String[] SENSITIVE = {
		"auth-vault", "auth_vault", "webcraft_vault", "ms_token", "microsoft_token", "launcher_accounts",
		"relay_auth", "oauth", "refresh_token", "access_token", "credentials", ".token", "session_token",
		"relay_token", "accesstoken", "refreshtoken", "sessiontoken", "authvault", "webcraftvault",
		"relaytoken", "relayauth", "microsofttoken", "mstoken", "launcheraccounts"
	};

	private WebProfilePack() {
	}

	record ExportResult(boolean ok, String message, String filename, int modCount, int configCount, int totalBytes) {}
	record ImportResult(boolean ok, String message, int modsImported, int configsImported, boolean needsReload) {}

	static boolean isSensitivePath(String path) {
		String lower = path.toLowerCase(Locale.ROOT);
		String normalized = lower.replace('-', '_');
		for (String part : SENSITIVE) {
			if (lower.contains(part) || normalized.contains(part)) return true;
		}
		return false;
	}

	static String sanitizeFilenameStem(String name) {
		String stem = name.trim().replaceAll("[^A-Za-z0-9_-]", "_");
		return stem.isEmpty() ? "Player" : stem.substring(0, Math.min(stem.length(), 64));
	}

	private static boolean safePath(String path) {
		if (path.isEmpty() || path.endsWith("/") || path.indexOf('\\') >= 0 || isSensitivePath(path)
				|| ("/" + path + "/").contains("/./")) return false;
		for (int i = 0; i < path.length(); i++) {
			if (path.charAt(i) < ' ' || path.charAt(i) == 127) return false;
		}
		try {
			WebZipPack.worldPath(path);
			return true;
		} catch (IOException unsafe) {
			return false;
		}
	}

	static @Nullable String normalizeConfigRelativePath(String relative) {
		if (!safePath(relative)) return null;
		String path = "/" + relative.toLowerCase(Locale.ROOT) + "/";
		if (path.contains("/mods/") || path.contains("/shaderpacks/") || path.contains("/world-mods/")
				|| path.contains("/weblod/")) return null;
		return relative;
	}

	private static boolean isModFile(String name) {
		if (name.indexOf('/') >= 0 || !safePath(name)) return false;
		String lower = name.toLowerCase(Locale.ROOT);
		return lower.endsWith(".jar") || lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".zip");
	}

	static Set<String> parseDisabledMods(@Nullable byte[] state) {
		Set<String> disabled = new HashSet<>();
		if (state == null) return disabled;
		// Avoid allocating an array of every line in an untrusted state file.
		String text = new String(state, StandardCharsets.UTF_8);
		for (int start = 0; start < text.length() && disabled.size() < WebZipPack.MAX_ENTRIES;) {
			int end = text.indexOf('\n', start);
			if (end < 0) end = text.length();
			String line = text.substring(start, end).trim();
			if (line.startsWith("disabled=")) {
				String name = line.substring("disabled=".length()).trim();
				if (isModFile(name)) disabled.add(name);
			}
			start = end + 1;
		}
		return disabled;
	}

	/** Both the VFS collector and the untrusted archive reader use this allowlist and the same quotas. */
	static final class Profile {
		final String username;
		final int skinIndex;
		final boolean slim;
		final @Nullable String selectedShaderPack;
		final @Nullable String modrinthInstalled;
		final @Nullable String modrinthMeta;
		private final Map<String, byte[]> files = new LinkedHashMap<>();
		private int modCount;
		private int configCount;
		private long modBytes;
		private long configBytes;
		private long totalBytes;

		Profile(String username, int skinIndex, boolean slim, @Nullable String selectedShaderPack,
				@Nullable String modrinthInstalled, @Nullable String modrinthMeta) {
			this.username = username;
			this.skinIndex = skinIndex;
			this.slim = slim;
			this.selectedShaderPack = selectedShaderPack == null || selectedShaderPack.isEmpty()
				|| (selectedShaderPack.indexOf('/') < 0 && safePath(selectedShaderPack)) ? selectedShaderPack : null;
			this.modrinthInstalled = modrinthInstalled;
			this.modrinthMeta = modrinthMeta;
		}

		@Nullable byte[] file(String path) {
			return files.get(path);
		}

		private boolean accepts(String path, long size) throws IOException {
			if (path.startsWith(MODS)) {
				if (path.equals(STATE) || path.equals(MODPACKS)) {
					if (size > MAX_CONFIG) throw new IOException("Mod settings exceed 8 MiB.");
				} else {
					if (!isModFile(path.substring(MODS.length()))) return false;
					if (modBytes + size > MAX_MODS) throw new IOException("Profile mods exceed 480 MiB.");
				}
			} else if (path.startsWith(CONFIG)) {
				if (normalizeConfigRelativePath(path.substring(CONFIG.length())) == null) return false;
				if (size > MAX_CONFIG || configBytes + size > MAX_CONFIGS) throw new IOException("Profile config limit exceeded.");
			} else if (!path.equals("skin.png") && !path.equals("options.txt") && !path.equals("servers.dat")) {
				return false;
			}
			if (size < 0 || size > MAX_ENTRY || totalBytes + size > MAX_ARCHIVE) throw new IOException("Profile is too large.");
			if (files.size() >= WebZipPack.MAX_ENTRIES - 2) throw new IOException("Too many profile files.");
			if (path.getBytes(StandardCharsets.UTF_8).length > 255) throw new IOException("Profile file path exceeds 255 bytes.");
			return true;
		}

		void add(String path, byte[] data) throws IOException {
			if (!accepts(path, data.length)) return;
			if (path.equals("skin.png") && (data.length < 4 || data.length > MAX_SKIN || (data[0] & 255) != 0x89
					|| data[1] != 'P' || data[2] != 'N' || data[3] != 'G')) throw new IOException("Invalid profile skin.");
			if (files.putIfAbsent(path, data) != null) throw new IOException("Duplicate profile file.");
			totalBytes += data.length;
			if (path.equals(STATE) || path.equals(MODPACKS)) return;
			if (path.startsWith(MODS)) {
				modBytes += data.length;
				modCount++;
			} else if (path.startsWith(CONFIG)) {
				configBytes += data.length;
				configCount++;
			}
		}
	}

	private static void optional(JsonObject json, String key, @Nullable String value) {
		if (value != null && !value.isEmpty()) json.addProperty(key, value);
	}

	static byte[] buildArchive(String downloadName, String version, Profile profile) throws IOException {
		JsonObject json = new JsonObject();
		json.addProperty("schemaVersion", 1);
		json.addProperty("type", TYPE);
		json.addProperty("webcraftVersion", version);
		json.addProperty("exportedAt", System.currentTimeMillis());
		json.addProperty("username", profile.username);
		json.addProperty("skinIndex", profile.skinIndex);
		json.addProperty("slim", profile.slim);
		json.addProperty("hasCustomSkin", profile.file("skin.png") != null);
		optional(json, "selectedShaderPack", profile.selectedShaderPack);
		optional(json, "modrinthInstalled", profile.modrinthInstalled);
		optional(json, "modrinthMeta", profile.modrinthMeta);
		byte[] manifest = json.toString().getBytes(StandardCharsets.UTF_8);
		// The EPK reader also charges the file-type HEAD against its uncompressed budget.
		if (manifest.length > MAX_CONFIG || profile.totalBytes + manifest.length + WebEpkPack.PROFILE_TYPE.length() > MAX_ARCHIVE) {
			throw new IOException("Profile is too large.");
		}
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put(MANIFEST, manifest);
		entries.putAll(profile.files);
		byte[] bytes = WebEpkPack.pack(downloadName, entries);
		if (bytes.length > MAX_ARCHIVE) throw new IOException("Profile exceeds 512 MiB.");
		return bytes;
	}

	private static @Nullable JsonObject readObject(String text) {
		try (JsonReader reader = new JsonReader(new StringReader(text))) {
			reader.setStrictness(Strictness.STRICT);
			JsonObject json = JsonParser.parseReader(reader).getAsJsonObject();
			return reader.peek() == JsonToken.END_DOCUMENT ? json : null;
		} catch (IOException | RuntimeException malformed) {
			return null;
		}
	}

	private static @Nullable String string(JsonObject json, String key) {
		return json.has(key) && json.get(key).isJsonPrimitive() && json.getAsJsonPrimitive(key).isString()
			? json.get(key).getAsString() : null;
	}

	private static @Nullable String modrinthJson(JsonObject json, String key) {
		String text = string(json, key);
		return text != null && readObject(text) != null ? text : null;
	}

	static Profile parseArchive(byte[] bytes) throws IOException {
		if (bytes == null || !WebEpkPack.matches(bytes)) throw new IOException(INVALID);
		if (bytes.length > MAX_ARCHIVE) throw new IOException("Profile exceeds 512 MiB.");
		Map<String, byte[]> entries;
		try {
			entries = WebEpkPack.unpack(bytes, MAX_ARCHIVE, MAX_ENTRY);
		} catch (IOException | RuntimeException malformed) {
			throw new IOException(INVALID, malformed);
		}
		byte[] manifest = entries.remove(MANIFEST);
		if (manifest == null) {
			for (String path : entries.keySet()) {
				if (path.equals("level.dat") || path.endsWith("/level.dat")) throw new IOException(WORLD);
			}
			throw new IOException(INVALID);
		}
		if (manifest.length > MAX_CONFIG) throw new IOException(INVALID);
		JsonObject json = readObject(new String(manifest, StandardCharsets.UTF_8));
		if (json == null || !TYPE.equals(string(json, "type"))) throw new IOException(INVALID);
		String username = string(json, "username");
		if (username == null || username.isEmpty() || !json.has("schemaVersion") || !json.has("skinIndex")
				|| !json.has("slim") || !json.has("hasCustomSkin")) throw new IOException(INVALID);
		Profile profile;
		boolean custom;
		try {
			if (!json.getAsJsonPrimitive("schemaVersion").isNumber() || !"1".equals(json.get("schemaVersion").getAsString())
					|| !json.getAsJsonPrimitive("skinIndex").isNumber() || !json.getAsJsonPrimitive("slim").isBoolean()
					|| !json.getAsJsonPrimitive("hasCustomSkin").isBoolean()) throw new IOException(INVALID);
			custom = json.get("hasCustomSkin").getAsBoolean();
			profile = new Profile(username, Integer.parseInt(json.get("skinIndex").getAsString()), json.get("slim").getAsBoolean(),
				string(json, "selectedShaderPack"), modrinthJson(json, "modrinthInstalled"), modrinthJson(json, "modrinthMeta"));
		} catch (RuntimeException malformed) {
			throw new IOException(INVALID, malformed);
		}
		if (!custom) entries.remove("skin.png");
		else if (!entries.containsKey("skin.png")) throw new IOException("Missing profile skin.");
		for (var entry : entries.entrySet()) profile.add(entry.getKey(), entry.getValue());
		return profile;
	}

	// VFS and browser I/O. Do not enumerate localStorage or read account/session data.
	private static void collect(Profile profile, String directory) throws IOException {
		String[] names = new File("/" + directory).list();
		if (names == null) return;
		for (String name : names) {
			if (name.indexOf('/') >= 0 || !safePath(name)) continue;
			String path = directory + name;
			File file = new File("/" + path);
			if (file.isDirectory()) {
				if (directory.equals(MODS)) continue;
				if (path.getBytes(StandardCharsets.UTF_8).length > 255) throw new IOException("Profile path too long.");
				if ((path + "/").equals(MODS) || normalizeConfigRelativePath(path.substring(CONFIG.length())) != null) {
					collect(profile, path + "/");
				}
			} else if (file.isFile() && profile.accepts(path, file.length())) {
				byte[] data = WebSaves.readFile("/" + path);
				if (data == null) throw new IOException("Could not read a profile file.");
				profile.add(path, data);
			}
		}
	}

	static ExportResult exportCurrentProfile() {
		String downloadName = sanitizeFilenameStem(WebProfile.username()) + "-profile.epk";
		try {
			Profile profile = new Profile(WebProfile.username(), WebProfile.skinIndex(), WebProfile.slim(),
				lsGet(SHADER), lsGet(INSTALLED), lsGet(META));
			String skin = WebProfile.customSkinPng();
			if (skin != null && !skin.isEmpty()) profile.add("skin.png", WebProfile.decodeDataUrl(skin));
			String options = OptionsStorage.read(new File("/options.txt"));
			if (options != null) profile.add("options.txt", options.getBytes(StandardCharsets.UTF_8));
			byte[] servers = OptionsStorage.readBytes(new File("/servers.dat"));
			if (servers != null) profile.add("servers.dat", servers);
			collect(profile, CONFIG);
			byte[] archive = buildArchive(downloadName, WebUpdater.currentVersion(), profile);
			if (!download(downloadName, Int8Array.copyFromJavaArray(archive))) throw new IOException("Profile download failed.");
			return new ExportResult(true, "Exported " + downloadName,
				downloadName, profile.modCount, profile.configCount, archive.length);
		} catch (IOException | RuntimeException error) {
			return new ExportResult(false, error instanceof IOException ? error.getMessage() : "Profile export failed.",
				downloadName, 0, 0, 0);
		}
	}

	private static void applySettings(Profile profile) {
		WebProfile.save(profile.username, profile.skinIndex, profile.slim);
		byte[] skin = profile.file("skin.png");
		if (skin != null) {
			WebProfile.restoreCustomSkin("data:image/png;base64," + Base64.getEncoder().encodeToString(skin));
		} else {
			WebProfile.clearCustomSkin();
		}
		byte[] options = profile.file("options.txt");
		if (options != null) {
			OptionsStorage.write(new File("/options.txt"), new String(options, StandardCharsets.UTF_8));
			Minecraft mc = Minecraft.getInstance();
			if (mc != null && mc.options != null) {
				try {
					mc.options.load();
				} catch (RuntimeException ignored) {
					// The saved options can still be read on the next launch.
				}
			}
		}
		byte[] servers = profile.file("servers.dat");
		if (servers != null) OptionsStorage.writeBytes(new File("/servers.dat"), servers);
		if (profile.selectedShaderPack != null) lsSet(SHADER, profile.selectedShaderPack);
		if (profile.modrinthInstalled != null) lsSet(INSTALLED, profile.modrinthInstalled);
		if (profile.modrinthMeta != null) lsSet(META, profile.modrinthMeta);
	}

	private static int installMods(Profile profile) {
		if (profile.modCount == 0) return 0;
		Set<String> disabled = parseDisabledMods(profile.file(STATE));
		int imported = 0;
		WebMods.beginBatch();
		try {
			for (var entry : profile.files.entrySet()) {
				if (!entry.getKey().startsWith(MODS)) continue;
				String name = entry.getKey().substring(MODS.length());
				if (!isModFile(name)) continue;
				if (WebMods.accept(name, entry.getValue()) == null) {
					imported++;
					if (disabled.contains(name)) WebMods.setEnabled(name, false);
				}
			}
		} finally {
			WebMods.endBatch();
		}
		return imported;
	}

	private static ImportResult failure(String message) {
		return new ImportResult(false, message, 0, 0, false);
	}

	static ImportResult importArchive(String filename, byte[] bytes) {
		Profile profile;
		try {
			profile = parseArchive(bytes);
		} catch (IOException invalid) {
			return failure(invalid.getMessage());
		}
		int configsImported = 0;
		try {
			for (var entry : profile.files.entrySet()) {
				String path = entry.getKey();
				if (path.startsWith(CONFIG) && !path.startsWith(MODS)) {
					WebSaves.writeFile("/" + path, entry.getValue());
					configsImported++;
				}
			}
			byte[] modpacks = profile.file(MODPACKS);
			if (modpacks != null) WebSaves.writeFile("/config/mods/modpacks.json", modpacks);
			int modsImported = installMods(profile);
			applySettings(profile);
			WebSaves.flush();
			boolean needsReload = modsImported > 0 && WebMods.engineNeedsReloadNow();
			int skipped = profile.modCount - modsImported;
			String message = "Imported profile";
			if (modsImported > 0) message += " and " + modsImported + (modsImported == 1 ? " mod" : " mods");
			message += skipped > 0 ? " (" + skipped + " skipped)." : ".";
			return new ImportResult(true, message, modsImported, configsImported, needsReload);
		} catch (IOException | RuntimeException error) {
			return new ImportResult(false, "Could not apply all profile files.", 0, configsImported, false);
		}
	}

	static void chooseProfileFile(Consumer<ImportResult> callback) {
		pickFile(MAX_ARCHIVE, (name, data, error) -> Minecraft.getInstance().execute(() -> {
			ImportResult result = data == null ? failure(error) : importArchive(name, data.copyToJavaArray());
			callback.accept(result);
		}));
	}

	@JSFunctor
	private interface FileHandler extends JSObject {
		void accept(String name, @Nullable Int8Array data, String error);
	}

	@JSBody(params = {"key"}, script = "try { return window.localStorage.getItem(key) || ''; } catch (e) { return ''; }")
	private static native String lsGet(String key);

	@JSBody(params = {"key", "value"}, script = ""
		+ "try {"
		+ "  if (value) { window.localStorage.setItem(key, value); }"
		+ "  else { window.localStorage.removeItem(key); }"
		+ "} catch (e) {}")
	private static native void lsSet(String key, String value);

	@JSBody(params = {"name", "data"}, script = ""
		+ "try {"
		+ "  var blob = new Blob([data], {type: 'application/octet-stream'});"
		+ "  var url = URL.createObjectURL(blob);"
		+ "  var a = document.createElement('a');"
		+ "  a.href = url; a.download = name; a.style.display = 'none';"
		+ "  document.body.appendChild(a);"
		+ "  try { a.click(); } finally {"
		+ "    document.body.removeChild(a);"
		+ "    setTimeout(function() { URL.revokeObjectURL(url); }, 1000);"
		+ "  }"
		+ "  return true;"
		+ "} catch (e) { return false; }")
	private static native boolean download(String name, Int8Array data);

	@JSBody(params = {"maxBytes", "done"}, script = ""
		+ "var fail = function() { done('', null, 'Could not read the profile file.'); };"
		+ "try {"
		+ "  var input = document.getElementById('minecraft-profile-epk-file');"
		+ "  if (!input) {"
		+ "    input = document.createElement('input');"
		+ "    input.type = 'file'; input.accept = '.epk';"
		+ "    input.id = 'minecraft-profile-epk-file'; input.style.display = 'none';"
		+ "    document.body.appendChild(input);"
		+ "  }"
		+ "  input.oncancel = function() { input.onchange = null; };"
		+ "  input.onchange = function() {"
		+ "    var file = input.files && input.files[0];"
		+ "    input.value = ''; input.onchange = null;"
		+ "    if (!file) { return; }"
		+ "    if (file.size > maxBytes) { done('', null, 'Profile exceeds 512 MiB.'); return; }"
		+ "    try {"
		+ "      var reader = new FileReader();"
		+ "      reader.onerror = reader.onabort = fail;"
		+ "      reader.onload = function() { done(file.name, new Int8Array(reader.result), ''); };"
		+ "      reader.readAsArrayBuffer(file);"
		+ "    } catch (e) { fail(); }"
		+ "  };"
		+ "  input.click();"
		+ "} catch (e) { fail(); }")
	private static native void pickFile(int maxBytes, FileHandler done);
}
