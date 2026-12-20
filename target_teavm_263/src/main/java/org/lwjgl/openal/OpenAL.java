// minecraft-web by chiikabu (https://github.com/chiikabu)

package org.lwjgl.openal;

import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSObject;

/** Primitive-only calls across the TeaVM boundary. NIO access is absolute, as in LWJGL. */
final class OpenAL {
	private OpenAL() {}

	@JSBody(params = {"k"}, script = "return globalThis.WebcraftOpenAL.get().gen(k);")
	static native int gen(String k);

	@JSBody(params = {"k", "id"}, script = "return globalThis.WebcraftOpenAL.get().is(k, id);")
	static native boolean is(String k, int id);

	@JSBody(params = {"k", "id"}, script = "globalThis.WebcraftOpenAL.get().remove(k, [id]);")
	static native void delete(String k, int id);

	@JSBody(params = {"k", "ids"}, script = "globalThis.WebcraftOpenAL.get().remove(k, ids);")
	static native void delete(String k, int[] ids);

	@JSBody(script = "return globalThis.WebcraftOpenAL.get().error();")
	static native int error();

	@JSBody(params = {"p"}, script = "return globalThis.WebcraftOpenAL.get().string(p);")
	static native String string(int p);

	@JSBody(script = "return globalThis.WebcraftOpenAL.get().deviceError();")
	static native int deviceError();

	@JSBody(script = "return globalThis.WebcraftOpenAL.get().current();")
	static native int current();

	@JSBody(params = {"context"}, script = "return globalThis.WebcraftOpenAL.get().device(context);")
	static native int device(int context);

	@JSBody(params = {"context"}, script = "return globalThis.WebcraftOpenAL.get().makeCurrent(context);")
	static native boolean makeCurrent(int context);

	@JSBody(params = {"name"}, script = "return globalThis.WebcraftOpenAL.get().extension(name);")
	static native boolean extension(String name);

	@JSBody(params = {"p"}, script = "return globalThis.WebcraftOpenAL.get().integer(p);")
	static native int integer(int p);

	@JSBody(params = {"p"}, script = "return globalThis.WebcraftOpenAL.get().deviceString(p);")
	static native String deviceString(int p);

	@JSBody(script = "globalThis.WebcraftOpenAL.get().invalid();")
	static native void invalid();

	@JSBody(params = {"id", "state"}, script = "globalThis.WebcraftOpenAL.get().state(id, state);")
	static native void state(int id, int state);

	@JSBody(params = {"k", "id", "p", "f", "v"}, script = "globalThis.WebcraftOpenAL.get().set(k, id, p, f, [v], false);")
	static native void set(String k, int id, int p, boolean f, double v);

	@JSBody(params = {"id", "p", "f", "x", "y", "z"}, script = "globalThis.WebcraftOpenAL.get().set('Source', id, p, f, [x, y, z], true);")
	static native void set3(int id, int p, boolean f, double x, double y, double z);

	@JSBody(params = {"k", "id", "p", "values"}, script = "globalThis.WebcraftOpenAL.get().set(k, id, p, false, values, true);")
	static native void set(String k, int id, int p, int[] values);

	@JSBody(params = {"k", "id", "p", "values"}, script = "globalThis.WebcraftOpenAL.get().set(k, id, p, true, values, true);")
	static native void set(String k, int id, int p, float[] values);

	@JSBody(params = {"k", "id", "p", "f"}, script = "return globalThis.WebcraftOpenAL.get().read(k, id, p, f, 1, false)[0] || 0;")
	static native double get(String k, int id, int p, boolean f);

	@JSBody(params = {"k", "id", "p", "f", "n", "vector"}, script = "return globalThis.WebcraftOpenAL.get().read(k, id, p, f, n, vector);")
	static native JSObject read(String k, int id, int p, boolean f, int n, boolean vector);

	@JSBody(params = {"a"}, script = "return a.length;")
	static native int length(JSObject a);

	@JSBody(params = {"a", "i"}, script = "return a[i];")
	static native double at(JSObject a, int i);

	static void gen(String kind, int[] ids) {
		if (ids == null) { invalid(); return; }
		for (int i = 0; i < ids.length; i++) ids[i] = gen(kind);
	}

	static void gen(String kind, IntBuffer ids) {
		if (ids == null || ids.isReadOnly()) { invalid(); return; }
		for (int i = ids.position(); i < ids.limit(); i++) ids.put(i, gen(kind));
	}

	static void delete(String kind, IntBuffer ids) {
		if (ids == null) { invalid(); return; }
		int[] values = new int[ids.remaining()];
		ids.duplicate().get(values);
		delete(kind, values);
	}

	static void set(String kind, int id, int p, IntBuffer src) {
		if (src == null) { invalid(); return; }
		int[] values = new int[Math.min(3, src.remaining())];
		src.duplicate().get(values);
		set(kind, id, p, values);
	}

	static void get(String kind, int id, int p, int[] dest, boolean vector) {
		JSObject result = read(kind, id, p, false, dest == null ? 0 : dest.length, vector);
		for (int i = 0; i < length(result); i++) dest[i] = (int)at(result, i);
	}

	static void get(String kind, int id, int p, IntBuffer dest, boolean vector) {
		JSObject result = read(kind, id, p, false, dest == null || dest.isReadOnly() ? 0 : dest.remaining(), vector);
		for (int i = 0; i < length(result); i++) dest.put(dest.position() + i, (int)at(result, i));
	}

	static void get3(int id, int p, IntBuffer x, IntBuffer y, IntBuffer z) {
		if (x == null || y == null || z == null || !x.hasRemaining() || !y.hasRemaining() || !z.hasRemaining()
			|| x.isReadOnly() || y.isReadOnly() || z.isReadOnly()) { invalid(); return; }
		JSObject v = read("Source", id, p, false, 3, true);
		if (length(v) != 3) { if (length(v) != 0) invalid(); return; }
		x.put(x.position(), (int)at(v, 0));
		y.put(y.position(), (int)at(v, 1));
		z.put(z.position(), (int)at(v, 2));
	}

	static void set(String kind, int id, int p, FloatBuffer src) {
		if (src == null) { invalid(); return; }
		float[] values = new float[Math.min(3, src.remaining())];
		src.duplicate().get(values);
		set(kind, id, p, values);
	}

	static void get(String kind, int id, int p, float[] dest, boolean vector) {
		JSObject result = read(kind, id, p, true, dest == null ? 0 : dest.length, vector);
		for (int i = 0; i < length(result); i++) dest[i] = (float)at(result, i);
	}

	static void get(String kind, int id, int p, FloatBuffer dest, boolean vector) {
		JSObject result = read(kind, id, p, true, dest == null || dest.isReadOnly() ? 0 : dest.remaining(), vector);
		for (int i = 0; i < length(result); i++) dest.put(dest.position() + i, (float)at(result, i));
	}

	static void get3(int id, int p, FloatBuffer x, FloatBuffer y, FloatBuffer z) {
		if (x == null || y == null || z == null || !x.hasRemaining() || !y.hasRemaining() || !z.hasRemaining()
			|| x.isReadOnly() || y.isReadOnly() || z.isReadOnly()) { invalid(); return; }
		JSObject v = read("Source", id, p, true, 3, true);
		if (length(v) != 3) { if (length(v) != 0) invalid(); return; }
		x.put(x.position(), (float)at(v, 0));
		y.put(y.position(), (float)at(v, 1));
		z.put(z.position(), (float)at(v, 2));
	}
}
