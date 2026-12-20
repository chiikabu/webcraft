// minecraft-web by chiikabu (https://github.com/chiikabu)

package com.mojang.blaze3d.audio;

import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;

final class WebAudioFast {
	@JSFunctor
	interface SourceControl extends JSObject {
		void apply(int param, float value);
	}

	@JSBody(script = "var b = globalThis.EaglerJvmBridge; if (b && b.dispatchAudioInit) b.dispatchAudioInit();")
	static native void initAudio();

	@JSBody(script = "var a = globalThis.WebcraftOpenAL; if (a) a.close();")
	static native void closeAudio();

	@JSBody(script = "var a = globalThis.WebcraftOpenAL; return !!(a && a.active);")
	static native boolean openALActive();

	@JSBody(params = {"gain", "panner", "control"}, script = "return globalThis.WebcraftOpenAL.get().register(gain, panner, control);")
	static native int register(JSObject gain, JSObject panner, SourceControl control);

	@JSBody(params = {"id", "event", "x", "y", "z"}, script = "globalThis.WebcraftOpenAL.active.channel(id, event, x, y, z);")
	static native void channel(int id, int event, double x, double y, double z);

	@JSBody(params = "id", script = "globalThis.WebcraftOpenAL.active.release(id);")
	static native void release(int id);

	private WebAudioFast() {
	}

	@JSBody(params = {"p", "x", "y", "z"}, script = "if (p.positionX) { if (p.positionX.value !== x) p.positionX.value = x; if (p.positionY.value !== y) p.positionY.value = y; if (p.positionZ.value !== z) p.positionZ.value = z; } else p.setPosition(x, y, z);")
	static native void pannerPosition(JSObject panner, float x, float y, float z);

	@JSBody(params = {"l", "x", "y", "z", "fx", "fy", "fz", "ux", "uy", "uz"}, script =
		"if (l.positionX) {"
		+ "var moved = false;"
		+ "if (l.positionX.value !== x) { l.positionX.value = x; moved = true; }"
		+ "if (l.positionY.value !== y) { l.positionY.value = y; moved = true; }"
		+ "if (l.positionZ.value !== z) { l.positionZ.value = z; moved = true; }"
		+ "if (l.forwardX.value !== fx) l.forwardX.value = fx;"
		+ "if (l.forwardY.value !== fy) l.forwardY.value = fy;"
		+ "if (l.forwardZ.value !== fz) l.forwardZ.value = fz;"
		+ "if (l.upX.value !== ux) l.upX.value = ux;"
		+ "if (l.upY.value !== uy) l.upY.value = uy;"
		+ "if (l.upZ.value !== uz) l.upZ.value = uz;"
		+ "if (moved) { var a = globalThis.WebcraftOpenAL; if (a && a.active) a.active.listenerMoved(); }"
		+ "} else { l.setPosition(x, y, z); l.setOrientation(fx, fy, fz, ux, uy, uz); }")
	static native void listenerTransform(JSObject listener, float x, float y, float z, float fx, float fy, float fz, float ux, float uy, float uz);
}
