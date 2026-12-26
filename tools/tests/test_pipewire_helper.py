import errno
import json
import os
import subprocess
import tarfile
import tempfile
import time
import unittest
from pathlib import Path

SOURCE = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin/droiddeck-pipewire'

PACTL = r"""#!/usr/bin/env python3
import json, os, sys
path = os.environ['PACTL_STATE']
state = json.load(open(path))
args = sys.argv[1:]
state['calls'].append(args)
out = ''
status = 0
if args == ['info']:
    out = 'Server Name: pulseaudio\nDefault Sink: %s\n' % state['default']
elif args[:2] == ['list', 'short']:
    if args[2] == 'sinks':
        out = ''.join('%d\t%s\tmodule\t%s\tRUNNING\n' % (s['id'], s['name'], s['spec']) for s in state['sinks'])
    elif args[2] == 'sink-inputs':
        out = ''.join('%d\t%d\t-\tprotocol-native.c\tfloat32le 2ch 48000Hz\n' % (i, s) for i, s in state['inputs'])
    elif args[2] == 'modules':
        out = ''.join('%d\t%s\t%s\t\n' % (m['id'], m['name'], m['args']) for m in state['modules'])
elif args[0] == 'load-module':
    options = dict(a.split('=', 1) for a in args[2:])
    module = max([m['id'] for m in state['modules']] + [0]) + 1
    state['modules'].append({'id': module, 'name': args[1], 'args': ' '.join(args[2:])})
    spec = '%s %sch %sHz' % (options.get('format', 's16le'), options.get('channels', '2'), options.get('rate', '44100'))
    state['sinks'].append({'id': 100 + module, 'name': options['sink_name'], 'spec': spec, 'module': module})
    out = '%d\n' % module
elif args[0] == 'set-default-sink':
    if any(s['name'] == args[1] for s in state['sinks']):
        state['default'] = args[1]
    else:
        status = 1
elif args[0] == 'move-sink-input':
    target = [s['id'] for s in state['sinks'] if s['name'] == args[2]]
    state['inputs'] = [[i, target[0] if i == int(args[1]) and target else s] for i, s in state['inputs']]
elif args[0] == 'unload-module':
    module = int(args[1])
    state['modules'] = [m for m in state['modules'] if m['id'] != module]
    state['sinks'] = [s for s in state['sinks'] if s.get('module') != module]
json.dump(state, open(path + '.tmp', 'w'))
os.replace(path + '.tmp', path)
sys.stdout.write(out)
sys.exit(status)
"""

SPAWN = r"""#!/bin/sh
[ "$1" = --pid-file ] || exit 2
file=$2
shift 3
echo "$*" >> "$SPAWN_LOG"
exec 7<&0
"$@" <&7 7<&- &
echo $! > "$file"
"""


@unittest.skipIf(os.name == "nt", "the helper needs a POSIX shell, flock and Unix sockets")
class PipeWireHelperTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.lib = self.root / 'lib'
        self.runtime = self.root / 'run'
        self.lib.mkdir()
        self.runtime.mkdir()
        self.bundle = self.lib / 'droiddeck-pipewire.tzst'
        self.dir = self.lib / 'droiddeck-pipewire'
        text = SOURCE.read_text().replace('/usr/local/lib/droiddeck-pipewire', str(self.dir))
        self.helper = self.root / 'droiddeck-pipewire'
        self.helper.write_text(text)
        self.environment = dict(os.environ, XDG_RUNTIME_DIR=str(self.runtime))
        self.started = []

    def pack(self, daemon_body, metadata_body=None):
        tree = self.root / 'tree'
        tools = [('pipewire', daemon_body), ('wireplumber', 'exec sleep 30')]
        if metadata_body is not None:
            tools.append(('pw-metadata', metadata_body))
        for name, body in tools:
            path = tree / 'bin' / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text('#!/bin/sh\n' + body + '\n')
            path.chmod(0o755)
        tar = self.root / 'bundle.tar'
        with tarfile.open(tar, 'w') as archive:
            archive.add(tree, arcname='.')
        subprocess.run(['zstd', '-q', '-f', str(tar), '-o', str(self.bundle)], check=True)

    def pack_with_stub_zstd(self, delay=''):
        tree = self.root / 'tree'
        daemon = tree / 'bin/pipewire'
        daemon.parent.mkdir(parents=True)
        daemon.write_text('#!/bin/sh\npython3 -c "import socket,sys; s=socket.socket(socket.AF_UNIX); '
                          's.bind(sys.argv[1]); import time; time.sleep(30)" "$XDG_RUNTIME_DIR/pipewire-0"\n')
        (tree / 'bin/wireplumber').write_text('#!/bin/sh\nexec sleep 30\n')
        for script in daemon.parent.iterdir():
            script.chmod(0o755)
        with tarfile.open(self.bundle, 'w') as archive:
            archive.add(tree, arcname='.')
        stubs = self.root / 'stubs'
        stubs.mkdir()
        slow = stubs / 'zstd'
        slow.write_text('#!/bin/sh\n' + delay + 'exec cat -- "$2"\n')
        slow.chmod(0o755)
        self.environment['PATH'] = '%s:%s' % (stubs, os.environ['PATH'])

    def run_helper(self, *args, environment=None):
        with tempfile.TemporaryFile('w+') as out, tempfile.TemporaryFile('w+') as err:
            done = subprocess.run(['sh', str(self.helper), *args], env=environment or self.environment, stdout=out, stderr=err,
                                  text=True, timeout=15)
            out.seek(0)
            err.seek(0)
            return subprocess.CompletedProcess(done.args, done.returncode, out.read(), err.read())

    def tearDown(self):
        self.run_helper('stop')
        for environment in self.started:
            self.run_helper('stop', environment=environment)

    def test_env_points_clients_at_the_bundle(self):
        out = self.run_helper('env').stdout
        for part in ('PIPEWIRE_CONFIG_DIR=%s/share/pipewire', 'PIPEWIRE_MODULE_DIR=%s/lib/pipewire-0.3',
                     'SPA_PLUGIN_DIR=%s/lib/spa-0.2'):
            self.assertIn(part % self.dir, out)

    def test_start_waits_for_the_socket_and_stop_ends_both_daemons(self):
        socket = self.runtime / 'pipewire-0'
        self.pack('python3 -c "import socket,sys; s=socket.socket(socket.AF_UNIX); s.bind(sys.argv[1]); '
                  'import time; time.sleep(30)" "$XDG_RUNTIME_DIR/pipewire-0"')
        result = self.run_helper('start')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(socket.is_socket())
        pids = (self.runtime / 'droiddeck-pipewire/pids').read_text().split()
        self.assertEqual(len(pids), 2)
        self.run_helper('stop')
        for pid in pids:
            subprocess.run(['sh', '-c', 'for i in 1 2 3 4 5 6 7 8 9 10; do kill -0 %s 2>/dev/null || exit 0; '
                            'sleep 0.1; done; exit 1' % pid], check=True)

    def test_start_fails_cleanly_when_pipewire_never_listens(self):
        self.pack('exec sleep 30')
        result = self.run_helper('start')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('did not open', result.stderr)
        self.assertFalse((self.runtime / 'droiddeck-pipewire/pids').exists())

    def test_clients_get_full_access_without_the_flatpak_check(self):
        self.pack('python3 -c "import socket,sys; s=socket.socket(socket.AF_UNIX); s.bind(sys.argv[1]); '
                  'import time; time.sleep(30)" "$XDG_RUNTIME_DIR/pipewire-0"')
        for _ in range(2):
            result = self.run_helper('start')
            self.assertEqual(result.returncode, 0, result.stderr)
            daemon = (self.dir / 'share/pipewire/pipewire.conf.d/droiddeck-access.conf').read_text()
            self.assertIn('module.access = false', daemon)
            self.assertIn('name = libpipewire-module-access', daemon)
            self.assertIn('access.socket = { pipewire-0 = "unrestricted", pipewire-0-manager = "unrestricted" }',
                          daemon)
            self.assertNotIn('access.legacy', daemon)
            manager = (self.dir / 'share/wireplumber/wireplumber.conf.d/droiddeck-access.conf').read_text()
            self.assertIn('matches = [ { pipewire.access = "unrestricted" } ]', manager)
            self.assertIn('default_permissions = "all"', manager)

    def test_default_sink_chosen_by_a_stream_is_not_restored_in_a_later_session(self):
        self.pack('exec sleep 30')
        self.run_helper('start')
        manager = (self.dir / 'share/wireplumber/wireplumber.conf.d/droiddeck-access.conf').read_text()
        profile = manager[manager.index('wireplumber.profiles'):]
        self.assertIn('video-only = {', profile)
        self.assertIn('hooks.default-nodes.state = disabled', profile)

    def test_start_fails_cleanly_when_the_access_settings_cannot_be_written(self):
        self.pack('exec sleep 30')
        self.run_helper('start')
        self.run_helper('stop')
        conf = self.dir / 'share/pipewire/pipewire.conf.d'
        for child in conf.iterdir():
            child.unlink()
        conf.rmdir()
        conf.write_text('')
        result = self.run_helper('start')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('could not write the access settings', result.stderr)
        self.assertFalse((self.runtime / 'droiddeck-pipewire/pids').exists())

    def test_access_settings_are_replaced_atomically_without_leftovers(self):
        self.pack_with_stub_zstd()
        self.assertEqual(self.run_helper('start').returncode, 0)
        fragments = [self.dir / 'share/pipewire/pipewire.conf.d/droiddeck-access.conf',
                     self.dir / 'share/wireplumber/wireplumber.conf.d/droiddeck-access.conf']
        before = [(f.stat().st_ino, f.read_text()) for f in fragments]
        held = [f.open() for f in fragments]
        self.assertEqual(self.run_helper('start').returncode, 0)
        for handle, (_, text) in zip(held, before):
            self.assertEqual(handle.read(), text)
            handle.close()
        for fragment, (inode, text) in zip(fragments, before):
            self.assertNotEqual(fragment.stat().st_ino, inode)
            self.assertEqual(fragment.read_text(), text)
            self.assertEqual([c.name for c in fragment.parent.iterdir()], [fragment.name])

    def test_concurrent_starts_share_one_unpack(self):
        self.pack_with_stub_zstd('sleep 1\n')
        errors = [tempfile.TemporaryFile('w+') for _ in range(3)]
        for index in range(len(errors)):
            runtime = self.root / ('run%d' % index)
            runtime.mkdir()
            self.started.append(dict(self.environment, XDG_RUNTIME_DIR=str(runtime)))
        runs = [subprocess.Popen(['sh', str(self.helper), 'start'], env=environment,
                                 stdout=subprocess.DEVNULL, stderr=err, text=True)
                for environment, err in zip(self.started, errors)]
        for run, err in zip(runs, errors):
            run.wait(timeout=30)
            err.seek(0)
            self.assertEqual(run.returncode, 0, err.read())
        self.assertTrue((self.dir / 'bin/pipewire').is_file())
        self.assertFalse((self.lib / 'droiddeck-pipewire.new').exists())

    def test_unchanged_bundle_is_not_unpacked_again(self):
        self.pack('exec sleep 30')
        self.run_helper('start')
        marker = self.dir / 'kept'
        marker.write_text('x')
        self.run_helper('start')
        self.assertTrue(marker.exists())
        self.pack('exec sleep 31')
        self.run_helper('start')
        self.assertFalse(marker.exists())

    def start_following(self):
        stubs = self.root / 'stubs'
        stubs.mkdir()
        pactl = stubs / 'pactl'
        pactl.write_text(PACTL)
        pactl.chmod(0o755)
        self.pulse = self.root / 'pulse.json'
        self.pulse.write_text(json.dumps({
            'default': 'DirectAudio', 'calls': [], 'inputs': [[7, 0], [8, 0]],
            'sinks': [{'id': 0, 'name': 'DirectAudio', 'spec': 'float32le 2ch 48000Hz'}],
            'modules': [{'id': 0, 'name': 'module-native-protocol-unix', 'args': ''},
                        {'id': 1, 'name': 'module-directaudio-native-sink', 'args': 'sink_name=DirectAudio'}]}))
        self.feed = self.root / 'feed'
        os.mkfifo(self.feed)
        self.environment['PATH'] = '%s:%s' % (stubs, os.environ['PATH'])
        self.environment['PACTL_STATE'] = str(self.pulse)
        self.environment['LANG'] = 'fr_FR.UTF-8'
        self.pack('python3 -c "import socket,sys; s=socket.socket(socket.AF_UNIX); s.bind(sys.argv[1]); '
                  'import time; time.sleep(30)" "$XDG_RUNTIME_DIR/pipewire-0"',
                  '[ "$*" = "-m 0 default.configured.audio.sink" ] || exit 2\nexec cat "%s"' % self.feed)
        result = self.run_helper('start')
        self.assertEqual(result.returncode, 0, result.stderr)
        for _ in range(100):
            try:
                fd = os.open(self.feed, os.O_WRONLY | os.O_NONBLOCK)
                break
            except OSError as error:
                if error.errno != errno.ENXIO:
                    raise
                time.sleep(0.05)
        else:
            self.fail('pw-metadata never opened the change feed')
        os.set_blocking(fd, True)
        self.writer = os.fdopen(fd, 'w')
        self.addCleanup(lambda: self.writer.closed or self.writer.close())

    def send(self, line):
        self.writer.write(line + '\n')
        self.writer.flush()

    def pulse_when(self, check):
        for _ in range(100):
            state = json.loads(self.pulse.read_text())
            if check(state):
                return state
            time.sleep(0.05)
        self.fail('PulseAudio never reached the expected state: %s' % self.pulse.read_text())

    def follower_done(self):
        pids = (Path(self.environment['XDG_RUNTIME_DIR']) / 'droiddeck-pipewire/pids').read_text().split()
        stat = Path('/proc/%s/stat' % pids[-1])
        for _ in range(100):
            try:
                if stat.read_text().rsplit(')', 1)[1].split()[0] in 'ZX':
                    return
            except (FileNotFoundError, ProcessLookupError):
                return
            time.sleep(0.05)
        self.fail('the default sink follower never finished')

    def test_pipewire_default_sink_takes_over_pulseaudio_output_and_gives_it_back(self):
        self.start_following()
        self.send("update: id:0 key:'default.configured.audio.sink' "
                  "value:'{\"name\":\"steam-streaming-playback\"}' type:'Spa:String:JSON'")
        state = self.pulse_when(lambda s: s['default'] == 'steam-streaming-playback'
                                and all(sink != 0 for _, sink in s['inputs']))
        held = [s for s in state['sinks'] if s['name'] == 'steam-streaming-playback']
        self.assertEqual(held[0]['spec'], 'float32le 2ch 48000Hz')
        mirror = next(m for m in state['modules'] if m['id'] == held[0]['module'])
        self.assertIn('sink_properties=module-suspend-on-idle.timeout=-1', mirror['args'].split())
        self.assertEqual({sink for _, sink in state['inputs']}, {held[0]['id']})
        self.send("remove: id:0 key:'default.configured.audio.sink'")
        state = self.pulse_when(lambda s: s['default'] == 'DirectAudio'
                                and not any(m['name'] == 'module-null-sink' for m in s['modules']))
        self.assertEqual({sink for _, sink in state['inputs']}, {0})
        self.assertEqual([s['name'] for s in state['sinks']], ['DirectAudio'])

    def test_pulseaudio_output_comes_back_when_pipewire_stops(self):
        self.start_following()
        self.send("update: id:0 key:'default.configured.audio.sink' value:'{\"name\": \"remote\"}' type:'Spa:String:JSON'")
        self.pulse_when(lambda s: s['default'] == 'remote' and all(sink != 0 for _, sink in s['inputs']))
        self.run_helper('stop')
        state = json.loads(self.pulse.read_text())
        self.assertEqual('DirectAudio', state['default'])
        self.assertEqual(['DirectAudio'], [s['name'] for s in state['sinks']])
        self.assertNotIn('module-null-sink', [m['name'] for m in state['modules']])
        self.assertEqual({sink for _, sink in state['inputs']}, {0})

    def test_the_feed_and_its_follower_run_apart_in_a_session_with_workers(self):
        # droiddeck-spawn stands in for the app: the pids listed must be ones `stop` can signal.
        spawn = self.root / 'droiddeck-spawn'
        spawn.write_text(SPAWN)
        spawn.chmod(0o755)
        self.helper.write_text(self.helper.read_text().replace('/usr/local/bin/droiddeck-spawn', str(spawn)))
        log = self.root / 'spawned.log'
        self.environment.update(DD_SPAWN='workers', SPAWN_LOG=str(log))
        self.start_following()
        metadata, follower = log.read_text().splitlines()
        self.assertIn('pw-metadata -m 0 default.configured.audio.sink', metadata)
        self.assertTrue(follower.endswith('droiddeck-pipewire follow'), follower)
        self.send("update: id:0 key:'default.configured.audio.sink' value:'{\"name\": \"remote\"}' type:'Spa:String:JSON'")
        self.pulse_when(lambda s: s['default'] == 'remote' and all(sink != 0 for _, sink in s['inputs']))
        self.run_helper('stop')
        self.assertEqual('DirectAudio', json.loads(self.pulse.read_text())['default'])

    def test_stop_ends_the_metadata_feed_too(self):
        self.start_following()
        pids = (self.runtime / 'droiddeck-pipewire/pids').read_text().split()
        self.assertEqual(len(pids), 4)
        feed = pids[-2]
        self.assertIn(str(self.feed), Path('/proc/%s/cmdline' % feed).read_text())
        self.run_helper('stop')
        stat = Path('/proc/%s/stat' % feed)
        for _ in range(20):
            try:
                if stat.read_text().rsplit(')', 1)[1].split()[0] in 'ZX':
                    return
            except FileNotFoundError:
                return
            time.sleep(0.1)
        self.fail('pw-metadata outlived stop')

    def test_a_process_that_outlives_stop_keeps_its_pid_and_blocks_start(self):
        self.pack('exec sleep 30')
        lingering = subprocess.Popen(['sh', '-c', "trap '' TERM; echo ready; while :; do sleep 0.1; done"],
                                     stdout=subprocess.PIPE, text=True)
        self.addCleanup(lambda: (lingering.kill(), lingering.wait(), lingering.stdout.close()))
        self.assertEqual('ready\n', lingering.stdout.readline())
        pids = self.runtime / 'droiddeck-pipewire/pids'
        pids.parent.mkdir(parents=True, exist_ok=True)
        pids.write_text('%d\n' % lingering.pid)
        result = self.run_helper('stop')
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual([str(lingering.pid)], pids.read_text().split())
        result = self.run_helper('start')
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual([str(lingering.pid)], pids.read_text().split())
        self.assertFalse((self.runtime / 'pipewire-0').exists())

    def test_existing_pulseaudio_sinks_are_never_unloaded(self):
        self.start_following()
        self.send("update: id:0 key:'default.configured.audio.sink' value:'{\"name\":\"DirectAudio\"}' type:'Spa:String:JSON'")
        self.send("update: id:0 key:'default.configured.audio.sink' value:'{\"name\":\"remote\"}' type:'Spa:String:JSON'")
        self.pulse_when(lambda s: s['default'] == 'remote' and all(sink != 0 for _, sink in s['inputs']))
        state = json.loads(self.pulse.read_text())
        state['modules'] = [m for m in state['modules'] if m['name'] != 'module-null-sink']
        state['modules'].append({'id': 2, 'name': 'module-pipe-source', 'args': 'source_name=DirectAudioMic'})
        self.pulse.write_text(json.dumps(state))
        self.writer.close()
        self.follower_done()
        state = json.loads(self.pulse.read_text())
        self.assertEqual('DirectAudio', state['default'])
        self.assertIn('module-directaudio-native-sink', [m['name'] for m in state['modules']])
        self.assertIn('module-pipe-source', [m['name'] for m in state['modules']])
        self.assertNotIn(['unload-module', '2'], state['calls'])


if __name__ == '__main__':
    unittest.main()
