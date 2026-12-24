// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web.shaderpack;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.backend.opengl.GlApi;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.web.lod.WebLodEngine;
import net.minecraft.core.BlockPos;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3fc;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryUtil;

/**
 * The OptiFine/Iris uniform set, computed once a frame from the extracted render state, plus the
 * pack's own {@code uniform.*}/{@code variable.*} expressions from shaders.properties.
 *
 * <p>26.3 renders with reversed depth: its projection maps near to 1 and far to 0. On WebGL2
 * (no clip control) that projection is the OpenGL one with the z row negated, so
 * {@code gbufferProjection = diag(1, 1, -1, 1) * vanilla}; on WebGPU ({@code isZZeroToOne() == true}),
 * reversed-Z maps {@code near -> +1, far -> 0}, so {@code gbufferProjection = Z_REV01_TO_GL * vanilla}
 * ({@code z_gl = -2 * z_rev01 + w}) recovers exact OpenGL {@code [-1, +1]} depth ({@code near -> -1, far -> +1}).
 */
public final class ShaderUniforms {
	// Type kind constants for zero-alloc linear UBO packing (packSlotToLinear)
	public static final int KIND_FLOAT = 1;
	public static final int KIND_INT = 2;
	public static final int KIND_UINT = 3;
	public static final int KIND_BOOL = 4;
	public static final int KIND_VEC2 = 5;
	public static final int KIND_VEC3 = 6;
	public static final int KIND_VEC4 = 7;
	public static final int KIND_IVEC2 = 8;
	public static final int KIND_IVEC3 = 9;
	public static final int KIND_IVEC4 = 10;
	public static final int KIND_MAT2 = 11;
	public static final int KIND_MAT3 = 12;
	public static final int KIND_MAT4 = 13;

	// Iris MC_RENDER_STAGE_* indices (matches PackPrograms.standardMacros)
	public static final int STAGE_NONE = 0;
	public static final int STAGE_SKY = 1;
	public static final int STAGE_SUNSET = 2;
	public static final int STAGE_CUSTOM_SKY = 3;
	public static final int STAGE_SUN = 4;
	public static final int STAGE_MOON = 5;
	public static final int STAGE_STARS = 6;
	public static final int STAGE_VOID = 7;
	public static final int STAGE_TERRAIN_SOLID = 8;
	public static final int STAGE_TERRAIN_CUTOUT_MIPPED = 9;
	public static final int STAGE_TERRAIN_CUTOUT = 10;
	public static final int STAGE_ENTITIES = 11;
	public static final int STAGE_BLOCK_ENTITIES = 12;
	public static final int STAGE_DESTROY = 13;
	public static final int STAGE_OUTLINE = 14;
	public static final int STAGE_DEBUG = 15;
	public static final int STAGE_HAND_SOLID = 16;
	public static final int STAGE_TERRAIN_TRANSLUCENT = 17;
	public static final int STAGE_TRIPWIRE = 18;
	public static final int STAGE_PARTICLES = 19;
	public static final int STAGE_CLOUDS = 20;
	public static final int STAGE_RAIN_SNOW = 21;
	public static final int STAGE_WORLD_BORDER = 22;
	public static final int STAGE_HAND_TRANSLUCENT = 23;

	/**
	 * Mutable, reused uniform value slot. Version increments ONLY when one or more floats change,
	 * so per-pass uniform application skips unchanged values in a single integer comparison with
	 * zero allocations and zero array comparisons.
	 */
	static final class Slot extends PackExpression.Slot {
		int version;

		Slot(final int length) {
			super(length);
		}
	}

	/** One active uniform binding on a linked pass. */
	static final class UniformEntry {
		String name;
		final int location;
		final int type;
		Slot slot;
		int lastVersion = -1;

		UniformEntry(final String name, final int location, final int type) {
			this.name = name;
			this.location = location;
			this.type = type;
		}
	}

	/** One parsed custom {@code uniform.*} or {@code variable.*} entry from shaders.properties. */
	private static final class CustomEntry {
		final String name;
		final String glslType;
		final int targetLen;
		final int convKind; // 0 = float, 1 = int/uint, 2 = bool
		final PackExpression expr;
		final Slot slot;

		CustomEntry(final String name, final String glslType, final PackExpression expr, final Slot slot) {
			this.name = name;
			this.glslType = glslType;
			this.targetLen = typeLength(glslType);
			this.convKind = typeConvKind(glslType);
			this.expr = expr;
			this.slot = slot;
		}
	}

	private static int typeLength(final String glslType) {
		switch (glslType) {
			case "vec2":
			case "ivec2":
			case "bvec2":
			case "uvec2":
				return 2;
			case "vec3":
			case "ivec3":
			case "bvec3":
			case "uvec3":
				return 3;
			case "vec4":
			case "ivec4":
			case "bvec4":
			case "uvec4":
			case "mat2":
				return 4;
			case "mat3":
				return 9;
			case "mat4":
				return 16;
			default:
				return 1;
		}
	}

	private static int typeConvKind(final String glslType) {
		if (glslType.equals("int") || glslType.equals("uint") || glslType.startsWith("ivec") || glslType.startsWith("uvec")) {
			return 1;
		}
		if (glslType.equals("bool") || glslType.startsWith("bvec")) {
			return 2;
		}
		return 0;
	}

	private static final Matrix4f IDENTITY_MAT4 = new Matrix4f();
	/** Converts WebGPU reversed-Z [0, 1] (near = +1, far = 0) to OpenGL [-1, +1] (near = -1, far = +1): z_gl = -2 * z_rev01 + w. */
	private static final Matrix4f Z_REV01_TO_GL = new Matrix4f().m22(-2.0F).m32(1.0F);
	/** Standard glOrtho(0, 1, 0, 1, 0, 1): m00=2, m11=2, m22=-2, m30=-1, m31=-1, m32=-1, m33=1. */
	private static final Matrix4f ORTHO_MAT4 = new Matrix4f().setOrtho(0.0F, 1.0F, 0.0F, 1.0F, 0.0F, 1.0F);
	private static final Matrix4f ORTHO_MAT4_INV = new Matrix4f(ORTHO_MAT4).invert();
	private static final Matrix4f LIGHTMAP_TEX_MAT4 = new Matrix4f().scaling(1.0F / 256.0F).translate(8.0F, 8.0F, 8.0F);
	private static final Matrix3f IDENTITY_MAT3 = new Matrix3f();

	private final Map<String, Slot> slots = new HashMap<>(160);
	private final List<CustomEntry> customs = new ArrayList<>();
	private final PackExpression.Context context = new PackExpression.Context();
	private final float sunPathRotation;
	private final float shadowDistance;
	private final float shadowCullHalfWidth;
	private final float shadowHalfDepth;
	private final float shadowInterval;
	private final float eyeBrightnessHalflife;
	private final float centerDepthHalflife;
	private final float wetnessHalflife;
	private final float drynessHalflife;

	private final Matrix4f prevModelView = new Matrix4f();
	private final Matrix4f prevProjection = new Matrix4f();
	private double prevCamX;
	private double prevCamY;
	private double prevCamZ;
	private boolean first = true;
	private long lastNanos;
	private double timeCounter;
	private int frameCounter;
	private int frameId;
	private float eyeSkySmooth = -1.0F;
	private float eyeBlockSmooth;
	private float wetness;
	private float centerDepth = 1.0F;

	private final Matrix4f scratchBobbed = new Matrix4f();
	private final Matrix4f scratchProj = new Matrix4f();
	private final Matrix4f scratchProjInv = new Matrix4f();
	private final Matrix4f scratchBob = new Matrix4f();
	private final Matrix4f scratchModelView = new Matrix4f();
	private final Matrix4f scratchModelViewInv = new Matrix4f();
	private final Matrix4f scratchGbMvp = new Matrix4f();
	private final Matrix4f scratchCelestial = new Matrix4f();
	private final Matrix4f scratchShadowMV = new Matrix4f();
	private final Matrix4f scratchShadowMVInv = new Matrix4f();
	private final Matrix4f scratchShadowMvp = new Matrix4f();
	private final Matrix4f shadowProj = new Matrix4f();
	private final Matrix4f shadowProjInv = new Matrix4f();
	private final Matrix3f scratchMat3 = new Matrix3f();
	private final Vector4f scratchVec4A = new Vector4f();
	private final Vector4f scratchVec4B = new Vector4f();
	private final Vector4f scratchVec4C = new Vector4f();
	private final Vector4f scratchRow0 = new Vector4f();
	private final Vector4f scratchRow1 = new Vector4f();
	private final Vector4f scratchRow2 = new Vector4f();
	private final Vector4f scratchRow3 = new Vector4f();
	private final float[] scratchMat16 = new float[16];
	private final float[] scratchMat9 = new float[9];

	private final Slot renderStageSlot;
	private final Slot alphaTestRefSlot;
	private final Slot useDynTextureMatSlot;
	private final Slot entityColorSlot;
	private final Slot colorModulatorSlot;

	private final Slot s_gbufferModelView;
	private final Slot s_gbufferModelViewInverse;
	private final Slot s_gbufferProjection;
	private final Slot s_gbufferProjectionInverse;
	private final Slot s_iris_gbModelView;
	private final Slot s_iris_gbModelViewInverse;
	private final Slot s_iris_gbProjection;
	private final Slot s_iris_gbProjectionInverse;
	private final Slot s_iris_gbModelViewProjection;
	private final Slot s_iris_gbNormalMatrix;
	private final Slot s_iris_CameraBob;
	private final Slot s_iris_ModelViewMatrix;
	private final Slot s_gbufferPreviousModelView;
	private final Slot s_gbufferPreviousProjection;
	private final Slot s_shadowModelView;
	private final Slot s_shadowModelViewInverse;
	private final Slot s_shadowProjection;
	private final Slot s_shadowProjectionInverse;
	private final Slot s_iris_shModelViewProjection;
	private final Slot s_iris_shNormalMatrix;
	private final Slot s_cameraPosition;
	private final Slot s_previousCameraPosition;
	private final Slot s_cameraPositionInt;
	private final Slot s_cameraPositionFract;
	private final Slot s_previousCameraPositionInt;
	private final Slot s_previousCameraPositionFract;
	private final Slot s_eyeAltitude;
	private final Slot s_sunAngle;
	private final Slot s_shadowAngle;
	private final Slot s_sunPosition;
	private final Slot s_moonPosition;
	private final Slot s_shadowLightPosition;
	private final Slot s_upPosition;
	private final Slot s_worldTime;
	private final Slot s_worldDay;
	private final Slot s_moonPhase;
	private final Slot s_frameCounter;
	private final Slot s_frameTime;
	private final Slot s_frameTimeCounter;
	private final Slot s_viewWidth;
	private final Slot s_viewHeight;
	private final Slot s_aspectRatio;
	private final Slot s_near;
	private final Slot s_far;
	private final Slot s_rainStrength;
	private final Slot s_thunderStrength;
	private final Slot s_wetness;
	private final Slot s_isEyeInWater;
	private final Slot s_eyeBrightness;
	private final Slot s_eyeBrightnessSmooth;
	private final Slot s_fogColor;
	private final Slot s_skyColor;
	private final Slot s_fogStart;
	private final Slot s_fogEnd;
	private final Slot s_fogDensity;
	private final Slot s_fogMode;
	private final Slot s_fogShape;
	private final Slot s_is_on_ground;
	private final Slot s_is_sneaking;
	private final Slot s_is_sprinting;
	private final Slot s_is_burning;
	private final Slot s_is_invisible;
	private final Slot s_is_hurt;
	private final Slot s_is_alive;
	private final Slot s_is_in_water;
	private final Slot s_currentPlayerHealth;
	private final Slot s_maxPlayerHealth;
	private final Slot s_currentPlayerHunger;
	private final Slot s_currentPlayerAir;
	private final Slot s_eyePosition;
	private final Slot s_relativeEyePosition;
	private final Slot s_playerLookVector;
	private final Slot s_isElytraFlying;
	private final Slot s_nightVision;
	private final Slot s_blindness;
	private final Slot s_darknessFactor;
	private final Slot s_darknessLightFactor;
	private final Slot s_screenBrightness;
	private final Slot s_hideGUI;
	private final Slot s_heldItemId;
	private final Slot s_heldItemId2;
	private final Slot s_heldBlockLightValue;
	private final Slot s_heldBlockLightValue2;
	private final Slot s_playerMood;
	private final Slot s_endFlashIntensity;
	private final Slot s_endFlashPosition;
	private final Slot s_bedrockLevel;
	private final Slot s_heightLimit;
	private final Slot s_logicalHeightLimit;
	private final Slot s_hasSkylight;
	private final Slot s_hasCeiling;
	private final Slot s_cloudHeight;
	private final Slot s_biome;
	private final Slot s_biome_category;
	private final Slot s_biome_precipitation;
	private final Slot s_temperature;
	private final Slot s_rainfall;
	private final Slot s_atlasSize;
	private final Slot s_lightningBoltPosition;
	private final Slot s_entityId;
	private final Slot s_blockEntityId;
	private final Slot s_currentRenderedItemId;
	private final Slot s_dhNearPlane;
	private final Slot s_dhFarPlane;
	private final Slot s_dhRenderDistance;
	private final Slot s_centerDepthSmooth;
	private final Slot s_iris_FogColor;
	private final Slot s_iris_FogStart;
	private final Slot s_iris_FogEnd;
	private final Slot s_iris_FogDensity;
	private final Slot s_iris_FogScale;
	private final Slot s_iris_KeepSky;
	private final Slot s_iris_DirectScene;

	// Active-uniform demand flags (all true until configureActiveUniforms narrows them)
	private boolean needsCenterDepth = true;
	private boolean needsModelViewInv = true;
	private boolean needsNormalMatrix = true;
	private boolean needsGbMvp = true;
	private boolean needsCelestial = true;
	private boolean needsShadowUniforms = true;
	private boolean needsShadowMVInv = true;
	private boolean needsShadowNormalMat = true;
	private boolean needsBiome = true;
	private boolean needsEyeLight = true;
	private boolean needsAtlasSize = true;
	private boolean needsPlayerUniforms = true;
	private boolean needsHeldLight = true;

	// 20 Hz throttle for centerDepthSmooth raycast + block-pos cache for biome lookup
	private long lastCenterDepthNanos;
	private float lastCenterDepthTarget = 1.0F;
	private int cachedBiomeX = Integer.MIN_VALUE;
	private int cachedBiomeY = Integer.MIN_VALUE;
	private int cachedBiomeZ = Integer.MIN_VALUE;
	private float cachedBiomeId = -1.0F;
	private float cachedBiomeCategory = 0.0F;
	private float cachedTemperature = 0.8F;
	private float cachedPrecipitation;
	private float cachedRainfall = 0.4F;

	/** Set by the runtime before {@link #update}: this frame reads the shadow map drawn earlier. */
	public boolean reuseShadow;
	private final Matrix4f freshShadowMV = new Matrix4f();
	private final Matrix4f heldShadowMV = new Matrix4f();
	private double freshCamX;
	private double freshCamY;
	private double freshCamZ;
	private float freshSkyAngle;
	private double heldCamX;
	private double heldCamY;
	private double heldCamZ;
	private float heldSkyAngle;
	private boolean heldShadow;

	// Precomputed light-space shadow frustum SAT culling state (updated every frame before LevelRenderer.render)
	private static int nextShadowFrustumVersion;
	private boolean shadowFrustumReady;
	private int shadowFrustumVersion;
	private int lastQuantCamX = Integer.MIN_VALUE;
	private int lastQuantCamY = Integer.MIN_VALUE;
	private int lastQuantCamZ = Integer.MIN_VALUE;
	private float lastQuantSkyAngle = Float.NaN;
	private boolean lastQuantLowEnd;
	private double shCullCamX;
	private double shCullCamY;
	private double shCullCamZ;
	private float shR0x, shR0y, shR0z, shT0;
	private float shR1x, shR1y, shR1z, shT1;
	private float shR2x, shR2y, shR2z, shT2;
	private float shLimitX;
	private float shLimitY;
	private float shLzMin;
	private float shLzMax;
	private int shMinSecX, shMinSecY, shMinSecZ;
	private int shMaxSecX, shMaxSecY, shMaxSecZ;

	public ShaderUniforms(final PackPrograms programs) {
		ShaderPack.Directives d = programs.directives;
		this.sunPathRotation = d.constFloat("sunPathRotation", 0.0F);
		this.shadowDistance = Math.max(16.0F, d.constFloat("shadowDistance", 160.0F));
		float renderMul = d.constFloat("shadowDistanceRenderMul", -1.0F);
		this.shadowCullHalfWidth = (renderMul > 0.0F && renderMul < 1.0F)
			? Math.max(16.0F, this.shadowDistance * Math.max(0.5F, renderMul))
			: this.shadowDistance;
		this.shadowHalfDepth = Math.max(128.0F, this.shadowDistance * 1.25F);
		this.shadowInterval = Math.max(0.0F, d.constFloat("shadowIntervalSize", 2.0F));
		this.eyeBrightnessHalflife = d.constFloat("eyeBrightnessHalflife", 10.0F);
		this.centerDepthHalflife = d.constFloat("centerDepthHalflife", 1.0F);
		this.wetnessHalflife = d.constFloat("wetnessHalflife", 600.0F);
		this.drynessHalflife = d.constFloat("drynessHalflife", 200.0F);

		this.shadowProj.setOrthoSymmetric(this.shadowDistance * 2.0F, this.shadowDistance * 2.0F, 0.05F, this.shadowHalfDepth * 2.0F);
		this.shadowProjInv.set(this.shadowProj).invert();

		// Pre-register static and aliased slots so aliases share one Slot & version counter
		this.initAliasesAndStatics();
		this.renderStageSlot = this.slot("renderStage", 1);
		this.alphaTestRefSlot = this.slot("iris_AlphaTestRef", 1);
		this.slots.put("alphaTestRef", this.alphaTestRefSlot);
		this.useDynTextureMatSlot = this.slot("iris_UseDynTextureMat", 1);
		this.entityColorSlot = this.slot("entityColor", 4);
		this.colorModulatorSlot = this.slot("iris_ColorModulator", 4);
		this.slots.put("colorModulator", this.colorModulatorSlot);

		// Cache direct references to every built-in Slot
		this.s_gbufferModelView = this.slot("gbufferModelView", 16);
		this.s_gbufferModelViewInverse = this.slot("gbufferModelViewInverse", 16);
		this.s_gbufferProjection = this.slot("gbufferProjection", 16);
		this.s_gbufferProjectionInverse = this.slot("gbufferProjectionInverse", 16);
		this.s_iris_gbModelView = this.slot("iris_gbModelView", 16);
		this.s_iris_gbModelViewInverse = this.slot("iris_gbModelViewInverse", 16);
		this.s_iris_gbProjection = this.slot("iris_gbProjection", 16);
		this.s_iris_gbProjectionInverse = this.slot("iris_gbProjectionInverse", 16);
		this.s_iris_gbModelViewProjection = this.slot("iris_gbModelViewProjection", 16);
		this.s_iris_gbNormalMatrix = this.slot("iris_gbNormalMatrix", 9);
		this.s_iris_CameraBob = this.slot("iris_CameraBob", 16);
		this.s_iris_ModelViewMatrix = this.slot("iris_ModelViewMatrix", 16);
		this.s_gbufferPreviousModelView = this.slot("gbufferPreviousModelView", 16);
		this.s_gbufferPreviousProjection = this.slot("gbufferPreviousProjection", 16);
		this.s_shadowModelView = this.slot("shadowModelView", 16);
		this.s_shadowModelViewInverse = this.slot("shadowModelViewInverse", 16);
		this.s_shadowProjection = this.slot("shadowProjection", 16);
		this.s_shadowProjectionInverse = this.slot("shadowProjectionInverse", 16);
		this.s_iris_shModelViewProjection = this.slot("iris_shModelViewProjection", 16);
		this.s_iris_shNormalMatrix = this.slot("iris_shNormalMatrix", 9);
		this.s_cameraPosition = this.slot("cameraPosition", 3);
		this.s_previousCameraPosition = this.slot("previousCameraPosition", 3);
		this.s_cameraPositionInt = this.slot("cameraPositionInt", 3);
		this.s_cameraPositionFract = this.slot("cameraPositionFract", 3);
		this.s_previousCameraPositionInt = this.slot("previousCameraPositionInt", 3);
		this.s_previousCameraPositionFract = this.slot("previousCameraPositionFract", 3);
		this.s_eyeAltitude = this.slot("eyeAltitude", 1);
		this.s_sunAngle = this.slot("sunAngle", 1);
		this.s_shadowAngle = this.slot("shadowAngle", 1);
		this.s_sunPosition = this.slot("sunPosition", 3);
		this.s_moonPosition = this.slot("moonPosition", 3);
		this.s_shadowLightPosition = this.slot("shadowLightPosition", 3);
		this.s_upPosition = this.slot("upPosition", 3);
		this.s_worldTime = this.slot("worldTime", 1);
		this.s_worldDay = this.slot("worldDay", 1);
		this.s_moonPhase = this.slot("moonPhase", 1);
		this.s_frameCounter = this.slot("frameCounter", 1);
		this.s_frameTime = this.slot("frameTime", 1);
		this.s_frameTimeCounter = this.slot("frameTimeCounter", 1);
		this.s_viewWidth = this.slot("viewWidth", 1);
		this.s_viewHeight = this.slot("viewHeight", 1);
		this.s_aspectRatio = this.slot("aspectRatio", 1);
		this.s_near = this.slot("near", 1);
		this.s_far = this.slot("far", 1);
		this.s_rainStrength = this.slot("rainStrength", 1);
		this.s_thunderStrength = this.slot("thunderStrength", 1);
		this.s_wetness = this.slot("wetness", 1);
		this.s_isEyeInWater = this.slot("isEyeInWater", 1);
		this.s_eyeBrightness = this.slot("eyeBrightness", 2);
		this.s_eyeBrightnessSmooth = this.slot("eyeBrightnessSmooth", 2);
		this.s_fogColor = this.slot("fogColor", 3);
		this.s_skyColor = this.slot("skyColor", 3);
		this.s_fogStart = this.slot("fogStart", 1);
		this.s_fogEnd = this.slot("fogEnd", 1);
		this.s_fogDensity = this.slot("fogDensity", 1);
		this.s_fogMode = this.slot("fogMode", 1);
		this.s_fogShape = this.slot("fogShape", 1);
		this.s_is_on_ground = this.slot("is_on_ground", 1);
		this.s_is_sneaking = this.slot("is_sneaking", 1);
		this.s_is_sprinting = this.slot("is_sprinting", 1);
		this.s_is_burning = this.slot("is_burning", 1);
		this.s_is_invisible = this.slot("is_invisible", 1);
		this.s_is_hurt = this.slot("is_hurt", 1);
		this.s_is_alive = this.slot("is_alive", 1);
		this.s_is_in_water = this.slot("is_in_water", 1);
		this.s_currentPlayerHealth = this.slot("currentPlayerHealth", 1);
		this.s_maxPlayerHealth = this.slot("maxPlayerHealth", 1);
		this.s_currentPlayerHunger = this.slot("currentPlayerHunger", 1);
		this.s_currentPlayerAir = this.slot("currentPlayerAir", 1);
		this.s_eyePosition = this.slot("eyePosition", 3);
		this.s_relativeEyePosition = this.slot("relativeEyePosition", 3);
		this.s_playerLookVector = this.slot("playerLookVector", 3);
		this.s_isElytraFlying = this.slot("isElytraFlying", 1);
		this.s_nightVision = this.slot("nightVision", 1);
		this.s_blindness = this.slot("blindness", 1);
		this.s_darknessFactor = this.slot("darknessFactor", 1);
		this.s_darknessLightFactor = this.slot("darknessLightFactor", 1);
		this.s_screenBrightness = this.slot("screenBrightness", 1);
		this.s_hideGUI = this.slot("hideGUI", 1);
		this.s_heldItemId = this.slot("heldItemId", 1);
		this.s_heldItemId2 = this.slot("heldItemId2", 1);
		this.s_heldBlockLightValue = this.slot("heldBlockLightValue", 1);
		this.s_heldBlockLightValue2 = this.slot("heldBlockLightValue2", 1);
		this.s_playerMood = this.slot("playerMood", 1);
		this.s_endFlashIntensity = this.slot("endFlashIntensity", 1);
		this.s_endFlashPosition = this.slot("endFlashPosition", 3);
		this.s_bedrockLevel = this.slot("bedrockLevel", 1);
		this.s_heightLimit = this.slot("heightLimit", 1);
		this.s_logicalHeightLimit = this.slot("logicalHeightLimit", 1);
		this.s_hasSkylight = this.slot("hasSkylight", 1);
		this.s_hasCeiling = this.slot("hasCeiling", 1);
		this.s_cloudHeight = this.slot("cloudHeight", 1);
		this.s_biome = this.slot("biome", 1);
		this.s_biome_category = this.slot("biome_category", 1);
		this.s_biome_precipitation = this.slot("biome_precipitation", 1);
		this.s_temperature = this.slot("temperature", 1);
		this.s_rainfall = this.slot("rainfall", 1);
		this.s_atlasSize = this.slot("atlasSize", 2);
		this.s_lightningBoltPosition = this.slot("lightningBoltPosition", 4);
		this.s_entityId = this.slot("entityId", 1);
		this.s_blockEntityId = this.slot("blockEntityId", 1);
		this.s_currentRenderedItemId = this.slot("currentRenderedItemId", 1);
		this.s_dhNearPlane = this.slot("dhNearPlane", 1);
		this.s_dhFarPlane = this.slot("dhFarPlane", 1);
		this.s_dhRenderDistance = this.slot("dhRenderDistance", 1);
		this.s_centerDepthSmooth = this.slot("centerDepthSmooth", 1);
		this.s_iris_FogColor = this.slot("iris_FogColor", 4);
		this.s_iris_FogStart = this.slot("iris_FogStart", 1);
		this.s_iris_FogEnd = this.slot("iris_FogEnd", 1);
		this.s_iris_FogDensity = this.slot("iris_FogDensity", 1);
		this.s_iris_FogScale = this.slot("iris_FogScale", 1);
		this.s_iris_KeepSky = this.slot("iris_KeepSky", 1);
		this.s_iris_DirectScene = this.slot("iris_DirectScene", 1);

		// Parse custom uniform.* / variable.* and topologically sort by referencedVars()
		Map<String, CustomEntry> parsedMap = new LinkedHashMap<>();
		for (Map.Entry<String, String> e : programs.properties.asMap().entrySet()) {
			String k = e.getKey();
			boolean isUniform = k.startsWith("uniform.");
			if (!isUniform && !k.startsWith("variable.")) {
				continue;
			}
			String[] parts = k.split("\\.", 3);
			if (parts.length < 3) {
				continue;
			}
			String glslType = parts[1].trim().toLowerCase(Locale.ROOT);
			String name = parts[2].trim();
			try {
				PackExpression expr = PackExpression.parse(e.getValue());
				Slot s = this.slot(name, typeLength(glslType));
				parsedMap.put(name, new CustomEntry(name, glslType, expr, s));
			} catch (IllegalArgumentException ex) {
				programs.log.add("custom uniform " + name + " not understood: " + ex.getMessage());
			}
		}
		this.topologicalSortCustoms(parsedMap);

		// Pre-bind every custom expression's Var -> Slot and Smooth -> inline float[] (zero per-frame allocations)
		PackExpression.SlotResolver resolver = this.slots::get;
		for (int i = 0, n = this.customs.size(); i < n; i++) {
			this.customs.get(i).expr.bind(resolver);
		}
		for (int i = 0, n = programs.programs.size(); i < n; i++) {
			PackExpression en = programs.programs.get(i).enabledExpr;
			if (en != null && !en.isBound()) {
				en.bind(resolver);
			}
		}

		this.context.scope = name -> {
			Slot s = this.slots.get(name);
			return s == null ? null : s.value;
		};
	}

	/**
	 * Narrows per-frame uniform calculations to only the uniforms referenced by linked passes,
	 * custom expressions, or {@code program.*.enabled} expressions.
	 */
	public void configureActiveUniforms(final Set<String> activeNames, final boolean hasShadowPass) {
		this.needsCenterDepth = false;
		this.needsModelViewInv = false;
		this.needsNormalMatrix = false;
		this.needsGbMvp = false;
		this.needsCelestial = false;
		this.needsShadowUniforms = hasShadowPass;
		this.needsShadowMVInv = false;
		this.needsShadowNormalMat = false;
		this.needsBiome = false;
		this.needsEyeLight = false;
		this.needsAtlasSize = false;
		this.needsPlayerUniforms = false;
		this.needsHeldLight = false;
		if (activeNames != null) {
			for (String name : activeNames) {
				this.markUniformNeeded(name);
			}
		}
		for (int i = 0, n = this.customs.size(); i < n; i++) {
			for (String dep : this.customs.get(i).expr.referencedVars()) {
				this.markUniformNeeded(dep);
			}
		}
		if (this.needsCenterDepth) {
			this.needsModelViewInv = true;
		}
	}

	/** Records uniforms from a lazily-linked entity variant so any newly-needed computation activates. */
	void registerPassUniforms(final List<UniformEntry> passUniforms) {
		if (passUniforms == null) {
			return;
		}
		for (int i = 0, n = passUniforms.size(); i < n; i++) {
			this.markUniformNeeded(passUniforms.get(i).name);
		}
		if (this.needsCenterDepth) {
			this.needsModelViewInv = true;
		}
	}

	private void markUniformNeeded(final String name) {
		if (name == null) {
			return;
		}
		switch (name) {
			case "centerDepthSmooth":
				this.needsCenterDepth = true;
				this.needsModelViewInv = true;
				break;
			case "gbufferModelViewInverse":
			case "iris_gbModelViewInverse":
			case "modelViewMatrixInverse":
				this.needsModelViewInv = true;
				break;
			case "iris_gbNormalMatrix":
			case "normalMatrix":
				this.needsNormalMatrix = true;
				break;
			case "iris_gbModelViewProjection":
			case "modelViewProjectionMatrix":
				this.needsGbMvp = true;
				break;
			case "sunPosition":
			case "moonPosition":
			case "shadowLightPosition":
			case "upPosition":
				this.needsCelestial = true;
				break;
			case "shadowModelView":
			case "iris_shModelView":
			case "iris_shModelViewProjection":
				this.needsShadowUniforms = true;
				break;
			case "shadowModelViewInverse":
			case "iris_shModelViewInverse":
				this.needsShadowUniforms = true;
				this.needsShadowMVInv = true;
				break;
			case "iris_shNormalMatrix":
				this.needsShadowUniforms = true;
				this.needsShadowNormalMat = true;
				break;
			case "biome":
			case "biome_category":
			case "biome_precipitation":
			case "temperature":
			case "rainfall":
				this.needsBiome = true;
				break;
			case "eyeBrightness":
			case "eyeBrightnessSmooth":
				this.needsEyeLight = true;
				break;
			case "atlasSize":
				this.needsAtlasSize = true;
				break;
			case "is_on_ground":
			case "is_sneaking":
			case "is_sprinting":
			case "is_burning":
			case "is_invisible":
			case "is_hurt":
			case "is_alive":
			case "is_in_water":
			case "currentPlayerHealth":
			case "maxPlayerHealth":
			case "currentPlayerHunger":
			case "currentPlayerAir":
			case "eyePosition":
			case "relativeEyePosition":
			case "playerLookVector":
			case "isElytraFlying":
			case "nightVision":
			case "blindness":
			case "darknessFactor":
				this.needsPlayerUniforms = true;
				break;
			case "heldBlockLightValue":
			case "heldBlockLightValue2":
				this.needsHeldLight = true;
				break;
			default:
				break;
		}
	}

	private void initAliasesAndStatics() {
		// Matrix aliases: keep iris_gb*/modelViewMatrix/projectionMatrix distinct from gbuffer*
		// so shadow-pass remapping (shadowRemap=true) swaps gl_ModelViewMatrix/modelViewMatrix to
		// shadowModelView without overwriting explicit gbufferModelView/gbufferModelViewInverse!
		alias("gbufferProjection", 16, "dhProjection");
		alias("gbufferProjectionInverse", 16, "dhProjectionInverse");
		alias("iris_gbModelView", 16, "modelViewMatrix");
		alias("iris_gbModelViewInverse", 16, "modelViewMatrixInverse");
		alias("iris_gbProjection", 16, "projectionMatrix");
		alias("iris_gbProjectionInverse", 16, "projectionMatrixInverse");
		alias("iris_gbModelViewProjection", 16, "modelViewProjectionMatrix");
		alias("iris_gbNormalMatrix", 9, "normalMatrix");
		alias("gbufferPreviousProjection", 16, "dhPreviousProjection");

		alias("shadowModelView", 16, "iris_shModelView");
		alias("shadowModelViewInverse", 16, "iris_shModelViewInverse");
		alias("shadowProjection", 16, "iris_shProjection");
		alias("shadowProjectionInverse", 16, "iris_shProjectionInverse");

		// Static matrices (invariant across frames)
		putMat4("shadowProjection", this.shadowProj);
		putMat4("shadowProjectionInverse", this.shadowProjInv);
		putMat4("iris_ModelViewMatrix", IDENTITY_MAT4);
		putMat4("iris_CameraBob", IDENTITY_MAT4);
		aliasExisting("iris_ModelViewMatrixInverse", "iris_ModelViewMatrix");
		putMat4("iris_ProjectionMatrix", ORTHO_MAT4);
		putMat4("iris_ProjectionMatrixInverse", ORTHO_MAT4_INV);
		putMat4("iris_TextureMatrix0", IDENTITY_MAT4);
		aliasExisting("textureMatrix", "iris_TextureMatrix0");
		putMat4("iris_TextureMatrix1", LIGHTMAP_TEX_MAT4);
		aliasExisting("iris_TextureMatrix2", "iris_TextureMatrix1");
		putMat3("iris_NormalMatrix", IDENTITY_MAT3);
	}

	private void alias(final String primary, final int len, final String... others) {
		Slot s = this.slot(primary, len);
		for (String other : others) {
			this.slots.put(other, s);
		}
	}

	private void aliasExisting(final String aliasName, final String targetName) {
		Slot s = this.slots.get(targetName);
		if (s != null) {
			this.slots.put(aliasName, s);
		}
	}

	private void topologicalSortCustoms(final Map<String, CustomEntry> parsed) {
		Set<String> visited = new HashSet<>();
		Set<String> visiting = new HashSet<>();
		for (CustomEntry entry : parsed.values()) {
			this.visitCustom(entry, parsed, visited, visiting);
		}
	}

	private void visitCustom(final CustomEntry entry, final Map<String, CustomEntry> parsed,
		final Set<String> visited, final Set<String> visiting) {
		if (!visited.add(entry.name)) {
			return;
		}
		visiting.add(entry.name);
		for (String dep : entry.expr.referencedVars()) {
			CustomEntry depEntry = parsed.get(dep);
			if (depEntry != null && !visiting.contains(dep)) {
				this.visitCustom(depEntry, parsed, visited, visiting);
			}
		}
		visiting.remove(entry.name);
		this.customs.add(entry);
	}

	/**
	 * The perspective part of {@code P * B} (B rigid, applied in view space). For a perspective
	 * matrix the bottom row is (0, 0, -1, 0), so the product's bottom row is minus B's third row;
	 * rows 0 and 1 are B's first rows scaled by the x and y focal terms, and row 2 gives the depth
	 * terms. Without bobbing B is the identity and the result equals the input.
	 */
	static Matrix4f purePerspective(final Matrix4f m) {
		return purePerspectiveInto(m, new Matrix4f(), new Vector4f(), new Vector4f(), new Vector4f(), new Vector4f());
	}

	private static Matrix4f purePerspectiveInto(final Matrix4f m, final Matrix4f dst,
		final Vector4f r0, final Vector4f r1, final Vector4f r2, final Vector4f r3) {
		m.getRow(0, r0);
		m.getRow(1, r1);
		m.getRow(2, r2);
		m.getRow(3, r3);
		float bx = -r3.x;
		float by = -r3.y;
		float bz = -r3.z;
		float tz = -r3.w;
		float a = (float) Math.sqrt(r0.x * r0.x + r0.y * r0.y + r0.z * r0.z);
		float b = (float) Math.sqrt(r1.x * r1.x + r1.y * r1.y + r1.z * r1.z);
		if (a < 1.0E-6F || b < 1.0E-6F || Math.abs(bx * bx + by * by + bz * bz - 1.0F) > 0.01F) {
			return dst.set(m); // not a perspective times a rigid transform: leave it
		}
		float c = r2.x * bx + r2.y * by + r2.z * bz;
		float d = r2.w - c * tz;
		dst.zero();
		dst.m00(a);
		dst.m11(b);
		dst.m22(c);
		dst.m23(-1.0F);
		dst.m32(d);
		return dst;
	}

	private Slot slot(final String name, final int len) {
		Slot s = this.slots.get(name);
		if (s == null) {
			s = new Slot(len);
			this.slots.put(name, s);
		} else if (s.value.length != len) {
			s.value = new float[len];
			s.version++;
		}
		return s;
	}

	private static void write1(final Slot s, final float x) {
		if (s.version == 0 || s.value[0] != x) {
			s.value[0] = x;
			s.version++;
		}
	}

	private static void write2(final Slot s, final float x, final float y) {
		float[] v = s.value;
		if (s.version == 0 || v[0] != x || v[1] != y) {
			v[0] = x;
			v[1] = y;
			s.version++;
		}
	}

	private static void write3(final Slot s, final float x, final float y, final float z) {
		float[] v = s.value;
		if (s.version == 0 || v[0] != x || v[1] != y || v[2] != z) {
			v[0] = x;
			v[1] = y;
			v[2] = z;
			s.version++;
		}
	}

	private static void write4(final Slot s, final float x, final float y, final float z, final float w) {
		float[] v = s.value;
		if (s.version == 0 || v[0] != x || v[1] != y || v[2] != z || v[3] != w) {
			v[0] = x;
			v[1] = y;
			v[2] = z;
			v[3] = w;
			s.version++;
		}
	}

	private void writeMat4(final Slot s, final Matrix4f m) {
		m.get(this.scratchMat16);
		float[] v = s.value;
		boolean diff = s.version == 0;
		for (int i = 0; i < 16; i++) {
			if (v[i] != this.scratchMat16[i]) {
				v[i] = this.scratchMat16[i];
				diff = true;
			}
		}
		if (diff) {
			s.version++;
		}
	}

	private void writeMat3(final Slot s, final Matrix3f m) {
		m.get(this.scratchMat9);
		float[] v = s.value;
		boolean diff = s.version == 0;
		for (int i = 0; i < 9; i++) {
			if (v[i] != this.scratchMat9[i]) {
				v[i] = this.scratchMat9[i];
				diff = true;
			}
		}
		if (diff) {
			s.version++;
		}
	}

	private void put1(final String name, final float x) {
		write1(this.slot(name, 1), x);
	}

	private void put4(final String name, final float x, final float y, final float z, final float w) {
		write4(this.slot(name, 4), x, y, z, w);
	}

	private void putMat4(final String name, final Matrix4f m) {
		this.writeMat4(this.slot(name, 16), m);
	}

	private void putMat3(final String name, final Matrix3f m) {
		this.writeMat3(this.slot(name, 9), m);
	}

	/** Monotonic frame id incremented per {@link #update}, used to skip redundant uniform loops. */
	public int frameId() {
		return this.frameId;
	}

	/** The shadow map has just been drawn with this frame's matrices: later frames may keep it. */
	public void commitShadow() {
		this.heldShadowMV.set(this.freshShadowMV);
		this.heldCamX = this.freshCamX;
		this.heldCamY = this.freshCamY;
		this.heldCamZ = this.freshCamZ;
		this.heldSkyAngle = this.freshSkyAngle;
		this.heldShadow = true;
	}

	void recordFreshShadow(final Matrix4f mv, final double camX, final double camY, final double camZ, final float skyAngle) {
		this.freshShadowMV.set(mv);
		this.freshCamX = camX;
		this.freshCamY = camY;
		this.freshCamZ = camZ;
		this.freshSkyAngle = skyAngle;
	}

	/** Normalizes vanilla's {@code SkyRenderState} sun angle to OptiFine/Iris {@code skyAngle} in {@code [0, 1)}. */
	static float computeSkyAngle(final SkyRenderState sky) {
		boolean hasSun = sky != null && sky.skybox == DimensionType.Skybox.OVERWORLD;
		float celestial = hasSun ? (float) (sky.sunAngle / (2.0 * Math.PI)) : 0.0F;
		celestial -= (float) Math.floor(celestial);
		float sunAngle = celestial < 0.75F ? celestial + 0.25F : celestial - 0.75F;
		float shadowAngle = sunAngle <= 0.5F ? sunAngle : sunAngle - 0.5F;
		float skyAngle = shadowAngle - 0.25F;
		return skyAngle < 0.0F ? skyAngle + 1.0F : skyAngle;
	}

	/**
	 * Adaptive shadow redraw interval for low-end / Chromebook GPUs. Reusing the shadow map is
	 * mathematically locked to world space via {@code heldShadowMV.translate(cam - heldCam)}, so
	 * shadows never swim or pop while rotating/walking, while forcing immediate 1-frame redraws
	 * on block/mesh edits, fast travel (>= 6 blocks), or noticeable sun rotation (>= 0.54 deg).
	 */
	int computeAdaptiveShadowInterval(final double camX, final double camY, final double camZ,
		final float skyAngle, final boolean geometryDirty) {
		if (!this.heldShadow || geometryDirty) {
			return 1;
		}
		double dx = camX - this.heldCamX;
		double dy = camY - this.heldCamY;
		double dz = camZ - this.heldCamZ;
		double distSq = dx * dx + dy * dy + dz * dz;
		float dAng = Math.abs(skyAngle - this.heldSkyAngle);
		if (dAng > 0.5F) {
			dAng = 1.0F - dAng;
		}
		if (distSq >= 36.0 || dAng >= 0.0015F) {
			return 1;
		}
		if (distSq >= 4.0) {
			return 2;
		}
		if (distSq >= 0.04) {
			return 3;
		}
		return 4;
	}

	/** Halflife in seconds (Iris/OptiFine units are already seconds). */
	private static float halflifeStep(final float current, final float target, final float halflifeSeconds, final float dt) {
		if (halflifeSeconds <= 0.0F) {
			return target;
		}
		float hl = Math.max(halflifeSeconds, 0.001F);
		float k = (float) (1.0 - Math.pow(0.5, dt / hl));
		return current + (target - current) * k;
	}

	/** The vanilla hand pass uses packed UV2, while the pack takes light levels in 0..15. */
	int handLightCoords(final int lightCoords) {
		if (!this.needsHeldLight) {
			return lightCoords;
		}
		int held = (int) Math.max(this.s_heldBlockLightValue.value[0], this.s_heldBlockLightValue2.value[0]);
		int block = Math.min(15, held) << 4;
		return block > (lightCoords & 0xFF) ? (lightCoords & ~0xFF) | block : lightCoords;
	}

	private static float heldBlockLight(final ItemStack stack) {
		if (stack == null || stack.isEmpty()) {
			return 0.0F;
		}
		Item item = stack.getItem();
		if (item == Items.LAVA_BUCKET) {
			return 15.0F;
		}
		if (item == Items.GLOW_BERRIES) {
			return 14.0F;
		}
		if (item == Items.BLAZE_ROD) {
			return 10.0F;
		}
		if (item == Items.GLOW_INK_SAC || item == Items.SPECTRAL_ARROW) {
			return 8.0F;
		}
		if (item instanceof BlockItem blockItem) {
			return (float) blockItem.getBlock().defaultBlockState().getLightEmission();
		}
		return 0.0F;
	}

	private int cachedZZeroToOne; // 0 = unknown, 1 = false, 2 = true
	private AbstractTexture cachedBlockAtlas;

	private boolean isZZeroToOne() {
		int c = this.cachedZZeroToOne;
		if (c != 0) {
			return c == 2;
		}
		GpuDevice device = RenderSystem.tryGetDevice();
		if (device == null) {
			return false;
		}
		boolean z01 = device.getDeviceInfo().isZZeroToOne();
		this.cachedZZeroToOne = z01 ? 2 : 1;
		return z01;
	}

	/** Computes every value for this frame. {@code projection} is vanilla's (bobbing included). */
	public void update(final Minecraft mc, final GameRenderState state, final Matrix4f projection, final int width, final int height) {
		this.frameId++;
		long now = System.nanoTime();
		float dt = this.lastNanos == 0 ? 0.016F : (float) Math.min((now - this.lastNanos) / 1.0E9, 1.0);
		this.lastNanos = now;
		this.timeCounter = (this.timeCounter + dt) % 3600.0;
		this.frameCounter = (this.frameCounter + 1) % 720720;
		this.context.frameTime = dt;

		CameraRenderState camera = state.levelRenderState.cameraRenderState;
		SkyRenderState sky = state.levelRenderState.skyRenderState;
		ClientLevel level = mc.level;
		LocalPlayer player = mc.player;
		float partial = state.levelRenderState.worldPartialTicks;

		// Split view bobbing out of projection into modelView (zero allocations).
		// WebGPU reversed-Z uses [0, 1] (near = +1, far = 0); left-multiplying by Z_REV01_TO_GL
		// maps z_gl = -2 * z_rev01 + w so packs see exact OpenGL [-1, +1] (near = -1, far = +1).
		if (this.isZZeroToOne()) {
			this.scratchBobbed.set(Z_REV01_TO_GL).mul(projection);
		} else {
			this.scratchBobbed.scaling(1.0F, 1.0F, -1.0F).mul(projection);
		}
		purePerspectiveInto(this.scratchBobbed, this.scratchProj, this.scratchRow0, this.scratchRow1, this.scratchRow2, this.scratchRow3);
		this.scratchProjInv.set(this.scratchProj).invert();
		this.scratchBob.set(this.scratchProjInv).mul(this.scratchBobbed);
		this.writeMat4(this.s_iris_CameraBob, this.scratchBob);
		this.scratchModelView.set(this.scratchBob).mul(camera.viewRotationMatrix);

		if (this.first) {
			this.prevModelView.set(this.scratchModelView);
			this.prevProjection.set(this.scratchProj);
		}
		// Updates gbuffer* (player camera) and iris_gb*/core-profile aliases (remapped to shadow* during shadow passes)
		this.writeMat4(this.s_gbufferModelView, this.scratchModelView);
		this.writeMat4(this.s_iris_gbModelView, this.scratchModelView);
		if (this.needsModelViewInv) {
			this.scratchModelViewInv.set(this.scratchModelView).invert();
			this.writeMat4(this.s_gbufferModelViewInverse, this.scratchModelViewInv);
			this.writeMat4(this.s_iris_gbModelViewInverse, this.scratchModelViewInv);
		}
		this.writeMat4(this.s_gbufferProjection, this.scratchProj);
		this.writeMat4(this.s_iris_gbProjection, this.scratchProj);
		this.writeMat4(this.s_gbufferProjectionInverse, this.scratchProjInv);
		this.writeMat4(this.s_iris_gbProjectionInverse, this.scratchProjInv);
		if (this.needsGbMvp) {
			this.scratchGbMvp.set(this.scratchProj).mul(this.scratchModelView);
			this.writeMat4(this.s_iris_gbModelViewProjection, this.scratchGbMvp);
		}

		// Upper 3x3 inverse-transpose of modelView for normalMatrix / iris_gbNormalMatrix
		if (this.needsNormalMatrix) {
			this.scratchMat3.set(this.scratchModelView);
			if (Math.abs(this.scratchMat3.determinant()) > 1.0E-8F) {
				this.scratchMat3.invert().transpose();
			}
			this.writeMat3(this.s_iris_gbNormalMatrix, this.scratchMat3);
		}

		// Write previous matrices (including dhPreviousProjection alias) BEFORE overwriting prev*
		this.writeMat4(this.s_gbufferPreviousModelView, this.prevModelView);
		this.writeMat4(this.s_gbufferPreviousProjection, this.prevProjection);
		this.prevModelView.set(this.scratchModelView);
		this.prevProjection.set(this.scratchProj);

		// Per-draw defaults at frame start
		this.setAlphaTestRef(0.1F);
		this.setUseDynTextureMat(false);
		this.setRenderStage(STAGE_NONE);
		this.setDynamicEntityColor(0.0F, 0.0F, 0.0F, 0.0F);
		this.setColorModulator(1.0F, 1.0F, 1.0F, 1.0F);

		// Double-precision camera position & split int/fract for TAA stability far from spawn
		double camX = camera.pos.x;
		double camY = camera.pos.y;
		double camZ = camera.pos.z;
		if (this.first) {
			this.prevCamX = camX;
			this.prevCamY = camY;
			this.prevCamZ = camZ;
		}
		double camIntX = Math.floor(camX);
		double camIntY = Math.floor(camY);
		double camIntZ = Math.floor(camZ);
		double prevIntX = Math.floor(this.prevCamX);
		double prevIntY = Math.floor(this.prevCamY);
		double prevIntZ = Math.floor(this.prevCamZ);
		write3(this.s_cameraPosition, (float) camX, (float) camY, (float) camZ);
		write3(this.s_previousCameraPosition, (float) this.prevCamX, (float) this.prevCamY, (float) this.prevCamZ);
		write3(this.s_cameraPositionInt, (float) camIntX, (float) camIntY, (float) camIntZ);
		write3(this.s_cameraPositionFract, (float) (camX - camIntX), (float) (camY - camIntY), (float) (camZ - camIntZ));
		write3(this.s_previousCameraPositionInt, (float) prevIntX, (float) prevIntY, (float) prevIntZ);
		write3(this.s_previousCameraPositionFract, (float) (this.prevCamX - prevIntX), (float) (this.prevCamY - prevIntY), (float) (this.prevCamZ - prevIntZ));
		this.prevCamX = camX;
		this.prevCamY = camY;
		this.prevCamZ = camZ;
		write1(this.s_eyeAltitude, (float) camY);

		// Celestial: vanilla's sun angle is 0 at noon; OptiFine's sunAngle is 0.25 at noon
		boolean hasSun = sky.skybox == DimensionType.Skybox.OVERWORLD;
		float celestial = hasSun ? (float) (sky.sunAngle / (2.0 * Math.PI)) : 0.0F;
		celestial -= (float) Math.floor(celestial);
		float sunAngle = celestial < 0.75F ? celestial + 0.25F : celestial - 0.75F;
		float shadowAngle = sunAngle <= 0.5F ? sunAngle : sunAngle - 0.5F;
		write1(this.s_sunAngle, sunAngle);
		write1(this.s_shadowAngle, shadowAngle);
		if (this.needsCelestial) {
			this.scratchCelestial.set(this.scratchModelView)
				.rotateY((float) Math.toRadians(-90.0))
				.rotateZ((float) Math.toRadians(this.sunPathRotation))
				.rotateX((float) (celestial * 2.0 * Math.PI));
			this.scratchVec4A.set(0.0F, 100.0F, 0.0F, 0.0F);
			this.scratchCelestial.transform(this.scratchVec4A);
			this.scratchVec4B.set(0.0F, -100.0F, 0.0F, 0.0F);
			this.scratchCelestial.transform(this.scratchVec4B);
			this.scratchVec4C.set(0.0F, 100.0F, 0.0F, 0.0F);
			this.scratchModelView.transform(this.scratchVec4C);
			write3(this.s_sunPosition, this.scratchVec4A.x, this.scratchVec4A.y, this.scratchVec4A.z);
			write3(this.s_moonPosition, this.scratchVec4B.x, this.scratchVec4B.y, this.scratchVec4B.z);
			Vector4f light = sunAngle <= 0.5F ? this.scratchVec4A : this.scratchVec4B;
			write3(this.s_shadowLightPosition, light.x, light.y, light.z);
			write3(this.s_upPosition, this.scratchVec4C.x, this.scratchVec4C.y, this.scratchVec4C.z);
		}

		// Shadow matrices (skipped when neither shadow pass nor shadow uniforms are referenced)
		if (this.needsShadowUniforms) {
			float skyAngle = shadowAngle - 0.25F;
			if (skyAngle < 0.0F) {
				skyAngle += 1.0F;
			}
			boolean reusing = this.reuseShadow && this.heldShadow;
			if (reusing) {
				this.scratchShadowMV.set(this.heldShadowMV).translate(
					(float) (camX - this.heldCamX),
					(float) (camY - this.heldCamY),
					(float) (camZ - this.heldCamZ));
			} else {
				this.computeShadowModelViewInto(this.scratchShadowMV, skyAngle, camX, camY, camZ);
				this.freshShadowMV.set(this.scratchShadowMV);
				this.freshCamX = camX;
				this.freshCamY = camY;
				this.freshCamZ = camZ;
				this.freshSkyAngle = skyAngle;
			}
			this.writeMat4(this.s_shadowModelView, this.scratchShadowMV);
			if (this.needsShadowMVInv) {
				this.scratchShadowMVInv.set(this.scratchShadowMV).invert();
				this.writeMat4(this.s_shadowModelViewInverse, this.scratchShadowMVInv);
			}
			this.scratchShadowMvp.set(this.shadowProj).mul(this.scratchShadowMV);
			this.writeMat4(this.s_iris_shModelViewProjection, this.scratchShadowMvp);
			if (!reusing && this.needsShadowNormalMat) {
				this.scratchMat3.set(this.scratchShadowMV);
				if (Math.abs(this.scratchMat3.determinant()) > 1.0E-8F) {
					this.scratchMat3.invert().transpose();
				}
				this.writeMat3(this.s_iris_shNormalMatrix, this.scratchMat3);
			}
			if (!reusing || !this.shadowFrustumReady) {
				this.updateShadowFrustum(reusing ? this.heldShadowMV : this.freshShadowMV,
					camX, camY, camZ, skyAngle, ShaderPacks.isLowEndGpu());
			}
		}

		long time = level == null ? 6000L : level.getDefaultClockTime();
		write1(this.s_worldTime, (float) Math.floorMod(time, 24000L));
		write1(this.s_worldDay, (float) Math.floorDiv(time, 24000L));
		write1(this.s_moonPhase, (float) (sky.moonPhase == null ? 0 : sky.moonPhase.index()));
		write1(this.s_frameCounter, (float) this.frameCounter);
		write1(this.s_frameTime, dt);
		write1(this.s_frameTimeCounter, (float) this.timeCounter);
		write1(this.s_viewWidth, (float) width);
		write1(this.s_viewHeight, (float) height);
		write1(this.s_aspectRatio, (float) width / Math.max(1, height));
		float near = 0.05F;
		float vanillaFar = mc.options.getEffectiveRenderDistance() * 16.0F;
		float far = computeEffectiveFar(vanillaFar, WebLodEngine.isEnabled(), WebLodEngine.getLodDistanceChunks());
		write1(this.s_near, near);
		write1(this.s_far, far);

		float rain = level == null ? 0.0F : level.getRainLevel(partial);
		float thunder = level == null ? 0.0F : level.getThunderLevel(partial);
		this.wetness = halflifeStep(this.wetness, rain, rain > this.wetness ? this.wetnessHalflife : this.drynessHalflife, dt);
		write1(this.s_rainStrength, rain);
		write1(this.s_thunderStrength, thunder);
		write1(this.s_wetness, this.wetness);

		FogType fogType = camera.fogType;
		write1(this.s_isEyeInWater, fogType == FogType.WATER ? 1.0F : fogType == FogType.LAVA ? 2.0F : fogType == FogType.POWDER_SNOW ? 3.0F : 0.0F);
		if (this.needsEyeLight) {
			float skyLight = 15.0F;
			float blockLight = 0.0F;
			if (level != null) {
				BlockPos pos = camera.blockPos;
				skyLight = level.getBrightness(LightLayer.SKY, pos);
				blockLight = level.getBrightness(LightLayer.BLOCK, pos);
			}
			if (this.eyeSkySmooth < 0.0F) {
				this.eyeSkySmooth = skyLight * 16.0F;
				this.eyeBlockSmooth = blockLight * 16.0F;
			}
			this.eyeSkySmooth = halflifeStep(this.eyeSkySmooth, skyLight * 16.0F, this.eyeBrightnessHalflife, dt);
			this.eyeBlockSmooth = halflifeStep(this.eyeBlockSmooth, blockLight * 16.0F, this.eyeBrightnessHalflife, dt);
			write2(this.s_eyeBrightness, blockLight * 16.0F, skyLight * 16.0F);
			write2(this.s_eyeBrightnessSmooth, Math.round(this.eyeBlockSmooth), Math.round(this.eyeSkySmooth));
		}

		Vector4f fog = camera.fogData.color;
		write3(this.s_fogColor, fog.x, fog.y, fog.z);
		Vector3fc skyColor = sky.skyColor;
		if (skyColor != null && hasSun) {
			write3(this.s_skyColor, skyColor.x(), skyColor.y(), skyColor.z());
		} else {
			write3(this.s_skyColor, fog.x, fog.y, fog.z);
		}
		write1(this.s_fogStart, camera.fogData.renderDistanceStart);
		write1(this.s_fogEnd, camera.fogData.renderDistanceEnd);
		write1(this.s_fogDensity, 0.0F);
		write1(this.s_fogMode, 9729.0F);
		write1(this.s_fogShape, 1.0F);

		if (this.needsPlayerUniforms) {
			float nightVision = 0.0F;
			float blindness = 0.0F;
			float darkness = 0.0F;
			if (player != null) {
				MobEffectInstance nv = player.getEffect(MobEffects.NIGHT_VISION);
				if (nv != null) {
					nightVision = nv.endsWithin(200) ? 0.7F + 0.3F * (float) Math.sin(nv.getDuration() * Math.PI * 0.2F) : 1.0F;
				}
				MobEffectInstance bl = player.getEffect(MobEffects.BLINDNESS);
				if (bl != null) {
					blindness = bl.getBlendFactor(player, partial);
				}
				MobEffectInstance dk = player.getEffect(MobEffects.DARKNESS);
				if (dk != null) {
					darkness = dk.getBlendFactor(player, partial);
				}
				write1(this.s_is_on_ground, player.onGround() ? 1.0F : 0.0F);
				write1(this.s_is_sneaking, player.isShiftKeyDown() ? 1.0F : 0.0F);
				write1(this.s_is_sprinting, player.isSprinting() ? 1.0F : 0.0F);
				write1(this.s_is_burning, player.isOnFire() ? 1.0F : 0.0F);
				write1(this.s_is_invisible, player.isInvisible() ? 1.0F : 0.0F);
				write1(this.s_is_hurt, player.hurtTime > 0 ? 1.0F : 0.0F);
				write1(this.s_is_alive, player.isAlive() ? 1.0F : 0.0F);
				write1(this.s_is_in_water, player.isInWater() ? 1.0F : 0.0F);
				write1(this.s_currentPlayerHealth, player.getHealth() / Math.max(1.0F, player.getMaxHealth()));
				write1(this.s_maxPlayerHealth, player.getMaxHealth());
				write1(this.s_currentPlayerHunger, player.getFoodData().getFoodLevel() / 20.0F);
				write1(this.s_currentPlayerAir, player.getAirSupply() / (float) Math.max(1, player.getMaxAirSupply()));
				double ex = player.xo + (player.getX() - player.xo) * partial;
				double ey = player.yo + (player.getY() - player.yo) * partial + player.getEyeHeight();
				double ez = player.zo + (player.getZ() - player.zo) * partial;
				float pitchRad = player.getViewXRot(partial) * ((float) Math.PI / 180.0F);
				float yawRad = -player.getViewYRot(partial) * ((float) Math.PI / 180.0F);
				float cosPitch = (float) Math.cos(pitchRad);
				float lx = (float) Math.sin(yawRad) * cosPitch;
				float ly = -(float) Math.sin(pitchRad);
				float lz = (float) Math.cos(yawRad) * cosPitch;
				write3(this.s_eyePosition, (float) ex, (float) ey, (float) ez);
				write3(this.s_relativeEyePosition, (float) (camX - ex), (float) (camY - ey), (float) (camZ - ez));
				write3(this.s_playerLookVector, lx, ly, lz);
				write1(this.s_isElytraFlying, player.isFallFlying() ? 1.0F : 0.0F);
			}
			write1(this.s_nightVision, nightVision);
			write1(this.s_blindness, blindness);
			write1(this.s_darknessFactor, darkness);
		}
		if (this.needsHeldLight) {
			write1(this.s_heldBlockLightValue, player == null ? 0.0F : heldBlockLight(player.getMainHandItem()));
			write1(this.s_heldBlockLightValue2, player == null ? 0.0F : heldBlockLight(player.getOffhandItem()));
		}
		write1(this.s_darknessLightFactor, 0.0F);
		write1(this.s_screenBrightness, mc.options.gamma().get().floatValue());
		write1(this.s_hideGUI, state.guiRenderState.isHudHidden ? 1.0F : 0.0F);
		write1(this.s_heldItemId, -1.0F);
		write1(this.s_heldItemId2, -1.0F);
		write1(this.s_playerMood, 0.0F);
		write1(this.s_endFlashIntensity, sky.skybox == DimensionType.Skybox.END ? sky.endFlashIntensity : 0.0F);
		write3(this.s_endFlashPosition, 0.0F, 100.0F, 0.0F);
		if (level != null) {
			write1(this.s_bedrockLevel, (float) level.getMinY());
			write1(this.s_heightLimit, (float) level.getHeight());
			write1(this.s_logicalHeightLimit, (float) level.getHeight());
			write1(this.s_hasSkylight, level.dimensionType().hasSkyLight() ? 1.0F : 0.0F);
			write1(this.s_hasCeiling, level.dimensionType().hasCeiling() ? 1.0F : 0.0F);
		}
		write1(this.s_cloudHeight, state.levelRenderState.cloudHeight);

		// Biome at camera, cached per block position and skipped if no active pass/expression reads biome uniforms
		if (this.needsBiome) {
			if (level != null && camera.blockPos != null) {
				int bx = camera.blockPos.getX();
				int by = camera.blockPos.getY();
				int bz = camera.blockPos.getZ();
				if (this.first || bx != this.cachedBiomeX || by != this.cachedBiomeY || bz != this.cachedBiomeZ) {
					this.cachedBiomeX = bx;
					this.cachedBiomeY = by;
					this.cachedBiomeZ = bz;
					try {
						net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> holder = level.getBiome(camera.blockPos);
						net.minecraft.world.level.biome.Biome biome = holder.value();
						this.cachedBiomeId = level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.BIOME).getId(biome);
						int cat = classifyBiomeCategory(holder);
						this.cachedBiomeCategory = (float) cat;
						this.cachedTemperature = biome.getBaseTemperature();
						this.cachedPrecipitation = biome.getPrecipitationAt(camera.blockPos, level.getSeaLevel()).ordinal();
						this.cachedRainfall = estimateBiomeRainfall(cat, biome.hasPrecipitation());
					} catch (RuntimeException e) {
						this.cachedBiomeId = -1.0F;
						this.cachedBiomeCategory = 0.0F;
					}
				}
			}
			write1(this.s_biome, this.cachedBiomeId);
			write1(this.s_biome_category, this.cachedBiomeCategory);
			write1(this.s_biome_precipitation, this.cachedPrecipitation);
			write1(this.s_temperature, this.cachedTemperature);
			write1(this.s_rainfall, this.cachedRainfall);
		}

		// Real block atlas dimensions (skipped when unreferenced; fallback 1024x1024)
		if (this.needsAtlasSize) {
			float atlasW = 1024.0F;
			float atlasH = 1024.0F;
			try {
				AbstractTexture atlasTex = this.cachedBlockAtlas;
				if (atlasTex == null) {
					atlasTex = mc.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
					this.cachedBlockAtlas = atlasTex;
				}
				if (atlasTex != null) {
					GpuTextureView view = atlasTex.getTextureView();
					int aw = view.getWidth(0);
					int ah = view.getHeight(0);
					if (aw > 0 && ah > 0) {
						atlasW = (float) aw;
						atlasH = (float) ah;
					}
				}
			} catch (RuntimeException ignored) {
				this.cachedBlockAtlas = null;
			}
			write2(this.s_atlasSize, atlasW, atlasH);
		}

		write4(this.s_lightningBoltPosition, 0.0F, 0.0F, 0.0F, 0.0F);
		write1(this.s_entityId, 0.0F);
		write1(this.s_blockEntityId, 0.0F);
		write1(this.s_currentRenderedItemId, 0.0F);

		// Distant Horizons uniforms (dhProjection/Inverse/Previous are aliased above)
		write1(this.s_dhNearPlane, near);
		write1(this.s_dhFarPlane, computeDhFarPlane(far, camera.depthFar, near));
		write1(this.s_dhRenderDistance, far);

		// centerDepthSmooth: skip 128-block level.clip raycast when unused; otherwise throttle to 20 Hz (50 ms)
		if (this.needsCenterDepth) {
			if (this.first || now - this.lastCenterDepthNanos >= 50_000_000L) {
				this.lastCenterDepthNanos = now;
				float depthFar = camera.depthFar > near ? camera.depthFar
					: Math.max(vanillaFar * 4.0F, mc.options.cloudRange().get() * 16.0F);
				float target = 1.0F;
				HitResult hit = mc.hitResult;
				if ((hit == null || hit.getType() == HitResult.Type.MISS) && level != null && camera.pos != null) {
					this.scratchVec4A.set(0.0F, 0.0F, -1.0F, 0.0F);
					this.scratchModelViewInv.transform(this.scratchVec4A);
					float rx = this.scratchVec4A.x;
					float ry = this.scratchVec4A.y;
					float rz = this.scratchVec4A.z;
					float rlenSq = rx * rx + ry * ry + rz * rz;
					if (rlenSq > 1.0E-8F) {
						float invLen = (float) (1.0 / Math.sqrt(rlenSq));
						// Keep level.clip strictly bounded by vanillaFar (never raymarch 4096 blocks into unloaded LODs)
						double rayDist = Math.min(depthFar, Math.max(vanillaFar, 128.0F));
						Vec3 end = camera.pos.add(rx * invLen * rayDist, ry * invLen * rayDist, rz * invLen * rayDist);
						ClipContext clip = player != null
							? new ClipContext(camera.pos, end, ClipContext.Block.VISUAL, ClipContext.Fluid.ANY, player)
							: new ClipContext(camera.pos, end, ClipContext.Block.VISUAL, ClipContext.Fluid.ANY, CollisionContext.empty());
						hit = level.clip(clip);
					}
				}
				if (hit != null && hit.getType() != HitResult.Type.MISS) {
					double dx = hit.getLocation().x - camX;
					double dy = hit.getLocation().y - camY;
					double dz = hit.getLocation().z - camZ;
					float dist = Math.min((float) Math.sqrt(dx * dx + dy * dy + dz * dz), depthFar);
					this.scratchVec4A.set(0.0F, 0.0F, -Math.max(dist, near), 1.0F);
					this.scratchProj.transform(this.scratchVec4A);
					target = Math.max(0.0F, Math.min(1.0F, this.scratchVec4A.z / this.scratchVec4A.w * 0.5F + 0.5F));
				}
				this.lastCenterDepthTarget = target;
			}
			this.centerDepth = this.first ? this.lastCenterDepthTarget
				: halflifeStep(this.centerDepth, this.lastCenterDepthTarget, this.centerDepthHalflife, dt);
			write1(this.s_centerDepthSmooth, this.centerDepth);
		}

		write4(this.s_iris_FogColor, fog.x, fog.y, fog.z, fog.w);
		write1(this.s_iris_FogStart, camera.fogData.renderDistanceStart);
		write1(this.s_iris_FogEnd, camera.fogData.renderDistanceEnd);
		write1(this.s_iris_FogDensity, 0.0F);
		write1(this.s_iris_FogScale, 1.0F / Math.max(0.001F, camera.fogData.renderDistanceEnd - camera.fogData.renderDistanceStart));

		// Evaluate custom uniform.* / variable.* in topological dependency order with scalar splatting
		for (int i = 0, n = this.customs.size(); i < n; i++) {
			CustomEntry c = this.customs.get(i);
			float[] raw = c.expr.eval(this.context);
			int rawLen = raw == null || raw.length == 0 ? 0 : raw.length;
			int len = c.targetLen;
			float[] dst = c.slot.value;
			if (dst.length != len) {
				dst = new float[len];
				c.slot.value = dst;
			}
			boolean diff = c.slot.version == 0;
			for (int k = 0; k < len; k++) {
				float val;
				if (rawLen == 0) {
					val = 0.0F;
				} else if (rawLen == 1) {
					val = raw[0]; // splat scalar into vec2/3/4
				} else {
					val = k < rawLen ? raw[k] : raw[rawLen - 1];
				}
				if (c.convKind == 1) {
					val = (float) (int) val;
				} else if (c.convKind == 2) {
					val = val != 0.0F ? 1.0F : 0.0F;
				}
				if (dst[k] != val) {
					dst[k] = val;
					diff = true;
				}
			}
			if (diff) {
				c.slot.version++;
			}
		}
		this.first = false;
	}

	/** Computes effective shader {@code far} horizon, extending to WebLOD distance when Distant Horizons is active. */
	static float computeEffectiveFar(final float vanillaFar, final boolean lodEnabled, final int lodDistChunks) {
		return lodEnabled && lodDistChunks > 0 ? Math.max(vanillaFar, lodDistChunks * 16.0F) : vanillaFar;
	}

	/** Computes {@code dhFarPlane} aligned with both effective LOD horizon and extended camera {@code depthFar}. */
	static float computeDhFarPlane(final float effectiveFar, final float cameraDepthFar, final float near) {
		return cameraDepthFar > near ? Math.max(effectiveFar, cameraDepthFar) : effectiveFar;
	}

	/** Evaluates a dynamic {@code program.<name>.enabled} expression against current uniforms. */
	public boolean evalEnabled(final PackExpression expr) {
		if (expr == null) {
			return true;
		}
		if (!expr.isBound()) {
			expr.bind(this.slots::get);
		}
		float[] v = expr.eval(this.context);
		return v != null && v.length > 0 && v[0] != 0.0F;
	}

	public void setRenderStage(final int stage) {
		float f = (float) stage;
		if (this.renderStageSlot.version == 0 || this.renderStageSlot.value[0] != f) {
			this.renderStageSlot.value[0] = f;
			this.renderStageSlot.version++;
		}
	}

	public void setAlphaTestRef(final float ref) {
		if (this.alphaTestRefSlot.version == 0 || this.alphaTestRefSlot.value[0] != ref) {
			this.alphaTestRefSlot.value[0] = ref;
			this.alphaTestRefSlot.version++;
		}
	}

	public void setUseDynTextureMat(final boolean use) {
		float f = use ? 1.0F : 0.0F;
		if (this.useDynTextureMatSlot.version == 0 || this.useDynTextureMatSlot.value[0] != f) {
			this.useDynTextureMatSlot.value[0] = f;
			this.useDynTextureMatSlot.version++;
		}
	}

	public void setDynamicEntityColor(final float r, final float g, final float b, final float a) {
		float[] v = this.entityColorSlot.value;
		if (this.entityColorSlot.version == 0 || v[0] != r || v[1] != g || v[2] != b || v[3] != a) {
			v[0] = r;
			v[1] = g;
			v[2] = b;
			v[3] = a;
			this.entityColorSlot.version++;
		}
	}

	public void setColorModulator(final float r, final float g, final float b, final float a) {
		float[] v = this.colorModulatorSlot.value;
		if (this.colorModulatorSlot.version == 0 || v[0] != r || v[1] != g || v[2] != b || v[3] != a) {
			v[0] = r;
			v[1] = g;
			v[2] = b;
			v[3] = a;
			this.colorModulatorSlot.version++;
		}
	}

	/**
	 * Iris's {@code BIOME_*} macros: one per registered biome, upper-cased path, valued with the
	 * registry id that the {@code biome} uniform reports ({@code BIOME_PLAINS}, {@code BIOME_CHERRY_GROVE}).
	 * Packs use them in shaders.properties ({@code in(biome, BIOME_DESERT)}) and in #if.
	 */
	public static Map<String, String> biomeMacros(final ClientLevel level) {
		Map<String, String> macros = new HashMap<>();
		if (level == null) {
			return macros;
		}
		try {
			net.minecraft.core.Registry<net.minecraft.world.level.biome.Biome> registry =
				level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.BIOME);
			for (net.minecraft.resources.Identifier id : registry.keySet()) {
				net.minecraft.world.level.biome.Biome biome = registry.getValue(id);
				if (biome != null) {
					String name = id.getPath().toUpperCase(Locale.ROOT).replace('/', '_');
					macros.put("BIOME_" + name, Integer.toString(registry.getId(biome)));
				}
			}
		} catch (RuntimeException e) {
			// a missing registry just leaves the macros undefined, as before
		}
		return macros;
	}

	/**
	 * Uploads values for the current program's active uniforms. Unchanged values are skipped via
	 * a single integer version comparison with zero allocations or HashMap lookups after first use.
	 */
	public void apply(final List<UniformEntry> uniforms) {
		for (int i = 0, n = uniforms.size(); i < n; i++) {
			UniformEntry u = uniforms.get(i);
			Slot s = u.slot;
			if (s == null) {
				s = this.slots.get(u.name);
				if (s == null) {
					continue;
				}
				u.slot = s;
			}
			if (u.lastVersion == s.version) {
				continue;
			}
			u.lastVersion = s.version;
			uploadUniform(u.location, u.type, s.value);
		}
	}

	/** Uploads only dynamic per-draw uniforms when the pass's full uniform set is already up-to-date this frame. */
	public void applyPerDraw(final List<UniformEntry> perDrawUniforms) {
		if (!perDrawUniforms.isEmpty()) {
			this.apply(perDrawUniforms);
		}
	}

	private static void uploadUniform(final int loc, final int type, final float[] v) {
		if (v == null || v.length == 0) {
			return;
		}
		switch (type) {
			case ShaderPackRuntime.T_FLOAT:
				GlApi.glUniform1f(loc, v[0]);
				break;
			case ShaderPackRuntime.T_VEC2:
				GlApi.glUniform2f(loc, v[0], at(v, 1));
				break;
			case ShaderPackRuntime.T_VEC3:
				GlApi.glUniform3f(loc, v[0], at(v, 1), at(v, 2));
				break;
			case ShaderPackRuntime.T_VEC4:
				GlApi.glUniform4f(loc, v[0], at(v, 1), at(v, 2), at(v, 3));
				break;
			case ShaderPackRuntime.T_INT:
				GlApi.glUniform1i(loc, (int) v[0]);
				break;
			case ShaderPackRuntime.T_IVEC2:
				GlApi.glUniform2i(loc, (int) v[0], (int) at(v, 1));
				break;
			case ShaderPackRuntime.T_IVEC3:
				GlApi.glUniform3i(loc, (int) v[0], (int) at(v, 1), (int) at(v, 2));
				break;
			case ShaderPackRuntime.T_IVEC4:
				GlApi.glUniform4i(loc, (int) v[0], (int) at(v, 1), (int) at(v, 2), (int) at(v, 3));
				break;
			case ShaderPackRuntime.T_BOOL:
				GlApi.glUniform1i(loc, v[0] != 0.0F ? 1 : 0);
				break;
			case ShaderPackRuntime.T_BVEC2:
				GlApi.glUniform2i(loc, v[0] != 0.0F ? 1 : 0, at(v, 1) != 0.0F ? 1 : 0);
				break;
			case ShaderPackRuntime.T_BVEC3:
				GlApi.glUniform3i(loc, v[0] != 0.0F ? 1 : 0, at(v, 1) != 0.0F ? 1 : 0, at(v, 2) != 0.0F ? 1 : 0);
				break;
			case ShaderPackRuntime.T_BVEC4:
				GlApi.glUniform4i(loc, v[0] != 0.0F ? 1 : 0, at(v, 1) != 0.0F ? 1 : 0, at(v, 2) != 0.0F ? 1 : 0, at(v, 3) != 0.0F ? 1 : 0);
				break;
			case ShaderPackRuntime.T_UINT:
				GlApi.glUniform1ui(loc, (int) v[0]);
				break;
			case ShaderPackRuntime.T_UVEC2:
				GlApi.glUniform2ui(loc, (int) v[0], (int) at(v, 1));
				break;
			case ShaderPackRuntime.T_UVEC3:
				GlApi.glUniform3ui(loc, (int) v[0], (int) at(v, 1), (int) at(v, 2));
				break;
			case ShaderPackRuntime.T_UVEC4:
				GlApi.glUniform4ui(loc, (int) v[0], (int) at(v, 1), (int) at(v, 2), (int) at(v, 3));
				break;
			case ShaderPackRuntime.T_MAT2:
				// GlApi does not expose glUniformMatrix2fv yet; guarded no-op to avoid GL_INVALID_OPERATION
				break;
			case ShaderPackRuntime.T_MAT3:
				if (v.length >= 9) {
					GlApi.glUniformMatrix3fv(loc, false, v);
				}
				break;
			case ShaderPackRuntime.T_MAT4:
				if (v.length >= 16) {
					GlApi.glUniformMatrix4fv(loc, false, v);
				}
				break;
			default:
				break;
		}
	}

	private static float at(final float[] v, final int i) {
		return i < v.length ? v[i] : v[v.length - 1];
	}

	public void setKeepSky(final float v) {
		write1(this.s_iris_KeepSky, v);
	}

	public void setDirectScene(final float v) {
		write1(this.s_iris_DirectScene, v);
	}

	public void set(final String name, final float v0) {
		this.put1(name, v0);
	}

	public void set(final String name, final float v0, final float v1, final float v2, final float v3) {
		this.put4(name, v0, v1, v2, v3);
	}

	public void set(final String name, final float... v) {
		if (v == null || v.length == 0) {
			return;
		}
		Slot s = this.slot(name, v.length);
		float[] dst = s.value;
		boolean diff = s.version == 0;
		for (int i = 0; i < v.length; i++) {
			if (dst[i] != v[i]) {
				dst[i] = v[i];
				diff = true;
			}
		}
		if (diff) {
			s.version++;
		}
	}

	public float[] value(final String name) {
		Slot s = this.slots.get(name);
		return s == null ? null : s.value;
	}

	/**
	 * Resolves a uniform name (including {@code iris_sh*} shadow-remapped names and trailing {@code [0]})
	 * to its mutable {@link Slot}, or null if unknown.
	 */
	Slot slotOf(final String name) {
		return this.slotOf(name, false);
	}

	/**
	 * Resolves a uniform name to its mutable {@link Slot}, optionally remapping {@code iris_gb*} /
	 * core matrix names to their shadow-pass counterparts when {@code shadowRemap} is true.
	 */
	Slot slotOf(final String name, final boolean shadowRemap) {
		if (name == null) {
			return null;
		}
		String key = name.endsWith("[0]") ? name.substring(0, name.length() - 3) : name;
		if (shadowRemap) {
			if (key.startsWith("iris_gb")) {
				key = "iris_sh" + key.substring("iris_gb".length());
			} else {
				switch (key) {
					case "modelViewMatrix":
						return this.s_shadowModelView;
					case "modelViewMatrixInverse":
						return this.s_shadowModelViewInverse;
					case "projectionMatrix":
						return this.s_shadowProjection;
					case "projectionMatrixInverse":
						return this.s_shadowProjectionInverse;
					case "modelViewProjectionMatrix":
						return this.s_iris_shModelViewProjection;
					case "normalMatrix":
						return this.s_iris_shNormalMatrix;
					case "iris_CameraBob":
						return this.s_iris_ModelViewMatrix;
					default:
						break;
				}
			}
		}
		return this.slots.get(key);
	}

	/** True if {@code s} is one of the dynamic per-draw uniform slots that may change between draws within one frame. */
	boolean isPerDrawSlot(final Slot s) {
		return s != null && (s == this.renderStageSlot
			|| s == this.alphaTestRefSlot
			|| s == this.useDynTextureMatSlot
			|| s == this.entityColorSlot
			|| s == this.colorModulatorSlot
			|| s == this.s_iris_KeepSky
			|| s == this.s_iris_DirectScene);
	}

	private Slot resolveShadowSlot(final Slot s) {
		if (s == this.s_iris_gbModelView) {
			return this.s_shadowModelView;
		}
		if (s == this.s_iris_gbModelViewInverse) {
			return this.s_shadowModelViewInverse;
		}
		if (s == this.s_iris_gbProjection) {
			return this.s_shadowProjection;
		}
		if (s == this.s_iris_gbProjectionInverse) {
			return this.s_shadowProjectionInverse;
		}
		if (s == this.s_iris_gbModelViewProjection) {
			return this.s_iris_shModelViewProjection;
		}
		if (s == this.s_iris_gbNormalMatrix) {
			return this.s_iris_shNormalMatrix;
		}
		if (s == this.s_iris_CameraBob) {
			return this.s_iris_ModelViewMatrix;
		}
		return s;
	}

	/**
	 * Packs {@code s}'s current value directly into linear WASM memory at {@code dstAddr} using
	 * {@link MemoryUtil#memPutFloat} / {@link MemoryUtil#memPutInt} with zero allocations.
	 *
	 * <p>Layout follows WebGPU uniform / std140 rules:
	 * {@code KIND_MAT2} writes 4 floats (16 bytes, 2 columns x 8B);
	 * {@code KIND_MAT3} writes 3 columns with 16-byte column stride (48 bytes, 4th float of each column zeroed);
	 * {@code KIND_MAT4} writes 16 floats (64 bytes, column-major).
	 */
	void packSlotToLinear(Slot s, final long dstAddr, final int typeKind, final boolean shadowRemap) {
		if (s == null) {
			return;
		}
		if (shadowRemap) {
			s = this.resolveShadowSlot(s);
		}
		packValueToLinear(s.value, dstAddr, typeKind);
	}

	static void packValueToLinear(final float[] v, final long dstAddr, final int typeKind) {
		if (v == null || v.length == 0) {
			return;
		}
		switch (typeKind) {
			case KIND_FLOAT:
				MemoryUtil.memPutFloat(dstAddr, v[0]);
				break;
			case KIND_INT:
				MemoryUtil.memPutInt(dstAddr, (int) v[0]);
				break;
			case KIND_UINT:
				MemoryUtil.memPutInt(dstAddr, (int) (long) v[0]);
				break;
			case KIND_BOOL:
				MemoryUtil.memPutInt(dstAddr, v[0] != 0.0F ? 1 : 0);
				break;
			case KIND_VEC2:
				MemoryUtil.memPutFloat(dstAddr, v[0]);
				MemoryUtil.memPutFloat(dstAddr + 4L, at(v, 1));
				break;
			case KIND_VEC3:
				MemoryUtil.memPutFloat(dstAddr, v[0]);
				MemoryUtil.memPutFloat(dstAddr + 4L, at(v, 1));
				MemoryUtil.memPutFloat(dstAddr + 8L, at(v, 2));
				break;
			case KIND_VEC4:
				MemoryUtil.memPutFloat(dstAddr, v[0]);
				MemoryUtil.memPutFloat(dstAddr + 4L, at(v, 1));
				MemoryUtil.memPutFloat(dstAddr + 8L, at(v, 2));
				MemoryUtil.memPutFloat(dstAddr + 12L, at(v, 3));
				break;
			case KIND_IVEC2:
				MemoryUtil.memPutInt(dstAddr, (int) v[0]);
				MemoryUtil.memPutInt(dstAddr + 4L, (int) at(v, 1));
				break;
			case KIND_IVEC3:
				MemoryUtil.memPutInt(dstAddr, (int) v[0]);
				MemoryUtil.memPutInt(dstAddr + 4L, (int) at(v, 1));
				MemoryUtil.memPutInt(dstAddr + 8L, (int) at(v, 2));
				break;
			case KIND_IVEC4:
				MemoryUtil.memPutInt(dstAddr, (int) v[0]);
				MemoryUtil.memPutInt(dstAddr + 4L, (int) at(v, 1));
				MemoryUtil.memPutInt(dstAddr + 8L, (int) at(v, 2));
				MemoryUtil.memPutInt(dstAddr + 12L, (int) at(v, 3));
				break;
			case KIND_MAT2:
				MemoryUtil.memPutFloat(dstAddr, v[0]);
				MemoryUtil.memPutFloat(dstAddr + 4L, v.length > 1 ? v[1] : 0.0F);
				MemoryUtil.memPutFloat(dstAddr + 8L, v.length > 2 ? v[2] : 0.0F);
				MemoryUtil.memPutFloat(dstAddr + 12L, v.length > 3 ? v[3] : 1.0F);
				break;
			case KIND_MAT3:
				// std140 / WGSL mat3x3<f32>: 3 columns with 16-byte column stride (48 bytes total)
				if (v.length >= 9) {
					MemoryUtil.memPutFloat(dstAddr, v[0]);
					MemoryUtil.memPutFloat(dstAddr + 4L, v[1]);
					MemoryUtil.memPutFloat(dstAddr + 8L, v[2]);
					MemoryUtil.memPutFloat(dstAddr + 12L, 0.0F);
					MemoryUtil.memPutFloat(dstAddr + 16L, v[3]);
					MemoryUtil.memPutFloat(dstAddr + 20L, v[4]);
					MemoryUtil.memPutFloat(dstAddr + 24L, v[5]);
					MemoryUtil.memPutFloat(dstAddr + 28L, 0.0F);
					MemoryUtil.memPutFloat(dstAddr + 32L, v[6]);
					MemoryUtil.memPutFloat(dstAddr + 36L, v[7]);
					MemoryUtil.memPutFloat(dstAddr + 40L, v[8]);
					MemoryUtil.memPutFloat(dstAddr + 44L, 0.0F);
				} else {
					for (int col = 0; col < 3; col++) {
						long base = dstAddr + (long) col * 16L;
						int idx = col * 3;
						MemoryUtil.memPutFloat(base, idx < v.length ? v[idx] : (col == 0 ? 1.0F : 0.0F));
						MemoryUtil.memPutFloat(base + 4L, idx + 1 < v.length ? v[idx + 1] : (col == 1 ? 1.0F : 0.0F));
						MemoryUtil.memPutFloat(base + 8L, idx + 2 < v.length ? v[idx + 2] : (col == 2 ? 1.0F : 0.0F));
						MemoryUtil.memPutFloat(base + 12L, 0.0F);
					}
				}
				break;
			case KIND_MAT4:
				if (v.length >= 16) {
					MemoryUtil.memPutFloat(dstAddr, v[0]);
					MemoryUtil.memPutFloat(dstAddr + 4L, v[1]);
					MemoryUtil.memPutFloat(dstAddr + 8L, v[2]);
					MemoryUtil.memPutFloat(dstAddr + 12L, v[3]);
					MemoryUtil.memPutFloat(dstAddr + 16L, v[4]);
					MemoryUtil.memPutFloat(dstAddr + 20L, v[5]);
					MemoryUtil.memPutFloat(dstAddr + 24L, v[6]);
					MemoryUtil.memPutFloat(dstAddr + 28L, v[7]);
					MemoryUtil.memPutFloat(dstAddr + 32L, v[8]);
					MemoryUtil.memPutFloat(dstAddr + 36L, v[9]);
					MemoryUtil.memPutFloat(dstAddr + 40L, v[10]);
					MemoryUtil.memPutFloat(dstAddr + 44L, v[11]);
					MemoryUtil.memPutFloat(dstAddr + 48L, v[12]);
					MemoryUtil.memPutFloat(dstAddr + 52L, v[13]);
					MemoryUtil.memPutFloat(dstAddr + 56L, v[14]);
					MemoryUtil.memPutFloat(dstAddr + 60L, v[15]);
				} else {
					for (int i = 0; i < 16; i++) {
						MemoryUtil.memPutFloat(dstAddr + (long) i * 4L, i < v.length ? v[i] : ((i % 5) == 0 ? 1.0F : 0.0F));
					}
				}
				break;
			default:
				break;
		}
	}

	/**
	 * Builds the light-space {@code shadowModelView} matrix for a given normalized {@code skyAngle}
	 * ({@code [0, 1)}, 0 = noon/midnight) and camera world position, applying world-grid texel snapping
	 * via {@code shadowIntervalSize}.
	 */
	void computeShadowModelViewInto(final Matrix4f dst, final float skyAngle,
		final double camX, final double camY, final double camZ) {
		dst.identity()
			.translate(0.0F, 0.0F, -this.shadowHalfDepth)
			.rotateX((float) (Math.PI / 2.0))
			.rotateZ((float) (-skyAngle * 2.0 * Math.PI))
			.rotateX((float) Math.toRadians(this.sunPathRotation));
		float iv = this.shadowInterval;
		if (iv > 0.0F) {
			double div = iv;
			float mx = (float) (camX - Math.floor(camX / div) * div) - iv * 0.5F;
			float my = (float) (camY - Math.floor(camY / div) * div) - iv * 0.5F;
			float mz = (float) (camZ - Math.floor(camZ / div) * div) - iv * 0.5F;
			dst.translate(mx, my, mz);
		}
	}

	/** Desktop default overload for tests & callers without an explicit low-end flag. */
	void updateShadowFrustum(final Matrix4f mv, final double camX, final double camY, final double camZ, final float skyAngle) {
		this.updateShadowFrustum(mv, camX, camY, camZ, skyAngle, false);
	}

	/**
	 * Precomputes cell-centered light-space 3D SAT culling planes and tight world-space section bounds
	 * from the active {@code shadowModelView}. Fast-paths (~5 ns) whenever the camera remains inside its
	 * quantized cell (8x8x8 on Chromebooks/low-end GPUs, 4x4x4 on desktop) and sun angle has not moved
	 * past the hysteresis threshold, keeping {@code LevelRenderer}'s shadow draw cache warm.
	 */
	void updateShadowFrustum(final Matrix4f mv, final double camX, final double camY, final double camZ,
		final float skyAngle, final boolean lowEnd) {
		double cellSize = lowEnd ? 8.0 : 4.0;
		double invCell = lowEnd ? 0.125 : 0.25;
		float angStep = lowEnd ? 0.002F : 0.001F;
		int qx = (int) Math.floor(camX * invCell);
		int qy = (int) Math.floor(camY * invCell);
		int qz = (int) Math.floor(camZ * invCell);
		float dAng = Float.isNaN(this.lastQuantSkyAngle) ? 1.0F : Math.abs(skyAngle - this.lastQuantSkyAngle);
		if (dAng > 0.5F) {
			dAng = 1.0F - dAng;
		}
		if (this.shadowFrustumReady
			&& qx == this.lastQuantCamX
			&& qy == this.lastQuantCamY
			&& qz == this.lastQuantCamZ
			&& dAng < angStep
			&& lowEnd == this.lastQuantLowEnd) {
			return;
		}

		float r0x = mv.m00();
		float r0y = mv.m10();
		float r0z = mv.m20();
		float r1x = mv.m01();
		float r1y = mv.m11();
		float r1z = mv.m21();
		float r2x = mv.m02();
		float r2y = mv.m12();
		float r2z = mv.m22();

		// Center SAT frustum on the quantized cell center so worst-case camera shift inside the cell
		// is bounded by (cellSize * 0.5) * sqrt(3) in every direction (zero false negatives across the cell).
		double ccX = qx * cellSize + cellSize * 0.5;
		double ccY = qy * cellSize + cellSize * 0.5;
		double ccZ = qz * cellSize + cellSize * 0.5;

		this.shCullCamX = ccX;
		this.shCullCamY = ccY;
		this.shCullCamZ = ccZ;
		this.shR0x = r0x;
		this.shR0y = r0y;
		this.shR0z = r0z;
		this.shT0 = 0.0F;
		this.shR1x = r1x;
		this.shR1y = r1y;
		this.shR1z = r1z;
		this.shT1 = 0.0F;
		this.shR2x = r2x;
		this.shR2y = r2y;
		this.shR2z = r2z;
		this.shT2 = -this.shadowHalfDepth;

		// Conservative XY padding covers cell-center offset + shadowIntervalSize snap + sun hysteresis
		float padXY = lowEnd ? Math.max(12.0F, this.shadowInterval + 9.0F) : Math.max(8.0F, this.shadowInterval + 6.0F);
		float halfXY = this.shadowCullHalfWidth + padXY;
		float extX = 8.0F * (Math.abs(r0x) + Math.abs(r0y) + Math.abs(r0z));
		float extY = 8.0F * (Math.abs(r1x) + Math.abs(r1y) + Math.abs(r1z));
		float extZ = 8.0F * (Math.abs(r2x) + Math.abs(r2y) + Math.abs(r2z));
		this.shLimitX = halfXY + extX;
		this.shLimitY = halfXY + extY;

		// Tight light-space depth bounds: geometry at lz < -shadowCullHalfWidth (behind the player away from the sun)
		// can never cast a shadow onto any receiver inside the [-shadowCullHalfWidth, +shadowCullHalfWidth] map box,
		// while frontRange retains generous sun-ward headroom for mountains/trees at low sun angles.
		float padZ = lowEnd ? 10.0F : 6.0F;
		float frontRange = (lowEnd ? Math.max(192.0F, this.shadowHalfDepth * 1.25F) : Math.max(256.0F, this.shadowHalfDepth * 1.5F)) + padZ;
		float backRange = this.shadowCullHalfWidth + 16.0F + padZ;
		this.shLzMin = -this.shadowHalfDepth - backRange - extZ;
		this.shLzMax = -this.shadowHalfDepth + frontRange + extZ;

		// Tight world-space AABB enclosing the accepted light-space frustum box (R is orthonormal -> R^-1 = R^T)
		float czOff = (frontRange - backRange) * 0.5F;
		float hz = (frontRange + backRange) * 0.5F;
		double wx = ccX + (double) (r2x * czOff);
		double wy = ccY + (double) (r2y * czOff);
		double wz = ccZ + (double) (r2z * czOff);
		double ex = (double) (halfXY * (Math.abs(r0x) + Math.abs(r1x)) + hz * Math.abs(r2x));
		double ey = (double) (halfXY * (Math.abs(r0y) + Math.abs(r1y)) + hz * Math.abs(r2y));
		double ez = (double) (halfXY * (Math.abs(r0z) + Math.abs(r1z)) + hz * Math.abs(r2z));

		this.shMinSecX = (int) Math.floor((wx - ex) / 16.0);
		this.shMinSecY = (int) Math.floor((wy - ey) / 16.0);
		this.shMinSecZ = (int) Math.floor((wz - ez) / 16.0);
		this.shMaxSecX = (int) Math.floor((wx + ex) / 16.0);
		this.shMaxSecY = (int) Math.floor((wy + ey) / 16.0);
		this.shMaxSecZ = (int) Math.floor((wz + ez) / 16.0);

		this.lastQuantCamX = qx;
		this.lastQuantCamY = qy;
		this.lastQuantCamZ = qz;
		this.lastQuantSkyAngle = skyAngle;
		this.lastQuantLowEnd = lowEnd;
		this.shadowFrustumVersion = ++nextShadowFrustumVersion;
		this.shadowFrustumReady = true;
	}

	public float shadowDistance() {
		return this.shadowDistance;
	}

	public float shadowCullHalfWidth() {
		return this.shadowCullHalfWidth;
	}

	public float shadowHalfDepth() {
		return this.shadowHalfDepth;
	}

	Matrix4f shadowProjection() {
		return this.shadowProj;
	}

	Matrix4f shadowProjectionInverse() {
		return this.shadowProjInv;
	}

	public int shadowFrustumVersion() {
		return this.shadowFrustumVersion;
	}

	public boolean shadowFrustumSectionBounds(final int[] out6) {
		if (!this.shadowFrustumReady || out6 == null || out6.length < 6) {
			return false;
		}
		out6[0] = this.shMinSecX;
		out6[1] = this.shMinSecY;
		out6[2] = this.shMinSecZ;
		out6[3] = this.shMaxSecX;
		out6[4] = this.shMaxSecY;
		out6[5] = this.shMaxSecZ;
		return true;
	}

	/**
	 * Zero-allocation 3D light-space SAT AABB test for a 16x16x16 chunk section at block origin {@code (ox, oy, oz)}.
	 * Returns {@code true} before the first shadow frustum update (fail-open).
	 */
	public boolean isSectionInShadowFrustum(final int ox, final int oy, final int oz) {
		if (!this.shadowFrustumReady) {
			return true;
		}
		float dx = (float) ((ox + 8.0) - this.shCullCamX);
		float dy = (float) ((oy + 8.0) - this.shCullCamY);
		float dz = (float) ((oz + 8.0) - this.shCullCamZ);
		float lx = this.shR0x * dx + this.shR0y * dy + this.shR0z * dz + this.shT0;
		if (lx < -this.shLimitX || lx > this.shLimitX) {
			return false;
		}
		float ly = this.shR1x * dx + this.shR1y * dy + this.shR1z * dz + this.shT1;
		if (ly < -this.shLimitY || ly > this.shLimitY) {
			return false;
		}
		float lz = this.shR2x * dx + this.shR2y * dy + this.shR2z * dz + this.shT2;
		return lz >= this.shLzMin && lz <= this.shLzMax;
	}

	// Matches PackPrograms.standardMacros CAT_* indices:
	// 0=NONE, 1=TAIGA, 2=EXTREME_HILLS, 3=JUNGLE, 4=MESA, 5=PLAINS, 6=SAVANNA, 7=ICY,
	// 8=THE_END, 9=BEACH, 10=FOREST, 11=OCEAN, 12=DESERT, 13=RIVER, 14=SWAMP, 15=MUSHROOM,
	// 16=NETHER, 17=UNDERGROUND, 18=MOUNTAIN
	static int classifyBiomeCategory(final net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> holder) {
		if (holder == null) {
			return 0;
		}
		if (holder.is(net.minecraft.tags.BiomeTags.IS_NETHER)) {
			return 16;
		}
		if (holder.is(net.minecraft.tags.BiomeTags.IS_END)) {
			return 8;
		}
		if (holder.is(net.minecraft.tags.BiomeTags.IS_OCEAN)) {
			return 11;
		}
		if (holder.is(net.minecraft.tags.BiomeTags.IS_RIVER)) {
			return 13;
		}
		if (holder.is(net.minecraft.tags.BiomeTags.IS_BEACH)) {
			return 9;
		}
		if (holder.is(net.minecraft.tags.BiomeTags.IS_BADLANDS)) {
			return 4;
		}
		if (holder.is(net.minecraft.tags.BiomeTags.IS_JUNGLE)) {
			return 3;
		}
		if (holder.is(net.minecraft.tags.BiomeTags.IS_TAIGA)) {
			return 1;
		}
		if (holder.is(net.minecraft.tags.BiomeTags.IS_FOREST)) {
			return 10;
		}
		if (holder.is(net.minecraft.tags.BiomeTags.IS_SAVANNA)) {
			return 6;
		}
		if (holder.is(net.minecraft.tags.BiomeTags.IS_MOUNTAIN)) {
			return 18;
		}
		if (holder.is(net.minecraft.tags.BiomeTags.IS_HILL)) {
			return 2;
		}
		String path = holder.unwrapKey().map(k -> k.identifier().getPath()).orElse("");
		return classifyBiomeCategoryByPath(path);
	}

	static int classifyBiomeCategoryByPath(final String path) {
		if (path == null || path.isEmpty()) {
			return 0;
		}
		if (path.contains("nether") || path.contains("soul_sand") || path.contains("crimson") || path.contains("warped") || path.contains("basalt")) {
			return 16;
		}
		if (path.contains("end")) {
			return 8;
		}
		if (path.contains("ocean")) {
			return 11;
		}
		if (path.contains("river")) {
			return 13;
		}
		if (path.contains("beach") || path.contains("stony_shore")) {
			return 9;
		}
		if (path.contains("badlands")) {
			return 4;
		}
		if (path.contains("desert")) {
			return 12;
		}
		if (path.contains("swamp")) {
			return 14;
		}
		if (path.contains("mushroom")) {
			return 15;
		}
		if (path.contains("cave") || path.contains("deep_dark")) {
			return 17;
		}
		if (path.contains("ice") || path.contains("frozen") || path.contains("snowy")) {
			return 7;
		}
		if (path.contains("jungle")) {
			return 3;
		}
		if (path.contains("taiga")) {
			return 1;
		}
		if (path.contains("savanna")) {
			return 6;
		}
		if (path.contains("forest") || path.contains("grove") || path.contains("pale_garden")) {
			return 10;
		}
		if (path.contains("peaks") || path.contains("slopes") || path.contains("meadow") || path.contains("windswept")) {
			return 18;
		}
		if (path.contains("plains")) {
			return 5;
		}
		return 0;
	}

	static float estimateBiomeRainfall(final int cat, final boolean hasPrecipitation) {
		if (!hasPrecipitation) {
			return 0.0F;
		}
		switch (cat) {
			case 3:  // JUNGLE
			case 14: // SWAMP
			case 15: // MUSHROOM
				return 0.9F;
			case 1:  // TAIGA
			case 10: // FOREST
				return 0.8F;
			case 11: // OCEAN
			case 13: // RIVER
			case 9:  // BEACH
			case 7:  // ICY
				return 0.5F;
			default:
				return 0.4F;
		}
	}
}
