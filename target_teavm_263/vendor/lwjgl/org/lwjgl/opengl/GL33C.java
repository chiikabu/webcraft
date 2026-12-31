// minecraft-web by chiikabu (https://github.com/chiikabu)

package org.lwjgl.opengl;

import com.mojang.renderpearl.backend.opengl.GlApi;

public class GL33C {
	public static void glUseProgram(int program) {
		GlApi.glUseProgram(program);
	}

	public static void glDeleteShader(int shader) {
		GlApi.glDeleteShader(shader);
	}

	public static void glPolygonMode(int face, int mode) {
		GlApi.glPolygonMode(face, mode);
	}

	public static void glStencilFuncSeparate(int face, int func, int ref, int mask) {
		GlApi.glStencilFuncSeparate(face, func, ref, mask);
	}

	public static void glStencilOpSeparate(int face, int sfail, int dpfail, int dppass) {
		GlApi.glStencilOpSeparate(face, sfail, dpfail, dppass);
	}

	public static void glStencilMaskSeparate(int face, int mask) {
		GlApi.glStencilMaskSeparate(face, mask);
	}
}
