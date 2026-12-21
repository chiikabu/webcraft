// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.teavm.jso.JSBody;

public final class OptionsStorage {
	private static final String KEY_PREFIX = "mc:";
	private static final Map<String, String> SESSION_FALLBACK = new HashMap<>();
	// A failed overwrite can leave a readable but older value in localStorage.
	private static final Set<String> SESSION_ONLY = new HashSet<>();

	private OptionsStorage() {
	}

	@Nullable
	public static String read(final File file) {
		String stored = readStored(file);
		if (stored != null) {
			return stored;
		}
		try {
			return Files.readString(file.toPath(), StandardCharsets.UTF_8);
		} catch (IOException var1) {
			return null;
		}
	}

	public static void write(final File file, final String contents) {
		writeChecked(file, contents);
	}

	@Nullable
	public static byte[] readBytes(final File file) {
		try {
			return readBytesStatus(file);
		} catch (IOException e) {
			return null;
		}
	}

	/** Null means absent. Invalid Base64 and VFS read failures propagate to transactional readers. */
	@Nullable
	public static byte[] readBytesStatus(final File file) throws IOException {
		String stored = readStored(file);
		if (stored != null) {
			return Base64.getDecoder().decode(stored);
		}
		return file.exists() ? Files.readAllBytes(file.toPath()) : null;
	}

	public static void writeBytes(final File file, final byte[] contents) {
		writeBytesChecked(file, contents);
	}

	public static boolean writeBytesChecked(final File file, final byte[] contents) {
		return writeChecked(file, Base64.getEncoder().encodeToString(contents));
	}

	private static boolean writeChecked(final File file, final String contents) {
		String key = KEY_PREFIX + file.getPath();
		SESSION_FALLBACK.put(key, contents);
		try {
			if (persist(key, contents)) {
				SESSION_ONLY.remove(key);
				return true;
			}
		} catch (Throwable unavailable) {
			// No browser storage bridge on the JVM.
		}
		SESSION_ONLY.add(key);
		return false;
	}

	@Nullable
	private static String readStored(final File file) {
		String key = KEY_PREFIX + file.getPath();
		try {
			String stored = getItem(key);
			if (stored != null && !SESSION_ONLY.contains(key)) {
				return stored;
			}
		} catch (Throwable unavailable) {
			// Fall through to the last value written in this session.
		}
		return SESSION_FALLBACK.get(key);
	}

	// Catch DOM exceptions before crossing the JS/Wasm boundary.
	@JSBody(params = {"key", "contents"}, script = "try { var storage = window.localStorage;"
		+ " storage.setItem(key, contents); return storage.getItem(key) === contents; } catch (e) { return false; }")
	private static native boolean persist(String key, String contents);

	@JSBody(params = {"key"}, script = "try { return window.localStorage.getItem(key); } catch (e) { return null; }")
	private static native @Nullable String getItem(String key);
}
