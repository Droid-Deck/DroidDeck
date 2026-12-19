#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdint>
#include "lighting.h"

int main() {
    constexpr uint32_t grey = 0xff808080;
    assert(lighting(grey, grey, grey, 1) == 0);
    assert(lighting(grey, 0xffffffff, grey, 0) == 0);
    // A black prediction must not crush midtones. Movement reduces opacity.
    auto shadow = lighting(grey, 0xff000000, grey, 1);
    assert((shadow >> 24) > 0 && (shadow >> 24) <= 36);
    assert((lighting(grey, 0xff000000, 0xffffffff, 1) >> 24) < (shadow >> 24));
    for (unsigned i=0; i<256; i++) {
        for (unsigned j=0; j<256; j++) {
            uint32_t p = i * 0x010101;
            uint32_t v = lighting(p, (j << 16) | ((255-j) << 8) | i, p, 1);
            auto alpha = v >> 24;
            assert(alpha <= 82);
            for (int shift : {0, 8, 16}) assert(((v >> shift) & 255) <= alpha);
            auto boost = lighting(p, (j << 16) | ((255-j) << 8) | i, p, 2.5f);
            assert((boost >> 24) <= 204);
            for (int shift : {0, 8, 16}) assert(((boost >> shift) & 255) <= (boost >> 24));
        }
    }
}
