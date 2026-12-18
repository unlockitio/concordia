#!/usr/bin/env python3
"""Execute the real read-only journal check locally; Docker is always stubbed."""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest

HERE = Path(__file__).resolve().parent
CHECK = HERE / 'compose/check-journal.sh'


class JournalLifecycleTest(unittest.TestCase):
    def test_reader_configuration_is_isolated(self):
        config = (HERE / 'compose/journal-reader.yaml').read_text()
        for required in ('user: "65532:65532"', 'network_mode: none', 'read_only: true',
                         'external: true', 'babycdf-live_intake-journal}', 'nocopy: true',
                         'entrypoint: [sh]', 'cap_drop: [ALL]', '${BABYCDF_JOURNAL_IMAGE:'):
            self.assertIn(required, config)
        for forbidden in ('depends_on:', 'service:canton', 'build:', 'networks:', '/app/entrypoint'):
            self.assertNotIn(forbidden, config)
        runner = (HERE / 'run-demo.sh').read_text()
        self.assertIn('--pull never', runner)
        self.assertIn('compose images -q intake', runner)
        self.assertIn('step 3 R', runner)

    def test_real_check_empty_intents_permissions_and_links(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / 'journal'
            root.mkdir()
            def status(path=root):
                return subprocess.run(['sh', str(CHECK), str(path)], capture_output=True).returncode
            self.assertEqual(status(), 0)
            intent = root / ('babycdf-vote-v1-' + 'b' * 64 + '.intent')
            intent.write_text('uncertain')
            self.assertNotEqual(status(), 0)
            receipt = intent.with_suffix('.receipt')
            receipt.write_text('reconciled')
            self.assertEqual(status(), 0)
            receipt.unlink()
            receipt.symlink_to(intent)
            self.assertNotEqual(status(), 0)
            receipt.unlink()
            receipt.write_text('reconciled')
            root.chmod(0)
            try:
                if os.geteuid() != 0:
                    self.assertNotEqual(status(), 0)
            finally:
                root.chmod(0o700)
            self.assertNotEqual(status(root / 'missing'), 0)
            self.assertNotEqual(status(intent), 0)
            link = root.parent / 'linked'
            link.symlink_to(root)
            self.assertNotEqual(status(link), 0)

    def test_stopped_intake_and_canton_execute_real_check(self):
        runner = (HERE / 'run-demo.sh').read_text()
        block = runner.split('  down)')[1].split('    ;;')[0]
        block = block[:block.index('    rm -f --')]
        for mode in ('clean', 'unresolved', 'unreadable', 'missing-volume', 'late-intent', 'stop-fails', 'still-running', 'unknown-state'):
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                journal = root / 'journal'
                journal.mkdir()
                if mode == 'unresolved':
                    (journal / ('babycdf-vote-v1-' + 'a' * 64 + '.intent')).write_text('uncertain')
                if mode == 'unreadable':
                    journal.chmod(0)
                try:
                    harness = '''set -eu
. "$HERE/worker-lifetime.sh"
compose() {
  [ -d "$STATE/worker-lifetime.lock" ] || return 99
  if [ "$1" = stop ]; then
    echo STOP >> "$LOG"
    [ "$MODE" != stop-fails ] || return 1
    if [ "$MODE" = late-intent ]; then printf uncertain > "$JOURNAL/babycdf-vote-v1-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.intent"; fi
    return 0
  fi
  if [ "$1" = ps ]; then
    echo CONFIRM >> "$LOG"
    case "$MODE" in still-running) printf '[{"State":"running"}]' ;; unknown-state) printf '{}' ;; *) printf '[{"State":"exited"}]' ;; esac
    return 0
  fi
 case "$1" in ps) return 0 ;; images) printf '%064d\\n' 0 ;; down) echo DOWN >> "$LOG" ;; *) return 99 ;; esac
}
docker() {
 [ -d "$STATE/worker-lifetime.lock" ] || return 99
 if [ "$1" = ps ]; then return 0; fi
 if [ "$1" = volume ]; then
   [ "$MODE" != missing-volume ] || return 1
   case "$2" in
     ls) printf '%s\\n' babycdf-live_resolver-journal babycdf-live_executor-journal babycdf-live_intake-journal ;;
     inspect) ;;
     *) return 99 ;;
   esac
   return 0
 fi
 printf '%s\\n' "$*" >> "$LOG"
 case "$*" in *journal-reader*) sh "$CHECK" "$JOURNAL" ;; *) return 99 ;; esac
}
''' + block
                    env = dict(os.environ, HERE=str(HERE), STATE=str(root), JOURNAL=str(journal), CHECK=str(CHECK), MODE=mode, LOG=str(root / 'calls'))
                    done = subprocess.run(['sh', '-c', harness], env=env, capture_output=True)
                    self.assertFalse((root / 'worker-lifetime.lock').exists(), done.stderr)
                    expected_clean = mode == 'clean'
                    if mode == 'unreadable' and os.geteuid() == 0:
                        continue
                    self.assertEqual(done.returncode == 0, expected_clean, done.stderr)
                    calls = (root / 'calls').read_text() if (root / 'calls').exists() else ''
                    self.assertEqual('DOWN' in calls, expected_clean)
                    if mode in ('stop-fails', 'still-running', 'unknown-state'):
                        self.assertNotIn('journal-reader.yaml', calls)
                    elif mode != 'missing-volume':
                        self.assertIn('journal-reader.yaml', calls)
                        self.assertIn('run --rm --no-deps --pull never -T journal-reader', calls)
                        self.assertLess(calls.index('STOP'), calls.index('CONFIRM'))
                        self.assertLess(calls.index('CONFIRM'), calls.index('journal-reader.yaml'))
                        if mode == 'clean':
                            self.assertLess(calls.index('journal-reader.yaml'), calls.index('DOWN'))
                finally:
                    journal.chmod(0o700)

    def test_worker_lifecycle_never_reads_or_removes_journals(self):
        control = (HERE / 'worker-control.sh').read_text()
        for forbidden in ('journal-reader', 'volume rm', '--volumes', ' -v ', ' -V ', 'down'):
            self.assertNotIn(forbidden, control)


if __name__ == '__main__':
    unittest.main()
