#version 450

layout(binding = 0) uniform sampler2D InputTexture;

layout(push_constant) uniform PC {
    vec4 ndc;
    vec2 resolution;
    vec2 srcResolution;
    float curvature;
} pc;

layout(location = 0) in  vec2 fragTexCoord;
layout(location = 0) out vec4 outColor;

#define PI 3.14159265359
#define CA_AMOUNT 1.0025

vec2 applyCurvature(vec2 uv) {
    if (pc.curvature < 0.5) return uv;
    vec2 c = uv * 2.0 - 1.0;
    vec2 offset = c.yx / vec2(5.5, 4.5);
    c += c * offset * offset;
    return c * 0.5 + 0.5;
}

void main() {
    vec2 vUV = applyCurvature(fragTexCoord);
    if (vUV.x < 0.0 || vUV.x > 1.0 || vUV.y < 0.0 || vUV.y > 1.0) {
        outColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }

    vec4 finalColor = texture(InputTexture, vUV);
    finalColor.rgb = vec3(
        texture(InputTexture, (vUV - 0.5) * CA_AMOUNT + 0.5).r,
        finalColor.g,
        texture(InputTexture, (vUV - 0.5) / CA_AMOUNT + 0.5).b
    );

    vec2 srcRes = max(pc.srcResolution, vec2(1.0));
    vec2 outRes = max(pc.resolution, vec2(1.0));
    float targetLines = min(srcRes.y, 320.0);
    float scanPitch = max(floor(outRes.y / targetLines + 0.5), 3.0);
    float scanLines = outRes.y / scanPitch;
    // Bright phosphor center, deep dark inter-scanline gap.
    float wave = 0.5 + 0.5 * cos(vUV.y * scanLines * 2.0 * PI - PI);
    float scan = mix(0.42, 1.14, pow(wave, 0.75));
    outColor = vec4(clamp(finalColor.rgb * scan, 0.0, 1.0), finalColor.a);
}
