// NV12 YUV (BT.709 limited-range) -> RGB conversion shader for wgpu viewport rendering.
// Uses `fs_main` when targeting a non-sRGB swapchain (e.g. Bgra8Unorm) and
// `fs_main_linear` when only an sRGB swapchain is available (avoids double-gamma washout).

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

fn yuv_to_srgb(uv_coord: vec2<f32>) -> vec3<f32> {
    let y = textureSample(tex_y, tex_sampler, uv_coord).r;
    // Exact 128/255 chroma bias avoids subtle green tint on neutral greys.
    let uv = textureSample(tex_uv, tex_sampler, uv_coord).rg - vec2<f32>(0.5019608, 0.5019608);

    // BT.709 limited-range [16..235] Y, [16..240] CbCr -> sRGB [0..1]
    let y_adj = max(y - 0.0627451, 0.0) * 1.1643836;
    let r = y_adj + 1.79274 * uv.y;
    let g = y_adj - 0.21325 * uv.x - 0.53291 * uv.y;
    let b = y_adj + 2.11240 * uv.x;

    return clamp(vec3<f32>(r, g, b), vec3<f32>(0.0), vec3<f32>(1.0));
}

fn srgb_to_linear_chan(c: f32) -> f32 {
    if (c <= 0.04045) {
        return c / 12.92;
    }
    return pow((c + 0.055) / 1.055, 2.4);
}

@fragment
fn fs_main(in: VertexOutput) -> @location(0) vec4<f32> {
    return vec4<f32>(yuv_to_srgb(in.uv), 1.0);
}

@fragment
fn fs_main_linear(in: VertexOutput) -> @location(0) vec4<f32> {
    let srgb = yuv_to_srgb(in.uv);
    let linear = vec3<f32>(
        srgb_to_linear_chan(srgb.r),
        srgb_to_linear_chan(srgb.g),
        srgb_to_linear_chan(srgb.b),
    );
    return vec4<f32>(linear, 1.0);
}
