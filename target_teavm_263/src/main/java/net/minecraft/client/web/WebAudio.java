// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceProvider;
import org.jspecify.annotations.Nullable;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.JSProperty;
import org.teavm.jso.ajax.XMLHttpRequest;
import org.teavm.jso.core.JSArrayReader;
import org.teavm.jso.core.JSString;
import org.teavm.jso.typedarrays.Int8Array;
import org.teavm.jso.webaudio.AudioBuffer;
import org.teavm.jso.webaudio.AudioContext;

public final class WebAudio {
	private static final String MANIFEST = "assets/minecraft/sounds.json";

	private static @Nullable Map<String, String> hashes;
	private static String[] assetPaths = new String[0];

	private static @Nullable AudioContext ctx;
	private static boolean armed;
	private static boolean audioAvailable;
	private static boolean contextTried;

	private static final long DEFAULT_CACHE_BYTES = 48L * 1024L * 1024L;
	private static final long LOW_RAM_CACHE_BYTES = 16L * 1024L * 1024L;

	private static long cacheCapBytes = defaultCacheCapBytes();
	private static LruByteCache<String, AudioBuffer> decoded =
		new LruByteCache<>(cacheCapBytes, WebAudio::pcmBytes);

	private static long defaultCacheCapBytes() {
		return isLowRamDevice() ? LOW_RAM_CACHE_BYTES : DEFAULT_CACHE_BYTES;
	}

	@JSBody(script = "try {"
		+ "var n = typeof navigator !== 'undefined' ? navigator : {};"
		+ "var mem = n.deviceMemory || 8;"
		+ "var isCrOS = /\\bCrOS\\b/.test(n.userAgent || '');"
		+ "return mem <= 4 || (isCrOS && mem < 8);"
		+ "} catch (e) { return false; }")
	private static native boolean isLowRamDevice();

	public static void setLowEnd(final boolean lowEnd) {
		long target = (lowEnd || isLowRamDevice()) ? LOW_RAM_CACHE_BYTES : DEFAULT_CACHE_BYTES;
		if (target != cacheCapBytes) {
			// Access order runs oldest to newest. Normal eviction keeps the most recent buffers.
			LruByteCache<String, AudioBuffer> resized = new LruByteCache<>(target, WebAudio::pcmBytes);
			for (Map.Entry<String, AudioBuffer> entry : decoded.asMap().entrySet()) {
				resized.put(entry.getKey(), entry.getValue());
			}
			decoded = resized;
			cacheCapBytes = target;
		}
	}

	private static long pcmBytes(final AudioBuffer buffer) {
		return (long) buffer.getLength() * buffer.getNumberOfChannels() * 4L;
	}
	private static final Map<String, List<Consumer<@Nullable AudioBuffer>>> pending = new HashMap<>();
	private static final Map<String, String> deferredLoads = new LinkedHashMap<>();
	private static final Map<String, String> packStreams = new HashMap<>();

	private static int decodeCount;
	private static int playCount;
	private static int failCount;
	private static int loadGeneration;

	private WebAudio() {
	}

	private static Map<String, String> hashes() {
		if (hashes == null) {
			SoundIndexJs parsed = fetchIndex();
			Map<String, String> map;
			if (parsed != null) {
				int count = parsed.getCount();
				map = new HashMap<>(count > 0 ? (count * 4 / 3) + 1 : 4);
				String[] paths = new String[count + 1];
				paths[0] = MANIFEST;
				String joinedKeys = parsed.getJoinedPaths();
				String joinedVals = parsed.getJoinedHashes();
				int kPos = 0, kLen = joinedKeys.length();
				int vPos = 0, vLen = joinedVals.length();
				for (int i = 0; i < count; i++) {
					int kNl = joinedKeys.indexOf('\n', kPos);
					String key = kNl < 0 ? joinedKeys.substring(kPos, kLen) : joinedKeys.substring(kPos, kNl);
					kPos = kNl < 0 ? kLen : kNl + 1;
					int vNl = joinedVals.indexOf('\n', vPos);
					String val = vNl < 0 ? joinedVals.substring(vPos, vLen) : joinedVals.substring(vPos, vNl);
					vPos = vNl < 0 ? vLen : vNl + 1;
					map.put(key, val);
					paths[i + 1] = "assets/" + key;
				}
				assetPaths = paths;
			} else {
				map = new HashMap<>(4);
				// Keep sounds.json indexed even if sounds_index.json is missing so subtitles still resolve.
				assetPaths = new String[] { MANIFEST };
			}
			hashes = map;
			System.out.println("[26.3-web] sounds_index.json: " + map.size() + " sounds");
		}
		return hashes;
	}

	private static @Nullable SoundIndexJs fetchIndex() {
		String prefetched = consumePrefetchedIndex();
		if (prefetched != null) {
			return parseIndex(prefetched);
		}
		XMLHttpRequest xhr = WebPackResources.getSync(Credits.open(16136, 30250, 50385, 23859, 65126, 56952, 20221, 9246, 4539, 32873, 63645, 55483, 13858, 63345, 22935, 47295, 34047), false);
		return xhr == null ? null : parseIndex(xhr.getResponseText());
	}

	@JSBody(params = {}, script = "var t = globalThis.__minecraftSoundsIndexText;"
		+ "if (typeof t === 'string') { globalThis.__minecraftSoundsIndexText = undefined; return t; }"
		+ "return null;")
	private static native @Nullable String consumePrefetchedIndex();

	public static String[] assetPaths() {
		hashes();
		return assetPaths;
	}

	@JSBody(params = { "json" }, script = ""
		+ "var o; try { o = JSON.parse(json); } catch (e) { return null; }"
		+ "if (!o || typeof o !== 'object' || Array.isArray(o)) { return null; }"
		+ "var ev = [], snd = [];"
		+ "for (var k in o) {"
		+ " if (!Object.prototype.hasOwnProperty.call(o, k)) { continue; }"
		+ " var e = o[k];"
		+ " if (!e || typeof e !== 'object' || Array.isArray(e)) { return null; }"
		+ " if (/[\\n\\t\\u0002\\u0003]/.test(k)) { return null; }"
		+ " var rep = e.replace;"
		+ " if (rep === undefined) { rep = false; } else if (typeof rep !== 'boolean') { return null; }"
		+ " var sub = e.subtitle;"
		+ " if (sub === undefined || sub === null) { sub = '\\u0003'; } else if (typeof sub === 'string') { if (/[\\n\\t\\u0002\\u0003]/.test(sub)) { return null; } } else { return null; }"
		+ " var arr = e.sounds; if (arr === undefined || arr === null) { arr = []; } if (!Array.isArray(arr)) { return null; }"
		+ " var start = snd.length;"
		+ " for (var i = 0; i < arr.length; i++) {"
		+ "  var s = arr[i]; var name, vol = 1, pitch = 1, weight = 1, stream = false, preload = false, att = 16, type = 'file';"
		+ "  if (typeof s === 'string') { name = s; }"
		+ "  else if (s && typeof s === 'object' && !Array.isArray(s)) {"
		+ "   name = s.name;"
		+ "   if (typeof name !== 'string') { return null; }"
		+ "   if (s.volume !== undefined) { if (typeof s.volume !== 'number' || !isFinite(s.volume)) { return null; } vol = s.volume; }"
		+ "   if (s.pitch !== undefined) { if (typeof s.pitch !== 'number' || !isFinite(s.pitch)) { return null; } pitch = s.pitch; }"
		+ "   if (s.weight !== undefined) { if (typeof s.weight !== 'number' || !isFinite(s.weight) || Math.floor(s.weight) !== s.weight) { return null; } weight = s.weight; }"
		+ "   if (s.stream !== undefined) { if (typeof s.stream !== 'boolean') { return null; } stream = s.stream; }"
		+ "   if (s.preload !== undefined) { if (typeof s.preload !== 'boolean') { return null; } preload = s.preload; }"
		+ "   if (s.attenuation_distance !== undefined) { if (typeof s.attenuation_distance !== 'number' || !isFinite(s.attenuation_distance) || Math.floor(s.attenuation_distance) !== s.attenuation_distance) { return null; } att = s.attenuation_distance; }"
		+ "   if (s.type !== undefined) { if (typeof s.type !== 'string') { return null; } type = s.type; }"
		+ "  } else { return null; }"
		+ "  if (/[\\n\\t\\u0002\\u0003]/.test(name) || /[\\n\\t\\u0002\\u0003]/.test(type)) { return null; }"
		+ "  snd.push([name, String(vol), String(pitch), String(weight), stream ? '1' : '0', preload ? '1' : '0', String(att), type].join('\\t'));"
		+ " }"
		+ " ev.push([k, rep ? '1' : '0', sub, String(start), String(snd.length - start)].join('\\t'));"
		+ "}"
		+ "return ev.join('\\n') + '\\u0002' + snd.join('\\n');")
	public static native @Nullable String parseSoundsJsonFast(String json);

	public static boolean isAvailable() {
		ensureArmed();
		return audioAvailable;
	}

	public static @Nullable String url(String soundKey) {
		String path = objectPath(soundKey);
		return path == null ? packStreams.computeIfAbsent(soundKey, WebAudio::packUrl) : objectUrl(path);
	}

	// The audio context and its caches are shared. Never reuse a different library's winners.
	private static @Nullable ResourceProvider provider;

	public static void bind(ResourceProvider resources) {
		if (provider != resources) {
			forget();
			provider = resources;
		}
	}

	private static @Nullable Resource winner(String key) {
		int slash = key.indexOf('/');
		if (slash <= 0 || !key.startsWith("sounds/", slash + 1) || !key.endsWith(".ogg")) return null;
		Identifier id = Identifier.tryBuild(key.substring(0, slash), key.substring(slash + 1));
		ResourceProvider resources = provider != null ? provider : Minecraft.getInstance().getResourceManager();
		return id == null ? null : resources.getResource(id).orElse(null);
	}

	private static @Nullable String packUrl(String key) {
		Resource resource = winner(key);
		if (resource == null) return null;
		try (var stream = resource.open()) {
			return createPackUrl(Int8Array.copyFromJavaArray(stream.readAllBytes()));
		} catch (IOException e) {
			System.err.println("[26.3-web] Cannot read sound " + key + ": " + e);
			return null;
		}
	}

	@JSBody(params = "data", script = "return URL.createObjectURL(new Blob([data], {type:'audio/ogg'}));")
	private static native String createPackUrl(Int8Array data);

	@JSBody(params = "url", script = "URL.revokeObjectURL(url);")
	private static native void revokePackUrl(String url);

	private static @Nullable String objectPath(String soundKey) {
		Resource resource = winner(soundKey);
		if (resource == null || !"vanilla".equals(resource.sourcePackId())) return null;
		String sha1 = hashes().get(soundKey);
		if (sha1 == null) {
			return null;
		}
		return "objects/" + sha1.substring(0, 2) + "/" + sha1;
	}

	@JSBody(params = { "path" }, script = "return (typeof __minecraftObjectUrl === 'function') ? __minecraftObjectUrl(path) : path;")
	private static native String objectUrl(String path);

	@JSBody(params = {}, script =
		"if (globalThis.__minecraftEmbeddedWorker) { return false; }"
		+ "if (globalThis.__minecraftHasSounds === false) { return false; }"
		+ "var t = globalThis.__minecraftSoundsIndexText;"
		+ "if (typeof t === 'string') { return t.length > 2; }"
		+ "var f = globalThis.__minecraftFiles;"
		+ "if (f && typeof f === 'object' && Object.prototype.hasOwnProperty.call(f, 'sounds_index.json')) {"
		+ "  var s = String(f['sounds_index.json'] || ''); return s.length > 2;"
		+ "}"
		+ "return true;")
	private static native boolean mayHaveAudio();

	private static void ensureArmed() {
		if (armed) {
			return;
		}
		armed = true;
		installDebug(WebAudio::debugJson);
		if (!hasWebAudio()) {
			System.out.println("[26.3-web] no WebAudio in this browser; audio stays silent");
		} else if (!mayHaveAudio()) {
			System.out.println("[26.3-web] no sounds served; audio stays silent");
		} else {
			audioAvailable = true;
			armGesture(WebAudio::ensureContext);
			System.out.println("[26.3-web] AudioContext deferred until first user gesture");
		}
	}

	private static @Nullable AudioContext ensureContext() {
		if (ctx != null || !audioAvailable || contextTried) {
			return ctx;
		}
		contextTried = true;
		try {
			ctx = new AudioContext();
			System.out.println("[26.3-web] AudioContext created on gesture, state=" + ctx.getState());
		} catch (Throwable t) {
			System.out.println("[26.3-web] AudioContext creation failed: " + t);
			audioAvailable = false;
			flushDeferredLoadsAsNull();
			return null;
		}
		bindOpenAL(ctx);
		drainDeferredLoads(ctx);
		return ctx;
	}

	@JSBody(params = "ctx", script = "var al = globalThis.WebcraftOpenAL; if (al) al.setContext(ctx);")
	private static native void bindOpenAL(AudioContext ctx);

	public static @Nullable AudioContext context() {
		ensureArmed();
		return ctx;
	}

	public static void resumeIfSuspended() {
		AudioContext context = ctx;
		if (context != null) {
			resumeContextIfNeeded(context);
		}
	}

	public static void load(String soundKey, Consumer<@Nullable AudioBuffer> done) {
		ensureArmed();
		if (!audioAvailable) {
			done.accept(null);
			return;
		}
		AudioBuffer hit = decoded.get(soundKey);
		if (hit != null) {
			done.accept(hit);
			return;
		}
		List<Consumer<@Nullable AudioBuffer>> waiting = pending.get(soundKey);
		if (waiting != null) {
			waiting.add(done);
			return;
		}
		String path = objectPath(soundKey);
		if (path == null) {
			path = packUrl(soundKey);
			if (path == null) {
				done.accept(null);
				return;
			}
		}
		waiting = new ArrayList<>();
		waiting.add(done);
		pending.put(soundKey, waiting);
		AudioContext context = ctx;
		if (context == null) {
			deferredLoads.put(soundKey, path);
			return;
		}
		startFetchAndDecode(context, soundKey, path);
	}

	private static void startFetchAndDecode(AudioContext context, String soundKey, String path) {
		final int gen = loadGeneration;
		fetchAndDecode(context, path, buffer -> {
			if (path.startsWith("blob:")) {
				revokePackUrl(path);
			}
			if (gen != loadGeneration) {
				return;
			}
			if (buffer != null) {
				decoded.put(soundKey, buffer);
				decodeCount++;
			} else {
				failCount++;
				System.out.println("[26.3-web] sound failed to load: " + soundKey);
			}
			List<Consumer<@Nullable AudioBuffer>> callbacks = pending.remove(soundKey);
			if (callbacks != null) {
				for (Consumer<@Nullable AudioBuffer> callback : callbacks) {
					callback.accept(buffer);
				}
			}
		});
	}

	private static void drainDeferredLoads(AudioContext context) {
		if (deferredLoads.isEmpty()) {
			return;
		}
		List<Map.Entry<String, String>> queued = new ArrayList<>(deferredLoads.entrySet());
		deferredLoads.clear();
		for (Map.Entry<String, String> entry : queued) {
			startFetchAndDecode(context, entry.getKey(), entry.getValue());
		}
	}

	private static void flushDeferredLoadsAsNull() {
		if (deferredLoads.isEmpty()) {
			return;
		}
		List<String> keys = new ArrayList<>(deferredLoads.keySet());
		for (String path : deferredLoads.values()) {
			if (path.startsWith("blob:")) {
				revokePackUrl(path);
			}
		}
		deferredLoads.clear();
		for (String key : keys) {
			List<Consumer<@Nullable AudioBuffer>> callbacks = pending.remove(key);
			if (callbacks != null) {
				for (Consumer<@Nullable AudioBuffer> callback : callbacks) {
					callback.accept(null);
				}
			}
		}
	}

	public static Map<String, AudioBuffer> decodedBuffers() {
		return decoded.asMap();
	}

	public static void forget() {
		loadGeneration++;
		packStreams.values().forEach(WebAudio::revokePackUrl);
		packStreams.clear();
		decoded.clear();
		flushDeferredLoadsAsNull();
		if (!pending.isEmpty()) {
			List<List<Consumer<@Nullable AudioBuffer>>> waiting = new ArrayList<>(pending.values());
			pending.clear();
			for (List<Consumer<@Nullable AudioBuffer>> callbacks : waiting) {
				for (Consumer<@Nullable AudioBuffer> callback : callbacks) {
					callback.accept(null);
				}
			}
		}
	}

	public static void countPlay() {
		playCount++;
	}

	private static String debugJson() {
		AudioContext context = ctx;
		return "{\"state\":\"" + (context == null ? (audioAvailable ? "deferred" : "none") : context.getState())
			+ "\",\"indexed\":" + hashes().size()
			+ ",\"decodes\":" + decodeCount
			+ ",\"plays\":" + playCount
			+ ",\"failures\":" + failCount
			+ ",\"pending\":" + pending.size() + "}";
	}

	private interface SoundIndexJs extends JSObject {
		@JSProperty
		int getCount();

		@JSProperty
		String getJoinedPaths();

		@JSProperty
		String getJoinedHashes();
	}

	@JSFunctor
	private interface DecodedCallback extends JSObject {
		void accept(@Nullable AudioBuffer buffer);
	}

	@JSFunctor
	private interface StringSupplier extends JSObject {
		String get();
	}

	@JSFunctor
	private interface ContextSupplier extends JSObject {
		@Nullable AudioContext get();
	}

	@JSBody(params = { "text" }, script = "var o = JSON.parse(text);"
		+ "var k = Object.keys(o); k.sort();"
		+ "var h = new Array(k.length);"
		+ "for (var i = 0; i < k.length; i++) { h[i] = o[k[i]]; }"
		+ "return { count: k.length, joinedPaths: k.join('\\n'), joinedHashes: h.join('\\n') };")
	private static native SoundIndexJs parseIndex(String text);

	@JSBody(params = {}, script = "return typeof AudioContext !== 'undefined';")
	private static native boolean hasWebAudio();

	@JSBody(params = { "ctx", "url", "cb" }, script = "try {"
		+ "var done = false;"
		+ "var finish = function(b) { if (!done) { done = true; cb(b); } };"
		+ "var x = new XMLHttpRequest();"
		+ "x.open('GET', url, true); x.responseType = 'arraybuffer';"
		+ "x.onload = function() {"
		+ "  if (x.status !== 200) { finish(null); return; }"
		+ "  try { ctx.decodeAudioData(x.response, function(b) { finish(b); }, function() { finish(null); }); }"
		+ "  catch (e) { finish(null); }"
		+ "};"
		+ "x.onerror = function() { finish(null); };"
		+ "x.onabort = function() { finish(null); };"
		+ "x.send();"
		+ "} catch (e) { cb(null); }")
	private static native void fetchAndDecode(AudioContext ctx, String url, DecodedCallback cb);

	@JSBody(params = { "ctx" }, script = "try {"
		+ "if (ctx && ctx.state && ctx.state !== 'running' && typeof ctx.resume === 'function') {"
		+ "  var p = ctx.resume();"
		+ "  if (p && typeof p.catch === 'function') { p.catch(function() {}); }"
		+ "}"
		+ "} catch (e) {}")
	private static native void resumeContextIfNeeded(AudioContext ctx);

	@JSBody(params = { "ensure" }, script = "var ctx = null;"
		+ "var tried = false;"
		+ "var attached = false;"
		+ "var stateHooked = false;"
		+ "function attach() {"
		+ "  if (attached) { return; }"
		+ "  attached = true;"
		+ "  document.addEventListener('mousedown', f, true);"
		+ "  document.addEventListener('keydown', f, true);"
		+ "  document.addEventListener('touchstart', f, true);"
		+ "  document.addEventListener('pointerdown', f, true);"
		+ "}"
		+ "function detach() {"
		+ "  if (!attached) { return; }"
		+ "  attached = false;"
		+ "  document.removeEventListener('mousedown', f, true);"
		+ "  document.removeEventListener('keydown', f, true);"
		+ "  document.removeEventListener('touchstart', f, true);"
		+ "  document.removeEventListener('pointerdown', f, true);"
		+ "}"
		+ "function hookState(c) {"
		+ "  if (stateHooked || !c || typeof c.addEventListener !== 'function') { return; }"
		+ "  stateHooked = true;"
		+ "  c.addEventListener('statechange', function() {"
		+ "    if (c.state === 'running') { detach(); }"
		+ "    else if (c.state === 'suspended' || c.state === 'interrupted') { attach(); }"
		+ "  });"
		+ "}"
		+ "function f() {"
		+ "  if (!tried) { tried = true; ctx = ensure(); hookState(ctx); }"
		+ "  if (!ctx) { detach(); return; }"
		+ "  if (ctx.state === 'running') { detach(); return; }"
		+ "  try {"
		+ "    var p = ctx.resume();"
		+ "    if (p && typeof p.then === 'function') {"
		+ "      p.then(function() { if (ctx && ctx.state === 'running') { detach(); } }, function() {});"
		+ "    }"
		+ "  } catch (e) {}"
		+ "}"
		+ "attach();")
	private static native void armGesture(ContextSupplier ensure);

	@JSBody(params = { "fn" }, script = "window.__minecraftAudio = function() { return JSON.parse(fn()); };")
	private static native void installDebug(StringSupplier fn);
}
