#version 450

layout(set = 0, binding = 0) uniform sampler2D InputTexture;
layout(set = 1, binding = 0) uniform sampler2D GlowTexture;

layout(push_constant) uniform PC {
    vec4 ndc;
    vec2 resolution;
    vec2 srcResolution;
    float curvature;
} pc;

layout(location = 0) in  vec2 fragTexCoord;
layout(location = 0) out vec4 outColor;

vec2 curveUV(vec2 uv) {
    if (pc.curvature < 0.5) return uv;
    vec2 c = uv * 2.0 - 1.0;
    vec2 offset = c.yx / vec2(5.6, 4.4);
    c += c * offset * offset;
    return c * 0.5 + 0.5;
}

vec3 toLinear(vec3 c) {
    return pow(max(c, vec3(0.0)), vec3(2.4));
}

vec3 toSrgb(vec3 c) {
    return pow(max(c, vec3(0.0)), vec3(1.0 / 2.2));
}

// Hyllian-style crisp 4-tap anti-ringing horizontal sample.
vec3 sampleHyllianRow(float u, float rowY, float scanLines, float srcX) {
    float y = clamp((rowY + 0.5) / scanLines, 0.5 / scanLines, 1.0 - 0.5 / scanLines);
    float dx = 0.65 / max(srcX, 1.0);
    vec3 c0 = toLinear(texture(InputTexture, vec2(u - 1.5 * dx, y)).rgb);
    vec3 c1 = toLinear(texture(InputTexture, vec2(u - 0.5 * dx, y)).rgb);
    vec3 c2 = toLinear(texture(InputTexture, vec2(u + 0.5 * dx, y)).rgb);
    vec3 c3 = toLinear(texture(InputTexture, vec2(u + 1.5 * dx, y)).rgb);
    vec3 col = (-0.06 * c0 + 0.56 * c1 + 0.56 * c2 - 0.06 * c3);
    vec3 lo = min(c1, c2);
    vec3 hi = max(c1, c2);
    return clamp(col, lo, hi);
}

// Hyllian luminance-expanded scanline beam.
vec3 hyllianBeam(float d, vec3 col) {
    vec3 lum = clamp(col, 0.0, 1.0);
    vec3 width = mix(vec3(0.22), vec3(0.42), pow(lum, vec3(0.55)));
    vec3 x = clamp(vec3(d) / width, 0.0, 1.0);
    return (1.0 - x * x) * (1.0 - x * x);
}

// Crisp high-DPI magenta/green aperture grille (Hyllian signature bright mask).
vec3 hyllianMask(float fragX, float outH) {
    float pitch = outH >= 1400.0 ? 2.0 : 1.0;
    float p = mod(floor(fragX / pitch), 2.0);
    return (p < 0.5) ? vec3(1.12, 0.86, 1.12) : vec3(0.86, 1.14, 0.86);
}

void main() {
    vec2 uv = curveUV(fragTexCoord);
    if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
        outColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }

    vec2 srcRes = max(pc.srcResolution, vec2(1.0));
    vec2 outRes = max(pc.resolution, vec2(1.0));
    float targetLines = min(srcRes.y, 280.0);
    float scanPitch = max(floor(outRes.y / targetLines + 0.5), 3.0);
    float scanLines = outRes.y / scanPitch;

    float scanY = uv.y * scanLines;
    float row0 = floor(scanY - 0.5);
    float row1 = row0 + 1.0;
    float d0 = abs(scanY - (row0 + 0.5));
    float d1 = abs(scanY - (row1 + 0.5));

    vec3 c0 = sampleHyllianRow(uv.x, row0, scanLines, srcRes.x);
    vec3 c1 = sampleHyllianRow(uv.x, row1, scanLines, srcRes.x);

    vec3 col = c0 * hyllianBeam(d0, c0) + c1 * hyllianBeam(d1, c1);
    col *= hyllianMask(gl_FragCoord.x, outRes.y);

    vec3 glow = toLinear(texture(GlowTexture, uv).rgb);
    col += glow * 0.22;

    if (pc.curvature >= 0.5) {
        vec2 vig = uv * (1.0 - uv);
        float edge = clamp(pow(vig.x * vig.y * 18.0, 0.14), 0.0, 1.0);
        col *= edge;
    }

    outColor = vec4(clamp(toSrgb(col * 1.28), 0.0, 1.0), 1.0);
}
