import os
from pathlib import Path
import shlex
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin/droiddeck-desktop-clipboard'
SIGNAL = 'signal sender=:1.35 -> destination=(null destination) path=/klipper; interface=org.kde.klipper.klipper; member=clipboardHistoryUpdated'


class DesktopClipboardTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix='droiddeck clip ')
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.bin = self.root / 'bin'
        self.bin.mkdir()
        self.helper_args = self.root / 'helper-args'
        helper = self.bin / 'helper'
        helper.write_text(f'#!/bin/bash\nprintf "%s\\n" "$@" > {shlex.quote(str(self.helper_args))}\n')
        helper.chmod(0o755)
        script = self.bin / 'droiddeck-desktop-clipboard'
        script.write_text(SCRIPT.read_text().replace('/usr/local/bin/droiddeck-clipboard', shlex.quote(str(helper))))
        script.chmod(0o755)
        self.script = script
        self.android = self.root / 'android-clipboard'
        self.guest = self.root / 'guest-clipboard'

    def tool(self, name, body):
        path = self.bin / name
        path.write_text('#!/bin/bash\n' + body)
        path.chmod(0o755)

    def run_script(self, history, guest=True, signals=None, before=(), startup_failure=False):
        if isinstance(history, str):
            history = [history]
        for index, text in enumerate(before):
            (self.root / f'before-{index}').write_text(text)
        for index, text in enumerate(history):
            (self.root / f'after-{index}').write_text(text)
        count = signals if signals is not None else len(history)
        emit = '\n'.join(f'echo "{SIGNAL}"' for _ in range(count))
        self.tool('dbus-monitor', f'''{emit}
echo "signal other member=NameAcquired"
''')
        fail_once = ''
        if startup_failure:
            failure = shlex.quote(str(self.root / 'failed-once'))
            fail_once = f'[ -f {failure} ] || {{ touch {failure}; exit 1; }}\n'
            self.tool('sleep', 'exit 0\n')
        self.tool('qdbus6', fail_once + f'''prefix=after
[ -f "{self.root}/baseline-read" ] || {{ touch "{self.root}/baseline-read"; prefix=before; }}
file="{self.root}/$prefix-$4"
[ ! -f "$file" ] || cat "$file"
echo
''')
        env = dict(os.environ, PATH=f'{self.bin}:{os.environ["PATH"]}', DISPLAY=':0',
                   DD_ANDROID_CLIPBOARD=str(self.android))
        env.pop('DD_GUEST_CLIPBOARD', None)
        env.pop('DD_LAUNCH_DIR', None)
        if guest:
            env['DD_GUEST_CLIPBOARD'] = str(self.guest)
        subprocess.run(['bash', str(self.script)], env=env, check=True, timeout=20)

    def guest_updates(self):
        return sorted(self.root.glob('guest-clipboard.queue.*.ready'))

    def test_guest_copy_reaches_android_file_with_exact_text(self):
        self.run_script('line one\n\nline two\n')
        updates = self.guest_updates()
        self.assertEqual(len(updates), 1)
        self.assertEqual(updates[0].read_text(), 'line one\n\nline two\n')
        self.assertFalse(list(self.root.glob('guest-clipboard.queue.*.pending')))

    def test_trailing_newline_of_copied_text_is_kept(self):
        self.run_script('text\n')
        self.assertEqual([path.read_text() for path in self.guest_updates()], ['text\n'])

    def test_empty_clipboard_is_not_forwarded(self):
        self.run_script('')
        self.assertFalse(self.guest_updates())

    def test_oversized_text_is_not_forwarded(self):
        self.run_script('a' * 300000)
        self.assertFalse(self.guest_updates())

    def test_rapid_copies_are_queued_in_order(self):
        self.run_script(['second copy', 'first copy'], signals=2)
        self.assertEqual([path.read_text() for path in self.guest_updates()], ['first copy', 'second copy'])

    def test_copies_made_before_the_first_read_are_not_lost_or_repeated(self):
        self.run_script(['c', 'b', 'a'], signals=3, before=['old'])
        self.assertEqual([path.read_text() for path in self.guest_updates()], ['a', 'b', 'c'])

    def test_copy_between_baseline_and_monitor_start_is_forwarded(self):
        self.run_script(['gap', 'old'], signals=0, before=['old'])
        self.assertEqual([path.read_text() for path in self.guest_updates()], ['gap'])

    def test_burst_larger_than_sixteen_is_delivered_complete_and_in_order(self):
        texts = [f'copy {number}' for number in range(30, 0, -1)]
        self.run_script(texts + ['old'], signals=1, before=['old'])
        self.assertEqual([path.read_text() for path in self.guest_updates()], texts[::-1])

    def test_history_shifting_during_a_scan_neither_repeats_nor_loses_entries(self):
        counter = self.root / 'calls'
        self.tool('dbus-monitor', f'echo "{SIGNAL}"\n')
        self.tool('qdbus6', f'''calls=$(cat "{counter}" 2>/dev/null || echo 0)
calls=$((calls + 1))
echo $calls > "{counter}"
if [ $calls -le 1 ]; then history=(old)
elif [ $calls -le 3 ]; then history=(b a old)
else history=(c b a old)
fi
printf '%s\\n' "${{history[$4]}}"
''')
        env = dict(os.environ, PATH=f'{self.bin}:{os.environ["PATH"]}', DISPLAY=':0',
                   DD_ANDROID_CLIPBOARD=str(self.android), DD_GUEST_CLIPBOARD=str(self.guest))
        env.pop('DD_LAUNCH_DIR', None)
        subprocess.run(['bash', str(self.script)], env=env, check=True, timeout=20)
        self.assertEqual([path.read_text() for path in self.guest_updates()], ['a', 'b', 'c'])

    def test_text_copied_before_startup_is_not_forwarded(self):
        self.run_script(['old'], before=['old'])
        self.assertFalse(self.guest_updates())

    def test_failed_startup_read_does_not_publish_old_history(self):
        self.run_script(['old'], before=['old'], startup_failure=True)
        self.assertFalse(self.guest_updates())

    def test_failed_publication_is_retried_in_order(self):
        counter = shlex.quote(str(self.root / 'move-attempts'))
        self.tool('mv', f'''attempt=$(cat {counter} 2>/dev/null || echo 0)
attempt=$((attempt + 1))
echo "$attempt" > {counter}
[ "$attempt" -ne 2 ] || exit 1
command -p mv "$@"
''')
        self.run_script(['third', 'second', 'first', 'old'], signals=2, before=['old'])
        self.assertEqual([path.read_text() for path in self.guest_updates()], ['first', 'second', 'third'])
        self.assertFalse(list(self.root.glob('guest-clipboard.queue.*.pending')))

    def test_only_entries_newer_than_the_last_delivered_are_forwarded(self):
        self.run_script(['new', 'old'], before=['old'])
        self.assertEqual([path.read_text() for path in self.guest_updates()], ['new'])

    def test_android_helper_runs_with_android_file_only(self):
        self.run_script('x')
        self.assertEqual(self.helper_args.read_text().splitlines(), [str(self.android)])

    def test_without_guest_path_nothing_is_forwarded(self):
        self.run_script('x', guest=False)
        self.assertFalse(self.guest_updates())
        self.assertEqual(self.helper_args.read_text().splitlines(), [str(self.android)])


if __name__ == '__main__':
    unittest.main()
