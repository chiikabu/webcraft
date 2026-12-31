// minecraft-web by chiikabu (https://github.com/chiikabu)

package shaderbake263;

import com.mojang.blaze3d.pipeline.GlslCompiler;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.util.ShaderCompileException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.renderer.ShaderDefines;

public final class RecordingGlslCompiler extends GlslCompiler {
	public record Call(String key, ShaderType type, byte[] spv) {
	}

	public final List<Call> calls = new ArrayList<>();

	public RecordingGlslCompiler() {
		super();
	}

	@Override
	public ByteBuffer compileToSpv(String name, String source, ShaderType type, ShaderDefines defines, ShaderSource shaderSource, DeviceInfo deviceInfo)
		throws ShaderCompileException {
		ByteBuffer spv = super.compileToSpv(name, source, type, defines, shaderSource, deviceInfo);
		byte[] bytes = new byte[spv.limit()];
		for (int i = 0; i < bytes.length; i++) bytes[i] = spv.get(i);
		String key = ShaderBake263.spvKey(name, type, defines);
		if (shaderSource instanceof AdditionalPipelines captured) key = captured.key(key, name, type, source);
		this.calls.add(new Call(key, type, bytes));
		return spv;
	}
}
