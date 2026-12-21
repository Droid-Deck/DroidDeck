#include <glm/glm.hpp>

#include <algorithm>
#include <array>
#include <cassert>
#include <random>

using namespace glm;

struct sampler3D {
    int edge;
    const vec3 *table;
};

static ivec3 textureSize(sampler3D lut, int) {
    return ivec3(lut.edge);
}

struct Texel { vec3 rgb; };

static Texel textureLod(sampler3D lut, vec3 uv, int) {
    ivec3 p = clamp(ivec3(uv * float(lut.edge)), ivec3(0), ivec3(lut.edge - 1));
    return {lut.table[p.x + lut.edge * (p.y + lut.edge * p.z)]};
}

#include "color-lookup.inc"

static vec3 reference(vec3 color, sampler3D lut) {
    vec3 v = color * float(lut.edge - 1);
    vec3 f = fract(v);
    std::array<int, 3> axes = {0, 1, 2};
    std::sort(axes.begin(), axes.end(), [&](int a, int b) { return f[a] > f[b]; });

    ivec3 p = ivec3(v);
    auto at = [&]() { return lut.table[p.x + lut.edge * (p.y + lut.edge * p.z)]; };
    vec3 result = at();
    for (int axis : axes) {
        vec3 prev = at();
        if (p[axis] < lut.edge - 1)
            ++p[axis];
        result += f[axis] * (at() - prev);
    }
    return result;
}

int main() {
    constexpr int edge = 17;
    std::array<vec3, edge * edge * edge> table;
    std::mt19937 gen(42);
    std::uniform_real_distribution<float> unit;
    for (vec3 &v : table)
        v = vec3(unit(gen), unit(gen), unit(gen));
    sampler3D lut{edge, table.data()};

    auto check = [&](vec3 color) {
        vec3 actual = perform_3dlut_tetrahedral(color, lut);
        vec3 expected = reference(color, lut);
        assert(all(lessThan(abs(actual - expected), vec3(0.000001f))));
    };
    for (int z = 0; z <= 64; ++z)
        for (int y = 0; y <= 64; ++y)
            for (int x = 0; x <= 64; ++x)
                check(vec3(x, y, z) / 64.0f);
    for (int i = 0; i < 100000; ++i)
        check(vec3(unit(gen), unit(gen), unit(gen)));
}
