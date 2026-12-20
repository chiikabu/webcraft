// minecraft-web by chiikabu (https://github.com/chiikabu)

package org.lwjgl.openal;

import java.nio.FloatBuffer;
import java.nio.IntBuffer;

public class AL10 {
	protected AL10() {}
	public static final int AL_INVALID = -1;
	public static final int AL_NONE = 0;
	public static final int AL_FALSE = 0;
	public static final int AL_TRUE = 1;
	public static final int AL_NO_ERROR = 0;
	public static final int AL_INVALID_NAME = 0xa001;
	public static final int AL_INVALID_ENUM = 0xa002;
	public static final int AL_INVALID_VALUE = 0xa003;
	public static final int AL_INVALID_OPERATION = 0xa004;
	public static final int AL_OUT_OF_MEMORY = 0xa005;
	public static final int AL_DOPPLER_FACTOR = 0xc000;
	public static final int AL_DISTANCE_MODEL = 0xd000;
	public static final int AL_VENDOR = 0xb001;
	public static final int AL_VERSION = 0xb002;
	public static final int AL_RENDERER = 0xb003;
	public static final int AL_EXTENSIONS = 0xb004;
	public static final int AL_INVERSE_DISTANCE = 0xd001;
	public static final int AL_INVERSE_DISTANCE_CLAMPED = 0xd002;
	public static final int AL_SOURCE_ABSOLUTE = 0x201;
	public static final int AL_SOURCE_RELATIVE = 0x202;
	public static final int AL_POSITION = 0x1004;
	public static final int AL_VELOCITY = 0x1006;
	public static final int AL_GAIN = 0x100a;
	public static final int AL_CONE_INNER_ANGLE = 0x1001;
	public static final int AL_CONE_OUTER_ANGLE = 0x1002;
	public static final int AL_PITCH = 0x1003;
	public static final int AL_DIRECTION = 0x1005;
	public static final int AL_LOOPING = 0x1007;
	public static final int AL_BUFFER = 0x1009;
	public static final int AL_SOURCE_STATE = 0x1010;
	public static final int AL_CONE_OUTER_GAIN = 0x1022;
	public static final int AL_SOURCE_TYPE = 0x1027;
	public static final int AL_INITIAL = 0x1011;
	public static final int AL_PLAYING = 0x1012;
	public static final int AL_PAUSED = 0x1013;
	public static final int AL_STOPPED = 0x1014;
	public static final int AL_ORIENTATION = 0x100f;
	public static final int AL_BUFFERS_QUEUED = 0x1015;
	public static final int AL_BUFFERS_PROCESSED = 0x1016;
	public static final int AL_MIN_GAIN = 0x100d;
	public static final int AL_MAX_GAIN = 0x100e;
	public static final int AL_REFERENCE_DISTANCE = 0x1020;
	public static final int AL_ROLLOFF_FACTOR = 0x1021;
	public static final int AL_MAX_DISTANCE = 0x1023;
	public static final int AL_FREQUENCY = 0x2001;
	public static final int AL_BITS = 0x2002;
	public static final int AL_CHANNELS = 0x2003;
	public static final int AL_SIZE = 0x2004;
	public static final int AL_FORMAT_MONO8 = 0x1100;
	public static final int AL_FORMAT_MONO16 = 0x1101;
	public static final int AL_FORMAT_STEREO8 = 0x1102;
	public static final int AL_FORMAT_STEREO16 = 0x1103;
	public static final int AL_UNUSED = 0x2010;
	public static final int AL_PENDING = 0x2011;
	public static final int AL_PROCESSED = 0x2012;

	public static int alGenSources() { return OpenAL.gen("Source"); }
	public static void alGenSources(int[] ids) { OpenAL.gen("Source", ids); }
	public static void alGenSources(IntBuffer ids) { OpenAL.gen("Source", ids); }
	public static boolean alIsSource(int id) { return OpenAL.is("Source", id); }
	public static void alDeleteSources(int id) { OpenAL.delete("Source", id); }
	public static void alDeleteSources(int[] ids) { OpenAL.delete("Source", ids); }
	public static void alDeleteSources(IntBuffer ids) { OpenAL.delete("Source", ids); }

	public static void alSourcei(int id, int p, int v) { OpenAL.set("Source", id, p, false, v); }
	public static int alGetSourcei(int id, int p) { return (int)OpenAL.get("Source", id, p, false); }
	public static void alSourceiv(int id, int p, int[] v) { OpenAL.set("Source", id, p, v); }
	public static void alGetSourcei(int id, int p, int[] v) { OpenAL.get("Source", id, p, v, false); }
	public static void alGetSourceiv(int id, int p, int[] v) { OpenAL.get("Source", id, p, v, true); }
	public static void alSourceiv(int id, int p, IntBuffer v) { OpenAL.set("Source", id, p, v); }
	public static void alGetSourcei(int id, int p, IntBuffer v) { OpenAL.get("Source", id, p, v, false); }
	public static void alGetSourceiv(int id, int p, IntBuffer v) { OpenAL.get("Source", id, p, v, true); }
	public static void alSource3i(int id, int p, int x, int y, int z) { OpenAL.set3(id, p, false, x, y, z); }
	public static void alGetSource3i(int id, int p, int[] x, int[] y, int[] z) {
		if (x == null || y == null || z == null || x.length == 0 || y.length == 0 || z.length == 0) {
			OpenAL.invalid();
			return;
		}
		alGetSource3i(id, p, IntBuffer.wrap(x), IntBuffer.wrap(y), IntBuffer.wrap(z));
	}
	public static void alGetSource3i(int id, int p, IntBuffer x, IntBuffer y, IntBuffer z) { OpenAL.get3(id, p, x, y, z); }

	public static void alSourcef(int id, int p, float v) { OpenAL.set("Source", id, p, true, v); }
	public static float alGetSourcef(int id, int p) { return (float)OpenAL.get("Source", id, p, true); }
	public static void alSourcefv(int id, int p, float[] v) { OpenAL.set("Source", id, p, v); }
	public static void alGetSourcef(int id, int p, float[] v) { OpenAL.get("Source", id, p, v, false); }
	public static void alGetSourcefv(int id, int p, float[] v) { OpenAL.get("Source", id, p, v, true); }
	public static void alSourcefv(int id, int p, FloatBuffer v) { OpenAL.set("Source", id, p, v); }
	public static void alGetSourcef(int id, int p, FloatBuffer v) { OpenAL.get("Source", id, p, v, false); }
	public static void alGetSourcefv(int id, int p, FloatBuffer v) { OpenAL.get("Source", id, p, v, true); }
	public static void alSource3f(int id, int p, float x, float y, float z) { OpenAL.set3(id, p, true, x, y, z); }
	public static void alGetSource3f(int id, int p, float[] x, float[] y, float[] z) {
		if (x == null || y == null || z == null || x.length == 0 || y.length == 0 || z.length == 0) {
			OpenAL.invalid();
			return;
		}
		alGetSource3f(id, p, FloatBuffer.wrap(x), FloatBuffer.wrap(y), FloatBuffer.wrap(z));
	}
	public static void alGetSource3f(int id, int p, FloatBuffer x, FloatBuffer y, FloatBuffer z) { OpenAL.get3(id, p, x, y, z); }

	public static int alGetError() { return OpenAL.error(); }
	public static String alGetString(int p) { return OpenAL.string(p); }
	public static boolean alIsExtensionPresent(CharSequence name) { return "AL_EXT_EFX".equalsIgnoreCase(name == null ? null : name.toString()); }
	public static void alSourcePlay(int id) { OpenAL.state(id, AL_PLAYING); }
	public static void alSourcePause(int id) { OpenAL.state(id, AL_PAUSED); }
	public static void alSourceStop(int id) { OpenAL.state(id, AL_STOPPED); }
}
