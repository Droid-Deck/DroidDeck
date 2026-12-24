"""Session helpers that run as threads of droiddeck-agent."""
import importlib.machinery
import importlib.util
import json
import os
from pathlib import Path
import shlex
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import unittest

BIN = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin'

TICKING = """
from pathlib import Path


def main(argv, stopping):
    here = Path(__file__).parent
    (here / 'argv').write_text(repr(argv))
    ticks = 0
    while not stopping.wait(0.02):
        ticks += 1
        (here / 'ticks.new').write_text(str(ticks))
        (here / 'ticks.new').replace(here / 'ticks')
    (here / 'closed').touch()
    raise SystemExit(0)
"""

STUCK = """
import time


def main(argv, stopping):
    time.sleep(60)
"""

CRASHING = """
def main(argv):
    raise RuntimeError('login1 broke')
"""

EXITING = """
import sys


def main(argv):
    sys.exit('login1 has no session directory')
"""


def wait_for(case, condition, message, timeout=10):
    deadline = time.monotonic() + timeout
    while not condition():
        case.assertLess(time.monotonic(), deadline, message)
        time.sleep(0.02)


@unittest.skipUnless(os.name == 'posix', 'requires Linux')
class HostedHelperTest(unittest.TestCase):

    def start(self, login1=CRASHING, pace=TICKING):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        shutil.copy(BIN / 'droiddeck-agent', self.root)
        (self.root / 'droiddeck-login1').write_text(login1)
        (self.root / 'droiddeck-pace-cores').write_text(pace)
        self.log = self.root / 'log'
        env = {k: v for k, v in os.environ.items() if k != 'DISPLAY'}
        with self.log.open('w') as log:
            self.agent = subprocess.Popen([sys.executable, str(self.root / 'droiddeck-agent'), '--no-focus'],
                                          env=dict(env, DD_LAUNCH_DIR=str(self.root)), stdout=log, stderr=log)
        self.addCleanup(self.agent.wait)
        self.addCleanup(self.agent.kill)

    def ask(self, name='request', **request):
        requests = self.root / 'agent/req'
        requests.mkdir(parents=True, exist_ok=True)
        (requests / 'new.tmp').write_text(json.dumps(request))
        (requests / 'new.tmp').replace(requests / (name + '.json'))
        answer = self.root / 'agent/resp' / (name + '.json')
        wait_for(self, answer.exists, 'the agent did not answer')
        result = json.loads(answer.read_text())
        answer.unlink()
        return result

    def ticks(self):
        try:
            return int((self.root / 'ticks').read_text())
        except FileNotFoundError:
            return 0

    def test_a_crashing_helper_leaves_the_agent_and_the_other_helper_running(self):
        self.start()
        answer = self.ask(kind='host', program='droiddeck-pace-cores', argv=['/hud', 'b c'])
        self.assertTrue(answer['ok'])
        self.assertEqual(answer['pid'], self.agent.pid)
        self.assertTrue(self.ask(kind='host', program='droiddeck-login1', argv=[])['ok'])
        wait_for(self, lambda: 'droiddeck-login1 ended' in self.log.read_text(), 'the crash was not logged')
        self.assertIn('RuntimeError: login1 broke', self.log.read_text())
        seen = self.ticks()
        wait_for(self, lambda: self.ticks() > seen + 3, 'the other helper stopped')
        self.assertEqual((self.root / 'argv').read_text(), "['/hud', 'b c']")
        self.assertTrue(self.ask(kind='ping')['ok'])
        self.assertIsNone(self.agent.poll())

    @unittest.skipUnless(sys.maxsize > 2**32 and os.confstr('CS_GNU_LIBC_VERSION'), 'requires 64-bit glibc')
    def test_the_threads_share_one_heap(self):
        self.start()
        self.ask(kind='host', program='droiddeck-pace-cores', argv=[])
        wait_for(self, lambda: self.ticks() > 3, 'the helper did not run')
        self.assertTrue(self.ask(kind='ping')['ok'])
        heaps = []  # a thread's heap starts at a multiple of 64 MB, which it reserves
        previous = None
        for line in Path('/proc/%d/maps' % self.agent.pid).read_text().splitlines():
            span, mode = line.split()[:2]
            start, end = (int(value, 16) for value in span.split('-'))
            if previous and previous[2] == 'rw-p' and mode == '---p' and previous[1] == start and end - previous[0] == 64 << 20:
                heaps.append(span)
            previous = start, end, mode
        self.assertEqual(heaps, [])

    def test_a_helper_that_exits_leaves_the_agent_running(self):
        self.start(login1=EXITING)
        self.ask(kind='host', program='droiddeck-login1', argv=[])
        wait_for(self, lambda: 'login1 has no session directory' in self.log.read_text(), 'the reason was not logged')
        self.assertTrue(self.ask(kind='ping')['ok'])

    def test_a_script_that_does_not_load_leaves_the_agent_running(self):
        self.start(login1='import no_such_module\n')
        self.ask(kind='host', program='droiddeck-login1', argv=[])
        wait_for(self, lambda: 'droiddeck-login1 ended' in self.log.read_text(), 'the failure was not logged')
        self.assertTrue(self.ask(kind='ping')['ok'])

    def test_a_helper_runs_once_at_a_time_and_again_after_it_ended(self):
        self.start()
        self.assertTrue(self.ask(kind='host', program='droiddeck-pace-cores', argv=[])['ok'])
        self.assertEqual(self.ask(kind='host', program='droiddeck-pace-cores', argv=[])['error']['code'], 'ALREADY_RUNNING')
        self.assertTrue(self.ask(kind='host', program='droiddeck-login1', argv=[])['ok'])
        wait_for(self, lambda: 'droiddeck-login1 ended' in self.log.read_text(), 'it did not end')
        time.sleep(0.1)
        self.assertTrue(self.ask(kind='host', program='droiddeck-login1', argv=[])['ok'])

    def test_a_request_taken_back_before_the_agent_claims_it_is_not_run(self):
        loader = importlib.machinery.SourceFileLoader('agent_under_test', str(BIN / 'droiddeck-agent'))
        agent = importlib.util.module_from_spec(importlib.util.spec_from_loader(loader.name, loader))
        loader.exec_module(agent)
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'droiddeck-login1.json'
            path.write_text(json.dumps({'kind': 'ping'}))
            taken = []
            agent.reply = lambda *_: taken.append(1) or {}
            agent.write_json = lambda *_: None
            real = agent.json.loads

            class Racing:
                @staticmethod
                def loads(data):
                    path.unlink()
                    return real(data)
            agent.json = Racing
            agent.answer(Path(tmp), path)
            self.assertEqual(taken, [])

    def test_stopping_skips_a_helper_that_has_not_started(self):
        loader = importlib.machinery.SourceFileLoader('agent_under_test', str(BIN / 'droiddeck-agent'))
        agent = importlib.util.module_from_spec(importlib.util.spec_from_loader(loader.name, loader))
        loader.exec_module(agent)
        started = []
        agent.HostedHelper.start = lambda helper: (agent.HostedHelper.stop_all(), started.append(helper))
        agent.trim_memory_later = lambda: None
        agent.HostedHelper.launch('droiddeck-pace-cores', [])
        self.assertEqual(len(started), 1)

    def test_only_the_known_helpers_can_be_asked_for(self):
        self.start()
        for request in ({'program': 'droiddeck-session', 'argv': []}, {'program': '../droiddeck-login1', 'argv': []},
                        {'argv': []}, {'program': 'droiddeck-login1'}, {'program': 'droiddeck-login1', 'argv': [1]}):
            with self.subTest(request):
                self.assertEqual(self.ask(kind='host', **request)['error']['code'], 'INVALID_REQUEST')

    def test_a_signal_lets_the_helper_clean_up_first(self):
        for signum in (signal.SIGTERM, signal.SIGHUP):
            with self.subTest(signum):
                self.start()
                self.ask(kind='host', program='droiddeck-pace-cores', argv=[])
                wait_for(self, lambda: self.ticks() > 0, 'it did not start')
                self.agent.send_signal(signum)
                self.assertEqual(self.agent.wait(timeout=5), 128 + signum)
                self.assertTrue((self.root / 'closed').exists())

    def test_a_stuck_helper_does_not_keep_the_agent(self):
        self.start(pace=STUCK)
        self.ask(kind='host', program='droiddeck-pace-cores', argv=[])
        started = time.monotonic()
        self.agent.terminate()
        self.agent.wait(timeout=8)
        self.assertLess(time.monotonic() - started, 5)

    @unittest.skipUnless(Path('/proc/thread-self').exists(), 'requires Linux')
    def test_the_real_pacing_helper_releases_the_launcher_governor(self):
        self.start(pace=(BIN / 'droiddeck-pace-cores').read_text())
        (self.root / 'droiddeck-launcher-cores').write_text(
            "from pathlib import Path\nPOLL = 0.05\n\n\nclass Governor:\n"
            "    def __init__(self, focus):\n        self.focus = Path(focus)\n\n"
            "    def tick(self):\n        self.focus.with_name('ticked').touch()\n\n"
            "    def close(self):\n        self.focus.with_name('closed').touch()\n")
        self.ask(kind='host', program='droiddeck-pace-cores',
                 argv=[str(self.root / 'frames'), '--with-launcher-cores', str(self.root / 'focus.json')])
        wait_for(self, (self.root / 'ticked').exists, 'the governor did not tick: ' + self.log.read_text())
        self.agent.terminate()
        self.agent.wait(timeout=5)
        self.assertTrue((self.root / 'closed').exists())


@unittest.skipUnless(os.name == 'posix' and shutil.which('bash'), 'requires bash')
class SessionHostTest(unittest.TestCase):

    def run_shell(self, script):
        session = (BIN / 'droiddeck-session').read_text()
        first = session.index('agent_pid=\n')
        functions = session[first:session.index('nap() {', first)]
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        for name in ('droiddeck-pace-cores', 'droiddeck-text-input'):
            program = self.root / name
            program.write_text('#!/bin/sh\nline=$(printf " [%%s]" "$@")\nprintf "%%s\\n" "%s$line"\n' % name)
            program.chmod(0o755)
        functions = functions.replace('"/usr/local/bin/$1"', shlex.quote(str(self.root)) + '/"$1"')
        prelude = ('nap() { sleep 0.01; }\n'
                   'dd_spawn() { echo "spawn $*"; sleep 30 & dd_spawned=$!; [ -n "${broken:-}" ] || : > "$DD_LAUNCH_DIR/steam-sleep-ready"; }\n')
        done = subprocess.run(['bash', '-uc', prelude + functions + script + '\nkill $(jobs -p) 2>/dev/null\n'],
                              env={'PATH': os.environ['PATH'], 'DD_LAUNCH_DIR': str(self.root)},
                              stdout=subprocess.PIPE, text=True, timeout=20)
        return done.stdout.splitlines()

    def requests(self):
        return sorted(path.name for path in (self.root / 'agent/req').glob('*'))

    def test_the_request_carries_the_arguments(self):
        self.run_shell('sleep 30 & agent_pid=$!\nagent_host droiddeck-pace-cores \'/a "b" \\c d\' --with-launcher-cores')
        self.assertEqual(self.requests(), ['droiddeck-pace-cores.json'])
        self.assertEqual(json.loads((self.root / 'agent/req/droiddeck-pace-cores.json').read_text()),
                         {'kind': 'host', 'program': 'droiddeck-pace-cores', 'argv': ['/a "b" \\c d', '--with-launcher-cores']})

    def test_without_an_agent_login1_runs_on_its_own(self):
        for agent in ('', 'true & agent_pid=$!; wait $agent_pid\n'):
            with self.subTest(agent):
                lines = self.run_shell(agent + 'start_login1; login1_ready && echo ready; [ "$login_manager" = "$dd_spawned" ] && echo own')
                self.assertEqual(lines, ['spawn droiddeck-login1 --with-netmanager', 'ready', 'own'])
                self.assertFalse((self.root / 'agent/req').exists())

    def test_an_agent_that_took_the_request_is_the_login_manager(self):
        lines = self.run_shell('sleep 30 & agent_pid=$!\nstart_login1\nrm "$DD_LAUNCH_DIR"/agent/req/*.json\n'
                               ': > "$DD_LAUNCH_DIR/steam-sleep-ready"\nlogin1_ready && echo ready; [ "$login_manager" = "$agent_pid" ] && echo hosted')
        self.assertEqual(lines, ['ready', 'hosted'])

    def test_an_agent_that_never_takes_the_request_or_dies_is_replaced(self):
        for change in ('', 'kill $agent_pid; wait $agent_pid\n',
                       'rm "$DD_LAUNCH_DIR"/agent/req/*.json; kill $agent_pid; wait $agent_pid\n'):
            with self.subTest(change):
                lines = self.run_shell('sleep 30 & agent_pid=$!\nstart_login1\n' + change + 'login1_ready && echo ready')
                self.assertEqual(lines, ['== sleep: the agent did not run login1; starting it on its own',
                                         'spawn droiddeck-login1 --with-netmanager', 'ready'])
                self.assertEqual(self.requests(), [])

    def test_a_helper_runs_on_its_own_only_when_the_agent_did_not_take_it(self):
        for name in ('droiddeck-pace-cores', 'droiddeck-text-input'):
            with self.subTest(name):
                start = 'start_helper %s /first "b c"; p=$!\n' % name
                own = [name + ' [/first] [b c]']
                self.assertEqual(self.run_shell(start + 'wait $p'), own)
                self.assertEqual(self.run_shell('sleep 30 & agent_pid=$!\n' + start + 'wait $p'), own)
                self.assertEqual(self.requests(), [])
                self.assertEqual(self.run_shell('sleep 30 & agent_pid=$!\n' + start + 'rm "$DD_LAUNCH_DIR"/agent/req/*.json\nwait $p'), [])

    def test_two_helpers_the_agent_does_not_take_both_start(self):
        lines = self.run_shell('sleep 30 & agent_pid=$!\nstart_helper droiddeck-text-input /sock; a=$!\n'
                               'start_helper droiddeck-pace-cores /hud; b=$!\nwait $a $b')
        self.assertEqual(sorted(lines), ['droiddeck-pace-cores [/hud]', 'droiddeck-text-input [/sock]'])

    def test_the_session_ends_text_input_only_while_it_is_its_own_job(self):
        session = (BIN / 'droiddeck-session').read_text()
        first = session.index('    if [ -n "${ime_text_pid:-}" ]')
        stop = session[first:session.index('    ime_text_pid=\n', first)]
        other = subprocess.Popen(['sleep', '30'])
        self.addCleanup(other.wait)
        self.addCleanup(other.kill)
        state = 'kill -0 $p 2>/dev/null && echo runs || echo ended'
        self.assertEqual(self.run_shell('p=%d; ime_text_pid=$p\n%s\n%s' % (other.pid, stop, state)), ['runs'])
        self.assertEqual(self.run_shell('sleep 30 & sleep 30 & p=$!; ime_text_pid=$p\n%s\n%s' % (stop, state)), ['ended'])

    def test_a_login1_that_failed_is_reported(self):
        took = 'sleep 30 & agent_pid=$!\nstart_login1\nrm "$DD_LAUNCH_DIR"/agent/req/*.json\nlogin1_ready || echo failed'
        self.assertEqual(self.run_shell(took), ['failed'])
        self.assertEqual(self.run_shell('broken=1\nstart_login1\nlogin1_ready || echo failed'),
                         ['spawn droiddeck-login1 --with-netmanager', 'failed'])


if __name__ == '__main__':
    unittest.main()
