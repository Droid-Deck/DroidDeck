import json
import os
from pathlib import Path
import runpy
import select
import socket
import struct
import subprocess
import tempfile
import threading
import time
import unittest

IME = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin/droiddeck-ime'
HELPER = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin/droiddeck-text-input'


def message(obj, opcode, payload=b''):
    return struct.pack('<II', obj, ((8 + len(payload)) << 16) | opcode) + payload


def wl_string(value):
    data = value.encode() + b'\0'
    return struct.pack('<I', len(data)) + data + b'\0' * (-len(data) % 4)


class DesktopImeTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.session = Path(self.temp.name)
        self.server, client = socket.socketpair(socket.AF_UNIX, socket.SOCK_STREAM)
        self.addCleanup(self.server.close)
        env = dict(os.environ, DD_LAUNCH_DIR=str(self.session), WAYLAND_SOCKET=str(client.fileno()))
        self.proc = subprocess.Popen(['python3', str(IME)], env=env, pass_fds=[client.fileno()],
                                     stderr=subprocess.PIPE, text=True)
        client.close()
        self.addCleanup(self.stop)
        self.server.settimeout(5)
        self.assertEqual(self.read(12), message(1, 1, struct.pack('<I', 2)))
        self.server.sendall(message(2, 0, struct.pack('<I', 7) + wl_string('zwp_input_method_v1') + struct.pack('<I', 1)))
        bind = self.read(8 + 4 + len(wl_string('zwp_input_method_v1')) + 8)
        self.assertEqual(bind, message(2, 0, struct.pack('<I', 7) + wl_string('zwp_input_method_v1') + struct.pack('<II', 1, 3)))

    def stop(self):
        if self.proc.poll() is None:
            self.proc.kill()
        self.proc.wait(5)
        self.proc.stderr.close()

    def read(self, size):
        data = b''
        while len(data) < size:
            chunk = self.server.recv(size - len(data))
            if not chunk:
                break
            data += chunk
        return data

    def state(self, seq, timeout=5):
        path = self.session / 'agent/ime.json'
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                snapshot = json.loads(path.read_text())
            except (OSError, ValueError):
                snapshot = None
            if snapshot and snapshot['seq'] >= seq:
                return snapshot
            time.sleep(0.02)
        self.fail('ime.json never reached seq %d' % seq)

    def test_focus_and_blur_are_reported(self):
        self.server.sendall(message(3, 0, struct.pack('<I', 100)))
        self.assertTrue(self.state(1)['textField'])
        self.server.sendall(message(100, 2, struct.pack('<II', 0, 9)))
        snapshot = self.state(2)
        self.assertEqual((snapshot['textField'], snapshot['purpose']), (True, 9))
        self.server.sendall(message(3, 1, struct.pack('<I', 100)))
        self.assertEqual(self.read(8), message(100, 0))
        self.assertFalse(self.state(3)['textField'])
        self.assertEqual(oct((self.session / 'agent/ime.json').stat().st_mode & 0o777), '0o600')

    def test_switching_fields_does_not_flicker(self):
        self.server.sendall(message(3, 0, struct.pack('<I', 100)))
        self.assertTrue(self.state(1)['textField'])
        self.server.sendall(message(3, 1, struct.pack('<I', 100)) + message(3, 0, struct.pack('<I', 101)))
        self.assertEqual(self.read(8), message(100, 0))
        time.sleep(0.4)
        self.assertEqual(self.state(1), {'textField': True, 'hint': 0, 'purpose': 0, 'seq': 1})

    def test_compositor_exit_clears_the_field(self):
        self.server.sendall(message(3, 0, struct.pack('<I', 100)))
        self.assertTrue(self.state(1)['textField'])
        self.server.close()
        self.assertEqual(self.proc.wait(5), 0)
        self.assertFalse(self.state(2)['textField'])


    def test_a_protocol_error_clears_the_field(self):
        self.server.sendall(message(3, 0, struct.pack('<I', 100)))
        self.assertTrue(self.state(1)['textField'])
        self.server.sendall(message(1, 0, struct.pack('<II', 3, 1) + wl_string('bad request')))
        self.assertEqual(self.proc.wait(5), 1)
        self.assertFalse(self.state(2)['textField'])

    def focus(self, context=100, serial=0):
        self.server.sendall(message(3, 0, struct.pack('<I', context))
                            + message(context, 4, struct.pack('<I', serial)))
        self.assertTrue(self.state(1)['textField'])

    def open_text(self, text):
        data = text.encode('utf-8')
        client = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.addCleanup(client.close)
        client.settimeout(5)
        client.connect(str(self.session / 'ime-text.sock'))
        client.sendall(struct.pack('>I', len(data)) + data)
        return client

    def send_text(self, text):
        with self.open_text(text) as client:
            return client.recv(1)

    def answer_sync(self, callback):
        self.assertEqual(message(1, 0, struct.pack('<I', callback)), self.read(12))
        self.server.sendall(message(callback, 0, struct.pack('<I', 0)) + message(1, 1, struct.pack('<I', callback)))

    def commit_text(self, text, expected, callback=4):
        with self.open_text(text) as client:
            self.assertEqual(expected, self.read(len(expected)))
            readable, _, _ = select.select([client], [], [], 0.3)
            self.assertEqual([], readable, 'the reply must wait until the compositor has processed the commit')
            self.answer_sync(callback)
            return client.recv(1)

    def commit_message(self, context, serial, text):
        return message(context, 1, struct.pack('<I', serial) + wl_string(text))

    def assert_compositor_quiet(self):
        readable, _, _ = select.select([self.server], [], [], 0.3)
        self.assertEqual([], readable, 'the input method sent the compositor something')

    def test_text_is_committed_to_the_focused_field(self):
        self.focus(serial=5)
        expected = self.commit_message(100, 5, '中文 abc😀')
        self.assertEqual(b'\x01', self.commit_text('中文 abc😀', expected))
        self.assertEqual(b'\x01', self.commit_text('d', self.commit_message(100, 5, 'd')))

    def test_a_commit_after_the_compositor_closed_clears_the_field(self):
        self.focus()
        data = 'abc'.encode('utf-8')
        client = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.addCleanup(client.close)
        client.settimeout(5)
        client.connect(str(self.session / 'ime-text.sock'))
        client.sendall(struct.pack('>I', len(data)))
        time.sleep(0.1)
        self.server.close()
        try:
            client.sendall(data)
        except OSError:
            pass
        self.assertEqual(self.proc.wait(5), 0)
        self.assertFalse(self.state(2)['textField'])

    def test_text_is_refused_without_a_focused_field(self):
        self.assertEqual(b'\x00', self.send_text('abc'))
        self.assert_compositor_quiet()
        self.focus()
        self.server.sendall(message(3, 1, struct.pack('<I', 100)))
        self.assertEqual(self.read(8), message(100, 0))
        self.assertEqual(b'\x00', self.send_text('abc'))
        self.assert_compositor_quiet()

    def test_text_goes_to_the_field_focused_when_the_frame_completes(self):
        self.focus(serial=3)
        data = 'abc'.encode('utf-8')
        client = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.addCleanup(client.close)
        client.settimeout(5)
        client.connect(str(self.session / 'ime-text.sock'))
        client.sendall(struct.pack('>I', len(data)))
        time.sleep(0.1)
        self.server.sendall(message(3, 1, struct.pack('<I', 100)) + message(3, 0, struct.pack('<I', 101))
                            + message(101, 4, struct.pack('<I', 8)))
        self.assertEqual(message(100, 0), self.read(8))
        time.sleep(0.1)
        client.sendall(data)
        expected = self.commit_message(101, 8, 'abc')
        self.assertEqual(expected, self.read(len(expected)))
        self.answer_sync(4)
        self.assertEqual(b'\x01', client.recv(1))

    def test_text_is_refused_when_the_field_closes_before_the_frame_completes(self):
        self.focus()
        data = 'abc'.encode('utf-8')
        client = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.addCleanup(client.close)
        client.settimeout(5)
        client.connect(str(self.session / 'ime-text.sock'))
        client.sendall(struct.pack('>I', len(data)))
        time.sleep(0.1)
        self.server.sendall(message(3, 1, struct.pack('<I', 100)))
        self.assertEqual(message(100, 0), self.read(8))
        time.sleep(0.1)
        client.sendall(data)
        self.assertEqual(b'\x00', client.recv(1))
        self.assert_compositor_quiet()

    def test_focus_loss_after_submission_is_not_a_fallback_rejection(self):
        self.focus(serial=2)
        with self.open_text('abc') as client:
            expected = self.commit_message(100, 2, 'abc')
            self.assertEqual(expected, self.read(len(expected)))
            self.assertEqual(message(1, 0, struct.pack('<I', 4)), self.read(12))
            self.server.sendall(message(3, 1, struct.pack('<I', 100)))
            self.assertEqual(message(100, 0), self.read(8))
            self.server.sendall(message(4, 0, struct.pack('<I', 0)) + message(1, 1, struct.pack('<I', 4)))
            self.assertEqual(b'\x02', client.recv(1))

    def test_a_stalled_text_client_does_not_block_the_compositor_connection(self):
        client = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.addCleanup(client.close)
        client.settimeout(5)
        client.connect(str(self.session / 'ime-text.sock'))
        client.sendall(b'\x00\x00')
        time.sleep(0.05)
        self.server.sendall(message(3, 0, struct.pack('<I', 100)))
        self.assertTrue(self.state(1, timeout=0.3)['textField'])
        self.assertEqual(b'\x00', client.recv(1))

    def test_soft_controls_are_left_to_key_events(self):
        self.focus()
        for text in ('\b', '\r', 'line\n', '\t'):
            self.assertEqual(b'\x00', self.send_text(text), repr(text))
        self.assert_compositor_quiet()

    def test_long_text_is_split_on_character_boundaries(self):
        self.focus(serial=2)
        text = 'a' * 3071 + '中' + 'b' * 2000
        first = self.commit_message(100, 2, 'a' * 3071)
        second = self.commit_message(100, 2, '中' + 'b' * 2000)
        self.assertEqual(b'\x01', self.commit_text(text, first + second))
        self.assertLessEqual(max(len(first), len(second)), 4096)

    def test_text_socket_is_private_and_removed_on_exit(self):
        path = self.session / 'ime-text.sock'
        self.assertEqual(oct(path.stat().st_mode & 0o777), '0o600')
        self.server.close()
        self.assertEqual(self.proc.wait(5), 0)
        self.assertFalse(path.exists())

    def test_x11_helper_hands_text_to_the_input_method_before_xtest(self):
        helper = runpy.run_path(str(HELPER))
        targets = []

        class Bridge:
            def target_display(self):
                targets.append(True)
                return None

        path = helper['InputMethodRelay'](str(self.session / 'ime-text.sock'))
        self.addCleanup(path.close)
        self.assertFalse(helper['deliver'](Bridge(), 'abc', None, path))
        self.assertEqual([True], targets, 'without a focused field the text must fall back to X11')
        self.focus(serial=1)
        result = []
        worker = threading.Thread(target=lambda: result.append(helper['deliver'](Bridge(), 'abc', None, path)))
        worker.start()
        expected = self.commit_message(100, 1, 'abc')
        self.assertEqual(expected, self.read(len(expected)))
        self.answer_sync(4)
        worker.join(5)
        self.assertEqual([True], result)
        self.assertEqual([True], targets, 'committed text must not also be typed through X11')
        self.assertFalse(helper['deliver'](Bridge(), 'abc', None, helper['InputMethodRelay'](str(self.session / 'missing.sock'))))
        self.assertEqual([True, True], targets)

    def fake_input_method(self, respond):
        path = str(self.session / 'fake-ime.sock')
        listener = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.addCleanup(listener.close)
        listener.bind(path)
        listener.listen(1)

        def run():
            client, _ = listener.accept()
            with client:
                header = client.recv(4)
                client.recv(struct.unpack('>I', header)[0])
                respond(client)

        worker = threading.Thread(target=run, daemon=True)
        worker.start()
        return path

    def test_x11_helper_waits_for_a_slow_input_method_acknowledgement(self):
        helper = runpy.run_path(str(HELPER))
        targets = []

        class Bridge:
            def target_display(self):
                targets.append(True)
                return None

        def slow(client):
            time.sleep(1.5)
            client.sendall(b'\x01')

        self.assertTrue(helper['deliver'](Bridge(), 'abc', None, helper['InputMethodRelay'](self.fake_input_method(slow))))
        self.assertEqual([], targets, 'acknowledged text must not also be typed through X11')

    def test_x11_helper_leaves_an_unacknowledged_commit_unresolved(self):
        helper = runpy.run_path(str(HELPER))
        targets = []

        class Bridge:
            def target_display(self):
                targets.append(True)
                return None

        self.assertIsNone(helper['deliver'](Bridge(), 'abc', None, helper['InputMethodRelay'](self.fake_input_method(lambda client: None))))
        self.assertEqual([], targets, 'text that may already be committed must not be typed through X11')
        server, peer = socket.socketpair(socket.AF_UNIX, socket.SOCK_STREAM)
        self.addCleanup(peer.close)
        with server:
            helper['answer'](server, None)
        peer.settimeout(5)
        self.assertEqual(b'', peer.recv(1), 'an unresolved delivery must not be answered as accepted or rejected')

    def test_recovery_probe_waits_for_the_ime_barrier_after_a_timeout(self):
        helper = runpy.run_path(str(HELPER))
        helper['InputMethodRelay'].commit.__globals__['INPUT_METHOD_COMMIT_TIMEOUT'] = 0.05
        release = threading.Event()
        self.addCleanup(release.set)
        relay = helper['InputMethodRelay'](self.fake_input_method(
            lambda client: (release.wait(5), client.sendall(b'\x01'))))
        self.addCleanup(relay.close)
        self.assertIsNone(relay.commit('abc', None))

        def probe():
            server, peer = socket.socketpair()
            with server, peer:
                peer.settimeout(1)
                peer.sendall(b'\0' * 4)
                peer.shutdown(socket.SHUT_WR)
                helper['serve_connection'](server, None, relay)
                return peer.recv(1)

        self.assertEqual(b'', probe(), 'a helper probe is not a compositor barrier')
        release.set()
        self.assertTrue(select.select([relay.pending], [], [], 2)[0])
        self.assertEqual(b'\x00', probe(), 'the drained IME no longer blocks recovery')

    def test_x11_helper_falls_back_when_the_input_method_rejects(self):
        helper = runpy.run_path(str(HELPER))
        targets = []

        class Bridge:
            def target_display(self):
                targets.append(True)
                return None

        self.assertFalse(helper['deliver'](Bridge(), 'abc', None,
                                           helper['InputMethodRelay'](self.fake_input_method(lambda client: client.sendall(b'\x00')))))
        self.assertEqual([True], targets)

    def test_x11_helper_drops_text_cancelled_while_reaching_the_input_method(self):
        helper = runpy.run_path(str(HELPER))
        targets = []

        class Bridge:
            def target_display(self):
                targets.append(True)
                return None

        self.focus()
        answers = iter([False, True, True])
        self.assertFalse(helper['deliver'](Bridge(), 'abc', lambda: next(answers), helper['InputMethodRelay'](str(self.session / 'ime-text.sock'))))
        self.assert_compositor_quiet()
        self.assertEqual([], targets, 'cancelled text must not fall back to X11')


if __name__ == '__main__':
    unittest.main()
