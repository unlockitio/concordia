#!/usr/bin/env python3
"""Offline startup sequencing: mock Compose, never start containers."""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest

HERE = Path(__file__).resolve().parent

class StartupSequencing(unittest.TestCase):
    def run_startup(self, failure=''):
        source = (HERE / 'run-demo.sh').read_text()
        start = source.index('start_agents() {')
        function = source[start:source.index('\n}', start) + 2]
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / 'calls'
            script = '''set -eu
compose() {
  printf '%s\\n' "$*" >> "$LOG"
  case "$FAIL:$*" in
    full:*--exit-code-from*) return 17 ;;
    readiness:up*resolver*) echo 'first-cycle readiness timeout: resolver/executor' >&2; return 18 ;;
  esac
}
up_stage() { shift 2; "$@"; }
'''+function+'\nstart_agents\n'
            result = subprocess.run(['sh', '-c', script], text=True, capture_output=True,
                                    env=dict(os.environ, LOG=str(log), FAIL=failure, BABYCDF_STARTUP_TIMEOUT='180'))
            return result, log.read_text().splitlines()

    def test_full_then_ready_services_then_reviewer_then_incremental(self):
        result, calls = self.run_startup()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(3, len(calls))
        self.assertIn('--abort-on-container-exit --exit-code-from intake-full intake-full', calls[0])
        self.assertIn('--wait', calls[1])
        self.assertTrue(calls[1].endswith('resolver executor'))
        self.assertTrue(calls[2].endswith('reviewer intake'))

    def test_shutdown_covers_both_intake_lifecycles_before_journal_reads(self):
        source = (HERE / 'run-demo.sh').read_text().split('  down)', 1)[1]
        stop = source.index('compose stop intake-full intake resolver executor')
        confirm = source.index('for writer in intake-full intake resolver executor')
        check = source.index('journal-reader.yaml')
        self.assertLess(stop, confirm)
        self.assertLess(confirm, check)

    def run_down(self, state='', volumes='', inspect_failure=False):
        source = (HERE / 'run-demo.sh').read_text().split('  down)', 1)[1].split('    compose down --volumes', 1)[0]
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / 'calls'
            script = '''set -eu
compose() {
  printf 'compose %s\\n' "$*" >> "$LOG"
  case "$1" in
    ps) printf '%s\\n' "$WRITER_STATE" ;;
    images) printf 'abc123\\n' ;;
  esac
}
docker() {
  printf 'docker %s\\n' "$*" >> "$LOG"
  if [ "$1" = volume ]; then
    [ "$INSPECT_FAILURE" = 0 ] || return 9
    case "$2" in
      ls) printf '%s\\n' "$VOLUMES" ;;
      inspect) case "$VOLUMES" in *"$3"*) return 0 ;; *) return 1 ;; esac ;;
    esac
  fi
}
'''+source+'\nprintf "down permitted\\n"\n'
            result = subprocess.run(['sh', '-c', script], text=True, capture_output=True,
                env=dict(os.environ, LOG=str(log), HERE=str(HERE), WRITER_STATE=state,
                         VOLUMES=volumes, INSPECT_FAILURE=str(int(inspect_failure))))
            return result, log.read_text()

    def test_down_accepts_never_created_without_creating_reader_volume(self):
        result, calls = self.run_down()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('down permitted', result.stdout)
        self.assertNotIn('journal-reader.yaml', calls)

    def test_down_checks_existing_journals_even_without_writer_containers(self):
        volumes = '\n'.join('babycdf-live_'+writer+'-journal' for writer in ('resolver','executor','intake'))
        result, calls = self.run_down(volumes=volumes)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(3, calls.count('journal-reader.yaml'))

    def test_down_refuses_running_unknown_or_unreadable_state(self):
        for state in ('[{"State":"running"}]', '[{"State":"created"}]', '[{}]', 'invalid'):
            with self.subTest(state=state):
                result, calls = self.run_down(state=state)
                self.assertNotEqual(0, result.returncode)
                self.assertNotIn('journal-reader.yaml', calls)

    def test_down_refuses_volume_listing_failure(self):
        result, calls = self.run_down(inspect_failure=True)
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn('journal-reader.yaml', calls)

    def test_full_failure_stops_startup(self):
        result, calls = self.run_startup('full')
        self.assertEqual(17, result.returncode, result.stderr)
        self.assertEqual(1, len(calls))

    def test_real_stage_wrapper_renders_failure(self):
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / 'up-intake-full.log'
            script = '''set -eu
raw_log_path() { printf '%s\\n' "$STAGE_LOG"; }
. "$STAGE_WRAPPER"
fail_full() {
  i=0
  while [ "$i" -lt 35 ]; do
    printf 'full-line-%s\\n' "$i"
    i=$((i + 1))
  done
  return 17
}
up_stage intake-full 'Completing Intake FULL catalogue and checkpoint' fail_full
'''
            result = subprocess.run(['sh', '-c', script], text=True, capture_output=True,
                                    env=dict(os.environ, STAGE_LOG=str(log),
                                             STAGE_WRAPPER=str(HERE / 'up-stage.sh'), VERBOSE='0'))
            self.assertEqual(17, result.returncode, result.stderr)
            self.assertIn('[up] Completing Intake FULL catalogue and checkpoint ... FAILED (exit 17)',
                          result.stderr)
            self.assertIn('full-line-5\n', result.stderr)
            self.assertIn('full-line-34\n', result.stderr)
            self.assertNotIn('full-line-4\n', result.stderr)
            self.assertIn(f'Full stage log: {log}', result.stderr)
            self.assertEqual([f'full-line-{i}' for i in range(35)], log.read_text().splitlines())

    def test_first_cycle_timeout_stops_before_reviewer_and_incremental(self):
        result, calls = self.run_startup('readiness')
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(2, len(calls))
        self.assertIn('first-cycle', result.stderr)
        self.assertNotIn('reviewer intake', '\n'.join(calls))

if __name__ == '__main__':
    unittest.main()
