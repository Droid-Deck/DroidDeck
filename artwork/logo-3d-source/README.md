# DroidDeck 3D logo

Blender source of the rendered logo: the loading screen's turning mark
(`app/src/main/assets/loading-logo/00.webp`..`91.webp`) and the two bundled Steam startup movies
(`app/src/main/assets/steam-startup/droiddeck-startup.webm` and `droiddeck-startup-60.webm`, 1920x1080).

The motion is not redone here. `export.js` reads it from `../boot-animation-source/droiddeck-boot.html`, and
`loader.py` repeats the loading screen's 1.9 s loop, so both keep the timing of the drawn versions and the
soundtrack still fits. The only differences: the pieces pass behind the orb while they swap sides, and the ring of
light starts at the orb.

| File | What |
| --- | --- |
| `scene.py` | Pieces, materials, lights and camera, shared by both |
| `movie.py`, `post.py`, `encode.sh` | Startup movie: render, noise removal and glow, WebM and MP4 |
| `loader.py`, `post_loader.py`, `pack_loader.py` | Loading mark: render with a transparent background, noise removal, WebP |
| `oidn.py` | Open Image Denoise through ctypes (`OIDN_DIR`) |

Needs Blender 5, Node, ffmpeg with libvpx, and Python with numpy, shapely, Pillow and OpenImageIO. From this folder:

    node export.js
    blender -b -P movie.py -- out/movie 1920 1080 28 0:344
    python3 post.py out/movie/*.exr out/movie_png
    ./encode.sh out/movie_png out/clips

    blender -b -P loader.py -- out/loader 840 768 40 0,$(seq -s, 12 102)
    python3 post_loader.py out/loader/*.exr out/loader_png
    python3 pack_loader.py out/loader_png ../../app/src/main/assets/loading-logo

A render skips frames that already exist, so it can be stopped, continued, or split over several machines.
