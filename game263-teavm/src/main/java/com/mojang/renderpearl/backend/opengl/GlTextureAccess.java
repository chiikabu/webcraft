// minecraft-web by chiikabu (https://github.com/chiikabu)

package com.mojang.renderpearl.backend.opengl;

import com.mojang.renderpearl.api.textures.GpuTexture;

public final class GlTextureAccess {
	private GlTextureAccess() {
	}

	public static boolean isGlTexture(GpuTexture texture) {
		return texture instanceof GlTexture;
	}

	public static int glId(GpuTexture texture) {
		return texture instanceof GlTexture glTex ? glTex.glId() : 0;
	}
}
