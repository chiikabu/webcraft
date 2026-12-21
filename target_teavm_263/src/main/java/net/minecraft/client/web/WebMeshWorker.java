// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import net.minecraft.client.renderer.chunk.Web263MeshOffload;
import net.minecraft.client.web.shaderpack.ShaderBlockIds;
import org.teavm.jso.JSBody;
import org.teavm.jso.typedarrays.Int8Array;

public final class WebMeshWorker implements Web263MeshOffload.Bridge {
	private static WebMeshWorker instance;
	private static int registryEpoch;
	private boolean sentTagOn;
	private float[] sentTagTable;
	private int cachedCaps;
	private boolean capsCached;
	private boolean canTagCached;
	private boolean canTagValue;
	private int knownCapacity = -1;
	private long publishDeadline;
	private boolean tookResult;
	private int cachedJsResyncEpoch = -1;
	private int lastResyncEpoch;

	private WebMeshWorker() {
	}

	/**
	 * Signals {@link Web263MeshOffload} to resize its per-state snapshot tables on the next chunk
	 * submission after dynamic mod {@code BlockState}s are appended to {@code Block.BLOCK_STATE_REGISTRY}.
	 */
	public static void bumpRegistryEpoch() {
		registryEpoch++;
	}

	public static void beginFrame() {
		WebMeshWorker w = instance;
		if (w != null) {
			// A worker can disappear between frames without a registry resync.
			w.capsCached = false;
			w.canTagCached = false;
			w.knownCapacity = -1;
			w.cachedJsResyncEpoch = -1;
		}
	}

	/** True when the off-thread mesh worker is installed, active, and has queue headroom. */
	public static boolean isActive() {
		WebMeshWorker w = instance;
		return w != null && (w.caps() & Web263MeshOffload.CAP_ACTIVE) != 0 && !Web263MeshOffload.saturated();
	}

	public static void install(final boolean disabled) {
		if (disabled) {
			System.out.println("[26.3-web] mesh worker: off (?nomeshworker)");
			return;
		}
		if (!present()) {
			System.out.println("[26.3-web] mesh worker: page script missing, sections mesh on the main thread");
			return;
		}
		WebMeshWorker worker = new WebMeshWorker();
		instance = worker;
		Web263MeshOffload.bridge = worker;
		System.out.println("[26.3-web] mesh worker: bridge installed");
	}

	@JSBody(script = "return !!(globalThis.__twitMesh && globalThis.__teavmMemory);")
	private static native boolean present();

	private void syncTags(final boolean on, final float[] table) {
		byte[] blob = ShaderBlockIds.workerBlob(on);
		jsSetTags(Int8Array.copyFromJavaArray(blob));
		this.sentTagOn = on;
		this.sentTagTable = table;
		this.capsCached = false;
	}

	@Override
	public int caps() {
		boolean active = ShaderBlockIds.active;
		if (active) {
			if (!this.canTagCached) {
				boolean ct = jsCanTag();
				this.canTagValue = ct;
				if (ct || (this.capsCached && this.cachedCaps != 0)) {
					this.canTagCached = true;
				}
			}
			if (!this.canTagValue) {
				this.cachedCaps = 0;
				this.capsCached = false;
				return 0;
			}
			float[] table = ShaderBlockIds.table;
			if (!this.sentTagOn || this.sentTagTable != table) {
				this.syncTags(true, table);
			}
		} else if (this.sentTagOn) {
			this.syncTags(false, null);
		}
		if (this.capsCached && this.cachedCaps != 0) {
			return this.cachedCaps;
		}
		int c = jsCaps();
		this.cachedCaps = c;
		this.capsCached = c != 0;
		return c;
	}

	@Override
	public int capacity() {
		int cap = this.knownCapacity;
		if (cap > 0) {
			return cap;
		}
		cap = jsCapacity();
		this.knownCapacity = cap;
		return cap;
	}

	@Override
	public void post(final long address, final int length) {
		jsPost((int)address, length);
		if (this.knownCapacity > 0) {
			this.knownCapacity--;
		}
	}

	@Override
	public void reference(final long address, final int length) {
		jsReference((int)address, length);
	}

	static void publishUntil(long deadline) {
		WebMeshWorker w = instance;
		if (w != null) {
			w.publishDeadline = deadline;
			w.tookResult = false;
		}
		Web263MeshOffload.frame();
	}

	@Override
	public int peek() {
		// Allow one result even on an over-budget frame so the worker can release a slot.
		if (tookResult && publishDeadline != 0L && System.nanoTime() >= publishDeadline) {
			return -1;
		}
		return jsPeek();
	}

	@Override
	public void take(final long address) {
		jsTake((int)address);
		tookResult = true;
		this.knownCapacity = -1;
		this.cachedJsResyncEpoch = -1;
	}

	@Override
	public void note(final int kind, final int a, final int b) {
		jsNote(kind, a, b);
	}

	@Override
	public void onDispose() {
		this.capsCached = false;
		this.canTagCached = false;
		this.knownCapacity = -1;
		this.cachedJsResyncEpoch = -1;
		jsDispose();
	}

	@Override
	public int resyncEpoch() {
		int epoch = this.cachedJsResyncEpoch;
		if (epoch < 0) {
			epoch = jsResyncEpoch();
			this.cachedJsResyncEpoch = epoch;
		}
		if (epoch != this.lastResyncEpoch) {
			this.lastResyncEpoch = epoch;
			this.capsCached = false;
			this.canTagCached = false;
			this.knownCapacity = -1;
		}
		return epoch + registryEpoch;
	}

	@JSBody(script = "if (globalThis.__twitMesh && globalThis.__twitMesh.dispose) { globalThis.__twitMesh.dispose(); }")
	private static native void jsDispose();

	@JSBody(script = "return (globalThis.__twitMesh && globalThis.__twitMesh.resyncEpoch) ? (globalThis.__twitMesh.resyncEpoch() | 0) : 0;")
	private static native int jsResyncEpoch();

	@JSBody(script = "return globalThis.__twitMesh.caps() | 0;")
	private static native int jsCaps();

	@JSBody(script = "return !!(globalThis.__twitMesh && globalThis.__twitMesh.canTag && globalThis.__twitMesh.setTags && globalThis.__twitMesh.canTag());")
	private static native boolean jsCanTag();

	@JSBody(params = {"bytes"}, script = "if (globalThis.__twitMesh && globalThis.__twitMesh.setTags) { globalThis.__twitMesh.setTags(bytes); }")
	private static native void jsSetTags(Int8Array bytes);

	@JSBody(script = "return globalThis.__twitMesh.capacity() | 0;")
	private static native int jsCapacity();

	@JSBody(params = {"address", "length"}, script =
		"globalThis.__twitMesh.post(globalThis.__teavmMemory.buffer, address >>> 0, length);")
	private static native void jsPost(int address, int length);

	@JSBody(params = {"address", "length"}, script =
		"globalThis.__twitMesh.reference(globalThis.__teavmMemory.buffer, address >>> 0, length);")
	private static native void jsReference(int address, int length);

	@JSBody(script = "return globalThis.__twitMesh.peek() | 0;")
	private static native int jsPeek();

	@JSBody(params = {"address"}, script =
		"globalThis.__twitMesh.take(globalThis.__teavmMemory.buffer, address >>> 0);")
	private static native void jsTake(int address);

	@JSBody(params = {"kind", "a", "b"}, script = "globalThis.__twitMesh.note(kind, a, b);")
	private static native void jsNote(int kind, int a, int b);
}
