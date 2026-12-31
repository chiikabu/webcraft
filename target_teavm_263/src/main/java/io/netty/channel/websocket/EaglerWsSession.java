// minecraft-web by chiikabu (https://github.com/chiikabu)

package io.netty.channel.websocket;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSObject;
import org.teavm.jso.browser.Window;
import org.teavm.jso.typedarrays.Int8Array;
import org.teavm.jso.websocket.WebSocket;

/**
 * Direct {@code ws://} / {@code wss://} transport supporting:
 * <ol>
 *   <li><b>EaglercraftX / EaglercraftXServer</b> ({@code Accept: MOTD} server-list ping with 64x64 RGBA icon
 *       and v3 binary login handshake {@code 0x01..0x09} negotiating the Minecraft protocol).</li>
 *   <li><b>Raw TCP-over-WebSocket</b> Minecraft bridges ({@code rawPipe = true}, VarInt length-prefixed stream).</li>
 *   <li><b>{@code socket-v1}</b> single-packet-per-frame WebSocket proxies ({@code Sec-WebSocket-Protocol: socket-v1}).</li>
 * </ol>
 */
public final class EaglerWsSession implements WebSocketChannel.Transport {
	private static final int CONNECT_TIMEOUT_MS = 15000;
	private static final int ICON_WAIT_MS = 1200;

	private static final int MODE_AUTO = 0;
	private static final int MODE_EAGLER = 1;
	private static final int MODE_RAW_TCP = 2;
	private static final int MODE_SOCKET_V1 = 3;

	private static final int ST_INIT = 0;
	private static final int ST_MOTD_WAIT_JSON = 1;
	private static final int ST_MOTD_WAIT_ICON = 2;
	private static final int ST_MOTD_READY = 3;
	private static final int ST_WAIT_HELLO = 4;
	private static final int ST_EAGLER_WAIT_VER = 5;
	private static final int ST_EAGLER_WAIT_ALLOW = 6;
	private static final int ST_EAGLER_WAIT_FINISH = 7;
	private static final int ST_WAIT_LOGIN_ACK = 8;
	private static final int ST_PASSTHROUGH = 9;

	private static final Map<String, Integer> URI_MODE_CACHE = new HashMap<>();
	private static final Map<String, Integer> URI_PROTO_CACHE = new HashMap<>();

	private final WebSocketChannel channel;
	private final String uri;
	private WebSocket socket;
	private int connectTimeout;
	private int iconTimeout;
	private int mode;
	private int state = ST_INIT;
	private boolean openedOnce;
	private boolean closed;
	private boolean retriedSubproto;
	private boolean retriedRawTcp;
	private boolean retriedProtocol;

	// Buffered initial MC packets (without VarInt length prefix) for auto-detection / raw-TCP fallback
	private final List<byte[]> initialOutbound = new ArrayList<>(4);
	private int mcProtocol = net.minecraft.client.web.via.WebVia.clientProtocol();
	private int intent; // 1 = STATUS, 2 = LOGIN, 3 = TRANSFER
	private String loginUsername = "Player";
	private String acceptedUsername = "Player";
	private long acceptedUuidMsb;
	private long acceptedUuidLsb;
	private final List<byte[]> postFinishBuffer = new ArrayList<>();

	private JsonObject pendingMotdJson;
	private boolean statusResponseDelivered;

	private EaglerWsSession(final WebSocketChannel channel, final String uri, final int initialMode) {
		this.channel = channel;
		this.uri = uri;
		this.mode = initialMode;
		if (initialMode == MODE_RAW_TCP) {
			channel.setRawPipe(true);
			this.state = ST_PASSTHROUGH;
		} else if (initialMode == MODE_SOCKET_V1) {
			channel.setRawPipe(false);
			this.state = ST_PASSTHROUGH;
		}
	}

	public static ChannelFuture connect(final String host, final int port, final ChannelHandler initializer) {
		String uri = WebSocketChannel.uriFor(host, port, pageIsSecure());
		int cachedMode = URI_MODE_CACHE.getOrDefault(uri, MODE_AUTO);
		WebSocketChannel channel = new WebSocketChannel(InetSocketAddress.createUnresolved(host, port), cachedMode == MODE_RAW_TCP);
		if (initializer != null) {
			channel.pipeline().addLast(initializer);
		}
		EaglerWsSession session = new EaglerWsSession(channel, uri, cachedMode);
		Integer cachedProto = URI_PROTO_CACHE.get(uri);
		if (cachedProto != null && cachedProto > 0 && cachedProto < net.minecraft.client.web.via.WebVia.clientProtocol()) {
			session.mcProtocol = cachedProto;
		}
		channel.attach(session);
		session.openSocket(cachedMode == MODE_SOCKET_V1);
		return channel.connectPromise();
	}

	private void openSocket(final boolean useSocketV1) {
		if (this.closed) {
			return;
		}
		WebSocket ws;
		try {
			ws = useSocketV1 ? new WebSocket(this.uri, "socket-v1") : new WebSocket(this.uri);
		} catch (Throwable e) {
			this.channel.onError("cannot open " + this.uri + ": " + e);
			return;
		}
		ws.setBinaryType("arraybuffer");
		this.socket = ws;

		this.clearConnectTimeout();
		this.connectTimeout = Window.setTimeout(() -> {
			if (this.socket == ws && !this.closed) {
				this.channel.onError("timed out connecting to " + this.uri);
			}
		}, CONNECT_TIMEOUT_MS);

		final boolean[] wsOpened = { false };
		ws.onOpen(event -> {
			if (this.socket != ws || this.closed) {
				try {
					ws.close();
				} catch (Throwable ignored) {
				}
				return;
			}
			wsOpened[0] = true;
			this.clearConnectTimeout();
			if (useSocketV1) {
				this.mode = MODE_SOCKET_V1;
				this.state = ST_PASSTHROUGH;
				this.channel.setRawPipe(false);
				URI_MODE_CACHE.put(this.uri, MODE_SOCKET_V1);
			}
			if (!this.openedOnce) {
				this.openedOnce = true;
				this.channel.onOpen();
			} else if (this.retriedProtocol && this.state == ST_EAGLER_WAIT_VER) {
				this.sendEaglerClientVersion();
			} else if (this.mode == MODE_RAW_TCP) {
				this.state = ST_PASSTHROUGH;
				this.channel.setRawPipe(true);
				for (byte[] pkt : this.initialOutbound) {
					this.sendRawBytes(WebSocketChannel.withLengthPrefix(pkt));
				}
				this.initialOutbound.clear();
			} else if (this.mode == MODE_SOCKET_V1) {
				for (byte[] pkt : this.initialOutbound) {
					this.sendRawBytes(pkt);
				}
				this.initialOutbound.clear();
			}
		});

		ws.onMessage(event -> {
			if (this.socket != ws || this.closed) {
				return;
			}
			JSObject data = event.getData();
			if (isString(data)) {
				this.onTextFrame(asString(data));
			} else if (isArrayBuffer(data)) {
				this.onBinaryMessage(new Int8Array(event.getDataAsArray()).copyToJavaArray());
			}
		});

		ws.onClose(event -> {
			if (this.socket != ws || this.closed) {
				return;
			}
			this.clearConnectTimeout();
			this.clearIconTimeout();
			if (!wsOpened[0] && !useSocketV1 && !this.retriedSubproto) {
				this.retriedSubproto = true;
				this.openSocket(true);
				return;
			}
			if (wsOpened[0] && this.canFallbackToRawTcp()) {
				this.fallbackToRawTcp();
				return;
			}
			if (this.state == ST_MOTD_WAIT_ICON && this.pendingMotdJson != null && !this.statusResponseDelivered) {
				this.deliverStatusResponse(this.pendingMotdJson, null);
				return;
			}
			this.channel.onClosed("websocket closed (" + event.getCode() + ")");
		});

		ws.onError(event -> {
			if (this.socket != ws || this.closed) {
				return;
			}
			if (!wsOpened[0] && !useSocketV1 && !this.retriedSubproto) {
				// Let onClose trigger the socket-v1 fallback cleanly
				return;
			}
			if (wsOpened[0] && this.canFallbackToRawTcp()) {
				return;
			}
			this.clearConnectTimeout();
			this.clearIconTimeout();
			this.channel.onError("websocket error connecting to " + this.uri);
		});
	}

	private boolean canFallbackToRawTcp() {
		return this.mode == MODE_AUTO
			&& !this.retriedRawTcp
			&& !this.initialOutbound.isEmpty()
			&& (this.state == ST_MOTD_WAIT_JSON || this.state == ST_EAGLER_WAIT_VER);
	}

	private void fallbackToRawTcp() {
		this.retriedRawTcp = true;
		this.mode = MODE_RAW_TCP;
		this.state = ST_PASSTHROUGH;
		this.channel.setRawPipe(true);
		URI_MODE_CACHE.put(this.uri, MODE_RAW_TCP);
		this.openSocket(false);
	}

	@Override
	public void send(final byte[] frame) {
		if (this.closed) {
			return;
		}
		if (this.state == ST_PASSTHROUGH) {
			this.sendRawBytes(frame);
			return;
		}
		if (this.state == ST_WAIT_LOGIN_ACK) {
			// EaglercraftXServer already injected ServerboundLoginAcknowledged (0x03) for protocol >= 764;
			// swallow the client's duplicate LoginAcknowledged and flush buffered Configuration packets.
			boolean isLoginAck = frame.length == 1 && (frame[0] & 0xFF) == 0x03;
			this.state = ST_PASSTHROUGH;
			for (byte[] buffered : this.postFinishBuffer) {
				this.channel.onPacketFrame(buffered);
			}
			this.postFinishBuffer.clear();
			if (!isLoginAck) {
				this.sendRawBytes(frame);
			}
			return;
		}
		if (this.state == ST_INIT) {
			this.initialOutbound.add(frame);
			if (!this.parseClientIntention(frame)) {
				this.fallbackToRawTcpOrSendNow();
				return;
			}
			if (this.intent == 1) {
				this.state = ST_MOTD_WAIT_JSON;
				this.sendText("Accept: MOTD");
			} else if (this.intent == 2 || this.intent == 3) {
				this.state = ST_WAIT_HELLO;
			} else {
				this.fallbackToRawTcpOrSendNow();
			}
			return;
		}
		if (this.state == ST_MOTD_WAIT_JSON || this.state == ST_MOTD_WAIT_ICON || this.state == ST_MOTD_READY) {
			int[] pos = { 0 };
			int pktId = readVarInt(frame, pos);
			if (pktId == 0x00) {
				this.initialOutbound.add(frame);
			} else if (pktId == 0x01 && pos[0] + 8 <= frame.length) {
				byte[] pong = new byte[9];
				pong[0] = 0x01;
				System.arraycopy(frame, pos[0], pong, 1, 8);
				this.channel.onPacketFrame(pong);
			}
			return;
		}
		if (this.state == ST_WAIT_HELLO) {
			this.initialOutbound.add(frame);
			String parsedName = parseServerboundHelloName(frame);
			if (parsedName != null && !parsedName.isEmpty()) {
				this.loginUsername = parsedName;
			}
			this.state = ST_EAGLER_WAIT_VER;
			this.sendEaglerClientVersion();
		}
	}

	private void fallbackToRawTcpOrSendNow() {
		this.mode = MODE_RAW_TCP;
		this.state = ST_PASSTHROUGH;
		this.channel.setRawPipe(true);
		for (byte[] pkt : this.initialOutbound) {
			this.sendRawBytes(WebSocketChannel.withLengthPrefix(pkt));
		}
		this.initialOutbound.clear();
	}

	private void onTextFrame(final String text) {
		if (this.state != ST_MOTD_WAIT_JSON && this.state != ST_MOTD_WAIT_ICON) {
			return;
		}
		try {
			JsonElement el = JsonParser.parseString(text);
			if (!el.isJsonObject()) {
				return;
			}
			JsonObject obj = el.getAsJsonObject();
			if (!"motd".equals(strOf(obj, "type")) && !obj.has("data")) {
				return;
			}
			this.mode = MODE_EAGLER;
			URI_MODE_CACHE.put(this.uri, MODE_EAGLER);
			this.pendingMotdJson = obj;
			boolean hasIcon = obj.has("data") && obj.get("data").isJsonObject()
				&& boolOf(obj.getAsJsonObject("data"), "icon");
			if (hasIcon) {
				this.state = ST_MOTD_WAIT_ICON;
				this.clearIconTimeout();
				this.iconTimeout = Window.setTimeout(() -> {
					if (!this.closed && !this.statusResponseDelivered && this.pendingMotdJson != null) {
						this.deliverStatusResponse(this.pendingMotdJson, null);
					}
				}, ICON_WAIT_MS);
			} else {
				this.deliverStatusResponse(obj, null);
			}
		} catch (Throwable ignored) {
		}
	}

	private void deliverStatusResponse(final JsonObject motdObj, final String faviconDataUrl) {
		if (this.statusResponseDelivered || this.closed) {
			return;
		}
		this.statusResponseDelivered = true;
		this.clearIconTimeout();
		this.state = ST_MOTD_READY;

		JsonObject data = motdObj.has("data") && motdObj.get("data").isJsonObject()
			? motdObj.getAsJsonObject("data") : new JsonObject();

		StringBuilder descText = new StringBuilder();
		if (data.has("motd") && data.get("motd").isJsonArray()) {
			JsonArray lines = data.getAsJsonArray("motd");
			for (int i = 0; i < lines.size(); i++) {
				if (i > 0) {
					descText.append('\n');
				}
				if (lines.get(i) != null && !lines.get(i).isJsonNull()) {
					descText.append(lines.get(i).getAsString());
				}
			}
		} else {
			String fallback = strOf(motdObj, "name");
			descText.append(fallback.isEmpty() ? "Eaglercraft Server" : fallback);
		}

		int online = intOf(data, "online");
		int max = Math.max(online, intOf(data, "max"));
		JsonObject playersObj = new JsonObject();
		playersObj.addProperty("max", max);
		playersObj.addProperty("online", online);
		if (data.has("players") && data.get("players").isJsonArray()) {
			JsonArray sample = new JsonArray();
			JsonArray rawPlayers = data.getAsJsonArray("players");
			for (int i = 0; i < Math.min(rawPlayers.size(), 12); i++) {
				if (rawPlayers.get(i) != null && !rawPlayers.get(i).isJsonNull()) {
					String pname = rawPlayers.get(i).getAsString();
					JsonObject p = new JsonObject();
					p.addProperty("name", pname);
					p.addProperty("id", UUID.nameUUIDFromBytes(("OfflinePlayer:" + pname).getBytes(StandardCharsets.UTF_8)).toString());
					sample.add(p);
				}
			}
			playersObj.add("sample", sample);
		}

		String versName = strOf(motdObj, "vers");
		if (versName.isEmpty()) {
			versName = "Eaglercraft";
		}
		int motdProto = URI_PROTO_CACHE.containsKey(this.uri) ? URI_PROTO_CACHE.get(this.uri) : this.mcProtocol;
		int parsedVersProto = net.minecraft.client.web.via.WebVia.parseVersionProtocolFromName(versName);
		if (parsedVersProto > 0 && motdProto == net.minecraft.client.web.via.WebVia.clientProtocol()) {
			motdProto = parsedVersProto;
		}
		JsonObject versionObj = new JsonObject();
		versionObj.addProperty("name", versName);
		versionObj.addProperty("protocol", motdProto);

		JsonObject descObj = new JsonObject();
		descObj.addProperty("text", descText.toString());

		JsonObject statusJson = new JsonObject();
		statusJson.add("version", versionObj);
		statusJson.add("players", playersObj);
		statusJson.add("description", descObj);
		if (faviconDataUrl != null && faviconDataUrl.startsWith("data:image/png;base64,")) {
			statusJson.addProperty("favicon", faviconDataUrl);
		}

		this.channel.onPacketFrame(encodeVarIntStringPacket(0x00, statusJson.toString()));
	}

	private void onBinaryMessage(final byte[] bytes) {
		if (this.state == ST_PASSTHROUGH) {
			if (this.mode == MODE_RAW_TCP) {
				this.channel.onBinaryFrame(bytes);
			} else {
				this.channel.onPacketFrame(bytes);
			}
			return;
		}
		if (this.state == ST_WAIT_LOGIN_ACK) {
			this.postFinishBuffer.add(bytes);
			return;
		}
		if (this.state == ST_MOTD_WAIT_ICON) {
			String favicon = null;
			if (bytes.length == 64 * 64 * 4) {
				favicon = rgba64ToPngDataUrl(Int8Array.copyFromJavaArray(bytes));
			}
			this.deliverStatusResponse(this.pendingMotdJson, favicon);
			return;
		}
		if (bytes.length == 0) {
			return;
		}
		int id = bytes[0] & 0xFF;

		if (this.state == ST_EAGLER_WAIT_VER) {
			if (id == 0x02) {
				this.handleEaglerServerVersion(bytes);
			} else if (id == 0x03) {
				this.handleEaglerVersionMismatch(bytes);
			} else if (id == 0xFF) {
				this.handleEaglerServerError(bytes);
			} else if (id == 0x06) {
				this.handleEaglerDenyLogin(bytes);
			} else {
				this.deliverLoginDisconnect("Unexpected Eaglercraft handshake packet 0x" + Integer.toHexString(id));
			}
			return;
		}
		if (this.state == ST_EAGLER_WAIT_ALLOW) {
			if (id == 0x05) {
				this.handleEaglerAllowLogin(bytes);
			} else if (id == 0x06) {
				this.handleEaglerDenyLogin(bytes);
			} else if (id == 0xFF) {
				this.handleEaglerServerError(bytes);
			} else {
				this.deliverLoginDisconnect("Unexpected Eaglercraft login packet 0x" + Integer.toHexString(id));
			}
			return;
		}
		if (this.state == ST_EAGLER_WAIT_FINISH) {
			if (id == 0x09) {
				this.channel.setRawPipe(false);
				if (this.mcProtocol < 764 && this.channel.pipeline().get(net.minecraft.client.web.via.WebVia.DECODER_NAME) != null) {
					this.deliverLoginFinished();
					this.state = ST_PASSTHROUGH;
					for (byte[] buffered : this.postFinishBuffer) {
						this.channel.onPacketFrame(buffered);
					}
					this.postFinishBuffer.clear();
				} else {
					this.state = ST_WAIT_LOGIN_ACK;
					this.deliverLoginFinished();
				}
			} else if (id == 0x06) {
				this.handleEaglerDenyLogin(bytes);
			} else if (id == 0xFF) {
				this.handleEaglerServerError(bytes);
			}
		}
	}

	private void sendEaglerClientVersion() {
		ByteArrayOutputStream out = new ByteArrayOutputStream(64);
		out.write(0x01); // PROTOCOL_CLIENT_VERSION
		out.write(0x02); // multi-version handshake marker
		writeU16(out, 1);
		writeU16(out, 3); // Eagler handshake v3
		writeU16(out, 1);
		writeU16(out, this.mcProtocol);
		writeU8Ascii(out, "minecraft-web");
		writeU8Ascii(out, net.minecraft.client.web.via.WebVia.clientVersionName());
		out.write(0x00); // authSupported = false
		writeU8Ascii(out, this.loginUsername);
		this.sendRawBytes(out.toByteArray());
	}

	private void handleEaglerServerVersion(final byte[] b) {
		this.mode = MODE_EAGLER;
		URI_MODE_CACHE.put(this.uri, MODE_EAGLER);
		// Layout (v2/v3): u8(0x02), u16(eaglerVer), u16(mcProto), u8+brand, u8+vers, u8(authMethod), u16(saltLen), salt...
		int off = 1;
		if (b.length < 7) {
			this.deliverLoginDisconnect("Truncated Eaglercraft server version packet");
			return;
		}
		off += 2; // eaglerVer
		int serverMcProto = readU16(b, off);
		off += 2;
		int brandLen = off < b.length ? (b[off++] & 0xFF) : 0;
		off = Math.min(b.length, off + brandLen);
		int versLen = off < b.length ? (b[off++] & 0xFF) : 0;
		off = Math.min(b.length, off + versLen);
		int authMethod = off < b.length ? (b[off] & 0xFF) : 0;

		if (serverMcProto != this.mcProtocol) {
			if (net.minecraft.client.web.via.WebVia.attachToEaglerChannel(this.channel, serverMcProto)) {
				this.mcProtocol = serverMcProto;
				URI_PROTO_CACHE.put(this.uri, serverMcProto);
				net.minecraft.client.web.via.WebVia.rememberServerProtocol(this.uri, serverMcProto);
			} else {
				this.deliverLoginDisconnect("Server negotiated Minecraft protocol " + serverMcProto
					+ ", but this client uses Minecraft " + net.minecraft.client.web.via.WebVia.clientVersionName()
					+ " (protocol " + net.minecraft.client.web.via.WebVia.clientProtocol() + ").");
				return;
			}
		}
		if (authMethod != 0) {
			this.deliverLoginDisconnect("This Eaglercraft server requires authentication (method " + authMethod + ").");
			return;
		}

		// Send 0x04 CLIENT_REQUEST_LOGIN: u8(0x04), u8+username, u8+"default", u8(0 password)
		ByteArrayOutputStream out = new ByteArrayOutputStream(48);
		out.write(0x04);
		writeU8Ascii(out, this.loginUsername);
		writeU8Ascii(out, "default");
		out.write(0x00);
		this.state = ST_EAGLER_WAIT_ALLOW;
		this.sendRawBytes(out.toByteArray());
	}

	private void handleEaglerVersionMismatch(final byte[] b) {
		this.mode = MODE_EAGLER;
		URI_MODE_CACHE.put(this.uri, MODE_EAGLER);
		int[] supportedList = null;
		StringBuilder msg = new StringBuilder("Server does not support Minecraft protocol " + this.mcProtocol);
		try {
			int off = 1;
			if (off + 2 <= b.length) {
				int eagCount = readU16(b, off);
				off += 2 + eagCount * 2;
			}
			if (off + 2 <= b.length) {
				int mcCount = readU16(b, off);
				off += 2;
				if (mcCount > 0 && off + mcCount * 2 <= b.length) {
					supportedList = new int[mcCount];
					msg.append(". Supported protocols: ");
					for (int i = 0; i < mcCount; i++) {
						int p = readU16(b, off + i * 2);
						supportedList[i] = p;
						if (i < 8) {
							if (i > 0) {
								msg.append(", ");
							}
							msg.append(p);
							if (p == 47) {
								msg.append(" (1.8.8)");
							} else if (p == 340) {
								msg.append(" (1.12.2)");
							}
						}
					}
				}
			}
		} catch (Throwable ignored) {
		}
		if (!this.retriedProtocol && supportedList != null) {
			int best = net.minecraft.client.web.via.WebVia.pickBestSupportedProtocol(supportedList);
			if (best > 0 && best != this.mcProtocol && net.minecraft.client.web.via.WebVia.attachToEaglerChannel(this.channel, best)) {
				this.retriedProtocol = true;
				this.mcProtocol = best;
				URI_PROTO_CACHE.put(this.uri, best);
				net.minecraft.client.web.via.WebVia.rememberServerProtocol(this.uri, best);
				this.state = ST_EAGLER_WAIT_VER;
				WebSocket oldWs = this.socket;
				this.socket = null;
				if (oldWs != null) {
					try {
						oldWs.close();
					} catch (Throwable ignored) {
					}
				}
				this.openSocket(false);
				return;
			}
		}
		this.deliverLoginDisconnect(msg.toString());
	}

	private void handleEaglerAllowLogin(final byte[] b) {
		// Layout (v1/v2/v3): u8(0x05), u8(nameLen), ascii(name), long(msb), long(lsb)
		if (b.length < 2) {
			this.deliverLoginDisconnect("Truncated Eaglercraft allow-login packet");
			return;
		}
		int nameLen = b[1] & 0xFF;
		int off = 2;
		if (off + nameLen + 16 <= b.length) {
			this.acceptedUsername = new String(b, off, nameLen, StandardCharsets.US_ASCII);
			off += nameLen;
			this.acceptedUuidMsb = readLong(b, off);
			this.acceptedUuidLsb = readLong(b, off + 8);
		} else {
			UUID fallback = UUID.nameUUIDFromBytes(("OfflinePlayer:" + this.loginUsername).getBytes(StandardCharsets.UTF_8));
			this.acceptedUsername = this.loginUsername;
			this.acceptedUuidMsb = fallback.getMostSignificantBits();
			this.acceptedUuidLsb = fallback.getLeastSignificantBits();
		}
		this.state = ST_EAGLER_WAIT_FINISH;
		this.sendRawBytes(new byte[] { 0x08 }); // PROTOCOL_CLIENT_FINISH_LOGIN
	}

	private void handleEaglerDenyLogin(final byte[] b) {
		String reason = "Connection refused by server";
		if (b.length >= 3) {
			int len16 = readU16(b, 1);
			if (len16 > 0 && 3 + len16 <= b.length) {
				reason = new String(b, 3, len16, StandardCharsets.UTF_8);
			} else {
				int len8 = b[1] & 0xFF;
				if (len8 > 0 && 2 + len8 <= b.length) {
					reason = new String(b, 2, len8, StandardCharsets.UTF_8);
				}
			}
		}
		this.deliverLoginDisconnect(reason);
	}

	private void handleEaglerServerError(final byte[] b) {
		// Layout (v2/v3): u8(0xFF), u8(errorCode), u16(msgLen), utf8(msg)
		String reason = "Server error";
		if (b.length >= 4) {
			int len = readU16(b, 2);
			if (len > 0 && 4 + len <= b.length) {
				reason = new String(b, 4, len, StandardCharsets.UTF_8);
			}
		}
		this.deliverLoginDisconnect(reason);
	}

	private void deliverLoginFinished() {
		int clientProtocol = net.minecraft.client.web.via.WebVia.clientProtocol();
		boolean translated = this.mcProtocol < clientProtocol
			&& this.channel.pipeline().get(net.minecraft.client.web.via.WebVia.DECODER_NAME) != null;
		UUID profileUuid = new UUID(this.acceptedUuidMsb, this.acceptedUuidLsb);
		this.channel.onPacketFrame(net.minecraft.client.web.via.WebVia.encodeLoginSuccessForServerProtocol(
			translated ? this.mcProtocol : clientProtocol, profileUuid, this.acceptedUsername));
	}

	private void deliverLoginDisconnect(final String rawReason) {
		String trimmed = rawReason == null ? "" : rawReason.trim();
		String json;
		if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
			json = trimmed;
		} else {
			JsonObject obj = new JsonObject();
			obj.addProperty("text", trimmed.isEmpty() ? "Disconnected" : trimmed);
			json = obj.toString();
		}
		this.channel.onPacketFrame(encodeVarIntStringPacket(0x00, json));
		this.close();
	}

	private boolean parseClientIntention(final byte[] frame) {
		int[] pos = { 0 };
		int pktId = readVarInt(frame, pos);
		if (pktId != 0x00) {
			return false;
		}
		int proto = readVarInt(frame, pos);
		if (proto <= 0) {
			return false;
		}
		int hostLen = readVarInt(frame, pos);
		if (hostLen < 0 || pos[0] + hostLen + 2 > frame.length) {
			return false;
		}
		pos[0] += hostLen + 2; // host bytes + u16 port
		int intentVal = readVarInt(frame, pos);
		if (intentVal < 1 || intentVal > 3) {
			return false;
		}
		this.mcProtocol = proto;
		this.intent = intentVal;
		return true;
	}

	private static String parseServerboundHelloName(final byte[] frame) {
		int[] pos = { 0 };
		int pktId = readVarInt(frame, pos);
		if (pktId != 0x00) {
			return null;
		}
		int nameLen = readVarInt(frame, pos);
		if (nameLen <= 0 || nameLen > 64 || pos[0] + nameLen > frame.length) {
			return null;
		}
		return new String(frame, pos[0], nameLen, StandardCharsets.UTF_8);
	}

	private static byte[] encodeVarIntStringPacket(final int packetId, final String text) {
		byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
		ByteArrayOutputStream out = new ByteArrayOutputStream(utf8.length + 8);
		writeVarInt(out, packetId);
		writeVarInt(out, utf8.length);
		out.write(utf8, 0, utf8.length);
		return out.toByteArray();
	}

	private void sendRawBytes(final byte[] data) {
		if (this.socket != null && !this.closed) {
			try {
				this.socket.send(Int8Array.copyFromJavaArray(data));
			} catch (Throwable ignored) {
			}
		}
	}

	private void sendText(final String text) {
		if (this.socket != null && !this.closed) {
			try {
				this.socket.send(text);
			} catch (Throwable ignored) {
			}
		}
	}

	@Override
	public void close() {
		this.closed = true;
		this.clearConnectTimeout();
		this.clearIconTimeout();
		if (this.socket != null) {
			try {
				this.socket.close();
			} catch (Throwable ignored) {
			}
			this.socket = null;
		}
	}

	private void clearConnectTimeout() {
		if (this.connectTimeout != 0) {
			Window.clearTimeout(this.connectTimeout);
			this.connectTimeout = 0;
		}
	}

	private void clearIconTimeout() {
		if (this.iconTimeout != 0) {
			Window.clearTimeout(this.iconTimeout);
			this.iconTimeout = 0;
		}
	}

	private static int readVarInt(final byte[] b, final int[] pos) {
		int numRead = 0;
		int result = 0;
		while (pos[0] < b.length && numRead < 5) {
			int read = b[pos[0]++] & 0xFF;
			result |= (read & 0x7F) << (7 * numRead);
			numRead++;
			if ((read & 0x80) == 0) {
				return result;
			}
		}
		return -1;
	}

	private static void writeVarInt(final ByteArrayOutputStream out, int v) {
		while ((v & ~0x7F) != 0) {
			out.write((v & 0x7F) | 0x80);
			v >>>= 7;
		}
		out.write(v & 0x7F);
	}

	private static void writeU16(final ByteArrayOutputStream out, final int v) {
		out.write((v >>> 8) & 0xFF);
		out.write(v & 0xFF);
	}

	private static int readU16(final byte[] b, final int off) {
		return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
	}

	private static void writeU8Ascii(final ByteArrayOutputStream out, final String s) {
		byte[] bytes = s.getBytes(StandardCharsets.US_ASCII);
		int len = Math.min(255, bytes.length);
		out.write(len);
		out.write(bytes, 0, len);
	}

	private static long readLong(final byte[] b, final int off) {
		return ((long)(b[off] & 0xFF) << 56)
			| ((long)(b[off + 1] & 0xFF) << 48)
			| ((long)(b[off + 2] & 0xFF) << 40)
			| ((long)(b[off + 3] & 0xFF) << 32)
			| ((long)(b[off + 4] & 0xFF) << 24)
			| ((long)(b[off + 5] & 0xFF) << 16)
			| ((long)(b[off + 6] & 0xFF) << 8)
			| (b[off + 7] & 0xFF);
	}

	private static String strOf(final JsonObject obj, final String key) {
		JsonElement el = obj.get(key);
		return el != null && el.isJsonPrimitive() ? el.getAsString() : "";
	}

	private static int intOf(final JsonObject obj, final String key) {
		JsonElement el = obj.get(key);
		if (el != null && el.isJsonPrimitive()) {
			try {
				return el.getAsInt();
			} catch (Throwable ignored) {
			}
		}
		return 0;
	}

	private static boolean boolOf(final JsonObject obj, final String key) {
		JsonElement el = obj.get(key);
		return el != null && el.isJsonPrimitive() && el.getAsBoolean();
	}

	@JSBody(script = "try { return String(globalThis.location && globalThis.location.protocol) === 'https:'; }"
		+ " catch (e) { return false; }")
	private static native boolean pageIsSecure();

	@JSBody(params = { "data" }, script = "return typeof data === 'string';")
	private static native boolean isString(JSObject data);

	@JSBody(params = { "data" }, script = "return String(data);")
	private static native String asString(JSObject data);

	@JSBody(params = { "data" }, script = "return data instanceof ArrayBuffer;")
	private static native boolean isArrayBuffer(JSObject data);

	@JSBody(params = { "rgba" }, script = ""
		+ "try {"
		+ "  if (typeof document === 'undefined' || !rgba || rgba.length !== 16384) { return ''; }"
		+ "  var c = document.createElement('canvas'); c.width = 64; c.height = 64;"
		+ "  var ctx = c.getContext('2d'); var img = ctx.createImageData(64, 64);"
		+ "  img.data.set(new Uint8ClampedArray(rgba.buffer, rgba.byteOffset, 16384));"
		+ "  ctx.putImageData(img, 0, 0);"
		+ "  return c.toDataURL('image/png');"
		+ "} catch (e) { return ''; }")
	private static native String rgba64ToPngDataUrl(Int8Array rgba);
}
