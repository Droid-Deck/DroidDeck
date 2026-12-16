#version 450

layout(set = 0, binding = 0) uniform sampler2D InputTexture;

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
    vec2 offset = c.yx / vec2(7.0, 5.5);
    c += c * offset * offset;
    return c * 0.5 + 0.5;
}

void main() {
    vec2 uv = curveUV(fragTexCoord);
    if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
        outColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }

    vec2 srcRes = max(pc.srcResolution, vec2(1.0));
    vec2 outRes = max(pc.resolution, vec2(1.0));

    // Aspect-preserving retro handheld LCD grid snapped to an exact multiple-of-3 physical pixel pitch.
    float targetY = min(srcRes.y, 320.0);
    float cellPitch = max(floor(outRes.y / targetY / 3.0 + 0.5) * 3.0, 3.0);
    vec2 gridRes = outRes / cellPitch;

    vec3 col = texture(InputTexture, uv).rgb;

    vec2 gridPos = uv * gridRes;
    vec2 f = fract(gridPos);
    vec2 fw = max(fwidth(gridPos), vec2(1.0) / outRes);

    // Crisp anti-aliased inter-pixel LCD gridlines.
    vec2 border = min(f, 1.0 - f);
    float lineWidth = 0.10;
    vec2 aa = smoothstep(vec2(lineWidth) - fw * 0.6, vec2(lineWidth) + fw * 0.6, border);
    float grid = mix(0.58, 1.0, aa.x * aa.y);

    // RGB subpixel vertical stripes inside each LCD cell.
    vec3 subMask = vec3(0.84);
    if (f.x < 0.3333)      subMask.r = 1.18;
    else if (f.x < 0.6667) subMask.g = 1.18;
    else                   subMask.b = 1.18;

    col = col * grid * mix(vec3(1.0), subMask, 0.65) * 1.18;

    if (pc.curvature >= 0.5) {
        vec2 vig = uv * (1.0 - uv);
        float edge = clamp(pow(vig.x * vig.y * 22.0, 0.12), 0.0, 1.0);
        col *= edge;
    }

    outColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
