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

#define PI 3.14159265359

vec2 curveUV(vec2 uv) {
    if (pc.curvature < 0.5) return uv;
    vec2 c = uv * 2.0 - 1.0;
    vec2 offset = c.yx / vec2(5.2, 4.2);
    c += c * offset * offset;
    return c * 0.5 + 0.5;
}

vec3 toLinear(vec3 c) {
    return pow(max(c, vec3(0.0)), vec3(2.2));
}

vec3 toSrgb(vec3 c) {
    return pow(max(c, vec3(0.0)), vec3(1.0 / 2.2));
}

void main() {
    vec2 uv = curveUV(fragTexCoord);
    if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
        outColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }

    vec2 srcRes = max(pc.srcResolution, vec2(1.0));
    vec2 outRes = max(pc.resolution, vec2(1.0));
    float dx = 0.65 / min(srcRes.x, 640.0);

    vec3 sharp;
    sharp.r = texture(InputTexture, vec2(uv.x + dx, uv.y)).r;
    sharp.g = texture(InputTexture, uv).g;
    sharp.b = texture(InputTexture, vec2(uv.x - dx, uv.y)).b;
    vec3 col = toLinear(sharp);

    vec3 glow = toLinear(texture(GlowTexture, uv).rgb);

    // Classic ~280-line consumer CRT scanlines snapped to an integer physical pixel pitch (zero Moiré).
    float targetLines = min(srcRes.y, 280.0);
    float scanPitch = max(floor(outRes.y / targetLines + 0.5), 3.0);
    float scanLines = outRes.y / scanPitch;
    float wave = 0.5 + 0.5 * cos(uv.y * scanLines * 2.0 * PI - PI);
    float luma = dot(col, vec3(0.2126, 0.7152, 0.0722));
    float scanDepth = mix(0.80, 0.42, clamp(luma, 0.0, 1.0));
    col *= mix(1.0 - scanDepth, 1.24, pow(wave, 0.8));

    // High-DPI aperture grille locked to physical display pixels.
    float pitch = outRes.y >= 1400.0 ? 2.0 : 1.0;
    float triad = mod(floor(gl_FragCoord.x / pitch), 3.0);
    vec3 mask = triad < 0.5 ? vec3(1.10, 0.90, 0.90)
              : triad < 1.5 ? vec3(0.90, 1.10, 0.90)
                            : vec3(0.90, 0.90, 1.10);
    col *= mask;

    // Warm halation bloom from the shared blur target.
    col += glow * 0.28;

    if (pc.curvature >= 0.5) {
        vec2 vigUV = uv * (1.0 - uv);
        float vig = pow(clamp(vigUV.x * vigUV.y * 16.0, 0.0, 1.0), 0.14);
        col *= vig;
    }

    outColor = vec4(toSrgb(clamp(col, 0.0, 1.0)), 1.0);
}
