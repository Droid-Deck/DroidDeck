// Opaque ARGB inputs. Premultiplied ABGR for Android RGBA_8888 output.
// Minimize opacity so live detail remains visible between inferences.
inline uint32_t lighting(uint32_t src, uint32_t dst, uint32_t previous, float gain) {
    const auto channel = [](uint32_t p, int shift) { return float((p >> shift) & 255); };
    float rgb[3], delta[3], motion = 0;
    for (int c = 0; c < 3; ++c) {
        const int shift = 16 - 8*c;
        rgb[c] = channel(src, shift);
        delta[c] = channel(dst, shift) - rgb[c];
        motion = std::max(motion, std::abs(rgb[c] - channel(previous, shift)));
    }
    // Limit exposure shifts in dark scenes independently of chroma edits.
    const auto luma = [](const float* v) { return .2126f*v[0] + .7152f*v[1] + .0722f*v[2]; };
    const float limit = std::min(18.f, 2.f + .15f*luma(rgb));
    const float light = luma(delta);
    const float correction = std::clamp(light, -limit, limit) - light;
    float alpha = 0;
    for (int c = 0; c < 3; ++c) {
        const float d = std::clamp(delta[c]+correction, -24.f, 24.f);
        delta[c] = d;
        const float room = d < 0 ? rgb[c] : 255.f-rgb[c];
        alpha = std::max(alpha, std::abs(d)/std::max(1.f,room));
    }
    if (alpha < .001f) return 0;
    const float scale = gain * std::min(1.f, .32f/alpha) * std::clamp(1.f-motion/64.f, .1f, 1.f);
    const int a = int(255.f*alpha*scale+.5f);
    uint32_t result = uint32_t(a) << 24;
    for (int c = 0; c < 3; ++c) {
        int value = int(rgb[c]*a/255.f + delta[c]*scale + .5f);
        result |= uint32_t(std::clamp(value, 0, a)) << (8*c);
    }
    return result;
}
