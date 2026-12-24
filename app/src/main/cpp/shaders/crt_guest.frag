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
    vec2 offset = c.yx / vec2(5.8, 4.6);
    c += c * offset * offset;
    return c * 0.5 + 0.5;
}

vec3 toLinear(vec3 c) {
    return pow(max(c, vec3(0.0)), vec3(2.2));
}

vec3 toSrgb(vec3 c) {
    return pow(max(c, vec3(0.0)), vec3(1.0 / 2.2));
}

vec3 sampleRow(float rowY, float u, float scanLines, float srcX) {
    float y = clamp((rowY + 0.5) / scanLines, 0.5 / scanLines, 1.0 - 0.5 / scanLines);
    float dx = 0.75 / max(srcX, 1.0);
    vec3 c0 = toLinear(texture(InputTexture, vec2(u - dx, y)).rgb);
    vec3 c1 = toLinear(texture(InputTexture, vec2(u,      y)).rgb);
    vec3 c2 = toLinear(texture(InputTexture, vec2(u + dx, y)).rgb);
    return c0 * 0.22 + c1 * 0.56 + c2 * 0.22;
}

// Guest-style luminance-adaptive Gaussian scanline beam weight.
vec3 beamWeight(float dist, vec3 col) {
    vec3 beam = mix(vec3(0.19), vec3(0.38), sqrt(clamp(col, 0.0, 1.0)));
    vec3 d = vec3(dist) / beam;
    return exp(-0.5 * d * d);
}

void main() {
    vec2 uv = curveUV(fragTexCoord);
    if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
        outColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }

    vec2 srcRes = max(pc.srcResolution, vec2(1.0));
    vec2 outRes = max(pc.resolution, vec2(1.0));
    float targetLines = min(srcRes.y, 320.0);
    float scanPitch = max(floor(outRes.y / targetLines + 0.5), 3.0);
    float scanLines = outRes.y / scanPitch;

    float scanY = uv.y * scanLines;
    float row0 = floor(scanY - 0.5);
    float row1 = row0 + 1.0;
    float d0 = abs(scanY - (row0 + 0.5));
    float d1 = abs(scanY - (row1 + 0.5));

    vec3 c0 = sampleRow(row0, uv.x, scanLines, srcRes.x);
    vec3 c1 = sampleRow(row1, uv.x, scanLines, srcRes.x);

    vec3 col = c0 * beamWeight(d0, c0) + c1 * beamWeight(d1, c1);

    // High-DPI aperture grille mask with brightness compensation.
    float pitch = outRes.y >= 1400.0 ? 2.0 : 1.0;
    float triad = mod(floor(gl_FragCoord.x / pitch), 3.0);
    vec3 mask = triad < 0.5 ? vec3(1.16, 0.84, 0.84)
              : triad < 1.5 ? vec3(0.84, 1.16, 0.84)
                            : vec3(0.84, 0.84, 1.16);
    col *= mask;

    vec3 glow = toLinear(texture(GlowTexture, uv).rgb);
    col += glow * 0.18;

    if (pc.curvature >= 0.5) {
        vec2 vigUV = uv * (1.0 - uv);
        float vig = pow(clamp(vigUV.x * vigUV.y * 18.0, 0.0, 1.0), 0.10);
        col *= vig;
    }

    outColor = vec4(toSrgb(clamp(col * 1.24, 0.0, 1.0)), 1.0);
}
