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

// Classic CRT-Geom barrel curvature with subtle rounded tube corners.
vec2 geomCurve(vec2 uv) {
    if (pc.curvature < 0.5) return uv;
    vec2 c = uv * 2.0 - 1.0;
    float r2 = dot(c, c);
    c *= 1.0 + 0.14 * r2 + 0.04 * r2 * r2;
    return c * 0.5 + 0.5;
}

float cornerMask(vec2 uv) {
    if (pc.curvature < 0.5) return 1.0;
    vec2 c = min(uv, 1.0 - uv);
    float corner = 0.032;
    vec2 d = max(vec2(corner) - c, vec2(0.0));
    float dist = length(d);
    return 1.0 - smoothstep(corner - 0.004, corner + 0.004, dist);
}

vec3 toLinear(vec3 c) {
    return pow(max(c, vec3(0.0)), vec3(2.4));
}

vec3 toSrgb(vec3 c) {
    return pow(max(c, vec3(0.0)), vec3(1.0 / 2.2));
}

// Classic CRT-Geom luminance-dependent scanline beam weights.
vec3 scanlineWeights(float distance, vec3 color) {
    vec3 wid = 2.0 + 2.0 * pow(clamp(color, 0.0, 1.0), vec3(4.0));
    vec3 weights = vec3(distance / 0.30);
    return 1.4 * exp(-pow(weights * inversesqrt(0.5 * wid), wid)) / (0.6 + 0.2 * wid);
}

vec3 sampleGeomRow(float u, float rowY, float scanLines, float srcX) {
    float y = clamp((rowY + 0.5) / scanLines, 0.5 / scanLines, 1.0 - 0.5 / scanLines);
    float dx = 0.70 / max(srcX, 1.0);
    vec3 c0 = toLinear(texture(InputTexture, vec2(u - dx, y)).rgb);
    vec3 c1 = toLinear(texture(InputTexture, vec2(u,      y)).rgb);
    vec3 c2 = toLinear(texture(InputTexture, vec2(u + dx, y)).rgb);
    return c0 * 0.20 + c1 * 0.60 + c2 * 0.20;
}

void main() {
    vec2 uv = geomCurve(fragTexCoord);
    if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
        outColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }

    vec2 srcRes = max(pc.srcResolution, vec2(1.0));
    vec2 outRes = max(pc.resolution, vec2(1.0));
    float targetLines = min(srcRes.y, 260.0);
    float scanPitch = max(floor(outRes.y / targetLines + 0.5), 3.0);
    float scanLines = outRes.y / scanPitch;

    float scanY = uv.y * scanLines;
    float row0 = floor(scanY - 0.5);
    float row1 = row0 + 1.0;
    float d0 = abs(scanY - (row0 + 0.5));
    float d1 = abs(scanY - (row1 + 0.5));

    vec3 c0 = sampleGeomRow(uv.x, row0, scanLines, srcRes.x);
    vec3 c1 = sampleGeomRow(uv.x, row1, scanLines, srcRes.x);

    vec3 col = c0 * scanlineWeights(d0, c0) + c1 * scanlineWeights(d1, c1);

    // Classic CRT-Geom dotmask scaled for high-DPI screens.
    float pitch = outRes.y >= 1400.0 ? 2.0 : 1.0;
    float m = mod(floor(gl_FragCoord.x / pitch), 2.0);
    vec3 dotMask = mix(vec3(1.0, 0.78, 1.0), vec3(0.78, 1.0, 0.78), m);
    col *= dotMask;

    vec3 glow = toLinear(texture(GlowTexture, uv).rgb);
    col += glow * 0.20;

    col *= cornerMask(uv);
    outColor = vec4(clamp(toSrgb(col * 1.18), 0.0, 1.0), 1.0);
}
