// minecraft-web by chiikabu (https://github.com/chiikabu)

package org.lwjgl.openal;

public final class EXTThreadLocalContext {
	private EXTThreadLocalContext() {}

	public static long alcGetThreadContext() { return ALC10.alcGetCurrentContext(); }
	public static boolean alcSetThreadContext(long context) { return ALC10.alcMakeContextCurrent(context); }
}
