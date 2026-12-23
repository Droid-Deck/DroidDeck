#version 450

layout(binding = 0) uniform sampler2D InputTexture;

layout(push_constant) uniform PC {
    vec4  ndc;
    vec2  resolution;
    vec2  srcResolution;
    float curvature;
} pc;

layout(location = 0) in  vec2 fragTexCoord;
layout(location = 0) out vec4 outColor;

#define PI 3.14159265359
#define SCANLINE_INTENSITY 0.35
#define CHROMA_OFFSET 0.005
#define BLUR_RADIUS 0.002
#define WARP_AMOUNT 0.01
#define SCANLINE_DARKEN 0.5

vec3 applyNTSC(vec2 uv) {
    return vec3(
        texture(InputTexture, uv + vec2(CHROMA_OFFSET, 0.0)).r,
        texture(InputTexture, uv + vec2(0.0, BLUR_RADIUS)).g,
        texture(InputTexture, uv - vec2(CHROMA_OFFSET, 0.0)).b
    );
}

vec3 applyScanlines(vec2 uv, vec3 col) {
    float srcH = max(pc.srcResolution.y, 1.0);
    float outH = max(pc.resolution.y, 1.0);
    float scanLines = min(srcH, max(outH / 3.0, 1.0));
    float scanline = abs(cos(uv.y * scanLines * PI)) * SCANLINE_INTENSITY;
    col *= 1.0 - (scanline * SCANLINE_DARKEN);
    return col;
}

vec2 applyWarp(vec2 uv) {
    uv = uv * 2.0 - 1.0;
    float r = sqrt(uv.x * uv.x + uv.y * uv.y);
    uv += uv * (r * r) * WARP_AMOUNT;
    return uv * 0.5 + 0.5;
}

void main() {
    vec2 warpedUV = applyWarp(fragTexCoord);
    vec3 centerColor = texture(InputTexture, warpedUV).rgb;
    vec3 ntscColor = applyNTSC(warpedUV);
    vec3 scanlineColor = applyScanlines(warpedUV, centerColor);
    vec3 finalColor = mix(ntscColor, scanlineColor, 0.7);
    outColor = vec4(finalColor, 1.0);
}
