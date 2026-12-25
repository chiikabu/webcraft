// minecraft-web
//! GLSL to WGSL for the WebGPU back end, through naga.
//!
//! Two inputs: one stage of Vulkan-flavoured GLSL 450 (what scripts/webgpu_generate_wgsl.py
//! makes of the vanilla shaders), or a shader pack program as the engine's GLSL translator
//! leaves it (a GLSL ES 3.00 vertex and fragment stage, see [`adapt`]).

pub mod adapt;
mod component_args;

use std::collections::HashSet;
use std::fmt::Write;

use naga::back::wgsl;
use naga::front::glsl::{Frontend, Options};
use naga::valid::{Capabilities, ModuleInfo, ValidationFlags, Validator};
use naga::ShaderStage;

/// WebGPU minimum guaranteed `maxSamplersPerShaderStage`.
pub const MAX_SAMPLERS_PER_STAGE: usize = 16;

fn line_at(source: &str, at: usize) -> (usize, &str) {
    let at = at.min(source.len());
    let line = source[..at].matches('\n').count() + 1;
    let start = source[..at].rfind('\n').map_or(0, |i| i + 1);
    let end = source[at..].find('\n').map_or(source.len(), |i| at + i);
    (line, source[start..end].trim())
}

fn shorten(text: &str) -> String {
    if text.len() <= 200 {
        return text.to_string();
    }
    let mut end = 200;
    while !text.is_char_boundary(end) {
        end -= 1;
    }
    format!("{}...", &text[..end])
}

fn parse(source: &str, stage: ShaderStage, what: &str) -> Result<naga::Module, String> {
    Frontend::default().parse(&Options::from(stage), source).map_err(|e| {
        let mut message = String::new();
        for (i, err) in e.errors.iter().enumerate() {
            if i == 6 {
                write!(message, "{what}: and {} more\n", e.errors.len() - i).unwrap();
                break;
            }
            let at = err.meta.to_range().map_or(0, |r| r.start);
            let (line, text) = line_at(source, at);
            write!(message, "{what}:{line}: {} | {}\n", err.kind, shorten(text)).unwrap();
        }
        message.trim_end().to_string()
    })
}

/// Safety pass for vertex-stage modules: convert any remaining implicit-derivative sample levels
/// (`SampleLevel::Auto` or `SampleLevel::Bias`) to `SampleLevel::Zero`, since WGSL forbids
/// implicit derivatives in the vertex stage.
fn clamp_vertex_sample_levels(module: &mut naga::Module) {
    use naga::{Expression, SampleLevel};
    let clamp_fn = |func: &mut naga::Function| {
        for (_, expr) in func.expressions.iter_mut() {
            if let Expression::ImageSample { ref mut level, .. } = *expr {
                if matches!(*level, SampleLevel::Auto | SampleLevel::Bias(_)) {
                    *level = SampleLevel::Zero;
                }
            }
        }
    };
    for (_, func) in module.functions.iter_mut() {
        clamp_fn(func);
    }
    for ep in &mut module.entry_points {
        if ep.stage == ShaderStage::Vertex {
            clamp_fn(&mut ep.function);
        }
    }
}

fn validate(module: &naga::Module, source: &str, what: &str) -> Result<ModuleInfo, String> {
    // Whether implicit derivatives sit in uniform control flow is left to the browser's WGSL
    // compiler, which the modules tell not to refuse it (GLSL has no such rule).
    let flags = ValidationFlags::all() - ValidationFlags::CONTROL_FLOW_UNIFORMITY;
    Validator::new(flags, Capabilities::all()).validate(module).map_err(|e| {
        let at = e.spans().next().and_then(|(span, _)| span.to_range()).map_or(0, |r| r.start);
        let (line, text) = line_at(source, at);
        let inner = e.into_inner();
        let mut message = inner.to_string();
        let mut cause = std::error::Error::source(&inner);
        while let Some(c) = cause {
            write!(message, ": {c}").unwrap();
            cause = c.source();
        }
        format!("{what}:{line}: {message} | {}", shorten(text))
    })
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct UboLayout {
    span: u32,
    member_offsets: Vec<u32>,
}

/// Read exact member byte offsets and struct span for `mcw_Uniforms` (group 0, binding 0)
/// directly from Naga's validated IR so host uniform uploads never drift from emitted WGSL.
fn extract_ubo_layout(module: &naga::Module) -> Option<UboLayout> {
    use naga::{AddressSpace, ResourceBinding, TypeInner};
    for (_, var) in module.global_variables.iter() {
        if var.space == AddressSpace::Uniform
            && var.binding == Some(ResourceBinding { group: 0, binding: adapt::UNIFORM_BINDING })
        {
            if let TypeInner::Struct { ref members, span } = module.types[var.ty].inner {
                let member_offsets = members.iter().map(|m| m.offset).collect();
                return Some(UboLayout { span, member_offsets });
            }
        }
    }
    None
}

/// What a module binds in group 0.
#[derive(Clone, Debug)]
pub struct Bound {
    pub binding: u32,
    /// `uniform`, `storage`, `sampler`, `sampler:comparison` or `texture:<sample type>:<view dimension>`.
    pub kind: String,
}

pub struct Stage {
    pub wgsl: String,
    pub bindings: Vec<Bound>,
    /// The locations of the entry point's inputs.
    pub inputs: Vec<u32>,
    /// The locations of the entry point's outputs.
    pub outputs: Vec<u32>,
}

fn bindings(module: &naga::Module) -> Vec<Bound> {
    use naga::{AddressSpace, ImageClass, ImageDimension, ScalarKind, TypeInner};
    let mut out = Vec::new();
    for (_, var) in module.global_variables.iter() {
        let Some(binding) = &var.binding else { continue };
        let kind = match module.types[var.ty].inner {
            TypeInner::Image { dim, arrayed, class } => {
                let dim = match (dim, arrayed) {
                    (ImageDimension::D1, _) => "1d",
                    (ImageDimension::D2, false) => "2d",
                    (ImageDimension::D2, true) => "2d-array",
                    (ImageDimension::D3, _) => "3d",
                    (ImageDimension::Cube, false) => "cube",
                    (ImageDimension::Cube, true) => "cube-array",
                };
                let sample = match class {
                    ImageClass::Sampled { kind: ScalarKind::Sint, .. } => "sint",
                    ImageClass::Sampled { kind: ScalarKind::Uint, .. } => "uint",
                    ImageClass::Sampled { .. } => "float",
                    ImageClass::Depth { .. } => "depth",
                    _ => "storage",
                };
                format!("texture:{sample}:{dim}")
            }
            TypeInner::Sampler { comparison: true } => "sampler:comparison".to_string(),
            TypeInner::Sampler { comparison: false } => "sampler".to_string(),
            _ => match var.space {
                AddressSpace::Uniform => "uniform".to_string(),
                AddressSpace::Storage { .. } => "storage".to_string(),
                _ => "other".to_string(),
            },
        };
        out.push(Bound { binding: binding.binding, kind });
    }
    out.sort_by_key(|b| b.binding);
    out
}

fn locations(module: &naga::Module) -> (Vec<u32>, Vec<u32>) {
    use naga::{Binding, TypeInner};
    let mut inputs = Vec::new();
    let mut outputs = Vec::new();
    let Some(entry) = module.entry_points.first() else { return (inputs, outputs) };
    for arg in &entry.function.arguments {
        if let Some(Binding::Location { location, .. }) = arg.binding {
            inputs.push(location);
        }
    }
    if let Some(result) = &entry.function.result {
        if let Some(Binding::Location { location, .. }) = result.binding {
            outputs.push(location);
        }
        if let TypeInner::Struct { members, .. } = &module.types[result.ty].inner {
            for m in members {
                if let Some(Binding::Location { location, .. }) = m.binding {
                    outputs.push(location);
                }
            }
        }
    }
    inputs.sort_unstable();
    outputs.sort_unstable();
    (inputs, outputs)
}

fn finish_inner(mut module: naga::Module, source: &str, what: &str, compact: bool) -> Result<(Stage, Option<UboLayout>), String> {
    let mut info = validate(&module, source, what)?;
    let ubo = extract_ubo_layout(&module);
    if compact {
        component_args::lower(&mut module, &info);
        naga::compact::compact(&mut module, naga::compact::KeepUnused::No);
        info = validate(&module, source, what)?;
    }
    let stage_bindings = bindings(&module);
    if compact {
        let active_samplers = stage_bindings
            .iter()
            .filter(|b| b.kind == "sampler" || b.kind == "sampler:comparison")
            .count();
        if active_samplers > MAX_SAMPLERS_PER_STAGE {
            return Err(format!(
                "{what}: uses {active_samplers} active sampler bindings, exceeding WebGPU maxSamplersPerShaderStage ({MAX_SAMPLERS_PER_STAGE})"
            ));
        }
    }
    let wgsl = wgsl::write_string(&module, &info, wgsl::WriterFlags::empty()).map_err(|e| format!("{what}: writing WGSL: {e}"))?;
    let (inputs, outputs) = locations(&module);
    Ok((Stage { wgsl, bindings: stage_bindings, inputs, outputs }, ubo))
}

/// One stage of GLSL 450 as naga reads it, to WGSL. Nothing is removed: the module keeps every
/// binding the source declares.
pub fn glsl450_to_wgsl(source: &str, stage: ShaderStage) -> Result<Stage, String> {
    let what = if stage == ShaderStage::Vertex { "vertex" } else { "fragment" };
    let (mut translated, _) = finish_inner(parse(source, stage, what)?, source, what, false)?;
    if stage == ShaderStage::Fragment {
        translated.wgsl.insert_str(0, DIRECTIVES);
    }
    Ok(translated)
}

pub struct Program {
    pub vertex: Stage,
    pub fragment: Stage,
    pub adapted: adapt::Adapted,
}

/// A browser's WGSL compiler refuses an implicit derivative in non-uniform control flow, which
/// GLSL allows and shader packs do all the time.
const DIRECTIVES: &str = "diagnostic(off, derivative_uniformity);\n";

/// A shader pack program (GLSL ES 3.00 from the engine's translator) to two WGSL modules and
/// what they need from the host.
pub fn program_to_wgsl(vertex: &str, fragment: &str) -> Result<Program, String> {
    let mut adapted = adapt::adapt(vertex, fragment)?;
    let mut vs_mod = parse(&adapted.vertex, ShaderStage::Vertex, "vertex")?;
    clamp_vertex_sample_levels(&mut vs_mod);
    let (mut vs, vs_ubo) = finish_inner(vs_mod, &adapted.vertex, "vertex", true)?;
    let fs_mod = parse(&adapted.fragment, ShaderStage::Fragment, "fragment")?;
    let (mut fs, fs_ubo) = finish_inner(fs_mod, &adapted.fragment, "fragment", true)?;

    // Synchronize exact UBO member offsets and span from Naga's validated mcw_Uniforms struct.
    if !adapted.uniforms.is_empty() {
        let ubo_active = vs.bindings.iter().any(|b| b.binding == adapt::UNIFORM_BINDING)
            || fs.bindings.iter().any(|b| b.binding == adapt::UNIFORM_BINDING);
        if !ubo_active {
            adapted.uniforms.clear();
            adapted.uniform_size = 0;
        } else {
            if let (Some(ref vl), Some(ref fl)) = (&vs_ubo, &fs_ubo) {
                if vl != fl {
                    return Err("internal error: vertex and fragment mcw_Uniforms layouts diverged".into());
                }
            }
            if let Some(layout) = vs_ubo.or(fs_ubo) {
                if layout.member_offsets.len() != adapted.uniforms.len() {
                    return Err(format!(
                        "internal error: mcw_Uniforms member count mismatch ({} vs {})",
                        layout.member_offsets.len(),
                        adapted.uniforms.len()
                    ));
                }
                for (u, &offset) in adapted.uniforms.iter_mut().zip(&layout.member_offsets) {
                    u.offset = offset;
                }
                adapted.uniform_size = layout.span;
            }
        }
    }

    vs.wgsl.insert_str(0, DIRECTIVES);
    fs.wgsl.insert_str(0, DIRECTIVES);
    Ok(Program { vertex: vs, fragment: fs, adapted })
}

fn sampler_kind(ty: &str) -> &'static str {
    match ty {
        "sampler2D" => "2d",
        "sampler2DShadow" => "2d_shadow",
        "isampler2D" => "2d_int",
        "usampler2D" => "2d_uint",
        "sampler3D" => "3d",
        "isampler3D" => "3d_int",
        "usampler3D" => "3d_uint",
        "samplerCube" => "cube",
        "samplerCubeShadow" => "cube_shadow",
        "isamplerCube" => "cube_int",
        "usamplerCube" => "cube_uint",
        "sampler2DArray" => "2d_array",
        "sampler2DArrayShadow" => "2d_array_shadow",
        "isampler2DArray" => "2d_array_int",
        "usampler2DArray" => "2d_array_uint",
        _ => "2d",
    }
}

fn json_string(out: &mut String, text: &str) {
    out.push('"');
    for c in text.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => write!(out, "\\u{:04x}", c as u32).unwrap(),
            c => out.push(c),
        }
    }
    out.push('"');
}

fn json_error(message: &str) -> String {
    let mut out = String::from("{\"ok\":false,\"error\":");
    json_string(&mut out, message);
    out.push('}');
    out
}

fn json_stage_meta(out: &mut String, stage: &Stage, include_wgsl: bool) {
    out.push('{');
    if include_wgsl {
        out.push_str("\"wgsl\":");
        json_string(out, &stage.wgsl);
        out.push(',');
    }
    out.push_str("\"bindings\":[");
    for (i, b) in stage.bindings.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        write!(out, "[{},", b.binding).unwrap();
        json_string(out, &b.kind);
        out.push(']');
    }
    write!(out, "],\"inputs\":{:?},\"outputs\":{:?}}}", stage.inputs, stage.outputs).unwrap();
}

/// [`glsl450_to_wgsl`] as JSON: `{ok, stage: {wgsl, bindings, inputs, outputs}}` or `{ok: false, error}`.
pub fn glsl450_to_json(source: &str, stage: ShaderStage) -> String {
    match glsl450_to_wgsl(source, stage) {
        Ok(s) => {
            let mut out = String::from("{\"ok\":true,\"stage\":");
            json_stage_meta(&mut out, &s, true);
            out.push('}');
            out
        }
        Err(e) => json_error(&e),
    }
}

/// [`program_to_wgsl`] as JSON:
/// `{ok, vertWgsl, fragWgsl, uboSize, blocks, uniforms, samplers, attributes, outputs, vertex, fragment}`
/// or `{ok: false, error}`.
pub fn program_to_json(vertex: &str, fragment: &str) -> String {
    let p = match program_to_wgsl(vertex, fragment) {
        Ok(p) => p,
        Err(e) => return json_error(&e),
    };
    let active_bindings: HashSet<u32> = p
        .vertex
        .bindings
        .iter()
        .chain(p.fragment.bindings.iter())
        .map(|b| b.binding)
        .collect();

    let mut out = String::with_capacity(p.vertex.wgsl.len() + p.fragment.wgsl.len() + 2048);
    out.push_str("{\"ok\":true,\"vertWgsl\":");
    json_string(&mut out, &p.vertex.wgsl);
    out.push_str(",\"fragWgsl\":");
    json_string(&mut out, &p.fragment.wgsl);

    write!(out, ",\"uboSize\":{},\"blocks\":[", p.adapted.uniform_size).unwrap();
    let mut first = true;
    for (name, binding) in &p.adapted.blocks {
        if !active_bindings.contains(binding) {
            continue;
        }
        if !first {
            out.push(',');
        }
        first = false;
        out.push_str("{\"name\":");
        json_string(&mut out, name);
        write!(out, ",\"binding\":{binding}}}").unwrap();
    }

    out.push_str("],\"uniforms\":[");
    for (i, u) in p.adapted.uniforms.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        out.push_str("{\"name\":");
        json_string(&mut out, &u.name);
        write!(out, ",\"offset\":{},\"type\":", u.offset).unwrap();
        json_string(&mut out, &u.ty);
        if u.count > 0 {
            write!(out, ",\"count\":{}", u.count).unwrap();
        }
        out.push('}');
    }

    out.push_str("],\"samplers\":[");
    let mut first = true;
    for s in &p.adapted.samplers {
        let tex_binding = s.binding;
        let samp_binding = s.binding + 1;
        let has_tex = active_bindings.contains(&tex_binding);
        let has_samp = active_bindings.contains(&samp_binding);
        if !has_tex && !has_samp {
            continue;
        }
        if !first {
            out.push(',');
        }
        first = false;
        out.push_str("{\"name\":");
        json_string(&mut out, &s.name);
        write!(out, ",\"texBinding\":{tex_binding},\"sampBinding\":{samp_binding},\"kind\":").unwrap();
        json_string(&mut out, sampler_kind(&s.ty));
        if !has_samp {
            out.push_str(",\"hasSampler\":false");
        }
        out.push('}');
    }

    out.push_str("],\"attributes\":[");
    let mut first = true;
    for a in &p.adapted.attributes {
        if !p.vertex.inputs.contains(&a.location) {
            continue;
        }
        if !first {
            out.push(',');
        }
        first = false;
        out.push_str("{\"name\":");
        json_string(&mut out, &a.name);
        write!(out, ",\"location\":{},\"type\":", a.location).unwrap();
        json_string(&mut out, &a.ty);
        out.push('}');
    }

    out.push_str("],\"outputs\":[");
    let mut first = true;
    for o in &p.adapted.outputs {
        if !p.fragment.outputs.contains(&o.location) {
            continue;
        }
        if !first {
            out.push(',');
        }
        first = false;
        out.push_str("{\"name\":");
        json_string(&mut out, &o.name);
        write!(out, ",\"location\":{},\"type\":", o.location).unwrap();
        json_string(&mut out, &o.ty);
        out.push('}');
    }

    out.push_str("],\"vertex\":");
    json_stage_meta(&mut out, &p.vertex, false);
    out.push_str(",\"fragment\":");
    json_stage_meta(&mut out, &p.fragment, false);
    out.push('}');
    out
}

// The wasm build's interface: plain exports, no generated glue. The page copies UTF-8 into
// memory it gets from `mcw_alloc`, calls `mcw_translate` and reads the JSON it returns: a
// little-endian u32 length, then that many bytes, released with `mcw_free_result`.

/// # Safety
/// For the page's loader only.
#[no_mangle]
pub extern "C" fn mcw_alloc(len: usize) -> *mut u8 {
    let mut v = Vec::<u8>::with_capacity(len.max(1));
    let p = v.as_mut_ptr();
    std::mem::forget(v);
    p
}

/// # Safety
/// `ptr` came from `mcw_alloc(len)`.
#[no_mangle]
pub unsafe extern "C" fn mcw_free(ptr: *mut u8, len: usize) {
    drop(Vec::from_raw_parts(ptr, 0, len.max(1)));
}

/// `kind`: 0 one GLSL 450 vertex stage in `a`, 1 one GLSL 450 fragment stage in `a`, 2 a pack
/// program's vertex stage in `a` and fragment stage in `b`.
///
/// # Safety
/// `a` and `b` point at `a_len` and `b_len` readable bytes.
#[no_mangle]
pub unsafe extern "C" fn mcw_translate(kind: u32, a: *const u8, a_len: usize, b: *const u8, b_len: usize) -> *mut u8 {
    let a = String::from_utf8_lossy(std::slice::from_raw_parts(a, a_len));
    let json = match kind {
        0 => glsl450_to_json(&a, ShaderStage::Vertex),
        1 => glsl450_to_json(&a, ShaderStage::Fragment),
        _ => {
            let b = String::from_utf8_lossy(std::slice::from_raw_parts(b, b_len));
            program_to_json(&a, &b)
        }
    };
    let mut out = Vec::with_capacity(json.len() + 4);
    out.extend_from_slice(&(json.len() as u32).to_le_bytes());
    out.extend_from_slice(json.as_bytes());
    Box::into_raw(out.into_boxed_slice()) as *mut u8
}

/// # Safety
/// `ptr` came from `mcw_translate`.
#[no_mangle]
pub unsafe extern "C" fn mcw_free_result(ptr: *mut u8) {
    let len = u32::from_le_bytes(*(ptr as *const [u8; 4])) as usize + 4;
    drop(Box::from_raw(std::ptr::slice_from_raw_parts_mut(ptr, len)));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn blocks_and_exact_ubo_offsets_and_mat2() {
        let vs = r#"#version 300 es
precision highp float;
layout(std140) uniform iris_Globals { ivec3 iris_CameraBlockPos; float iris_Time; };
layout(std140) uniform iris_ChunkSection { ivec3 iris_ChunkPosition; float iris_ChunkVisibility; };
in vec3 iris_Position;
in vec2 iris_UV0;
uniform float uTime;
uniform bool uFlag;
uniform vec3 uCamPos;
uniform mat2 uRot;
uniform mat4 uMvp;
out vec2 vUv;
void main() {
    vec2 r = uRot * iris_UV0;
    vUv = uFlag ? r : iris_UV0;
    gl_Position = uMvp * vec4(iris_Position + uCamPos + vec3(iris_ChunkPosition) + vec3(iris_CameraBlockPos) + vec3(uTime), 1.0);
}
"#;
        let fs = r#"#version 300 es
precision highp float;
in vec2 vUv;
uniform sampler2D colortex0;
uniform sampler2DShadow shadowtex0;
uniform isampler2D gauxInt;
uniform usampler2D gauxUint;
uniform sampler3D noise3d;
uniform samplerCube skyCube;
uniform sampler2DArray texArr;
layout(location = 0) out vec4 fragColor;
void main() {
    vec4 c = texture(colortex0, vUv);
    float sh = texture(shadowtex0, vec3(vUv, 0.5));
    ivec4 ci = texelFetch(gauxInt, ivec2(0), 0);
    uvec4 cu = texelFetch(gauxUint, ivec2(0), 0);
    vec4 c3 = texture(noise3d, vec3(vUv, 0.5));
    vec4 cc = texture(skyCube, vec3(vUv, 1.0));
    vec4 ca = texture(texArr, vec3(vUv, 0.0));
    fragColor = c * sh + c3 + cc + ca + vec4(float(ci.x), float(cu.x), 0.0, 1.0);
}
"#;
        let json = program_to_json(vs, fs);
        assert!(json.starts_with("{\"ok\":true,"), "unexpected failure: {json}");
        assert!(json.contains("\"blocks\":[{\"name\":\"iris_Globals\",\"binding\":96},{\"name\":\"iris_ChunkSection\",\"binding\":97}]"), "missing blocks in: {json}");
        assert!(json.contains("\"uboSize\":112"), "unexpected uboSize in: {json}");
        assert!(json.contains("{\"name\":\"uTime\",\"offset\":0,\"type\":\"float\"}"), "uTime offset: {json}");
        assert!(json.contains("{\"name\":\"uFlag\",\"offset\":4,\"type\":\"bool\"}"), "uFlag offset: {json}");
        assert!(json.contains("{\"name\":\"uCamPos\",\"offset\":16,\"type\":\"vec3\"}"), "uCamPos offset: {json}");
        assert!(json.contains("{\"name\":\"uRot\",\"offset\":32,\"type\":\"mat2\"}"), "uRot offset: {json}");
        assert!(json.contains("{\"name\":\"uMvp\",\"offset\":48,\"type\":\"mat4\"}"), "uMvp offset: {json}");
        assert!(json.contains("\"kind\":\"2d\""), "2d kind: {json}");
        assert!(json.contains("\"kind\":\"2d_shadow\""), "2d_shadow kind: {json}");
        assert!(json.contains("\"kind\":\"2d_int\""), "2d_int kind: {json}");
        assert!(json.contains("\"kind\":\"2d_uint\""), "2d_uint kind: {json}");
        assert!(json.contains("\"kind\":\"3d\""), "3d kind: {json}");
        assert!(json.contains("\"kind\":\"cube\""), "cube kind: {json}");
        assert!(json.contains("\"kind\":\"2d_array\""), "2d_array kind: {json}");
        assert!(json.contains("\"vertWgsl\":"), "vertWgsl missing");
        assert!(json.contains("\"fragWgsl\":"), "fragWgsl missing");
    }

    #[test]
    fn vertex_texture_rewritten_to_explicit_lod() {
        let vs = r#"#version 300 es
precision highp float;
in vec3 iris_Position;
in vec2 iris_UV0;
uniform sampler2D gaux3;
uniform sampler2D lightmap;
out vec3 vLight;
vec3 sampleLight(sampler2D lm, vec2 uv) {
    return texture(lm, uv).rgb;
}
void main() {
    float expVal = texture(gaux3, vec2(0.5)).r;
    vec3 lm = sampleLight(lightmap, iris_UV0);
    vec4 off = textureOffset(gaux3, iris_UV0, ivec2(1, 0));
    vLight = lm * expVal + off.rgb;
    gl_Position = vec4(iris_Position, 1.0);
}
"#;
        let fs = r#"#version 300 es
precision highp float;
in vec3 vLight;
layout(location = 0) out vec4 fragColor;
void main() {
    fragColor = vec4(vLight, 1.0);
}
"#;
        let prog = program_to_wgsl(vs, fs).expect("vertex texture should translate");
        assert!(
            prog.vertex.wgsl.contains("textureSampleLevel("),
            "expected textureSampleLevel in vertex WGSL:\n{}",
            prog.vertex.wgsl
        );
        assert!(
            !prog.vertex.wgsl.contains("textureSample("),
            "implicit textureSample forbidden in vertex WGSL:\n{}",
            prog.vertex.wgsl
        );
    }

    #[test]
    fn narrow_fragment_outputs_keep_their_type_inside_the_shader() {
        let vs = "#version 300 es\nvoid main() { gl_Position = vec4(0.0); }";
        let fs = r#"#version 300 es
            layout(location = 0) out vec3 normal;
            layout(location = 1) out uvec2 data;
            layout(location = 2) out float weight;
            layout(location = 3) out vec4 color;
            void main() {
                normal = gl_FragCoord.xyz;
                data = uvec2(3u, 8u);
                weight = dot(normal, normal);
                color = vec4(normal, weight);
                if (weight < 1.0) return;
                normal *= 0.5;
            }"#;
        let prog = program_to_wgsl(vs, fs).expect("narrow outputs should work on RGBA attachments");
        let frag = &prog.adapted.fragment;
        assert!(frag.contains("vec4(normal, 1.0)"));
        assert!(frag.contains("uvec4(data, 0u, 1u)"));
        assert!(frag.contains("vec4(weight, 0.0, 0.0, 1.0)"));
        assert!(frag.contains("out vec4 color;"));
        assert_eq!(prog.fragment.outputs, vec![0, 1, 2, 3]);
        assert_eq!(prog.adapted.outputs[1].ty, "uvec4");
    }

    #[test]
    fn component_arguments_copy_back_before_using_the_return_value() {
        let vs = "#version 300 es\nvoid main() { gl_Position = vec4(0.0); }";
        let fs = r#"#version 300 es
            precision highp float;
            layout(location = 0) out vec4 color;
            float change(inout float gain, out float limit) {
                gain *= 0.5;
                limit = gain + 1.0;
                return limit;
            }
            void main() {
                vec4 value = gl_FragCoord;
                if (value.x > 0.0) {
                    float total = change(value.y, value.z);
                    value.w = total + value.y;
                }
                color = value;
            }"#;
        let program = program_to_wgsl(vs, fs).unwrap();
        let wgsl = &program.fragment.wgsl;
        let call = wgsl.lines().find(|s| s.contains("change(") && !s.contains("fn ")).unwrap();
        assert!(call.contains('&') && !call.contains(".y") && !call.contains(".z"), "{call}");
        let rest = wgsl.split_once(call).unwrap().1;
        assert!(rest.contains(".y = ") && rest.contains(".z = "), "{rest}");
        naga::front::wgsl::parse_str(wgsl).expect("WGSL must accept the emitted pointer arguments");
    }

    #[test]
    fn max_samplers_per_stage_guard() {
        let vs = r#"#version 300 es
precision highp float;
in vec3 iris_Position;
out vec2 vUv;
void main() {
    vUv = iris_Position.xy;
    gl_Position = vec4(iris_Position, 1.0);
}
"#;
        let mut fs = String::from("#version 300 es\nprecision highp float;\nin vec2 vUv;\n");
        for i in 0..17 {
            writeln!(fs, "uniform sampler2D tex{i};").unwrap();
        }
        fs.push_str("layout(location = 0) out vec4 fragColor;\nvoid main() {\n    vec4 acc = vec4(0.0);\n");
        for i in 0..17 {
            writeln!(fs, "    acc += texture(tex{i}, vUv);").unwrap();
        }
        fs.push_str("    fragColor = acc;\n}\n");

        let json = program_to_json(vs, &fs);
        assert!(json.starts_with("{\"ok\":false,\"error\":"), "expected sampler limit error, got: {json}");
        assert!(json.contains("maxSamplersPerShaderStage"), "expected descriptive limit message: {json}");
    }

    #[test]
    fn glsl450_fragment_emits_derivative_uniformity_directive() {
        let fs = r#"#version 450
layout(set = 0, binding = 0) uniform texture2D ShadowMap_texture;
layout(set = 0, binding = 1) uniform sampler ShadowMap_sampler;
layout(location = 0) in vec2 uv;
layout(location = 1) in float ndm;
layout(location = 0) out vec4 fragColor;
void main() {
    float lit = 1.0;
    if (ndm > 0.0) {
        lit = texture(sampler2D(ShadowMap_texture, ShadowMap_sampler), uv).r;
    }
    fragColor = vec4(lit, lit, lit, 1.0);
}
"#;
        let stage = glsl450_to_wgsl(fs, ShaderStage::Fragment)
            .expect("GLSL 450 fragment shader with non-uniform texture() should translate");
        assert!(
            stage.wgsl.starts_with(DIRECTIVES),
            "fragment WGSL must start with derivative_uniformity directive:\n{}",
            stage.wgsl
        );
        naga::front::wgsl::parse_str(&stage.wgsl).expect("emitted WGSL must parse cleanly");
    }
}
