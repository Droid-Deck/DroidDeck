import hashlib
import os
from pathlib import Path
import shutil
import signal
import subprocess
import tempfile
import time
import unittest
import zipfile


SCRIPT = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin/droiddeck-steam-install'
CDNS = ['https://client-update.steamstatic.com',
        'https://client-update.akamai.steamstatic.com',
        'https://client-update.fastly.steamstatic.com']


class SteamInstallTest(unittest.TestCase):
    parallel = '1'

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.home = self.root / 'home'
        self.home.mkdir()
        self.data = self.root / 'data'
        self.steam = self.data / 'Steam'
        self.cdn = self.root / 'cdn'
        self.cdn.mkdir()
        self.requests = self.root / 'requests'
        self.bin = self.root / 'bin'
        self.bin.mkdir()
        curl = self.bin / 'curl'
        curl.write_text('''#!/usr/bin/env python3
import os, sys
args = sys.argv[1:]
url = next(a for a in args if a.startswith('https://'))
out = args[args.index('-o') + 1]
name = url.rsplit('/', 1)[1]
offset = os.path.getsize(out) if '-C' in args and os.path.exists(out) else 0
probe = out == '/dev/null'
with open(os.environ['TEST_REQUESTS'] + ('.probes' if probe else ''), 'a') as log:
    log.write(url + '\\n')
if not probe:
    with open(os.environ['TEST_REQUESTS'] + '.offsets', 'a') as log:
        log.write(f'{name} {offset}\\n')
def done(status, code='200'):
    if '-w' in args:
        sys.stdout.write(code)
    sys.exit(status)
host_fail = os.environ.get('TEST_FAIL_HOST')
if host_fail and host_fail in url:
    done(22, '000')
fast = os.environ.get('TEST_FAST_HOST')
if probe and fast and fast in url:
    done(28, '5000000')
action = []
plan = os.environ.get('TEST_PLAN')
if plan and os.path.exists(plan) and '-r' not in args:
    import fcntl
    with open(plan + '.lock', 'w') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        lines = open(plan).read().splitlines()
        for n, line in enumerate(lines):
            if line.split()[0] == name:
                action = line.split()[1:]
                del lines[n]
                open(plan, 'w').write(''.join(l + '\\n' for l in lines))
                break
if action[:1] == ['fail']:
    done(int(action[1]), '000')
if action[:1] == ['http']:
    done(22, action[1])
if action[:1] == ['killworker']:
    import signal
    os.kill(os.getppid(), signal.SIGKILL)
    import time
    time.sleep(6)
if action[:1] == ['norange'] and offset:
    done(33)
import time
time.sleep(float(os.environ.get('TEST_SLEEP', '0')))
source = os.path.join(os.environ['TEST_CDN'], name)
if not os.path.exists(source):
    done(22, '404')
data = open(source, 'rb').read()
end = int(action[1]) if action[:1] == ['cut'] else len(data)
with open(out, 'ab' if offset else 'wb') as target:
    target.write(data[offset:end])
done(28 if end < len(data) else 0)
''')
        curl.chmod(0o755)
        self.plan = self.root / 'plan'
        if shutil.which('sha256sum') is None:
            sha = self.bin / 'sha256sum'
            sha.write_text('#!/bin/bash\nexec shasum -a 256 "$@"\n')
            sha.chmod(0o755)
        if shutil.which('sha1sum') is None:
            sha1 = self.bin / 'sha1sum'
            sha1.write_text('#!/bin/bash\nexec shasum -a 1 "$@"\n')
            sha1.chmod(0o755)
        self.env = dict(os.environ, HOME=str(self.home), XDG_DATA_HOME=str(self.data),
                        PATH=str(self.bin) + os.pathsep + os.environ['PATH'],
                        TEST_CDN=str(self.cdn), TEST_REQUESTS=str(self.requests),
                        TEST_PLAN=str(self.plan), DD_STEAM_RETRY_DELAYS='0 0 0',
                        DD_STEAM_PARALLEL=self.parallel)
        for channel in ('steamdeck_publicbeta', 'steamdeck_stable'):
            self.publish_client(channel)

    def publish_client(self, channel, version='123456'):
        name = channel or 'plain'
        archive = self.cdn / (name + '.zip')
        with zipfile.ZipFile(archive, 'w') as package:
            package.writestr('steamrtarm64/steam', name)
            package.writestr('linuxarm64/wrapper', 'wrapper')
        digest = hashlib.sha256(archive.read_bytes()).hexdigest()
        (self.cdn / ('steam_client_' + (channel + '_' if channel else '') + 'linuxarm64')).write_text(
            f'"linuxarm64"\n{{\n\t"version" "{version}"\n'
            '\t"client_linuxarm64_linuxarm64"\n\t{\n'
            f'\t\t"file" "{archive.name}"\n\t\t"sha2" "{digest}"\n'
            '\t}\n}\n')

    def install(self, fail_host=None, *args, timeout=None, **extra):
        env = self.env if fail_host is None else dict(self.env, TEST_FAIL_HOST=fail_host)
        try:
            return subprocess.run(['bash', str(SCRIPT), *args], env=dict(env, **extra), text=True, capture_output=True,
                                  timeout=timeout)
        except subprocess.TimeoutExpired:
            self.fail(f'the installer did not finish within {timeout} s')

    def channel(self, **extra):
        result = self.install(None, '--channel', **extra)
        self.assertEqual(0, result.returncode, result.stderr)
        return result.stdout.strip()

    def assert_installed(self, channel='steamdeck_publicbeta', fail_host=None, expected=None, **extra):
        result = self.install(fail_host, **extra)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(channel + '\n', (self.steam / 'package/beta').read_text())
        self.assertEqual('123456\n', (self.steam / 'package/droiddeck-installed').read_text())
        client = self.steam / 'steamrtarm64/steam'
        self.assertTrue(os.access(client, os.X_OK))
        self.assertEqual(channel, client.read_text())
        self.assertEqual((self.steam / 'linuxarm64').resolve(), (self.home / '.steam/sdkarm64').resolve())
        if expected is None:
            expected = ([CDNS[0] + '/steam_client_' + channel + '_linuxarm64']
                        + [CDNS[0] + '/' + channel + '.zip'])
        self.assertEqual(expected, self.requests.read_text().splitlines())
        return result

    def test_downloads_the_deck_beta_client(self):
        self.assert_installed()
        self.assertEqual([cdn + '/steamdeck_publicbeta.zip' for cdn in CDNS], self.probed())

    def test_a_cdn_that_does_not_answer_hands_over_to_the_next_one(self):
        self.assert_installed(fail_host='client-update.steamstatic.com', expected=[
            CDNS[0] + '/steam_client_steamdeck_publicbeta_linuxarm64',
            CDNS[1] + '/steam_client_steamdeck_publicbeta_linuxarm64',
            CDNS[1] + '/steamdeck_publicbeta.zip',
        ])

    def test_an_install_from_another_branch_is_left_for_steam_to_move(self):
        self.assert_installed()
        requests = self.requests.read_text()
        (self.steam / 'package/beta').write_text('publicbeta\n')
        result = self.install()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(requests, self.requests.read_text())
        self.assertEqual('publicbeta\n', (self.steam / 'package/beta').read_text())

    def test_failed_download_has_no_ready_marker_and_can_retry(self):
        archive = self.cdn / 'steamdeck_publicbeta.zip'
        original = archive.read_bytes()
        archive.write_bytes(b'corrupt download')
        self.assertNotEqual(0, self.install().returncode)
        self.assertFalse((self.steam / 'package/droiddeck-installed').exists())
        archive.write_bytes(original)
        self.assertEqual(0, self.install().returncode)
        self.assertEqual('steamdeck_publicbeta\n', (self.steam / 'package/beta').read_text())

    def break_client(self, starts):
        self.assert_installed()
        self.requests.unlink()
        package = self.steam / 'package'
        (self.steam / 'steamrtarm64/steam').write_text('half updated')
        (package / 'steam_client_steamdeck_publicbeta_linuxarm64.manifest').write_text('manifest')
        (package / 'steam_client_steamdeck_publicbeta_linuxarm64.installed').write_text('installed')
        good = b'complete package'
        (package / ('bins_linuxarm64.zip.vz.' + hashlib.sha1(good).hexdigest() + '_16')).write_bytes(good)
        (package / ('bins_misc_linuxarm64.zip.vz.' + hashlib.sha1(b'whole').hexdigest() + '_5')).write_bytes(b'wh')
        (package / ('strings_all.zip.' + hashlib.sha1(b'strings').hexdigest())).write_bytes(b'strings')
        (self.steam / '.crash').write_text('')
        (package / 'droiddeck-unconfirmed').write_text('start\n' * starts)
        return package

    def test_two_starts_with_nothing_shown_fetch_the_client_again(self):
        package = self.break_client(2)
        self.assert_installed()
        self.assertEqual('repaired\n', (package / 'droiddeck-unconfirmed').read_text())
        self.assertFalse((self.steam / '.crash').exists())
        self.assertEqual([], sorted(p.name for p in package.glob('steam_client_*')))
        self.assertEqual(['bins_linuxarm64.zip.vz.', 'strings_all.zip.'],
                         sorted(p.name[:p.name.rindex('.') + 1] for p in package.glob('*.zip.*')))

    def test_one_start_with_nothing_shown_is_left_alone(self):
        package = self.break_client(1)
        self.assertEqual(0, self.install().returncode)
        self.assertFalse(self.requests.exists())
        self.assertEqual('half updated', (self.steam / 'steamrtarm64/steam').read_text())
        self.assertTrue((package / 'steam_client_steamdeck_publicbeta_linuxarm64.installed').exists())

    def test_a_repair_is_not_repeated_until_the_client_has_been_seen(self):
        package = self.break_client(2)
        self.assertEqual(0, self.install().returncode)
        self.requests.unlink()
        with (package / 'droiddeck-unconfirmed').open('a') as marker:
            marker.write('start\nstart\nstart\n')
        self.assertEqual(0, self.install(DD_STEAM_CHANNEL='beta').returncode)
        self.assertFalse(self.requests.exists())

    def test_the_default_channel_is_the_deck_beta(self):
        self.assertEqual('steamdeck_publicbeta', self.channel())

    def stable_requests(self, beta_manifest=True):
        stable = [
            'https://client-update.steamstatic.com/steam_client_steamdeck_stable_linuxarm64',
            'https://client-update.steamstatic.com/steamdeck_stable.zip',
        ]
        if beta_manifest:
            stable.insert(0, 'https://client-update.steamstatic.com/steam_client_steamdeck_publicbeta_linuxarm64')
        return stable

    def probed(self):
        log = Path(str(self.requests) + '.probes')
        return log.read_text().splitlines() if log.exists() else []

    def test_a_repaired_beta_client_that_still_shows_nothing_falls_back_to_stable(self):
        package = self.break_client(2)
        self.assertEqual(0, self.install().returncode)
        self.requests.unlink()
        with (package / 'droiddeck-unconfirmed').open('a') as marker:
            marker.write('start\nstart\n')
        result = self.assert_installed('steamdeck_stable', expected=self.stable_requests(False))
        self.assertIn("falling back to Valve's steamdeck_stable Steam client", result.stdout)
        self.assertEqual('steamdeck_stable\n', (package / 'droiddeck-channel').read_text())
        self.assertEqual('repaired\n', (package / 'droiddeck-unconfirmed').read_text())
        self.assertEqual('steamdeck_stable', self.channel())

    def test_the_stable_fallback_is_not_repeated(self):
        self.test_a_repaired_beta_client_that_still_shows_nothing_falls_back_to_stable()
        self.requests.unlink()
        with (self.steam / 'package/droiddeck-unconfirmed').open('a') as marker:
            marker.write('start\nstart\nstart\n')
        self.assertEqual(0, self.install().returncode)
        self.assertFalse(self.requests.exists())
        self.assertEqual('steamdeck_stable\n', (self.steam / 'package/beta').read_text())

    def test_a_pinned_beta_channel_never_falls_back(self):
        package = self.break_client(2)
        self.assertEqual(0, self.install().returncode)
        with (package / 'droiddeck-unconfirmed').open('a') as marker:
            marker.write('start\nstart\n')
        self.assertEqual('steamdeck_publicbeta', self.channel(DD_STEAM_CHANNEL='beta'))
        self.assertEqual(0, self.install(DD_STEAM_CHANNEL='beta').returncode)
        self.assertFalse((package / 'droiddeck-channel').exists())

    def test_the_channel_setting_selects_stable(self):
        setting = self.home / '.config/droiddeck/steam-channel'
        setting.parent.mkdir(parents=True)
        setting.write_text('stable\n')
        self.assertEqual('steamdeck_stable', self.channel())
        self.assert_installed('steamdeck_stable', expected=self.stable_requests(False))
        self.assertFalse((self.steam / 'package/droiddeck-channel').exists())

    def empty_beta_manifest(self):
        (self.cdn / 'steam_client_steamdeck_publicbeta_linuxarm64').write_text(
            '"linuxarm64"\n{\n\t"version" "123457"\n'
            '\t"client_steamrtarm64_linuxarm64"\n\t{\n'
            '\t\t"file" "client.zip"\n\t\t"sha2" "00"\n'
            '\t}\n}\n')

    def test_a_beta_manifest_without_an_arm64_client_falls_back_to_stable(self):
        self.empty_beta_manifest()
        result = self.assert_installed('steamdeck_stable', expected=self.stable_requests())
        self.assertIn('no client components in steam_client_steamdeck_publicbeta_linuxarm64', result.stderr)
        self.assertIn('client_steamrtarm64_linuxarm64', result.stderr)
        self.assertEqual('steamdeck_stable\n', (self.steam / 'package/droiddeck-channel').read_text())
        self.assertEqual('steamdeck_stable', self.channel())

    def test_a_pinned_beta_manifest_without_an_arm64_client_fails_and_names_its_blocks(self):
        self.empty_beta_manifest()
        result = self.install(DD_STEAM_CHANNEL='beta')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('client_steamrtarm64_linuxarm64', result.stderr)
        self.assertFalse((self.steam / 'package/droiddeck-installed').exists())

    def test_requested_repair_runs_once_and_is_retried_until_it_completes(self):
        package = self.break_client(0)
        (package / 'droiddeck-unconfirmed').unlink()
        request = self.home / '.dd-steam-repair'
        request.write_text('1\n')
        archive = self.cdn / 'steamdeck_publicbeta.zip'
        original = archive.read_bytes()
        archive.write_bytes(b'corrupt download')
        self.assertNotEqual(0, self.install().returncode)
        self.assertTrue(request.exists())
        self.assertFalse((package / 'droiddeck-installed').exists())
        archive.write_bytes(original)
        self.requests.unlink()
        self.assert_installed()
        self.assertFalse(request.exists())
        self.requests.unlink()
        self.assertEqual(0, self.install().returncode)
        self.assertFalse(self.requests.exists())

    def publish(self, **parts):
        files = {}
        blocks = ''
        for block, length in parts.items():
            archive = self.cdn / f'{block}.zip.{hashlib.sha1(block.encode()).hexdigest()}'
            with zipfile.ZipFile(archive, 'w', zipfile.ZIP_STORED) as package:
                package.writestr(f'parts/{block}', os.urandom(length))
                if block.endswith('_linuxarm64_linuxarm64'):
                    package.writestr('steamrtarm64/steam', 'steamdeck_publicbeta')
            data = archive.read_bytes()
            files[block] = archive.name
            blocks += (f'\t"{block}"\n\t{{\n\t\t"file"\t\t"{archive.name}"\n\t\t"size"\t\t"{len(data)}"\n'
                       f'\t\t"sha2"\t\t"{hashlib.sha256(data).hexdigest()}"\n\t}}\n')
        (self.cdn / 'steam_client_steamdeck_publicbeta_linuxarm64').write_text(
            '"linuxarm64"\n{\n\t"version"\t\t"123456"\n' + blocks + '}\n')
        return files

    def two_parts(self):
        return self.publish(a_all=1_200_000, client_linuxarm64_linuxarm64=1_300_000)

    def plan_for(self, name, *actions):
        with self.plan.open('a') as plan:
            plan.writelines(f'{name} {action}\n' for action in actions)

    def offsets(self, name):
        log = Path(str(self.requests) + '.offsets')
        return [int(line.split()[1]) for line in log.read_text().splitlines() if line.split()[0] == name]

    def requested(self):
        return [line.rsplit('/', 1)[1] for line in self.requests.read_text().splitlines()]

    @property
    def download(self):
        return self.steam / 'package/droiddeck-download'

    def cache_manifest(self):
        plain = b'plain-package'
        packed = b'packed-package'
        (self.cdn / 'a.zip.1111').write_bytes(plain)
        (self.cdn / 'b.zip.vz.2222_14').write_bytes(packed)
        (self.cdn / 'steam_client_steamdeck_publicbeta_linuxarm64').write_text(
            '"linuxarm64"\n{\n\t"version" "123456"\n'
            '\t"a_all"\n\t{\n'
            f'\t\t"file" "a.zip.1111"\n\t\t"size" "{len(plain)}"\n\t\t"sha2" "{hashlib.sha256(plain).hexdigest()}"\n'
            '\t}\n'
            '\t"b_all"\n\t{\n'
            '\t\t"file" "b.zip.9999"\n\t\t"size" "99"\n\t\t"sha2" "00"\n'
            '\t\t"zipvz" "b.zip.vz.2222_14"\n'
            f'\t\t"sha2vz" "{hashlib.sha256(packed).hexdigest()}"\n'
            '\t}\n}\n')

    def test_the_cache_pass_keeps_every_package_under_the_names_steam_looks_for(self):
        self.cache_manifest()
        result = self.install(None, '--cache')
        self.assertEqual(0, result.returncode, result.stderr)
        package = self.steam / 'package'
        self.assertEqual(b'plain-package', (package / 'a.zip.1111').read_bytes())
        self.assertEqual(b'packed-package', (package / 'b.zip.vz.2222_14').read_bytes())
        self.assertFalse((package / 'b.zip.9999').exists())
        self.assertEqual('123456\n', (package / 'droiddeck-cached').read_text())

    PREAPPLY = SCRIPT.with_name('droiddeck-steam-preapply')

    def real_cache_manifest(self):
        import io
        out = io.BytesIO()
        with zipfile.ZipFile(out, 'w') as z:
            z.writestr('steamrtarm64/steam', b'client')
        data = out.getvalue()
        (self.cdn / 'a.zip.1111').write_bytes(data)
        (self.cdn / 'steam_client_steamdeck_publicbeta_linuxarm64').write_text(
            '"linuxarm64"\n{\n\t"version" "123456"\n\t"a_all"\n\t{\n'
            f'\t\t"file" "a.zip.1111"\n\t\t"size" "{len(data)}"\n\t\t"sha2" "{hashlib.sha256(data).hexdigest()}"\n'
            '\t}\n}\n')

    def test_the_cache_pass_applies_the_update_so_steam_has_nothing_to_extract(self):
        self.real_cache_manifest()
        result = self.install(None, '--cache', DD_STEAM_PREAPPLY=str(self.PREAPPLY))
        self.assertEqual(0, result.returncode, result.stderr)
        package = self.steam / 'package'
        name = 'steam_client_steamdeck_publicbeta_linuxarm64'
        self.assertEqual(b'client', (self.steam / 'steamrtarm64/steam').read_bytes())
        self.assertTrue(os.access(self.steam / 'steamrtarm64/steam', os.X_OK))
        self.assertIn('steamrtarm64/steam,6;', (package / (name + '.installed')).read_text())
        self.assertEqual((self.cdn / name).read_text(), (package / (name + '.manifest')).read_text())
        self.assertFalse((package / 'a.zip.1111').exists())
        self.assertEqual('123456\n', (package / 'droiddeck-cached').read_text())

    def test_an_applied_update_finishes_the_install_without_fetching_the_plain_packages_again(self):
        self.real_cache_manifest()
        result = self.install(None, '--cache', DD_STEAM_PREAPPLY=str(self.PREAPPLY))
        self.assertEqual(0, result.returncode, result.stderr)
        package = self.steam / 'package'
        self.assertEqual('123456\n', (package / 'droiddeck-installed').read_text())
        self.assertEqual('steamdeck_publicbeta\n', (package / 'beta').read_text())
        self.assertEqual((self.steam / 'linuxarm64').resolve(), (self.home / '.steam/sdkarm64').resolve())
        self.assertEqual(['steam_client_steamdeck_publicbeta_linuxarm64', 'a.zip.1111'], self.requested())
        again = self.install(None)
        self.assertEqual(0, again.returncode, again.stderr)
        self.assertEqual(2, len(self.requested()))

    def test_a_failed_apply_clears_the_cache_marker_and_the_old_record_so_it_is_retried(self):
        self.real_cache_manifest()
        package = self.steam / 'package'
        package.mkdir(parents=True)
        name = 'steam_client_steamdeck_publicbeta_linuxarm64'
        (package / (name + '.installed')).write_text('old\n')
        failing = self.root / 'failing-apply'
        failing.write_text('import sys\nsys.exit(1)\n')
        failing.chmod(0o755)
        result = self.install(None, '--cache', DD_STEAM_PREAPPLY=str(failing))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse((package / (name + '.installed')).exists())
        self.assertFalse((package / 'droiddeck-cached').exists())
        self.assertEqual((self.cdn / 'a.zip.1111').read_bytes(), (package / 'a.zip.1111').read_bytes())

    def test_cancelling_the_cache_pass_stops_the_apply_helper(self):
        self.real_cache_manifest()
        pidfile = self.root / 'apply.pid'
        slow = self.root / 'slow-apply'
        slow.write_text(f'import os, time\nopen({str(pidfile)!r}, "w").write(str(os.getpid()))\ntime.sleep(30)\n')
        slow.chmod(0o755)
        process = subprocess.Popen(['bash', str(SCRIPT), '--cache'], env=dict(self.env, DD_STEAM_PREAPPLY=str(slow)),
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        for _ in range(100):
            if pidfile.exists() and pidfile.read_text().strip():
                break
            time.sleep(0.1)
        helper = int(pidfile.read_text())
        process.terminate()
        process.wait(timeout=10)
        time.sleep(0.3)
        with self.assertRaises(ProcessLookupError):
            os.kill(helper, 0)
        self.assertFalse((self.steam / 'package/droiddeck-cached').exists())

    def test_a_cache_pass_that_cannot_apply_the_update_keeps_the_packages_for_steam(self):
        self.cache_manifest()
        result = self.install(None, '--cache', DD_STEAM_PREAPPLY=str(self.PREAPPLY))
        self.assertEqual(0, result.returncode, result.stderr)
        package = self.steam / 'package'
        self.assertEqual(b'plain-package', (package / 'a.zip.1111').read_bytes())
        self.assertFalse(list(package.glob('*.installed')))
        self.assertFalse(list(package.glob('*.manifest')))

    def test_a_plain_install_uses_the_fastest_cdn_and_records_it_for_the_first_start(self):
        for parallel in ('1', '4'):
            with self.subTest(parallel=parallel):
                shutil.rmtree(self.data, ignore_errors=True)
                self.requests.write_text('')
                result = self.install(TEST_FAST_HOST='fastly', DD_STEAM_PARALLEL=parallel)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(CDNS[2] + '/steamdeck_publicbeta.zip', self.requests.read_text().splitlines()[-1])
                self.assertEqual('client-update.fastly.steamstatic.com/\n',
                                 (self.steam / 'package/droiddeck-cdn').read_text())

    def test_the_cache_pass_downloads_from_the_fastest_cdn(self):
        self.cache_manifest()
        result = self.install(None, '--cache', TEST_FAST_HOST='fastly')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([CDNS[2] + '/a.zip.1111', CDNS[2] + '/b.zip.vz.2222_14'],
                         sorted(self.requests.read_text().splitlines()[1:]))
        self.assertFalse((self.steam / 'package/droiddeck-cdn').exists())

    def test_the_recorded_cdn_is_passed_to_one_start_only(self):
        session = SCRIPT.with_name('droiddeck-session').read_text()
        start = session.index('      package_source=()')
        snippet = session[start:session.index('\n      fi\n', start) + len('\n      fi\n')]
        package = self.steam / 'package'
        package.mkdir(parents=True)
        (package / 'droiddeck-cdn').write_text('host.example/\n')
        run = 'steam_root=$1\n' + (snippet + 'echo "${package_source[@]}"\n') * 2
        result = subprocess.run(['bash', '-c', run, 'sh', str(self.steam)], text=True, capture_output=True)
        self.assertEqual(['-overridepackageurl https://host.example/', ''], result.stdout.splitlines(), result.stderr)

    def test_the_cache_pass_is_not_repeated_for_the_same_client_version(self):
        self.cache_manifest()
        self.assertEqual(0, self.install(None, '--cache').returncode)
        requests = len(self.requests.read_text().splitlines())
        self.assertEqual(0, self.install(None, '--cache').returncode)
        self.assertEqual(requests + 1, len(self.requests.read_text().splitlines()))

    def test_a_cached_package_is_not_fetched_again(self):
        self.cache_manifest()
        (self.steam / 'package').mkdir(parents=True)
        (self.steam / 'package/a.zip.1111').write_bytes(b'plain-package')
        self.assertEqual(0, self.install(None, '--cache').returncode)
        self.assertNotIn('a.zip.1111', self.requests.read_text())

    def test_progress_is_counted_in_megabytes_across_parts(self):
        self.two_parts()
        result = self.install()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('downloading Steam: a_all (1/2), 0 of 2 MB\n', result.stdout)
        self.assertIn('downloading Steam: client_linuxarm64_linuxarm64 (2/2), 1 of 2 MB\n', result.stdout)
        self.assertTrue((self.steam / 'parts/a_all').is_file())
        self.assertFalse(self.download.exists())

    def test_a_dropped_connection_resumes_from_what_arrived(self):
        files = self.two_parts()
        client = files['client_linuxarm64_linuxarm64']
        self.plan_for(client, 'cut 500000')
        result = self.install()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([0, 500000], self.offsets(client))
        self.assertIn('interrupted (curl exit 28), trying again in 0 s', result.stdout)
        self.assertEqual('123456\n', (self.steam / 'package/droiddeck-installed').read_text())

    def test_a_failed_session_keeps_what_it_finished_and_fetched(self):
        files = self.two_parts()
        client = files['client_linuxarm64_linuxarm64']
        self.plan_for(client, 'cut 400000', *['fail 6'] * 12)
        result = self.install()
        self.assertNotEqual(0, result.returncode)
        self.assertIn('could not download client_linuxarm64_linuxarm64 (curl exit 6)', result.stderr)
        self.assertFalse((self.steam / 'package/droiddeck-installed').exists())
        self.assertTrue((self.download / (files['a_all'] + '.unpacked')).is_file())
        self.assertFalse((self.download / files['a_all']).exists())
        self.assertEqual(400000, (self.download / client).stat().st_size)
        self.requests.unlink()
        Path(str(self.requests) + '.offsets').unlink()
        self.assertEqual(0, self.install().returncode)
        self.assertEqual(['steam_client_steamdeck_publicbeta_linuxarm64', client], self.requested())
        self.assertEqual([400000], self.offsets(client))
        self.assertFalse(self.download.exists())

    def test_a_server_that_will_not_resume_starts_the_part_over(self):
        files = self.two_parts()
        client = files['client_linuxarm64_linuxarm64']
        self.plan_for(client, 'cut 400000', 'norange')
        result = self.install()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([0, 400000, 0], self.offsets(client))

    def test_a_missing_part_hands_over_to_the_next_cdn_at_once(self):
        files = self.two_parts()
        client = files['client_linuxarm64_linuxarm64']
        self.plan_for(client, 'http 404')
        result = self.install()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['https://client-update.steamstatic.com/' + client,
                          'https://client-update.akamai.steamstatic.com/' + client],
                         [line for line in self.requests.read_text().splitlines() if line.endswith(client)])
        self.assertIn('HTTP 404 from https://client-update.steamstatic.com', result.stderr)
        self.assertNotIn('trying again', result.stdout)

    def test_a_server_error_is_retried_on_the_same_cdn(self):
        files = self.two_parts()
        client = files['client_linuxarm64_linuxarm64']
        self.plan_for(client, 'http 503')
        result = self.install()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['https://client-update.steamstatic.com/' + client] * 2,
                         [line for line in self.requests.read_text().splitlines() if line.endswith(client)])
        self.assertIn('interrupted (curl exit 22), trying again in 0 s', result.stdout)

    def test_bytes_that_do_not_check_out_are_fetched_again(self):
        files = self.two_parts()
        client = files['client_linuxarm64_linuxarm64']
        self.download.mkdir(parents=True)
        (self.download / client).write_bytes(b'x' * (self.cdn / client).stat().st_size)
        result = self.install()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([0], self.offsets(client))

    def test_parts_left_for_another_client_version_are_dropped(self):
        files = self.two_parts()
        self.download.mkdir(parents=True)
        (self.download / 'a_all.zip.0123').write_bytes(b'older')
        (self.download / 'b_all.zip.4567.unpacked').write_bytes(b'')
        self.plan_for(files['client_linuxarm64_linuxarm64'], *['fail 7'] * 12)
        self.assertNotEqual(0, self.install().returncode)
        self.assertEqual([files['a_all'] + '.unpacked'], sorted(p.name for p in self.download.iterdir()))

    def test_a_repair_unpacks_every_part_again_once(self):
        files = self.two_parts()
        self.assertEqual(0, self.install().returncode)
        (self.home / '.dd-steam-repair').write_text('1\n')
        self.requests.unlink()
        self.plan_for(files['client_linuxarm64_linuxarm64'], *['fail 7'] * 12)
        self.assertNotEqual(0, self.install().returncode)
        self.assertIn(files['a_all'], self.requested())
        self.requests.unlink()
        self.assertEqual(0, self.install().returncode)
        self.assertEqual(['steam_client_steamdeck_publicbeta_linuxarm64', files['client_linuxarm64_linuxarm64']],
                         self.requested())
        self.assertFalse((self.home / '.dd-steam-repair').exists())
        self.assertFalse(self.download.exists())


class SteamInstallParallelTest(SteamInstallTest):
    """The same behaviour with several connections at once."""
    parallel = '4'
    test_progress_is_counted_in_megabytes_across_parts = None

    def many_parts(self, count=10):
        return self.publish(**{f'p{i}_all': 300_000 for i in range(count)})

    def test_many_parts_arrive_and_unpack_together(self):
        self.many_parts()
        result = self.install()
        self.assertEqual(0, result.returncode, result.stderr)
        for i in range(10):
            self.assertTrue((self.steam / f'parts/p{i}_all').is_file(), i)
        self.assertEqual('123456\n', (self.steam / 'package/droiddeck-installed').read_text())
        self.assertFalse(self.download.exists())

    def test_every_part_is_requested_once_when_several_arrive_together(self):
        files = self.many_parts()
        self.assertEqual(0, self.install().returncode)
        requested = self.requested()
        for name in files.values():
            self.assertEqual(1, requested.count(name), name)

    def test_one_part_that_no_cdn_has_fails_the_install_and_leaves_no_ready_marker(self):
        files = self.many_parts()
        missing = files['p4_all']
        self.plan_for(missing, 'http 404', 'http 404', 'http 404')
        result = self.install()
        self.assertNotEqual(0, result.returncode)
        self.assertFalse((self.steam / 'package/droiddeck-installed').exists())
        self.assertIn('failed on every CDN', result.stderr)

    def test_a_retry_after_a_failure_finishes_what_is_left(self):
        files = self.many_parts()
        self.plan_for(files['p4_all'], 'http 404', 'http 404', 'http 404')
        self.assertNotEqual(0, self.install().returncode)
        self.assertEqual(0, self.install().returncode)
        self.assertTrue((self.steam / 'parts/p4_all').is_file())
        self.assertEqual('123456\n', (self.steam / 'package/droiddeck-installed').read_text())

    def test_progress_is_reported_while_several_parts_arrive(self):
        self.many_parts()
        result = self.install(TEST_SLEEP='1.2', **{})
        self.assertEqual(0, result.returncode, result.stderr)
        lines = [line for line in result.stdout.splitlines() if 'downloading Steam:' in line and ' of ' in line]
        self.assertGreaterEqual(len(lines), 2, result.stdout)
        self.assertIn(' MB', lines[-1])

    def test_packages_are_unpacked_one_at_a_time(self):
        source = SCRIPT.read_text()
        region = source[source.index('run_parallel() {'):source.index('fetch_manifest() {')]
        self.assertNotIn('unzip -qo', region)
        self.assertIn('unzip_alone', region)
        self.assertIn('"$flock_command" 9', source)

    def unzip_alone_script(self):
        source = SCRIPT.read_text()
        start = source.index('unzip_alone() {')
        function = source[start:source.index('\n}\n', start) + 3]
        return 'state=$1\nsteam_root=$2\nflock_command=flock\n' + function + '\nunzip_alone "$3"\n'

    def unzip_alone_archive(self, name='one.zip', entry='steamrtarm64/steam'):
        archive = self.root / name
        with zipfile.ZipFile(archive, 'w') as package:
            package.writestr(entry, 'client')
        self.steam.mkdir(parents=True, exist_ok=True)
        (self.root / 'state').mkdir(exist_ok=True)
        return archive

    def run_unzip_alone(self, archive, timeout, env=None):
        arguments = ['bash', '-c', self.unzip_alone_script(), 'bash', str(self.root / 'state'), str(self.steam), str(archive)]
        # A worker left waiting would unpack while the test's folder is being deleted.
        with subprocess.Popen(arguments, text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=env,
                              start_new_session=True) as worker:
            try:
                out, err = worker.communicate(timeout=timeout)
            except subprocess.TimeoutExpired:
                self.end_group(worker)
                return None
        return subprocess.CompletedProcess(arguments, worker.returncode, out, err)

    def end_group(self, process):
        if process.poll() is None:
            os.killpg(process.pid, signal.SIGKILL)
            process.communicate()

    def hold_the_lock(self):
        """Starts a process that holds the unzip lock and returns once it says it has it."""
        ready = self.root / 'holder-ready'
        holder = subprocess.Popen(
            ['flock', str(self.root / 'state/unzip.lock'), 'sh', '-c', f'touch {ready}; sleep 60'], start_new_session=True)
        self.addCleanup(self.end_group, holder)
        deadline = time.monotonic() + 10
        while not ready.exists():
            self.assertLess(time.monotonic(), deadline, 'the holder never took the lock')
            time.sleep(0.05)
        return holder

    @unittest.skipUnless(shutil.which('flock'), 'needs flock')
    def test_a_package_waits_for_a_worker_that_is_unpacking(self):
        archive = self.unzip_alone_archive()
        self.hold_the_lock()
        self.assertIsNone(self.run_unzip_alone(archive, timeout=4), 'unzip_alone did not wait for the holder')
        self.assertFalse((self.steam / 'steamrtarm64/steam').exists())

    @unittest.skipUnless(shutil.which('flock'), 'needs flock')
    def test_a_worker_killed_while_unpacking_hands_the_lock_on(self):
        archive = self.unzip_alone_archive()
        holder = self.hold_the_lock()
        os.killpg(holder.pid, signal.SIGKILL)
        holder.wait()
        result = self.run_unzip_alone(archive, timeout=20)
        self.assertIsNotNone(result, 'the lock of a killed worker was never handed on')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue((self.steam / 'steamrtarm64/steam').is_file())

    @unittest.skipUnless(shutil.which('flock'), 'needs flock')
    def test_several_workers_never_unpack_at_the_same_moment(self):
        log = self.root / 'unzip.log'
        fake = self.bin / 'unzip'
        fake.write_text('''#!/usr/bin/env python3
import os, sys, time
log = os.environ['TEST_UNZIP_LOG']
with open(log, 'a') as out:
    out.write(f'start {os.getpid()}\\n')
time.sleep(0.3)
with open(log, 'a') as out:
    out.write(f'end {os.getpid()}\\n')
''')
        fake.chmod(0o755)
        archive = self.unzip_alone_archive()
        env = dict(self.env, TEST_UNZIP_LOG=str(log))
        arguments = ['bash', '-c', self.unzip_alone_script(), 'bash', str(self.root / 'state'), str(self.steam), str(archive)]
        workers = [subprocess.Popen(arguments, env=env) for _ in range(8)]
        for worker in workers:
            self.assertEqual(0, worker.wait(timeout=60))
        lines = log.read_text().split()
        events = lines[0::2]
        self.assertEqual(['start', 'end'] * 8, events, 'two workers unpacked at the same time')

    def test_without_flock_the_downloads_go_one_at_a_time(self):
        self.two_parts()
        result = self.install(DD_STEAM_FLOCK='flock-that-is-not-installed')
        self.assertEqual(0, result.returncode, result.stderr)
        # Only the sequential path counts parts as (1/2) and (2/2).
        self.assertIn('downloading Steam: a_all (1/2), 0 of 2 MB\n', result.stdout)
        self.assertIn('downloading Steam: client_linuxarm64_linuxarm64 (2/2), 1 of 2 MB\n', result.stdout)

    def test_workers_do_not_claim_packages_with_mkdir(self):
        source = SCRIPT.read_text()
        region = source[source.index('run_parallel() {'):source.index('fetch_manifest() {')]
        self.assertNotIn('mkdir "$state/claim', region)
        self.assertIn('claim_next', region)

    @unittest.skipUnless(shutil.which('flock'), 'needs flock')
    def test_racing_workers_never_get_the_same_package(self):
        source = SCRIPT.read_text()
        start = source.index('claim_next() {')
        function = source[start:source.index('\n}\n', start) + 3]
        state = self.root / 'claims'
        state.mkdir()
        (state / 'next').write_text('1\n')
        script = 'state=$1\ncount=$2\nflock_command=flock\n' + function + 'while :; do n=$(claim_next); [ "$n" -gt 0 ] || exit 0; echo "$n"; done\n'
        workers = [subprocess.Popen(['bash', '-c', script, 'bash', str(state), '300'], stdout=subprocess.PIPE, text=True)
                   for _ in range(8)]
        claimed = []
        for worker in workers:
            out, _ = worker.communicate(timeout=120)
            self.assertEqual(0, worker.returncode)
            claimed += [int(n) for n in out.split()]
        self.assertEqual(sorted(claimed), list(range(1, 301)), 'a package was claimed twice or never')

    @unittest.skipUnless(shutil.which('flock'), 'needs flock')
    def test_a_counter_that_cannot_be_used_fails_the_claim(self):
        source = SCRIPT.read_text()
        start = source.index('claim_next() {')
        function = source[start:source.index('\n}\n', start) + 3]
        for broken in ('directory', 'empty', 'text'):
            state = self.root / f'claims-{broken}'
            state.mkdir()
            if broken == 'directory':
                (state / 'next').mkdir()
            else:
                (state / 'next').write_text('' if broken == 'empty' else 'abc\n')
            script = 'state=$1\ncount=5\nflock_command=flock\n' + function + 'n=$(claim_next) && echo "claimed $n" || echo failed\n'
            result = subprocess.run(['bash', '-c', script, 'bash', str(state)], text=True, capture_output=True, timeout=30)
            self.assertEqual('failed', result.stdout.strip(), f'{broken}: {result.stdout!r} {result.stderr!r}')

    def test_a_claim_that_fails_fails_the_install_instead_of_leaving_packages_unclaimed(self):
        self.many_parts()
        # false is found like a flock would be, but it never takes the lock, so every claim fails.
        result = self.install(DD_STEAM_FLOCK='false', timeout=60)
        self.assertNotEqual(0, result.returncode, result.stdout)
        self.assertFalse((self.steam / 'package/droiddeck-installed').exists())

    def test_the_parallel_workers_use_no_process_substitution(self):
        source = SCRIPT.read_text()
        region = source[source.index('fetch_one() {'):source.index('fetch_manifest() {')]
        self.assertNotIn('<(', region)
        reporter = source[source.index('run_parallel() {'):source.index('fetch_manifest() {')]
        self.assertNotIn('kill -0', reporter)

    def test_a_worker_killed_from_outside_fails_the_install_instead_of_hanging_it(self):
        files = self.many_parts()
        self.plan_for(files['p3_all'], 'killworker')
        result = self.install(timeout=40, DD_STEAM_STALL='3')
        self.assertNotEqual(0, result.returncode)
        self.assertFalse((self.steam / 'package/droiddeck-installed').exists())

    def test_the_cache_pass_with_several_connections_keeps_every_package(self):
        self.cache_manifest()
        result = self.install(None, '--cache')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual('123456\n', (self.steam / 'package/droiddeck-cached').read_text())

    def build(self):
        result = self.install(None, '--build')
        self.assertEqual(0, result.returncode, result.stderr)
        return result.stdout.strip()

    def sync(self, build):
        self.assertEqual(0, self.install().returncode)
        self.requests.write_text('')
        return self.install(None, '--sync', build)

    def test_sync_takes_the_arm64_client_of_the_asked_build_from_whichever_channel_has_it(self):
        for channel in ('publicbeta', ''):
            with self.subTest(channel=channel):
                shutil.rmtree(self.steam, ignore_errors=True)
                self.publish_client(channel, '777')
                result = self.sync('777')
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(channel or 'plain', (self.steam / 'steamrtarm64/steam').read_text())
                self.assertEqual('777', self.build())
                (self.cdn / ('steam_client_' + (channel + '_' if channel else '') + 'linuxarm64')).unlink()

    def test_sync_of_the_build_already_installed_asks_valve_for_nothing(self):
        result = self.sync('123456')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual('', self.requests.read_text())

    def test_sync_fails_and_keeps_the_client_when_no_channel_has_the_build(self):
        self.assertEqual(0, self.install().returncode)
        self.publish_client('publicbeta', '777')
        client = self.steam / 'steamrtarm64/steam'
        before = client.read_text()
        result = self.sync('999')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('no arm64 Steam client of build 999', result.stderr)
        self.assertEqual('123456', self.build())
        self.assertEqual(before, client.read_text())

    def test_a_failed_sync_leaves_a_pending_repair_and_the_installed_build_alone(self):
        self.assertEqual(0, self.install().returncode)
        request = self.home / '.dd-steam-repair'
        request.write_text('')
        result = self.install(None, '--sync', '999')
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn('repairing', result.stdout)
        self.assertEqual('123456', self.build())
        self.assertTrue(request.exists())
        self.assertTrue((self.steam / 'package/droiddeck-installed').exists())

    def test_sync_fails_when_no_cdn_answers(self):
        self.assertEqual(0, self.install().returncode)
        result = self.install('steam', '--sync', '777')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('could not check the steamdeck_publicbeta publicbeta steamdeck_stable plain channel(s)', result.stderr)
        self.assertIn('no Steam client CDN answered', result.stderr)
        self.assertEqual('123456', self.build())

    def interrupted_sync(self):
        self.publish_client('publicbeta', '777')
        self.plan_for('publicbeta.zip', 'http 404', 'http 404', 'http 404')
        result = self.sync('777')
        self.assertNotEqual(0, result.returncode)
        self.assertTrue((self.steam / 'package/droiddeck-syncing').exists())
        self.assertEqual('', self.build())

    def test_after_an_interrupted_sync_a_normal_start_reinstalls(self):
        self.interrupted_sync()
        self.requests.write_text('')
        self.assertEqual(0, self.install().returncode)
        self.assertNotEqual('', self.requests.read_text())
        self.assertEqual('123456', self.build())
        self.assertFalse((self.steam / 'package/droiddeck-syncing').exists())

    def test_after_an_interrupted_sync_a_sync_to_the_old_build_reinstalls_it(self):
        self.interrupted_sync()
        self.requests.write_text('')
        self.assertEqual(0, self.install(None, '--sync', '123456').returncode)
        self.assertNotEqual('', self.requests.read_text())
        self.assertEqual('123456', self.build())
        self.assertFalse((self.steam / 'package/droiddeck-syncing').exists())

    def test_sync_without_a_build_is_refused(self):
        result = self.install(None, '--sync')
        self.assertNotEqual(0, result.returncode)
        self.assertFalse(self.requests.exists() and self.requests.read_text())

    def test_build_is_empty_before_an_install(self):
        self.assertEqual('', self.build())

    def test_build_follows_the_manifest_the_client_wrote_when_it_updated_itself(self):
        self.assertEqual(0, self.install().returncode)
        own = self.steam / 'package/steam_client_steamdeck_stable_linuxarm64.manifest'
        own.write_text('"linuxarm64"\n{\n\t"version" "555"\n}\n')
        later = time.time() + 60
        os.utime(own, (later, later))
        self.assertEqual('555', self.build())


if __name__ == '__main__':
    unittest.main()
