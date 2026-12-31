"""Regression tests for WebVia wire compatibility and ViaVersion block connections."""

from __future__ import annotations

import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
JAVA = ROOT / "target_teavm_263/src/main/java"
WEB_VIA = JAVA / "net/minecraft/client/web/via/WebVia.java"
EAGLER = JAVA / "io/netty/channel/websocket/EaglerWsSession.java"
VIA_ASSETS = ROOT / "target_teavm_263/build/viaversion-assets"


def _find_viaversion_runtime_jars() -> list[Path]:
    jars: list[Path] = []
    gradle_cache = Path(os.getenv("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"
    if gradle_cache.is_dir():
        for group_artifact in (
            "com.viaversion/viaversion-common",
            "it.unimi.dsi/fastutil",
            "com.google.guava/guava",
            "com.google.code.gson/gson",
            "org.yaml/snakeyaml",
            "io.netty/netty-buffer",
            "io.netty/netty-codec",
            "io.netty/netty-codec-base",
            "io.netty/netty-common",
            "io.netty/netty-transport",
            "org.checkerframework/checker-qual",
        ):
            pkg_dir = gradle_cache / group_artifact
            if not pkg_dir.is_dir():
                continue
            matches = sorted(
                p for p in pkg_dir.rglob("*.jar")
                if not p.name.endswith(("-sources.jar", "-javadoc.jar"))
            )
            if matches:
                jars.append(matches[-1])
    return jars


def _find_java_bin() -> str | None:
    for env_var in ("JDK25_HOME", "JDK17_HOME", "JAVA_HOME"):
        home = os.getenv(env_var)
        if home:
            java = shutil.which("java", path=str(Path(home) / "bin"))
            if java:
                return java
    return shutil.which("java")


class WebViaTests(unittest.TestCase):
    def test_webvia_proxy_protocol_range_and_guard(self) -> None:
        src = WEB_VIA.read_text(encoding="utf-8")
        self.assertRegex(
            src,
            r"public\s+boolean\s+isProxy\s*\(\s*\)\s*\{\s*return\s+true\s*;\s*\}",
            "WebVia must report isProxy()=true so ViaManagerImpl loads the full protocol range",
        )
        self.assertIn(
            "public SortedSet<ProtocolVersion> getServerProtocolVersions()",
            src,
            "WebVia must expose getServerProtocolVersions() including ProtocolVersion.v1_8",
        )
        self.assertIn("ProtocolVersion.v1_8", src)
        self.assertIn('"reduce-blockstorage-memory", Boolean.TRUE', src)
        self.assertIn("ConnectionData.blockConnectionProvider != null", src)

    def test_version_detection_and_login_frames(self) -> None:
        java = _find_java_bin()
        if not java:
            self.skipTest("JDK not present")

        # Run the actual codecs and Eagler dispatch without Minecraft, TeaVM or a server.
        def method(src: str, signature: str) -> str:
            start = src.index(signature)
            return src[start:src.index("\n\t}", start) + 3].replace("@Nullable ", "")

        via = WEB_VIA.read_text(encoding="utf-8")
        eagler = EAGLER.read_text(encoding="utf-8")
        methods = "\n".join(method(via, signature) for signature in (
            "public static int pickBestSupportedProtocol(",
            "public static boolean attachToEaglerChannel(",
            "public static int parseVersionProtocolFromName(",
            "public static byte[] encodeLoginSuccessForServerProtocol(",
            "private static void writeVarInt(",
            "private static void writeVarIntString(",
            "private static void writeLong(",
        ))
        dispatch = "\n".join(method(eagler, signature) for signature in (
            "private void deliverLoginFinished()",
            "private void handleEaglerVersionMismatch(",
            "private static int readU16(",
        ))
        probe = WIRE_PROBE_JAVA.replace("/* codecs */", methods).replace("/* dispatch */", dispatch)
        with tempfile.TemporaryDirectory() as tmp:
            harness = Path(tmp) / "net/minecraft/client/web/via/WebVia.java"
            harness.parent.mkdir(parents=True)
            harness.write_text(probe, encoding="utf-8")
            proc = subprocess.run([java, "-ea", str(harness)], capture_output=True, text=True, timeout=30)
            self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)

    def test_live_113_respawn_and_block_connections(self) -> None:
        java = _find_java_bin()
        jars = _find_viaversion_runtime_jars()
        has_common = any("viaversion-common-" in p.name for p in jars)
        has_guava = any("guava-" in p.name for p in jars)
        has_netty = any("netty-buffer-" in p.name for p in jars)
        if not (java and has_common and has_guava and has_netty):
            self.skipTest("ViaVersion runtime jars or JDK not present")

        cp_entries = [str(p) for p in jars]
        if VIA_ASSETS.is_dir():
            cp_entries.insert(0, str(VIA_ASSETS))
        cp = os.pathsep.join(cp_entries)
        with tempfile.TemporaryDirectory() as tmp:
            harness = Path(tmp) / "WebVia113Probe.java"
            harness.write_text(LIVE_PROBE_JAVA, encoding="utf-8")
            proc = subprocess.run(
                [java, "-ea", "-cp", cp, str(harness)],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            if proc.returncode != 0:
                self.fail(
                    f"WebVia 1.13 probe failed (exit {proc.returncode}):\n"
                    f"STDOUT:\n{proc.stdout}\nSTDERR:\n{proc.stderr}"
                )


WIRE_PROBE_JAVA = r"""
package net.minecraft.client.web.via;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

public class WebVia {
    static final String DECODER_NAME = "via-decoder", ENCODER_NAME = "via-encoder";
    static final String ATTR_TARGET_PROTOCOL = "target";
    static int clientProtocol() { return 779; }
    static boolean isSupportedProtocol(int protocol) { return protocol >= 47 && protocol <= clientProtocol(); }
    record ProtocolVersion(int id) {
        static ProtocolVersion getProtocol(int id) { return new ProtocolVersion(id); }
    }
    static boolean attachHandlers(Channel ch, ProtocolVersion target, boolean login) {
        assert login && target.id() < clientProtocol();
        ch.target = target;
        ch.decoder = ch.encoder = true;
        return true;
    }
    /* codecs */

    static final UUID PROFILE = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff");
    final long acceptedUuidMsb = PROFILE.getMostSignificantBits();
    final long acceptedUuidLsb = PROFILE.getLeastSignificantBits();
    final String acceptedUsername = "A\u00e9";
    int mcProtocol;
    static final int MODE_EAGLER = 1, ST_EAGLER_WAIT_VER = 2;
    static final java.util.Map<String, Integer> URI_MODE_CACHE = new java.util.HashMap<>();
    static final java.util.Map<String, Integer> URI_PROTO_CACHE = new java.util.HashMap<>();
    static int remembered;
    static void rememberServerProtocol(String uri, int version) { remembered = version; }
    final String uri = "wss://example.invalid";
    int mode, state, opens, disconnects;
    boolean retriedProtocol;
    static class WebSocket { void close() {} }
    WebSocket socket = new WebSocket();
    void openSocket(boolean v1) { assert !v1 && socket == null; opens++; }
    void deliverLoginDisconnect(String message) { disconnects++; }
    final Channel channel = new Channel();
    static class Channel {
        boolean decoder, encoder;
        ProtocolVersion target;
        byte[] frame;
        Channel pipeline() { return this; }
        Channel attr(String key) { assert ATTR_TARGET_PROTOCOL.equals(key); return this; }
        void remove() { target = null; }
        Object get(String key) { return (DECODER_NAME.equals(key) ? decoder : encoder) ? this : null; }
        void remove(String key) {
            assert get(key) != null;
            if (DECODER_NAME.equals(key)) decoder = false; else encoder = false;
        }
        void onPacketFrame(byte[] frame) { this.frame = frame; }
    }
    /* dispatch */

    public static void main(String[] args) {
        assert parseVersionProtocolFromName("Proxy 26.3 - 26.4.1") == 779 : "26.4.1";
        assert parseVersionProtocolFromName("Proxy 26.3 - 26.4") == 778 : "26.4";
        assert parseVersionProtocolFromName("26.3") == 777;
        assert parseVersionProtocolFromName("26.2") == 776;
        assert parseVersionProtocolFromName("26.1.2") == 775;
        assert parseVersionProtocolFromName("1.21.11") == 774;
        assert parseVersionProtocolFromName("1.8") == 47;
        assert parseVersionProtocolFromName(null) == -1;
        WebVia session = new WebVia();
        Channel ch = session.channel;
        assert attachToEaglerChannel(ch, 777);
        assert !attachToEaglerChannel(ch, 780) && ch.decoder && ch.encoder && ch.target.id() == 777;
        session.mcProtocol = 777;
        byte[] mismatch = {3, 0, 1, 0, 3, 0, 3, 3, 9, 3, 11, 3, 10}; // v3; 777, 779, 778
        session.handleEaglerVersionMismatch(mismatch);
        assert session.mcProtocol == 779 && session.opens == 1 && session.disconnects == 0 : "retry native after cached 26.3";
        assert URI_PROTO_CACHE.get(session.uri) == 779 && remembered == 779;
        assert !ch.decoder && !ch.encoder && ch.target == null : "stale Via handlers";
        session.handleEaglerVersionMismatch(mismatch);
        assert session.opens == 1 && session.disconnects == 1 : "bounded retry";
        assert attachToEaglerChannel(ch, 779) : "native without prior Via handlers";
        for (int protocol : new int[]{779, 778, 777, 776, 775, 768, 767, 766, 765, 759, 758, 578, 47}) {
            session.mcProtocol = protocol;
            session.channel.decoder = protocol < clientProtocol();
            session.channel.frame = null;
            session.deliverLoginFinished();
            checkFrame(protocol, session.channel.frame);
        }
        // No decoder: the client must receive its own format, even for a cached older protocol.
        session.channel.decoder = false;
        session.deliverLoginFinished();
        checkFrame(779, session.channel.frame);
    }

    static void checkFrame(int protocol, byte[] frame) {
        String uuid = protocol <= 578 ? "24" + HexFormat.of().formatHex(PROFILE.toString().getBytes(StandardCharsets.US_ASCII))
                                     : "00112233445566778899aabbccddeeff";
        String expected = "02" + uuid + "0341c3a9"; // packet ID, UUID, UTF-8 name
        if (protocol >= 759) expected += "00"; // no properties
        if (protocol == 766 || protocol == 767) expected += "00"; // strict error handling
        if (protocol >= 776) expected += "[0-9a-f]{32}"; // session UUID
        if (protocol >= 778) expected += "00"; // 26.4+ options
        String actual = HexFormat.of().formatHex(frame);
        assert actual.matches(expected) : protocol + ": " + actual + " expected " + expected;
    }
}
"""


LIVE_PROBE_JAVA = r"""
import com.viaversion.viaversion.libs.gson.JsonObject;
import com.viaversion.viaversion.ViaAPIBase;
import com.viaversion.viaversion.ViaManagerImpl;
import com.viaversion.viaversion.api.Via;
import com.viaversion.viaversion.api.ViaAPI;
import com.viaversion.viaversion.api.configuration.ViaVersionConfig;
import com.viaversion.viaversion.api.connection.UserConnection;
import com.viaversion.viaversion.api.platform.PlatformTask;
import com.viaversion.viaversion.api.platform.ViaInjector;
import com.viaversion.viaversion.api.platform.ViaPlatform;
import com.viaversion.viaversion.api.platform.ViaPlatformLoader;
import com.viaversion.viaversion.api.protocol.packet.PacketWrapper;
import com.viaversion.viaversion.api.protocol.version.ProtocolVersion;
import com.viaversion.viaversion.api.protocol.version.VersionType;
import com.viaversion.viaversion.api.type.Types;
import com.viaversion.viaversion.commands.ViaCommandHandler;
import com.viaversion.viaversion.configuration.AbstractViaConfig;
import com.viaversion.viaversion.connection.UserConnectionImpl;
import com.viaversion.viaversion.protocol.ProtocolPipelineImpl;
import com.viaversion.viaversion.protocols.v1_12_2to1_13.Protocol1_12_2To1_13;
import com.viaversion.viaversion.protocols.v1_12_2to1_13.blockconnections.ConnectionData;
import com.viaversion.viaversion.protocols.v1_12_2to1_13.blockconnections.providers.PacketBlockConnectionProvider;
import com.viaversion.viaversion.protocols.v1_12_2to1_13.storage.BlockConnectionStorage;
import com.viaversion.viaversion.protocols.v1_12to1_12_1.packet.ClientboundPackets1_12_1;
import java.io.File;
import java.util.HashMap;
import java.util.Map;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class WebVia113Probe implements ViaPlatform<Object>, ViaInjector, ViaPlatformLoader {
    private static final Logger LOGGER = Logger.getLogger("WebViaProbe");
    private static final PlatformTask<?> NOOP = () -> {};
    private static volatile boolean initialized;
    private final ProbeConfig config = new ProbeConfig();
    private final ViaAPI<Object> api = new ViaAPIBase<>() {
        @Override
        public ProtocolVersion getPlayerProtocolVersion(Object player) {
            return ProtocolVersion.v26_4_1;
        }
        @Override
        public void sendRawPacket(Object player, io.netty.buffer.ByteBuf packet) {}
    };

    public static void main(String[] args) throws Exception {
        LOGGER.setLevel(Level.WARNING);
        WebVia113Probe probe = new WebVia113Probe();
        probe.config.reload();
        ViaManagerImpl manager = ViaManagerImpl.builder()
            .platform(probe)
            .injector(probe)
            .loader(probe)
            .commandHandler(new ViaCommandHandler(false))
            .build();
        Via.init(manager);
        manager.init();
        manager.onServerLoaded();
        initialized = true;

        var protocols = manager.getProtocolManager();
        var to264 = protocols.getProtocolPath(ProtocolVersion.v26_4_1, ProtocolVersion.v26_4);
        var to263 = protocols.getProtocolPath(ProtocolVersion.v26_4_1, ProtocolVersion.v26_3);
        if (to264 == null || to264.size() != 1 || to263 == null || to263.size() != 2) {
            throw new AssertionError("Missing ViaVersion path from 26.4.1 to 26.4 or 26.3");
        }
        ProtocolVersion lowest = Via.getAPI().getServerVersion().lowestSupportedProtocolVersion();
        if (!lowest.olderThanOrEqualTo(ProtocolVersion.v1_12_2)) {
            throw new AssertionError("Expected lowest supported protocol <= 1.12.2, got " + lowest);
        }
        // Wait for Protocol1_12_2To1_13's async mapping/block-connection init before inspecting ConnectionData.
        Protocol1_12_2To1_13 proto = manager.getProtocolManager().getProtocol(Protocol1_12_2To1_13.class);
        if (proto == null) {
            throw new AssertionError("Protocol1_12_2To1_13 not registered");
        }
        manager.getProtocolManager().completeMappingDataLoading(Protocol1_12_2To1_13.class);
        if (!(ConnectionData.blockConnectionProvider instanceof PacketBlockConnectionProvider)) {
            throw new AssertionError("ConnectionData.blockConnectionProvider was not initialized: "
                + ConnectionData.blockConnectionProvider);
        }
        if (!Via.getConfig().isReduceBlockStorageMemory()) {
            throw new AssertionError("Expected reduce-blockstorage-memory=true");
        }
        if (!Via.getConfig().isServersideBlockConnections()) {
            throw new AssertionError("Expected isServersideBlockConnections()=true");
        }

        // Exercise Protocol1_12_2To1_13 RESPAWN handler (EntityPacketRewriter1_13$2) on dimension switch.
        io.netty.channel.embedded.EmbeddedChannel channel = new io.netty.channel.embedded.EmbeddedChannel();
        UserConnection user = new UserConnectionImpl(channel, true);
        new ProtocolPipelineImpl(user);
        user.getProtocolInfo().getPipeline().add(proto);
        if (user.get(BlockConnectionStorage.class) == null) {
            throw new AssertionError("BlockConnectionStorage missing from UserConnection");
        }
        ConnectionData.clearBlockStorage(user);

        for (int dim : new int[]{0, -1}) {
            io.netty.buffer.ByteBuf buf = io.netty.buffer.Unpooled.buffer();
            buf.writeInt(dim);
            buf.writeByte(1); // difficulty
            buf.writeByte(0); // gamemode
            Types.STRING.write(buf, "default"); // level type
            PacketWrapper respawn = PacketWrapper.create(ClientboundPackets1_12_1.RESPAWN, buf, user);
            try {
                proto.transform(com.viaversion.viaversion.api.protocol.packet.Direction.CLIENTBOUND,
                    com.viaversion.viaversion.api.protocol.packet.State.PLAY, respawn);
            } catch (Throwable t) {
                t.printStackTrace(System.err);
                throw t;
            }
            buf.release();
        }

        // Verify defensive post-init guard prevents NPE if provider were ever absent.
        ConnectionData.blockConnectionProvider = null;
        if (Via.getConfig().isServersideBlockConnections()) {
            throw new AssertionError("Guard failed: isServersideBlockConnections() stayed true with null provider");
        }
        System.out.println("WebVia113Probe OK");
    }

    @Override public boolean isProxy() { return true; }
    @Override public Logger getLogger() { return LOGGER; }
    @Override public String getPlatformName() { return "minecraft-web-test"; }
    @Override public String getPlatformVersion() { return "26.4.1"; }
    @Override public ViaAPI<Object> getApi() { return api; }
    @Override public ViaVersionConfig getConf() { return config; }
    @Override public File getDataFolder() { return new File("."); }
    @Override public PlatformTask<?> runAsync(Runnable r) { r.run(); return NOOP; }
    @Override public PlatformTask<?> runRepeatingAsync(Runnable r, long p) { return NOOP; }
    @Override public PlatformTask<?> runSync(Runnable r) { r.run(); return NOOP; }
    @Override public PlatformTask<?> runSync(Runnable r, long d) { r.run(); return NOOP; }
    @Override public PlatformTask<?> runRepeatingSync(Runnable r, long p) { return NOOP; }
    @Override public void inject() {}
    @Override public void uninject() {}
    @Override public ProtocolVersion getServerProtocolVersion() { return ProtocolVersion.v26_4_1; }
    @Override
    public SortedSet<ProtocolVersion> getServerProtocolVersions() {
        ProtocolVersion client = ProtocolVersion.v26_4_1;
        SortedSet<ProtocolVersion> versions = new TreeSet<>();
        for (ProtocolVersion v : ProtocolVersion.getProtocols()) {
            if (v.isKnown()
                && v.getVersionType() == VersionType.RELEASE
                && v.newerThanOrEqualTo(ProtocolVersion.v1_8)
                && v.olderThanOrEqualTo(client)) {
                versions.add(v);
            }
        }
        versions.add(client);
        return versions;
    }
    @Override public JsonObject getDump() { return new JsonObject(); }
    @Override public void load() {}
    @Override public void unload() {}

    private static final class ProbeConfig extends AbstractViaConfig {
        ProbeConfig() { super(new File("viaversion.yml"), LOGGER); }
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
            return !initialized || ConnectionData.blockConnectionProvider != null;
        }
    }
}
"""


if __name__ == "__main__":
    unittest.main()
