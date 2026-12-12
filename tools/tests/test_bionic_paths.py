import importlib.machinery
import importlib.util
import os
import re
import runpy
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

    def test_start_without_steam_reaches_wine(self):
        text = LAUNCH.read_text()
        block = text[text.index('KEEP="'):text.index('export PATH=/system/bin')]
        env = dict(PATH=os.environ['PATH'], DROIDDECK_BIONIC_KEEP='PATH', DROIDDECK_NO_STEAM='1')
        result = subprocess.run(['sh', '-c', block + 'env\n'], env=env, text=True, capture_output=True, check=True)
        self.assertIn('DROIDDECK_NO_STEAM=1', result.stdout.splitlines())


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
        self.assertIn('DXVK_LOG_PATH|VKD3D_LOG_FILE|MESA_LOG_FILE) ;;', text)
        self.assertIn('DXVK_LOG_PATH=${DXVK_LOG_PATH:-$COMPAT}', text)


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


class Profiles(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.compat = Path(self.tmp.name) / 'compatdata/1030300'
        self.users = self.compat / 'pfx/drive_c/users'
        self.users.mkdir(parents=True)
        (self.compat / 'pfx/system.reg').write_text('')

    def link_profiles(self, busy=False):
        text = LAUNCH.read_text()
        functions = text[text.index('merge_into() {'):text.index('prepare_prefix() {')]
        stub = 'prefix_busy() { %s; }\n' % ('true' if busy else 'false')
        return subprocess.run(['sh', '-c', stub + functions + 'link_profiles'], env=dict(os.environ, COMPAT=str(self.compat)),
                              capture_output=True, text=True, check=False).stdout

    def link_profiles_unlocked(self):
        text = LAUNCH.read_text()
        functions = text[text.index('merge_into() {'):text.index('prepare_prefix() {')]
        subprocess.run(['sh', '-c', functions + 'merge_profiles "$COMPAT/pfx/drive_c/users"'],
                       env=dict(os.environ, COMPAT=str(self.compat)), capture_output=True, check=True)

    def write(self, path, text, age=0):
        path = self.users / path
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)
        if age:
            t = time.time() - age
            os.utime(path, (t, t))

    def read(self, path):
        return (self.users / path).read_text()

    def tree(self):
        return sorted(str(p.relative_to(self.users)) for p in self.users.rglob('*'))

    def test_a_cloud_save_written_before_the_first_start_reaches_the_game(self):
        save = 'AppData/LocalLow/Team Cherry/Hollow Knight Silksong/55176538/user1.dat'
        self.write('steamuser/' + save, 'cloud')
        self.write('steamuser/Documents/.a', 'cloud-hidden')
        self.write('xuser/AppData/LocalLow/Team Cherry/Hollow Knight Silksong/Player.log', 'log')
        self.write('xuser/Documents/.hidden', 'hidden')
        self.write('xuser/Documents/..dots', 'dots')
        out = self.link_profiles()
        self.assertEqual('steamuser', os.readlink(self.users / 'xuser'))
        self.assertFalse((self.users / 'steamuser').is_symlink())
        self.assertEqual(('cloud', 'log', 'cloud-hidden', 'hidden', 'dots'),
                         (self.read('xuser/' + save), self.read('xuser/AppData/LocalLow/Team Cherry/Hollow Knight Silksong/Player.log'),
                          self.read('xuser/Documents/.a'), self.read('xuser/Documents/.hidden'), self.read('xuser/Documents/..dots')))
        self.assertFalse((self.users / 'xuser.unlinked').exists())
        self.assertIn('merged into steamuser\n', out)

    def test_the_newer_of_two_clashing_files_wins_and_the_older_is_kept(self):
        self.write('steamuser/AppData/Roaming/Game/cloud-newer.dat', 'cloud', age=0)
        self.write('xuser/AppData/Roaming/Game/cloud-newer.dat', 'local', age=3600)
        self.write('steamuser/AppData/Roaming/Game/local-newer.dat', 'cloud', age=3600)
        self.write('xuser/AppData/Roaming/Game/local-newer.dat', 'local', age=0)
        self.write('xuser/AppData/Roaming/Game/settings.ini', 'settings')
        out = self.link_profiles()
        self.assertEqual(('cloud', 'local', 'settings'),
                         tuple(self.read('xuser/AppData/Roaming/Game/' + f) for f in ('cloud-newer.dat', 'local-newer.dat', 'settings.ini')))
        self.assertEqual(('local', 'cloud'),
                         tuple(self.read('xuser.unlinked/AppData/Roaming/Game/' + f) for f in ('cloud-newer.dat', 'local-newer.dat')))
        self.assertEqual(['cloud-newer.dat', 'local-newer.dat'], sorted(os.listdir(self.users / 'xuser.unlinked/AppData/Roaming/Game')))
        self.assertIn('older copies kept in xuser.unlinked\n', out)

    def test_repeated_repairs_lose_no_copy(self):
        for i in range(3):
            if i:
                os.unlink(self.users / 'xuser')
            self.write('steamuser/Game/save', f'cloud-{i}', age=7200 - i * 60)
            self.write('xuser/Game/save', f'local-{i}', age=3600 - i * 60)
            self.link_profiles()
        self.assertEqual('local-2', self.read('xuser/Game/save'))
        self.assertEqual({'cloud-0', 'cloud-1', 'cloud-2'},
                         {f.read_text() for f in self.users.glob('xuser.unlinked*/**/save')})

    def test_what_a_later_repair_cannot_merge_into_the_kept_folder_is_kept_beside_it(self):
        self.write('steamuser/Game/save', 'cloud')
        self.write('steamuser/same', 'cloud')
        self.write('xuser.unlinked/Game', 'a file where xuser has a folder')
        self.write('xuser.unlinked/same', 'kept', age=60)
        self.write('xuser/Game/save', 'local', age=3600)
        self.write('xuser/same', 'other', age=600)
        self.write('steamuser/fresh', 'cloud')
        self.write('xuser/fresh', 'older', age=600)
        self.link_profiles()
        self.assertEqual('steamuser', os.readlink(self.users / 'xuser'))
        [extra] = [n for n in os.listdir(self.users) if n.startswith('xuser.unlinked.')]
        self.assertEqual(('local', 'other', 'kept'),
                         (self.read(extra + '/xuser/Game/save'), self.read(extra + '/xuser/same'), self.read('xuser.unlinked/same')))
        self.assertEqual('older', self.read('xuser.unlinked/fresh'))

    def test_the_newer_file_wins_beside_any_other_name(self):
        self.write('steamuser/Game/save', 'cloud', age=3600)
        self.write('xuser/Game/save', 'local')
        self.write('xuser/Game/save.dd-older', 'precious')
        self.link_profiles()
        self.assertEqual(('precious', 'local', 'cloud'),
                         (self.read('xuser/Game/save.dd-older'), self.read('xuser/Game/save'), self.read('xuser.unlinked/Game/save')))

    def test_links_inside_a_profile_are_moved_and_never_followed(self):
        outside = Path(self.tmp.name) / 'outside'
        outside.mkdir()
        (outside / 'theirs').write_text('theirs')
        self.write('steamuser/Game/cloud', 'cloud')
        (self.users / 'xuser').mkdir()
        os.symlink(outside, self.users / 'xuser/Game')
        os.symlink('missing', self.users / 'xuser/dangling')
        self.link_profiles()
        self.assertEqual(['theirs'], os.listdir(outside))
        self.assertTrue((self.users / 'steamuser/dangling').is_symlink())
        self.assertTrue((self.users / 'xuser.unlinked/Game').is_symlink())

    def test_one_profile_gets_a_link_to_it(self):
        for real, link in (('steamuser', 'xuser'), ('xuser', 'steamuser')):
            with self.subTest(real=real):
                shutil.rmtree(self.users)
                self.write(real + '/AppData/LocalLow/save', real)
                self.assertEqual('', self.link_profiles())
                self.assertEqual(real, os.readlink(self.users / link))
                self.assertEqual(real, self.read(link + '/AppData/LocalLow/save'))

    def test_linked_profiles_are_left_alone(self):
        for real, link in (('steamuser', 'xuser'), ('xuser', 'steamuser')):
            with self.subTest(real=real):
                shutil.rmtree(self.users)
                self.write(real + '/AppData/LocalLow/save', 'cloud')
                os.symlink(real, self.users / link)
                before = self.tree()
                self.assertEqual('', self.link_profiles())
                self.assertEqual(before, self.tree())

    def test_profiles_of_a_busy_prefix_are_not_merged(self):
        self.write('steamuser/Game/save', 'cloud')
        self.write('xuser/Game/save', 'local')
        before = self.tree()
        self.assertEqual('', self.link_profiles(busy=True))
        self.assertEqual(before, self.tree())

    def test_a_second_setup_waits_for_the_first_merge_and_finds_nothing_to_redo(self):
        self.write('steamuser/Game/save', 'cloud', age=3600)
        self.write('xuser/Game/save', 'local')
        lock = open(self.compat / '.droiddeck-profiles.lock', 'w')
        subprocess.run(['flock', '-x', str(lock.fileno())], pass_fds=(lock.fileno(),), check=True)
        text = LAUNCH.read_text()
        functions = text[text.index('merge_into() {'):text.index('prepare_prefix() {')]
        second = subprocess.Popen(['sh', '-c', 'prefix_busy() { false; }\n' + functions + 'link_profiles'],
                                  env=dict(os.environ, COMPAT=str(self.compat)), stdout=subprocess.PIPE, text=True)
        time.sleep(0.3)
        self.assertIsNone(second.poll())
        self.link_profiles_unlocked()
        lock.close()
        self.assertEqual('', second.communicate(timeout=10)[0])
        self.assertEqual(('local', 'cloud'), (self.read('xuser/Game/save'), self.read('xuser.unlinked/Game/save')))

    def test_nothing_is_linked_before_the_template_is_copied(self):
        (self.compat / 'pfx/system.reg').unlink()
        self.write('steamuser/Game/save', 'cloud')
        self.assertEqual('', self.link_profiles())
        self.assertEqual(['steamuser'], os.listdir(self.users))

    @unittest.skipIf(os.geteuid() == 0, 'root ignores permissions')
    def test_a_failed_move_leaves_both_profiles_as_they_were(self):
        self.write('steamuser/Game/save', 'cloud')
        self.write('xuser/Game/save', 'local', age=3600)
        self.write('xuser/Other/file', 'other')
        (self.users / 'steamuser').chmod(0o555)
        self.addCleanup((self.users / 'steamuser').chmod, 0o755)
        out = self.link_profiles()
        self.assertIn('could not be moved into steamuser', out)
        self.assertFalse((self.users / 'xuser').is_symlink())
        self.assertEqual(('local', 'other'), (self.read('xuser/Game/save'), self.read('xuser/Other/file')))

    @unittest.skipIf(os.geteuid() == 0, 'root ignores permissions')
    def test_a_move_failing_after_others_succeeded_loses_no_file(self):
        self.write('steamuser/B/cloud', 'cloud')
        self.write('xuser/A/save', 'moved')
        self.write('xuser/B/save', 'stuck')
        (self.users / 'steamuser/B').chmod(0o555)
        self.addCleanup((self.users / 'steamuser/B').chmod, 0o755)
        self.assertIn('could not be moved into steamuser', self.link_profiles())
        self.assertFalse((self.users / 'xuser').is_symlink())
        self.assertEqual(('moved', 'stuck', 'cloud'),
                         (self.read('steamuser/A/save'), self.read('xuser/B/save'), self.read('steamuser/B/cloud')))
        (self.users / 'steamuser/B').chmod(0o755)
        self.link_profiles()
        self.assertEqual('steamuser', os.readlink(self.users / 'xuser'))
        self.assertEqual(('moved', 'stuck'), (self.read('xuser/A/save'), self.read('xuser/B/save')))

    def test_prepare_prefix_links_on_every_launch_and_after_a_new_template(self):
        text = LAUNCH.read_text()
        body = text[text.index('prepare_prefix() {'):text.index('\n}\n', text.index('prepare_prefix() {'))]
        early_return, template = body.index('then return 0; fi'), body.index('cp -a "$F/default_pfx/."')
        calls = [i for i in range(len(body)) if body.startswith('\n  link_profiles\n', i)]
        self.assertEqual(2, len(calls))
        self.assertLess(calls[0], early_return)
        self.assertLess(template, calls[1])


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


if __name__ == '__main__':
    unittest.main()
