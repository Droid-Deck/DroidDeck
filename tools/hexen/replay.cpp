// Feed 320x180 BGRA frames on stdin. Output premultiplied RGBA overlays.
// Run separately from live pacing measurements, from an unpacked private pack.
#include "preview.cpp"

int main(int argc, char** argv) {
    try {
        Preview preview(".");
        constexpr size_t pixels = 320 * 180;
        const float gain = argc > 1 ? std::stof(argv[1]) : .5f;
        if (!(gain >= 0 && gain <= 2.5f)) return 2;
        preview.src.resize(pixels);
        std::vector<uint32_t> overlay(pixels);
        while (fread(preview.src.data(), 4, pixels, stdin) == pixels) {
            float ms = preview.render(320, 180);
            for (size_t i = 0; i < pixels; ++i) {
                auto src = preview.src[i];
                overlay[i] = lighting(src, preview.dst[i],
                    preview.previous.empty() ? src : preview.previous[i], gain);
            }
            preview.previous = preview.src;
            fprintf(stderr, "%.3f\n", ms);
            if (fwrite(overlay.data(), 4, pixels, stdout) != pixels) return 1;
        }
        return ferror(stdin) || fflush(stdout) != 0;
    } catch (const std::exception& e) {
        fprintf(stderr, "%s\n", e.what());
        return 1;
    }
}
