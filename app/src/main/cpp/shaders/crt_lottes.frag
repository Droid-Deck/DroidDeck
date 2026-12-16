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
    vec2 offset = c.yx / vec2(5.4, 4.3);
    c += c * offset * offset;
    return c * 0.5 + 0.5;
}

vec3 toLinear(vec3 c) {
    return pow(max(c, vec3(0.0)), vec3(2.2));
}

vec3 toSrgb(vec3 c) {
    return pow(max(c, vec3(0.0)), vec3(1.0 / 2.2));
}

float gaus(float pos, float scale) {
    return exp2(scale * pos * pos);
}

vec3 sampleHorz(float u, float rowY, float scanLines, float srcX) {
    float y = clamp((rowY + 0.5) / scanLines, 0.5 / scanLines, 1.0 - 0.5 / scanLines);
    float dx = 0.85 / max(srcX, 1.0);
    vec3 a = toLinear(texture(InputTexture, vec2(u - 2.0 * dx, y)).rgb);
    vec3 b = toLinear(texture(InputTexture, vec2(u -       dx, y)).rgb);
    vec3 c = toLinear(texture(InputTexture, vec2(u,            y)).rgb);
    vec3 d = toLinear(texture(InputTexture, vec2(u +       dx, y)).rgb);
    vec3 e = toLinear(texture(InputTexture, vec2(u + 2.0 * dx, y)).rgb);
    return a * 0.07 + b * 0.23 + c * 0.40 + d * 0.23 + e * 0.07;
}

// High-DPI staggered RGB shadow mask (dot-trio delta pattern) in output pixel space.
vec3 shadowMask(vec2 fragPos, float outH) {
    float cell = outH >= 1400.0 ? 2.0 : 1.0;
    vec2 p = floor(fragPos / cell);
    float rowStagger = mod(p.y, 2.0) * 1.5;
    float col = mod(p.x + rowStagger, 3.0);
    vec3 m = vec3(0.68);
    if (col < 1.0)      m.r = 1.24;
    else if (col < 2.0) m.g = 1.24;
    else                m.b = 1.24;
    float slot = (mod(p.y, 2.0) < 1.0) ? 1.0 : 0.86;
    return m * slot;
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
    float row = floor(scanY);
    float dy = (scanY - row) - 0.5;

    float hardScan = -10.5;
    vec3 a = sampleHorz(uv.x, row - 1.0, scanLines, srcRes.x);
    vec3 b = sampleHorz(uv.x, row,       scanLines, srcRes.x);
    vec3 c = sampleHorz(uv.x, row + 1.0, scanLines, srcRes.x);

    float wa = gaus(dy + 1.0, hardScan);
    float wb = gaus(dy,       hardScan);
    float wc = gaus(dy - 1.0, hardScan);

    vec3 col = a * wa + b * wb + c * wc;
    col *= shadowMask(gl_FragCoord.xy, outRes.y);

    vec3 glow = toLinear(texture(GlowTexture, uv).rgb);
    col += glow * 0.24;

    if (pc.curvature >= 0.5) {
        vec2 vig = uv * (1.0 - uv);
        float edge = clamp(pow(vig.x * vig.y * 18.0, 0.16), 0.0, 1.0);
        col *= edge;
    }

    outColor = vec4(clamp(toSrgb(col * 1.28), 0.0, 1.0), 1.0);
}
