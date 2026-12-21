// minecraft-web by chiikabu (https://github.com/chiikabu)

package io.netty.channel.websocket;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import java.io.IOException;
import java.net.InetSocketAddress;
import net.minecraft.client.web.LanServers;
import net.minecraft.client.web.RelayStore;
import net.minecraft.client.web.WebRelayAuth;
import net.minecraft.client.web.WebRelays;
import org.teavm.jso.JSBody;
import org.teavm.jso.browser.Window;

public final class JsWebSocketTransport {
	public static boolean hasUsableRelay() {
		String socketUrl = WebRelayAuth.relaySocketUrl();
		if (socketUrl == null || socketUrl.isEmpty()) {
			return false;
		}
		String current = WebRelays.current();
		if (current == null || current.isEmpty()) {
			return false;
		}
		String status = WebRelays.status(current);
		if (!RelayStore.STATUS_FAIL.equals(status)) {
			return true;
		}
		for (String relay : WebRelays.all()) {
			if (!RelayStore.STATUS_FAIL.equals(WebRelays.status(relay))) {
				return true;
			}
		}
		return false;
	}

	public static ChannelFuture connect(final String host, final int port, final ChannelHandler initializer) {
		String trimmed = host == null ? "" : host.trim();
		if (trimmed.indexOf("://") >= 0) {
			return EaglerWsSession.connect(trimmed, port, initializer);
		}
		if (LanServers.isP2pAddress(trimmed, port)) {
			return JsWispTransport.connect(trimmed, port, initializer);
		}
		if (JsDirectTcpTransport.available()) {
			return JsDirectTcpTransport.connect(trimmed, port, initializer);
		}
		if (hasUsableRelay()) {
			return JsWispTransport.connect(trimmed, port, initializer);
		}
		return connectRelaylessFallback(trimmed, port, initializer);
	}

	/**
	 * Relayless connection fallback when no relay nodes are configured (or all relays failed) and
	 * Chrome IWA DirectSockets ({@code TCPSocket}) is unavailable:
	 * <ol>
	 *   <li>For loopback LAN ports without a relay, explains Direct P2P LAN ({@code P2PO} code) or adding a relay.</li>
	 *   <li>For remote {@code host:port} servers, probes direct WebSocket ({@code wss://host:port}, and
	 *       {@code ws://host:port} on non-HTTPS pages or loopback hosts) via {@link EaglerWsSession}
	 *       (supporting both Eaglercraft WS and raw-MC-over-WS).</li>
	 *   <li>If direct WebSocket fails (raw-TCP-only server), surfaces a clear actionable error.</li>
	 * </ol>
	 */
	private static ChannelFuture connectRelaylessFallback(final String host, final int port, final ChannelHandler initializer) {
		if (LanServers.LOOPBACK.equals(host)) {
			final long lanModSession = LanServers.activeLanModSessionId();
			WebSocketChannel failed = new WebSocketChannel(InetSocketAddress.createUnresolved(host, port), true);
			if (initializer != null) {
				failed.pipeline().addLast(initializer);
			}
			failed.attach(NOOP_TRANSPORT);
			Window.setTimeout(() -> {
				if (lanModSession > 0L) {
					LanServers.endLanModSession(lanModSession);
				}
				failed.onError(
					"No relay configured for LAN code. Use Direct P2P (P2PO code) in Join with Code, or add a relay in Relays.");
			}, 0);
			return failed.connectPromise();
		}
		final boolean secure = pageIsSecure();
		// Browsers allow ws:// to loopback even from https:// pages; remote hosts on https:// require wss://.
		final String scheme = (secure && !isLoopbackHost(host)) ? "wss://" : "ws://";
		final String formattedHost = formatHostForUrl(host);
		final String uri = scheme + formattedHost + ":" + port + "/";
		final String clearFailure = relaylessErrorMessage(formattedHost, port, secure && !isLoopbackHost(host));
		ChannelHandler wrapped = new ChannelInitializer<Channel>() {
			@Override
			protected void initChannel(final Channel ch) throws Exception {
				if (initializer != null) {
					ch.pipeline().addLast(initializer);
				}
				ch.pipeline().addFirst("relayless_error", new ChannelInboundHandlerAdapter() {
					private boolean receivedAny;

					@Override
					public void channelRead(final ChannelHandlerContext ctx, final Object msg) throws Exception {
						this.receivedAny = true;
						ctx.fireChannelRead(msg);
					}

					@Override
					public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) throws Exception {
						if (!this.receivedAny && cause instanceof IOException) {
							ctx.fireExceptionCaught(new IOException(clearFailure, cause));
							return;
						}
						ctx.fireExceptionCaught(cause);
					}
				});
			}
		};
		return EaglerWsSession.connect(uri, port, wrapped);
	}

	private static final WebSocketChannel.Transport NOOP_TRANSPORT = new WebSocketChannel.Transport() {
		@Override
		public void send(final byte[] frame) {
		}

		@Override
		public void close() {
		}
	};

	public static String relaylessErrorMessage(final String host, final int port) {
		return relaylessErrorMessage(host, port, false);
	}

	public static String relaylessErrorMessage(final String host, final int port, final boolean tlsRequired) {
		if (tlsRequired) {
			return "Cannot reach " + host + ":" + port + " without a relay (no DirectSockets TCPSocket; HTTPS page requires a valid TLS wss:// endpoint). "
				+ "Use a wss:// server URL, run in Chrome IWA DirectSockets, use Direct P2P LAN, or add a relay in Relays.";
		}
		return "Cannot reach " + host + ":" + port + " without a relay (no DirectSockets TCPSocket and no WebSocket endpoint). "
			+ "Use a wss:// or ws:// server address, run in Chrome IWA DirectSockets, use Direct P2P LAN, or add a relay in Relays.";
	}

	/** Wraps bare IPv6 literals (containing ':') in brackets for valid RFC 3986 WebSocket URLs. */
	public static String formatHostForUrl(final String host) {
		if (host == null) {
			return "";
		}
		String h = host.trim();
		if (h.indexOf(':') >= 0 && !(h.startsWith("[") && h.endsWith("]"))) {
			return "[" + h + "]";
		}
		return h;
	}

	private static boolean isLoopbackHost(final String host) {
		String low = host.toLowerCase(java.util.Locale.ROOT);
		if (low.startsWith("[") && low.endsWith("]") && low.length() > 2) {
			low = low.substring(1, low.length() - 1);
		}
		return "localhost".equals(low) || "127.0.0.1".equals(low) || "::1".equals(low) || "0:0:0:0:0:0:0:1".equals(low);
	}

	@JSBody(script = "try { return String(globalThis.location && globalThis.location.protocol) === 'https:'; }"
		+ " catch (e) { return false; }")
	private static native boolean pageIsSecure();
}
