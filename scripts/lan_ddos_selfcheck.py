#!/usr/bin/env python3
"""LAN Anti-DDoS, LAN Commands/Gamemode, Server-Side Mods, Modded LAN Sync,
Relayless Fallback, & Per-World Client-Only Mod Exclusion Self-Check.

Modes:
  default    Run live Java stress tests on LanGate/LanBatchReader/WispCodec/WispHostSession
             + JS relayless checks + static/contract checks (report pending Pass 1 contracts as WARN)
  --strict   Require all Pass 1 contracts (Anti-DDoS caps, LanModConfirmScreen, WorldModProfile,
             relayless fallback, server-side LAN mods, LAN commands/gamemode) to PASS.
"""

from __future__ import annotations

import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
JAVA_WEB = REPO / "target_teavm_263" / "src" / "main" / "java" / "net" / "minecraft" / "client" / "web"
JAVA_SERVER = REPO / "target_teavm_263" / "src" / "main" / "java" / "net" / "minecraft" / "server"
JAVA_RELAY = REPO / "target_teavm_263" / "src" / "main" / "java" / "io" / "netty" / "channel" / "relay"
WASM_GC = REPO / "target_teavm_263" / "wasm-gc"
PORT263 = REPO / "port263" / "java"

def _find_tool(name: str, extra: list[Path]) -> Path:
    found = shutil.which(name)
    if found:
        return Path(found)
    for cand in extra:
        if cand.is_file():
            return cand
    return Path(name)


_HOME = Path.home()
_EXE = ".exe" if os.name == "nt" else ""
_JH = [Path(os.environ["JAVA_HOME"])] if os.environ.get("JAVA_HOME") else []
JAVAC_25 = _find_tool("javac", [*[p / "bin" / f"javac{_EXE}" for p in _JH], _HOME / "Tools" / "jdk-25" / "bin" / f"javac{_EXE}"])
JAVA_25 = _find_tool("java", [*[p / "bin" / f"java{_EXE}" for p in _JH], _HOME / "Tools" / "jdk-25" / "bin" / f"java{_EXE}"])
NODE_BIN = _find_tool("node", [_HOME / "AppData" / "Local" / "nodejs" / f"node{_EXE}"])

# Minimal Netty stubs so we can compile & stress-test REAL WispHostSession + RelayHostChannel
# + WispCodec + LanGate + LanBatchReader directly under JDK 25 without needing Gradle runtime!
NETTY_STUBS = {
    "io/netty/buffer/ByteBuf.java": """
package io.netty.buffer;
public abstract class ByteBuf {
    public abstract int readableBytes();
    public abstract boolean isReadable();
    public abstract byte readByte();
    public abstract ByteBuf readBytes(byte[] dst, int dstIndex, int length);
    public abstract ByteBuf getBytes(int index, byte[] dst, int dstIndex, int length);
    public abstract int readerIndex();
    public abstract ByteBuf readerIndex(int idx);
    public abstract int writerIndex();
    public abstract byte getByte(int index);
    public abstract int refCnt();
    public abstract boolean release();
    public abstract ByteBuf retain();
    public abstract byte[] array();
    public abstract int arrayOffset();
    public abstract boolean hasArray();
}
""",
    "io/netty/buffer/Unpooled.java": """
package io.netty.buffer;
public final class Unpooled {
    public static ByteBuf wrappedBuffer(byte[] bytes) { return new SimpleBuf(bytes); }
    static final class SimpleBuf extends ByteBuf {
        private final byte[] data;
        private int rIdx;
        private int refs = 1;
        SimpleBuf(byte[] d) { this.data = d == null ? new byte[0] : d; }
        public int readableBytes() { return data.length - rIdx; }
        public boolean isReadable() { return rIdx < data.length; }
        public byte readByte() { return data[rIdx++]; }
        public ByteBuf readBytes(byte[] dst, int dstIndex, int length) {
            System.arraycopy(data, rIdx, dst, dstIndex, length);
            rIdx += length;
            return this;
        }
        public ByteBuf getBytes(int index, byte[] dst, int dstIndex, int length) {
            System.arraycopy(data, index, dst, dstIndex, length);
            return this;
        }
        public int readerIndex() { return rIdx; }
        public ByteBuf readerIndex(int idx) { this.rIdx = idx; return this; }
        public int writerIndex() { return data.length; }
        public byte getByte(int index) { return data[index]; }
        public int refCnt() { return refs; }
        public boolean release() { refs--; return refs <= 0; }
        public ByteBuf retain() { refs++; return this; }
        public byte[] array() { return data; }
        public int arrayOffset() { return 0; }
        public boolean hasArray() { return true; }
    }
}
""",
    "io/netty/util/ReferenceCountUtil.java": """
package io.netty.util;
import io.netty.buffer.ByteBuf;
public final class ReferenceCountUtil {
    public static boolean release(Object msg) {
        if (msg instanceof ByteBuf b) return b.release();
        return false;
    }
}
""",
    "io/netty/handler/codec/CorruptedFrameException.java": """
package io.netty.handler.codec;
public class CorruptedFrameException extends RuntimeException {
    public CorruptedFrameException(String msg) { super(msg); }
}
""",
    "io/netty/channel/ChannelPromise.java": """
package io.netty.channel;
public class ChannelPromise {
    public Throwable cause;
    public boolean done;
    public boolean trySuccess() { done = true; return true; }
    public boolean tryFailure(Throwable t) { done = true; cause = t; return true; }
    public ChannelPromise setSuccess() { done = true; return this; }
    public ChannelPromise setFailure(Throwable t) { done = true; cause = t; return this; }
}
""",
    "io/netty/channel/ChannelPipeline.java": """
package io.netty.channel;
public class ChannelPipeline {
    public int readCount;
    public int exceptionCount;
    public int inactiveCount;
    public ChannelPipeline fireChannelRead(Object msg) { readCount++; return this; }
    public ChannelPipeline fireExceptionCaught(Throwable t) { exceptionCount++; return this; }
    public ChannelPipeline fireChannelInactive() { inactiveCount++; return this; }
    public ChannelPipeline fireChannelActive() { return this; }
    public Object get(String name) { return null; }
}
""",
    "io/netty/channel/Channel.java": """
package io.netty.channel;
import java.net.SocketAddress;
public interface Channel {
    boolean isOpen();
    boolean isActive();
    ChannelPipeline pipeline();
    SocketAddress localAddress();
    SocketAddress remoteAddress();
    void close();
}
""",
    "io/netty/channel/AbstractChannel.java": """
package io.netty.channel;
import java.net.SocketAddress;
public abstract class AbstractChannel implements Channel {
    private boolean open = true;
    private boolean active = false;
    private final ChannelPipeline pipe = new ChannelPipeline();
    public void activate() { active = true; pipe.fireChannelActive(); }
    public boolean isOpen() { return open; }
    public boolean isActive() { return open && active; }
    public ChannelPipeline pipeline() { return pipe; }
    public void close() {
        if (open) {
            open = false;
            active = false;
            try { doClose(); } catch (Throwable ignored) {}
            pipe.fireChannelInactive();
        }
    }
    protected void doClose() throws Exception {}
    protected abstract void doWrite(Object msg, ChannelPromise promise) throws Exception;
    protected void doFlush() throws Exception {}
    public void writeAndFlush(Object msg) {
        try {
            doWrite(msg, new ChannelPromise());
            doFlush();
        } catch (Throwable ignored) {}
    }
}
""",
    "io/netty/channel/websocket/WebSocketChannel.java": """
package io.netty.channel.websocket;
import java.io.ByteArrayOutputStream;
public final class WebSocketChannel {
    public static byte[] withLengthPrefix(byte[] payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(payload.length + 5);
        int v = payload.length;
        while ((v & ~0x7F) != 0) {
            out.write((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.write(v);
        out.write(payload, 0, payload.length);
        return out.toByteArray();
    }
}
""",
    "org/slf4j/Logger.java": """
package org.slf4j;
public interface Logger {
    default void info(String m, Object... a) {}
    default void warn(String m, Object... a) {}
    default void error(String m, Object... a) {}
    default void debug(String m, Object... a) {}
}
""",
    "org/slf4j/LoggerFactory.java": """
package org.slf4j;
public final class LoggerFactory {
    private static final Logger NOOP = new Logger() {};
    public static Logger getLogger(String name) { return NOOP; }
    public static Logger getLogger(Class<?> cls) { return NOOP; }
}
""",
}

DDOS_HARNESS_JAVA = r"""
package net.minecraft.client.web;

import io.netty.channel.Channel;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class LanDdosStressRunner {
    static int passed = 0;
    static int failed = 0;
    static int warned = 0;
    static boolean strict = false;

    static void check(boolean cond, String name, String detail, boolean strictOnly) {
        if (cond) {
            passed++;
            System.out.println("  [PASS] " + name + (detail.isEmpty() ? "" : " (" + detail + ")"));
        } else if (strictOnly && !strict) {
            warned++;
            System.out.println("  [WARN] " + name + " [pending Pass 1]" + (detail.isEmpty() ? "" : " (" + detail + ")"));
        } else {
            failed++;
            System.out.println("  [FAIL] " + name + (detail.isEmpty() ? "" : ": " + detail));
        }
    }

    static byte[] makePeerOpenFrame(int streamId, String addr) {
        byte[] a = addr.getBytes(StandardCharsets.UTF_8);
        byte[] payload = new byte[4 + 1 + a.length];
        payload[0] = (byte) (streamId & 0xFF);
        payload[1] = (byte) ((streamId >>> 8) & 0xFF);
        payload[2] = (byte) ((streamId >>> 16) & 0xFF);
        payload[3] = (byte) ((streamId >>> 24) & 0xFF);
        payload[4] = (byte) a.length;
        System.arraycopy(a, 0, payload, 5, a.length);
        return WispCodec.frame(WispCodec.TYPE_PEER_OPEN, streamId, payload);
    }

    static byte[] makeHandshakePacket(String host, int intent) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0); // packet id 0
        // 26.4.1 protocol VarInt (779)
        out.write(0x8B); out.write(0x06);
        byte[] hb = host.getBytes(StandardCharsets.UTF_8);
        int v = hb.length;
        while ((v & ~0x7F) != 0) { out.write((v & 0x7F) | 0x80); v >>>= 7; }
        out.write(v);
        out.write(hb, 0, hb.length);
        out.write(0x63); out.write(0xDD); // port 25565
        out.write(intent); // 1=status, 2=login
        return out.toByteArray();
    }

    static void checkModRequestProtocol(byte[] wire, String name) {
        List<byte[]> packets = LanGate.unwrapFramedPackets(wire, LanGate.MAX_HANDSHAKE_BYTES);
        LanGate.Handshake h = packets != null && packets.size() == 1 ? LanGate.Handshake.parse(packets.get(0)) : null;
        check(h != null && h.protocol == 779 && h.intent == LanGate.INTENT_STATUS,
            name, h == null ? "invalid handshake" : "protocol=" + h.protocol + ", intent=" + h.intent, false);
    }

    public static void main(String[] args) {
        for (String a : args) if ("--strict".equals(a)) strict = true;

        System.out.println("=== 1. LanBatchReader Varint Bomb & Slowloris Fuzz ===");
        try {
            LanBatchReader r = new LanBatchReader();
            byte[] magic = LanBatchReader.magic();
            byte[] init = new byte[1 + magic.length];
            init[0] = (byte) magic.length;
            System.arraycopy(magic, 0, init, 1, magic.length);
            // Trickle magic 1 byte at a time
            for (byte b : init) r.feed(new byte[]{ b });
            check(r.batching(), "batch_reader_slowloris_magic_negotiation", "", false);

            // Feed 4-byte oversized varint (>21 bits) -> must reject!
            boolean rejectedBomb = false;
            try {
                r.feed(new byte[]{ (byte)0x80, (byte)0x80, (byte)0x80, (byte)0x01 });
            } catch (RuntimeException ex) {
                rejectedBomb = true;
            }
            check(rejectedBomb, "batch_reader_rejects_oversized_varint_bomb", "", false);
        } catch (Throwable t) {
            check(false, "batch_reader_unexpected_throw", String.valueOf(t), false);
        }

        System.out.println("=== 2. LanGate Malformed / Oversized Handshake & Password Brute-Force ===");
        try {
            String pwHash = LanGate.hash("super-secret-lan-pw");
            // Valid password admitted
            byte[] goodPkt = LanGate.tagHandshake(makeHandshakePacket("localhost", 2), pwHash, LanGate.CAP_BATCH);
            LanGate.Decision okDec = LanGate.check(goodPkt, pwHash);
            check(okDec.forward != null && okDec.reply == null, "langate_valid_password_admits", "caps=" + okDec.caps, false);

            // Wrong password rejected
            byte[] badPkt = LanGate.tagHandshake(makeHandshakePacket("localhost", 2), LanGate.hash("wrong"), "");
            LanGate.Decision badDec = LanGate.check(badPkt, pwHash);
            check(badDec.forward == null && badDec.reply != null, "langate_wrong_password_rejects", "", false);

            // Malformed varint length bomb (claims 2GB host string!) -> must NOT OOM or throw!
            byte[] varintBomb = new byte[]{ 0x00, 0x01, (byte)0xFF, (byte)0xFF, (byte)0xFF, (byte)0xFF, 0x07, 0x41 };
            boolean bombSafe = false;
            try {
                LanGate.Decision d = LanGate.check(varintBomb, pwHash);
                bombSafe = (d != null);
            } catch (OutOfMemoryError oom) {
                bombSafe = false;
            }
            check(bombSafe, "langate_huge_varint_string_no_oom", "", false);

            // Empty / truncated 0-byte, 1-byte, 3-byte garbage
            boolean truncSafe = true;
            for (int len : new int[]{ 0, 1, 2, 3, 5 }) {
                byte[] junk = new byte[len];
                for (int i = 0; i < len; i++) junk[i] = (byte)(0xFF - i);
                try {
                    LanGate.check(junk, pwHash);
                } catch (Throwable t) {
                    truncSafe = false;
                }
            }
            check(truncSafe, "langate_truncated_garbage_safe", "", false);
        } catch (Throwable t) {
            check(false, "langate_unexpected_throw", String.valueOf(t), false);
        }

        System.out.println("=== 3. WispHostSession Anti-DDoS Stress (Flood, Storm, Oversized Frame) ===");
        try {
            List<byte[]> sentFrames = new ArrayList<>();
            WispHostSession.Socket mockSock = new WispHostSession.Socket() {
                @Override public void send(byte[] frame) { sentFrames.add(frame); }
                @Override public void close() {}
            };
            WispHostSession.PeerPipeline mockPipe = (Channel ch) -> {};
            WispHostSession host = new WispHostSession(mockSock, mockPipe, 25565, "Test LAN", true);
            host.setPasswordHash(LanGate.hash("pw123"));

            // Vector A: Connection Flood (500 rapid TYPE_PEER_OPEN frames from same/different guests)
            int baseId = WispCodec.FIRST_PEER_STREAM_ID;
            for (int i = 0; i < 500; i++) {
                host.onFrame(makePeerOpenFrame(baseId + i, "attacker-" + (i % 5) + ":12345"));
            }
            int activeAfterFlood = host.peerCount();
            check(activeAfterFlood <= 64, "ddos_peer_connection_flood_capped",
                "activePeers=" + activeAfterFlood + "/500 (must cap <=64)", true);

            // Vector B: Oversized 4 MB frame on a connected peer -> must reject/disconnect, NOT forward blindly!
            int testId = baseId + 900;
            WispHostSession host2 = new WispHostSession(mockSock, mockPipe, 25565, "Test LAN 2", false);
            host2.onFrame(makePeerOpenFrame(testId, "guest-oversize:5555"));
            byte[] okHs = makeHandshakePacket("localhost", 2);
            host2.onFrame(WispCodec.data(testId, okHs));
            byte[] giantPayload = new byte[4 * 1024 * 1024];
            sentFrames.clear();
            host2.onFrame(WispCodec.data(testId, giantPayload));
            boolean giantDroppedOrClosed = (host2.peerCount() == 0) || sentFrames.stream().anyMatch(f -> f.length >= 5 && (f[0] & 0xFF) == WispCodec.TYPE_CLOSE);
            check(giantDroppedOrClosed, "ddos_oversized_4mb_frame_rejected",
                "peerCountAfter4MB=" + host2.peerCount(), true);

            // Vector C: Packet Storm (10,000 packets in 1 tight burst from single peer)
            int stormId = baseId + 901;
            WispHostSession host3 = new WispHostSession(mockSock, mockPipe, 25565, "Test LAN 3", false);
            final int[] receivedPackets = { 0 };
            WispHostSession.PeerPipeline countPipe = (Channel ch) -> {};
            host3.onFrame(makePeerOpenFrame(stormId, "storm-guest:6666"));
            host3.onFrame(WispCodec.data(stormId, makeHandshakePacket("localhost", 2)));
            byte[] smallPkt = new byte[64];
            for (int p = 0; p < 10000; p++) {
                if (host3.peerCount() == 0) break;
                host3.onFrame(WispCodec.data(stormId, smallPkt));
                receivedPackets[0]++;
            }
            check(host3.peerCount() == 0 || receivedPackets[0] < 10000,
                "ddos_packet_storm_rate_limited_or_kicked",
                "peerCount=" + host3.peerCount() + " processed=" + receivedPackets[0] + "/10000", true);

            // Vector D: Malformed truncated Wisp frames must not crash host
            boolean wispMalformedSafe = true;
            for (byte[] bad : new byte[][]{ new byte[0], new byte[]{ 0x02 }, new byte[]{ 0x13, 0, 0, 0, 0 }, new byte[]{ 0x11, 0, 0, 0, 0 } }) {
                try {
                    host3.onFrame(bad);
                } catch (IllegalArgumentException | IndexOutOfBoundsException expected) {
                    // Rejecting cleanly is fine; only check if host catches/handles or throws cleanly without crashing JVM
                } catch (Throwable other) {
                    wispMalformedSafe = false;
                }
            }
            check(wispMalformedSafe, "ddos_malformed_wisp_frames_safe", "", false);

            // Vector E: 10,000-origin distributed flood (tests bounded pending cap + bounded 512 origin table + zero OOM)
            WispHostSession hostDist = new WispHostSession(mockSock, mockPipe, 25565, "Dist LAN", false);
            long tDist = System.nanoTime();
            for (int i = 0; i < 10000; i++) {
                hostDist.onFrame(makePeerOpenFrame(baseId + 2000 + i, "bot-" + i + ":1234"));
            }
            long distMs = (System.nanoTime() - tDist) / 1_000_000L;
            check(hostDist.peerCount() <= 8 && distMs < 2000,
                "ddos_10k_distributed_origin_flood_bounded",
                "active=" + hostDist.peerCount() + "/10000 ms=" + distMs, true);

            // Vector F: Byte storm (500 x 100 KB = 50 MB from single admitted peer)
            WispHostSession hostByte = new WispHostSession(mockSock, mockPipe, 25565, "Byte LAN", false);
            int byteId = baseId + 15000;
            hostByte.onFrame(makePeerOpenFrame(byteId, "byte-storm:7777"));
            hostByte.onFrame(WispCodec.data(byteId, makeHandshakePacket("localhost", 2)));
            byte[] chunk100k = new byte[100 * 1024];
            int byteSent = 0;
            for (int i = 0; i < 500 && hostByte.peerCount() > 0; i++) {
                hostByte.onFrame(WispCodec.data(byteId, chunk100k));
                byteSent++;
            }
            check(hostByte.peerCount() == 0 && byteSent < 500,
                "ddos_50mb_byte_storm_kicks_peer",
                "kickedAfter=" + byteSent + "/500 peers=" + hostByte.peerCount(), true);

            // Vector G: Modded LAN manifest query, JSON nesting bomb, traversal/URL sanitization, and LOGIN mod-hash enforcement
            String sampleManifestJson = "{\"schemaVersion\":1,\"modded\":true,\"syncMode\":\"required\",\"modpack\":null,\"mods\":["
                + "{\"id\":\"waystones\",\"name\":\"Waystones\",\"version\":\"1.0\",\"filename\":\"waystones-1.0.jar\","
                + "\"sha1\":\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\",\"sha512\":\"\",\"fileSize\":4096,"
                + "\"projectId\":\"LOpKLj2A\",\"versionId\":\"v1\",\"downloadUrl\":\"https://cdn.modrinth.com/data/x/v/waystones-1.0.jar\","
                + "\"environment\":\"*\",\"serverSide\":\"required\",\"required\":true,\"serverOnly\":false,\"clientSideOnly\":false,\"clientRequired\":true}"
                + "]}";
            String mHash = LanGate.manifestHash(sampleManifestJson);
            WispHostSession hostMod = new WispHostSession(mockSock, mockPipe, 25565, "Modded LAN", false);
            hostMod.setModManifest(sampleManifestJson, mHash, "Waystones");

            // Query returns MCWMOD1 frame
            sentFrames.clear();
            int qId = baseId + 16000;
            hostMod.onFrame(makePeerOpenFrame(qId, "query-guest:1111"));
            byte[] qReq = LanGate.tagHandshake(makeHandshakePacket("localhost", LanGate.INTENT_STATUS), "", LanGate.CAP_MOD_QUERY);
            hostMod.onFrame(WispCodec.data(qId, qReq));
            boolean gotManifestReply = false;
            for (byte[] f : sentFrames) {
                if (f.length > WispCodec.HEADER_BYTES && (f[0] & 0xFF) == WispCodec.TYPE_DATA) {
                    byte[] pl = WispCodec.payload(f);
                    if (LanGate.isManifestResponsePrefix(pl, 0, pl.length)) {
                        LanGate.LanModManifest parsed = LanGate.decodeModManifestResponse(pl);
                        if (parsed != null && parsed.mods.size() == 1 && "waystones".equals(parsed.mods.get(0).id)) {
                            gotManifestReply = true;
                        }
                    }
                }
            }
            check(gotManifestReply, "lan_mod_manifest_query_roundtrip", "hash=" + mHash, true);

            // Joining modded LAN WITHOUT matching mod hash MUST be refused!
            int badModId = baseId + 16001;
            hostMod.onFrame(makePeerOpenFrame(badModId, "vanilla-guest:2222"));
            hostMod.onFrame(WispCodec.data(badModId, makeHandshakePacket("localhost", LanGate.INTENT_LOGIN)));
            check(hostMod.peerCount() == 0, "lan_mod_hash_mismatch_refused", "peerCount=" + hostMod.peerCount(), true);

            // Joining modded LAN WITH matching mod hash MUST be admitted!
            int goodModId = baseId + 16002;
            hostMod.onFrame(makePeerOpenFrame(goodModId, "synced-guest:3333"));
            byte[] goodModHs = LanGate.tagHandshake(makeHandshakePacket("localhost", LanGate.INTENT_LOGIN), "", LanGate.buildCaps(true, mHash));
            hostMod.onFrame(WispCodec.data(goodModId, goodModHs));
            check(hostMod.peerCount() == 1, "lan_mod_hash_match_admitted", "peerCount=" + hostMod.peerCount(), true);

            // JSON deep nesting bomb (2,000 nested '[') & >64KB manifest bomb MUST NOT StackOverflow or OOM!
            StringBuilder bombSb = new StringBuilder(4100);
            for (int d = 0; d < 2000; d++) bombSb.append('[');
            for (int d = 0; d < 2000; d++) bombSb.append(']');
            boolean nestSafe = false;
            try {
                LanGate.LanModManifest bParsed = LanGate.LanModManifest.parseJson(bombSb.toString());
                nestSafe = (bParsed == null || bParsed.mods.isEmpty());
            } catch (StackOverflowError soe) {
                nestSafe = false;
            } catch (RuntimeException expected) {
                nestSafe = true;
            }
            check(nestSafe, "lan_manifest_json_nesting_bomb_safe", "", true);

            // Evil manifest entry with traversal filename + javascript: URL MUST be stripped/rejected!
            String evilJson = "{\"schemaVersion\":1,\"modded\":true,\"mods\":["
                + "{\"id\":\"evil\",\"filename\":\"../../evil.jar\",\"downloadUrl\":\"javascript:alert(1)\",\"fileSize\":123},"
                + "{\"id\":\"http\",\"filename\":\"http.jar\",\"downloadUrl\":\"http://evil.com/http.jar\",\"fileSize\":123}"
                + "]}";
            LanGate.LanModManifest evilParsed = LanGate.LanModManifest.parseJson(evilJson);
            boolean evilBlocked = true;
            if (evilParsed != null) {
                for (LanGate.LanModItem it : evilParsed.mods) {
                    if ((it.filename != null && it.filename.contains(".."))
                            || (it.downloadUrl != null && !it.downloadUrl.isEmpty() && !it.downloadUrl.startsWith("https://"))) {
                        evilBlocked = false;
                    }
                }
            }
            check(evilBlocked, "lan_manifest_strips_traversal_and_non_https_urls", "", true);

            // Strike-escalation origin ban (5 bad-password strikes from same origin -> banned!)
            WispHostSession hostBan = new WispHostSession(mockSock, mockPipe, 25565, "Ban LAN", false);
            hostBan.setPasswordHash(LanGate.hash("correct-password"));
            for (int s = 0; s < 6; s++) {
                int sid = baseId + 17000 + s;
                hostBan.onFrame(makePeerOpenFrame(sid, "brute-origin:9999"));
                hostBan.onFrame(WispCodec.data(sid, LanGate.tagHandshake(makeHandshakePacket("localhost", 2), LanGate.hash("bad-" + s), "")));
            }
            check(hostBan.isOriginBanned("brute-origin:9999"), "ddos_5_strike_origin_ban_triggered", "", true);

            System.out.println("=== 3b. Pass 2 Host Local JAR Transfer (MCWBLB1), P2P Framing & Security Adversarial Tests ===");
            // 1. Valid 100 KB host local JAR chunked transfer roundtrip (32 KB chunks)
            WispHostSession hostBlob = new WispHostSession(mockSock, mockPipe, 25565, "Blob LAN", false);
            String blobPw = LanGate.hash("secret-blob-pw");
            hostBlob.setPasswordHash(blobPw);
            byte[] fakeJar = new byte[100 * 1024 + 37];
            for (int i = 0; i < fakeJar.length; i++) fakeJar[i] = (byte)((i * 31 + 7) & 0xFF);
            java.util.Map<String, byte[]> blobs = new java.util.LinkedHashMap<>();
            blobs.put("custom-local-mod.jar", fakeJar);
            for (int m = 1; m <= 8; m++) {
                byte[] smallJar = new byte[4096];
                java.util.Arrays.fill(smallJar, (byte)m);
                blobs.put("packmod-" + m + ".jar", smallJar);
            }
            hostBlob.setHostModBlobs(blobs);

            sentFrames.clear();
            int bId = baseId + 18000;
            hostBlob.onFrame(makePeerOpenFrame(bId, "legit-guest:1111"));
            byte[] blobHs = LanGate.tagHandshake(makeHandshakePacket("127.0.0.1", LanGate.INTENT_STATUS), blobPw, LanGate.CAP_MOD_BLOB_PREFIX + "custom-local-mod.jar");
            hostBlob.onFrame(WispCodec.data(bId, blobHs));
            ByteArrayOutputStream assembled = new ByteArrayOutputStream();
            int blobChunks = 0;
            for (byte[] f : sentFrames) {
                if (f.length > WispCodec.HEADER_BYTES && (f[0] & 0xFF) == WispCodec.TYPE_DATA) {
                    byte[] pl = WispCodec.payload(f);
                    assembled.write(pl, 0, pl.length);
                    blobChunks++;
                }
            }
            byte[] fullBlobResp = assembled.toByteArray();
            int expBlob = LanGate.expectedBlobResponseBytes(fullBlobResp);
            boolean blobExact = expBlob == fullBlobResp.length && expBlob == LanGate.BLOB_MAGIC.length + 4 + fakeJar.length && blobChunks >= 4;
            if (blobExact) {
                int hdr = LanGate.BLOB_MAGIC.length + 4;
                for (int i = 0; i < fakeJar.length; i++) {
                    if (fullBlobResp[hdr + i] != fakeJar[i]) { blobExact = false; break; }
                }
            }
            check(blobExact, "host_blob_chunked_100kb_roundtrip", "chunks=" + blobChunks + " bytes=" + fullBlobResp.length, true);

            // 2. Wrong password on blob request MUST be rejected with error & NOT serve bytes
            sentFrames.clear();
            int bWrong = baseId + 18001;
            hostBlob.onFrame(makePeerOpenFrame(bWrong, "wrongpw-guest:2222"));
            byte[] badPwBlob = LanGate.tagHandshake(makeHandshakePacket("127.0.0.1", LanGate.INTENT_STATUS), LanGate.hash("nope"), LanGate.CAP_MOD_BLOB_PREFIX + "custom-local-mod.jar");
            hostBlob.onFrame(WispCodec.data(bWrong, badPwBlob));
            boolean wrongPwBlocked = hostBlob.peerCount() == 0 && sentFrames.stream().noneMatch(f ->
                f.length > WispCodec.HEADER_BYTES && (f[0] & 0xFF) == WispCodec.TYPE_DATA
                && LanGate.isBlobResponsePrefix(WispCodec.payload(f), 0, WispCodec.payload(f).length));
            check(wrongPwBlocked, "host_blob_wrong_password_rejected", "", true);

            // 3. Adversarial: path traversal or unsafe f=../../evil.jar MUST be rejected (malformed=true, NOT admitted as status peer!)
            byte[] travHs = LanGate.tagHandshake(makeHandshakePacket("127.0.0.1", LanGate.INTENT_STATUS), blobPw, LanGate.CAP_MOD_BLOB_PREFIX + "../../evil.jar");
            LanGate.Decision travDec = LanGate.check(travHs, blobPw);
            check(travDec.malformed && travDec.forward == null,
                "host_blob_traversal_filename_rejected_not_admitted",
                "malformed=" + travDec.malformed + " forward=" + (travDec.forward != null), true);

            // 4. Legitimate guest syncing 8 local JARs (well within advertised <=16 limit) MUST NOT fail on 5th JAR!
            WispHostSession hostMulti = new WispHostSession(mockSock, mockPipe, 25565, "MultiBlob LAN", false);
            hostMulti.setPasswordHash(blobPw);
            hostMulti.setHostModBlobs(blobs);
            int served8 = 0;
            for (int m = 1; m <= 8; m++) {
                sentFrames.clear();
                int mid = baseId + 18100 + m;
                hostMulti.onFrame(makePeerOpenFrame(mid, "multi-guest:3333"));
                byte[] req = LanGate.tagHandshake(makeHandshakePacket("127.0.0.1", LanGate.INTENT_STATUS), blobPw, LanGate.CAP_MOD_BLOB_PREFIX + "packmod-" + m + ".jar");
                hostMulti.onFrame(WispCodec.data(mid, req));
                boolean gotBlob = sentFrames.stream().anyMatch(f ->
                    f.length > WispCodec.HEADER_BYTES && (f[0] & 0xFF) == WispCodec.TYPE_DATA
                    && LanGate.isBlobResponsePrefix(WispCodec.payload(f), 0, WispCodec.payload(f).length));
                if (gotBlob) served8++;
            }
            check(served8 == 8, "host_blob_legit_8_files_not_prematurely_throttled",
                "served=" + served8 + "/8 (advertised cap is 16)", true);

            // 5. Flood >24 blob requests from same origin MUST trip rate limit & ban!
            WispHostSession hostFlood = new WispHostSession(mockSock, mockPipe, 25565, "FloodBlob LAN", false);
            hostFlood.setHostModBlobs(blobs);
            int floodRejected = 0;
            for (int k = 0; k < 25; k++) {
                int fid = baseId + 18200 + k;
                hostFlood.onFrame(makePeerOpenFrame(fid, "blob-flooder:4444"));
                byte[] req = LanGate.tagHandshake(makeHandshakePacket("127.0.0.1", LanGate.INTENT_STATUS), "", LanGate.CAP_MOD_BLOB_PREFIX + "packmod-1.jar");
                long before = hostFlood.ddosStats().rejectedBlobLimit + hostFlood.ddosStats().rejectedBanned + hostFlood.ddosStats().rejectedRateLimit;
                hostFlood.onFrame(WispCodec.data(fid, req));
                long after = hostFlood.ddosStats().rejectedBlobLimit + hostFlood.ddosStats().rejectedBanned + hostFlood.ddosStats().rejectedRateLimit;
                if (after > before) floodRejected++;
            }
            check(floodRejected > 0, "host_blob_flood_rate_limited", "rejected=" + floodRejected + "/25", true);

            // 6. Direct P2P wire framing check: what LanJoinScreen / LanModConfirmScreen ACTUALLY send over P2P
            //    (LanGate.encodeModManifestRequest / encodeModBlobRequest) MUST be accepted by WispHostSession for a p2p-peer!
            WispHostSession hostP2p = new WispHostSession(mockSock, mockPipe, 0, "P2P LAN", false);
            hostP2p.setPasswordHash(blobPw);
            hostP2p.setModManifest(sampleManifestJson, mHash, "Waystones");
            hostP2p.setHostModBlobs(blobs);
            int p2pId = baseId + 18300;
            hostP2p.onFrame(makePeerOpenFrame(p2pId, "p2p-peer-1:0"));
            sentFrames.clear();
            byte[] p2pQueryWire = LanGate.encodeModManifestRequest("127.0.0.1", 65534, blobPw);
            checkModRequestProtocol(p2pQueryWire, "lan_manifest_request_protocol");
            hostP2p.onFrame(WispCodec.data(p2pId, p2pQueryWire));
            boolean p2pManifestOk = sentFrames.stream().anyMatch(f -> {
                if (f.length <= WispCodec.HEADER_BYTES || (f[0] & 0xFF) != WispCodec.TYPE_DATA) return false;
                byte[] pl = WispCodec.payload(f);
                return LanGate.isManifestResponsePrefix(pl, 0, pl.length)
                    || (pl.length > 2 && LanGate.isManifestResponsePrefix(pl, 1, pl.length - 1))
                    || (pl.length > 3 && LanGate.isManifestResponsePrefix(pl, 2, pl.length - 2));
            });
            check(p2pManifestOk && hostP2p.peerCount() == 1, "p2p_manifest_query_wire_framing_accepted",
                "replied=" + p2pManifestOk + " peerAlive=" + (hostP2p.peerCount() == 1), true);

            sentFrames.clear();
            byte[] p2pBlobWire = LanGate.encodeModBlobRequest("127.0.0.1", 65534, blobPw, "packmod-1.jar");
            checkModRequestProtocol(p2pBlobWire, "lan_blob_request_protocol");
            hostP2p.onFrame(WispCodec.data(p2pId, p2pBlobWire));
            boolean p2pBlobOk = sentFrames.stream().anyMatch(f -> {
                if (f.length <= WispCodec.HEADER_BYTES || (f[0] & 0xFF) != WispCodec.TYPE_DATA) return false;
                byte[] pl = WispCodec.payload(f);
                return LanGate.isBlobResponsePrefix(pl, 0, pl.length)
                    || (pl.length > 2 && LanGate.isBlobResponsePrefix(pl, 1, pl.length - 1));
            });
            check(p2pBlobOk && hostP2p.peerCount() == 1, "p2p_blob_request_wire_framing_accepted",
                "replied=" + p2pBlobOk + " peerAlive=" + (hostP2p.peerCount() == 1), true);

            // 7. Bidi override chars (\u202E RLO) MUST be stripped from LanModManifest worldName & item name
            String bidiJson = "{\"v\":1,\"modded\":true,\"worldName\":\"Safe\\u202EWorld\",\"mods\":["
                + "{\"id\":\"m1\",\"name\":\"Fake\\u202EMod\",\"filename\":\"m1.jar\",\"size\":123}]}";
            LanGate.LanModManifest bidiM = LanGate.LanModManifest.parseJson(bidiJson);
            boolean bidiStripped = bidiM != null
                && bidiM.worldName.indexOf('\u202E') < 0
                && !bidiM.mods.isEmpty() && bidiM.mods.get(0).name.indexOf('\u202E') < 0;
            check(bidiStripped, "lan_manifest_strips_unicode_bidi_overrides", "", true);

            // 8. Pass 3: Manifest duplicate case-insensitive filename dedup + 32 MiB / 16-file host-transfer aggregate cap
            String dupManJson = "{\"v\":1,\"modded\":true,\"worldName\":\"DupTest\",\"mods\":["
                + "{\"id\":\"m1\",\"name\":\"Mod1\",\"filename\":\"Waystones.jar\",\"size\":1024,\"hostTransfer\":true},"
                + "{\"id\":\"m1b\",\"name\":\"Mod1Dup\",\"filename\":\"waystones.jar\",\"size\":2048,\"hostTransfer\":true}"
                + "]}";
            LanGate.LanModManifest dupMan = LanGate.LanModManifest.parseJson(dupManJson);
            check(dupMan != null && dupMan.mods.size() == 1 && dupMan.rejectedUnsafeCount >= 1,
                "pass3_lan_manifest_dedups_case_insensitive_filenames",
                "mods=" + (dupMan == null ? -1 : dupMan.mods.size()) + " rejected=" + (dupMan == null ? -1 : dupMan.rejectedUnsafeCount), true);

            String dummySha1 = "0123456789abcdef0123456789abcdef01234567";
            // Unhashed hostTransfer item MUST NOT be marked hostTransferable
            String noHashJson = "{\"v\":1,\"modded\":true,\"worldName\":\"NoHash\",\"mods\":["
                + "{\"id\":\"nh\",\"name\":\"NoHash\",\"filename\":\"nh.jar\",\"size\":1024,\"hostTransfer\":true}]}";
            LanGate.LanModManifest noHashMan = LanGate.LanModManifest.parseJson(noHashJson);
            check(noHashMan != null && noHashMan.mods.size() == 1 && !noHashMan.mods.get(0).isHostTransferable(),
                "pass3_lan_manifest_rejects_unhashed_host_transfer", "", true);

            StringBuilder bigHostJson = new StringBuilder("{\"v\":1,\"modded\":true,\"worldName\":\"CapTest\",\"mods\":[");
            for (int hi = 0; hi < 10; hi++) {
                if (hi > 0) bigHostJson.append(',');
                bigHostJson.append("{\"id\":\"h").append(hi).append("\",\"name\":\"H").append(hi)
                    .append("\",\"filename\":\"h").append(hi).append(".jar\",\"sha1\":\"").append(dummySha1)
                    .append("\",\"size\":5242880,\"hostTransfer\":true}");
            }
            bigHostJson.append("]}");
            LanGate.LanModManifest capMan = LanGate.LanModManifest.parseJson(bigHostJson.toString());
            long totalHtBytes = 0L;
            if (capMan != null) {
                for (LanGate.LanModItem it : capMan.mods) {
                    if (it.hostTransfer) totalHtBytes += it.size;
                }
            }
            check(capMan != null && totalHtBytes > 0L && totalHtBytes <= LanGate.MAX_HOST_TRANSFER_TOTAL_BYTES && capMan.rejectedUnsafeCount > 0,
                "pass3_lan_manifest_enforces_32mb_host_transfer_aggregate_cap",
                "htBytes=" + totalHtBytes + " rejected=" + (capMan == null ? -1 : capMan.rejectedUnsafeCount), true);

            // 9. Pass 3: Direct P2P coalesced Handshake + LoginStart accepted (<= 8), while trailing garbage on manifest query rejected!
            WispHostSession hostCoal = new WispHostSession(mockSock, mockPipe, 0, "Coal LAN", false);
            hostCoal.setPasswordHash(blobPw);
            hostCoal.setModManifest(sampleManifestJson, mHash, "Waystones");
            int coalId = baseId + 18400;
            hostCoal.onFrame(makePeerOpenFrame(coalId, "p2p-peer-coal:0"));
            byte[] hsLogin = LanGate.tagHandshake(makeHandshakePacket("127.0.0.1", LanGate.INTENT_LOGIN), blobPw, LanGate.CAP_MOD_HASH_PREFIX + mHash);
            byte[] framedHs = LanGate.frameWithVarInt(hsLogin);
            byte[] fakeLoginStart = LanGate.frameWithVarInt(new byte[] { 0x00, 0x05, 'G', 'u', 'e', 's', 't' });
            byte[] coalesced = new byte[framedHs.length + fakeLoginStart.length];
            System.arraycopy(framedHs, 0, coalesced, 0, framedHs.length);
            System.arraycopy(fakeLoginStart, 0, coalesced, framedHs.length, fakeLoginStart.length);
            hostCoal.onFrame(WispCodec.data(coalId, coalesced));
            check(hostCoal.peerCount() == 1, "pass3_p2p_coalesced_handshake_plus_login_accepted", "peers=" + hostCoal.peerCount(), true);

            int trailId = baseId + 18401;
            hostCoal.onFrame(makePeerOpenFrame(trailId, "p2p-peer-trail:0"));
            byte[] qWire = LanGate.encodeModManifestRequest("127.0.0.1", 65534, blobPw);
            byte[] qTrail = new byte[qWire.length + fakeLoginStart.length];
            System.arraycopy(qWire, 0, qTrail, 0, qWire.length);
            System.arraycopy(fakeLoginStart, 0, qTrail, qWire.length, fakeLoginStart.length);
            hostCoal.onFrame(WispCodec.data(trailId, qTrail));
            check(hostCoal.peerCount() == 1, "pass3_p2p_manifest_query_trailing_garbage_rejected", "peers=" + hostCoal.peerCount(), true);

            // 10. Pass 3: Bracketed [2001:db8::1]:1234 and bare 2001:db8::1 share ONE origin strike/ban bucket!
            WispHostSession hostV6 = new WispHostSession(mockSock, mockPipe, 25565, "V6 LAN", false);
            hostV6.setPasswordHash(blobPw);
            for (int v6i = 0; v6i < 6; v6i++) {
                int sid = baseId + 18500 + v6i;
                hostV6.onFrame(makePeerOpenFrame(sid, "[2001:db8::1]:" + (1000 + v6i)));
                hostV6.onFrame(WispCodec.data(sid, makeHandshakePacket("127.0.0.1", LanGate.INTENT_LOGIN))); // wrong pw -> strike!
            }
            long bansBeforeBare = hostV6.ddosStats().rejectedBanned;
            int bareId = baseId + 18599;
            hostV6.onFrame(makePeerOpenFrame(bareId, "2001:db8::1"));
            long bansAfterBare = hostV6.ddosStats().rejectedBanned;
            check(bansAfterBare > bansBeforeBare, "pass3_ipv6_bracketed_and_bare_share_single_ban_bucket",
                "bans=" + bansBeforeBare + "->" + bansAfterBare, true);

            // 11. Pass 4: WispHostSession.onSocketClosed() tears down live peers & clears blobs without writing to dead socket!
            WispHostSession hostDrop = new WispHostSession(mockSock, mockPipe, 25565, "Drop LAN", false);
            hostDrop.setHostModBlobs(blobs);
            int dropPeerId = baseId + 18600;
            hostDrop.onFrame(makePeerOpenFrame(dropPeerId, "drop-guest:5555"));
            hostDrop.onFrame(WispCodec.data(dropPeerId, makeHandshakePacket("127.0.0.1", LanGate.INTENT_LOGIN)));
            int beforeDropPeers = hostDrop.peerCount();
            sentFrames.clear();
            hostDrop.onSocketClosed();
            boolean sentHostClose = sentFrames.stream().anyMatch(f ->
                f.length >= WispCodec.HEADER_BYTES && (f[0] & 0xFF) == WispCodec.TYPE_HOST_CLOSE);
            check(beforeDropPeers == 1 && hostDrop.peerCount() == 0 && !sentHostClose,
                "pass4_wisp_host_onSocketClosed_tears_down_peers_silently",
                "before=" + beforeDropPeers + " after=" + hostDrop.peerCount() + " hostClose=" + sentHostClose, true);

            // 12. Pass 4: Password-protected Direct P2P keeps peer alive for bounded password retry (<=4), then bans on 5 strikes!
            WispHostSession hostP2pPw = new WispHostSession(mockSock, mockPipe, 0, "P2P PW LAN", false);
            hostP2pPw.setPasswordHash(blobPw);
            hostP2pPw.setModManifest(sampleManifestJson, mHash, "Waystones");
            int p2pPwId = baseId + 18700;
            hostP2pPw.onFrame(makePeerOpenFrame(p2pPwId, "p2p-peer-pw:0"));
            byte[] wrongPwQ = LanGate.encodeModManifestRequest("127.0.0.1", 65534, LanGate.hash("wrong"));
            hostP2pPw.onFrame(WispCodec.data(p2pPwId, wrongPwQ));
            boolean aliveAfterFirstWrong = hostP2pPw.peerCount() == 1;
            // Right password retry on same live P2P channel MUST succeed (VarInt-framed MCWMOD1 response)!
            sentFrames.clear();
            byte[] rightPwQ = LanGate.encodeModManifestRequest("127.0.0.1", 65534, blobPw);
            hostP2pPw.onFrame(WispCodec.data(p2pPwId, rightPwQ));
            boolean retryOk = hostP2pPw.peerCount() == 1 && sentFrames.stream().anyMatch(f -> {
                if (f.length <= WispCodec.HEADER_BYTES || (f[0] & 0xFF) != WispCodec.TYPE_DATA) return false;
                byte[] pl = WispCodec.payload(f);
                return LanGate.isManifestResponsePrefix(pl, 0, pl.length)
                    || (pl.length > 2 && LanGate.isManifestResponsePrefix(pl, 1, pl.length - 1))
                    || (pl.length > 3 && LanGate.isManifestResponsePrefix(pl, 2, pl.length - 2));
            });
            // Exhausting >4 queries MUST close/drop the peer!
            for (int qi = 0; qi < 6; qi++) {
                hostP2pPw.onFrame(WispCodec.data(p2pPwId, wrongPwQ));
            }
            check(aliveAfterFirstWrong && retryOk && hostP2pPw.peerCount() == 0,
                "pass4_p2p_wrong_password_allows_bounded_retry_then_drops",
                "alive1=" + aliveAfterFirstWrong + " retry=" + retryOk + " finalPeers=" + hostP2pPw.peerCount(), true);
        } catch (Throwable t) {
            check(false, "wisp_ddos_stress_threw", String.valueOf(t), false);
            t.printStackTrace(System.out);
        }

        System.out.println("\nLAN_DDOS_JAVA_SUMMARY: passed=" + passed + " failed=" + failed + " warned=" + warned);
        if (failed > 0) System.exit(1);
    }
}
"""


def run_java_ddos_tests(strict: bool) -> tuple[bool, str]:
    with tempfile.TemporaryDirectory(prefix="lan_ddos_") as td:
        td_p = Path(td)
        src_dir = td_p / "src"
        cls_dir = td_p / "cls"
        src_dir.mkdir()
        cls_dir.mkdir()

        # Write Netty stubs
        files_to_compile = []
        for rel, code in NETTY_STUBS.items():
            p = src_dir / rel
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text(code, encoding="utf-8")
            files_to_compile.append(str(p))

        # Copy real LAN/WISP Java sources that WispHostSession depends on
        real_sources = [
            JAVA_WEB / "WispCodec.java",
            JAVA_WEB / "LanGate.java",
            JAVA_WEB / "LanBatchReader.java",
            JAVA_WEB / "WispHostSession.java",
            JAVA_RELAY / "RelayHostChannel.java",
        ]
        # Also include any helper class WispHostSession may reference (e.g. LanRateLimiter / LanDdosGuard if added)
        for extra in sorted(JAVA_WEB.glob("Lan*.java")):
            if extra.name in ("LanDdosGuard.java", "LanRateLimiter.java", "LanModManifest.java"):
                real_sources.append(extra)

        for rs in real_sources:
            if rs.is_file():
                files_to_compile.append(str(rs))

        # Write runner
        runner_p = src_dir / "net" / "minecraft" / "client" / "web" / "LanDdosStressRunner.java"
        runner_p.parent.mkdir(parents=True, exist_ok=True)
        runner_p.write_text(DDOS_HARNESS_JAVA, encoding="utf-8")
        files_to_compile.append(str(runner_p))

        cp_proc = subprocess.run(
            [str(JAVAC_25), "--release", "17", "-d", str(cls_dir)] + files_to_compile,
            capture_output=True,
            text=True,
            timeout=60,
        )
        if cp_proc.returncode != 0:
            return False, f"javac compile failed (may have new deps in WispHostSession):\n{cp_proc.stderr}\n{cp_proc.stdout}"

        run_cmd = [str(JAVA_25), "-cp", str(cls_dir), "net.minecraft.client.web.LanDdosStressRunner"]
        if strict:
            run_cmd.append("--strict")
        rp = subprocess.run(run_cmd, capture_output=True, text=True, timeout=60)
        return rp.returncode == 0, rp.stdout + ("\n" + rp.stderr if rp.stderr else "")


def run_static_contract_checks(strict: bool) -> tuple[int, int, int]:
    passed = failed = warned = 0

    def chk(cond: bool, name: str, detail: str = "", strict_only: bool = True):
        nonlocal passed, failed, warned
        if cond:
            passed += 1
            print(f"  [PASS] {name}" + (f" ({detail})" if detail else ""))
        elif strict_only and not strict:
            warned += 1
            print(f"  [WARN] {name} [pending Pass 1]" + (f" ({detail})" if detail else ""))
        else:
            failed += 1
            print(f"  [FAIL] {name}" + (f": {detail}" if detail else ""))

    print("\n=== 4. LAN Commands/Gamemode, Mod Sync, Relayless & WorldModProfile Checks ===")

    # 1. LanModConfirmScreen (Terraria-style confirm/deny)
    confirm_f = JAVA_WEB / "LanModConfirmScreen.java"
    chk(confirm_f.is_file(), "lan_mod_confirm_screen_exists", str(confirm_f.name))
    if confirm_f.is_file():
        csrc = confirm_f.read_text(encoding="utf-8")
        chk(bool(re.search(r"confirm|download|accept", csrc, re.I)) and bool(re.search(r"deny|cancel|decline", csrc, re.I)),
            "lan_mod_confirm_has_confirm_and_deny_buttons")
        chk(bool(re.search(r"sha512|sha1|hash|verify", csrc, re.I)),
            "lan_mod_confirm_checks_hashes")

    # 2. LAN commands / allowCommands / gamemode flow
    open_lan = (JAVA_WEB / "OpenToLanScreen.java").read_text(encoding="utf-8")
    life_msg = (JAVA_WEB / "WebLifecycleMsg.java").read_text(encoding="utf-8")
    srv_src = (JAVA_WEB / "WebWorkerServer.java").read_text(encoding="utf-8")
    chk("allowCommands" in open_lan or "commands" in open_lan.lower(), "open_to_lan_wires_commands", strict_only=False)
    chk("publishServer" in srv_src or "allowCommands" in life_msg, "worker_server_receives_allow_commands")

    # 3. Server-side LAN mods execution hook
    srv_main = (JAVA_WEB / "WebServerMain.java").read_text(encoding="utf-8")
    chk(bool(re.search(r"loadServerJar|serverMod|JvmTranslator|EaglerJvmBridge|dispatchServer", srv_src + srv_main)),
        "lan_server_side_mods_hook_present")

    # 4. Relayless fallback in minecraft-web-net.js / RelayTransport / LanServers
    net_js = (WASM_GC / "minecraft-web-net.js").read_text(encoding="utf-8")
    lan_srvs = (JAVA_WEB / "LanServers.java").read_text(encoding="utf-8")
    chk(bool(re.search(r"TCPSocket|RTCPeerConnection|relayless|directWs|direct.*ws", net_js + lan_srvs, re.I)),
        "relayless_server_connection_fallback_present")

    # 5. WorldModProfile & Client-Side-Only Mod Exclusion (@world-mods)
    wmp_f = JAVA_WEB / "WorldModProfile.java"
    wms_f = JAVA_WEB / "WorldModsScreen.java"
    chk(wmp_f.is_file(), "world_mod_profile_exists")
    chk(wms_f.is_file(), "world_mods_screen_exists")
    if wmp_f.is_file():
        wsrc = wmp_f.read_text(encoding="utf-8")
        chk("isClientSideOnly" in wsrc or "clientOnly" in wsrc or "CLIENT" in wsrc,
            "world_mod_profile_excludes_client_only_mods")
        chk("isWorldModded" in wsrc or "isModded" in wsrc,
            "world_mod_profile_has_is_modded_api")
        chk("buildLanRequiredManifest" in wsrc or "lanRequired" in wsrc,
            "world_mod_profile_builds_lan_manifest")

    # 6. Auth Vault relayless direct-first + CORS fallback (@auth-sec)
    vault_f = WASM_GC / "minecraft-web-auth-vault.js"
    web_vault_j = JAVA_WEB / "WebAccountVault.java"
    chk(vault_f.is_file(), "auth_vault_js_exists")
    chk(web_vault_j.is_file(), "web_account_vault_java_exists")
    if vault_f.is_file():
        vsrc = vault_f.read_text(encoding="utf-8")
        chk("</script" not in vsrc.lower() and "<!--" not in vsrc and "]]>" not in vsrc and ".innerHTML" not in vsrc,
            "auth_vault_js_html_xml_safe", strict_only=False)
        chk(bool(re.search(r"joinServer", vsrc)) and not bool(re.search(r"getAccessToken\s*[:=]\s*function", vsrc)),
            "auth_vault_never_exports_getAccessToken", strict_only=False)
        chk(bool(re.search(r"TCPSocket|direct|cors|relay", vsrc, re.I)),
            "auth_vault_supports_relayless_direct_and_fallback")

    # 7. Pass 2 LAN hardening contracts
    if confirm_f.is_file():
        csrc = confirm_f.read_text(encoding="utf-8")
        chk("allowHostTransferConsent" in csrc, "lan_mod_confirm_gates_host_transfer_behind_consent")
        # Check O(N) blob buffering (must NOT call acc.toByteArray() unconditionally on every chunk!)
        m_chunk = re.search(r"onChunk\s*=\s*chunk\s*->\s*\{(.+?)\n\t\t\};", csrc, re.S)
        no_n2_copy = True
        if m_chunk:
            body = m_chunk.group(1)
            if re.search(r"acc\.write\([^)]+\);\s*\n\s*byte\[\]\s+\w+\s*=\s*acc\.toByteArray\(\);", body):
                no_n2_copy = False
        chk(no_n2_copy, "lan_mod_confirm_blob_buffering_not_on2_copy",
            "acc.toByteArray() called on every chunk (~1GB churn on 8MB JAR)")
        chk("beginLanModSession(this.allowedWorldFiles," in csrc or "allowedPackFiles" in csrc,
            "lan_mod_confirm_passes_modpack_files_to_session_override",
            "1-arg beginLanModSession skips disabled client-only mods inside a Modpack")

    chk("getCommandSpamThresholdSeconds" in srv_src and "getChatSpamThresholdSeconds" in srv_src,
        "worker_server_enables_lan_chat_and_command_spam_thresholds")
    chk("allowServerModCommand" in srv_src and "SERVER_MOD_CMD_MAX_ARGS" in srv_src,
        "worker_server_rate_limits_server_mod_commands")

    disc_src = (JAVA_WEB / "WebLanDiscovery.java").read_text(encoding="utf-8")
    chk("127.0.0.1" in disc_src and "202A" in disc_src and "2066" in disc_src,
        "lan_discovery_enforces_loopback_and_strips_bidi")
    chk("127.0.0.1" in lan_srvs and "0x202A" in lan_srvs and "0x2066" in lan_srvs,
        "lan_servers_enforces_loopback_and_strips_bidi")

    # 8. Pass 3 LAN / P2P / Server-Mod lifecycle hardening contracts
    js_wisp = (REPO / "target_teavm_263" / "src" / "main" / "java" / "io" / "netty" / "channel" / "websocket" / "JsWispTransport.java").read_text(encoding="utf-8")
    chk("closeGuest()" in js_wisp and "LanServers.endLanModSession(lanModSession)" in js_wisp,
        "pass3_js_wisp_transport_closes_guest_p2p_and_ends_session_on_early_error")
    chk("pendingServerMods = null;" in srv_src and "loadedServerModsFingerprint" in srv_src,
        "pass3_worker_server_clears_pending_server_mods_on_stop_and_fingerprints_reload")
    life_src = (JAVA_WEB / "WebWorkerLifecycle.java").read_text(encoding="utf-8")
    chk("post(WebLifecycleMsg.encodeServerMods(spec))" in life_src,
        "pass3_worker_lifecycle_always_posts_server_mods_spec")
    if confirm_f.is_file():
        csrc = confirm_f.read_text(encoding="utf-8")
        chk("activeTransferCancel" in csrc, "pass3_lan_mod_confirm_cancels_inflight_transfer_on_deny")
    wisp_host_src = (JAVA_WEB / "WispHostSession.java").read_text(encoding="utf-8")
    chk("this.hostModBlobs.clear();" in wisp_host_src, "pass3_wisp_host_teardown_clears_mod_blobs")
    chk("MAX_P2P_BUFFERED_BYTES" in net_js and "pendingOfferCode" in net_js,
        "pass3_p2p_slowloris_12mb_buffer_guard_and_pending_offer_present")

    # 9. Pass 4 LAN anti-DDoS control-flood cap, relay disconnect teardown & fallback cleanup contracts
    js_wisp_host = (JAVA_WEB / "JsWispHost.java").read_text(encoding="utf-8")
    chk("MAX_CONTROL_INBOUND_FRAMES" in js_wisp_host and "acceptInboundLength" in js_wisp_host
        and "onSocketClosed()" in js_wisp_host,
        "pass4_js_wisp_host_caps_control_flood_and_tears_down_on_disconnect")
    js_ws_tr = (REPO / "target_teavm_263" / "src" / "main" / "java" / "io" / "netty" / "channel" / "websocket" / "JsWebSocketTransport.java").read_text(encoding="utf-8")
    chk("LanServers.endLanModSession(lanModSession)" in js_ws_tr,
        "pass4_js_websocket_relayless_fallback_ends_lan_mod_session")
    chk("oniceconnectionstatechange" in net_js and "ICE connection failed" in net_js,
        "pass4_p2p_ice_failure_handler_present")

    return passed, failed, warned


P2P_JS_HARNESS = r"""
const fs = require("fs");
const vm = require("vm");
const zlib = require("zlib");

const netPath = process.argv[2];
const code = fs.readFileSync(netPath, "utf8");

let lastTcpTarget = null;
class FakeTCPSocket {
  constructor(host, port, opts) {
    lastTcpTarget = { host, port, opts };
    this.opened = Promise.reject(new Error("mock-refused"));
    this.closed = new Promise(() => {});
  }
  close() { return Promise.resolve(); }
}

const sandbox = {
  console, setTimeout, clearTimeout, URL, TextEncoder, TextDecoder,
  CompressionStream, DecompressionStream,
  atob: (s) => Buffer.from(s, "base64").toString("binary"),
  btoa: (s) => Buffer.from(s, "binary").toString("base64"),
  TCPSocket: FakeTCPSocket,
  RTCPeerConnection: function FakeRTC() {},
  Uint8Array, Int8Array, ArrayBuffer, DataView, Promise, Error, Symbol, Object, Number, String, Math, JSON,
};
sandbox.globalThis = sandbox;
sandbox.window = sandbox;
vm.runInNewContext(code, sandbox, { filename: "minecraft-web-net.js" });

const p2p = sandbox.__minecraftP2pLan;
const tcp = sandbox.__minecraftDirectTcp;

let passed = 0, failed = 0;
function chk(cond, name, detail = "") {
  if (cond) { passed++; console.log(`  [PASS] ${name}${detail ? " (" + detail + ")" : ""}`); }
  else { failed++; console.log(`  [FAIL] ${name}${detail ? ": " + detail : ""}`); }
}

(async () => {
  console.log("\n=== 3c. Pass 2 minecraft-web-net.js P2P SDP/Zip-Bomb & DirectSockets IPv6 Tests ===");
  chk(!!p2p && typeof p2p.validateSdp === "function" && typeof p2p.validateSignalCode === "function",
      "p2p_exports_validators");

  const validSdp = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\na=candidate:1 1 UDP 1 127.0.0.1 9 typ host\r\n";
  chk(p2p.validateSdp(validSdp) === "", "p2p_valid_sdp_accepted");
  chk(p2p.validateSdp("x=1\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n") !== "", "p2p_rejects_missing_v0");
  chk(p2p.validateSdp("v=0\r\n" + "a=x:1\r\n".repeat(260)) !== "", "p2p_rejects_gt_256_lines");
  chk(p2p.validateSdp("v=0\r\n" + "a=candidate:1 1 UDP 1 1.2.3.4 9 typ host\r\n".repeat(66)) !== "", "p2p_rejects_gt_64_ice_candidates");
  chk(p2p.validateSdp("v=0\r\n" + "a=".padEnd(25000, "x") + "\r\n") !== "", "p2p_rejects_gt_24kb_sdp");
  chk(p2p.validateSdp(validSdp + "\x07") !== "", "p2p_rejects_control_chars");

  // 256 KB deflate-raw zip bomb (compresses to ~300 bytes!) MUST abort at 32 KB!
  const bombPlain = Buffer.from(JSON.stringify({ t: "offer", s: "v=0\r\n" + "A".repeat(262144) }));
  const bombDeflated = zlib.deflateRawSync(bombPlain);
  const bombB64Url = bombDeflated.toString("base64").replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
  let bombRejected = false;
  let bombErr = "";
  try {
    await p2p.validateSignalCode("P2PO", "P2PO1:" + bombB64Url);
  } catch (e) {
    bombRejected = true;
    bombErr = String(e.message || e);
  }
  chk(bombRejected && /32 KB|limit/i.test(bombErr), "p2p_256kb_deflate_zip_bomb_aborted_at_32kb",
      `compressed=${bombDeflated.length}B err=${bombErr}`);

  // DirectSockets IPv6 bracket stripping + invalid port rejection
  lastTcpTarget = null;
  tcp.open("[2001:db8::1]", 25565, () => {});
  await new Promise((r) => setTimeout(r, 20));
  chk(lastTcpTarget && lastTcpTarget.host === "2001:db8::1" && lastTcpTarget.port === 25565,
      "direct_tcp_strips_ipv6_brackets", JSON.stringify(lastTcpTarget));

  let invalidPortsRejected = true;
  for (const badPort of [0, -1, 65536, NaN]) {
    lastTcpTarget = null;
    let errKind = -1;
    tcp.open("example.com", badPort, (k) => { errKind = k; });
    await new Promise((r) => setTimeout(r, 15));
    if (lastTcpTarget !== null || errKind !== 3) invalidPortsRejected = false;
  }
  chk(invalidPortsRejected, "direct_tcp_rejects_invalid_ports");

  let createdDcs = [];
  class FakeDataChannel {
    constructor(label) {
      this.label = label;
      this.readyState = "open";
      this.bufferedAmount = 0;
      this.closed = false;
      this.sent = [];
      createdDcs.push(this);
    }
    send(data) { this.sent.push(data); this.bufferedAmount += data.byteLength; }
    close() { this.closed = true; this.readyState = "closed"; if (this.onclose) this.onclose(); }
  }
  class FakeRTC {
    constructor() {
      this.iceGatheringState = "complete";
      this.localDescription = null;
      this._dc = null;
    }
    createDataChannel(label) { this._dc = new FakeDataChannel(label); return this._dc; }
    async createOffer() { return { type: "offer", sdp: "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\na=candidate:1 1 UDP 1 127.0.0.1 9 typ host\r\n" }; }
    async setLocalDescription(desc) { this.localDescription = desc; }
    close() { if (this._dc && !this._dc.closed) this._dc.close(); }
  }
  sandbox.RTCPeerConnection = FakeRTC;

  // Pass 3 live test: pendingOfferCode populated + slowloris >12 MiB bufferedAmount closes peer DataChannel!
  const wispFrames = [];
  p2p.startHost((f) => wispFrames.push(f));
  const offerResult = await new Promise((resolve) => p2p.createOffer((code, err) => resolve({ code, err })));
  const pendingCode = typeof p2p.pendingOfferCode === "function" ? p2p.pendingOfferCode() : "";
  chk(offerResult.code.startsWith("P2PO") && pendingCode === offerResult.code,
      "pass3_p2p_pendingOfferCode_matches_live_offer", `len=${pendingCode.length}`);

  const hostDc = createdDcs[createdDcs.length - 1];
  if (hostDc && hostDc.onopen) hostDc.onopen();
  const openEv = wispFrames.find((f) => (f[0] & 0xFF) === 0x13);
  const streamId = openEv ? ((openEv[1] & 0xFF) | ((openEv[2] & 0xFF) << 8) | ((openEv[3] & 0xFF) << 16) | ((openEv[4] & 0xFF) << 24)) >>> 0 : 0;
  // Simulate slowloris peer whose DataChannel bufferedAmount is already at 12 MiB - 100 B
  hostDc.bufferedAmount = 12 * 1024 * 1024 - 100;
  const wispSendFrame = new Int8Array(5 + 256);
  wispSendFrame[0] = 0x02;
  wispSendFrame[1] = streamId & 0xFF;
  wispSendFrame[2] = (streamId >>> 8) & 0xFF;
  wispSendFrame[3] = (streamId >>> 16) & 0xFF;
  wispSendFrame[4] = (streamId >>> 24) & 0xFF;
  p2p.sendHostWispFrame(wispSendFrame);
  chk(hostDc.closed === true && p2p.hostPeerCount() === 0,
      "pass3_p2p_slowloris_12mb_buffer_closes_dc_and_evicts_peer",
      `closed=${hostDc.closed} peers=${p2p.hostPeerCount()}`);

  // Pass 4 live test: host pre-open WebRTC ICE "failed" clears hostPending & closes pc!
  let createdPcs = [];
  const OrigFakeRTC = sandbox.RTCPeerConnection;
  sandbox.RTCPeerConnection = class TrackedFakeRTC extends OrigFakeRTC {
    constructor() { super(); this.pcClosed = false; this.iceConnectionState = "checking"; this.connectionState = "connecting"; createdPcs.push(this); }
    close() { this.pcClosed = true; super.close(); }
  };
  const offer2 = await new Promise((resolve) => p2p.createOffer((code, err) => resolve({ code, err })));
  const pc2 = createdPcs[createdPcs.length - 1];
  const hadPendingBeforeFail = p2p.pendingOfferCode() === offer2.code;
  pc2.iceConnectionState = "failed";
  if (pc2.oniceconnectionstatechange) pc2.oniceconnectionstatechange();
  chk(hadPendingBeforeFail && pc2.pcClosed && p2p.pendingOfferCode() === "",
      "pass4_p2p_host_ice_failed_clears_pending_and_closes_pc",
      `before=${hadPendingBeforeFail} pcClosed=${pc2.pcClosed} pendingAfter=${JSON.stringify(p2p.pendingOfferCode())}`);
  p2p.stopHost();

  // Pass 5 live test: compact binary SDP (P2PO2:/P2PA2:), aliases (P2P1-/P2PR-), CRLF/truncation/candCount red-team!
  const chromeSdp = [
    "v=0", "o=- 498123456789 2 IN IP4 127.0.0.1", "s=-", "t=0 0",
    "a=group:BUNDLE 0", "m=application 54321 UDP/DTLS/SCTP webrtc-datachannel", "c=IN IP4 203.0.113.42",
    "a=candidate:1 1 udp 2113937151 9a8b7c6d-1234-4abc-9def-0123456789ab.local 54321 typ host generation 0",
    "a=candidate:2 1 udp 1677729535 203.0.113.42 54321 typ srflx raddr 192.168.1.5 rport 54321 generation 0",
    "a=candidate:3 1 udp 2113939711 2001:db8::1 54322 typ host generation 0",
    "a=candidate:4 1 tcp 1518280447 192.168.1.5 9 typ host tcptype active generation 0",
    "a=ice-ufrag:AbCd1234", "a=ice-pwd:XyZ0123456789+/AbCdEfGhIj",
    "a=fingerprint:sha-256 AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99",
    "a=setup:actpass", "a=mid:0", "a=sctp-port:5000", "",
  ].join("\r\n");
  sandbox.RTCPeerConnection = class ChromeFakeRTC extends OrigFakeRTC {
    async createOffer() { return { type: "offer", sdp: chromeSdp }; }
  };
  p2p.startHost(() => {});
  const cOff = await new Promise((resolve) => p2p.createOffer((code, err) => resolve({ code, err })));
  const cDec = await p2p.validateSignalCode("P2PO", cOff.code);
  const cBody = cOff.code.slice(6);
  const cAliasOk = (await p2p.validateSignalCode("P2PO", "P2P1-" + cBody)).t === "offer"
      && (await p2p.validateSignalCode("P2PA", "P2PR-" + cBody)).t === "answer";
  chk(cOff.code.startsWith("P2PO2:") && cOff.code.length < 230 && cAliasOk
      && cDec.s.includes("203.0.113.42 54321 typ srflx")
      && cDec.s.includes("2001:db8:0:0:0:0:0:1 54322 typ host")
      && !cDec.s.includes("192.168.1.5 9 typ host"),
      "pass5_compact_sdp_roundtrip_aliases_and_dummy_tcp_strip", `len=${cOff.code.length}`);
  const rawC = Buffer.from(cBody.replace(/-/g, "+").replace(/_/g, "/"), "base64");
  const toUrlB64 = (b) => Buffer.from(b).toString("base64").replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
  const crlfBuf = Buffer.from(rawC); crlfBuf[2] = 0x0d; crlfBuf[3] = 0x0a;
  const crlfRej = await p2p.validateSignalCode("P2PO", "P2PO2:" + toUrlB64(crlfBuf)).then(() => false, () => true);
  const candOff = 2 + rawC[1] + 1 + rawC[2 + rawC[1]] + 32;
  const cand65 = Buffer.from(rawC); cand65[candOff] = 65;
  const cand65Rej = await p2p.validateSignalCode("P2PO", "P2PO2:" + toUrlB64(cand65)).then(() => false, () => true);
  const truncRej = await p2p.validateSignalCode("P2PO", "P2PO2:" + toUrlB64(rawC.subarray(0, rawC.length - 3))).then(() => false, () => true);
  chk(crlfRej && cand65Rej && truncRej,
      "pass5_compact_sdp_rejects_crlf_cand65_and_truncation",
      `crlf=${crlfRej} cand65=${cand65Rej} trunc=${truncRej}`);
  p2p.stopHost();

  console.log(`\nLAN_DDOS_JS_SUMMARY: passed=${passed} failed=${failed}`);
  if (failed > 0) process.exit(1);
})();
"""


def run_js_p2p_tests() -> tuple[bool, str]:
    with tempfile.TemporaryDirectory(prefix="lan_p2p_js_") as td:
        harness = Path(td) / "p2p_check.js"
        harness.write_text(P2P_JS_HARNESS, encoding="utf-8")
        rp = subprocess.run(
            [str(NODE_BIN), str(harness), str(WASM_GC / "minecraft-web-net.js")],
            capture_output=True, text=True, timeout=30,
        )
        return rp.returncode == 0, rp.stdout + ("\n" + rp.stderr if rp.stderr else "")


def main() -> int:
    ap = argparse.ArgumentParser(description="LAN Anti-DDoS, LAN Mod Sync, Relayless & WorldModProfile selfcheck.")
    ap.add_argument("--strict", action="store_true", help="Fail on any pending Pass 1 requirements")
    args = ap.parse_args()

    java_ok, java_out = run_java_ddos_tests(args.strict)
    print(java_out.rstrip())

    js_ok, js_out = run_js_p2p_tests()
    print(js_out.rstrip())

    sp, sf, sw = run_static_contract_checks(args.strict)
    print(f"\nLAN_DDOS_STATIC_SUMMARY: passed={sp} failed={sf} warned={sw} strict={args.strict}")

    if not java_ok or not js_ok or sf > 0:
        print("LAN_DDOS_SELFCHECK_FAIL")
        return 1
    print("LAN_DDOS_SELFCHECK_PASS")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
