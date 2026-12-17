// Run in a private, unpacked pack directory. Same path as the app, without Binder.
#include "preview.cpp"

int main() {
    try {
        Preview preview(".");
        constexpr int width = 640, height = 360;
        preview.src.resize(width * height);
        for (int frame = 0; frame < 6; ++frame) {
            for (int i = 0; i < width * height; ++i)
                preview.src[i] = 0xff000000u | (((i / width + frame * 16) % 256) * 0x010101);
            float ms = preview.render(width, height);
            int active = 0;
            for (size_t i = 0; i < preview.src.size(); ++i)
                active += lighting(preview.src[i], preview.dst[i], preview.src[i], .5f) != 0;
            std::cout << ms << " ms active " << active << std::endl;
        }
    } catch (const std::exception& e) {
        std::cerr << e.what() << std::endl;
        return 1;
    }
}
