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

    def test_full_failure_stops_startup(self):
        result, calls = self.run_startup('full')
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(1, len(calls))

    def test_first_cycle_timeout_stops_before_reviewer_and_incremental(self):
        result, calls = self.run_startup('readiness')
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(2, len(calls))
        self.assertIn('first-cycle', result.stderr)
        self.assertNotIn('reviewer intake', '\n'.join(calls))

if __name__ == '__main__':
    unittest.main()
