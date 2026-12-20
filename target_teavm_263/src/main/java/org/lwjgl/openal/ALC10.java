// minecraft-web by chiikabu (https://github.com/chiikabu)

package org.lwjgl.openal;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;

public class ALC10 {
	protected ALC10() {}
	public static final int ALC_INVALID = -1;
	public static final int ALC_FALSE = 0;
	public static final int ALC_TRUE = 1;
	public static final int ALC_FREQUENCY = 0x1007;
	public static final int ALC_REFRESH = 0x1008;
	public static final int ALC_SYNC = 0x1009;
	public static final int ALC_NO_ERROR = 0;
	public static final int ALC_INVALID_DEVICE = 0xa001;
	public static final int ALC_INVALID_CONTEXT = 0xa002;
	public static final int ALC_INVALID_ENUM = 0xa003;
	public static final int ALC_INVALID_VALUE = 0xa004;
	public static final int ALC_OUT_OF_MEMORY = 0xa005;
	public static final int ALC_DEFAULT_DEVICE_SPECIFIER = 0x1004;
	public static final int ALC_DEVICE_SPECIFIER = 0x1005;
	public static final int ALC_EXTENSIONS = 0x1006;
	public static final int ALC_MAJOR_VERSION = 0x1000;
	public static final int ALC_MINOR_VERSION = 0x1001;
	public static final int ALC_ATTRIBUTES_SIZE = 0x1002;
	public static final int ALC_ALL_ATTRIBUTES = 0x1003;

	public static long alcGetCurrentContext() { return OpenAL.current(); }
	public static long alcGetContextsDevice(long context) { return OpenAL.device((int)context); }
	public static boolean alcMakeContextCurrent(long context) { return OpenAL.makeCurrent((int)context); }
	public static int alcGetError(long device) { return OpenAL.deviceError(); }
	public static String alcGetString(long device, int p) { return OpenAL.deviceString(p); }
	public static int alcGetInteger(long device, int p) { return OpenAL.integer(p); }
	public static void alcGetIntegerv(long device, int p, IntBuffer dest) { OpenAL.get("Device", 0, p, dest, true); }
	public static void alcGetIntegerv(long device, int p, int[] dest) { OpenAL.get("Device", 0, p, dest, true); }

	public static boolean alcIsExtensionPresent(long device, CharSequence name) {
		return name != null && OpenAL.extension(name.toString());
	}

	public static boolean alcIsExtensionPresent(long device, ByteBuffer name) {
		if (name == null) return false;
		StringBuilder text = new StringBuilder();
		for (int i = name.position(); i < name.limit() && name.get(i) != 0; i++) text.append((char)name.get(i));
		return OpenAL.extension(text.toString());
	}
}
