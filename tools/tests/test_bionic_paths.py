import contextlib
import importlib.machinery
import importlib.util
import os
import re
import runpy
import shlex
import shutil
import subprocess
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

TOOLS = Path(__file__).resolve().parents[1]
PROTON = TOOLS / 'bionic-runtime/tool/proton'
LAUNCH = TOOLS / 'bionic-runtime/tool/launch.sh'
BIN = TOOLS / 'linuxfs/overlay/usr/local/bin'
SHARE = TOOLS.parent / 'app/src/main/java/com/droiddeck/launcher/session/EnhancedSessionLogShare.kt'
ANDROID = '/data/user/0/com.droiddeck.launcher/files/linuxfs'
BINDS = '/storage/emulated/0/Games:/home/games|/storage/1234-5678/Steam:/mnt/sd'


def load(name):
    loader = importlib.machinery.SourceFileLoader(name.replace('-', '_'), str(BIN / name))
    spec = importlib.util.spec_from_loader(loader.name, loader)
    module = importlib.util.module_from_spec(spec)
    loader.exec_module(module)
    return module


store = load('droiddeck-store-launch')


def proton_function(call, *args, **env):
    text = PROTON.read_text()
    functions = text[text.index('real() {'):text.index('\nhere=')]
    env = dict(os.environ, DDNATV_ROOT=ANDROID, DDNATV_BINDS=BINDS, **env)
    return subprocess.run(['bash', '-c', functions + '\n' + call, 'proton', *args], env=env,
                          capture_output=True, text=True, check=True).stdout.rstrip('\n')


def zpath(arg):
    return proton_function('zpath "$1"', arg)


def session_logs(verb, **env):
    return proton_function('verb=$1; session_logs', verb, **env)


class ToolArguments(unittest.TestCase):
    def test_a_guest_path_names_its_android_file(self):
        self.assertEqual('Z:\\data\\user\\0\\com.droiddeck.launcher\\files\\linuxfs\\usr\\local\\lib\\droiddeck-ubisoft\\droiddeck-upc.exe',
                         zpath('Z:\\usr\\local\\lib\\droiddeck-ubisoft\\droiddeck-upc.exe'))

    def test_a_bound_folder_names_its_android_side(self):
        self.assertEqual('Z:\\storage\\emulated\\0\\Games\\Brotato\\setup.exe', zpath('Z:\\home\\games\\Brotato\\setup.exe'))
        self.assertEqual('Z:\\storage\\1234-5678\\Steam\\a.reg', zpath('z:/mnt/sd/a.reg'))

    def test_a_switch_value_is_mapped(self):
        self.assertEqual('/DIR=Z:\\storage\\emulated\\0\\Games\\Game', zpath('/DIR=Z:\\home\\games\\Game'))

    def test_android_and_other_paths_stay(self):
        for arg in ('Z:\\storage\\emulated\\0\\Download\\a.exe', 'Z:\\data\\user\\0\\com.droiddeck.launcher\\files\\linuxfs\\tmp\\a.bat',
                    'C:\\windows\\system32\\reg.exe', 'X:\\Brotato.exe', '-dx12', '-n', '-e', 'cmd.exe', '/d', ''):
            self.assertEqual(arg, zpath(arg))

    def test_wine_keeps_the_guest_root(self):
        self.assertIn('DROIDDECK_GUEST_ROOT) ;;', LAUNCH.read_text())

    def test_wine_keeps_the_zone_and_its_wine_host_form(self):
        text = LAUNCH.read_text()
        start = text.index('KEEP=" ')
        loop = text[start:text.index('export PATH=/system/bin', start)]
        env = {'PATH': os.environ['PATH'], 'DROIDDECK_BIONIC_KEEP': 'PATH',
               'TZ': 'Asia/Yekaterinburg', 'WINE_HOST_TZ': 'Asia/Yekaterinburg',
               'STALE_HOST': '1'}
        result = subprocess.run(['bash', '-c', loop + 'echo "${TZ-}|${WINE_HOST_TZ-}|${STALE_HOST-unset}"'],
                                env=env, capture_output=True, text=True, check=True)
        self.assertEqual('Asia/Yekaterinburg|Asia/Yekaterinburg|unset', result.stdout.strip())

    def test_only_upscaler_wine_on_npu_devices_searches_for_fastrpc(self):
        text = LAUNCH.read_text()
        block = text[text.index('LIBS=$PACK/egl:'):text.index('is_builtin()')]
        base = '/pack/egl:/files/lib:/pack/lib:/system/lib64'
        with tempfile.TemporaryDirectory(prefix='vendor paths ') as tmp:
            block = re.sub(r'(/system)?/vendor/lib64', lambda m: shlex.quote(tmp + m[0]), block)
            script = block + 'linker() { echo "$LD_LIBRARY_PATH"; }\nLINKER=linker\nwine_\nwineserver_\n'

            manifest = Path(tmp) / 'VK_LAYER_DROIDDECK_upscale.json'
            manifest.touch()

            def libs(layer=True, npu='1', enabled='1', disabled=None, **loader):
                env = dict(PACK='/pack', F='/files', UPSCALE_LAYER=f':{tmp}' if layer else '',
                           DROIDDECK_UPSCALE_LAYER=tmp, DROIDDECK_UPSCALE=enabled, DROIDDECK_UPSCALE_NPU=npu)
                env.update(loader)
                if disabled is not None:
                    env['DROIDDECK_UPSCALE_DISABLE'] = disabled
                wine, server = subprocess.check_output(['sh', '-c', script], env=env, text=True).splitlines()
                self.assertEqual(base, server)
                return wine

            self.assertEqual(base, libs())
            for name in ('system/vendor/lib64', 'vendor/lib64'):
                vendor = Path(tmp) / name
                vendor.mkdir(parents=True)
                (vendor / 'libcdsprpc.so').touch()
                self.assertEqual(f'{base}:{vendor}', libs())
            self.assertEqual(base, libs(layer=False))
            self.assertEqual(base, libs(npu='0'))
            self.assertEqual(base, libs(disabled='1'))
            self.assertEqual(base, libs(disabled=''))
            self.assertEqual(base, libs(disabled='0'))
            self.assertEqual(base, libs(enabled='0'))
            for exclusion in ('~implicit~', '~all~', '*', manifest.stem, 'other,*DroidDeck*,last',
                              'VK_LAYER_DROIDDECK_*', '*_upscale'):
                with self.subTest(exclusion=exclusion):
                    self.assertEqual(base, libs(VK_LOADER_LAYERS_DISABLE=exclusion))
            with_rpc = f'{base}:{vendor}'
            self.assertEqual(with_rpc, libs(VK_LOADER_LAYERS_DISABLE='*gamescope*,~explicit~'))
            self.assertEqual(with_rpc, libs(VK_LOADER_LAYERS_DISABLE='~implicit~', VK_LOADER_LAYERS_ALLOW='*upscale'))
            self.assertEqual(with_rpc, libs(VK_LOADER_LAYERS_DISABLE='*', VK_LOADER_LAYERS_ENABLE=manifest.stem))
            self.assertEqual(base, libs(disabled='1', VK_LOADER_LAYERS_ENABLE=manifest.stem))
            self.assertEqual(base, libs(VK_IMPLICIT_LAYER_PATH='/another/layer'))
            self.assertEqual(with_rpc, libs(VK_IMPLICIT_LAYER_PATH=f'/another/layer:{tmp}/'))
            manifest.unlink()
            self.assertEqual(base, libs())

    def test_winepath_is_translated_and_kept_for_bionic(self):
        text = PROTON.read_text()
        self.assertIn('for v in XODUS_MOUNT_ROOT XODUS_CONTENT_ROOTS WINEPATH; do', text)
        self.assertIn('WINEDLLOVERRIDES|WINEPATH) ;;', LAUNCH.read_text())
        functions = text[text.index('real() {'):text.index('\nhere=')]
        zreal_block = text[text.index('    zreal() {'):text.index('    # The HUD')]
        raw = 'C:\\first\nline;Z:\\home\\games\\Game.exe.local\n;C:\\second'
        env = dict(os.environ, DDNATV_ROOT=ANDROID, DDNATV_BINDS=BINDS, WINEPATH=raw)
        got = subprocess.run(
            ['bash', '-c', functions + '\n' + zreal_block + '\nprintf "%s" "$WINEPATH"', 'proton'],
            env=env, capture_output=True, text=True, check=True,
        ).stdout
        self.assertEqual('C:\\first\nline;Z:\\storage\\emulated\\0\\Games\\Game.exe.local\n;C:\\second', got)

    def test_directaudio_settings_reach_the_built_in_driver(self):
        text = LAUNCH.read_text()
        block = text[text.index('KEEP="'):text.index('export PATH=/system/bin')]
        script = block + 'env | grep -E "AUDIO_DIRECT_|^OTHER=" | sort\n'
        env = {'PATH': os.environ['PATH'], 'DROIDDECK_BIONIC_KEEP': 'PATH', 'AUDIO_DIRECT_MIC': '1', 'AUDIO_DIRECT_MS': '60', 'OTHER': 'x'}
        result = subprocess.run(['sh', '-c', script], env=env, text=True, capture_output=True, check=True)
        self.assertEqual(['BANNER_AUDIO_DIRECT_MIC=1', 'BANNER_AUDIO_DIRECT_MS=60'], result.stdout.split())


    def test_original_xbox_switches_reach_wine(self):
        game_env = runpy.run_path(str(BIN / 'droiddeck-game-env'))
        switches = dict(game_env['XBOX_BACK_COMPAT_ENV'], VKD3D_PACKED_422_SWIZZLE='rbg1')
        text = LAUNCH.read_text()
        block = text[text.index('KEEP="'):text.index('export PATH=/system/bin')]
        env = dict(switches, PATH=os.environ['PATH'], DROIDDECK_BIONIC_KEEP='PATH', OTHER='x')
        result = subprocess.run(['sh', '-c', block + 'env\n'], env=env, text=True, capture_output=True, check=True)
        kept = dict(line.split('=', 1) for line in result.stdout.splitlines() if '=' in line)
        self.assertEqual(switches, {name: kept.get(name) for name in switches})
        self.assertNotIn('OTHER', kept)

    def test_wsi_keeps_requested_image_counts(self):
        text = LAUNCH.read_text()
        start = text.index('case "${vk_x11_strict_image_count:-}"')
        block = text[text.index('KEEP="'):text.index('export PATH=/system/bin')] + text[start:text.index('esac', start) + 4]
        def run(**extra):
            env = dict(PATH=os.environ['PATH'], DROIDDECK_BIONIC_KEEP='PATH', GAMESCOPE_WSI_MIN_IMAGE_COUNT='8', **extra)
            out = subprocess.run(['sh', '-c', block + '\nenv\n'], env=env, text=True, capture_output=True, check=True).stdout
            return dict(line.split('=', 1) for line in out.splitlines() if '=' in line)
        kept = run()
        self.assertEqual('4', kept['GAMESCOPE_WSI_MIN_IMAGE_COUNT'])
        self.assertEqual('0', kept['GAMESCOPE_WSI_ENSURE_MIN_IMAGE_COUNT'])
        self.assertEqual('0', run(GAMESCOPE_WSI_ENSURE_MIN_IMAGE_COUNT='0')['GAMESCOPE_WSI_ENSURE_MIN_IMAGE_COUNT'])
        self.assertEqual('1', run(GAMESCOPE_WSI_ENSURE_MIN_IMAGE_COUNT='1')['GAMESCOPE_WSI_ENSURE_MIN_IMAGE_COUNT'])
        self.assertNotIn('GAMESCOPE_WSI_ENSURE_MIN_IMAGE_COUNT', run(vk_x11_strict_image_count='true'))

    def test_start_without_steam_reaches_wine(self):
        text = LAUNCH.read_text()
        block = text[text.index('KEEP="'):text.index('export PATH=/system/bin')]
        env = dict(PATH=os.environ['PATH'], DROIDDECK_BIONIC_KEEP='PATH', DROIDDECK_NO_STEAM='1')
        result = subprocess.run(['sh', '-c', block + 'env\n'], env=env, text=True, capture_output=True, check=True)
        self.assertIn('DROIDDECK_NO_STEAM=1', result.stdout.splitlines())

    def test_ubwc_feature_hint_reaches_wine(self):
        text = LAUNCH.read_text()
        block = text[text.index('KEEP="'):text.index('export PATH=/system/bin')]
        for value in ('enable_tp_ubwc_flag_hint=1', 'enable_tp_ubwc_flag_hint=0'):
            with self.subTest(value=value):
                env = dict(PATH=os.environ['PATH'], DROIDDECK_BIONIC_KEEP='PATH', FD_DEV_FEATURES=value, OTHER='x')
                result = subprocess.run(['sh', '-c', block + 'env\n'], env=env, text=True, capture_output=True, check=True)
                lines = result.stdout.splitlines()
                self.assertIn(f'FD_DEV_FEATURES={value}', lines)
                self.assertNotIn('OTHER=x', lines)


def lsteamclient(**env):
    text = LAUNCH.read_text()
    on = re.search(r'^on\(\) \{.*\}$', text, re.M).group(0)
    last = 'export WINE_LSTEAMCLIENT=${WINE_LSTEAMCLIENT:-1}\n'
    block = text[text.index('# A game set to start without Steam'):text.index(last) + len(last)]
    script = on + '\n' + block + 'echo "value=$WINE_LSTEAMCLIENT"\n'
    result = subprocess.run(['sh', '-c', script], env=dict(env, PATH=os.environ['PATH']),
                            text=True, capture_output=True, check=True)
    return result.stdout.splitlines()[-1].split('=', 1)[1]


class SteamBridge(unittest.TestCase):
    def test_games_with_steam_use_lsteamclient(self):
        self.assertEqual('1', lsteamclient())
        self.assertEqual('1', lsteamclient(DROIDDECK_NO_STEAM='0'))

    def test_a_game_started_without_steam_keeps_its_own_steamclient(self):
        for value in ('1', 'on', 'true', 'yes'):
            self.assertEqual('0', lsteamclient(DROIDDECK_NO_STEAM=value))

    def test_the_players_value_wins(self):
        self.assertEqual('1', lsteamclient(DROIDDECK_NO_STEAM='1', WINE_LSTEAMCLIENT='1'))
        self.assertEqual('0', lsteamclient(WINE_LSTEAMCLIENT='0'))


DDC_NAMES = ('xinput1_1', 'xinput1_2', 'xinput1_3', 'xinput1_4', 'xinput9_1_0', 'xinputuap')
DDC_DI_NAMES = ('dinput', 'dinput8')


class StartFolder(unittest.TestCase):
    def setUp(self):
        self.root = Path(tempfile.mkdtemp(prefix='start folder ')).resolve()
        self.addCleanup(shutil.rmtree, self.root)
        self.game = self.root / 'root/Quantum Break'
        self.extra = {}
        self.exe = self.game / 'dx11/QuantumBreak.exe'
        self.exe.parent.mkdir(parents=True)
        self.tool, self.started = self.root / 'tool', self.root / 'started'
        for folder in ('bionic', 'files/runtime', 'files/lib/wine', 'files/default_pfx/drive_c/windows'):
            (self.tool / folder).mkdir(parents=True)
        (self.tool / 'version').write_text('1 test')
        linker = self.root / 'linker'
        linker.write_text(f'#!/bin/sh\n[ "$2" = "$PROGRAM" ] && pwd -P >> {shlex.quote(str(self.started))}\nexit 0\n')
        linker.chmod(0o755)
        self.install(LAUNCH, 'bionic/launch.sh', {
            'LINKER=/system/bin/linker64': f'LINKER={shlex.quote(str(linker))}; sleep() {{ :; }}',
            'export PATH=/system/bin:/system/xbin': 'export PATH=/usr/bin:/bin'})
        self.install(PROTON, 'proton', {'exec /system/bin/sh ': 'exec bash ',
                                        '    export DROIDDECK_BIONIC_KEEP\n': '    export DROIDDECK_BIONIC_KEEP=PROGRAM\n'})

    def install(self, source, name, changes):
        text = source.read_text()
        for old, new in changes.items():
            self.assertEqual(1, text.count(old), old)
            text = text.replace(old, new)
        (self.tool / name).write_text(text)

    def start(self, verb, program, android):
        self.started.unlink(missing_ok=True)
        env = {'PATH': '/usr/bin:/bin', 'HOME': str(self.root), 'DDNATV_ROOT': str(self.root), 'PROGRAM': android,
               'DDNATV_BINDS': f'{self.root}:{self.root}', 'STEAM_COMPAT_DATA_PATH': '/compat', **self.extra}
        run = subprocess.run(['bash', str(self.tool / 'proton'), verb, program], cwd=self.game, env=env,
                             capture_output=True, text=True, timeout=60)
        log = self.root / 'compat/droiddeck-bionic.log'
        self.assertTrue(self.started.exists(), run.stderr + (log.read_text() if log.exists() else ''))
        return self.started.read_text().splitlines()

    def test_a_program_starts_in_the_folder_the_launch_gave(self):
        for verb, program, android in (('waitforexitandrun', '/root/Quantum Break/dx11/QuantumBreak.exe', str(self.exe)),
                                       ('runinprefix', 'dx11/QuantumBreak.exe', str(self.exe)),
                                       ('waitforexitandrun', 'X:\\Game.exe', 'X:\\Game.exe')):
            with self.subTest(verb=verb, program=program):
                self.assertEqual([str(self.game)], self.start(verb, program, android))

    def test_the_idle_yield_sleep_is_on_unless_the_player_sets_it(self):
        shown, linker = self.root / 'throttle', self.root / 'linker'
        linker.write_text(linker.read_text().replace('exit 0', f'echo "$WINE_SLEEP0_THROTTLE" > {shlex.quote(str(shown))}; exit 0'))
        for given, expected in (({}, '1500,50,10,500'), ({'WINE_SLEEP0_THROTTLE': '0'}, '0')):
            with self.subTest(given=given):
                self.extra = given
                self.start('waitforexitandrun', '/root/Quantum Break/dx11/QuantumBreak.exe', str(self.exe))
                self.assertEqual(expected, shown.read_text().strip())


class DirectController(unittest.TestCase):
    """launch.sh's dd-directcontroller step on a prefix laid out as prepare_prefix leaves it (links to the tool)."""

    def setUp(self):
        self.root = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.root)
        self.tool, self.compat = self.root / 'tool', self.root / 'compat'
        self.f = self.tool / 'files'
        self.win = self.compat / 'pfx/drive_c/windows'
        for ours, wine, pfx in (('arm64x', 'aarch64-windows', 'system32'), ('i386', 'i386-windows', 'syswow64')):
            (self.tool / 'bionic/dd-directcontroller' / ours).mkdir(parents=True)
            (self.f / 'lib/wine' / wine).mkdir(parents=True)
            (self.win / pfx).mkdir(parents=True)
            for n in DDC_NAMES + DDC_DI_NAMES:
                builtin = self.f / 'lib/wine' / wine / f'{n}.dll'
                builtin.write_bytes(f'MZ Wine builtin DLL {wine} {n}'.encode())
                (self.win / pfx / f'{n}.dll').symlink_to(builtin)
            for n in DDC_NAMES:
                (self.tool / 'bionic/dd-directcontroller' / ours / f'{n}.dll').write_bytes(f'MZ dd-directcontroller: {ours} {n}'.encode())

    def add_dinput(self):
        for ours in ('arm64x', 'i386'):
            for n in DDC_DI_NAMES:
                (self.tool / 'bionic/dd-directcontroller' / ours / f'{n}.dll').write_bytes(
                    f'MZ dd-directcontroller-dinput: {ours} {n}'.encode())

    def run_step(self, **env):
        text = LAUNCH.read_text()
        on = re.search(r'^on\(\) \{.*\}$', text, re.M).group(0)
        on += '\n' + re.search(r'^is_builtin\(\) \{.*\}$', text, re.M).group(0)
        start = text.index('# dd-directcontroller: games read the controller')
        end = text.index('# dd-directcontroller end\n') + len('# dd-directcontroller end\n')
        script = on + '\n' + text[start:end] + (
            'echo "overrides=$WINEDLLOVERRIDES"; echo "control=${DD_DIRECTCONTROLLER_CONTROL:-}"; '
            'echo "measure=${DD_DIRECTCONTROLLER_MEASURE:-}"\n')
        (self.root / 'session/dev/input').mkdir(parents=True, exist_ok=True)
        base = dict(PATH=os.environ['PATH'], TOOL=str(self.tool), COMPAT=str(self.compat), F=str(self.f),
                    WINEDLLOVERRIDES='d3d11=n,b', FAKE_EVDEV_DIR=str(self.root / 'session/dev/input'))
        result = subprocess.run(['sh', '-c', script], env=dict(base, **env), text=True, capture_output=True, check=True)
        return result.stdout

    def builtins_untouched(self):
        for wine in ('aarch64-windows', 'i386-windows'):
            for n in DDC_NAMES + DDC_DI_NAMES:
                self.assertEqual(f'MZ Wine builtin DLL {wine} {n}', (self.f / 'lib/wine' / wine / f'{n}.dll').read_text())

    def assert_links(self, names):
        for wine, pfx in (('aarch64-windows', 'system32'), ('i386-windows', 'syswow64')):
            for n in names:
                t = self.win / pfx / f'{n}.dll'
                self.assertTrue(t.is_symlink(), t)
                self.assertEqual(self.f / 'lib/wine' / wine / f'{n}.dll', Path(os.readlink(t)))

    def assert_xinput_copies(self):
        for ours, pfx in (('arm64x', 'system32'), ('i386', 'syswow64')):
            for n in DDC_NAMES:
                t = self.win / pfx / f'{n}.dll'
                self.assertFalse(t.is_symlink())
                self.assertEqual(f'MZ dd-directcontroller: {ours} {n}', t.read_text())
            self.assertIn('Wine builtin DLL', (self.win / pfx / 'dd-directcontroller-wine-xinput.dll').read_text())

    def test_a_game_started_without_steam_gets_the_dlls_as_copies(self):
        out = self.run_step(DROIDDECK_NO_STEAM='1')
        self.assert_xinput_copies()
        self.builtins_untouched()
        self.assertIn('overrides=d3d11=n,b;xinput1_1,xinput1_2,xinput1_3,xinput1_4,xinput9_1_0,xinputuap=n,b\n', out)
        mode = self.root / 'session/dev/dd-directcontroller.mode'
        self.assertEqual('1', mode.read_text().strip())
        self.assertIn(f'control={mode}', out)
        self.assertIn('dd-directcontroller on: XInput (starts direct)', out)

    def test_a_game_started_through_steam_gets_them_too(self):
        out = self.run_step()
        self.assert_xinput_copies()
        self.assertIn('dd-directcontroller on: XInput (starts direct)', out)
        self.assert_links(DDC_DI_NAMES)

    def test_the_dinput_dlls_go_in_when_the_tool_has_them(self):
        self.add_dinput()
        out = self.run_step()
        for ours, wine, pfx in (('arm64x', 'aarch64-windows', 'system32'), ('i386', 'i386-windows', 'syswow64')):
            for n in DDC_DI_NAMES:
                t = self.win / pfx / f'{n}.dll'
                self.assertFalse(t.is_symlink())
                self.assertEqual(f'MZ dd-directcontroller-dinput: {ours} {n}', t.read_text())
                self.assertEqual(f'MZ Wine builtin DLL {wine} {n}',
                                 (self.win / pfx / f'dd-directcontroller-wine-{n}.dll').read_text())
        self.builtins_untouched()
        self.assertIn(',xinputuap=n,b;dinput,dinput8=n,b\n', out)
        self.assertIn('dd-directcontroller on: XInput + DirectInput (starts direct)', out)

    def test_dinput_0_puts_wines_dinput_back(self):
        self.add_dinput()
        self.run_step()
        out = self.run_step(DD_DIRECTCONTROLLER_DINPUT='0')
        self.assert_links(DDC_DI_NAMES)
        self.assert_xinput_copies()
        for pfx in ('system32', 'syswow64'):
            self.assertFalse((self.win / pfx / 'dd-directcontroller-wine-dinput8.dll').exists())
        self.assertNotIn('dinput,dinput8=n,b', out)
        self.assertIn("dd-directcontroller: Wine's DirectInput again", out)
        self.assertIn('dd-directcontroller on: XInput (starts direct)', out)

    def test_switched_off_puts_wines_links_back(self):
        self.add_dinput()
        self.run_step(DROIDDECK_NO_STEAM='1')
        out = self.run_step(DD_DIRECTCONTROLLER='off')
        self.assert_links(DDC_NAMES + DDC_DI_NAMES)
        for pfx in ('system32', 'syswow64'):
            for c in ('xinput', 'dinput', 'dinput8'):
                self.assertFalse((self.win / pfx / f'dd-directcontroller-wine-{c}.dll').exists())
        self.builtins_untouched()
        self.assertIn('overrides=d3d11=n,b\n', out)
        self.assertIn('measure=\n', out)
        self.assertIn("dd-directcontroller off: Wine's xinput again", out)

    def test_a_failed_dinput_copy_keeps_wines_dinput(self):
        self.add_dinput()
        (self.f / 'lib/wine/i386-windows/dinput8.dll').unlink()  # the companion copy for syswow64 fails
        out = self.run_step()
        for pfx in ('system32', 'syswow64'):
            for n in DDC_DI_NAMES:
                t = self.win / pfx / f'{n}.dll'
                self.assertTrue(t.is_symlink(), t)
            self.assertFalse((self.win / pfx / 'dd-directcontroller-wine-dinput8.dll').exists())
        self.assertNotIn('dinput,dinput8=n,b', out)
        self.assertIn("a DirectInput copy failed (storage full?): Wine's DirectInput kept", out)
        self.assertIn('dd-directcontroller on: XInput (starts direct)', out)
        self.assert_xinput_copies()

    def test_a_copy_that_fails_halfway_leaves_no_partial_file(self):
        self.add_dinput()
        stub = self.root / 'stub'
        stub.mkdir()
        # a cp that writes part of a DirectInput wrapper (without the marker) and then fails
        (stub / 'cp').write_text('#!/bin/sh\ncase "$1" in *dinput8.dll) printf MZ-partial > "$2"; exit 1 ;; esac\n'
                                 'exec /bin/cp "$@"\n')
        (stub / 'cp').chmod(0o755)
        out = self.run_step(PATH=f'{stub}:{os.environ["PATH"]}')
        for pfx in ('system32', 'syswow64'):
            self.assertEqual([], [p.name for p in (self.win / pfx).iterdir() if p.name.endswith('.ddc-new')])
            for n in DDC_DI_NAMES:
                self.assertTrue((self.win / pfx / f'{n}.dll').is_symlink(), f'{pfx}/{n}.dll')
        self.assertIn("a DirectInput copy failed (storage full?): Wine's DirectInput kept", out)
        self.assertNotIn('dinput,dinput8=n,b', out)

    def test_a_failed_xinput_copy_keeps_wines_xinput(self):
        (self.tool / 'bionic/dd-directcontroller/i386/xinput1_3.dll').unlink()
        out = self.run_step()
        self.assert_links(DDC_NAMES)
        self.assertIn('overrides=d3d11=n,b\n', out)
        self.assertIn('control=\n', out)
        self.assertIn("a copy failed (storage full?): Wine's xinput kept", out)
        self.assertNotIn('dd-directcontroller on:', out)

    def test_dd_directcontroller_0_starts_in_pass_through(self):
        out = self.run_step(DD_DIRECTCONTROLLER='0')
        self.assertFalse((self.win / 'system32/xinput1_3.dll').is_symlink())
        self.assertEqual('0', (self.root / 'session/dev/dd-directcontroller.mode').read_text().strip())
        self.assertIn('dd-directcontroller on: XInput (starts pass-through)', out)

    def test_measurement_only_when_a_game_asks(self):
        self.assertIn('measure=\n', self.run_step())
        out = self.run_step(DD_DIRECTCONTROLLER_MEASURE='1')
        self.assertIn('measure=1\n', out)
        self.assertIn('dd-directcontroller on: XInput (starts direct, measuring)', out)

    def test_without_a_controller_folder_it_stays_direct(self):
        text = self.run_step(FAKE_EVDEV_DIR='')
        self.assertIn('control=\n', text)
        self.assertIn('dd-directcontroller on: XInput (starts direct (no mode file))', text)

    def test_a_foreign_native_xinput_is_kept_when_installing(self):
        t = self.win / 'system32/xinput1_3.dll'
        t.unlink()
        t.write_bytes(b'MZ someone else')
        copy = self.win / 'system32/xinput1_4.dll'
        copy.unlink()
        copy.write_bytes(b'MZ Wine builtin DLL copied by Proton')
        out = self.run_step()
        self.assertEqual('MZ someone else', t.read_text())
        self.assertIn("kept system32/xinput1_3.dll (not Wine's)", out)
        self.assertEqual('MZ dd-directcontroller: arm64x xinput1_4', copy.read_text())
        self.builtins_untouched()

    def test_a_native_xinput_that_is_not_ours_stays(self):
        t = self.win / 'system32/xinput1_3.dll'
        t.unlink()
        t.write_bytes(b'MZ someone else')
        out = self.run_step(DD_DIRECTCONTROLLER='off')
        self.assertEqual('MZ someone else', t.read_text())
        self.assertNotIn('dd-directcontroller off', out)


class SessionLogs(unittest.TestCase):
    SESSION = '/data/user/0/com.droiddeck.launcher/files/logs/2026-11-22-09-steam'

    def test_a_game_launch_gets_a_folder_of_its_own_in_the_session(self):
        folder = session_logs('waitforexitandrun', DD_DEBUG_DIR=self.SESSION + '/', SteamAppId='341940')
        self.assertRegex(folder, '^' + re.escape(self.SESSION) + r'/games/[0-9]{4}-[0-9]{2}-[0-9]{2}-[0-9]{6}-bionic-341940$')

    def test_the_folder_name_survives_share_logs(self):
        pattern = re.search(r'Regex\("(\[0-9\]\{4\}-[^"]+)"\)', SHARE.read_text()).group(1).replace('\\\\', '\\')
        name = session_logs('waitforexitandrun', DD_DEBUG_DIR=self.SESSION, SteamAppId='341940').rsplit('/', 1)[1]
        self.assertRegex(name, '^(?:' + pattern + ')$')
        self.assertIn('"droiddeck-bionic.log"', SHARE.read_text())

    def test_detailed_graphics_logs_keep_the_game_log_folder(self):
        self.assertEqual(ANDROID + '/tmp/logs/games/20261122-201105-ab12-341940',
                         session_logs('waitforexitandrun', DD_DEBUG_DIR=self.SESSION, PROTON_LOG_DIR='/tmp/logs/games/20261122-201105-ab12-341940'))

    def test_other_verbs_and_sessions_without_a_folder_get_none(self):
        self.assertEqual('', session_logs('run', DD_DEBUG_DIR=self.SESSION))
        self.assertEqual('', session_logs('runinprefix', DD_DEBUG_DIR=self.SESSION))
        env = dict(os.environ)
        env.pop('DD_DEBUG_DIR', None)
        with patch.dict(os.environ, env, clear=True):
            self.assertEqual('', session_logs('waitforexitandrun'))


class LaunchLog(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.compat = self.root / 'compatdata/341940'
        self.logs = self.root / 'session/games/2026-11-22-201105-bionic-341940'

    def run_block(self, verb, logs=''):
        text = LAUNCH.read_text()
        block = text[text.index('mkdir -p "$COMPAT"'):text.index('exec >> "$LOG" 2>&1')]
        script = 'set -e\n' + block + 'echo "line from %s" >> "$LOG"\n' % verb
        subprocess.run(['sh', '-c', script], check=True, env=dict(os.environ, COMPAT=str(self.compat), LOGS=str(logs), verb=verb))
        return self.compat / 'droiddeck-bionic.log'

    def test_a_game_log_lives_in_the_session_folder_with_one_name(self):
        self.compat.mkdir(parents=True)
        (self.compat / 'droiddeck-bionic.log').write_text('previous launch\n')
        log = self.run_block('waitforexitandrun', self.logs)
        shared = self.logs / 'droiddeck-bionic.log'
        self.assertTrue(log.is_symlink())
        self.assertEqual(shared, Path(os.readlink(log)))
        self.assertEqual('line from waitforexitandrun\n', shared.read_text())
        self.assertEqual(1, shared.stat().st_nlink)
        self.assertEqual('previous launch\n', (self.compat / 'droiddeck-bionic.log.1').read_text())

    def test_a_removed_session_folder_leaves_no_dangling_log(self):
        self.run_block('waitforexitandrun', self.logs)
        shutil.rmtree(self.root / 'session')
        log = self.run_block('runinprefix')
        self.assertFalse(log.is_symlink())
        self.assertEqual('line from runinprefix\n', log.read_text())

    def test_without_a_session_folder_the_log_stays_in_the_prefix(self):
        log = self.run_block('run')
        self.assertFalse(log.is_symlink())
        self.assertEqual('line from run\n', log.read_text())

    def test_graphics_logs_follow_the_launch(self):
        text = LAUNCH.read_text()
        self.assertIn('DXVK_LOG_PATH|VKD3D_LOG_FILE|MESA_LOG_FILE|WINEDEBUG) ;;', text)
        self.assertIn('DXVK_LOG_PATH=${DXVK_LOG_PATH:-$COMPAT}', text)

    def test_wine_debug_channels_follow_the_launch_and_default_to_errors(self):
        text = LAUNCH.read_text()
        line = next(l for l in text.splitlines() if l.startswith('export HODLL='))
        run = lambda env: subprocess.run(['sh', '-c', line + '; printf %s "$WINEDEBUG"'],
                                         capture_output=True, text=True, check=True, env=env).stdout
        base = {k: v for k, v in os.environ.items() if k != 'WINEDEBUG'}
        self.assertEqual('err+all,fixme-all', run(base))
        self.assertEqual('+loaddll,+seh', run(dict(base, WINEDEBUG='+loaddll,+seh')))


class PrefixFromProton(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.compat = Path(self.tmp.name) / 'compatdata/236850'
        self.drives = self.compat / 'pfx/dosdevices'
        self.drives.mkdir(parents=True)

    def test_guest_drive_links_get_android_paths(self):
        for name, target in (('c:', '../drive_c'), ('s:', '/root/.local/share/Steam'), ('d:', '/mnt/sd/Steam'),
                             ('e:', '/storage/emulated/0/Games'), ('z:', '/')):
            os.symlink(target, self.drives / name)
        out = proton_function('android_drives "$1"', str(self.compat))
        links = {p.name: os.readlink(p) for p in self.drives.iterdir()}
        self.assertEqual({'c:': '../drive_c', 's:': ANDROID + '/root/.local/share/Steam', 'd:': '/storage/1234-5678/Steam/Steam',
                          'e:': '/storage/emulated/0/Games', 'z:': '/'}, links)
        self.assertEqual(2, len(out.splitlines()))
        self.assertEqual('', proton_function('android_drives "$1"', str(self.compat)))

    def test_a_prefix_without_drives_is_left_alone(self):
        self.assertEqual('', proton_function('android_drives "$1"', str(Path(self.tmp.name) / 'compatdata/1')))

    def steam_pid(self, reg):
        text = LAUNCH.read_text()
        function = text[text.index('steam_pid() {'):text.index('prefix_busy || steam_pid')]
        (self.compat / 'pfx/user.reg').write_text(reg)
        out = subprocess.run(['sh', '-c', function + 'steam_pid'], env=dict(os.environ, COMPAT=str(self.compat)),
                             capture_output=True, text=True, check=True).stdout
        return out, (self.compat / 'pfx/user.reg').read_text()

    def test_steams_process_id_is_this_tools(self):
        reg = ('[Software\\\\Valve\\\\Steam\\\\ActiveProcess] 1795314478\n#time=1dd7a2916a0be94\n"PID"=dword:00000020\n'
               '"SteamPath"="C:\\\\Program Files (x86)\\\\Steam"\n\n[Software\\\\Other] 1\n"PID"=dword:00000020\n')
        out, after = self.steam_pid(reg)
        self.assertIn('process ID', out)
        self.assertEqual(reg.replace('"PID"=dword:00000020', '"PID"=dword:0000fffe', 1), after)
        out, again = self.steam_pid(after)
        self.assertEqual(('', after), (out, again))

    def test_a_prefix_without_steams_key_is_unchanged(self):
        reg = '[Software\\\\Wine] 1\n"PID"=dword:00000020\n'
        self.assertEqual(('', reg), self.steam_pid(reg))

    def test_the_network_list_uses_getifaddrs(self):
        self.assertIn('export WINE_NEW_NDIS=${WINE_NEW_NDIS:-1}', LAUNCH.read_text())


class ProgramDrive(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        base = Path(self.tmp.name)
        self.compat = base / 'compatdata/2489251740'
        self.drives = self.compat / 'pfx/dosdevices'
        self.drives.mkdir(parents=True)
        os.symlink('../drive_c', self.drives / 'c:')
        os.symlink('/', self.drives / 'z:')
        self.storage = base / 'storage/emulated/0'
        self.game = self.storage / 'Windows Games/PG Scene Viewer'
        self.game.mkdir(parents=True)
        self.bin = base / 'bin'
        self.bin.mkdir()
        ls = self.bin / 'ls'
        ls.write_text('#!/bin/sh\nfor a; do case "$a" in -*) continue ;; esac\n'
                      '  case "$a/" in "$OPENS"/*) ;; *) exit 1 ;; esac; done\nexec %s "$@"\n' % shutil.which('ls'))
        ls.chmod(0o755)

    def run_drive(self, exe, opens):
        text = LAUNCH.read_text()
        function = text[text.index('program_drive() {'):text.index('\nprefix_busy() {')]
        env = dict(os.environ, COMPAT=str(self.compat), EXE=str(exe), OPENS=str(opens),
                   PATH='%s:%s' % (self.bin, os.environ['PATH']))
        return subprocess.run(['sh', '-c', function + '\nprogram_drive'], env=env,
                              capture_output=True, text=True, check=True).stdout

    def links(self):
        return {p.name: os.readlink(p) for p in self.drives.iterdir()}

    def test_a_program_under_folders_android_refuses_gets_a_drive_of_its_own(self):
        exe = self.game / 'Party Games.exe'
        out = self.run_drive(exe, self.storage)
        self.assertIn('drive d: -> %s' % self.storage, out)
        self.assertEqual({'c:': '../drive_c', 'z:': '/', 'd:': str(self.storage)}, self.links())
        self.assertEqual('', self.run_drive(exe, self.storage))
        self.assertEqual(3, len(self.links()))

    def test_taken_letters_and_the_steam_drive_are_skipped(self):
        for name in ('d:', 'e:', 'f:', 'g:', 'h:', 'i:', 'j:', 'k:', 'l:', 'm:', 'n:', 'o:', 'p:', 'q:', 'r:'):
            os.symlink('/nonexistent/' + name[0], self.drives / name)
        self.run_drive(self.game / 'Party Games.exe', self.storage)
        self.assertNotIn('s:', self.links())
        self.assertEqual(str(self.storage), self.links()['t:'])

    def test_a_letter_another_launch_takes_first_is_skipped_without_linking_into_its_folder(self):
        other = self.storage.parent.parent / '1234-5678'
        other.mkdir(parents=True)
        ln = self.bin / 'ln'
        ln.write_text('#!/bin/sh\n[ -L "$COMPAT/pfx/dosdevices/d:" ] || %s -s "$RACE" "$COMPAT/pfx/dosdevices/d:"\n'
                      'exec %s "$@"\n' % (shutil.which('ln'), shutil.which('ln')))
        ln.chmod(0o755)
        os.environ['RACE'] = str(other)
        self.addCleanup(os.environ.pop, 'RACE', None)
        out = self.run_drive(self.game / 'Party Games.exe', self.storage)
        self.assertIn('drive e: -> %s' % self.storage, out)
        self.assertNotIn('drive d:', out)
        self.assertEqual([], os.listdir(other))
        self.assertEqual(str(other), self.links()['d:'])
        self.assertEqual(str(self.storage), self.links()['e:'])

    def test_a_drive_that_already_holds_the_program_is_kept(self):
        os.symlink(str(self.storage / 'Windows Games'), self.drives / 's:')
        self.assertEqual('', self.run_drive(self.game / 'Party Games.exe', self.storage))
        self.assertEqual({'c:', 'z:', 's:'}, set(self.links()))

    def test_a_drive_above_the_openable_folders_does_not_count(self):
        os.symlink(str(self.storage.parent), self.drives / 'e:')
        self.run_drive(self.game / 'Party Games.exe', self.storage)
        self.assertEqual(str(self.storage), self.links()['d:'])

    def test_windows_paths_bare_names_and_an_open_root_add_no_drive(self):
        self.assertEqual('', self.run_drive('D:\\Games\\game.exe', self.storage))
        self.assertEqual('', self.run_drive('cmd.exe', self.storage))
        self.assertEqual('', self.run_drive(self.game / 'Party Games.exe', ''))
        self.assertEqual({'c:', 'z:'}, set(self.links()))

    def test_the_launch_adds_it_after_the_prefix_is_ready(self):
        self.assertIn('\nprepare_prefix\nprogram_drive\n', LAUNCH.read_text())


class StorePaths(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.tool = Path(self.tmp.name) / 'compatibilitytools.d/DroidDeck-Bionic-12.8-r41-Proton'
        (self.tool / 'bionic').mkdir(parents=True)
        shutil.copy(PROTON, self.tool / 'proton')
        (self.tool / 'proton').chmod(0o755)
        (self.tool / 'bionic/launch.sh').write_text('')

    def env(self, **extra):
        values = {'DD_STORE_PROTON': str(self.tool / 'proton'), 'DDNATV_ROOT': ANDROID, 'DDNATV_BINDS': BINDS}
        values.update(extra)
        return patch.dict(os.environ, values)

    def test_a_bionic_game_gets_android_paths(self):
        with self.env():
            self.assertEqual('Z:\\data\\user\\0\\com.droiddeck.launcher\\files\\linuxfs\\root\\.cache\\droiddeck-ubisoft\\bridge-274',
                             store.windows_path('/root/.cache/droiddeck-ubisoft/bridge-274'))
            self.assertEqual('Z:\\storage\\emulated\\0\\Games\\Watch_Dogs\\bin\\Watch_Dogs.exe',
                             store.windows_path('/home/games/Watch_Dogs/bin/Watch_Dogs.exe'))

    def test_the_wrapper_names_the_same_tool(self):
        with self.env(DD_STORE_PROTON=str(self.tool / 'droiddeck-proton-wrap')):
            self.assertEqual('Z:\\storage\\emulated\\0\\Games\\a.reg', store.windows_path('/home/games/a.reg'))

    def test_other_tools_keep_guest_paths(self):
        (self.tool / 'bionic/launch.sh').unlink()
        with self.env():
            self.assertEqual('Z:\\home\\games\\a.reg', store.windows_path('/home/games/a.reg'))
        with patch.dict(os.environ, {'DD_STORE_PROTON': str(self.tool / 'proton')}):
            os.environ.pop('DDNATV_ROOT', None)
            self.assertEqual('Z:\\home\\games\\b.reg', store.windows_path('/home/games/b.reg'))

    def test_a_failing_tool_keeps_the_guest_path(self):
        (self.tool / 'proton').write_text('#!/bin/sh\nexit 1\n')
        with self.env():
            self.assertEqual('Z:\\home\\games\\c.reg', store.windows_path('/home/games/c.reg'))

    def test_other_tools_strip_the_android_rootfs_prefix(self):
        (self.tool / 'bionic/launch.sh').unlink()
        with self.env():
            self.assertEqual('Z:\\tmp\\droiddeck-ea-1\\probe.bat',
                             store.windows_path(ANDROID + '/tmp/droiddeck-ea-1/probe.bat'))
            self.assertEqual('Z:\\tmp\\droiddeck-ea-1\\probe.bat',
                             store.windows_path('/data/data/com.droiddeck.launcher/files/linuxfs/tmp/droiddeck-ea-1/probe.bat'))
            self.assertEqual('Z:\\', store.windows_path(ANDROID))
            self.assertEqual('Z:\\data\\user\\0\\com.droiddeck.launcher\\files\\linuxfs-other\\a.reg',
                             store.windows_path(ANDROID + '-other/a.reg'))
        with self.env(DDNATV_ROOT='/data/data/com.droiddeck.launcher/files/linuxfs/'):
            self.assertEqual('Z:\\tmp\\a.reg',
                             store.windows_path('/data/user/0/com.droiddeck.launcher/files/linuxfs/tmp/a.reg'))

    def test_bionic_temp_paths_resolve_to_android_tmp(self):
        with self.env():
            self.assertEqual('Z:\\data\\user\\0\\com.droiddeck.launcher\\files\\linuxfs\\tmp\\droiddeck-ea-1\\probe.bat',
                             store.windows_path('/tmp/droiddeck-ea-1/probe.bat'))


class UserProfiles(unittest.TestCase):
    """launch.sh's C:\\users\\xuser and C:\\users\\steamuser unification and safe merge."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.compat = self.root / 'compatdata/1145360'
        self.pfx = self.compat / 'pfx'
        self.users = self.pfx / 'drive_c/users'
        self.users.mkdir(parents=True)

    def _functions(self):
        text = LAUNCH.read_text()
        return text[text.index('chmod_dirs_writable() {'):text.index('prepare_prefix() {')]

    def run_unify(self, shell='sh', check=True, busy=False, **env):
        busy_stub = 'prefix_busy() { return 0; }\n' if busy else 'prefix_busy() { return 1; }\n'
        script = busy_stub + self._functions() + '\nunify_user_profiles "$1"\n'
        run_env = dict(os.environ, **env)
        return subprocess.run([shell, '-c', script, 'launch.sh', str(self.pfx)],
                              env=run_env, capture_output=True, text=True, check=check)

    def write_file(self, path, content, mtime=None, mode=None):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)
        if mtime is not None:
            os.utime(path, (mtime, mtime))
        if mode is not None:
            path.chmod(mode)
        return path

    def test_only_steamuser_creates_xuser_symlink(self):
        (self.users / 'steamuser').mkdir()
        self.run_unify()
        xuser = self.users / 'xuser'
        self.assertTrue(xuser.is_symlink())
        self.assertEqual('steamuser', os.readlink(xuser))

    def test_only_xuser_creates_steamuser_symlink(self):
        (self.users / 'xuser').mkdir()
        self.run_unify()
        steamuser = self.users / 'steamuser'
        self.assertTrue(steamuser.is_symlink())
        self.assertEqual('xuser', os.readlink(steamuser))

    def test_already_linked_is_idempotent_noop(self):
        (self.users / 'steamuser').mkdir()
        os.symlink('steamuser', self.users / 'xuser')
        res = self.run_unify()
        self.assertEqual('', res.stdout)
        self.assertEqual('steamuser', os.readlink(self.users / 'xuser'))

        (self.users / 'xuser').unlink()
        (self.users / 'steamuser').rmdir()
        (self.users / 'xuser').mkdir()
        os.symlink('xuser', self.users / 'steamuser')
        res = self.run_unify()
        self.assertEqual('', res.stdout)
        self.assertEqual('xuser', os.readlink(self.users / 'steamuser'))

    def test_dangling_xuser_symlink_is_repaired(self):
        (self.users / 'steamuser').mkdir()
        os.symlink('nonexistent', self.users / 'xuser')
        self.run_unify()
        self.assertTrue((self.users / 'xuser').is_symlink())
        self.assertEqual('steamuser', os.readlink(self.users / 'xuser'))

    def test_both_real_dirs_preserves_newer_steamuser_cloud_saves(self):
        for shell in ('sh', 'bash'):
            with self.subTest(shell=shell):
                shutil.rmtree(self.users)
                self.users.mkdir(parents=True)
                cloud_save = self.write_file(
                    self.users / 'steamuser/Documents/Saved Games/Hades/Profile1.sav',
                    'cloud-progress', mtime=1790000000)
                self.write_file(
                    self.users / 'xuser/Documents/Saved Games/Hades/Profile1.sav',
                    'stale-feb-save', mtime=1770000000)

                res = self.run_unify(shell=shell)
                self.assertIn('merged xuser into steamuser', res.stdout)
                self.assertTrue((self.users / 'xuser').is_symlink())
                self.assertEqual('steamuser', os.readlink(self.users / 'xuser'))
                self.assertEqual('cloud-progress', cloud_save.read_text())
                self.assertEqual('cloud-progress',
                                 (self.users / 'xuser/Documents/Saved Games/Hades/Profile1.sav').read_text())
                self.assertEqual([], [p.name for p in self.users.iterdir() if p.name.startswith('.xuser.dd-merged.')])
                # Running a second time is a silent no-op
                self.assertEqual('', self.run_unify(shell=shell).stdout)

    def test_both_real_dirs_merges_unique_hidden_spaced_empty_and_readonly(self):
        (self.users / 'steamuser').mkdir()
        self.write_file(
            self.users / 'xuser/Documents/Saved Games/Hades II/Profile 1.sav',
            'bionic-save', mtime=1785000000)
        self.write_file(self.users / 'xuser/.hidden-config', 'dotfile')
        self.write_file(self.users / 'xuser/..double-dot', 'doubledot')
        self.write_file(self.users / 'xuser/readonly.ini', 'ro-data', mode=0o444)
        (self.users / 'xuser/Empty Dir').mkdir(parents=True)

        self.run_unify()
        self.assertTrue((self.users / 'xuser').is_symlink())
        self.assertEqual('steamuser', os.readlink(self.users / 'xuser'))
        merged_save = self.users / 'steamuser/Documents/Saved Games/Hades II/Profile 1.sav'
        self.assertEqual('bionic-save', merged_save.read_text())
        self.assertEqual(1785000000, int(merged_save.stat().st_mtime))
        self.assertEqual('dotfile', (self.users / 'steamuser/.hidden-config').read_text())
        self.assertEqual('doubledot', (self.users / 'steamuser/..double-dot').read_text())
        self.assertEqual('ro-data', (self.users / 'steamuser/readonly.ini').read_text())
        self.assertTrue((self.users / 'steamuser/Empty Dir').is_dir())

    def test_both_real_dirs_xuser_strictly_newer_wins_over_older_readonly(self):
        self.write_file(
            self.users / 'steamuser/Saved Games/Hades II/Profile1.sav',
            'older-cloud', mtime=1780000000, mode=0o444)
        self.write_file(
            self.users / 'xuser/Saved Games/Hades II/Profile1.sav',
            'newer-bionic', mtime=1790000000)

        self.run_unify()
        target = self.users / 'steamuser/Saved Games/Hades II/Profile1.sav'
        self.assertEqual('newer-bionic', target.read_text())
        self.assertEqual([], [p.name for p in target.parent.iterdir() if '.dd-merge.' in p.name])

    def test_both_real_dirs_symlinks_inside_xuser_are_not_dereferenced(self):
        outside = self.root / 'host_desktop'
        outside.mkdir()
        secret = self.write_file(outside / 'secret.txt', 'host-file')

        (self.users / 'steamuser/Documents').mkdir(parents=True)
        (self.users / 'xuser/Documents').mkdir(parents=True)
        os.symlink(str(outside), self.users / 'xuser/Desktop')
        os.symlink('Documents', self.users / 'xuser/My Documents')
        # Existing symlink in steamuser must stay untouched even if xuser also has one
        os.symlink(str(outside), self.users / 'steamuser/ExistingLink')
        os.symlink('/nonexistent/other', self.users / 'xuser/ExistingLink')

        self.run_unify()
        desktop = self.users / 'steamuser/Desktop'
        self.assertTrue(desktop.is_symlink())
        self.assertEqual(str(outside), os.readlink(desktop))
        my_docs = self.users / 'steamuser/My Documents'
        self.assertTrue(my_docs.is_symlink())
        self.assertEqual('Documents', os.readlink(my_docs))
        self.assertEqual(str(outside), os.readlink(self.users / 'steamuser/ExistingLink'))
        self.assertEqual('host-file', secret.read_text())

    def test_failed_copy_leaves_xuser_intact_and_no_partial_files(self):
        self.write_file(self.users / 'steamuser/keep.sav', 'steam-data', mtime=1780000000)
        self.write_file(self.users / 'xuser/new.sav', 'bionic-data', mtime=1790000000)
        stub = self.root / 'stub'
        stub.mkdir()
        (stub / 'cp').write_text('#!/bin/sh\nprintf partial > "$3"\nexit 1\n')
        (stub / 'cp').chmod(0o755)

        res = self.run_unify(check=False, PATH=f'{stub}:{os.environ["PATH"]}')
        self.assertNotEqual(0, res.returncode)
        self.assertIn('merge failed; keeping xuser', res.stdout)
        self.assertFalse((self.users / 'xuser').is_symlink())
        self.assertTrue((self.users / 'xuser').is_dir())
        self.assertEqual('bionic-data', (self.users / 'xuser/new.sav').read_text())
        self.assertEqual('steam-data', (self.users / 'steamuser/keep.sav').read_text())
        self.assertEqual([], [p.name for p in (self.users / 'steamuser').iterdir() if '.dd-merge.' in p.name])

    def test_type_collision_leaves_xuser_intact(self):
        self.write_file(self.users / 'steamuser/conflict', 'file-in-steamuser')
        self.write_file(self.users / 'xuser/conflict/nested.sav', 'dir-in-xuser')

        res = self.run_unify(check=False)
        self.assertNotEqual(0, res.returncode)
        self.assertFalse((self.users / 'xuser').is_symlink())
        self.assertEqual('dir-in-xuser', (self.users / 'xuser/conflict/nested.sav').read_text())
        self.assertEqual('file-in-steamuser', (self.users / 'steamuser/conflict').read_text())

    def test_destination_dir_symlink_into_xuser_aborts_safely(self):
        save = self.write_file(
            self.users / 'xuser/Documents/Saved Games/Hades/Profile1.sav',
            'only-copy-in-xuser', mtime=1790000000)
        (self.users / 'steamuser').mkdir(parents=True)
        os.symlink('../xuser/Documents', self.users / 'steamuser/Documents')

        res = self.run_unify(check=False)
        self.assertNotEqual(0, res.returncode)
        self.assertIn('merge failed; keeping xuser', res.stdout)
        self.assertFalse((self.users / 'xuser').is_symlink())
        self.assertTrue((self.users / 'xuser').is_dir())
        self.assertEqual('only-copy-in-xuser', save.read_text())

    def test_regular_file_colliding_with_live_destination_symlink_aborts_safely(self):
        external_file = self.write_file(self.root / 'external.sav', 'older-external', mtime=1770000000)
        external_dir = self.root / 'external_dir'
        external_dir.mkdir()
        cases = (
            ('newer-file-vs-file-symlink', str(external_file)),
            ('file-vs-dir-symlink', str(external_dir)),
            ('file-vs-symlink-into-xuser', '../xuser/save.sav'),
        )
        for label, target in cases:
            with self.subTest(case=label):
                shutil.rmtree(self.users)
                self.users.mkdir(parents=True)
                (self.users / 'steamuser').mkdir()
                save = self.write_file(self.users / 'xuser/save.sav', 'newer-bionic', mtime=1790000000)
                os.symlink(target, self.users / 'steamuser/save.sav')

                res = self.run_unify(check=False)
                self.assertNotEqual(0, res.returncode)
                self.assertIn('merge failed; keeping xuser', res.stdout)
                self.assertFalse((self.users / 'xuser').is_symlink())
                self.assertEqual('newer-bionic', save.read_text())
                self.assertEqual('older-external', external_file.read_text())

    def test_busy_prefix_defers_merge_until_idle(self):
        cloud = self.write_file(self.users / 'steamuser/save.sav', 'cloud', mtime=1790000000)
        bionic = self.write_file(self.users / 'xuser/local.sav', 'bionic', mtime=1785000000)

        res = self.run_unify(busy=True)
        self.assertEqual(0, res.returncode)
        self.assertIn('deferring xuser -> steamuser merge', res.stdout)
        self.assertFalse((self.users / 'xuser').is_symlink())
        self.assertTrue((self.users / 'xuser').is_dir())
        self.assertEqual('bionic', bionic.read_text())
        self.assertFalse((self.users / 'steamuser/local.sav').exists())

        res = self.run_unify(busy=False)
        self.assertIn('merged xuser into steamuser', res.stdout)
        self.assertTrue((self.users / 'xuser').is_symlink())
        self.assertEqual('steamuser', os.readlink(self.users / 'xuser'))
        self.assertEqual('cloud', cloud.read_text())
        self.assertEqual('bionic', (self.users / 'steamuser/local.sav').read_text())

    def test_unreadable_source_dir_aborts_keeping_xuser_intact(self):
        if os.geteuid() == 0:
            self.skipTest('root bypasses 0111 directory read permissions')
        (self.users / 'steamuser').mkdir()
        locked = self.users / 'xuser/Documents/Locked'
        save = self.write_file(locked / 'Profile1.sav', 'hidden-by-0111', mtime=1790000000)
        locked.chmod(0o111)
        self.addCleanup(lambda: locked.exists() and locked.chmod(0o755))

        res = self.run_unify(check=False)
        locked.chmod(0o755)
        self.assertNotEqual(0, res.returncode)
        self.assertIn('merge failed; keeping xuser', res.stdout)
        self.assertFalse((self.users / 'xuser').is_symlink())
        self.assertEqual('hidden-by-0111', save.read_text())

    def test_readonly_subdir_in_xuser_merges_and_cleans_backup_without_touching_symlink_target(self):
        outside = self.root / 'ro_outside'
        outside.mkdir()
        outside_file = self.write_file(outside / 'keep.txt', 'untouched')
        outside.chmod(0o555)
        self.addCleanup(lambda: outside.exists() and outside.chmod(0o755))

        (self.users / 'steamuser').mkdir()
        ro_dir = self.users / 'xuser/ReadOnlyDir'
        self.write_file(ro_dir / 'save.sav', 'from-ro-dir', mtime=1790000000)
        os.symlink(str(outside), ro_dir / 'ExtLink')
        ro_dir.chmod(0o555)
        self.addCleanup(lambda: ro_dir.exists() and ro_dir.chmod(0o755))

        res = self.run_unify()
        self.assertIn('merged xuser into steamuser', res.stdout)
        self.assertNotIn('leftover backup', res.stdout)
        self.assertTrue((self.users / 'xuser').is_symlink())
        self.assertEqual('steamuser', os.readlink(self.users / 'xuser'))
        self.assertEqual('from-ro-dir', (self.users / 'steamuser/ReadOnlyDir/save.sav').read_text())
        self.assertEqual([], [p.name for p in self.users.iterdir() if p.name.startswith('.xuser.dd-merged.')])
        self.assertEqual(0o555, outside.stat().st_mode & 0o777)
        self.assertEqual('untouched', outside_file.read_text())

    def test_prefix_busy_matches_regex_metacharacters_literally(self):
        text = LAUNCH.read_text()
        fn = text[text.index('prefix_busy() {'):text.index('chmod_dirs_writable() {')]
        compat = self.root / '[Steam]/1145360'
        (compat / 'pfx').mkdir(parents=True)
        holder = subprocess.Popen(
            ['sleep', '10'],
            env=dict(os.environ, WINEPREFIX=str(compat / 'pfx')),
        )
        try:
            res = subprocess.run(
                ['sh', '-c', fn + '\nprefix_busy\n'],
                env=dict(os.environ, COMPAT=str(compat)),
                capture_output=True, text=True, check=False,
            )
            self.assertEqual(0, res.returncode)
        finally:
            holder.terminate()
            holder.wait()

    def test_prepare_prefix_unifies_already_stamped_prefix(self):
        text = LAUNCH.read_text()
        block = text[text.index('drive_z() {'):text.index('programs_left() {')]
        (self.pfx / '.droiddeck-bionic').write_text('r297\n')
        (self.compat / 'version').write_text('r297\n')
        self.write_file(self.users / 'steamuser/Saved Games/Hades II/Profile1.sav', 'cloud', mtime=1790000000)
        self.write_file(self.users / 'xuser/Saved Games/Hades II/Profile1.sav', 'stale', mtime=1770000000)

        script = block + '\nprepare_prefix\n'
        subprocess.run(['sh', '-c', script],
                       env=dict(os.environ, COMPAT=str(self.compat), VERSION='r297'),
                       capture_output=True, text=True, check=True)
        self.assertTrue((self.users / 'xuser').is_symlink())
        self.assertEqual('steamuser', os.readlink(self.users / 'xuser'))
        self.assertEqual('cloud', (self.users / 'steamuser/Saved Games/Hades II/Profile1.sav').read_text())


class WaitForPrograms(unittest.TestCase):
    """launch.sh's last wait, once the program Steam started has ended and left a game running."""

    LISTEN = 'while read -r line; do eval "$line"; echo; done'

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.compat = Path(self.tmp.name) / 'compatdata/489830'
        self.searched = Path(self.tmp.name) / 'searched'
        self.searched.touch()

    def program(self, name='SkyrimSE.exe', compat=None):
        """A process of the prefix with this name, which runs the shell commands it is told."""
        process = subprocess.Popen(['sh', '-c', self.LISTEN],
                                   env=dict(os.environ, WINEPREFIX=f'{compat or self.compat}/pfx', LISTEN=self.LISTEN),
                                   stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, bufsize=1)
        self.addCleanup(process.__exit__, None, None, None)
        self.addCleanup(process.kill)
        self.rename(process, name)
        return process

    def tell(self, process, command):
        process.stdin.write(command + '\n')
        process.stdout.readline()

    def rename(self, process, name):
        self.tell(process, f'printf %s {shlex.quote(name)} > /proc/$$/comm')

    def end(self, process):
        process.kill()
        process.wait()

    def wait(self, stubs=''):
        """Starts the wait. Each call of the result lets it go one round further (its sleep holds it until then), after
        a shell command if one is given, and says whether it is still 'running' or 'ended'."""
        text = LAUNCH.read_text()
        ready = 'prefix ready"\n}\n'
        functions = text[text.index(ready) + len(ready):text.index('stop_wine() {')]
        functions += text[text.index('game_pids() {'):text.index("# The game's windows go straight")]
        loop = next(line for line in text.splitlines() if line.startswith('while ') and 'programs_left; do sleep 2' in line)
        script = functions + ('tr() { echo >> "$SEARCHED"; command tr "$@"; }\n'
                              'sleep() { echo running; read -r then; eval "$then"; }\n'
                              'comm=skse64_loader.e; GT=; true & WP=$!; wait $WP\n') + stubs + loop + '\necho ended\n'
        shell = subprocess.Popen(['sh', '-c', script], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, bufsize=1,
                                 env=dict(os.environ, COMPAT=str(self.compat), SEARCHED=str(self.searched)))
        self.addCleanup(shell.__exit__, None, None, None)
        self.addCleanup(shell.kill)
        rounds = iter(shell.stdout.readline, '')
        waiting = []

        def next_round(then=''):
            if waiting:
                shell.stdin.write(then + '\n')
            waiting[:] = [next(rounds).strip()]
            return waiting[0]
        return next_round

    def searches(self):
        return len(self.searched.read_text())

    def test_a_running_program_is_searched_for_once(self):
        for name in ('SkyrimSE.exe', 'Game (1) b.exe', 'linker64'):
            with self.subTest(name=name):
                game = self.program(name)
                next_round = self.wait()
                self.assertEqual('running', next_round())
                first = self.searches()
                self.assertGreater(first, 0)
                self.assertEqual(['running'] * 5, [next_round() for _ in range(5)])
                self.assertEqual(first, self.searches())
                self.end(game)
                self.assertEqual('ended', next_round())

    def test_nothing_running_ends_the_wait(self):
        self.program(compat='/another/prefix')
        self.program('services.exe')
        self.assertEqual('ended', self.wait()())

    def test_a_program_that_ended_but_was_not_reaped_does_not_count(self):
        game = self.program()
        next_round = self.wait()
        self.assertEqual('running', next_round())
        game.kill()
        os.waitid(os.P_PID, game.pid, os.WEXITED | os.WNOWAIT)
        self.assertEqual('ended', next_round())

    def test_the_wait_goes_on_for_another_program_whichever_ends_first(self):
        for order in (0, 1), (1, 0):
            with self.subTest(order=order):
                programs = self.program('launcher.exe'), self.program()
                next_round = self.wait()
                self.assertEqual('running', next_round())
                self.end(programs[order[0]])
                self.assertEqual(['running'] * 2, [next_round(), next_round()])
                self.end(programs[order[1]])
                self.assertEqual('ended', next_round())

    def test_a_new_name_is_looked_at_again(self):
        process = self.program('linker64')
        next_round = self.wait()
        self.assertEqual('running', next_round())
        self.rename(process, 'CrBrowserMain')
        self.assertEqual('running', next_round())
        self.rename(process, 'explorer.exe')
        self.assertEqual('ended', next_round())

    def test_a_name_taken_during_the_search_is_looked_at_again(self):
        process = self.program('linker64')
        next_round = self.wait('exec 3<&0; read() { command read "$@" || return; '
                               f'[ "$2 $q$held" = "c {process.pid}" ] || return 0; '
                               'held=1; echo name checked; command read -r go <&3; }\n')
        self.assertEqual('name checked', next_round())
        self.rename(process, 'services.exe')
        self.assertEqual('running', next_round())
        self.assertEqual('ended', next_round())

    def test_a_program_that_starts_another_outside_the_prefix_does_not_count(self):
        process = self.program()
        next_round = self.wait()
        self.assertEqual('running', next_round())
        self.tell(process, 'exec env -u WINEPREFIX sh -c "echo; $LISTEN"')
        self.rename(process, 'SkyrimSE.exe')
        self.assertEqual('ended', next_round())

    def test_a_later_process_with_the_same_number_does_not_count(self):
        game = self.program()
        time.sleep(.05)  # start times in /proc have a resolution of 10 ms
        other = self.program(compat='/another/prefix')
        next_round = self.wait()
        self.assertEqual('running', next_round())
        self.end(game)
        environment = Path(f'/proc/{other.pid}/stat').read_text().split()[-3]
        self.assertEqual('ended', next_round(f'LEFT="{other.pid} ${{LEFT#* }}"; LEFT="${{LEFT% *}} {environment}"'))


class InterruptedPrefixSetup(unittest.TestCase):
    PROTON = '11.0-100'

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.compat = self.root / 'compatdata/10'
        self.pfx = self.compat / 'pfx'
        self.system32 = self.pfx / 'drive_c/windows/system32'
        self.system32.mkdir(parents=True)
        (self.pfx / 'system.reg').write_text('')
        (self.compat / 'version').write_text(self.PROTON + '\n')
        self.builtins = self.root / 'tool/files/lib/wine/aarch64-windows'
        self.builtins.mkdir(parents=True)
        for name in ('a.dll', 'b.dll'):
            (self.builtins / name).write_text('bionic')
            (self.system32 / name).write_text('Wine builtin DLL proton')

    def script(self, wine='true', link=''):
        text = LAUNCH.read_text()
        block = text[text.index('is_builtin() {'):text.index('programs_left() {')]
        return dict(
            args=['sh', '-c', f'wine_() {{ {wine}; }}\nwineserver_() {{ true; }}\n{block}\n{link}\nprepare_prefix\n'],
            env=dict(os.environ, COMPAT=str(self.compat), VERSION='bionic-2', F=str(self.root / 'tool/files'),
                     TOOL=str(self.root / 'tool')), text=True)

    def prepare(self, wine='true', link=''):
        return subprocess.run(**self.script(wine, link), capture_output=True, check=False).returncode

    def version(self):
        return (self.compat / 'version').read_text().strip()

    def stamp(self):
        return self.pfx / '.droiddeck-bionic'

    def linked(self):
        return [n for n in ('a.dll', 'b.dll') if (self.system32 / n).is_symlink()]

    def test_killed_after_linking_no_longer_claims_the_other_proton(self):
        self.assertNotEqual(0, self.prepare(wine='kill -9 $$'))
        self.assertEqual(['a.dll', 'b.dll'], self.linked())
        self.assertNotEqual(self.PROTON, self.version())
        self.assertTrue((self.compat / 'tracked_files').exists())
        self.assertFalse(self.stamp().exists())

    def test_killed_while_linking_is_finished_by_the_next_launch(self):
        half = 'link_dir() { ln -sf "$F/lib/wine/aarch64-windows/a.dll" "$W/system32/a.dll"; kill -9 $$; }'
        self.assertNotEqual(0, self.prepare(link=half))
        self.assertEqual(['a.dll'], self.linked())
        self.assertNotEqual(self.PROTON, self.version())
        self.assertEqual(0, self.prepare())
        self.assertEqual(['a.dll', 'b.dll'], self.linked())
        self.assertEqual('bionic-2', self.stamp().read_text().strip())

    def test_old_stamp_does_not_hide_an_interrupted_return_to_this_tool(self):
        self.stamp().write_text('bionic-2\n')
        self.assertNotEqual(0, self.prepare(link='link_dir() { kill -9 $$; }'))
        self.assertEqual([], self.linked())
        self.assertEqual(0, self.prepare())
        self.assertEqual(['a.dll', 'b.dll'], self.linked())

    def test_finished_prefix_is_left_alone(self):
        self.assertEqual(0, self.prepare())
        self.assertEqual(0, self.prepare(wine='kill -9 $$', link='link_dir() { kill -9 $$; }'))

    def test_redistributable_runtimes_are_writable_copies_and_native_ones_stay(self):
        for name in ('msvcp140.dll', 'vcruntime140.dll'):
            (self.builtins / name).write_text('Wine builtin DLL bionic')
            (self.builtins / name).chmod(0o444)
        (self.system32 / 'msvcp140.dll').symlink_to(self.builtins / 'msvcp140.dll')
        (self.system32 / 'vcruntime140.dll').write_text('native')
        self.assertEqual(0, self.prepare())
        copied = self.system32 / 'msvcp140.dll'
        self.assertFalse(copied.is_symlink())
        self.assertTrue(copied.stat().st_mode & 0o200)
        copied.write_text('installed')
        self.assertEqual('Wine builtin DLL bionic', (self.builtins / 'msvcp140.dll').read_text())
        self.assertEqual('native', (self.system32 / 'vcruntime140.dll').read_text())
        self.assertEqual(['a.dll', 'b.dll'], self.linked())
        self.assertEqual([], list(self.system32.glob('*.dd-new')))

    def test_runtime_copies_survive_an_interrupted_copy_and_are_made_once_per_tool(self):
        (self.builtins / 'msvcp140.dll').write_text('Wine builtin DLL bionic')
        (self.builtins / 'msvcp140.dll').chmod(0o444)
        copied = self.system32 / 'msvcp140.dll'
        partial = self.system32 / 'msvcp140.dll.dd-new'
        partial.write_text('Wine')
        partial.chmod(0o444)
        self.assertEqual(0, self.prepare())
        self.assertFalse(partial.exists())
        self.assertEqual('Wine builtin DLL bionic', copied.read_text())
        first = copied.stat().st_ino
        self.assertEqual(0, self.prepare())
        self.assertEqual(first, copied.stat().st_ino)
        self.stamp().write_text('older')
        self.assertEqual(0, self.prepare())
        self.assertNotEqual(first, copied.stat().st_ino)
        self.assertTrue(copied.stat().st_mode & 0o200)

    @contextlib.contextmanager
    def broken_command(self, name, target, partly=':', end='exit 1'):
        with tempfile.TemporaryDirectory(dir=self.root) as tools:
            shim, calls = Path(tools) / name, Path(tools) / 'calls'
            shim.write_text(f'#!/bin/sh\ncase "$*" in *"{target}") echo hit >> "{calls}"; {partly}; {end} ;; esac\n'
                            f'exec {shutil.which(name)} "$@"\n')
            shim.chmod(0o755)
            yield f'PATH={tools}:$PATH'
            self.assertTrue(calls.exists(), f'{name} was never called for {target}')

    def assert_unfinished(self, broken):
        self.assertEqual(0, self.prepare(link=broken))
        self.assertFalse(self.stamp().exists())
        self.assertEqual([], list(self.system32.glob('*.dd-new')))

    def assert_finished(self):
        self.assertEqual(0, self.prepare())
        self.assertEqual('bionic-2', self.stamp().read_text().strip())
        self.assertEqual(['a.dll', 'b.dll'], self.linked())
        self.assertEqual([], list(self.system32.glob('*.dd-new')))

    def test_failed_runtime_copy_keeps_the_old_file_and_is_finished_by_the_next_launch(self):
        names = ('msvcp140.dll', 'vcruntime140.dll', 'ucrtbase.dll')
        for name in names:
            (self.builtins / name).write_text('Wine builtin DLL bionic')
        linked, copied, native = (self.system32 / name for name in names)
        steps = [('cp', 'printf half > "$2"', '.dd-new'), ('chmod', ':', '.dd-new'), ('mv', ':', '')]
        for step, partly, suffix in steps:
            for name in ('msvcp140.dll', 'vcruntime140.dll'):
                with self.subTest(step=step, name=name):
                    self.stamp().unlink(missing_ok=True)
                    for path in (linked, copied, native):
                        path.unlink(missing_ok=True)
                    linked.symlink_to(self.builtins / 'msvcp140.dll')
                    copied.write_text('Wine builtin DLL proton')
                    native.write_text('native')
                    with self.broken_command(step, f'/system32/{name}{suffix}', partly) as broken:
                        self.assert_unfinished(broken)
                    if name == 'msvcp140.dll':
                        self.assertEqual(str(self.builtins / name), os.readlink(linked))
                    else:
                        self.assertEqual('Wine builtin DLL proton', copied.read_text())
                    self.assertEqual('native', native.read_text())
                    self.assertEqual(['a.dll', 'b.dll'], self.linked())
                    self.assert_finished()
                    self.assertFalse(linked.is_symlink())
                    self.assertEqual('Wine builtin DLL bionic', copied.read_text())
                    self.assertEqual('native', native.read_text())

    def test_failed_link_keeps_the_old_entry_and_is_finished_by_the_next_launch(self):
        old = self.root / 'old.dll'
        old.write_text('old tool')
        path = self.system32 / 'a.dll'
        for step, suffix in (('ln', '.dd-new'), ('mv', '')):
            for kind in ('builtin', 'link'):
                with self.subTest(step=step, kind=kind):
                    self.stamp().unlink(missing_ok=True)
                    path.unlink(missing_ok=True)
                    path.symlink_to(old) if kind == 'link' else path.write_text('Wine builtin DLL proton')
                    with self.broken_command(step, f'/system32/a.dll{suffix}') as broken:
                        self.assert_unfinished(broken)
                    self.assertEqual('old tool' if kind == 'link' else 'Wine builtin DLL proton', path.read_text())
                    self.assertTrue((self.system32 / 'b.dll').is_symlink())
                    self.assert_finished()
                    self.assertEqual('bionic', path.read_text())
        self.assertEqual('old tool', old.read_text())

    def test_failed_new_link_is_finished_by_the_next_launch(self):
        for path in (self.system32 / 'a.dll', self.pfx / 'dosdevices/c:', self.pfx / 'dosdevices/z:'):
            with self.subTest(link=path.name):
                self.stamp().unlink(missing_ok=True)
                path.unlink(missing_ok=True)
                with self.broken_command('ln', str(path)) as broken:
                    self.assert_unfinished(broken)
                self.assertFalse(path.is_symlink())
                self.assert_finished()
                self.assertTrue(path.is_symlink())

    def test_link_to_a_folder_is_replaced_and_the_folder_left_alone(self):
        folder = self.root / 'folder'
        folder.mkdir()
        (self.system32 / 'a.dll').unlink()
        (self.system32 / 'a.dll').symlink_to(folder)
        self.assert_finished()
        self.assertEqual([], list(folder.iterdir()))

    def test_failed_settings_import_is_finished_by_the_next_launch(self):
        self.assertEqual(0, self.prepare(wine='false'))
        self.assertFalse(self.stamp().exists())
        self.assert_finished()

    def template(self):
        template = self.root / 'tool/files/default_pfx'
        (template / 'drive_c/windows/system32').mkdir(parents=True)
        (template / 'drive_c/windows/win.ini').write_text('template')
        (template / 'drive_c/windows/system32/b.dll').write_text('Wine builtin DLL template')
        (template / 'system.reg').write_text('template registry')
        (template / 'user.reg').write_text('template user')
        return template

    def marker(self):
        return self.compat / '.droiddeck-bionic-template'

    def assert_no_template_left(self):
        self.assertFalse(self.marker().exists())
        self.assertFalse((self.compat / 'pfx.dd-new').exists())

    def test_template_copy_that_dies_after_the_registry_is_completed_by_the_next_launch(self):
        self.template()
        partly = 'mkdir -p "$3"; printf half > "$3/system.reg"'
        for end in ('exit 1', 'kill -9 $PPID'):
            for wine in ('true', 'mkdir -p "$P"; printf own > "$P/system.reg"'):
                with self.subTest(end=end, wine=wine):
                    shutil.rmtree(self.compat)
                    self.compat.mkdir()
                    with self.broken_command('cp', 'pfx.dd-new', partly, end) as broken:
                        self.assertEqual(end == 'exit 1', self.prepare(link=broken, wine=wine) == 0)
                    self.assertFalse(self.stamp().exists())
                    self.assertTrue(self.marker().exists())
                    kept = end == 'exit 1' and wine != 'true'
                    self.assertEqual(kept, (self.pfx / 'system.reg').exists())
                    self.assert_finished()
                    self.assertEqual('own' if kept else 'template registry', (self.pfx / 'system.reg').read_text())
                    self.assertEqual('template user', (self.pfx / 'user.reg').read_text())
                    self.assertEqual('template', (self.pfx / 'drive_c/windows/win.ini').read_text())
                    self.assert_no_template_left()

    def test_overlapping_launches_take_turns_with_the_template(self):
        self.template()
        shutil.rmtree(self.compat)
        self.compat.mkdir()
        moving = self.root / 'moving'
        slow = f'mv() {{ touch "{moving}"; sleep 0.5; command mv "$@"; }}'
        first = subprocess.Popen(**self.script(link=slow), stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        self.addCleanup(first.communicate)
        deadline = time.monotonic() + 10
        while not moving.exists() and time.monotonic() < deadline:
            time.sleep(0.01)
        self.assertTrue(moving.exists())
        second = subprocess.run(**self.script(), capture_output=True, check=False)
        self.assertEqual(0, second.returncode)
        self.assertNotIn('new prefix', second.stdout)
        self.assertEqual(0, first.wait(20))
        self.assertEqual('template registry', (self.pfx / 'system.reg').read_text())
        self.assertEqual('template user', (self.pfx / 'user.reg').read_text())
        self.assertEqual('template', (self.pfx / 'drive_c/windows/win.ini').read_text())
        self.assert_finished()
        self.assert_no_template_left()

    def test_a_wine_process_left_running_does_not_keep_the_next_launch_waiting(self):
        self.assertEqual(0, self.prepare(wine='{ sleep 5 >/dev/null 2>&1 & }'))
        self.stamp().unlink()
        started = time.monotonic()
        self.assertEqual(0, self.prepare())
        self.assertLess(time.monotonic() - started, 4)
        self.assert_finished()

    def test_nothing_is_linked_while_the_version_file_cannot_be_written(self):
        version = self.compat / 'version'
        version.unlink()
        version.mkdir()
        self.assertEqual(0, self.prepare())
        self.assertEqual([], self.linked())
        self.assertFalse(self.stamp().exists())
        version.rmdir()
        self.assert_finished()

    def test_template_move_that_dies_midway_is_completed_by_the_next_launch(self):
        self.template()
        for end in ('exit 1', 'kill -9 $PPID'):
            with self.subTest(end=end):
                shutil.rmtree(self.compat)
                self.compat.mkdir()
                with self.broken_command('mv', 'pfx/user.reg', end=end) as broken:
                    self.assertEqual(end == 'exit 1', self.prepare(link=broken) == 0)
                self.assertTrue((self.pfx / 'system.reg').exists())
                self.assertFalse(self.stamp().exists())
                self.assert_finished()
                self.assertEqual('template user', (self.pfx / 'user.reg').read_text())
                self.assert_no_template_left()

    def test_template_only_adds_missing_files_to_a_folder_that_has_saves(self):
        template = self.template()
        for name in ('kept.sav', 'elsewhere/new.ini'):
            path = template / 'drive_c/users/xuser' / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text('template')
        outside = self.root / 'outside'
        outside.mkdir()
        user = self.pfx / 'drive_c/users/xuser'
        user.mkdir(parents=True)
        (user / 'kept.sav').write_text('mine')
        (user / 'elsewhere').symlink_to(outside)
        (self.pfx / 'system.reg').unlink()
        self.assert_finished()
        self.assertEqual('mine', (user / 'kept.sav').read_text())
        self.assertEqual([], list(outside.iterdir()))
        self.assertEqual('template registry', (self.pfx / 'system.reg').read_text())
        self.assert_no_template_left()

    def test_existing_prefix_is_not_taken_for_a_partial_template_copy(self):
        self.template()
        (self.pfx / 'system.reg').write_text('user registry')
        self.assert_finished()
        self.assertEqual('user registry', (self.pfx / 'system.reg').read_text())
        self.assertFalse((self.pfx / 'user.reg').exists())
        self.assertFalse((self.pfx / 'drive_c/windows/win.ini').exists())
        self.assert_no_template_left()

    def test_shipped_windows_builtins_are_read_only_except_restored_fex(self):
        build = (TOOLS / 'bionic-runtime/build.sh').read_text()
        line = next(l for l in build.splitlines() if l.startswith('find ') and 'chmod a-w' in l)
        tool = self.root / 'tool'
        files = {'aarch64-windows/a.dll': False, 'dxvk/i386-windows/d3d9.dll': False,
                 'aarch64-windows/libarm64ecfex.dll': True, 'aarch64-unix/ntdll.so': True}
        for rel in files:
            path = tool / 'files/lib/wine' / rel
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text('x')
            path.chmod(0o644)
        subprocess.run(['sh', '-c', line], env=dict(os.environ, T=str(tool)), check=True)
        for rel, writable in files.items():
            self.assertEqual(writable, bool((tool / 'files/lib/wine' / rel).stat().st_mode & 0o222), rel)


if __name__ == '__main__':
    unittest.main()
