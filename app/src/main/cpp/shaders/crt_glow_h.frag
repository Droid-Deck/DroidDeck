#version 450

layout(set = 0, binding = 0) uniform sampler2D InputTexture;

layout(push_constant) uniform PC {
    vec4 ndc;
    vec2 resolution;
    float extra;
    float pad;
} pc;

layout(location = 0) in  vec2 fragTexCoord;
layout(location = 0) out vec4 outColor;

vec3 toLinear(vec3 c) {
    return pow(max(c, vec3(0.0)), vec3(2.2));
}

void main() {
    vec2 px = vec2(1.0 / max(pc.resolution.x, 1.0), 0.0);
    vec3 sum = toLinear(texture(InputTexture, fragTexCoord).rgb) * 0.227027;
    sum += (toLinear(texture(InputTexture, fragTexCoord + px * 1.384615).rgb) +
            toLinear(texture(InputTexture, fragTexCoord - px * 1.384615).rgb)) * 0.316216;
    sum += (toLinear(texture(InputTexture, fragTexCoord + px * 3.230769).rgb) +
            toLinear(texture(InputTexture, fragTexCoord - px * 3.230769).rgb)) * 0.070270;
    outColor = vec4(pow(max(sum, vec3(0.0)), vec3(1.0 / 2.2)), 1.0);
}
