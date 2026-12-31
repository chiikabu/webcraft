// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class LanGate {
	public static final String MARK = "\0MCWLAN\0";
	public static final String CAPS_MARK = "\0MCWCAP\0";
	public static final String CAP_BATCH = "b";
	public static final String CAP_MOD_QUERY = "m";
	public static final String CAP_MOD_HASH_PREFIX = "h=";
	public static final String CAP_MOD_BLOB_PREFIX = "f=";
	public static final String NEED_PASSWORD = "This world needs a password";
	public static final String WRONG_PASSWORD = "Wrong password for this world";
	public static final String SYNC_REQUIRED = "required";
	public static final String SYNC_OPTIONAL = "optional";
	public static final String SYNC_SERVER_ONLY = "server_only";

	public static final byte[] MANIFEST_MAGIC = { 0x7F, 'M', 'C', 'W', 'M', 'O', 'D', '1' };
	public static final byte[] BLOB_MAGIC = { 0x7F, 'M', 'C', 'W', 'B', 'L', 'B', '1' };
	public static final int MAX_HANDSHAKE_BYTES = 2048;
	public static final int MAX_MANIFEST_BYTES = 64 * 1024;
	public static final int MAX_MANIFEST_MODS = 256;
	public static final long MAX_MOD_FILE_BYTES = 100L * 1024L * 1024L;
	public static final long MAX_TOTAL_SYNC_BYTES = 512L * 1024L * 1024L;
	public static final int MAX_HOST_TRANSFER_FILE_BYTES = 8 * 1024 * 1024;
	public static final int MAX_HOST_TRANSFER_TOTAL_BYTES = 32 * 1024 * 1024;
	public static final int MAX_HOST_TRANSFER_FILES = 16;
	public static final int HOST_TRANSFER_CHUNK_BYTES = 32 * 1024;

	private static final int MAX_HOST = 255;
	private static final int MOD_QUERY_PROTOCOL = 779; // Minecraft 26.4.1
	public static final int INTENT_STATUS = 1;
	public static final int INTENT_LOGIN = 2;
	public static final int INTENT_TRANSFER = 3;

	private LanGate() {
	}

	public static String hash(final String password) {
		if (password == null || password.isEmpty()) {
			return "";
		}
		return sha256Hex("mcw-lan\0" + password, 16);
	}

	public static String manifestHash(final String canonicalJson) {
		if (canonicalJson == null || canonicalJson.isEmpty()) {
			return "";
		}
		return sha256Hex("mcw-mod-manifest\0" + canonicalJson, 6);
	}

	private static String sha256Hex(final String input, final int byteCount) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
			int n = Math.min(byteCount, digest.length);
			StringBuilder out = new StringBuilder(n * 2);
			for (int i = 0; i < n; i++) {
				out.append(Character.forDigit((digest[i] >> 4) & 15, 16)).append(Character.forDigit(digest[i] & 15, 16));
			}
			return out.toString();
		} catch (Exception e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
	}

	public static boolean constantTimeEquals(final String a, final String b) {
		if (a == null || b == null) {
			return false;
		}
		byte[] ab = a.getBytes(StandardCharsets.UTF_8);
		byte[] bb = b.getBytes(StandardCharsets.UTF_8);
		int diff = ab.length ^ bb.length;
		int len = Math.max(ab.length, bb.length);
		for (int i = 0; i < len; i++) {
			byte x = i < ab.length ? ab[i] : 0;
			byte y = i < bb.length ? bb[i] : 0;
			diff |= (x ^ y);
		}
		return diff == 0;
	}

	public static String buildCaps(final boolean batch, final String modHash) {
		StringBuilder sb = new StringBuilder();
		if (batch) {
			sb.append(CAP_BATCH);
		}
		if (modHash != null && !modHash.isEmpty() && isHexToken(modHash, 4, 32)) {
			if (sb.length() > 0) {
				sb.append(',');
			}
			sb.append(CAP_MOD_HASH_PREFIX).append(modHash.toLowerCase(Locale.ROOT));
		}
		return sb.toString();
	}

	public static boolean hasCap(final String caps, final String flag) {
		if (caps == null || caps.isEmpty() || flag == null || flag.isEmpty()) {
			return false;
		}
		if (caps.equals(flag)) {
			return true;
		}
		int start = 0;
		while (start < caps.length()) {
			int comma = caps.indexOf(',', start);
			String token = comma < 0 ? caps.substring(start) : caps.substring(start, comma);
			if (token.equals(flag)) {
				return true;
			}
			if (comma < 0) {
				break;
			}
			start = comma + 1;
		}
		return false;
	}

	public static String extractModHash(final String caps) {
		if (caps == null || caps.isEmpty()) {
			return "";
		}
		int start = 0;
		while (start < caps.length()) {
			int comma = caps.indexOf(',', start);
			String token = comma < 0 ? caps.substring(start) : caps.substring(start, comma);
			if (token.startsWith(CAP_MOD_HASH_PREFIX)) {
				String hash = token.substring(CAP_MOD_HASH_PREFIX.length());
				return isHexToken(hash, 4, 32) ? hash.toLowerCase(Locale.ROOT) : "";
			}
			if (comma < 0) {
				break;
			}
			start = comma + 1;
		}
		return "";
	}

	public static String extractModBlobRequest(final String caps) {
		if (caps == null || caps.isEmpty()) {
			return "";
		}
		int start = 0;
		while (start < caps.length()) {
			int comma = caps.indexOf(',', start);
			String token = comma < 0 ? caps.substring(start) : caps.substring(start, comma);
			if (token.startsWith(CAP_MOD_BLOB_PREFIX)) {
				String filename = token.substring(CAP_MOD_BLOB_PREFIX.length());
				return isSafeModFilename(filename) ? filename : "";
			}
			if (comma < 0) {
				break;
			}
			start = comma + 1;
		}
		return "";
	}

	public static boolean hasInvalidModBlobRequest(final String caps) {
		if (caps == null || caps.isEmpty()) {
			return false;
		}
		int start = 0;
		while (start < caps.length()) {
			int comma = caps.indexOf(',', start);
			String token = comma < 0 ? caps.substring(start) : caps.substring(start, comma);
			if (token.startsWith(CAP_MOD_BLOB_PREFIX)) {
				String filename = token.substring(CAP_MOD_BLOB_PREFIX.length());
				if (!isSafeModFilename(filename)) {
					return true;
				}
			}
			if (comma < 0) {
				break;
			}
			start = comma + 1;
		}
		return false;
	}

	/** Prepends a Minecraft VarInt byte length prefix to {@code payload}. */
	public static byte[] frameWithVarInt(final byte[] payload) {
		return frameWithVarInt(payload, 0, payload == null ? 0 : payload.length);
	}

	public static byte[] frameWithVarInt(final byte[] payload, final int offset, final int length) {
		if (payload == null || offset < 0 || length < 0 || offset + length > payload.length) {
			throw new IllegalArgumentException("invalid frameWithVarInt bounds");
		}
		ByteArrayOutputStream out = new ByteArrayOutputStream(length + 5);
		writeVarInt(out, length);
		out.write(payload, offset, length);
		return out.toByteArray();
	}

	/**
	 * Splits a VarInt-framed buffer ({@code [VarInt len][pkt]...}) into individual unframed packet payloads.
	 * Returns {@code null} if malformed, truncated, empty, or exceeding {@code maxPacketBytes}.
	 */
	public static List<byte[]> unwrapFramedPackets(final byte[] framed, final int maxPacketBytes) {
		if (framed == null || framed.length == 0) {
			return null;
		}
		List<byte[]> packets = new ArrayList<>(2);
		int[] at = { 0 };
		try {
			while (at[0] < framed.length) {
				int len = readVarInt(framed, at);
				if (len <= 0 || len > maxPacketBytes || at[0] + len > framed.length) {
					return null;
				}
				packets.add(Arrays.copyOfRange(framed, at[0], at[0] + len));
				at[0] += len;
				if (packets.size() > 256) {
					return null;
				}
			}
		} catch (RuntimeException e) {
			return null;
		}
		return packets.isEmpty() ? null : packets;
	}

	/**
	 * Streaming VarInt frame unwrapper for guest-side {@code MCWMOD1}/{@code MCWBLB1} responses.
	 * Transparently strips the Relay/P2P outer VarInt length prefix on every incoming frame
	 * (while also tolerating raw unframed {@code 0x7F} magic payloads).
	 */
	public static final class VarIntFrameUnwrapper {
		private static final int MODE_DETECT = 0;
		private static final int MODE_VARINT = 1;
		private static final int MODE_RAW = 2;

		private final int maxFrameBytes;
		private int mode = MODE_DETECT;
		private int remaining;
		private int lenAcc;
		private int lenShift;

		public VarIntFrameUnwrapper(final int maxFrameBytes) {
			this.maxFrameBytes = Math.max(16, maxFrameBytes);
		}

		public byte[] feed(final byte[] chunk) {
			if (chunk == null || chunk.length == 0) {
				return new byte[0];
			}
			if (this.mode == MODE_DETECT) {
				// Raw unframed MCWMOD1 / MCWBLB1 starts with 0x7F ('\x7f' < 128), whose VarInt value would be 127.
				// If chunk begins with MANIFEST_MAGIC or BLOB_MAGIC directly, treat stream as raw unframed.
				if (chunk.length >= 4 && chunk[0] == 0x7F && chunk[1] == 'M' && chunk[2] == 'C' && chunk[3] == 'W') {
					this.mode = MODE_RAW;
				} else {
					this.mode = MODE_VARINT;
				}
			}
			if (this.mode == MODE_RAW) {
				return chunk;
			}
			ByteArrayOutputStream out = new ByteArrayOutputStream(chunk.length);
			int at = 0;
			while (at < chunk.length) {
				if (this.remaining > 0) {
					int n = Math.min(this.remaining, chunk.length - at);
					out.write(chunk, at, n);
					at += n;
					this.remaining -= n;
				} else {
					int b = chunk[at++] & 0xFF;
					if (this.lenShift >= 21) {
						throw new IllegalStateException("varint frame length wider than 21 bits");
					}
					this.lenAcc |= (b & 127) << this.lenShift;
					this.lenShift += 7;
					if ((b & 128) == 0) {
						int declared = this.lenAcc;
						this.lenAcc = 0;
						this.lenShift = 0;
						if (declared <= 0 || declared > this.maxFrameBytes) {
							throw new IllegalStateException("varint frame length out of bounds: " + declared);
						}
						this.remaining = declared;
					} else if (this.lenShift >= 21) {
						throw new IllegalStateException("varint frame length wider than 21 bits");
					}
				}
			}
			return out.toByteArray();
		}
	}

	public static byte[] encodeModBlobRequest(final String host, final int port, final String passwordHash, final String filename) {
		if (!isSafeModFilename(filename)) {
			throw new IllegalArgumentException("unsafe mod filename for host transfer");
		}
		String cleanHost = host == null || host.isEmpty() ? "127.0.0.1" : stripTag(host);
		if (cleanHost.length() > 48) {
			cleanHost = cleanHost.substring(0, 48);
		}
		Handshake h = new Handshake(MOD_QUERY_PROTOCOL, cleanHost, Math.max(1, Math.min(65535, port)), INTENT_STATUS);
		byte[] packet = tagHandshake(h.encode(), passwordHash, CAP_MOD_BLOB_PREFIX + filename);
		return framePacket(packet);
	}

	public static byte[] encodeModBlobHeader(final int byteLength) {
		if (byteLength < 0 || byteLength > MAX_HOST_TRANSFER_FILE_BYTES) {
			throw new IllegalArgumentException("host transfer blob size out of bounds: " + byteLength);
		}
		byte[] out = new byte[BLOB_MAGIC.length + 4];
		System.arraycopy(BLOB_MAGIC, 0, out, 0, BLOB_MAGIC.length);
		out[BLOB_MAGIC.length] = (byte)((byteLength >>> 24) & 0xFF);
		out[BLOB_MAGIC.length + 1] = (byte)((byteLength >>> 16) & 0xFF);
		out[BLOB_MAGIC.length + 2] = (byte)((byteLength >>> 8) & 0xFF);
		out[BLOB_MAGIC.length + 3] = (byte)(byteLength & 0xFF);
		return out;
	}

	public static boolean isBlobResponsePrefix(final byte[] bytes, final int offset, final int length) {
		if (bytes == null || length < 1) {
			return false;
		}
		int n = Math.min(length, BLOB_MAGIC.length);
		for (int i = 0; i < n; i++) {
			if (bytes[offset + i] != BLOB_MAGIC[i]) {
				return false;
			}
		}
		return true;
	}

	public static int expectedBlobResponseBytes(final byte[] bytes) {
		if (bytes == null || bytes.length < BLOB_MAGIC.length + 4) {
			return -1;
		}
		if (!isBlobResponsePrefix(bytes, 0, bytes.length)) {
			return -2;
		}
		int len = ((bytes[BLOB_MAGIC.length] & 0xFF) << 24)
			| ((bytes[BLOB_MAGIC.length + 1] & 0xFF) << 16)
			| ((bytes[BLOB_MAGIC.length + 2] & 0xFF) << 8)
			| (bytes[BLOB_MAGIC.length + 3] & 0xFF);
		if (len <= 0 || len > MAX_HOST_TRANSFER_FILE_BYTES) {
			return -2;
		}
		return BLOB_MAGIC.length + 4 + len;
	}

	public static byte[] tagHandshake(final byte[] packet, final String passwordHash) {
		return tagHandshake(packet, passwordHash, "");
	}

	public static byte[] tagHandshake(final byte[] packet, final String passwordHash, final String caps) {
		Handshake h = Handshake.parse(packet);
		boolean hasHash = passwordHash != null && !passwordHash.isEmpty();
		boolean hasCaps = caps != null && !caps.isEmpty();
		if (h == null || !hasHash && !hasCaps) {
			return packet;
		}
		String host = stripTag(h.host);
		String password = hasHash ? MARK + passwordHash : "";
		String tagged = host + (hasCaps ? CAPS_MARK + caps : "") + password;
		if (tagged.length() > MAX_HOST) {
			tagged = host + password;
			if (!hasHash || tagged.length() > MAX_HOST) {
				return packet;
			}
		}
		return h.withHost(tagged).encode();
	}

	public static byte[] tagFramedHandshake(final byte[] framed, final String passwordHash) {
		return tagFramedHandshake(framed, passwordHash, "");
	}

	public static byte[] tagFramedHandshake(final byte[] framed, final String passwordHash, final String caps) {
		if ((passwordHash == null || passwordHash.isEmpty()) && (caps == null || caps.isEmpty())) {
			return framed;
		}
		if (framed == null || framed.length == 0 || framed.length > MAX_HANDSHAKE_BYTES + 5) {
			return framed;
		}
		try {
			int[] at = { 0 };
			int length = readVarInt(framed, at);
			if (length <= 0 || length > MAX_HANDSHAKE_BYTES || at[0] + length != framed.length) {
				return framed;
			}
			byte[] packet = Arrays.copyOfRange(framed, at[0], framed.length);
			byte[] tagged = tagHandshake(packet, passwordHash, caps);
			if (tagged == packet) {
				return framed;
			}
			return framePacket(tagged);
		} catch (RuntimeException e) {
			return framed;
		}
	}

	public static byte[] encodeModManifestRequest(final String host, final int port, final String passwordHash) {
		String cleanHost = host == null || host.isEmpty() ? "127.0.0.1" : stripTag(host);
		if (cleanHost.length() > 64) {
			cleanHost = cleanHost.substring(0, 64);
		}
		Handshake h = new Handshake(MOD_QUERY_PROTOCOL, cleanHost, Math.max(1, Math.min(65535, port)), INTENT_STATUS);
		byte[] packet = tagHandshake(h.encode(), passwordHash, CAP_MOD_QUERY);
		return framePacket(packet);
	}

	public static byte[] encodeModManifestResponse(final String manifestJson) {
		String payload = manifestJson == null || manifestJson.isEmpty() ? "{\"v\":1,\"modded\":false,\"mods\":[]}" : manifestJson;
		byte[] utf8 = payload.getBytes(StandardCharsets.UTF_8);
		if (utf8.length > MAX_MANIFEST_BYTES) {
			return encodeModManifestError("manifest_too_large", "Host mod manifest exceeds maximum size");
		}
		byte[] out = new byte[MANIFEST_MAGIC.length + 4 + utf8.length];
		System.arraycopy(MANIFEST_MAGIC, 0, out, 0, MANIFEST_MAGIC.length);
		int n = utf8.length;
		out[MANIFEST_MAGIC.length] = (byte)((n >>> 24) & 0xFF);
		out[MANIFEST_MAGIC.length + 1] = (byte)((n >>> 16) & 0xFF);
		out[MANIFEST_MAGIC.length + 2] = (byte)((n >>> 8) & 0xFF);
		out[MANIFEST_MAGIC.length + 3] = (byte)(n & 0xFF);
		System.arraycopy(utf8, 0, out, MANIFEST_MAGIC.length + 4, utf8.length);
		return out;
	}

	public static byte[] encodeModManifestError(final String code, final String message) {
		StringBuilder sb = new StringBuilder(128);
		sb.append("{\"v\":1,\"error\":\"");
		appendJsonEscaped(sb, code == null ? "error" : code);
		sb.append("\",\"message\":\"");
		appendJsonEscaped(sb, message == null ? "" : message);
		sb.append("\"}");
		return encodeModManifestResponse(sb.toString());
	}

	public static boolean isManifestResponsePrefix(final byte[] bytes, final int offset, final int length) {
		if (bytes == null || length < 1) {
			return false;
		}
		int n = Math.min(length, MANIFEST_MAGIC.length);
		for (int i = 0; i < n; i++) {
			if (bytes[offset + i] != MANIFEST_MAGIC[i]) {
				return false;
			}
		}
		return true;
	}

	public static int expectedManifestResponseBytes(final byte[] bytes) {
		if (bytes == null || bytes.length < MANIFEST_MAGIC.length + 4) {
			return -1;
		}
		if (!isManifestResponsePrefix(bytes, 0, bytes.length)) {
			return -2;
		}
		int len = ((bytes[MANIFEST_MAGIC.length] & 0xFF) << 24)
			| ((bytes[MANIFEST_MAGIC.length + 1] & 0xFF) << 16)
			| ((bytes[MANIFEST_MAGIC.length + 2] & 0xFF) << 8)
			| (bytes[MANIFEST_MAGIC.length + 3] & 0xFF);
		if (len < 2 || len > MAX_MANIFEST_BYTES) {
			return -2;
		}
		return MANIFEST_MAGIC.length + 4 + len;
	}

	public static LanModManifest decodeModManifestResponse(final byte[] frame) {
		int total = expectedManifestResponseBytes(frame);
		if (total < 0 || frame.length < total) {
			return null;
		}
		int jsonLen = total - MANIFEST_MAGIC.length - 4;
		String json = new String(frame, MANIFEST_MAGIC.length + 4, jsonLen, StandardCharsets.UTF_8);
		return LanModManifest.parseJson(json);
	}

	private static byte[] framePacket(final byte[] packet) {
		ByteArrayOutputStream out = new ByteArrayOutputStream(packet.length + 5);
		writeVarInt(out, packet.length);
		out.write(packet, 0, packet.length);
		return out.toByteArray();
	}

	public static final class Decision {
		public final byte[] forward;
		public final byte[] reply;
		public final String caps;
		public final boolean modManifestQuery;
		public final String modBlobRequest;
		public final String modHash;
		public final int intent;
		public final boolean malformed;
		public final boolean authFailed;
		public final boolean modMismatch;

		private Decision(
				final byte[] forward,
				final byte[] reply,
				final String caps,
				final boolean modManifestQuery,
				final String modBlobRequest,
				final String modHash,
				final int intent,
				final boolean malformed,
				final boolean authFailed,
				final boolean modMismatch) {
			this.forward = forward;
			this.reply = reply;
			this.caps = caps == null ? "" : caps;
			this.modManifestQuery = modManifestQuery;
			this.modBlobRequest = modBlobRequest == null ? "" : modBlobRequest;
			this.modHash = modHash == null ? "" : modHash;
			this.intent = intent;
			this.malformed = malformed;
			this.authFailed = authFailed;
			this.modMismatch = modMismatch;
		}
	}

	public static Decision check(final byte[] packet, final String requiredHash) {
		return check(packet, requiredHash, "", "");
	}

	public static Decision check(
			final byte[] packet,
			final String requiredHash,
			final String requiredModHash,
			final String requiredModsSummary) {
		if (packet == null || packet.length == 0 || packet.length > MAX_HANDSHAKE_BYTES) {
			return new Decision(null, null, "", false, "", "", 0, true, false, false);
		}
		Handshake h = Handshake.parse(packet);
		if (h == null) {
			return new Decision(null, null, "", false, "", "", 0, true, false, false);
		}
		int mark = h.host.indexOf(MARK);
		String given = mark < 0 ? "" : h.host.substring(mark + MARK.length());
		String front = mark < 0 ? h.host : h.host.substring(0, mark);
		int capsAt = front.indexOf(CAPS_MARK);
		String caps = capsAt < 0 ? "" : front.substring(capsAt + CAPS_MARK.length());
		String host = capsAt < 0 ? front : front.substring(0, capsAt);
		byte[] clean = host.length() == h.host.length() ? packet : h.withHost(host).encode();

		if (hasInvalidModBlobRequest(caps)) {
			return new Decision(null, null, "", false, "", "", h.intent, true, false, false);
		}
		boolean isModQuery = h.intent == INTENT_STATUS && hasCap(caps, CAP_MOD_QUERY);
		String blobReq = h.intent == INTENT_STATUS ? extractModBlobRequest(caps) : "";
		String clientModHash = extractModHash(caps);
		boolean hasRequiredPass = requiredHash != null && !requiredHash.isEmpty();
		boolean passOk = !hasRequiredPass || constantTimeEquals(requiredHash, given);

		if (isModQuery) {
			if (!passOk) {
				return new Decision(null,
					encodeModManifestError(given.isEmpty() ? "need_password" : "wrong_password",
						given.isEmpty() ? NEED_PASSWORD : WRONG_PASSWORD),
					caps, true, "", clientModHash, h.intent, false, true, false);
			}
			return new Decision(null, null, caps, true, "", clientModHash, h.intent, false, false, false);
		}

		if (!blobReq.isEmpty()) {
			if (!passOk) {
				return new Decision(null,
					encodeModManifestError(given.isEmpty() ? "need_password" : "wrong_password",
						given.isEmpty() ? NEED_PASSWORD : WRONG_PASSWORD),
					caps, false, blobReq, clientModHash, h.intent, false, true, false);
			}
			return new Decision(null, null, caps, false, blobReq, clientModHash, h.intent, false, false, false);
		}

		if (h.intent != INTENT_STATUS && !passOk) {
			return new Decision(null, loginDisconnect(given.isEmpty() ? NEED_PASSWORD : WRONG_PASSWORD),
				"", false, "", "", h.intent, false, true, false);
		}

		if (h.intent != INTENT_STATUS && requiredModHash != null && !requiredModHash.isEmpty()) {
			if (!constantTimeEquals(requiredModHash, clientModHash)) {
				String summary = requiredModsSummary == null || requiredModsSummary.isEmpty()
					? "required mods" : requiredModsSummary;
				return new Decision(null,
					loginDisconnect("This LAN world requires " + summary + ". Join through LAN Worlds to confirm & sync."),
					"", false, "", clientModHash, h.intent, false, false, true);
			}
		}

		return new Decision(clean, null, caps, false, "", clientModHash, h.intent, false, false, false);
	}

	static byte[] loginDisconnect(final String text) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		writeVarInt(out, 0);
		writeString(out, "{\"text\":\"" + escapeJson(text == null ? "Disconnected" : text) + "\"}");
		return out.toByteArray();
	}

	private static String escapeJson(final String text) {
		StringBuilder sb = new StringBuilder(text.length() + 8);
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			if (c == '\\') {
				sb.append("\\\\");
			} else if (c == '"') {
				sb.append("\\\"");
			} else if (c == '\n') {
				sb.append("\\n");
			} else if (c == '\r') {
				sb.append("\\r");
			} else if (c == '\t') {
				sb.append("\\t");
			} else if (c >= 0x20) {
				sb.append(c);
			}
		}
		return sb.toString();
	}

	static String stripTag(final String host) {
		if (host == null) {
			return "";
		}
		int mark = host.indexOf(MARK);
		String front = mark < 0 ? host : host.substring(0, mark);
		int caps = front.indexOf(CAPS_MARK);
		return caps < 0 ? front : front.substring(0, caps);
	}

	public static boolean isSafeModFilename(final String filename) {
		if (filename == null || filename.isEmpty() || filename.length() > 128) {
			return false;
		}
		if (filename.startsWith(".") || filename.contains("/") || filename.contains("\\")
				|| filename.contains("..") || filename.contains(":") || filename.indexOf('\0') >= 0) {
			return false;
		}
		for (int i = 0; i < filename.length(); i++) {
			char c = filename.charAt(i);
			if (c < 0x20 || c == 0x7F || c == '<' || c == '>' || c == '"' || c == '|' || c == '?' || c == '*') {
				return false;
			}
		}
		String low = filename.toLowerCase(Locale.ROOT);
		return low.endsWith(".jar") || low.endsWith(".mcmod.zip") || low.endsWith(".zip")
			|| low.endsWith(".js") || low.endsWith(".mjs");
	}

	public static boolean isValidSha1(final String hash) {
		return isHexToken(hash, 40, 40);
	}

	public static boolean isValidSha512(final String hash) {
		return isHexToken(hash, 128, 128);
	}

	private static boolean isHexToken(final String s, final int minLen, final int maxLen) {
		if (s == null || s.length() < minLen || s.length() > maxLen) {
			return false;
		}
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
			if (!hex) {
				return false;
			}
		}
		return true;
	}

	public static boolean isTrustedModrinthUrl(final String url) {
		if (!isSafeHttpsUrl(url)) {
			return false;
		}
		String host = extractUrlHost(url);
		return "cdn.modrinth.com".equals(host)
			|| "api.modrinth.com".equals(host)
			|| host.endsWith(".modrinth.com");
	}

	public static boolean isSafeHttpsUrl(final String url) {
		if (url == null || url.length() < 12 || url.length() > 1024) {
			return false;
		}
		String trimmed = url.trim();
		if (!trimmed.toLowerCase(Locale.ROOT).startsWith("https://")) {
			return false;
		}
		for (int i = 0; i < trimmed.length(); i++) {
			char c = trimmed.charAt(i);
			if (c <= 0x20 || c == 0x7F) {
				return false;
			}
		}
		String host = extractUrlHost(trimmed);
		if (host.isEmpty() || host.contains("@") || host.equals("localhost") || host.endsWith(".local")
				|| host.equals("127.0.0.1") || host.startsWith("127.") || host.startsWith("10.")
				|| host.startsWith("192.168.") || host.startsWith("169.254.") || host.startsWith("[")) {
			return false;
		}
		return true;
	}

	private static String extractUrlHost(final String url) {
		int schemeEnd = url.indexOf("://");
		if (schemeEnd < 0) {
			return "";
		}
		int start = schemeEnd + 3;
		int end = url.length();
		for (int i = start; i < url.length(); i++) {
			char c = url.charAt(i);
			if (c == '/' || c == '?' || c == '#') {
				end = i;
				break;
			}
		}
		String authority = url.substring(start, end);
		int colon = authority.indexOf(':');
		if (colon >= 0) {
			authority = authority.substring(0, colon);
		}
		return authority.toLowerCase(Locale.ROOT);
	}

	public static final class LanModItem {
		public final String id;
		public final String name;
		public final String version;
		public final String filename;
		public final String sha512;
		public final String sha1;
		public final long size;
		public final String projectId;
		public final String versionId;
		public final String downloadUrl;
		public final String environment;
		public final boolean required;
		public final boolean serverOnly;
		public final boolean clientRequired;
		public final boolean trustedSource;
		public final boolean validHash;
		public final boolean safeFilename;
		public final boolean hostTransfer;

		public LanModItem(
				final String id,
				final String name,
				final String version,
				final String filename,
				final String sha512,
				final String sha1,
				final long size,
				final String projectId,
				final String versionId,
				final String downloadUrl,
				final String environment,
				final boolean required,
				final boolean serverOnly,
				final boolean clientRequired) {
			this(id, name, version, filename, sha512, sha1, size, projectId, versionId, downloadUrl,
				environment, required, serverOnly, clientRequired, false);
		}

		public LanModItem(
				final String id,
				final String name,
				final String version,
				final String filename,
				final String sha512,
				final String sha1,
				final long size,
				final String projectId,
				final String versionId,
				final String downloadUrl,
				final String environment,
				final boolean required,
				final boolean serverOnly,
				final boolean clientRequired,
				final boolean hostTransfer) {
			this.id = safeStr(id, 96);
			this.name = safeStr(name, 128);
			this.version = safeStr(version, 64);
			this.filename = filename == null ? "" : filename.trim();
			this.sha512 = isValidSha512(sha512) ? sha512.toLowerCase(Locale.ROOT) : "";
			this.sha1 = isValidSha1(sha1) ? sha1.toLowerCase(Locale.ROOT) : "";
			this.size = Math.max(0L, size);
			this.projectId = safeStr(projectId, 64);
			this.versionId = safeStr(versionId, 64);
			this.downloadUrl = downloadUrl == null ? "" : downloadUrl.trim();
			this.environment = safeStr(environment, 16);
			this.required = required;
			this.serverOnly = serverOnly;
			this.clientRequired = clientRequired;
			this.safeFilename = isSafeModFilename(this.filename);
			this.validHash = !this.sha512.isEmpty() || !this.sha1.isEmpty();
			this.trustedSource = isTrustedModrinthUrl(this.downloadUrl)
				|| (this.downloadUrl.isEmpty() && (!this.projectId.isEmpty() || !this.versionId.isEmpty()));
			this.hostTransfer = hostTransfer && this.safeFilename && this.validHash
				&& this.size > 0L && this.size <= MAX_HOST_TRANSFER_FILE_BYTES;
		}

		public boolean isHostTransferable() {
			return this.hostTransfer && !this.isDownloadable();
		}

		public boolean isDownloadable() {
			if (!this.safeFilename || this.size > MAX_MOD_FILE_BYTES) {
				return false;
			}
			if (!this.downloadUrl.isEmpty()) {
				return isSafeHttpsUrl(this.downloadUrl);
			}
			return !this.projectId.isEmpty() || !this.versionId.isEmpty();
		}

		public void appendJson(final StringBuilder sb) {
			sb.append("{\"id\":\"");
			appendJsonEscaped(sb, this.id);
			sb.append("\",\"name\":\"");
			appendJsonEscaped(sb, this.name);
			sb.append("\",\"version\":\"");
			appendJsonEscaped(sb, this.version);
			sb.append("\",\"filename\":\"");
			appendJsonEscaped(sb, this.filename);
			sb.append('"');
			if (!this.sha512.isEmpty()) {
				sb.append(",\"sha512\":\"");
				appendJsonEscaped(sb, this.sha512);
				sb.append('"');
			}
			if (!this.sha1.isEmpty()) {
				sb.append(",\"sha1\":\"");
				appendJsonEscaped(sb, this.sha1);
				sb.append('"');
			}
			if (this.size > 0L) {
				sb.append(",\"size\":").append(this.size);
			}
			if (!this.projectId.isEmpty()) {
				sb.append(",\"projectId\":\"");
				appendJsonEscaped(sb, this.projectId);
				sb.append('"');
			}
			if (!this.versionId.isEmpty()) {
				sb.append(",\"versionId\":\"");
				appendJsonEscaped(sb, this.versionId);
				sb.append('"');
			}
			if (!this.downloadUrl.isEmpty()) {
				sb.append(",\"downloadUrl\":\"");
				appendJsonEscaped(sb, this.downloadUrl);
				sb.append('"');
			}
			if (!this.environment.isEmpty()) {
				sb.append(",\"env\":\"");
				appendJsonEscaped(sb, this.environment);
				sb.append('"');
			}
			sb.append(",\"required\":").append(this.required);
			sb.append(",\"serverOnly\":").append(this.serverOnly);
			sb.append(",\"clientRequired\":").append(this.clientRequired);
			if (this.hostTransfer) {
				sb.append(",\"hostTransfer\":true");
			}
			sb.append('}');
		}
	}

	public static final class LanModManifest {
		public final int version;
		public final boolean modded;
		public final String syncMode;
		public final String worldName;
		public final String modpackId;
		public final String modpackSlug;
		public final String modpackName;
		public final String modpackVersion;
		public final List<LanModItem> mods;
		public final String error;
		public final String message;
		public final String canonicalJson;
		public final String sha256Prefix;
		public final long totalRequiredBytes;
		public final int rejectedUnsafeCount;

		public LanModManifest(
				final boolean modded,
				final String syncMode,
				final String worldName,
				final String modpackId,
				final String modpackSlug,
				final String modpackName,
				final String modpackVersion,
				final List<LanModItem> mods,
				final String error,
				final String message,
				final int rejectedUnsafeCount) {
			this.version = 1;
			this.modded = modded;
			this.syncMode = normalizeSyncMode(syncMode);
			this.worldName = safeStr(worldName, 96);
			this.modpackId = safeStr(modpackId, 64);
			this.modpackSlug = safeStr(modpackSlug, 96);
			this.modpackName = safeStr(modpackName, 128);
			this.modpackVersion = safeStr(modpackVersion, 64);
			this.mods = mods == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(mods));
			this.error = safeStr(error, 64);
			this.message = safeStr(message, 256);
			this.rejectedUnsafeCount = rejectedUnsafeCount;
			long bytes = 0L;
			for (LanModItem m : this.mods) {
				if (m.clientRequired && !m.serverOnly) {
					bytes += m.size;
				}
			}
			this.totalRequiredBytes = bytes;
			this.canonicalJson = serializeJson(this);
			this.sha256Prefix = this.error.isEmpty() && this.modded ? manifestHash(this.canonicalJson) : "";
		}

		public boolean hasError() {
			return !this.error.isEmpty();
		}

		public boolean hasModpack() {
			return !this.modpackName.isEmpty() || !this.modpackId.isEmpty();
		}

		public boolean hasRequiredClientMods() {
			if (!this.modded || SYNC_SERVER_ONLY.equals(this.syncMode)) {
				return false;
			}
			for (LanModItem item : this.mods) {
				if (item.clientRequired && !item.serverOnly) {
					return true;
				}
			}
			return false;
		}

		public boolean enforcesClientMods() {
			return SYNC_REQUIRED.equals(this.syncMode) && this.hasRequiredClientMods();
		}

		public String summaryLabel() {
			if (!this.modded) {
				return "";
			}
			if (this.hasModpack()) {
				return "Modpack: " + (this.modpackName.isEmpty() ? this.modpackSlug : this.modpackName)
					+ " (" + this.mods.size() + " mods)";
			}
			int clientCount = 0;
			int serverOnlyCount = 0;
			for (LanModItem item : this.mods) {
				if (item.serverOnly) {
					serverOnlyCount++;
				} else if (item.clientRequired) {
					clientCount++;
				}
			}
			if (clientCount == 0 && serverOnlyCount > 0) {
				return serverOnlyCount + " server-only mod" + (serverOnlyCount == 1 ? "" : "s");
			}
			return clientCount + " required mod" + (clientCount == 1 ? "" : "s");
		}

		public static LanModManifest empty(final String worldName) {
			return new LanModManifest(false, SYNC_REQUIRED, worldName, "", "", "", "", Collections.emptyList(), "", "", 0);
		}

		@SuppressWarnings("unchecked")
		public static LanModManifest parseJson(final String raw) {
			if (raw == null || raw.isEmpty() || raw.length() > MAX_MANIFEST_BYTES) {
				return null;
			}
			try {
				Object parsed = new BoundedJsonParser(raw).parseRoot();
				if (!(parsed instanceof Map<?, ?>)) {
					return null;
				}
				Map<String, Object> obj = (Map<String, Object>)parsed;
				String err = jsonStr(obj, "error");
				String msg = jsonStr(obj, "message");
				if (!err.isEmpty()) {
					return new LanModManifest(false, SYNC_REQUIRED, "", "", "", "", "", Collections.emptyList(), err, msg, 0);
				}
				boolean modded = jsonBool(obj, "modded", false);
				String syncMode = normalizeSyncMode(jsonStr(obj, "syncMode"));
				String worldName = jsonStr(obj, "worldName");
				String mpId = jsonStr(obj, "modpackId");
				String mpSlug = jsonStr(obj, "modpackSlug");
				String mpName = jsonStr(obj, "modpackName");
				String mpVer = jsonStr(obj, "modpackVersion");
				List<LanModItem> list = new ArrayList<>();
				java.util.Set<String> seenFiles = new java.util.HashSet<>();
				int rejected = 0;
				long totalBytes = 0L;
				int hostTransferCount = 0;
				long hostTransferBytes = 0L;
				Object modsRaw = obj.get("mods");
				if (modsRaw instanceof List<?> arr) {
					int cap = Math.min(arr.size(), MAX_MANIFEST_MODS);
					for (int i = 0; i < cap; i++) {
						Object el = arr.get(i);
						if (!(el instanceof Map<?, ?>)) {
							continue;
						}
						Map<String, Object> m = (Map<String, Object>)el;
						String filename = jsonStr(m, "filename");
						long size = jsonLong(m, "size", 0L);
						String url = jsonStr(m, "downloadUrl");
						if (!isSafeModFilename(filename) || size < 0L || size > MAX_MOD_FILE_BYTES) {
							rejected++;
							continue;
						}
						if (!seenFiles.add(filename.trim().toLowerCase(Locale.ROOT))) {
							rejected++;
							continue;
						}
						if (!url.isEmpty() && !isSafeHttpsUrl(url)) {
							rejected++;
							continue;
						}
						boolean serverOnly = jsonBool(m, "serverOnly", false);
						boolean clientReq = jsonBool(m, "clientRequired", !serverOnly);
						boolean required = jsonBool(m, "required", clientReq);
						boolean hostTransfer = jsonBool(m, "hostTransfer", false);
						if (clientReq && !serverOnly) {
							if (totalBytes + size > MAX_TOTAL_SYNC_BYTES) {
								rejected++;
								continue;
							}
							totalBytes += size;
						}
						LanModItem item = new LanModItem(
							jsonStr(m, "id"),
							jsonStr(m, "name"),
							jsonStr(m, "version"),
							filename,
							jsonStr(m, "sha512"),
							jsonStr(m, "sha1"),
							size,
							jsonStr(m, "projectId"),
							jsonStr(m, "versionId"),
							url,
							jsonStr(m, "env"),
							required,
							serverOnly,
							clientReq,
							hostTransfer
						);
						if (item.isHostTransferable()) {
							if (hostTransferCount >= MAX_HOST_TRANSFER_FILES
									|| hostTransferBytes + item.size > MAX_HOST_TRANSFER_TOTAL_BYTES) {
								rejected++;
								continue;
							}
							hostTransferCount++;
							hostTransferBytes += item.size;
						}
						list.add(item);
					}
				}
				return new LanModManifest(modded, syncMode, worldName, mpId, mpSlug, mpName, mpVer, list, "", "", rejected);
			} catch (RuntimeException e) {
				return null;
			}
		}

		private static String serializeJson(final LanModManifest m) {
			StringBuilder sb = new StringBuilder(256 + m.mods.size() * 192);
			sb.append("{\"v\":1");
			if (!m.error.isEmpty()) {
				sb.append(",\"error\":\"");
				appendJsonEscaped(sb, m.error);
				sb.append("\",\"message\":\"");
				appendJsonEscaped(sb, m.message);
				sb.append("\"}");
				return sb.toString();
			}
			sb.append(",\"modded\":").append(m.modded);
			sb.append(",\"syncMode\":\"");
			appendJsonEscaped(sb, m.syncMode);
			sb.append('"');
			if (!m.worldName.isEmpty()) {
				sb.append(",\"worldName\":\"");
				appendJsonEscaped(sb, m.worldName);
				sb.append('"');
			}
			if (!m.modpackId.isEmpty()) {
				sb.append(",\"modpackId\":\"");
				appendJsonEscaped(sb, m.modpackId);
				sb.append('"');
			}
			if (!m.modpackSlug.isEmpty()) {
				sb.append(",\"modpackSlug\":\"");
				appendJsonEscaped(sb, m.modpackSlug);
				sb.append('"');
			}
			if (!m.modpackName.isEmpty()) {
				sb.append(",\"modpackName\":\"");
				appendJsonEscaped(sb, m.modpackName);
				sb.append('"');
			}
			if (!m.modpackVersion.isEmpty()) {
				sb.append(",\"modpackVersion\":\"");
				appendJsonEscaped(sb, m.modpackVersion);
				sb.append('"');
			}
			sb.append(",\"mods\":[");
			for (int i = 0; i < m.mods.size(); i++) {
				if (i > 0) {
					sb.append(',');
				}
				m.mods.get(i).appendJson(sb);
			}
			sb.append("]}");
			return sb.toString();
		}
	}

	public static String normalizeSyncMode(final String mode) {
		if (SYNC_OPTIONAL.equals(mode) || SYNC_SERVER_ONLY.equals(mode)) {
			return mode;
		}
		return SYNC_REQUIRED;
	}

	private static String safeStr(final String value, final int maxLen) {
		if (value == null || value.isEmpty()) {
			return "";
		}
		StringBuilder sb = new StringBuilder(Math.min(value.length(), maxLen));
		for (int i = 0; i < value.length() && sb.length() < maxLen; i++) {
			char c = value.charAt(i);
			if (c < 0x20 || c == 0x7F || (c >= 0x202A && c <= 0x202E) || (c >= 0x2066 && c <= 0x2069)) {
				continue;
			}
			sb.append(c);
		}
		return sb.toString().trim();
	}

	private static void appendJsonEscaped(final StringBuilder out, final String raw) {
		if (raw == null || raw.isEmpty()) {
			return;
		}
		for (int i = 0; i < raw.length(); i++) {
			char c = raw.charAt(i);
			if (c == '"' || c == '\\') {
				out.append('\\').append(c);
			} else if (c == '\n') {
				out.append("\\n");
			} else if (c == '\r') {
				out.append("\\r");
			} else if (c == '\t') {
				out.append("\\t");
			} else if (c < 0x20 || c == 0x7F) {
				out.append("\\u00");
				out.append("0123456789abcdef".charAt((c >>> 4) & 0xF));
				out.append("0123456789abcdef".charAt(c & 0xF));
			} else {
				out.append(c);
			}
		}
	}

	private static String jsonStr(final Map<String, Object> obj, final String key) {
		Object el = obj.get(key);
		if (el instanceof String s) {
			return s;
		}
		if (el instanceof Number || el instanceof Boolean) {
			return String.valueOf(el);
		}
		return "";
	}

	private static boolean jsonBool(final Map<String, Object> obj, final String key, final boolean fallback) {
		Object el = obj.get(key);
		if (el instanceof Boolean b) {
			return b;
		}
		if (el instanceof String s) {
			if ("true".equalsIgnoreCase(s)) {
				return true;
			}
			if ("false".equalsIgnoreCase(s)) {
				return false;
			}
		}
		return fallback;
	}

	private static long jsonLong(final Map<String, Object> obj, final String key, final long fallback) {
		Object el = obj.get(key);
		if (el instanceof Number n) {
			return n.longValue();
		}
		if (el instanceof String s) {
			try {
				return Long.parseLong(s.trim());
			} catch (NumberFormatException ignored) {
			}
		}
		return fallback;
	}

	/** Dependency-free bounded-depth JSON parser immune to deeply nested JSON bomb payloads. */
	private static final class BoundedJsonParser {
		private static final int MAX_DEPTH = 8;
		private static final int MAX_ENTRIES = 1024;
		private final String src;
		private final int len;
		private int pos;
		private int totalNodes;

		BoundedJsonParser(final String src) {
			this.src = src;
			this.len = src.length();
		}

		Object parseRoot() {
			this.skipWs();
			Object val = this.parseValue(0);
			this.skipWs();
			if (this.pos != this.len) {
				throw new IllegalArgumentException("trailing json data");
			}
			return val;
		}

		private Object parseValue(final int depth) {
			if (depth > MAX_DEPTH || ++this.totalNodes > 8192) {
				throw new IllegalArgumentException("json complexity limit");
			}
			this.skipWs();
			if (this.pos >= this.len) {
				throw new IllegalArgumentException("unexpected eof");
			}
			char c = this.src.charAt(this.pos);
			if (c == '{') {
				return this.parseObject(depth + 1);
			}
			if (c == '[') {
				return this.parseArray(depth + 1);
			}
			if (c == '"') {
				return this.parseString();
			}
			if (c == 't') {
				this.expect("true");
				return Boolean.TRUE;
			}
			if (c == 'f') {
				this.expect("false");
				return Boolean.FALSE;
			}
			if (c == 'n') {
				this.expect("null");
				return null;
			}
			if (c == '-' || (c >= '0' && c <= '9')) {
				return this.parseNumber();
			}
			throw new IllegalArgumentException("invalid json char");
		}

		private Map<String, Object> parseObject(final int depth) {
			this.pos++; // '{'
			Map<String, Object> map = new LinkedHashMap<>();
			this.skipWs();
			if (this.pos < this.len && this.src.charAt(this.pos) == '}') {
				this.pos++;
				return map;
			}
			int count = 0;
			while (true) {
				if (++count > MAX_ENTRIES) {
					throw new IllegalArgumentException("json object too large");
				}
				this.skipWs();
				if (this.pos >= this.len || this.src.charAt(this.pos) != '"') {
					throw new IllegalArgumentException("expected key");
				}
				String key = this.parseString();
				this.skipWs();
				if (this.pos >= this.len || this.src.charAt(this.pos) != ':') {
					throw new IllegalArgumentException("expected colon");
				}
				this.pos++;
				Object value = this.parseValue(depth);
				map.put(key, value);
				this.skipWs();
				if (this.pos >= this.len) {
					throw new IllegalArgumentException("unterminated object");
				}
				char next = this.src.charAt(this.pos++);
				if (next == '}') {
					return map;
				}
				if (next != ',') {
					throw new IllegalArgumentException("expected comma or }");
				}
			}
		}

		private List<Object> parseArray(final int depth) {
			this.pos++; // '['
			List<Object> list = new ArrayList<>();
			this.skipWs();
			if (this.pos < this.len && this.src.charAt(this.pos) == ']') {
				this.pos++;
				return list;
			}
			int count = 0;
			while (true) {
				if (++count > MAX_ENTRIES) {
					throw new IllegalArgumentException("json array too large");
				}
				list.add(this.parseValue(depth));
				this.skipWs();
				if (this.pos >= this.len) {
					throw new IllegalArgumentException("unterminated array");
				}
				char next = this.src.charAt(this.pos++);
				if (next == ']') {
					return list;
				}
				if (next != ',') {
					throw new IllegalArgumentException("expected comma or ]");
				}
			}
		}

		private String parseString() {
			this.pos++; // '"'
			StringBuilder sb = new StringBuilder();
			while (this.pos < this.len) {
				char c = this.src.charAt(this.pos++);
				if (c == '"') {
					return sb.toString();
				}
				if (c == '\\') {
					if (this.pos >= this.len) {
						throw new IllegalArgumentException("truncated escape");
					}
					char esc = this.src.charAt(this.pos++);
					switch (esc) {
						case '"', '\\', '/' -> sb.append(esc);
						case 'b' -> sb.append('\b');
						case 'f' -> sb.append('\f');
						case 'n' -> sb.append('\n');
						case 'r' -> sb.append('\r');
						case 't' -> sb.append('\t');
						case 'u' -> {
							if (this.pos + 4 > this.len) {
								throw new IllegalArgumentException("truncated unicode escape");
							}
							int code = Integer.parseInt(this.src.substring(this.pos, this.pos + 4), 16);
							this.pos += 4;
							sb.append((char)code);
						}
						default -> throw new IllegalArgumentException("bad escape");
					}
				} else if (c < 0x20) {
					throw new IllegalArgumentException("unescaped control char");
				} else {
					sb.append(c);
				}
			}
			throw new IllegalArgumentException("unterminated string");
		}

		private Number parseNumber() {
			int start = this.pos;
			if (this.src.charAt(this.pos) == '-') {
				this.pos++;
			}
			boolean isFloat = false;
			while (this.pos < this.len) {
				char c = this.src.charAt(this.pos);
				if (c >= '0' && c <= '9') {
					this.pos++;
				} else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
					isFloat = true;
					this.pos++;
				} else {
					break;
				}
			}
			String raw = this.src.substring(start, this.pos);
			return isFloat ? Double.valueOf(raw) : Long.valueOf(raw);
		}

		private void expect(final String lit) {
			if (!this.src.startsWith(lit, this.pos)) {
				throw new IllegalArgumentException("expected " + lit);
			}
			this.pos += lit.length();
		}

		private void skipWs() {
			while (this.pos < this.len) {
				char c = this.src.charAt(this.pos);
				if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
					this.pos++;
				} else {
					break;
				}
			}
		}
	}

	static final class Handshake {
		final int protocol;
		final String host;
		final int port;
		final int intent;

		Handshake(final int protocol, final String host, final int port, final int intent) {
			this.protocol = protocol;
			this.host = host;
			this.port = port;
			this.intent = intent;
		}

		Handshake withHost(final String newHost) {
			return new Handshake(this.protocol, newHost, this.port, this.intent);
		}

		static Handshake parse(final byte[] packet) {
			if (packet == null || packet.length == 0 || packet.length > MAX_HANDSHAKE_BYTES) {
				return null;
			}
			try {
				int[] at = { 0 };
				if (readVarInt(packet, at) != 0) {
					return null;
				}
				int protocol = readVarInt(packet, at);
				int length = readVarInt(packet, at);
				if (length < 0 || length > MAX_HOST * 4 || at[0] + length + 2 > packet.length) {
					return null;
				}
				String host = new String(packet, at[0], length, StandardCharsets.UTF_8);
				at[0] += length;
				int port = (packet[at[0]] & 255) << 8 | packet[at[0] + 1] & 255;
				at[0] += 2;
				int intent = readVarInt(packet, at);
				if (at[0] != packet.length || intent < 1 || intent > 3) {
					return null;
				}
				return new Handshake(protocol, host, port, intent);
			} catch (RuntimeException e) {
				return null;
			}
		}

		byte[] encode() {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			writeVarInt(out, 0);
			writeVarInt(out, this.protocol);
			writeString(out, this.host);
			out.write(this.port >> 8 & 255);
			out.write(this.port & 255);
			writeVarInt(out, this.intent);
			return out.toByteArray();
		}
	}

	private static int readVarInt(final byte[] data, final int[] at) {
		int value = 0;
		for (int shift = 0; shift < 35; shift += 7) {
			if (at[0] >= data.length) {
				throw new IndexOutOfBoundsException();
			}
			int b = data[at[0]++] & 255;
			value |= (b & 127) << shift;
			if ((b & 128) == 0) {
				return value;
			}
		}
		throw new IllegalArgumentException("varint too long");
	}

	private static void writeVarInt(final ByteArrayOutputStream out, int value) {
		while ((value & ~127) != 0) {
			out.write(value & 127 | 128);
			value >>>= 7;
		}
		out.write(value);
	}

	private static void writeString(final ByteArrayOutputStream out, final String text) {
		byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
		writeVarInt(out, bytes.length);
		out.write(bytes, 0, bytes.length);
	}
}
