// NV12 YUV -> sRGB conversion shader for zero-copy wgpu viewport rendering.

struct VertexOutput {
    @builtin(position) position: vec4<f32>,
    @location(0) uv: vec2<f32>,
};

@vertex
fn vs_main(@builtin(vertex_index) idx: u32) -> VertexOutput {
    var positions = array<vec2<f32>, 3>(
        vec2<f32>(-1.0, -3.0),
        vec2<f32>(3.0, 1.0),
        vec2<f32>(-1.0, 1.0),
    );
    var uvs = array<vec2<f32>, 3>(
        vec2<f32>(0.0, 2.0),
        vec2<f32>(2.0, 0.0),
        vec2<f32>(0.0, 0.0),
    );
    var out: VertexOutput;
    out.position = vec4<f32>(positions[idx], 0.0, 1.0);
    out.uv = uvs[idx];
    return out;
}

@group(0) @binding(0) var tex_y: texture_2d<f32>;
@group(0) @binding(1) var tex_uv: texture_2d<f32>;
@group(0) @binding(2) var tex_sampler: sampler;

@fragment
fn fs_main(in: VertexOutput) -> @location(0) vec4<f32> {
    let y = textureSample(tex_y, tex_sampler, in.uv).r;
    let uv = textureSample(tex_uv, tex_sampler, in.uv).rg - vec2<f32>(0.5, 0.5);

    // BT.709 limited-to-full approximate conversion
    let y_adj = (y - 0.062745) * 1.16438;
    let r = y_adj + 1.79274 * uv.y;
    let g = y_adj - 0.21325 * uv.x - 0.53291 * uv.y;
    let b = y_adj + 2.11240 * uv.x;

    return vec4<f32>(clamp(vec3<f32>(r, g, b), vec3<f32>(0.0), vec3<f32>(1.0)), 1.0);
}
