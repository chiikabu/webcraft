"""Regression tests for WebRemoteSkins URL handling, security, dedupe, and fallbacks."""

import base64
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
WEB_REMOTE_SKINS = ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web/WebRemoteSkins.java"
PLAYER_INFO_PATCH = ROOT / "patches/twins/net/minecraft/client/multiplayer/PlayerInfo.json"
JDK = Path(os.environ.get("JDK25_HOME", Path.home() / "Tools/jdk-25"))
JAVAC = shutil.which("javac", path=str(JDK / "bin")) or shutil.which("javac")
JAVA = shutil.which("java", path=str(JDK / "bin")) or shutil.which("java")

SRC = WEB_REMOTE_SKINS.read_text(encoding="utf-8")


def extract_js_body(src, name):
    m = re.search(r"private static native \w+ " + re.escape(name) + r"\(", src)
    if not m:
        raise AssertionError(f"Missing native method {name}")
    ann_start = src.rindex("@JSBody", 0, m.start())
    annotation = src[ann_start:m.start()]
    params_part, script_part = annotation.split("script =", 1)
    args = ",".join(re.findall(r'"(\w+)"', params_part))
    # Replace Java compile-time integer constant references embedded in @JSBody strings.
    script_part = script_part.replace("DIRECT_FETCH_TIMEOUT_MS", "15000")
    code = "".join(json.loads(s) for s in re.findall(r'"(?:[^"\\]|\\.)*"', script_part))
    return f"function {name}({args}) {{\n{code}\n}}\n"


def make_test_src_for_jvm():
    """Rewrite WebRemoteSkins.java native @JSBody hooks to pure-Java test hooks."""
    code = SRC
    code = re.sub(r"import org\.teavm\.jso[^\n]*\n", "", code)
    code = re.sub(r"import org\.jspecify\.annotations\.Nullable;\n", "", code)
    code = code.replace("@Nullable", "")
    code = code.replace(" extends JSObject", "")
    code = re.sub(r"\t@JSFunctor\r?\n", "", code)
    # Strip @JSBody annotations + native methods and append Java stubs backed by Hook.
    first_js = code.index("\t@JSFunctor") if "\t@JSFunctor" in code else code.index("\tprivate interface DirectSkinCallback")
    # Cut from DirectSkinCallback to closing brace of class.
    head = code[:code.index("\tprivate interface DirectSkinCallback")]
    tail = """
	interface DirectSkinCallback {
		void done(boolean ok, Int8Array pngBytes);
	}

	static final class Int8Array {
		final byte[] data;
		Int8Array(byte[] data) { this.data = data; }
		int getLength() { return data.length; }
		byte[] copyToJavaArray() { return data; }
	}

	interface TestHook {
		void fetchDirect(String url, int maxBytes, DirectSkinCallback cb);
		String decodeTextures(String b64);
		String parseRelaySkinPayload(String text);
	}

	static TestHook testHook;

	private static void fetchDirectPngJs(String url, int maxBytes, DirectSkinCallback cb) {
		testHook.fetchDirect(url, maxBytes, cb);
	}

	private static String decodeTextures(String b64) {
		return testHook.decodeTextures(b64);
	}

	private static String parseRelaySkinPayload(String text) {
		return testHook.parseRelaySkinPayload(text);
	}
}
"""
    return head + tail


class WebRemoteSkinsTests(unittest.TestCase):
    def run_node(self, names, body):
        script = (
            "const assert = require('node:assert/strict');\n"
            + "".join(extract_js_body(SRC, n) for n in names)
            + body
        )
        run = subprocess.run(["node", "-"], input=script, text=True, capture_output=True, timeout=30)
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)

    def run_java_harness(self, main_body):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            files = {
                "com/mojang/authlib/properties/Property.java": """
package com.mojang.authlib.properties;
public record Property(String name, String value) {}
""",
                "com/mojang/authlib/properties/PropertyMap.java": """
package com.mojang.authlib.properties;
import java.util.*;
public class PropertyMap {
	private final Map<String, List<Property>> map = new HashMap<>();
	public void put(String key, Property prop) {
		map.computeIfAbsent(key, k -> new ArrayList<>()).add(prop);
	}
	public Collection<Property> get(String key) {
		return map.getOrDefault(key, List.of());
	}
}
""",
                "com/mojang/authlib/GameProfile.java": """
package com.mojang.authlib;
import com.mojang.authlib.properties.PropertyMap;
import java.util.UUID;
public record GameProfile(UUID id, String name, PropertyMap properties) {}
""",
                "com/mojang/blaze3d/platform/NativeImage.java": """
package com.mojang.blaze3d.platform;
import java.io.IOException;
public class NativeImage {
	private final int w, h;
	public boolean closed;
	public static int closedCount;
	public NativeImage(int w, int h) { this.w = w; this.h = h; }
	public int getWidth() { return w; }
	public int getHeight() { return h; }
	public void close() { if (!closed) { closed = true; closedCount++; } }
	public static NativeImage read(byte[] bytes) throws IOException {
		if (bytes.length < 24) throw new IOException("truncated");
		int w = ((bytes[16] & 0xFF) << 24) | ((bytes[17] & 0xFF) << 16) | ((bytes[18] & 0xFF) << 8) | (bytes[19] & 0xFF);
		int h = ((bytes[20] & 0xFF) << 24) | ((bytes[21] & 0xFF) << 16) | ((bytes[22] & 0xFF) << 8) | (bytes[23] & 0xFF);
		return new NativeImage(w, h);
	}
}
""",
                "net/minecraft/resources/Identifier.java": """
package net.minecraft.resources;
import java.util.Objects;
public final class Identifier {
	public final String ns, path;
	private Identifier(String ns, String path) { this.ns = ns; this.path = path; }
	public static Identifier fromNamespaceAndPath(String ns, String path) { return new Identifier(ns, path); }
	public boolean equals(Object o) { return o instanceof Identifier i && ns.equals(i.ns) && path.equals(i.path); }
	public int hashCode() { return Objects.hash(ns, path); }
	public String toString() { return ns + ":" + path; }
}
""",
                "net/minecraft/core/ClientAsset.java": """
package net.minecraft.core;
import net.minecraft.resources.Identifier;
public interface ClientAsset {
	record ResourceTexture(Identifier id, Identifier texturePath) {}
}
""",
                "net/minecraft/world/entity/player/PlayerModelType.java": """
package net.minecraft.world.entity.player;
public enum PlayerModelType {
	WIDE, SLIM;
	public static PlayerModelType byLegacyServicesName(String name) {
		return "slim".equals(name) ? SLIM : WIDE;
	}
}
""",
                "net/minecraft/world/entity/player/PlayerSkin.java": """
package net.minecraft.world.entity.player;
import net.minecraft.core.ClientAsset;
public record PlayerSkin(ClientAsset.ResourceTexture body, Object cape, Object elytra, PlayerModelType model, boolean secure) {}
""",
                "net/minecraft/client/renderer/texture/DynamicTexture.java": """
package net.minecraft.client.renderer.texture;
import com.mojang.blaze3d.platform.NativeImage;
import java.util.function.Supplier;
public class DynamicTexture {
	public final NativeImage image;
	public DynamicTexture(Supplier<String> name, NativeImage image) { this.image = image; }
}
""",
                "net/minecraft/client/renderer/texture/TextureResources.java": """
package net.minecraft.client.renderer.texture;
import com.mojang.blaze3d.platform.NativeImage;
import java.util.function.Supplier;
public class TextureResources {
	public final NativeImage image;
	private TextureResources(NativeImage image) { this.image = image; }
	public static TextureResources from2dImage(Supplier<String> name, NativeImage image) {
		return new TextureResources(image);
	}
}
""",
                "net/minecraft/client/renderer/texture/ExternalTextureProvider.java": """
package net.minecraft.client.renderer.texture;
public class ExternalTextureProvider {
	public final TextureResources resources;
	public ExternalTextureProvider(TextureResources resources) { this.resources = resources; }
}
""",
                "net/minecraft/client/renderer/texture/TextureManager.java": """
package net.minecraft.client.renderer.texture;
import java.util.*;
import net.minecraft.resources.Identifier;
public class TextureManager {
	public final Map<Identifier, DynamicTexture> registered = new LinkedHashMap<>();
	public final List<Identifier> released = new ArrayList<>();
	public int registerCount;
	public void register(Identifier id, DynamicTexture tex) {
		registered.put(id, tex);
		registerCount++;
	}
	public void registerProvider(Identifier id, ExternalTextureProvider provider) {
		registered.put(id, new DynamicTexture(() -> id.toString(), provider.resources.image));
		registerCount++;
	}
	public void release(Identifier id) {
		registered.remove(id);
		released.add(id);
	}
}
""",
                "net/minecraft/client/renderer/texture/SkinTextureDownloader.java": """
package net.minecraft.client.renderer.texture;
import com.mojang.blaze3d.platform.NativeImage;
public class SkinTextureDownloader {
	public static NativeImage processLegacySkin(NativeImage img, String label) {
		if (img.getWidth() == 64 && (img.getHeight() == 64 || img.getHeight() == 32)) {
			if (img.getHeight() == 32) {
				img.close();
				return new NativeImage(64, 64);
			}
			return img;
		}
		img.close();
		throw new IllegalStateException("bad dims");
	}
}
""",
                "net/minecraft/client/Minecraft.java": """
package net.minecraft.client;
import net.minecraft.client.renderer.texture.TextureManager;
public class Minecraft {
	public static Minecraft INSTANCE = new Minecraft();
	public TextureManager textureManager = new TextureManager();
	public static Minecraft getInstance() { return INSTANCE; }
	public TextureManager getTextureManager() { return textureManager; }
}
""",
                "net/minecraft/client/web/WebRelayAuth.java": """
package net.minecraft.client.web;
public final class WebRelayAuth {
	public static String relay = "";
	public static String relayUrl() { return relay; }
}
""",
                "net/minecraft/client/web/WebRelayRpc.java": """
package net.minecraft.client.web;
import java.util.*;
public final class WebRelayRpc {
	public interface ResponseHandler { void response(int status, String body); }
	public interface Stub { void post(String path, String body, ResponseHandler cb); }
	public static Stub stub;
	public static final List<String> bodies = new ArrayList<>();
	public static void post(String path, String body, ResponseHandler cb) {
		bodies.add(body);
		stub.post(path, body, cb);
	}
}
""",
                "net/minecraft/client/web/WebRemoteSkins.java": make_test_src_for_jvm(),
                "net/minecraft/client/web/Harness.java": """
package net.minecraft.client.web;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import com.mojang.blaze3d.platform.NativeImage;
import java.nio.charset.StandardCharsets;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.player.PlayerModelType;
import net.minecraft.world.entity.player.PlayerSkin;
public class Harness {
	static byte[] fakePng(int w, int h) {
		byte[] b = new byte[24];
		b[0] = (byte)0x89; b[1] = 0x50; b[2] = 0x4E; b[3] = 0x47;
		b[4] = 0x0D; b[5] = 0x0A; b[6] = 0x1A; b[7] = 0x0A;
		b[16] = (byte)(w >>> 24); b[17] = (byte)(w >>> 16); b[18] = (byte)(w >>> 8); b[19] = (byte)w;
		b[20] = (byte)(h >>> 24); b[21] = (byte)(h >>> 16); b[22] = (byte)(h >>> 8); b[23] = (byte)h;
		return b;
	}
	static GameProfile profile(UUID id, String url, String model) {
		PropertyMap pm = new PropertyMap();
		if (url != null) {
			String meta = model != null ? ",\\"metadata\\":{\\"model\\":\\"" + model + "\\"}" : "";
			String json = "{\\"textures\\":{\\"SKIN\\":{\\"url\\":\\"" + url + "\\"" + meta + "}}}";
			String b64 = Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
			pm.put("textures", new Property("textures", b64));
		}
		return new GameProfile(id, "Test", pm);
	}
	static String simpleDecode(String b64) {
		try {
			String s = new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8);
			int u = s.indexOf("\\"url\\":\\"");
			if (u < 0) return "";
			int uStart = u + 7;
			int uEnd = s.indexOf('"', uStart);
			String url = s.substring(uStart, uEnd);
			String model = s.contains("\\"model\\":\\"slim\\"") ? "slim" : "classic";
			return url + "\\t" + model;
		} catch (Exception e) { return ""; }
	}
	public static void main(String[] args) throws Exception {
""" + main_body + """
	}
}
""",
            }
            java_paths = []
            for rel, content in files.items():
                p = root / rel
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text(content, encoding="utf-8")
                java_paths.append(str(p))
            comp = subprocess.run([JAVAC, "-d", str(root / "out")] + java_paths, capture_output=True, text=True, timeout=60)
            self.assertEqual(comp.returncode, 0, "javac failed:\n" + comp.stdout + comp.stderr)
            run = subprocess.run(
                [JAVA, "-ea", "-cp", str(root / "out"), "net.minecraft.client.web.Harness"],
                capture_output=True, text=True, timeout=30,
            )
            self.assertEqual(run.returncode, 0, "java harness failed:\n" + run.stdout + run.stderr)

    def test_sanitize_skin_url_and_png_checks(self):
        self.run_java_harness(r"""
		// Valid HTTPS and upgraded HTTP public skin URLs
		assert "https://textures.minecraft.net/texture/abc123".equals(
			WebRemoteSkins.sanitizeSkinUrl("https://textures.minecraft.net/texture/abc123"));
		assert "https://textures.minecraft.net/texture/abc123".equals(
			WebRemoteSkins.sanitizeSkinUrl("http://textures.minecraft.net/texture/abc123"));
		assert "https://textures.minecraft.net/texture/abc123".equals(
			WebRemoteSkins.sanitizeSkinUrl("http://TEXTURES.MINECRAFT.NET:80/texture/abc123#frag"));
		assert "https://textures.minecraft.net/texture/abc123".equals(
			WebRemoteSkins.sanitizeSkinUrl("https://textures.minecraft.net.:443/texture/abc123"));
		assert "https://littleskin.cn/textures/deadbeef".equals(
			WebRemoteSkins.sanitizeSkinUrl("https://littleskin.cn/textures/deadbeef"));
		assert "https://littleskin.cn/textures/deadbeef".equals(
			WebRemoteSkins.sanitizeSkinUrl("http://littleskin.cn/textures/deadbeef"));
		assert "https://skins.example.com:8443/tex.png?v=1".equals(
			WebRemoteSkins.sanitizeSkinUrl("https://skins.example.com:8443/tex.png?v=1"));
		assert "https://172.15.0.1/skin.png".equals(
			WebRemoteSkins.sanitizeSkinUrl("https://172.15.0.1/skin.png"));

		// Rejected schemes, hosts, private/loopback/link-local IPv4 & IPv6, malformed authorities
		String[] bad = {
			null, "", "   ",
			"javascript:alert(1)",
			"data:image/png;base64,iVBORw0KGgo=",
			"file:///etc/passwd",
			"blob:https://example.com/123",
			"ftp://textures.minecraft.net/texture/abc",
			"//textures.minecraft.net/texture/abc",
			"/texture/abc",
			"https://textures.minecraft.net",
			"https://textures.minecraft.net?a=1",
			"http://textures.minecraft.net:8080/texture/abc",
			"https://user:pass@textures.minecraft.net/texture/abc",
			"https://evil.com\\@textures.minecraft.net/texture/abc",
			"https://textures.minecraft.net/texture/a b",
			"https://localhost/skin.png",
			"https://LOCALHOST./skin.png",
			"https://sub.localhost/skin.png",
			"https://printer.local/skin.png",
			"https://printer.local./skin.png",
			"https://metadata.google.internal/computeMetadata/v1/",
			"https://box.localdomain/skin.png",
			"https://router.home.arpa/skin.png",
			"https://nas.lan/skin.png",
			"https://intranet/skin.png",
			"https://127.0.0.1/skin.png",
			"https://127.255.255.254/skin.png",
			"https://127.1/skin.png",
			"https://0177.0.0.1/skin.png",
			"https://0x7f.0.0.1/skin.png",
			"https://2130706433/skin.png",
			"https://0x7f000001/skin.png",
			"https://10.0.0.1/skin.png",
			"https://172.16.0.1/skin.png",
			"https://172.31.255.255/skin.png",
			"https://192.168.1.1/skin.png",
			"https://169.254.169.254/latest/meta-data/",
			"https://100.64.0.1/skin.png",
			"https://0.0.0.0/skin.png",
			"https://224.0.0.1/skin.png",
			"https://255.255.255.255/skin.png",
			"https://[::1]/skin.png",
			"https://[fe80::1]/skin.png",
			"https://[fd00::1]/skin.png",
			"https://[::ffff:127.0.0.1]/skin.png",
			"https://[2001:db8::1]/skin.png",
		};
		for (String u : bad) {
			String got = WebRemoteSkins.sanitizeSkinUrl(u);
			assert got.isEmpty() : "Expected rejection for " + u + ", got " + got;
		}
		assert WebRemoteSkins.sanitizeSkinUrl("https://textures.minecraft.net/" + "a".repeat(2100)).isEmpty();

		// PNG magic & size & dimensions
		assert WebRemoteSkins.isValidPngBytes(fakePng(64, 64));
		assert !WebRemoteSkins.isValidPngBytes(null);
		assert !WebRemoteSkins.isValidPngBytes("<html>not png</html>".getBytes(StandardCharsets.UTF_8));
		byte[] huge = new byte[WebRemoteSkins.MAX_SKIN_PNG_BYTES + 1];
		System.arraycopy(fakePng(64, 64), 0, huge, 0, 24);
		assert !WebRemoteSkins.isValidPngBytes(huge);
		assert WebRemoteSkins.isValidSkinDimensions(64, 64);
		assert WebRemoteSkins.isValidSkinDimensions(64, 32);
		assert !WebRemoteSkins.isValidSkinDimensions(128, 128);
		assert !WebRemoteSkins.isValidSkinDimensions(32, 32);
		assert !WebRemoteSkins.isValidSkinDimensions(64, 16);
""")

    def test_url_fetch_dedupe_v4_fallback_and_local_packed_only(self):
        self.run_java_harness(r"""
		List<String> fetchedUrls = new ArrayList<>();
		Map<String, byte[]> responses = new HashMap<>();
		List<Runnable> pendingCallbacks = new ArrayList<>();

		WebRemoteSkins.testHook = new WebRemoteSkins.TestHook() {
			@Override
			public void fetchDirect(String url, int maxBytes, WebRemoteSkins.DirectSkinCallback cb) {
				assert maxBytes == WebRemoteSkins.MAX_SKIN_PNG_BYTES;
				fetchedUrls.add(url);
				pendingCallbacks.add(() -> {
					byte[] data = responses.get(url);
					cb.done(data != null, data != null ? new WebRemoteSkins.Int8Array(data) : null);
				});
			}
			@Override
			public String decodeTextures(String b64) { return simpleDecode(b64); }
			@Override
			public String parseRelaySkinPayload(String text) {
				int nl = text.indexOf('\n');
				return nl >= 0 ? text : "";
			}
		};

		// 1. Offline v3 UUID with textures.SKIN.url (http upgraded to https) + dedupe across 2 skulls/players
		UUID v3a = UUID.nameUUIDFromBytes("OfflinePlayer:Alice".getBytes(StandardCharsets.UTF_8));
		UUID v3b = UUID.nameUUIDFromBytes("OfflinePlayer:Bob".getBytes(StandardCharsets.UTF_8));
		assert v3a.version() == 3 && v3b.version() == 3;
		String rawHttp = "http://textures.minecraft.net/texture/shared123";
		String httpsNorm = "https://textures.minecraft.net/texture/shared123";
		responses.put(httpsNorm, fakePng(64, 64));

		GameProfile pA = profile(v3a, rawHttp, "slim");
		GameProfile pB = profile(v3b, "https://TEXTURES.MINECRAFT.NET/texture/shared123", "classic");

		assert WebRemoteSkins.get(pA) == null;
		assert WebRemoteSkins.pending(pA);
		// Second profile pointing to identical normalized URL while first is in-flight must NOT trigger a 2nd fetch!
		assert WebRemoteSkins.get(pB) == null;
		assert WebRemoteSkins.pending(pB);
		assert fetchedUrls.size() == 1 : "Expected 1 deduped fetch, got " + fetchedUrls;
		assert fetchedUrls.get(0).equals(httpsNorm);

		// Complete the single fetch
		pendingCallbacks.remove(0).run();
		PlayerSkin skinA = WebRemoteSkins.get(pA);
		PlayerSkin skinB = WebRemoteSkins.get(pB);
		assert skinA != null && skinB != null;
		assert skinA.model() == PlayerModelType.SLIM;
		assert skinB.model() == PlayerModelType.WIDE;
		assert skinA.body().texturePath().equals(skinB.body().texturePath());
		assert !WebRemoteSkins.pending(pA) && !WebRemoteSkins.pending(pB);
		assert Minecraft.getInstance().getTextureManager().registerCount == 1;

		// 2. Two decorative skulls with NIL_UUID and DIFFERENT textures URLs must NOT thrash each other
		UUID nil = new UUID(0L, 0L);
		String skullUrl1 = "https://textures.minecraft.net/texture/skull1";
		String skullUrl2 = "https://textures.minecraft.net/texture/skull2";
		responses.put(skullUrl1, fakePng(64, 32)); // legacy 64x32 skull texture
		responses.put(skullUrl2, fakePng(64, 64));
		GameProfile skull1 = profile(nil, skullUrl1, null);
		GameProfile skull2 = profile(nil, skullUrl2, null);
		assert WebRemoteSkins.get(skull1) == null;
		assert WebRemoteSkins.get(skull2) == null;
		while (!pendingCallbacks.isEmpty()) pendingCallbacks.remove(0).run();
		PlayerSkin sk1 = WebRemoteSkins.get(skull1);
		PlayerSkin sk2 = WebRemoteSkins.get(skull2);
		assert sk1 != null && sk2 != null;
		assert !sk1.body().texturePath().equals(sk2.body().texturePath());
		assert Minecraft.getInstance().getTextureManager().released.isEmpty();

		// 3. Local player (packedOnly=true): skips network when no textures property, uses textures.SKIN.url when present
		UUID localV4 = UUID.fromString("8667ba71-b85a-4004-af54-457a9734eed7");
		assert localV4.version() == 4;
		int fetchesBeforeLocal = fetchedUrls.size();
		GameProfile localPlain = profile(localV4, null, null);
		assert WebRemoteSkins.get(localPlain, true) == null;
		assert fetchedUrls.size() == fetchesBeforeLocal : "Local player without textures must not hit network";

		String littleSkin = "https://littleskin.cn/textures/local123";
		responses.put(littleSkin, fakePng(64, 64));
		GameProfile localWithPlugin = profile(localV4, littleSkin, "slim");
		assert WebRemoteSkins.get(localWithPlugin, true) == null;
		assert fetchedUrls.size() == fetchesBeforeLocal + 1;
		assert fetchedUrls.get(fetchedUrls.size() - 1).equals(littleSkin);
		pendingCallbacks.remove(0).run();
		PlayerSkin localSkin = WebRemoteSkins.get(localWithPlugin, true);
		assert localSkin != null && localSkin.model() == PlayerModelType.SLIM;

		// Local player with failing textures.SKIN.url must NOT fall back to minotar.net
		GameProfile localFailingUrl = profile(localV4, "https://littleskin.cn/textures/missing404", null);
		assert WebRemoteSkins.get(localFailingUrl, true) == null;
		pendingCallbacks.remove(0).run();
		assert pendingCallbacks.isEmpty();
		assert WebRemoteSkins.get(localFailingUrl, true) == null;
		for (String u : fetchedUrls) {
			assert !u.contains("minotar.net") && !u.contains("mc-heads.net") : "Unexpected fallback URL: " + u;
		}

		// 4. Remote v3 offline UUID without textures is skipped with 0 network requests
		UUID v3NoTex = UUID.nameUUIDFromBytes("OfflinePlayer:NoTex".getBytes(StandardCharsets.UTF_8));
		int beforeSkip = fetchedUrls.size();
		GameProfile pNoTex = profile(v3NoTex, null, null);
		assert WebRemoteSkins.get(pNoTex) == null;
		assert !WebRemoteSkins.pending(pNoTex);
		assert fetchedUrls.size() == beforeSkip;

		// Remote v3 UUID whose SKIN.url fails does NOT fall back to minotar.net
		UUID v3Fail = UUID.nameUUIDFromBytes("OfflinePlayer:FailUrl".getBytes(StandardCharsets.UTF_8));
		GameProfile pV3Fail = profile(v3Fail, "https://littleskin.cn/textures/v3-404", null);
		assert WebRemoteSkins.get(pV3Fail) == null;
		pendingCallbacks.remove(0).run();
		assert pendingCallbacks.isEmpty();
		assert !WebRemoteSkins.pending(pV3Fail);
		assert fetchedUrls.get(fetchedUrls.size() - 1).equals("https://littleskin.cn/textures/v3-404");

		// 5. Remote v4 UUID whose SKIN.url fails falls back to minotar.net/skin/<uuid> (never mc-heads.net)
		UUID v4Fallback = UUID.fromString("11111111-2222-4333-8444-555555555555");
		assert v4Fallback.version() == 4;
		String minotarUrl = "https://minotar.net/skin/11111111222243338444555555555555";
		responses.put(minotarUrl, fakePng(64, 64));
		GameProfile pV4FailUrl = profile(v4Fallback, "https://littleskin.cn/textures/broken-v4", null);
		assert WebRemoteSkins.get(pV4FailUrl) == null;
		pendingCallbacks.remove(0).run(); // broken-v4 fails -> queues minotar fallback
		assert fetchedUrls.get(fetchedUrls.size() - 1).equals(minotarUrl);
		assert WebRemoteSkins.pending(pV4FailUrl);
		pendingCallbacks.remove(0).run(); // minotar succeeds
		assert WebRemoteSkins.get(pV4FailUrl) != null;
		assert !WebRemoteSkins.pending(pV4FailUrl);

		// 6. Direct CORS failure falls back to relay when configured; unsafe URLs are never sent to direct or relay
		WebRelayAuth.relay = "https://relay.example.com";
		WebRelayRpc.stub = (path, body, cb) -> {
			String b64 = Base64.getEncoder().encodeToString(fakePng(64, 64));
			cb.response(200, "slim\n" + b64);
		};
		UUID v3Relay = UUID.nameUUIDFromBytes("OfflinePlayer:RelayFallback".getBytes(StandardCharsets.UTF_8));
		String corsBlockedUrl = "https://nocors.example.com/textures/abc";
		GameProfile pRelay = profile(v3Relay, corsBlockedUrl, null);
		assert WebRemoteSkins.get(pRelay) == null;
		pendingCallbacks.remove(0).run(); // direct fails -> relay succeeds
		assert WebRemoteSkins.get(pRelay) != null;
		assert WebRelayRpc.bodies.size() == 1 && WebRelayRpc.bodies.get(0).contains(corsBlockedUrl);

		// Unsafe private URL must NEVER be fetched directly or forwarded to relay
		int fetchesBeforeUnsafe = fetchedUrls.size();
		int relaysBeforeUnsafe = WebRelayRpc.bodies.size();
		GameProfile pUnsafe = profile(v3NoTex, "http://127.0.0.1/internal.png", null);
		assert WebRemoteSkins.get(pUnsafe) == null;
		assert fetchedUrls.size() == fetchesBeforeUnsafe;
		assert WebRelayRpc.bodies.size() == relaysBeforeUnsafe;

		// 7. Wrong dimensions PNG (128x128) is rejected cleanly and NativeImage is closed
		WebRelayAuth.relay = "";
		String badDimsUrl = "https://textures.minecraft.net/texture/hd128";
		responses.put(badDimsUrl, fakePng(128, 128));
		int closedBefore = NativeImage.closedCount;
		int regsBefore = Minecraft.getInstance().getTextureManager().registerCount;
		GameProfile pBadDims = profile(v3NoTex, badDimsUrl, null);
		assert WebRemoteSkins.get(pBadDims) == null;
		pendingCallbacks.remove(0).run();
		assert WebRemoteSkins.get(pBadDims) == null;
		assert NativeImage.closedCount == closedBefore + 1;
		assert Minecraft.getInstance().getTextureManager().registerCount == regsBefore;
""")

    def test_js_decode_textures_and_fetch_guards(self):
        self.run_node(
            ["decodeTextures", "fetchDirectPngJs", "parseRelaySkinPayload"],
            r"""
const b64 = (obj) => Buffer.from(JSON.stringify(obj), 'utf8').toString('base64');

// decodeTextures: standard, slim, whitespace/newlines, URL-safe unpadded base64, invalid payloads
assert.equal(
  decodeTextures(b64({ textures: { SKIN: { url: 'http://textures.minecraft.net/texture/abc', metadata: { model: 'slim' } } } })),
  'http://textures.minecraft.net/texture/abc\tslim'
);
const padded = b64({ textures: { SKIN: { url: 'https://littleskin.cn/textures/123' } } });
const messy = '  ' + padded.slice(0, 10) + '\n' + padded.slice(10).replace(/=+$/, '').replace(/\+/g, '-').replace(/\//g, '_') + '\r\n';
assert.equal(decodeTextures(messy), 'https://littleskin.cn/textures/123\tclassic');
assert.equal(decodeTextures(b64({ textures: { SKIN: { url: 12345 } } })), '');
assert.equal(decodeTextures('not-base64!!!'), '');

// fetchDirectPngJs: enforces https://, cors, omit, no-referrer, PNG magic, size cap (Content-Length & streaming)
const pngBytes = new Uint8Array([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4]);
const htmlBytes = new TextEncoder().encode('<html>not a png</html>');

async function runFetchTests() {
  const calls = [];
  let nextResp = null;
  globalThis.fetch = async (url, opts) => {
    calls.push({ url, opts });
    return nextResp();
  };

  const callFetch = (url, maxBytes) => new Promise((resolve) => {
    fetchDirectPngJs(url, maxBytes, (ok, arr) => resolve({ ok, arr }));
  });

  // 1. Non-https URL rejected before fetch
  let res = await callFetch('http://textures.minecraft.net/texture/a', 1024);
  assert.equal(res.ok, false);
  assert.equal(calls.length, 0);

  // 2. Valid PNG streamed response succeeds and sets security fetch options
  nextResp = () => ({
    ok: true,
    status: 200,
    headers: { get: (k) => (k === 'content-length' ? String(pngBytes.length) : null) },
    body: {
      getReader() {
        let i = 0;
        return {
          async read() {
            if (i === 0) { i++; return { done: false, value: pngBytes.subarray(0, 6) }; }
            if (i === 1) { i++; return { done: false, value: pngBytes.subarray(6) }; }
            return { done: true, value: undefined };
          },
          cancel() {}
        };
      }
    }
  });
  res = await callFetch('https://textures.minecraft.net/texture/ok', 1024);
  assert.equal(res.ok, true);
  assert.equal(res.arr.length, pngBytes.length);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].opts.mode, 'cors');
  assert.equal(calls[0].opts.credentials, 'omit');
  assert.equal(calls[0].opts.referrerPolicy, 'no-referrer');

  // 3. Non-PNG HTML response rejected
  nextResp = () => ({
    ok: true,
    status: 200,
    headers: { get: () => null },
    async arrayBuffer() { return htmlBytes.buffer.slice(htmlBytes.byteOffset, htmlBytes.byteOffset + htmlBytes.byteLength); }
  });
  res = await callFetch('https://textures.minecraft.net/texture/html', 1024);
  assert.equal(res.ok, false);

  // 4. Oversized Content-Length rejected before reading body
  let bodyRead = false;
  nextResp = () => ({
    ok: true,
    status: 200,
    headers: { get: (k) => (k === 'content-length' ? '9999999' : null) },
    async arrayBuffer() { bodyRead = true; return pngBytes.buffer; }
  });
  res = await callFetch('https://textures.minecraft.net/texture/cl-big', 1024);
  assert.equal(res.ok, false);
  assert.equal(bodyRead, false);

  // 5. Oversized streaming body cancels reader and fails
  let canceled = false;
  nextResp = () => ({
    ok: true,
    status: 200,
    headers: { get: () => null },
    body: {
      getReader() {
        let n = 0;
        return {
          async read() {
            n++;
            if (n === 1) return { done: false, value: new Uint8Array(600) };
            return { done: false, value: new Uint8Array(600) };
          },
          cancel() { canceled = true; }
        };
      }
    }
  });
  res = await callFetch('https://textures.minecraft.net/texture/stream-big', 1024);
  assert.equal(res.ok, false);
  assert.equal(canceled, true);
}

runFetchTests().catch((err) => { console.error(err); process.exit(1); });
""",
        )

    def test_player_info_patch_and_no_mcheads(self):
        self.assertNotIn("mc-heads.net", SRC)
        patch_text = PLAYER_INFO_PATCH.read_text(encoding="utf-8")
        self.assertIn("WebRemoteSkins.get(this.profile, minecraft.isLocalPlayer(this.profile.id()))", patch_text)
        self.assertNotIn("if (!minecraft.isLocalPlayer(this.profile.id()))", patch_text)


if __name__ == "__main__":
    unittest.main()
