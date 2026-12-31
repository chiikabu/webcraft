// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.blaze3d.platform.NativeImage;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.SkinTextureDownloader;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.core.ClientAsset;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.PlayerModelType;
import net.minecraft.world.entity.player.PlayerSkin;
import org.jspecify.annotations.Nullable;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Int8Array;

public final class WebRemoteSkins {
	private WebRemoteSkins() {
	}

	static final int MAX_SKIN_PNG_BYTES = 512 * 1024;
	private static final int MAX_URL_LENGTH = 2048;
	private static final int MAX_CACHED_SKINS = 256;
	private static final int MAX_CACHED_PROFILES = 512;
	private static final int MAX_ATTEMPTS = 6;
	private static final int DIRECT_FETCH_TIMEOUT_MS = 15000;

	private record ProfileKey(UUID id, String packed) {
	}

	private static final class ParsedProfile {
		final @Nullable String urlKey;
		final String safeUrl;
		final @Nullable String uuidKey;
		final String knownModel;
		@Nullable Identifier cachedTextureId;
		@Nullable String cachedModel;
		@Nullable PlayerSkin cachedSkin;

		ParsedProfile(final @Nullable String urlKey, final String safeUrl, final @Nullable String uuidKey,
				final String knownModel) {
			this.urlKey = urlKey;
			this.safeUrl = safeUrl;
			this.uuidKey = uuidKey;
			this.knownModel = knownModel;
		}
	}

	private static final class TextureEntry {
		final @Nullable Identifier textureId;
		final String detectedModel;

		TextureEntry(final @Nullable Identifier textureId, final String detectedModel) {
			this.textureId = textureId;
			this.detectedModel = detectedModel;
		}
	}

	private static final TextureEntry NONE_TEXTURE = new TextureEntry(null, "");

	private static final LinkedHashMap<String, TextureEntry> TEXTURES = new LinkedHashMap<>(64, 0.75F, true);
	private static final LinkedHashMap<ProfileKey, ParsedProfile> PROFILES = new LinkedHashMap<>(64, 0.75F, true);
	private static final Set<String> INFLIGHT = new HashSet<>();
	private static final Map<String, Long> RETRY_AT = new HashMap<>();
	private static final Map<String, Integer> ATTEMPTS = new HashMap<>();
	private static int nextTexId = 1;

	private static void putTexture(final String textureKey, final TextureEntry entry) {
		TextureEntry prev = TEXTURES.put(textureKey, entry);
		if (prev != null && prev.textureId != null && !prev.textureId.equals(entry.textureId)) {
			releaseTexture(prev.textureId);
		}
		if (TEXTURES.size() > MAX_CACHED_SKINS) {
			Iterator<Map.Entry<String, TextureEntry>> it = TEXTURES.entrySet().iterator();
			while (TEXTURES.size() > MAX_CACHED_SKINS && it.hasNext()) {
				TextureEntry eldest = it.next().getValue();
				it.remove();
				if (eldest.textureId != null) {
					releaseTexture(eldest.textureId);
				}
			}
		}
	}

	private static void putProfile(final ProfileKey key, final ParsedProfile parsed) {
		PROFILES.put(key, parsed);
		if (PROFILES.size() > MAX_CACHED_PROFILES) {
			Iterator<Map.Entry<ProfileKey, ParsedProfile>> it = PROFILES.entrySet().iterator();
			while (PROFILES.size() > MAX_CACHED_PROFILES && it.hasNext()) {
				it.next();
				it.remove();
			}
		}
	}

	private static void releaseTexture(final Identifier textureId) {
		try {
			Minecraft mc = Minecraft.getInstance();
			if (mc != null && mc.getTextureManager() != null) {
				mc.getTextureManager().release(textureId);
			}
		} catch (Throwable ignored) {
		}
	}

	public static void clear() {
		for (TextureEntry entry : TEXTURES.values()) {
			if (entry.textureId != null) {
				releaseTexture(entry.textureId);
			}
		}
		TEXTURES.clear();
		PROFILES.clear();
		INFLIGHT.clear();
		RETRY_AT.clear();
		ATTEMPTS.clear();
	}

	@Nullable
	public static PlayerSkin get(final GameProfile profile) {
		return get(profile, false);
	}

	@Nullable
	public static PlayerSkin get(final GameProfile profile, final boolean packedOnly) {
		String packed = packedTextures(profile);
		if (packedOnly && packed.isEmpty()) {
			return null;
		}
		ParsedProfile parsed = parseProfile(profile, packed);
		if (parsed.urlKey != null) {
			TextureEntry urlEntry = TEXTURES.get(parsed.urlKey);
			if (urlEntry != null) {
				if (urlEntry.textureId != null) {
					return skinFor(parsed, urlEntry);
				}
				if (packedOnly || parsed.uuidKey == null) {
					return null;
				}
				return resolveOrFetchUuid(profile.id(), parsed);
			}
			maybeStartUrlFetch(profile.id(), parsed, packedOnly);
			return null;
		}
		if (packedOnly || parsed.uuidKey == null) {
			return null;
		}
		return resolveOrFetchUuid(profile.id(), parsed);
	}

	public static boolean pending(final GameProfile profile) {
		String packed = packedTextures(profile);
		ParsedProfile parsed = parseProfile(profile, packed);
		if (parsed.urlKey != null) {
			TextureEntry urlEntry = TEXTURES.get(parsed.urlKey);
			if (urlEntry == null) {
				return true;
			}
			if (urlEntry.textureId != null) {
				return false;
			}
			return parsed.uuidKey != null && TEXTURES.get(parsed.uuidKey) == null;
		}
		return parsed.uuidKey != null && TEXTURES.get(parsed.uuidKey) == null;
	}

	private static ParsedProfile parseProfile(final GameProfile profile, final String packed) {
		UUID id = profile.id();
		ProfileKey key = new ProfileKey(id, packed);
		ParsedProfile have = PROFILES.get(key);
		if (have != null) {
			return have;
		}
		String rawUrl = "";
		String model = "";
		if (!packed.isEmpty()) {
			String hint = decodeTextures(packed);
			int tab = hint.lastIndexOf('\t');
			if (tab >= 0) {
				rawUrl = hint.substring(0, tab);
				model = hint.substring(tab + 1);
			}
		}
		String safeUrl = sanitizeSkinUrl(rawUrl);
		if (!rawUrl.isEmpty() && safeUrl.isEmpty()) {
			System.out.println("[26.3-web] remote skin: rejected unsafe texture url for " + id);
		}
		String urlKey = safeUrl.isEmpty() ? null : "url:" + safeUrl;
		String uuidKey = id.version() == 4 ? "uuid:" + undash(id) : null;
		if (urlKey == null && uuidKey == null && packed.isEmpty()) {
			System.out.println("[26.3-web] remote skin: skipped " + id + " (no textures, uuid v" + id.version() + ")");
		}
		ParsedProfile parsed = new ParsedProfile(urlKey, safeUrl, uuidKey, model);
		putProfile(key, parsed);
		return parsed;
	}

	private static PlayerSkin skinFor(final ParsedProfile parsed, final TextureEntry entry) {
		String modelName = !parsed.knownModel.isEmpty()
			? parsed.knownModel
			: (!entry.detectedModel.isEmpty() ? entry.detectedModel : "classic");
		if (parsed.cachedSkin != null
				&& entry.textureId != null
				&& entry.textureId.equals(parsed.cachedTextureId)
				&& modelName.equals(parsed.cachedModel)) {
			return parsed.cachedSkin;
		}
		PlayerModelType model = PlayerModelType.byLegacyServicesName(modelName);
		PlayerSkin skin = new PlayerSkin(
			new ClientAsset.ResourceTexture(entry.textureId, entry.textureId),
			null,
			null,
			model,
			false);
		parsed.cachedTextureId = entry.textureId;
		parsed.cachedModel = modelName;
		parsed.cachedSkin = skin;
		return skin;
	}

	@Nullable
	private static PlayerSkin resolveOrFetchUuid(final UUID id, final ParsedProfile parsed) {
		String uuidKey = parsed.uuidKey;
		if (uuidKey == null) {
			return null;
		}
		TextureEntry entry = TEXTURES.get(uuidKey);
		if (entry != null) {
			return entry.textureId == null ? null : skinFor(parsed, entry);
		}
		maybeStartUuidFetch(id, uuidKey, parsed.knownModel);
		return null;
	}

	private static boolean canStartRequest(final String textureKey) {
		Long retryAt = RETRY_AT.get(textureKey);
		if (retryAt != null && System.currentTimeMillis() < retryAt) {
			return false;
		}
		return INFLIGHT.add(textureKey);
	}

	private static void maybeStartUrlFetch(final UUID id, final ParsedProfile parsed, final boolean packedOnly) {
		final String urlKey = parsed.urlKey;
		if (urlKey == null || !canStartRequest(urlKey)) {
			return;
		}
		final String fallbackUuidKey = packedOnly ? null : parsed.uuidKey;
		final String safeUrl = parsed.safeUrl;
		final String knownModel = parsed.knownModel;
		fetchDirectPngJs(safeUrl, MAX_SKIN_PNG_BYTES, (ok, pngBytes) -> {
			if (ok && pngBytes != null && pngBytes.getLength() > 0
					&& registerSkinPng(urlKey, pngBytes.copyToJavaArray(), "", "direct url " + id)) {
				clearRequestState(urlKey);
				return;
			}
			String relay = WebRelayAuth.relayUrl();
			if (relay != null && !relay.isEmpty()) {
				String body = "{\"uuid\":\"" + undash(id) + "\",\"url\":\"" + escape(safeUrl) + "\"}";
				WebRelayRpc.post("/auth/skin-uuid", body, (status, text) -> {
					if (status == 0) {
						finishUrlFailure(id, urlKey, knownModel, fallbackUuidKey);
						return;
					}
					if (transient_(status)) {
						deferRetry(urlKey, id, status, knownModel, fallbackUuidKey);
						return;
					}
					if (applyRelayResponse(urlKey, id, status, text)) {
						clearRequestState(urlKey);
					} else {
						finishUrlFailure(id, urlKey, knownModel, fallbackUuidKey);
					}
				});
				return;
			}
			finishUrlFailure(id, urlKey, knownModel, fallbackUuidKey);
		});
	}

	private static void finishUrlFailure(final UUID id, final String urlKey, final String knownModel,
			final @Nullable String fallbackUuidKey) {
		putTexture(urlKey, NONE_TEXTURE);
		clearRequestState(urlKey);
		if (fallbackUuidKey != null) {
			maybeStartUuidFetch(id, fallbackUuidKey, knownModel);
		}
	}

	private static void maybeStartUuidFetch(final UUID id, final String uuidKey, final String knownModel) {
		if (id.version() != 4 || TEXTURES.containsKey(uuidKey) || !canStartRequest(uuidKey)) {
			return;
		}
		String relay = WebRelayAuth.relayUrl();
		if (relay == null || relay.isEmpty()) {
			fetchMinotarUuid(id, uuidKey);
			return;
		}
		String body = "{\"uuid\":\"" + undash(id) + "\"}";
		WebRelayRpc.post("/auth/skin-uuid", body, (status, text) -> {
			if (status == 0) {
				fetchMinotarUuid(id, uuidKey);
				return;
			}
			if (transient_(status)) {
				deferRetry(uuidKey, id, status, knownModel, null);
				return;
			}
			if (!applyRelayResponse(uuidKey, id, status, text)) {
				putTexture(uuidKey, NONE_TEXTURE);
			}
			clearRequestState(uuidKey);
		});
	}

	private static void fetchMinotarUuid(final UUID id, final String uuidKey) {
		String rawId = undash(id);
		fetchDirectPngJs("https://minotar.net/skin/" + rawId, MAX_SKIN_PNG_BYTES, (ok, pngBytes) -> {
			try {
				if (!ok || pngBytes == null || pngBytes.getLength() == 0
						|| !registerSkinPng(uuidKey, pngBytes.copyToJavaArray(), "", "minotar skin " + id)) {
					putTexture(uuidKey, NONE_TEXTURE);
				}
			} finally {
				clearRequestState(uuidKey);
			}
		});
	}

	private static boolean transient_(final int status) {
		return status == 0 || status == 408 || status == 429 || status >= 500;
	}

	private static void clearRequestState(final String textureKey) {
		INFLIGHT.remove(textureKey);
		RETRY_AT.remove(textureKey);
		ATTEMPTS.remove(textureKey);
	}

	private static void deferRetry(final String textureKey, final UUID id, final int status,
			final String knownModel, final @Nullable String fallbackUuidKey) {
		int attempt = ATTEMPTS.merge(textureKey, 1, Integer::sum);
		INFLIGHT.remove(textureKey);
		if (attempt >= MAX_ATTEMPTS) {
			System.out.println("[26.3-web] remote skin: giving up on " + id + " after " + attempt + " attempts (relay HTTP " + status + ")");
			putTexture(textureKey, NONE_TEXTURE);
			clearRequestState(textureKey);
			if (fallbackUuidKey != null) {
				maybeStartUuidFetch(id, fallbackUuidKey, knownModel);
			}
			return;
		}
		long delayMs = 2000L << (attempt - 1);
		RETRY_AT.put(textureKey, System.currentTimeMillis() + delayMs);
		System.out.println("[26.3-web] remote skin: retry " + id + " in " + delayMs + " ms (relay HTTP " + status + ", attempt " + attempt + ")");
	}

	private static boolean applyRelayResponse(final String textureKey, final UUID id, final int status,
			final String text) {
		String parsed = status == 200 ? parseRelaySkinPayload(text) : "";
		int nl = parsed.indexOf('\n');
		String relayModel = nl >= 0 ? parsed.substring(0, nl) : "";
		String pngB64 = nl >= 0 ? parsed.substring(nl + 1) : "";
		int maxBase64Len = ((MAX_SKIN_PNG_BYTES + 2) / 3) * 4 + 8;
		if (pngB64.isEmpty() || pngB64.length() > maxBase64Len) {
			System.out.println("[26.3-web] remote skin: none for " + id + " (relay HTTP " + status + "): "
				+ (text == null ? "" : text.substring(0, Math.min(160, text.length()))));
			return false;
		}
		try {
			byte[] pngBytes = Base64.getDecoder().decode(pngB64);
			return registerSkinPng(textureKey, pngBytes, relayModel, "relay skin " + id);
		} catch (Throwable e) {
			System.out.println("[26.3-web] remote skin failed for " + id + ": " + e);
			return false;
		}
	}

	private static boolean registerSkinPng(final String textureKey, final byte[] bytes, final String detectedModel,
			final String label) {
		if (!isValidPngBytes(bytes)) {
			System.out.println("[26.3-web] remote skin rejected (invalid or oversized PNG): " + label);
			return false;
		}
		NativeImage image = null;
		try {
			Minecraft mc = Minecraft.getInstance();
			if (mc == null || mc.getTextureManager() == null) {
				return false;
			}
			image = NativeImage.read(bytes);
			int width = image.getWidth();
			int height = image.getHeight();
			if (!isValidSkinDimensions(width, height)) {
				System.out.println("[26.3-web] remote skin rejected (" + width + "x" + height + "): " + label);
				image.close();
				image = null;
				return false;
			}
			image = SkinTextureDownloader.processLegacySkin(image, label);
			Identifier tex = Identifier.fromNamespaceAndPath("minecraft_web",
				"skins/remote/t" + (nextTexId++) + "-" + Integer.toHexString(textureKey.hashCode()));
			TextureResources res = TextureResources.from2dImage(() -> "minecraft_web remote skin", image);
			int appliedW = image.getWidth();
			int appliedH = image.getHeight();
			image.close();
			image = null;
			mc.getTextureManager().registerProvider(tex, new ExternalTextureProvider(res));
			putTexture(textureKey, new TextureEntry(tex, detectedModel));
			System.out.println("[26.3-web] remote skin applied (" + appliedW + "x" + appliedH + "): " + label);
			return true;
		} catch (Throwable e) {
			if (image != null) {
				try {
					image.close();
				} catch (Throwable ignored) {
				}
			}
			System.out.println("[26.3-web] remote skin failed (" + label + "): " + e);
			return false;
		}
	}

	static boolean isValidPngBytes(final @Nullable byte[] bytes) {
		return bytes != null
			&& bytes.length >= 8
			&& bytes.length <= MAX_SKIN_PNG_BYTES
			&& (bytes[0] & 0xFF) == 0x89
			&& bytes[1] == 0x50
			&& bytes[2] == 0x4E
			&& bytes[3] == 0x47
			&& bytes[4] == 0x0D
			&& bytes[5] == 0x0A
			&& bytes[6] == 0x1A
			&& bytes[7] == 0x0A;
	}

	static boolean isValidSkinDimensions(final int width, final int height) {
		return width == 64 && (height == 64 || height == 32);
	}

	static String sanitizeSkinUrl(final @Nullable String raw) {
		if (raw == null) {
			return "";
		}
		String trimmed = raw.trim();
		if (trimmed.isEmpty() || trimmed.length() > MAX_URL_LENGTH) {
			return "";
		}
		for (int i = 0; i < trimmed.length(); i++) {
			char c = trimmed.charAt(i);
			if (c <= 0x20 || c == 0x7F || c == '\\') {
				return "";
			}
		}
		int schemeEnd = trimmed.indexOf("://");
		if (schemeEnd <= 0) {
			return "";
		}
		String scheme = trimmed.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
		boolean wasHttp;
		if ("https".equals(scheme)) {
			wasHttp = false;
		} else if ("http".equals(scheme)) {
			wasHttp = true;
		} else {
			return "";
		}
		int hashIdx = trimmed.indexOf('#', schemeEnd + 3);
		if (hashIdx >= 0) {
			trimmed = trimmed.substring(0, hashIdx);
		}
		int authStart = schemeEnd + 3;
		int authEnd = trimmed.length();
		for (int i = authStart; i < trimmed.length(); i++) {
			char c = trimmed.charAt(i);
			if (c == '/' || c == '?') {
				authEnd = i;
				break;
			}
		}
		if (authEnd >= trimmed.length() || trimmed.charAt(authEnd) != '/') {
			return "";
		}
		String authority = trimmed.substring(authStart, authEnd);
		if (authority.isEmpty() || authority.indexOf('@') >= 0
				|| authority.indexOf('[') >= 0 || authority.indexOf(']') >= 0) {
			return "";
		}
		String hostPart = authority;
		int port = -1;
		int colon = authority.indexOf(':');
		if (colon >= 0) {
			if (authority.indexOf(':', colon + 1) >= 0) {
				return "";
			}
			hostPart = authority.substring(0, colon);
			String portStr = authority.substring(colon + 1);
			port = parsePort(portStr);
			if (port < 1 || port > 65535) {
				return "";
			}
			if (wasHttp && port != 80 && port != 443) {
				return "";
			}
		}
		String host = hostPart.toLowerCase(Locale.ROOT);
		if (host.endsWith(".")) {
			host = host.substring(0, host.length() - 1);
		}
		if (!isSafePublicHost(host)) {
			return "";
		}
		StringBuilder out = new StringBuilder(trimmed.length() + 1);
		out.append("https://").append(host);
		if (port > 0 && port != 443 && !(wasHttp && port == 80)) {
			out.append(':').append(port);
		}
		out.append(trimmed, authEnd, trimmed.length());
		return out.toString();
	}

	private static int parsePort(final String raw) {
		if (raw.isEmpty() || raw.length() > 5) {
			return -1;
		}
		int value = 0;
		for (int i = 0; i < raw.length(); i++) {
			char c = raw.charAt(i);
			if (c < '0' || c > '9') {
				return -1;
			}
			value = value * 10 + (c - '0');
		}
		return value;
	}

	private static boolean isSafePublicHost(final String host) {
		if (host.isEmpty() || host.length() > 253
				|| host.startsWith(".") || host.endsWith(".")
				|| host.indexOf('.') < 0 || host.contains("..")) {
			return false;
		}
		if (host.equals("localhost") || host.endsWith(".localhost")
				|| host.endsWith(".local") || host.endsWith(".internal")
				|| host.endsWith(".localdomain") || host.endsWith(".home.arpa")
				|| host.endsWith(".lan")) {
			return false;
		}
		String[] labels = host.split("\\.", -1);
		if (labels.length < 2) {
			return false;
		}
		for (int i = 0; i < labels.length; i++) {
			String label = labels[i];
			if (label.isEmpty() || label.length() > 63
					|| label.startsWith("-") || label.endsWith("-")) {
				return false;
			}
			for (int j = 0; j < label.length(); j++) {
				char c = label.charAt(j);
				if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-')) {
					return false;
				}
			}
		}
		String lastLabel = labels[labels.length - 1];
		if (isNumericLabel(lastLabel)) {
			if (labels.length != 4) {
				return false;
			}
			int[] octets = new int[4];
			for (int i = 0; i < 4; i++) {
				int v = parseStrictIpv4Octet(labels[i]);
				if (v < 0) {
					return false;
				}
				octets[i] = v;
			}
			return !isPrivateOrReservedIpv4(octets[0], octets[1], octets[2], octets[3]);
		}
		return true;
	}

	private static boolean isNumericLabel(final String label) {
		if (label.startsWith("0x") && label.length() > 2) {
			for (int i = 2; i < label.length(); i++) {
				char c = label.charAt(i);
				if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
					return false;
				}
			}
			return true;
		}
		for (int i = 0; i < label.length(); i++) {
			char c = label.charAt(i);
			if (c < '0' || c > '9') {
				return false;
			}
		}
		return !label.isEmpty();
	}

	private static int parseStrictIpv4Octet(final String label) {
		if (label.isEmpty() || label.length() > 3) {
			return -1;
		}
		if (label.length() > 1 && label.charAt(0) == '0') {
			return -1;
		}
		int value = 0;
		for (int i = 0; i < label.length(); i++) {
			char c = label.charAt(i);
			if (c < '0' || c > '9') {
				return -1;
			}
			value = value * 10 + (c - '0');
		}
		return value <= 255 ? value : -1;
	}

	private static boolean isPrivateOrReservedIpv4(final int a, final int b, final int c, final int d) {
		if (a == 0 || a == 10 || a == 127 || a >= 224) {
			return true;
		}
		if (a == 100 && b >= 64 && b <= 127) {
			return true;
		}
		if (a == 169 && b == 254) {
			return true;
		}
		if (a == 172 && b >= 16 && b <= 31) {
			return true;
		}
		if (a == 192 && b == 168) {
			return true;
		}
		if (a == 192 && b == 0 && (c == 0 || c == 2)) {
			return true;
		}
		if (a == 198 && (b == 18 || b == 19)) {
			return true;
		}
		if (a == 198 && b == 51 && c == 100) {
			return true;
		}
		return a == 203 && b == 0 && c == 113;
	}

	private static String packedTextures(final GameProfile profile) {
		for (Property property : profile.properties().get("textures")) {
			if (property != null && property.value() != null && !property.value().isEmpty()) {
				return property.value();
			}
		}
		return "";
	}

	private static String undash(final UUID id) {
		return id.toString().replace("-", "");
	}

	private static String escape(final String raw) {
		StringBuilder out = new StringBuilder(raw.length());
		for (int i = 0; i < raw.length(); i++) {
			char c = raw.charAt(i);
			if (c == '"' || c == '\\') {
				out.append('\\');
			}
			if (c >= ' ') {
				out.append(c);
			}
		}
		return out.toString();
	}

	@JSFunctor
	private interface DirectSkinCallback extends JSObject {
		void done(boolean ok, Int8Array pngBytes);
	}

	@JSBody(params = { "url", "maxBytes", "cb" }, script = ""
		+ "var fail = function() { cb(false, null); };"
		+ "var isPng = function(u8) {"
		+ "  return u8 && u8.length >= 8"
		+ "    && u8[0] === 137 && u8[1] === 80 && u8[2] === 78 && u8[3] === 71"
		+ "    && u8[4] === 13 && u8[5] === 10 && u8[6] === 26 && u8[7] === 10;"
		+ "};"
		+ "if (typeof fetch !== 'function' || !url || url.indexOf('https://') !== 0) { fail(); return; }"
		+ "var controller = typeof AbortController === 'function' ? new AbortController() : null;"
		+ "var timer = setTimeout(function() {"
		+ "  if (controller) { try { controller.abort(); } catch (e) {} }"
		+ "}, " + DIRECT_FETCH_TIMEOUT_MS + ");"
		+ "var clear = function() { if (timer) { clearTimeout(timer); timer = 0; } };"
		+ "var opts = { mode: 'cors', credentials: 'omit', referrerPolicy: 'no-referrer' };"
		+ "if (controller) { opts.signal = controller.signal; }"
		+ "fetch(url, opts).then(function(r) {"
		+ "  if (!r.ok) { throw new Error('HTTP ' + r.status); }"
		+ "  var cl = r.headers && r.headers.get ? r.headers.get('content-length') : null;"
		+ "  if (cl !== null && cl !== '') {"
		+ "    var n = parseInt(cl, 10);"
		+ "    if (isFinite(n) && n > maxBytes) { throw new Error('skin too large'); }"
		+ "  }"
		+ "  if (r.body && typeof r.body.getReader === 'function') {"
		+ "    var reader = r.body.getReader();"
		+ "    var chunks = [];"
		+ "    var total = 0;"
		+ "    var pump = function() {"
		+ "      return reader.read().then(function(res) {"
		+ "        if (res.done) {"
		+ "          var out = new Uint8Array(total);"
		+ "          var at = 0;"
		+ "          for (var i = 0; i < chunks.length; i++) {"
		+ "            out.set(chunks[i], at);"
		+ "            at += chunks[i].length;"
		+ "          }"
		+ "          return out;"
		+ "        }"
		+ "        var chunk = res.value;"
		+ "        if (chunk && chunk.byteLength) {"
		+ "          total += chunk.byteLength;"
		+ "          if (total > maxBytes) {"
		+ "            try { reader.cancel(); } catch (e) {}"
		+ "            throw new Error('skin too large');"
		+ "          }"
		+ "          chunks.push(chunk);"
		+ "        }"
		+ "        return pump();"
		+ "      });"
		+ "    };"
		+ "    return pump();"
		+ "  }"
		+ "  return r.arrayBuffer().then(function(ab) {"
		+ "    if (ab.byteLength > maxBytes) { throw new Error('skin too large'); }"
		+ "    return new Uint8Array(ab);"
		+ "  });"
		+ "}).then(function(u8) {"
		+ "  clear();"
		+ "  if (!isPng(u8)) { fail(); return; }"
		+ "  cb(true, new Int8Array(u8.buffer));"
		+ "}, function() {"
		+ "  clear();"
		+ "  fail();"
		+ "});")
	private static native void fetchDirectPngJs(String url, int maxBytes, DirectSkinCallback cb);

	@JSBody(params = { "b64" }, script = "try {"
		+ "  var clean = String(b64).replace(/\\s+/g, '').replace(/-/g, '+').replace(/_/g, '/');"
		+ "  while (clean.length % 4 !== 0) { clean += '='; }"
		+ "  var o = JSON.parse(atob(clean));"
		+ "  var s = o && o.textures && o.textures.SKIN;"
		+ "  if (!s || typeof s.url !== 'string' || !s.url) { return ''; }"
		+ "  var m = (s.metadata && s.metadata.model === 'slim') ? 'slim' : 'classic';"
		+ "  return s.url + '\\t' + m;"
		+ "} catch (e) { return ''; }")
	private static native String decodeTextures(String b64);

	@JSBody(params = { "text" }, script = "try {"
		+ "  var o = JSON.parse(text);"
		+ "  if (!o) { return ''; }"
		+ "  var p = typeof o.skinPng === 'string' ? o.skinPng : '';"
		+ "  if (!p) { return ''; }"
		+ "  var m = typeof o.model === 'string' ? o.model : '';"
		+ "  return m + '\\n' + p;"
		+ "} catch (e) { return ''; }")
	private static native String parseRelaySkinPayload(String text);
}
