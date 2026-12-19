// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web.shaderpack;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class PackPrograms {
	public static final class Program {
		public final String name;
		public String vertex;
		public String fragment;
		// colortex index per fragment output location (-1 = GL_NONE)
		public int[] drawBuffers;
		public Map<Integer, String> outputs = new HashMap<>();
		public Map<Integer, String> outputTypes = new HashMap<>();
		public final List<String> notes = new ArrayList<>();
		public final List<String> errors = new ArrayList<>();
		public final Map<Integer, Boolean> flips = new HashMap<>();
		public float scale = 1.0F;
		public float scaleX = 1.0F;
		public float scaleY = 1.0F;
		public String blend;
		public final Map<Integer, String> bufferBlends = new HashMap<>();
		public String alphaTest;
		public PackExpression enabledExpr;
		// bit 1 << idx for each colortex whose mipmaps this program samples
		public int mipmapMask;
		// Iris post-pass execution order (-1 for world/shadow programs)
		public int postOrderIndex = -1;

		Program(final String name) {
			this.name = name;
		}
	}

	public static final class BuiltEntry {
		// null for full-screen post passes
		public final String worldRole;
		public final boolean terrainLayout;
		public final boolean isShadow;
		public final Program program;

		BuiltEntry(final String worldRole, final boolean terrainLayout, final boolean isShadow, final Program program) {
			this.worldRole = worldRole;
			this.terrainLayout = terrainLayout;
			this.isShadow = isShadow;
			this.program = program;
		}
	}

	private static final Map<String, String> FALLBACKS = new LinkedHashMap<>();

	static {
		FALLBACKS.put("gbuffers_line", "gbuffers_basic");
		FALLBACKS.put("gbuffers_textured", "gbuffers_basic");
		FALLBACKS.put("gbuffers_textured_lit", "gbuffers_textured");
		FALLBACKS.put("gbuffers_skybasic", "gbuffers_basic");
		FALLBACKS.put("gbuffers_skytextured", "gbuffers_textured");
		FALLBACKS.put("gbuffers_clouds", "gbuffers_textured");
		FALLBACKS.put("gbuffers_terrain", "gbuffers_textured_lit");
		FALLBACKS.put("gbuffers_terrain_solid", "gbuffers_terrain");
		FALLBACKS.put("gbuffers_terrain_cutout", "gbuffers_terrain");
		FALLBACKS.put("gbuffers_damagedblock", "gbuffers_terrain");
		FALLBACKS.put("gbuffers_block", "gbuffers_terrain");
		FALLBACKS.put("gbuffers_beaconbeam", "gbuffers_textured");
		FALLBACKS.put("gbuffers_entities", "gbuffers_textured_lit");
		FALLBACKS.put("gbuffers_entities_translucent", "gbuffers_entities");
		FALLBACKS.put("gbuffers_entities_glowing", "gbuffers_entities");
		FALLBACKS.put("gbuffers_spidereyes", "gbuffers_textured");
		FALLBACKS.put("gbuffers_armor_glint", "gbuffers_textured");
		FALLBACKS.put("gbuffers_hand", "gbuffers_textured_lit");
		FALLBACKS.put("gbuffers_water", "gbuffers_terrain");
		FALLBACKS.put("gbuffers_hand_water", "gbuffers_hand");
		FALLBACKS.put("gbuffers_weather", "gbuffers_textured_lit");
		FALLBACKS.put("gbuffers_particles", "gbuffers_textured_lit");
		FALLBACKS.put("shadow_solid", "shadow");
		FALLBACKS.put("shadow_cutout", "shadow");
		FALLBACKS.put("shadow_entities", "shadow");
		FALLBACKS.put("shadow_block", "shadow");
	}

	private static final String[] EXTRA_WORLD_PROGRAMS = {
		"gbuffers_terrain_solid", "gbuffers_terrain_cutout", "gbuffers_skybasic", "gbuffers_skytextured",
		"gbuffers_clouds", "gbuffers_weather", "gbuffers_particles", "gbuffers_block",
		"gbuffers_entities_translucent", "gbuffers_hand", "gbuffers_hand_water", "gbuffers_spidereyes",
		"gbuffers_armor_glint", "gbuffers_entities_glowing", "gbuffers_beaconbeam", "gbuffers_line",
		"gbuffers_damagedblock", "shadow_solid", "shadow_cutout", "shadow_entities", "shadow_block"
	};

	private static final Set<String> TERRAIN_LAYOUT_PROGRAMS = new HashSet<>(Arrays.asList(
		"gbuffers_terrain", "gbuffers_terrain_solid", "gbuffers_terrain_cutout",
		"gbuffers_water", "gbuffers_damagedblock", "shadow", "shadow_solid", "shadow_cutout"
	));

	private static final Set<String> RUNTIME_UNIFORMS = new HashSet<>(Arrays.asList(
		"rainStrength", "thunderStrength", "wetness", "worldTime", "worldDay", "moonPhase",
		"sunAngle", "shadowAngle", "frameCounter", "frameTime", "frameTimeCounter", "isEyeInWater",
		"blindness", "nightVision", "darknessFactor", "darknessLightFactor", "hideGUI",
		"screenBrightness", "eyeAltitude", "cameraPosition", "previousCameraPosition",
		"cameraPositionInt", "cameraPositionFract", "previousCameraPositionInt", "previousCameraPositionFract",
		"sunPosition", "moonPosition", "shadowLightPosition", "upPosition", "viewWidth", "viewHeight",
		"aspectRatio", "near", "far", "fogColor", "skyColor", "fogStart", "fogEnd", "fogDensity",
		"fogMode", "fogShape", "eyeBrightness", "eyeBrightnessSmooth", "centerDepthSmooth",
		"heldItemId", "heldItemId2", "heldBlockLightValue", "heldBlockLightValue2",
		"is_on_ground", "is_sneaking", "is_sprinting", "is_burning", "is_invisible", "is_hurt",
		"is_alive", "is_in_water", "currentPlayerHealth", "maxPlayerHealth", "currentPlayerHunger",
		"currentPlayerAir", "playerMood", "endFlashIntensity", "endFlashPosition",
		"biome", "biome_category", "biome_precipitation", "temperature", "rainfall",
		"isElytraFlying", "eyePosition", "relativeEyePosition", "playerLookVector",
		"entityId", "blockEntityId", "currentRenderedItemId", "renderStage", "cloudHeight",
		"hasSkylight", "hasCeiling", "bedrockLevel", "heightLimit", "logicalHeightLimit",
		"lightningBoltPosition", "entityColor", "atlasSize", "gbufferModelView", "gbufferProjection",
		"shadowModelView", "shadowProjection"
	));

	public final ShaderPack pack;
	public final String folder;
	public final Map<String, String> macros;
	public final Map<String, String> options;
	public final ShaderPack.Directives directives = new ShaderPack.Directives();
	public ShaderPack.Properties properties = new ShaderPack.Properties();
	public Map<String, String> blockProperties = new HashMap<>();
	// prepare*, deferred*, composite*, final in run order
	public final List<Program> programs = new ArrayList<>();
	public final List<String> log = new ArrayList<>();
	public final List<String> unsupported = new ArrayList<>();
	// colortex index for gbuffers_terrain location 0
	public int sceneTarget;
	public Program terrain;
	public Program water;
	public Program entities;
	public Program shadow;
	public final Map<String, Program> worldPrograms = new LinkedHashMap<>();
	// populated via PackOptions if left empty by caller
	public final Map<String, String> optionMacros = new LinkedHashMap<>();
	public PackOptions packOptions;
	public final Set<String> disabledPrograms = new LinkedHashSet<>();
	public boolean cloudsDisabled;
	public boolean terrainMultiDraw;
	public boolean webgpuMode;
	public boolean webgpuInstancedTerrain;
	// 0 = uncapped
	public int maxShadowResolution;
	// 0 = uncapped (locks pack shadowDistance fade, shadowProjection & frustum cull together on low-end GPUs)
	public float maxShadowDistance;

	private final Map<String, PackExpression> dynamicEnabled = new HashMap<>();
	private final Set<String> customUniformNames = new HashSet<>();
	private final Map<String, String> staticOptionValues = new HashMap<>();
	private final Map<String, Program> builtWorldCache = new HashMap<>();
	private final Map<String, String> virtualFiles = new HashMap<>();
	private final Map<String, List<GlslPreprocessor.SourceLine>> splitCache = new HashMap<>();
	private int propertiesMipmapMask;
	private boolean directivesReady;
	private final List<BuiltEntry> streamed = new ArrayList<>();
	private static final String[] SHADOW_CONST_KEYS = {
		"shadowDistance", "shadowMapResolution", "shadowIntervalSize", "shadowDistanceRenderMul", "sunPathRotation"
	};
	private final Map<String, Integer> shadowConstPriority = new HashMap<>();
	private final int[] shadowHwFilterPrio = new int[2];
	private final int[] shadowTexNearestPrio = new int[2];
	private final int[] shadowTexMipmapPrio = new int[2];

	public boolean directivesReady() {
		return this.directivesReady;
	}

	public List<BuiltEntry> drainStreamed() {
		if (this.streamed.isEmpty()) {
			return Collections.emptyList();
		}
		List<BuiltEntry> out = new ArrayList<>(this.streamed);
		this.streamed.clear();
		return out;
	}

	public PackPrograms(final ShaderPack pack, final String dimensionId, final Map<String, String> options) {
		this.pack = pack;
		this.folder = pack.dimensionFolder(dimensionId);
		this.options = options == null ? new HashMap<>() : options;
		this.macros = standardMacros(dimensionId);
	}

	PackPrograms(final String folder, final String dimensionId) {
		this.pack = null;
		this.folder = folder != null ? folder : "";
		this.options = new HashMap<>();
		this.macros = standardMacros(dimensionId);
	}

	public Program worldProgram(final String name) {
		return this.worldPrograms.get(name);
	}

	public static Map<String, String> standardMacros(final String dimensionId) {
		Map<String, String> m = new LinkedHashMap<>();
		m.put("MC_VERSION", "260300");
		m.put("MC_GL_VERSION", "330");
		m.put("MC_GLSL_VERSION", "330");
		m.put("IS_IRIS", "");
		m.put("IRIS_VERSION", "10900");
		m.put("IRIS_TAG_SUPPORT", "2");
		m.put("MC_OS_UNKNOWN", "");
		m.put("MC_GL_VENDOR_OTHER", "");
		m.put("MC_GL_RENDERER_OTHER", "");
		m.put("MC_RENDER_QUALITY", "1.0");
		m.put("MC_SHADOW_QUALITY", "1.0");
		m.put("MC_HAND_DEPTH", "0.125");
		m.put("MC_MIPMAP_LEVEL", "4");
		m.put("MAX_COLOR_BUFFERS", "16");
		// Do not define MC_NORMAL_MAP / MC_SPECULAR_MAP: dummy flat normals & black specular
		// are bound when absent, and defining these macros disables procedural normals/reflections.
		m.put("MC_OLD_LIGHTING", "");
		m.put("MC_OLD_HAND_LIGHT", "");
		// Precipitation macros matching Biome.Precipitation ordinals
		m.put("PPT_NONE", "0");
		m.put("PPT_RAIN", "1");
		m.put("PPT_SNOW", "2");
		String[] cats = {"NONE", "TAIGA", "EXTREME_HILLS", "JUNGLE", "MESA", "PLAINS", "SAVANNA", "ICY",
			"THE_END", "BEACH", "FOREST", "OCEAN", "DESERT", "RIVER", "SWAMP", "MUSHROOM", "NETHER",
			"UNDERGROUND", "MOUNTAIN"};
		for (int i = 0; i < cats.length; i++) {
			m.put("CAT_" + cats[i], Integer.toString(i));
		}
		String[] stages = {"NONE", "SKY", "SUNSET", "CUSTOM_SKY", "SUN", "MOON", "STARS", "VOID", "TERRAIN_SOLID",
			"TERRAIN_CUTOUT_MIPPED", "TERRAIN_CUTOUT", "ENTITIES", "BLOCK_ENTITIES", "DESTROY", "OUTLINE", "DEBUG",
			"HAND_SOLID", "TERRAIN_TRANSLUCENT", "TRIPWIRE", "PARTICLES", "CLOUDS", "RAIN_SNOW", "WORLD_BORDER", "HAND_TRANSLUCENT"};
		for (int i = 0; i < stages.length; i++) {
			m.put("MC_RENDER_STAGE_" + stages[i], Integer.toString(i));
		}
		return m;
	}

	public void load() {
		this.loadBegin();
		while (this.loadStep()) {
		}
	}

	private final List<Runnable> steps = new ArrayList<>();
	private int nextStep;

	public int stepsDone() {
		return this.nextStep;
	}

	public int stepsTotal() {
		return this.steps.size();
	}

	public boolean loadStep() {
		if (this.nextStep >= this.steps.size()) {
			return false;
		}
		this.steps.get(this.nextStep++).run();
		return this.nextStep < this.steps.size();
	}

	public void loadBegin() {
		this.steps.clear();
		this.nextStep = 0;
		this.dynamicEnabled.clear();
		this.customUniformNames.clear();
		this.staticOptionValues.clear();
		this.builtWorldCache.clear();
		this.worldPrograms.clear();
		this.programs.clear();
		this.splitCache.clear();
		this.streamed.clear();
		this.shadowConstPriority.clear();
		this.shadowHwFilterPrio[0] = 0;
		this.shadowHwFilterPrio[1] = 0;
		this.shadowTexNearestPrio[0] = 0;
		this.shadowTexNearestPrio[1] = 0;
		this.shadowTexMipmapPrio[0] = 0;
		this.shadowTexMipmapPrio[1] = 0;
		this.propertiesMipmapMask = 0;
		this.directivesReady = false;

		if (this.optionMacros.isEmpty()) {
			if (this.packOptions == null) {
				this.packOptions = PackOptions.parse(this.pack);
			}
			this.optionMacros.putAll(this.packOptions.macros(this.options));
		}
		if (this.packOptions != null) {
			Map<String, String> resolvedValues = this.packOptions.values(this.options);
			if (this.disabledPrograms.isEmpty()) {
				this.disabledPrograms.addAll(this.packOptions.disabledPrograms(resolvedValues));
			}
			this.staticOptionValues.putAll(resolvedValues);
		}
		for (Map.Entry<String, String> e : this.optionMacros.entrySet()) {
			this.staticOptionValues.putIfAbsent(e.getKey(), e.getValue().isEmpty() ? "true" : e.getValue());
		}

		Map<String, String> propertyMacros = new LinkedHashMap<>(this.macros);
		for (Map.Entry<String, String> e : this.optionMacros.entrySet()) {
			propertyMacros.put(e.getKey(), e.getValue().isEmpty() ? "1" : e.getValue());
		}

		String props = this.pack.text("/shaders.properties");
		if (props != null) {
			GlslPreprocessor pp = GlslPreprocessor.forProperties(this::loadFile, propertyMacros, this.options);
			this.virtualFiles.put("/shaders.properties", props);
			this.properties = ShaderPack.parseProperties(pp.process("/shaders.properties").code.toString());
		}
		this.parsePackProperties();
		if (Boolean.FALSE.equals(this.directives.oldLighting)) {
			this.macros.remove("MC_OLD_LIGHTING");
		}
		if (Boolean.FALSE.equals(this.directives.oldHandLight)) {
			this.macros.remove("MC_OLD_HAND_LIGHT");
		}
		for (String k : this.properties.asMap().keySet()) {
			if (k.startsWith("uniform.") || k.startsWith("variable.")) {
				String[] parts = k.split("\\.", 3);
				if (parts.length >= 3) {
					this.customUniformNames.add(parts[2]);
				}
			}
		}

		String blocks = this.pack.text("/block.properties");
		if (blocks != null) {
			GlslPreprocessor bp = GlslPreprocessor.forProperties(this::loadFile, new LinkedHashMap<>(propertyMacros), this.options);
			this.virtualFiles.put("/block.properties", blocks);
			this.blockProperties = ShaderPack.parseProperties(bp.process("/block.properties").code.toString()).asMap();
		}

		List<String> postNames = new ArrayList<>();
		for (String group : new String[] {"prepare", "deferred", "composite"}) {
			if (this.pack.programFile(this.folder, group, ".fsh") != null) {
				postNames.add(group);
			}
			for (int i = 1; i < 100; i++) {
				if (this.pack.programFile(this.folder, group + i, ".fsh") != null) {
					postNames.add(group + i);
				}
			}
		}
		if (this.pack.programFile(this.folder, "final", ".fsh") != null) {
			postNames.add("final");
		}

		// Translate post passes declaring buffer formats/noiseTextureResolution before gbuffers_terrain
		// so directives are complete before pipelined GPU compilation starts.
		Set<Integer> prereqPostIndices = this.findDirectivePrereqPosts(postNames);
		for (int orderIdx : prereqPostIndices) {
			final String name = postNames.get(orderIdx);
			this.steps.add(() -> this.runPostStep(name, orderIdx));
		}

		this.steps.add(() -> {
			String resolved = this.resolveWorldName("gbuffers_terrain");
			if (resolved != null && this.enabled(resolved)) {
				this.terrain = this.buildCachedWorld(resolved, false);
				this.worldPrograms.put("gbuffers_terrain", this.terrain);
				this.log.add("world program for terrain: " + resolved);
				if (this.terrain != null && this.terrain.drawBuffers != null) {
					this.sceneTarget = firstValidTarget(this.terrain.drawBuffers);
				}
				if (this.terrain != null) {
					this.streamed.add(new BuiltEntry("gbuffers_terrain", true, false, this.terrain));
				}
			} else {
				this.sceneTarget = this.findSceneTargetFallback();
			}
			// Translate shadow before directivesReady so shadowDistance/shadowMapResolution/shadowHardwareFiltering
			// declared in shadow.vsh/shadow.fsh are complete before streaming runtime creation begins.
			if (this.terrain != null && this.hasProgramFiles("shadow") && this.enabled("shadow")) {
				this.shadow = this.buildCachedWorld("shadow", false);
				this.worldPrograms.put("shadow", this.shadow);
				this.log.add("shadow program: shadow");
				if (this.shadow != null) {
					this.streamed.add(new BuiltEntry("shadow", true, true, this.shadow));
				}
			}
			this.applyPropertyBufferOverrides();
			this.directivesReady = true;
		});

		this.steps.add(() -> {
			if (this.terrain != null) {
				if (this.hasProgramFiles("gbuffers_water") && this.enabled("gbuffers_water")) {
					this.water = this.buildCachedWorld("gbuffers_water", false);
					this.worldPrograms.put("gbuffers_water", this.water);
					this.log.add("world program for translucent terrain: gbuffers_water");
					if (this.water != null) {
						this.streamed.add(new BuiltEntry("gbuffers_water", true, false, this.water));
					}
				} else {
					this.worldPrograms.put("gbuffers_water", this.terrain);
					this.streamed.add(new BuiltEntry("gbuffers_water", true, false, this.terrain));
				}
			}
		});

		this.steps.add(() -> {
			if (this.terrain != null) {
				String resolved = this.resolveWorldName("gbuffers_entities");
				if (resolved != null && this.enabled(resolved)) {
					this.entities = this.buildCachedWorld(resolved, true);
					this.worldPrograms.put("gbuffers_entities", this.entities);
					this.log.add("world program for entities: " + resolved);
					if (this.entities != null) {
						this.streamed.add(new BuiltEntry("gbuffers_entities", false, false, this.entities));
					}
				}
			}
			this.log.add("scene colour goes to colortex" + this.sceneTarget);
		});

		List<String> extraPresent = new ArrayList<>();
		for (String req : EXTRA_WORLD_PROGRAMS) {
			if (this.hasProgramFiles(req)) {
				extraPresent.add(req);
			}
		}
		for (String req : extraPresent) {
			this.steps.add(() -> {
				if (this.terrain == null) {
					return;
				}
				if (!this.enabled(req)) {
					this.log.add(req + ": disabled by shaders.properties");
					return;
				}
				boolean entityLayout = !TERRAIN_LAYOUT_PROGRAMS.contains(req);
				Program p = this.buildCachedWorld(req, entityLayout);
				if (p != null) {
					this.worldPrograms.put(req, p);
					this.streamed.add(new BuiltEntry(req, !entityLayout, req.startsWith("shadow"), p));
				}
			});
		}
		this.steps.add(this::populateWorldFallbacks);

		for (int i = 0; i < postNames.size(); i++) {
			if (prereqPostIndices.contains(i)) {
				continue;
			}
			final String name = postNames.get(i);
			final int orderIdx = i;
			this.steps.add(() -> this.runPostStep(name, orderIdx));
		}
		// Re-apply shaders.properties overrides so they win over shader const declarations.
		this.steps.add(this::applyPropertyBufferOverrides);
	}

	private void runPostStep(final String name, final int orderIdx) {
		if (!this.enabled(name)) {
			this.log.add(name + ": disabled by shaders.properties");
			return;
		}
		Program p = this.build(name);
		if (p != null) {
			p.postOrderIndex = orderIdx;
			this.insertPostProgram(p);
			this.streamed.add(new BuiltEntry(null, false, false, p));
		}
	}

	private void insertPostProgram(final Program p) {
		int at = this.programs.size();
		while (at > 0 && this.programs.get(at - 1).postOrderIndex > p.postOrderIndex) {
			at--;
		}
		this.programs.add(at, p);
	}

	private static final Pattern RAW_INCLUDE_LINE = Pattern.compile("(?m)^[ \\t]*#[ \\t]*include[ \\t]+[\"<]([^\"<>]+)[\">]");

	private Set<Integer> findDirectivePrereqPosts(final List<String> postNames) {
		Set<Integer> out = new LinkedHashSet<>();
		if (postNames.isEmpty()) {
			return out;
		}
		Map<String, Boolean> fileHasDirective = new HashMap<>();
		Map<String, List<String>> fileIncludes = new HashMap<>();
		for (int i = 0; i < postNames.size(); i++) {
			String fsh = this.pack.programFile(this.folder, postNames.get(i), ".fsh");
			if (fsh != null && this.fileTreeHasDirective(fsh, fileHasDirective, fileIncludes, new HashSet<>())) {
				out.add(i);
			}
		}
		return out;
	}

	private boolean fileTreeHasDirective(final String path, final Map<String, Boolean> hasCache,
		final Map<String, List<String>> incCache, final Set<String> visiting) {
		if (!visiting.add(path)) {
			return false;
		}
		Boolean direct = hasCache.get(path);
		List<String> incs = incCache.get(path);
		if (direct == null) {
			String text = this.loadFile(path);
			if (text == null) {
				hasCache.put(path, Boolean.FALSE);
				incCache.put(path, Collections.emptyList());
				return false;
			}
			boolean hit = text.contains("Format") || text.contains("noiseTextureResolution")
				|| text.contains("shadowDistance") || text.contains("shadowMapResolution")
				|| text.contains("shadowIntervalSize") || text.contains("shadowHardwareFiltering")
				|| text.contains("shadowtex") || text.contains("sunPathRotation");
			hasCache.put(path, hit);
			direct = hit;
			if (text.contains("#include") || text.contains("# include")) {
				List<String> list = new ArrayList<>(4);
				Matcher m = RAW_INCLUDE_LINE.matcher(text);
				while (m.find()) {
					list.add(GlslPreprocessor.resolve(path, m.group(1).trim()));
				}
				incs = list;
			} else {
				incs = Collections.emptyList();
			}
			incCache.put(path, incs);
		}
		if (direct) {
			return true;
		}
		for (int i = 0, n = incs.size(); i < n; i++) {
			if (this.fileTreeHasDirective(incs.get(i), hasCache, incCache, visiting)) {
				return true;
			}
		}
		return false;
	}

	private boolean hasProgramFiles(final String name) {
		return this.pack.programFile(this.folder, name, ".fsh") != null
			&& this.pack.programFile(this.folder, name, ".vsh") != null;
	}

	private String resolveWorldName(final String requested) {
		String cur = requested;
		Set<String> seen = new HashSet<>();
		while (cur != null && seen.add(cur)) {
			if (this.hasProgramFiles(cur)) {
				return cur;
			}
			cur = FALLBACKS.get(cur);
		}
		return null;
	}

	private Program buildCachedWorld(final String actualName, final boolean entityLayout) {
		String key = actualName + "|" + (entityLayout ? "E" : "T");
		Program existing = this.builtWorldCache.get(key);
		if (existing != null) {
			return existing;
		}
		Program p = this.build(actualName, true, entityLayout);
		this.builtWorldCache.put(key, p);
		return p;
	}

	private void populateWorldFallbacks() {
		if (this.terrain == null) {
			return;
		}
		for (String req : EXTRA_WORLD_PROGRAMS) {
			if (this.worldPrograms.containsKey(req)) {
				continue;
			}
			String resolved = this.resolveWorldName(req);
			if (resolved == null || !this.enabled(req) || !this.enabled(resolved)) {
				continue;
			}
			boolean entityLayout = !TERRAIN_LAYOUT_PROGRAMS.contains(req);
			Program cached = this.buildCachedWorld(resolved, entityLayout);
			if (cached != null) {
				this.worldPrograms.put(req, cached);
				this.streamed.add(new BuiltEntry(req, !entityLayout, req.startsWith("shadow"), cached));
			}
		}
	}

	private static int firstValidTarget(final int[] draw) {
		if (draw == null) {
			return 0;
		}
		for (int id : draw) {
			if (id >= 0 && id < ShaderPack.MAX_COLOR_TARGETS) {
				return id;
			}
		}
		return 0;
	}

	private int findSceneTargetFallback() {
		for (String name : new String[] {"gbuffers_terrain", "gbuffers_textured_lit", "gbuffers_textured", "gbuffers_basic"}) {
			String fsh = this.pack.programFile(this.folder, name, ".fsh");
			if (fsh == null) {
				continue;
			}
			try {
				GlslPreprocessor.Result r = new GlslPreprocessor(this::loadFile, new LinkedHashMap<>(this.macros), this.options)
					.withSplitCache(this.splitCache)
					.withMaxShadowResolution(this.maxShadowResolution)
					.withMaxShadowDistance(this.maxShadowDistance)
					.process(fsh);
				return firstValidTarget(ShaderPack.drawBuffers(r));
			} catch (RuntimeException e) {
				return 0;
			}
		}
		return 0;
	}

	private String loadFile(final String path) {
		String v = this.virtualFiles.get(path);
		return v != null ? v : this.pack.text(path);
	}

	private String dimProperty(final String prefix, final String suffix) {
		if (!this.folder.isEmpty()) {
			String v = this.properties.get(prefix + this.folder + "/" + suffix);
			if (v != null) {
				return v;
			}
		}
		return this.properties.get(prefix + suffix);
	}

	private void parsePackProperties() {
		this.applyPropertyBufferOverrides();
		Map<String, String> map = this.properties.asMap();
		for (Map.Entry<String, String> e : map.entrySet()) {
			String k = e.getKey();
			String v = e.getValue().trim();
			switch (k) {
				case "separateAo":
					this.directives.separateAo = v.equals("true");
					break;
				case "oldLighting":
					if (v.equals("true") || v.equals("false")) {
						this.directives.oldLighting = v.equals("true");
					}
					break;
				case "oldHandLight":
					if (v.equals("true") || v.equals("false")) {
						this.directives.oldHandLight = v.equals("true");
					}
					break;
				case "particles.before.deferred":
					this.directives.particlesBeforeDeferred = v.equals("true");
					break;
				case "separateHardwareSamplers":
					this.directives.separateHardwareSamplers = v.equals("true");
					break;
				case "clouds": {
					String lv = v.toLowerCase(Locale.ROOT);
					if (lv.equals("off") || lv.equals("fast") || lv.equals("fancy")) {
						this.directives.clouds = lv;
					}
					break;
				}
				default:
					break;
			}
			if (k.startsWith("size.buffer.")) {
				int idx = ShaderPack.colorTargetIndex(k.substring("size.buffer.".length()));
				if (idx >= 0) {
					ShaderPack.BufferSize bs = parseBufferSize(v);
					if (bs != null) {
						this.directives.bufferSizes[idx] = bs;
					}
				}
			}
		}
		if (!this.folder.isEmpty()) {
			String dimClouds = this.properties.get("clouds." + this.folder);
			if (dimClouds != null) {
				String lv = dimClouds.trim().toLowerCase(Locale.ROOT);
				if (lv.equals("off") || lv.equals("fast") || lv.equals("fancy")) {
					this.directives.clouds = lv;
				}
			}
		}
		this.cloudsDisabled = "off".equals(this.directives.clouds) || this.disabledPrograms.contains("gbuffers_clouds");
	}

	private void applyPropertyShadowOverrides() {
		for (Map.Entry<String, String> e : this.properties.asMap().entrySet()) {
			String k = e.getKey();
			String v = e.getValue().trim();
			switch (k) {
				case "shadowFrustumCulling":
					this.directives.shadowFrustumCulling = v.equals("true");
					break;
				case "shadowCulling":
					this.directives.consts.put("shadowCulling", v);
					if (v.equals("disabled") || v.equals("distance")) {
						this.directives.shadowFrustumCulling = false;
					} else if (v.equals("reversed") || v.equals("advanced")) {
						this.directives.shadowFrustumCulling = true;
					}
					break;
				case "shadowHardwareFiltering":
					this.directives.shadowHardwareFiltering[0] = v.equals("true");
					this.directives.shadowHardwareFiltering[1] = v.equals("true");
					break;
				case "shadowHardwareFiltering0":
					this.directives.shadowHardwareFiltering[0] = v.equals("true");
					break;
				case "shadowHardwareFiltering1":
					this.directives.shadowHardwareFiltering[1] = v.equals("true");
					break;
				case "shadowtexNearest":
				case "shadowtex0Nearest":
					this.directives.shadowTexNearest[0] = v.equals("true");
					break;
				case "shadowtex1Nearest":
					this.directives.shadowTexNearest[1] = v.equals("true");
					break;
				case "shadowtexMipmap":
				case "shadowtex0Mipmap":
					this.directives.shadowTexMipmap[0] = v.equals("true");
					break;
				case "shadowtex1Mipmap":
					this.directives.shadowTexMipmap[1] = v.equals("true");
					break;
				default:
					break;
			}
		}
	}

	private void applyPropertyBufferOverrides() {
		for (Map.Entry<String, String> e : this.properties.asMap().entrySet()) {
			String k = e.getKey();
			String v = e.getValue().trim();
			int dot = k.indexOf('.');
			if (dot <= 0) {
				continue;
			}
			String head = k.substring(0, dot);
			String prop = k.substring(dot + 1);
			int idx = ShaderPack.colorTargetIndex(head);
			if (idx >= 0) {
				switch (prop) {
					case "format":
						this.directives.formats[idx] = v.toUpperCase(Locale.ROOT);
						break;
					case "clear":
						this.directives.clear[idx] = v.equals("true");
						break;
					case "clearColor":
						this.directives.clearColor[idx] = ShaderPack.parseVec4(v, this.directives.consts);
						break;
					case "mipmap": {
						boolean enabled = v.equals("true");
						this.directives.mipmap[idx] = enabled;
						if (enabled) {
							this.propertiesMipmapMask |= 1 << idx;
						} else {
							this.propertiesMipmapMask &= ~(1 << idx);
						}
						break;
					}
					case "nearest":
						this.directives.nearest[idx] = v.equals("true");
						break;
					default:
						break;
				}
				continue;
			}
			int sidx = ShaderPack.shadowColorTargetIndex(head);
			if (sidx >= 0) {
				switch (prop) {
					case "format":
						this.directives.shadowColorFormats[sidx] = v.toUpperCase(Locale.ROOT);
						break;
					case "clear":
						this.directives.shadowColorClear[sidx] = v.equals("true");
						break;
					case "clearColor":
						this.directives.shadowColorClearColor[sidx] = ShaderPack.parseVec4(v, this.directives.consts);
						break;
					case "mipmap":
						this.directives.shadowColorMipmap[sidx] = v.equals("true");
						break;
					case "nearest":
						this.directives.shadowColorNearest[sidx] = v.equals("true");
						break;
					default:
						break;
				}
			}
		}
		this.applyPropertyShadowOverrides();
	}

	private static ShaderPack.BufferSize parseBufferSize(final String v) {
		String[] parts = v.trim().split("\\s+");
		if (parts.length == 0 || parts[0].isEmpty()) {
			return null;
		}
		try {
			String p0 = parts[0];
			String p1 = parts.length > 1 ? parts[1] : p0;
			boolean relative = p0.indexOf('.') >= 0 || p1.indexOf('.') >= 0;
			float w = Float.parseFloat(p0);
			float h = Float.parseFloat(p1);
			if (w <= 0.0F || h <= 0.0F) {
				return null;
			}
			return new ShaderPack.BufferSize(relative, w, h);
		} catch (NumberFormatException e) {
			return null;
		}
	}

	private boolean enabled(final String name) {
		if (this.disabledPrograms.contains(name)) {
			return false;
		}
		String expr = this.dimProperty("program.", name + ".enabled");
		if (expr == null) {
			return true;
		}
		String trimmed = expr.trim();
		if (trimmed.isEmpty()) {
			return true;
		}
		String resolved = resolveStaticDefined(trimmed);
		try {
			PackExpression parsed = PackExpression.parse(resolved);
			boolean dynamic = false;
			for (String var : parsed.referencedVars()) {
				if (RUNTIME_UNIFORMS.contains(var) || this.customUniformNames.contains(var)) {
					dynamic = true;
					break;
				}
			}
			if (dynamic) {
				String substituted = this.substituteStaticVars(resolved);
				this.dynamicEnabled.put(name, PackExpression.parse(substituted));
				return true;
			}
			PackExpression.Context ctx = new PackExpression.Context();
			ctx.scope = this::staticValueFor;
			return parsed.eval(ctx)[0] != 0.0F;
		} catch (RuntimeException e) {
			return true;
		}
	}

	private String resolveStaticDefined(final String expr) {
		if (!expr.contains("defined")) {
			return expr;
		}
		List<String> tokens = GlslPreprocessor.tokenize(expr);
		StringBuilder out = new StringBuilder(expr.length());
		for (int i = 0; i < tokens.size(); i++) {
			String t = tokens.get(i);
			if (!t.equals("defined")) {
				out.append(t);
				continue;
			}
			int j = i + 1;
			while (j < tokens.size() && tokens.get(j).trim().isEmpty()) {
				j++;
			}
			boolean paren = j < tokens.size() && tokens.get(j).equals("(");
			if (paren) {
				j++;
				while (j < tokens.size() && tokens.get(j).trim().isEmpty()) {
					j++;
				}
			}
			String name = j < tokens.size() ? tokens.get(j) : "";
			if (paren) {
				j++;
				while (j < tokens.size() && !tokens.get(j).equals(")")) {
					j++;
				}
			}
			boolean isDef = this.optionMacros.containsKey(name) || this.macros.containsKey(name);
			out.append(isDef ? " 1 " : " 0 ");
			i = j;
		}
		return out.toString();
	}

	private String substituteStaticVars(final String expr) {
		List<String> tokens = GlslPreprocessor.tokenize(expr);
		StringBuilder out = new StringBuilder(expr.length());
		for (int i = 0; i < tokens.size(); i++) {
			String t = tokens.get(i);
			if (!t.isEmpty() && GlslPreprocessor.isIdentStart(t.charAt(0))
				&& !RUNTIME_UNIFORMS.contains(t) && !this.customUniformNames.contains(t)
				&& !t.equals("true") && !t.equals("false") && !t.equals("pi")) {
				int j = i + 1;
				while (j < tokens.size() && tokens.get(j).trim().isEmpty()) {
					j++;
				}
				boolean isCall = j < tokens.size() && tokens.get(j).equals("(");
				if (!isCall && (this.staticOptionValues.containsKey(t) || this.macros.containsKey(t))) {
					float[] v = this.staticValueFor(t);
					out.append(v != null ? Float.toString(v[0]) : "0");
					continue;
				}
			}
			out.append(t);
		}
		return out.toString();
	}

	private float[] staticValueFor(final String name) {
		String opt = this.staticOptionValues.get(name);
		if (opt != null) {
			return parseScalarOption(opt);
		}
		String macro = this.optionMacros.get(name);
		if (macro != null) {
			return macro.isEmpty() ? new float[] {1.0F} : parseScalarOption(macro);
		}
		String std = this.macros.get(name);
		if (std != null) {
			return std.isEmpty() ? new float[] {1.0F} : parseScalarOption(std);
		}
		return new float[] {0.0F};
	}

	private static float[] parseScalarOption(final String raw) {
		String t = raw.trim();
		if (t.equals("true") || t.isEmpty()) {
			return new float[] {1.0F};
		}
		if (t.equals("false")) {
			return new float[] {0.0F};
		}
		while (t.length() >= 2 && t.charAt(0) == '(' && t.charAt(t.length() - 1) == ')') {
			t = t.substring(1, t.length() - 1).trim();
		}
		try {
			return new float[] {(float) GlslPreprocessor.parseNumber(t)};
		} catch (RuntimeException e) {
			return new float[] {1.0F};
		}
	}

	private static final String DEFAULT_VERTEX = "#version 120\n"
		+ "varying vec2 texcoord;\nvoid main() { gl_Position = ftransform(); texcoord = gl_MultiTexCoord0.xy; }\n";

	Program build(final String name) {
		return this.build(name, false);
	}

	Program build(final String name, final boolean gbuffers) {
		return this.build(name, gbuffers, false);
	}

	Program build(final String name, final boolean gbuffers, final boolean entity) {
		Program p = new Program(name);
		p.enabledExpr = this.dynamicEnabled.get(name);
		String fsh = this.pack.programFile(this.folder, name, ".fsh");
		String vsh = this.pack.programFile(this.folder, name, ".vsh");
		GlslPreprocessor.Result frag = new GlslPreprocessor(this::loadFile, new LinkedHashMap<>(this.macros), this.options)
			.withSplitCache(this.splitCache)
			.withMaxShadowResolution(this.maxShadowResolution)
			.withMaxShadowDistance(this.maxShadowDistance)
			.process(fsh);
		GlslPreprocessor.Result vert;
		if (vsh != null) {
			vert = new GlslPreprocessor(this::loadFile, new LinkedHashMap<>(this.macros), this.options)
				.withSplitCache(this.splitCache)
				.withMaxShadowResolution(this.maxShadowResolution)
				.withMaxShadowDistance(this.maxShadowDistance)
				.process(vsh);
		} else {
			this.virtualFiles.put("/__default.vsh", DEFAULT_VERTEX);
			vert = new GlslPreprocessor(this::loadFile, new LinkedHashMap<>(this.macros), this.options)
				.withSplitCache(this.splitCache)
				.withMaxShadowResolution(this.maxShadowResolution)
				.withMaxShadowDistance(this.maxShadowDistance)
				.process("/__default.vsh");
			p.notes.add("no vertex shader; using a generated one");
		}
		for (GlslPreprocessor.Result r : new GlslPreprocessor.Result[] {vert, frag}) {
			for (String e : r.errors) {
				if (e.startsWith("#error")) {
					p.errors.add(e);
				} else {
					p.notes.add(e);
				}
			}
		}
		if (!p.errors.isEmpty()) {
			return p;
		}
		restoreVaryings(vert, frag);
		this.collectDirectivesWithShadowPriority(name, vert, frag);
		int[] draw = ShaderPack.drawBuffers(frag);
		String fragCode = frag.code.toString();
		String vertCode = vert.code.toString();
		this.noteUnsupported(fragCode + vertCode);

		// Shadow programs use standard depth (packs compare against it); world programs use 26.3 reversed depth
		boolean flipZ = !name.startsWith("shadow");
		boolean instanced = this.webgpuMode && this.webgpuInstancedTerrain && gbuffers && !entity;
		boolean multiDraw = !this.webgpuMode && this.terrainMultiDraw && gbuffers && !entity;
		GlslTranslator.Output v = GlslTranslator.translate(
			vertCode, true, vert.version, gbuffers, flipZ, entity, multiDraw, this.webgpuMode, instanced);
		GlslTranslator.Output f = GlslTranslator.translate(
			fragCode, false, frag.version, gbuffers, flipZ, entity, false, this.webgpuMode, false);
		p.notes.addAll(v.notes);
		p.notes.addAll(f.notes);
		p.vertex = matchVaryings(v.source, f.source);
		p.fragment = f.source;
		p.outputs = f.outputsByLocation;
		p.outputTypes = f.outputTypesByLocation;
		if (draw == null) {
			draw = new int[] {0};
		}
		// World shaders can intentionally discard every pixel or write depth alone.
		// WebGL rejects an enabled color attachment with no matching output.
		// Preserve gaps because draw-buffer slots are shader locations.
		int outputs = gbuffers ? f.fragOutputs : Math.max(f.fragOutputs, 1);
		if (draw.length > outputs) {
			int[] trimmed = new int[outputs];
			System.arraycopy(draw, 0, trimmed, 0, outputs);
			draw = trimmed;
		}
		if (gbuffers) {
			for (int i = 0; i < draw.length; i++) {
				if (!p.outputs.containsKey(i)) {
					draw[i] = -1;
				}
			}
		}
		p.drawBuffers = draw;
		this.applyPassProperties(p, name);
		int explicitLodMask = scanTextureLodMipmapMask(f.source) | scanTextureLodMipmapMask(v.source);
		int implicitSampleMask = scanImplicitMipSampleMask(f.source, false) | scanImplicitMipSampleMask(v.source, false);
		boolean downscaled = p.scaleX < 1.0F || p.scaleY < 1.0F;
		int nonUnitImplicitMask = downscaled ? implicitSampleMask
			: (scanImplicitMipSampleMask(f.source, true) | scanImplicitMipSampleMask(v.source, true));
		int declaredMask = ShaderPack.programMipmapMask(frag) | ShaderPack.programMipmapMask(vert);
		p.mipmapMask = explicitLodMask
			| (declaredMask & implicitSampleMask)
			| (this.propertiesMipmapMask & nonUnitImplicitMask);
		return p;
	}

	private static int shadowDirectivePriority(final String name) {
		if (name == null) {
			return 1;
		}
		if (name.equals("shadow") || name.startsWith("shadow_")) {
			return 4;
		}
		if (name.equals("composite") || name.equals("composite1") || name.equals("deferred") || name.equals("deferred1")) {
			return 3;
		}
		if (name.equals("gbuffers_terrain") || name.startsWith("gbuffers_terrain_")
			|| name.equals("gbuffers_textured") || name.equals("gbuffers_water")) {
			return 2;
		}
		return 1;
	}

	private void collectDirectivesWithShadowPriority(final String name, final GlslPreprocessor.Result vert,
		final GlslPreprocessor.Result frag) {
		int prio = shadowDirectivePriority(name);
		String[] prevConsts = new String[SHADOW_CONST_KEYS.length];
		for (int i = 0; i < SHADOW_CONST_KEYS.length; i++) {
			prevConsts[i] = this.directives.consts.get(SHADOW_CONST_KEYS[i]);
		}
		boolean prevHw0 = this.directives.shadowHardwareFiltering[0];
		boolean prevHw1 = this.directives.shadowHardwareFiltering[1];
		boolean prevNear0 = this.directives.shadowTexNearest[0];
		boolean prevNear1 = this.directives.shadowTexNearest[1];
		boolean prevMip0 = this.directives.shadowTexMipmap[0];
		boolean prevMip1 = this.directives.shadowTexMipmap[1];

		ShaderPack.collectDirectives(vert, this.directives);
		ShaderPack.collectDirectives(frag, this.directives);

		String vc = vert.code.toString();
		String fc = frag.code.toString();
		for (int i = 0; i < SHADOW_CONST_KEYS.length; i++) {
			String k = SHADOW_CONST_KEYS[i];
			String prev = prevConsts[i];
			String now = this.directives.consts.get(k);
			int prevPrio = this.shadowConstPriority.getOrDefault(k, 0);
			if (now != null && !now.equals(prev)) {
				if (prio >= prevPrio) {
					this.shadowConstPriority.put(k, prio);
				} else if (prev != null) {
					this.directives.consts.put(k, prev);
				} else {
					this.directives.consts.remove(k);
				}
			} else if (now != null && prio > prevPrio && (vc.contains(k) || fc.contains(k))) {
				this.shadowConstPriority.put(k, prio);
			}
		}

		mergeShadowBoolDirective(this.directives.shadowHardwareFiltering, this.shadowHwFilterPrio, 0, prevHw0, prio, vc, fc, "shadowHardwareFiltering");
		mergeShadowBoolDirective(this.directives.shadowHardwareFiltering, this.shadowHwFilterPrio, 1, prevHw1, prio, vc, fc, "shadowHardwareFiltering");
		mergeShadowBoolDirective(this.directives.shadowTexNearest, this.shadowTexNearestPrio, 0, prevNear0, prio, vc, fc, "shadowtex");
		mergeShadowBoolDirective(this.directives.shadowTexNearest, this.shadowTexNearestPrio, 1, prevNear1, prio, vc, fc, "shadowtex");
		mergeShadowBoolDirective(this.directives.shadowTexMipmap, this.shadowTexMipmapPrio, 0, prevMip0, prio, vc, fc, "shadowtex");
		mergeShadowBoolDirective(this.directives.shadowTexMipmap, this.shadowTexMipmapPrio, 1, prevMip1, prio, vc, fc, "shadowtex");
	}

	private static void mergeShadowBoolDirective(final boolean[] arr, final int[] prios, final int idx,
		final boolean prev, final int prio, final String vc, final String fc, final String token) {
		boolean now = arr[idx];
		if (now != prev) {
			if (prio >= prios[idx]) {
				prios[idx] = prio;
			} else {
				arr[idx] = prev;
			}
		} else if (prio > prios[idx] && (vc.contains(token) || fc.contains(token))) {
			prios[idx] = prio;
		}
	}

	private void applyPassProperties(final Program p, final String name) {
		String dimPrefix = this.folder.isEmpty() ? null : this.folder + "/";
		this.scanFlipPrefix(p, "flip." + name + ".");
		if (dimPrefix != null) {
			this.scanFlipPrefix(p, "flip." + dimPrefix + name + ".");
		}
		String scale = this.dimProperty("scale.", name);
		if (scale != null) {
			String[] parts = scale.trim().split("\\s+");
			try {
				float sx = Float.parseFloat(parts[0]);
				float sy = parts.length > 1 ? Float.parseFloat(parts[1]) : sx;
				p.scale = sx;
				p.scaleX = sx;
				p.scaleY = sy;
			} catch (NumberFormatException ignored) {
			}
		}
		p.blend = this.dimProperty("blend.", name);
		this.scanBlendPrefix(p, "blend." + name + ".");
		if (dimPrefix != null) {
			this.scanBlendPrefix(p, "blend." + dimPrefix + name + ".");
		}
		p.alphaTest = this.dimProperty("alphaTest.", name);
	}

	private void scanFlipPrefix(final Program p, final String prefix) {
		for (Map.Entry<String, String> e : this.properties.asMap().entrySet()) {
			if (e.getKey().startsWith(prefix)) {
				int idx = ShaderPack.colorTargetIndex(e.getKey().substring(prefix.length()));
				if (idx >= 0) {
					p.flips.put(idx, e.getValue().trim().equals("true"));
				}
			}
		}
	}

	private void scanBlendPrefix(final Program p, final String prefix) {
		for (Map.Entry<String, String> e : this.properties.asMap().entrySet()) {
			if (e.getKey().startsWith(prefix)) {
				int idx = ShaderPack.colorTargetIndex(e.getKey().substring(prefix.length()));
				if (idx >= 0) {
					p.bufferBlends.put(idx, e.getValue().trim());
				}
			}
		}
	}

	private static final Pattern[] UNSUPPORTED_PATTERNS = {
		Pattern.compile("\\bshadowtex0\\b"), Pattern.compile("\\bshadowtex1\\b"),
		Pattern.compile("\\bshadowcolor0\\b"), Pattern.compile("\\bshadowcolor1\\b"),
		Pattern.compile("\\bshadowcolor\\b"), Pattern.compile("\\bwatershadow\\b")
	};
	private static final String[] UNSUPPORTED_NAMES = {
		"shadowtex0", "shadowtex1", "shadowcolor0", "shadowcolor1", "shadowcolor", "watershadow"
	};

	private void noteUnsupported(final String code) {
		for (int i = 0; i < UNSUPPORTED_NAMES.length; i++) {
			String s = UNSUPPORTED_NAMES[i];
			if (code.contains(s) && UNSUPPORTED_PATTERNS[i].matcher(code).find() && !this.unsupported.contains(s)) {
				this.unsupported.add(s);
			}
		}
	}

	// Some packs guard a varying with an optional texture map but use it
	// unconditionally in both stages. Restore only an agreed interface with
	// a real vertex assignment. Enabling the whole option changes lighting.
	static void restoreVaryings(final GlslPreprocessor.Result vert, final GlslPreprocessor.Result frag) {
		if (vert.skippedVaryings == null || frag.skippedVaryings == null) {
			return;
		}
		for (Map.Entry<String, String> entry : vert.skippedVaryings.entrySet()) {
			String name = entry.getKey();
			String type = entry.getValue();
			if (type.isEmpty() || !type.equals(frag.skippedVaryings.get(name))
				|| vert.code.indexOf(name) < 0 || frag.code.indexOf(name) < 0) {
				continue;
			}
			Pattern defined = Pattern.compile("\\b(?:float|bool|u?int|[biu]?vec[234]|mat[234])\\s+" + name + "\\b");
			if (defined.matcher(vert.code).find() || defined.matcher(frag.code).find()
				|| !Pattern.compile("\\b" + name + "\\s*=(?!=)").matcher(vert.code).find()
				|| !Pattern.compile("\\b" + name + "\\b").matcher(frag.code).find()) {
				continue;
			}
			String declaration = "varying " + type + " " + name + ";\n";
			vert.code.insert(0, declaration);
			frag.code.insert(0, declaration);
		}
	}

	private static final Pattern VARYING_DECL = Pattern.compile(
		"^(?:layout\\s*\\([^)]*\\)\\s*)?"
		+ "((?:(?:flat|smooth|noperspective|centroid|invariant|highp|mediump|lowp)\\s+)*)"
		+ "(in|out)\\s+"
		+ "(?:(?:highp|mediump|lowp)\\s+)?"
		+ "(\\w+)\\s+"
		+ "(.+);$");

	private static final Pattern DECL_NAME_AND_ARRAY = Pattern.compile("^(\\w+)\\s*(\\[[^\\]]*\\])?");

	private static final class Varying {
		final String qualifiers;
		final String type;
		final String name;
		final String array;

		Varying(final String qualifiers, final String type, final String name, final String array) {
			this.qualifiers = qualifiers;
			this.type = type;
			this.name = name;
			this.array = array;
		}
	}

	// GLSL ES rejects fragment inputs absent from vertex outputs and requires matching flat qualifiers.
	static String matchVaryings(String vertex, final String fragment) {
		Map<String, Varying> fragIns = collectStageVaryings(fragment, "in");
		if (fragIns.isEmpty()) {
			return vertex;
		}
		Map<String, Varying> vertOuts = collectStageVaryings(vertex, "out");
		StringBuilder extra = new StringBuilder();
		Set<String> needFlatOnVertex = new LinkedHashSet<>();

		for (Varying f : fragIns.values()) {
			if (f.name.startsWith("gl_")) {
				continue;
			}
			Varying v = vertOuts.get(f.name);
			if (v == null) {
				if (f.qualifiers.contains("flat")) {
					extra.append("flat ");
				}
				if (f.qualifiers.contains("centroid")) {
					extra.append("centroid ");
				}
				extra.append("out ").append(f.type).append(' ').append(f.name).append(f.array).append(";\n");
			} else {
				boolean fFlat = f.qualifiers.contains("flat");
				boolean vFlat = v.qualifiers.contains("flat");
				if (fFlat && !vFlat) {
					needFlatOnVertex.add(f.name);
				}
			}
		}

		if (!needFlatOnVertex.isEmpty()) {
			vertex = addFlatToVertexOuts(vertex, needFlatOnVertex);
		}
		if (extra.length() == 0) {
			return vertex;
		}
		int insert = findSafeInsertOffset(vertex);
		return vertex.substring(0, insert) + extra + vertex.substring(insert);
	}

	private static Map<String, Varying> collectStageVaryings(final String src, final String direction) {
		Map<String, Varying> out = new LinkedHashMap<>();
		for (String stmt : topLevelStatements(src)) {
			String trimmed = stmt.trim();
			if (!trimmed.contains(direction + " ") && !trimmed.contains(direction + "\t")) {
				continue;
			}
			Matcher m = VARYING_DECL.matcher(trimmed);
			if (!m.matches() || !m.group(2).equals(direction)) {
				continue;
			}
			String quals = m.group(1) == null ? "" : m.group(1);
			String type = m.group(3);
			String declList = m.group(4);
			for (String item : GlslTranslator.splitTopLevel(declList, ',')) {
				String t = item.trim();
				int eq = t.indexOf('=');
				if (eq >= 0) {
					t = t.substring(0, eq).trim();
				}
				Matcher nm = DECL_NAME_AND_ARRAY.matcher(t);
				if (nm.find()) {
					String name = nm.group(1);
					String arr = nm.group(2) == null ? "" : nm.group(2);
					out.put(name, new Varying(quals, type, name, arr));
				}
			}
		}
		return out;
	}

	private static List<String> topLevelStatements(final String src) {
		List<String> out = new ArrayList<>();
		int depth = 0;
		int parens = 0;
		int start = 0;
		int n = src.length();
		for (int i = 0; i < n; i++) {
			char c = src.charAt(i);
			if (c == '#') {
				if (depth == 0 && parens == 0) {
					int nl = src.indexOf('\n', i);
					start = nl < 0 ? n : nl + 1;
					i = start - 1;
				}
				continue;
			}
			if (c == '(') {
				parens++;
			} else if (c == ')') {
				parens--;
			} else if (c == '{') {
				if (depth == 0) {
					start = i + 1;
				}
				depth++;
			} else if (c == '}') {
				depth--;
				if (depth == 0) {
					start = i + 1;
				}
			} else if (c == ';' && depth == 0 && parens == 0) {
				out.add(src.substring(start, i + 1));
				start = i + 1;
			}
		}
		return out;
	}

	private static String addFlatToVertexOuts(final String vertex, final Set<String> names) {
		StringBuilder out = new StringBuilder(vertex.length() + names.size() * 6);
		int depth = 0;
		int parens = 0;
		int stmtStart = 0;
		int n = vertex.length();
		for (int i = 0; i < n; i++) {
			char c = vertex.charAt(i);
			if (c == '(') {
				parens++;
			} else if (c == ')') {
				parens--;
			} else if (c == '{') {
				if (depth == 0) {
					out.append(vertex, stmtStart, i + 1);
					stmtStart = i + 1;
				}
				depth++;
			} else if (c == '}') {
				depth--;
				if (depth == 0) {
					out.append(vertex, stmtStart, i + 1);
					stmtStart = i + 1;
				}
			} else if (c == ';' && depth == 0 && parens == 0) {
				String stmt = vertex.substring(stmtStart, i + 1);
				String trimmed = stmt.trim();
				Matcher m = VARYING_DECL.matcher(trimmed);
				if (m.matches() && m.group(2).equals("out") && !m.group(1).contains("flat")) {
					boolean hit = false;
					for (String item : GlslTranslator.splitTopLevel(m.group(4), ',')) {
						Matcher nm = DECL_NAME_AND_ARRAY.matcher(item.trim());
						if (nm.find() && names.contains(nm.group(1))) {
							hit = true;
							break;
						}
					}
					if (hit) {
						int lead = stmt.indexOf(trimmed);
						out.append(stmt, 0, Math.max(0, lead)).append("flat ").append(trimmed);
						stmtStart = i + 1;
						continue;
					}
				}
				out.append(stmt);
				stmtStart = i + 1;
			}
		}
		out.append(vertex.substring(stmtStart));
		return out.toString();
	}

	// Insert after global const/struct declarations and before the first function so array sizes and struct types are in scope.
	private static int findSafeInsertOffset(final String vertex) {
		int afterHeader = 0;
		int pos = 0;
		int n = vertex.length();
		while (pos < n) {
			int nl = vertex.indexOf('\n', pos);
			int lineEnd = nl < 0 ? n : nl + 1;
			String t = vertex.substring(pos, lineEnd).trim();
			if (t.isEmpty() || t.startsWith("#version") || t.startsWith("#extension") || t.startsWith("precision")) {
				afterHeader = lineEnd;
				pos = lineEnd;
			} else {
				break;
			}
		}
		int depth = 0;
		int parens = 0;
		int stmtStart = afterHeader;
		for (int i = afterHeader; i < n; i++) {
			char c = vertex.charAt(i);
			if (c == '(') {
				parens++;
			} else if (c == ')') {
				parens--;
			} else if (c == '{') {
				if (depth == 0) {
					String head = vertex.substring(stmtStart, i).trim();
					if (head.endsWith(")")) {
						return stmtStart;
					}
				}
				depth++;
			} else if (c == '}') {
				depth--;
				if (depth == 0) {
					stmtStart = i + 1;
				}
			} else if (c == ';' && depth == 0 && parens == 0) {
				stmtStart = i + 1;
			}
		}
		return afterHeader;
	}

	private static final Pattern TEX_LOD_CALL = Pattern.compile(
		"\\b(textureLod|textureLodOffset|textureProjLod|textureProjLodOffset|textureGrad|textureGradOffset|textureProjGrad|textureProjGradOffset|texture|textureProj|textureOffset|texelFetch|texelFetchOffset)\\s*\\(");
	private static final Pattern TEX_IMPLICIT_CALL = Pattern.compile(
		"\\b(texture|textureProj|textureOffset|textureProjOffset)\\s*\\(");
	private static final Pattern HELPER_SAMPLER_FN = Pattern.compile(
		"\\b(?:void|float|int|uint|bool|[iub]?vec[234]|mat[234](?:x[234])?)\\s+(\\w+)\\s*\\(([^)]*\\bsampler2D\\b[^)]*)\\)\\s*\\{");

	// Sets bit 1 << idx for colortex samplers read with non-zero explicit LOD/bias or gradients (including 1-hop helpers).
	static int scanTextureLodMipmapMask(final String src) {
		if (src == null || (!src.contains("texture") && !src.contains("texelFetch"))) {
			return 0;
		}
		int mask = 0;
		Set<String> mipParamNames = null;
		Matcher m = TEX_LOD_CALL.matcher(src);
		while (m.find()) {
			String fn = m.group(1);
			int open = m.end() - 1;
			int close = GlslTranslator.matchParen(src, open);
			if (close < 0) {
				continue;
			}
			List<String> args = GlslTranslator.splitTopLevel(src.substring(open + 1, close), ',');
			if (args.size() < 2) {
				continue;
			}
			boolean needsMip;
			if (fn.startsWith("textureGrad") || fn.startsWith("textureProjGrad")) {
				needsMip = true;
			} else if (fn.equals("textureOffset")) {
				// textureOffset(s, P, offset [, bias])
				needsMip = args.size() >= 4 && !isLiteralZero(args.get(3));
			} else {
				needsMip = args.size() >= 3 && !isLiteralZero(args.get(2));
			}
			if (!needsMip) {
				continue;
			}
			String samplerArg = args.get(0).trim();
			int idx = ShaderPack.colorTargetIndex(samplerArg);
			if (idx >= 0) {
				mask |= 1 << idx;
			} else if (isPlainIdent(samplerArg)) {
				if (mipParamNames == null) {
					mipParamNames = new HashSet<>();
				}
				mipParamNames.add(samplerArg);
			}
		}
		if (mipParamNames != null) {
			mask |= propagateSamplerHelperCalls(src, mipParamNames);
		}
		return mask;
	}

	// When skipUnitScreenUv is true, ignores 1:1 screen UV reads (LOD 0) to avoid redundant mipmap generation.
	static int scanImplicitMipSampleMask(final String src, final boolean skipUnitScreenUv) {
		if (src == null || !src.contains("texture")) {
			return 0;
		}
		int mask = 0;
		Set<String> paramNames = null;
		Matcher m = TEX_IMPLICIT_CALL.matcher(src);
		while (m.find()) {
			String fn = m.group(1);
			int open = m.end() - 1;
			int close = GlslTranslator.matchParen(src, open);
			if (close < 0) {
				continue;
			}
			List<String> args = GlslTranslator.splitTopLevel(src.substring(open + 1, close), ',');
			if (args.size() < 2) {
				continue;
			}
			if (skipUnitScreenUv && (fn.equals("texture") || fn.equals("textureOffset")) && isSimpleUnitScreenUv(args.get(1))) {
				continue;
			}
			String samplerArg = args.get(0).trim();
			int idx = ShaderPack.colorTargetIndex(samplerArg);
			if (idx >= 0) {
				mask |= 1 << idx;
			} else if (isPlainIdent(samplerArg)) {
				if (paramNames == null) {
					paramNames = new HashSet<>();
				}
				paramNames.add(samplerArg);
			}
		}
		if (paramNames != null) {
			mask |= propagateSamplerHelperCalls(src, paramNames);
		}
		return mask;
	}

	private static boolean isSimpleUnitScreenUv(final String raw) {
		String s = raw.trim();
		while (s.length() >= 2 && s.charAt(0) == '(' && s.charAt(s.length() - 1) == ')'
			&& GlslTranslator.matchParen(s, 0) == s.length() - 1) {
			s = s.substring(1, s.length() - 1).trim();
		}
		return s.equals("texcoord") || s.equals("texCoord") || s.equals("uv") || s.equals("vTexCoord")
			|| s.equals("v_texcoord") || s.equals("iris_TexCoord0.xy") || s.equals("iris_TexCoord0.st")
			|| s.equals("texcoord.xy") || s.equals("texcoord.st") || s.equals("texCoord.xy") || s.equals("texCoord.st");
	}

	private static int propagateSamplerHelperCalls(final String src, final Set<String> paramNames) {
		if (!src.contains("sampler2D")) {
			return 0;
		}
		int mask = 0;
		Matcher hm = HELPER_SAMPLER_FN.matcher(src);
		while (hm.find()) {
			String helperName = hm.group(1);
			List<String> params = GlslTranslator.splitTopLevel(hm.group(2), ',');
			for (int pi = 0; pi < params.size(); pi++) {
				String pt = params.get(pi).trim();
				if (!pt.contains("sampler2D")) {
					continue;
				}
				String[] toks = pt.split("\\s+");
				String pname = toks.length > 0 ? toks[toks.length - 1] : "";
				if (!paramNames.contains(pname)) {
					continue;
				}
				int from = 0;
				while ((from = src.indexOf(helperName, from)) >= 0) {
					boolean leftOk = from == 0 || !GlslPreprocessor.isIdentPart(src.charAt(from - 1));
					int after = from + helperName.length();
					if (leftOk && (after >= src.length() || !GlslPreprocessor.isIdentPart(src.charAt(after)))) {
						int k = after;
						while (k < src.length() && src.charAt(k) <= ' ') {
							k++;
						}
						if (k < src.length() && src.charAt(k) == '(' && from != hm.start(1)) {
							int close = GlslTranslator.matchParen(src, k);
							if (close > k) {
								List<String> callArgs = GlslTranslator.splitTopLevel(src.substring(k + 1, close), ',');
								if (pi < callArgs.size()) {
									int idx = ShaderPack.colorTargetIndex(callArgs.get(pi).trim());
									if (idx >= 0) {
										mask |= 1 << idx;
									}
								}
							}
						}
					}
					from = after;
				}
			}
		}
		return mask;
	}

	private static boolean isPlainIdent(final String s) {
		if (s.isEmpty() || !GlslPreprocessor.isIdentStart(s.charAt(0))) {
			return false;
		}
		for (int i = 1; i < s.length(); i++) {
			if (!GlslPreprocessor.isIdentPart(s.charAt(i))) {
				return false;
			}
		}
		return true;
	}

	private static boolean isLiteralZero(final String raw) {
		String s = raw.trim();
		while (s.length() >= 2 && s.charAt(0) == '(' && s.charAt(s.length() - 1) == ')') {
			s = s.substring(1, s.length() - 1).trim();
		}
		if (s.isEmpty()) {
			return false;
		}
		if (s.endsWith("f") || s.endsWith("F")) {
			s = s.substring(0, s.length() - 1).trim();
		}
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (!((c >= '0' && c <= '9') || c == '.' || c == '+' || c == '-' || c == 'e' || c == 'E')) {
				return false;
			}
		}
		try {
			return Float.parseFloat(s) == 0.0F;
		} catch (NumberFormatException e) {
			return false;
		}
	}
}
