// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web.via;

import com.google.gson.JsonObject;
import com.viaversion.viaversion.ViaAPIBase;
import com.viaversion.viaversion.ViaManagerImpl;
import com.viaversion.viaversion.api.Via;
import com.viaversion.viaversion.api.ViaAPI;
import com.viaversion.viaversion.api.configuration.ViaVersionConfig;
import com.viaversion.viaversion.api.connection.ProtocolInfo;
import com.viaversion.viaversion.api.connection.UserConnection;
import com.viaversion.viaversion.api.platform.PlatformTask;
import com.viaversion.viaversion.api.platform.ViaInjector;
import com.viaversion.viaversion.api.platform.ViaPlatform;
import com.viaversion.viaversion.api.platform.ViaPlatformLoader;
import com.viaversion.viaversion.api.protocol.Protocol;
import com.viaversion.viaversion.api.protocol.ProtocolManager;
import com.viaversion.viaversion.api.protocol.ProtocolPathEntry;
import com.viaversion.viaversion.api.protocol.ProtocolPipeline;
import com.viaversion.viaversion.api.protocol.packet.State;
import com.viaversion.viaversion.api.protocol.version.ProtocolVersion;
import com.viaversion.viaversion.api.protocol.version.VersionProvider;
import com.viaversion.viaversion.api.protocol.version.VersionType;
import com.viaversion.viaversion.commands.ViaCommandHandler;
import com.viaversion.viaversion.configuration.AbstractViaConfig;
import com.viaversion.viaversion.connection.UserConnectionImpl;
import com.viaversion.viaversion.platform.ViaDecodeHandler;
import com.viaversion.viaversion.platform.ViaEncodeHandler;
import com.viaversion.viaversion.protocol.SpecialProtocolVersion;
import com.viaversion.viaversion.protocol.version.BaseVersionProvider;
import com.viaversion.viaversion.protocols.v1_12_2to1_13.blockconnections.ConnectionData;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelPromise;
import io.netty.util.AttributeKey;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.teavm.jso.browser.Window;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.web.LanServers;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.ping.ClientboundPongResponsePacket;
import net.minecraft.network.protocol.status.ClientStatusPacketListener;
import net.minecraft.network.protocol.status.ClientboundStatusResponsePacket;
import net.minecraft.network.protocol.status.ServerboundStatusRequestPacket;
import net.minecraft.server.network.EventLoopGroupHolder;
import org.jspecify.annotations.Nullable;

/**
 * Automatic in-built ViaVersion integration for connecting to older servers without a version picker.
 */
public final class WebVia implements ViaPlatform<Object>, ViaInjector, ViaPlatformLoader {
	public static final String DECODER_NAME = "via-decoder";
	public static final String ENCODER_NAME = "via-encoder";
	public static final AttributeKey<ProtocolVersion> ATTR_TARGET_PROTOCOL = AttributeKey.valueOf("web_via_target_protocol");
	public static final ThreadLocal<Boolean> IN_STATUS_PROBE = new ThreadLocal<>();

	private static final Logger LOGGER = Logger.getLogger("ViaVersion");
	private static final int DEFAULT_PORT = 25565;
	private static final long PROBE_TIMEOUT_MS = 2500L;
	private static final Map<String, Integer> SERVER_PROTOCOL_CACHE = new ConcurrentHashMap<>();
	private static final WebVia INSTANCE = new WebVia();

	private static volatile boolean initialized;
	private static volatile boolean initFailed;

	private final WebViaConfig config = new WebViaConfig();
	private final WebViaApi api = new WebViaApi();

	private WebVia() {
	}

	public static void installHooks() {
		Connection.setViaHooks(new Connection.ViaHooks() {
			@Override
			public @Nullable ChannelFuture probeThenConnect(
				final InetSocketAddress address,
				final EventLoopGroupHolder eventLoopGroupHolder,
				final Supplier<ChannelFuture> connectAction
			) {
				return WebVia.probeThenConnect(address, eventLoopGroupHolder, connectAction);
			}

			@Override
			public void attachIfOlderServer(final Channel channel, final String hostName, final int port) {
				WebVia.attachIfOlderServer(channel, hostName, port);
			}

			@Override
			public void rememberServerProtocol(final String rawAddress, final int protocol) {
				WebVia.rememberServerProtocol(rawAddress, protocol);
			}

			@Override
			public boolean isProtocolSupported(final int protocol) {
				return WebVia.isSupportedProtocol(protocol);
			}
		});
	}

	public static int clientProtocol() {
		return SharedConstants.getCurrentVersion().protocolVersion();
	}

	public static String clientVersionName() {
		return SharedConstants.getCurrentVersion().name();
	}

	public static void ensureInitialized() {
		if (initialized || initFailed) {
			return;
		}
		synchronized (WebVia.class) {
			if (initialized || initFailed) {
				return;
			}
			String step = "config.reload";
			try {
				INSTANCE.config.reload();
				step = "builder";
				ViaManagerImpl manager = ViaManagerImpl.builder()
					.platform(INSTANCE)
					.injector(INSTANCE)
					.loader(INSTANCE)
					.commandHandler(new ViaCommandHandler(false))
					.build();
				step = "Via.init";
				Via.init(manager);
				step = "manager.init";
				manager.init();
				step = "VersionProvider";
				manager.getProviders().use(VersionProvider.class, new WebVersionProvider());
				step = "onServerLoaded";
				manager.onServerLoaded();
				initialized = true;
			} catch (Throwable err) {
				initFailed = true;
				System.err.println("[WebVia] Failed to initialize internal ViaVersion at " + step + ": " + err);
				err.printStackTrace(System.err);
				LOGGER.log(Level.WARNING, "Failed to initialize internal ViaVersion at " + step + ": " + err, err);
			}
		}
	}

	public static void rememberServerProtocol(final @Nullable String rawAddress, final int protocol) {
		if (rawAddress == null || rawAddress.isEmpty() || protocol <= 0) {
			return;
		}
		String trimmed = rawAddress.trim();
		if (trimmed.indexOf("://") >= 0) {
			SERVER_PROTOCOL_CACHE.put(trimmed.toLowerCase(Locale.ROOT), protocol);
			return;
		}
		try {
			ServerAddress parsed = ServerAddress.parseString(trimmed);
			rememberServerProtocol(parsed.getHost(), parsed.getPort(), protocol);
		} catch (Throwable ignored) {
			rememberServerProtocol(trimmed, DEFAULT_PORT, protocol);
		}
	}

	public static void rememberServerProtocol(final @Nullable String host, final int port, final int protocol) {
		if (host == null || host.isEmpty() || protocol <= 0) {
			return;
		}
		SERVER_PROTOCOL_CACHE.put(normalizeKey(host, port), protocol);
	}

	public static int getKnownServerProtocol(final @Nullable String host, final int port) {
		if (host == null || host.isEmpty()) {
			return -1;
		}
		Integer direct = SERVER_PROTOCOL_CACHE.get(normalizeKey(host, port));
		if (direct != null) {
			return direct;
		}
		String trimmed = host.trim().toLowerCase(Locale.ROOT);
		Integer uriMatch = SERVER_PROTOCOL_CACHE.get(trimmed);
		return uriMatch != null ? uriMatch : -1;
	}

	public static boolean isSupportedProtocol(final int protocol) {
		if (protocol <= 0) {
			return false;
		}
		int current = clientProtocol();
		if (protocol == current) {
			return true;
		}
		if (protocol > current) {
			return false;
		}
		ensureInitialized();
		if (!initialized) {
			return false;
		}
		if (!ProtocolVersion.isRegistered(protocol)) {
			return false;
		}
		ProtocolVersion clientVer = ProtocolVersion.getProtocol(current);
		ProtocolVersion serverVer = ProtocolVersion.getProtocol(protocol);
		List<ProtocolPathEntry> path = Via.getManager().getProtocolManager().getProtocolPath(clientVer, serverVer);
		return path != null && !path.isEmpty();
	}

	public static int pickBestSupportedProtocol(final int[] serverProtocols) {
		if (serverProtocols == null || serverProtocols.length == 0) {
			return -1;
		}
		int current = clientProtocol();
		int best = -1;
		for (int p : serverProtocols) {
			if (p == current) {
				return current;
			}
			if (p > 0 && p < current && p > best && isSupportedProtocol(p)) {
				best = p;
			}
		}
		return best;
	}

	public static int parseVersionProtocolFromName(final @Nullable String rawVers) {
		if (rawVers == null || rawVers.isEmpty()) {
			return -1;
		}
		String s = rawVers.trim().toLowerCase(Locale.ROOT);
		if (s.contains("26.4.1")) return 779;
		if (s.contains("26.4")) return 778;
		if (s.contains("26.3")) return 777;
		if (s.contains("26.2")) return 776;
		if (s.contains("26.1")) return 775;
		if (s.contains("1.21.11")) return 774;
		if (s.contains("1.21.9") || s.contains("1.21.10")) return 773;
		if (s.contains("1.21.7") || s.contains("1.21.8")) return 772;
		if (s.contains("1.21.6")) return 771;
		if (s.contains("1.21.5")) return 770;
		if (s.contains("1.21.4")) return 769;
		if (s.contains("1.21.2") || s.contains("1.21.3")) return 768;
		if (s.contains("1.21.1") || s.contains("1.21")) return 767;
		if (s.contains("1.20.5") || s.contains("1.20.6")) return 766;
		if (s.contains("1.20.3") || s.contains("1.20.4")) return 765;
		if (s.contains("1.20.2")) return 764;
		if (s.contains("1.20.1") || s.contains("1.20")) return 763;
		if (s.contains("1.19.4")) return 762;
		if (s.contains("1.19.3")) return 761;
		if (s.contains("1.19.1") || s.contains("1.19.2")) return 760;
		if (s.contains("1.19")) return 759;
		if (s.contains("1.18.2")) return 758;
		if (s.contains("1.18")) return 757;
		if (s.contains("1.17.1")) return 756;
		if (s.contains("1.17")) return 755;
		if (s.contains("1.16.5") || s.contains("1.16.4")) return 754;
		if (s.contains("1.15.2")) return 578;
		if (s.contains("1.14.4")) return 498;
		if (s.contains("1.13.2")) return 404;
		if (s.contains("1.12.2")) return 340;
		if (s.contains("1.8")) return 47;
		return -1;
	}

	/**
	 * Performs a fast non-blocking STATUS ping before opening a remote PLAY connection when
	 * the server's protocol is not yet cached (e.g. Direct Connect), then invokes {@code connectAction}.
	 */
	public static @Nullable ChannelFuture probeThenConnect(
		final InetSocketAddress address,
		final EventLoopGroupHolder eventLoopGroupHolder,
		final Supplier<ChannelFuture> connectAction
	) {
		if (Boolean.TRUE.equals(IN_STATUS_PROBE.get()) || address == null || connectAction == null) {
			return null;
		}
		String host = address.getHostString();
		int port = address.getPort();
		if (host == null || host.isEmpty()
			|| LanServers.LOOPBACK.equals(host)
			|| LanServers.isP2pAddress(host, port)
			|| "Server Pinger #".regionMatches(0, Thread.currentThread().getName(), 0, 15)) {
			return null;
		}
		if (getKnownServerProtocol(host, port) > 0) {
			return null;
		}

		final boolean[] finished = { false };
		final ChannelPromise deferred = new DefaultChannelPromise(null) {
			@Override
			public boolean cancel(final boolean mayInterruptIfRunning) {
				finished[0] = true;
				return super.cancel(mayInterruptIfRunning);
			}
		};
		final Connection[] probeHolder = new Connection[1];
		final int[] timerId = new int[1];

		final Runnable finishAndConnect = () -> {
			if (finished[0]) {
				return;
			}
			finished[0] = true;
			if (timerId[0] != 0) {
				Window.clearTimeout(timerId[0]);
				timerId[0] = 0;
			}
			Connection pc = probeHolder[0];
			if (pc != null && pc.isConnected()) {
				try {
					pc.disconnect(Component.literal("ViaVersion probe complete"));
				} catch (Throwable ignored) {
				}
			}
			try {
				ChannelFuture realFuture = connectAction.get();
				if (realFuture == null) {
					deferred.tryFailure(new IllegalStateException("connect returned null"));
					return;
				}
				realFuture.addListener(f -> {
					if (f.isSuccess()) {
						deferred.trySuccess();
					} else {
						deferred.tryFailure(f.cause() != null ? f.cause() : new IllegalStateException("connect failed"));
					}
				});
			} catch (Throwable err) {
				deferred.tryFailure(err);
			}
		};

		IN_STATUS_PROBE.set(Boolean.TRUE);
		try {
			timerId[0] = Window.setTimeout(finishAndConnect::run, (int)PROBE_TIMEOUT_MS);
			Connection probeConn = Connection.connectToServer(address, eventLoopGroupHolder, null);
			probeHolder[0] = probeConn;
			ClientStatusPacketListener listener = new ClientStatusPacketListener() {
				@Override
				public void handleStatusResponse(final ClientboundStatusResponsePacket packet) {
					packet.status().version().ifPresent(v -> rememberServerProtocol(host, port, v.protocol()));
					finishAndConnect.run();
				}

				@Override
				public void handlePongResponse(final ClientboundPongResponsePacket packet) {
				}

				@Override
				public void onDisconnect(final DisconnectionDetails details) {
					finishAndConnect.run();
				}

				@Override
				public boolean isAcceptingMessages() {
					return probeConn.isConnected();
				}
			};
			probeConn.initiateServerboundStatusConnection(
				new net.minecraft.network.ServerConnectionDetails(host, port, net.minecraft.network.QueryProperties.EMPTY),
				listener
			);
			probeConn.send(ServerboundStatusRequestPacket.INSTANCE);
		} catch (Throwable ignored) {
			finishAndConnect.run();
		} finally {
			IN_STATUS_PROBE.remove();
		}
		return deferred;
	}

	/**
	 * Attaches ViaVersion decode/encode pipeline handlers onto a freshly connected remote channel
	 * before {@code ClientIntentionPacket} is emitted.
	 */
	public static boolean attachIfOlderServer(
		final @Nullable Channel channel,
		final @Nullable String host,
		final int port
	) {
		if (channel == null || host == null || LanServers.LOOPBACK.equals(host) || LanServers.isP2pAddress(host, port)) {
			return false;
		}
		int targetProto = getKnownServerProtocol(host, port);
		int current = clientProtocol();
		if (targetProto <= 0 || targetProto >= current || !isSupportedProtocol(targetProto)) {
			return false;
		}
		return attachHandlers(channel, ProtocolVersion.getProtocol(targetProto), false);
	}

	/**
	 * Configure the channel for EaglercraftX login, superseding any cached protocol hint.
	 */
	public static boolean attachToEaglerChannel(final @Nullable Channel channel, final int serverProtocol) {
		if (channel == null || !isSupportedProtocol(serverProtocol)) {
			return false;
		}
		if (serverProtocol == clientProtocol()) {
			// A retry reuses the channel; native packets must bypass both translation directions.
			if (channel.pipeline().get(DECODER_NAME) != null) {
				channel.pipeline().remove(DECODER_NAME);
			}
			if (channel.pipeline().get(ENCODER_NAME) != null) {
				channel.pipeline().remove(ENCODER_NAME);
			}
			channel.attr(ATTR_TARGET_PROTOCOL).remove();
			return true;
		}
		ProtocolVersion target = ProtocolVersion.getProtocol(serverProtocol);
		return attachHandlers(channel, target, true);
	}

	private static boolean attachHandlers(final Channel channel, final ProtocolVersion targetVersion, final boolean eaglerLoginState) {
		ensureInitialized();
		if (!initialized) {
			return false;
		}
		ProtocolVersion clientVersion = ProtocolVersion.getProtocol(clientProtocol());
		ProtocolManager pm = Via.getManager().getProtocolManager();
		List<ProtocolPathEntry> path = pm.getProtocolPath(clientVersion, targetVersion);
		if (path == null || path.isEmpty()) {
			return false;
		}

		channel.attr(ATTR_TARGET_PROTOCOL).set(targetVersion);
		ChannelHandler existingDecoder = channel.pipeline().get(DECODER_NAME);
		UserConnection user;
		if (existingDecoder instanceof ViaDecodeHandler existingHandler) {
			user = existingHandler.connection();
		} else {
			user = new UserConnectionImpl(channel, true);
			new com.viaversion.viaversion.protocol.ProtocolPipelineImpl(user);
			channel.pipeline().addAfter("splitter", DECODER_NAME, new ViaDecodeHandler(user));
			channel.pipeline().addAfter("prepender", ENCODER_NAME, new ViaEncodeHandler(user));
		}

		if (eaglerLoginState) {
			ProtocolInfo info = user.getProtocolInfo();
			info.setProtocolVersion(clientVersion);
			info.setServerProtocolVersion(targetVersion);
			info.setState(State.LOGIN);
			ProtocolPipeline pipeline = info.getPipeline();
			ProtocolVersion baseTarget = targetVersion.getVersionType() == VersionType.SPECIAL
				&& targetVersion instanceof SpecialProtocolVersion special
				? special.getBaseProtocolVersion()
				: targetVersion;
			for (Protocol<?, ?, ?, ?> base : pm.getBaseProtocols(clientVersion, baseTarget)) {
				pipeline.add(base);
			}
			@SuppressWarnings("rawtypes")
			List<Protocol> stepProtocols = new ArrayList<>(path.size());
			for (ProtocolPathEntry entry : path) {
				stepProtocols.add(entry.protocol());
				pm.completeMappingDataLoading(entry.protocol().getClass());
			}
			pipeline.add(stepProtocols);
		}
		return true;
	}

	/**
	 * Builds an inbound {@code LoginFinished}/{@code LoginSuccess} packet ({@code 0x02}) in the
	 * negotiated server protocol's wire format so ViaVersion updates state to PLAY/CONFIGURATION cleanly.
	 */
	public static byte[] encodeLoginSuccessForServerProtocol(
		final int serverProtocol,
		final UUID uuid,
		final String username
	) {
		ByteArrayOutputStream out = new ByteArrayOutputStream(80);
		writeVarInt(out, 0x02);
		if (serverProtocol <= 578) {
			// 1.7.10 - 1.15.2: String UUID (with hyphens) + String Username
			writeVarIntString(out, uuid.toString());
			writeVarIntString(out, username);
		} else if (serverProtocol <= 758) {
			// 1.16 - 1.18.2: 16-byte UUID + String Username
			writeLong(out, uuid.getMostSignificantBits());
			writeLong(out, uuid.getLeastSignificantBits());
			writeVarIntString(out, username);
		} else if (serverProtocol <= 765) {
			// 1.19 - 1.20.4: 16-byte UUID + String Username + VarInt(0) properties
			writeLong(out, uuid.getMostSignificantBits());
			writeLong(out, uuid.getLeastSignificantBits());
			writeVarIntString(out, username);
			writeVarInt(out, 0);
		} else if (serverProtocol <= 767) {
			// 1.20.5 - 1.21.1: GameProfile + boolean strictErrorHandling
			writeLong(out, uuid.getMostSignificantBits());
			writeLong(out, uuid.getLeastSignificantBits());
			writeVarIntString(out, username);
			writeVarInt(out, 0);
			out.write(0);
		} else if (serverProtocol <= 775) {
			// 1.21.2 - 26.1.2: GameProfile (no sessionId)
			writeLong(out, uuid.getMostSignificantBits());
			writeLong(out, uuid.getLeastSignificantBits());
			writeVarIntString(out, username);
			writeVarInt(out, 0);
		} else {
			// 26.2+ (776+): GameProfile + UUID sessionId
			writeLong(out, uuid.getMostSignificantBits());
			writeLong(out, uuid.getLeastSignificantBits());
			writeVarIntString(out, username);
			writeVarInt(out, 0);
			UUID sessionId = UUID.randomUUID();
			writeLong(out, sessionId.getMostSignificantBits());
			writeLong(out, sessionId.getLeastSignificantBits());
			if (serverProtocol >= 778) {
				out.write(0); // 26.4+ LOGIN_FINISHED: no additional options to apply
			}
		}
		return out.toByteArray();
	}

	private static String normalizeKey(final String host, final int port) {
		String h = host.trim().toLowerCase(Locale.ROOT);
		if (h.indexOf("://") >= 0) {
			return h;
		}
		int p = port > 0 ? port : DEFAULT_PORT;
		return h + ":" + p;
	}

	private static void writeVarInt(final ByteArrayOutputStream out, int v) {
		while ((v & ~0x7F) != 0) {
			out.write((v & 0x7F) | 0x80);
			v >>>= 7;
		}
		out.write(v & 0x7F);
	}

	private static void writeVarIntString(final ByteArrayOutputStream out, final String text) {
		byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
		writeVarInt(out, utf8.length);
		out.write(utf8, 0, utf8.length);
	}

	private static void writeLong(final ByteArrayOutputStream out, final long v) {
		for (int i = 56; i >= 0; i -= 8) {
			out.write((int)((v >>> i) & 0xFF));
		}
	}

	@Override
	public Logger getLogger() {
		return LOGGER;
	}

	@Override
	public String getPlatformName() {
		return "minecraft-web";
	}

	@Override
	public String getPlatformVersion() {
		return clientVersionName();
	}

	@Override
	public ViaAPI<Object> getApi() {
		return this.api;
	}

	@Override
	public ViaVersionConfig getConf() {
		return this.config;
	}

	@Override
	public File getDataFolder() {
		return new File("viaversion");
	}

	@Override
	public PlatformTask<?> runAsync(final Runnable runnable) {
		Window.setTimeout(runnable::run, 0);
		return NOOP_TASK;
	}

	@Override
	public PlatformTask<?> runRepeatingAsync(final Runnable runnable, final long periodTicks) {
		return NOOP_TASK;
	}

	@Override
	public PlatformTask<?> runSync(final Runnable runnable) {
		Minecraft mc = Minecraft.getInstance();
		if (mc != null) {
			mc.execute(runnable);
		} else {
			runnable.run();
		}
		return NOOP_TASK;
	}

	@Override
	public PlatformTask<?> runSync(final Runnable runnable, final long delayTicks) {
		int delayMs = (int)Math.max(0L, delayTicks * 50L);
		Window.setTimeout(() -> runSync(runnable), delayMs);
		return NOOP_TASK;
	}

	@Override
	public PlatformTask<?> runRepeatingSync(final Runnable runnable, final long periodTicks) {
		return NOOP_TASK;
	}

	@Override
	public void inject() {
	}

	@Override
	public void uninject() {
	}

	@Override
	public boolean isProxy() {
		return true;
	}

	@Override
	public ProtocolVersion getServerProtocolVersion() {
		return ProtocolVersion.getProtocol(clientProtocol());
	}

	@Override
	public SortedSet<ProtocolVersion> getServerProtocolVersions() {
		ProtocolVersion client = ProtocolVersion.getProtocol(clientProtocol());
		SortedSet<ProtocolVersion> versions = new TreeSet<>();
		for (ProtocolVersion version : ProtocolVersion.getProtocols()) {
			if (version.isKnown()
				&& version.getVersionType() == VersionType.RELEASE
				&& version.newerThanOrEqualTo(ProtocolVersion.v1_8)
				&& version.olderThanOrEqualTo(client)) {
				versions.add(version);
			}
		}
		versions.add(client);
		return versions;
	}

	@Override
	public String getEncoderName() {
		return ENCODER_NAME;
	}

	@Override
	public String getDecoderName() {
		return DECODER_NAME;
	}

	@Override
	public JsonObject getDump() {
		return new JsonObject();
	}

	@Override
	public void load() {
	}

	@Override
	public void unload() {
	}

	private static final PlatformTask<?> NOOP_TASK = () -> {};

	private static final class WebViaApi extends ViaAPIBase<Object> {
		@Override
		public ProtocolVersion getPlayerProtocolVersion(final Object player) {
			return ProtocolVersion.getProtocol(clientProtocol());
		}

		@Override
		public void sendRawPacket(final Object player, final ByteBuf packet) {
		}
	}

	private static final class WebVersionProvider extends BaseVersionProvider {
		@Override
		public ProtocolVersion getClientProtocol(final UserConnection connection) {
			return ProtocolVersion.getProtocol(clientProtocol());
		}

		@Override
		public ProtocolVersion getClosestServerProtocol(final UserConnection connection) {
			ProtocolVersion target = connection.getChannel().attr(ATTR_TARGET_PROTOCOL).get();
			return target != null ? target : ProtocolVersion.getProtocol(clientProtocol());
		}
	}

	private static final class WebViaConfig extends AbstractViaConfig {
		WebViaConfig() {
			super(new File("viaversion.yml"), LOGGER);
		}

		@Override
		public void reload() {
			Map<String, Object> root = new HashMap<>();
			Map<String, Object> disabledLimiter = new HashMap<>();
			disabledLimiter.put("enabled", Boolean.FALSE);
			root.put("packet-limiter", disabledLimiter);
			root.put("packet-size-limiter", new HashMap<>(disabledLimiter));
			Map<String, Object> logging = new HashMap<>();
			logging.put("log-blocked-joins", Boolean.FALSE);
			logging.put("log-entity-data-errors", Boolean.FALSE);
			logging.put("log-other-conversion-warnings", Boolean.FALSE);
			logging.put("log-text-component-conversion-errors", Boolean.FALSE);
			root.put("logging", logging);
			root.put("check-for-updates", Boolean.FALSE);
			root.put("simulate-pt", Boolean.FALSE);
			root.put("reduce-blockstorage-memory", Boolean.TRUE);
			this.values = root;
			this.loadFields();
		}

		@Override
		public boolean isServersideBlockConnections() {
			if (!super.isServersideBlockConnections()) {
				return false;
			}
			// Allow ConnectionData.init() to run during bootstrap, then guard against an uninitialized provider.
			return !initialized || ConnectionData.blockConnectionProvider != null;
		}

		@Override
		public boolean isCheckForUpdates() {
			return false;
		}

		@Override
		public boolean isSimulatePlayerTick() {
			return false;
		}

		@Override
		public int get1_13TabCompleteDelay() {
			return 0;
		}
	}
}
