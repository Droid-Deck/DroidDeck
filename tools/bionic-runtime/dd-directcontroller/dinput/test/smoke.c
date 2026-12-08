/*
 * dd-directcontroller dinput smoke test (test/smoke.sh runs it under Wine): loads dinput8.dll from its own
 * folder (ours, with Wine's builtin next to it as dd-directcontroller-wine-dinput8.dll), creates a DirectInput
 * object and a keyboard device (which starts the DLL's pad sources and background thread), lists game
 * controllers with and without DIEDFL_FORCEFEEDBACK, then changes the mode file and removes a pad node while
 * it waits, so the log shows the background thread's mode switches and source change.
 *
 *   smoke.exe <mode file (DOS path)> <node to remove (DOS path) or -> <ms to run>
 */
#define WIN32_LEAN_AND_MEAN
#define COBJMACROS
#define DIRECTINPUT_VERSION 0x0800
#include <windows.h>
#include <dinput.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef HRESULT(WINAPI *create_fn)(HINSTANCE, DWORD, REFIID, void **, IUnknown *);

static BOOL CALLBACK count_dev(const DIDEVICEINSTANCEW *inst, void *ctx) {
    (void)inst;
    (*(int *)ctx)++;
    return DIENUM_CONTINUE;
}

static void put_mode(const char *path, char c) {
    HANDLE f = CreateFileA(path, GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, NULL, CREATE_ALWAYS,
                           FILE_ATTRIBUTE_NORMAL, NULL);
    DWORD w;
    if (f == INVALID_HANDLE_VALUE) {
        printf("smoke: cannot write %s (%lu)\n", path, GetLastError());
        return;
    }
    WriteFile(f, &c, 1, &w, NULL);
    CloseHandle(f);
    printf("smoke: mode file <- %c\n", c);
    fflush(stdout);
}

int main(int argc, char **argv) {
    if (argc < 4) return 2;
    const char *mode = argv[1], *node = argv[2];
    int ms = atoi(argv[3]);
    HMODULE m = LoadLibraryA("dinput8.dll");
    if (!m) {
        printf("smoke: dinput8.dll did not load (%lu)\n", GetLastError());
        return 1;
    }
    char path[MAX_PATH];
    GetModuleFileNameA(m, path, MAX_PATH);
    printf("smoke: dinput8.dll = %s\n", path);
    create_fn create = (create_fn)(void (*)(void))GetProcAddress(m, "DirectInput8Create");
    if (!create) return 1;
    IDirectInput8W *di = NULL;
    HRESULT hr = create(GetModuleHandleA(NULL), DIRECTINPUT_VERSION, &IID_IDirectInput8W, (void **)&di, NULL);
    printf("smoke: DirectInput8Create -> %#lx\n", hr);
    if (FAILED(hr) || !di) return 1;
    IDirectInputDevice8W *kb = NULL;
    hr = IDirectInput8_CreateDevice(di, &GUID_SysKeyboard, &kb, NULL);
    printf("smoke: CreateDevice(keyboard) -> %#lx\n", hr);
    if (SUCCEEDED(hr) && kb) IDirectInputDevice8_Release(kb);
    int n = 0, ffn = 0;
    hr = IDirectInput8_EnumDevices(di, DI8DEVCLASS_GAMECTRL, count_dev, &n, DIEDFL_ATTACHEDONLY);
    printf("smoke: EnumDevices(game controllers) -> %#lx, %d\n", hr, n);
    if (FAILED(hr)) {
        fflush(stdout);
        return 1;
    }
    hr = IDirectInput8_EnumDevices(di, DI8DEVCLASS_GAMECTRL, count_dev, &ffn, DIEDFL_ATTACHEDONLY | DIEDFL_FORCEFEEDBACK);
    printf("smoke: EnumDevices(force feedback) -> %#lx, %d\n", hr, ffn);
    fflush(stdout);
    if (FAILED(hr)) return 1;
    Sleep(ms / 4);
    put_mode(mode, '0');
    Sleep(ms / 4);
    put_mode(mode, '1');
    if (strcmp(node, "-")) {
        printf("smoke: remove %s -> %d\n", node, DeleteFileA(node));
        fflush(stdout);
    }
    Sleep(ms / 2);
    IDirectInput8_Release(di);
    printf("smoke: done\n");
    return 0;
}
