# PanVK Xwayland redraw on Mali

On a Redmi K Pad, X11 Chromium could continue to show horizontal rows from the previous frame after a repaint. With the same version of PanVK on the same device, the fix kept DRI3 enabled through Chromium redraws, Chromium/Calc window switches and minimize/restore.

The OpenGL KDE desktop reads **Settings → Overview → Details → Xwayland redraw fix** at the next session start. **Automatic** selects the tested Redmi K Pad (`turner`, Immortalis-G925 MC12, PanVK-kbase `git-5a07217f03`). **On** permits other Mali devices and PanVK builds. **Off** starts the normal desktop. Both active modes require the Mali render-node stand-in, the matching Ubuntu packages (`xwayland 2:24.1.10-1` and `libgl1-mesa-dri:arm64 26.0.8-*`), and a working per-executable MaliBridge profile.

The session probes both drivers before it changes the launch environment. KWin uses MaliBridge and the rootless Xwayland server and desktop applications use PanVK. Only KWin and its Xwayland load the private Mesa libraries. When a native worker starts Xwayland, the launcher checks that KWin created its window-manager socket. The desktop log records the private Xwayland launch. The standard server handles explicit `-shm` or `-glamor` requests.

The Mesa patch preserves dma-buf modifiers on import and allocation and includes the sampler-view fix in DroidDeck's Ubuntu Mesa. The Xwayland patch performs a read-access transition after glamor flushes and before the Wayland commit. The quirk applies to server-owned, single-plane, linear 32-bit RGB buffers on the implicit-sync path. Client pixmaps and explicit-sync presentation keep their existing behavior.

## Native payload

The eight arm64 files in `runtime/` are the native components exercised on the K Pad. Normal APK asset staging checks their digests against `SHA256SUMS`. The session stages them for Mali devices with the Linux desktop installed. License notices are in `app/src/main/assets/licenses/mesa-26.0.8-dri3.zip` and `xwayland-panvk.zip`. To verify the files independently, run `(cd runtime && sha256sum -c ../SHA256SUMS)` from this directory.

## Building the native components

Use an amd64 Linux build environment with the AArch64 GNU cross toolchain and the arm64 Mesa/Xwayland development dependencies. The checked-in patches apply to these source archives.

| Archive | SHA-256 |
| --- | --- |
| [Mesa 26.0.8](https://archive.mesa3d.org/mesa-26.0.8.tar.xz) | `caf1c0061a68e88dfa74967a7e780c0e85d65b6c4e334cd69095a5dc54ad78bc` |
| [Xwayland 24.1.10](https://archive.ubuntu.com/ubuntu/pool/main/x/xwayland/xwayland_24.1.10.orig.tar.xz) | `459762be8ea046c94386687d77a87add6073868bee14f02913eafebb945b7aa0` |

Set `repo` to this DroidDeck checkout. From the directory containing the extracted upstream sources, run the following commands.

```sh
candidate="$repo/tools/mali-xwayland"
mesa=/usr/local/lib/droiddeck-x11-mesa-26.0.8
patch -d mesa-26.0.8 -p1 < "$candidate/mesa-26.0.8.patch"
patch -d xwayland-24.1.10 -p1 < "$candidate/xwayland-24.1.10.patch"
meson setup build-mesa mesa-26.0.8 --cross-file "$candidate/arm64.ini" \
  --buildtype=release --prefix=/usr --libdir=lib/aarch64-linux-gnu -Db_ndebug=true -Db_lto=false \
  -Dgallium-drivers=zink -Dvulkan-drivers= -Dplatforms=x11,wayland -Dglx=dri -Degl=enabled \
  -Dgbm=enabled -Dllvm=disabled -Dgallium-va=disabled -Dglvnd=enabled -Dbuild-tests=false \
  -Dvalgrind=disabled -Dlibunwind=disabled -Dvideo-codecs= \
  -Ddri-drivers-path="$mesa/dri" -Dgbm-backends-path="$mesa/gbm"
ninja -C build-mesa
DESTDIR="$PWD/staged-mesa" ninja -C build-mesa install
aarch64-linux-gnu-gcc -O2 -shared -fPIC "$repo/tools/linuxfs/desktop/mesa-server-env.c" -o libdroiddeck-server-env.so -ldl
meson setup build-xwayland xwayland-24.1.10 --cross-file "$candidate/arm64.ini" \
  --prefix=/usr --buildtype=release -Dglamor=true -Dglx=true -Ddri3=true -Dxwayland_ei=portal \
  -Dxkb_bin_dir=/usr/bin -Dxkb_dir=/usr/share/X11/xkb -Dxvfb=false -Ddocs=false -Ddevel-docs=false
ninja -C build-xwayland hw/xwayland/Xwayland
aarch64-linux-gnu-strip -o Xwayland build-xwayland/hw/xwayland/Xwayland
```

The Mesa payload uses the four installed shared libraries, the Zink DRI module, the GBM DRI backend and the server environment helper. The published copies were stripped with `aarch64-linux-gnu-strip --strip-unneeded`.
