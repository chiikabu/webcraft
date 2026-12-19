// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web.shaderpack;

import com.mojang.renderpearl.api.textures.GpuTexture;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Backend-agnostic shader pack runtime contract shared by the WebGL2 backend
 * ({@link ShaderPackRuntime}) and the WebGPU backend ({@code WebGpuShaderPackRuntime}).
 */
interface ShaderPackBackend {
	/**
	 * Final ready-to-compile sources for one pass cached in RAM LRU and IndexedDB.
	 * WebGL2 populates {@code vertex}/{@code fragment} (GLSL ES 3.00); WebGPU may also populate
	 * {@code vertWgsl}/{@code fragWgsl}/{@code metaJson} so cache hits skip GLSL-to-WGSL translation.
	 */
	final class CachedPassSource {
		final String vertex;
		final String fragment;
		final boolean hasCustomAlphaTest;
		final boolean marksScene;
		final String vertWgsl;
		final String fragWgsl;
		final String metaJson;

		CachedPassSource(final String vertex, final String fragment, final boolean hasCustomAlphaTest, final boolean marksScene) {
			this(vertex, fragment, hasCustomAlphaTest, marksScene, null, null, null);
		}

		CachedPassSource(final String vertex, final String fragment, final boolean hasCustomAlphaTest, final boolean marksScene,
			final String vertWgsl, final String fragWgsl, final String metaJson) {
			this.vertex = vertex;
			this.fragment = fragment;
			this.hasCustomAlphaTest = hasCustomAlphaTest;
			this.marksScene = marksScene;
			this.vertWgsl = vertWgsl;
			this.fragWgsl = fragWgsl;
			this.metaJson = metaJson;
		}
	}

	// ---- configuration & translated shader cache ----

	void setCustomShadowResolution(boolean custom);

	void setCachedPassSources(Map<String, CachedPassSource> sources);

	Map<String, CachedPassSource> exportFinalPassSources();

	/** Re-uploads {@code iris_BlockIdTable} after {@link ShaderBlockIds} rebuilds (e.g. world tags arrived). */
	void refreshBlockIds();

	// ---- incremental build, link, repair & warmup lifecycle ----

	boolean buildBegin(PackPrograms programs, Map<String, byte[]> customTextureImages, Map<String, Integer> customTextureFlags);

	boolean buildBeginStreaming(PackPrograms programs, Map<String, byte[]> customTextureImages, Map<String, Integer> customTextureFlags);

	void submitBuiltEntry(PackPrograms.BuiltEntry entry);

	void submitRemainingPrelinkLayouts();

	boolean buildStep();

	int buildStepsDone();

	int buildStepsTotal();

	int linksStarted();

	int linksDone();

	boolean repairStep();

	boolean buildFinish();

	boolean warmupStep();

	int warmupDone();

	int warmupTotal();

	Set<String> collectActiveUniformNames();

	// ---- status & diagnostics ----

	boolean broken();

	List<String> log();

	long targetBytes();

	boolean hasWorldProgram();

	boolean hasShadowPass();

	boolean isShadowMode();

	int shadowResolution();

	float shadowDistance();

	boolean reuseShadowThisFrame();

	boolean isCurrentWorldProgramMultiDrawReady();

	String describe(String passName, ShaderUniforms uniforms);

	// ---- per-frame world, shadow & post-processing hooks ----

	void beginWorld(GpuTexture mainColor, GpuTexture mainDepth, int width, int height, ShaderUniforms uniforms);

	void endWorldPass();

	boolean beginShadow();

	void endShadow();

	boolean beginDepthPrepass();

	void endDepthPrepass();

	void endOpaqueTerrain();

	boolean beforeTranslucent();

	void render(GpuTexture mainColor, GpuTexture mainDepth, int width, int height, ShaderUniforms uniforms);

	default void onPipelineBound(final Object pipeline) {
	}

	/** Toggles Distant Horizons / WebLOD draw mode (bypasses depth prepass and preserves grain REPEAT sampler). */
	default void setLodDrawState(final boolean active, final boolean grainSampler) {
	}

	/** Toggles vertex-backed cloud draw routing to {@code gbuffers_clouds} ({@code STAGE_CLOUDS}). */
	default void setCloudDrawState(final boolean active) {
	}

	/** Returns the shader pack's {@code clouds} directive ({@code "off"}, {@code "fast"}, {@code "fancy"}, or {@code null}). */
	default String cloudsSetting() {
		return null;
	}

	/** True when the active shader pack disables vanilla clouds ({@code clouds=off} or {@code program.gbuffers_clouds.enabled=false}). */
	default boolean isCloudsDisabled() {
		return false;
	}

	/** True when this backend compiles primary terrain/water shaders for slot-1 instanced chunk sections. */
	default boolean isWebGpuInstancedTerrainActive() {
		return false;
	}

	void close();
}
