#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Exercise the real bounded runner functions against a shell Compose stub."""
import os
from pathlib import Path
import subprocess
import unittest

HERE = Path(__file__).resolve().parent
SOURCE = (HERE / 'run-demo.sh').read_text()
def function(name):
    start = SOURCE.index(name + '() {')
    return SOURCE[start:SOURCE.index('\n}', start) + 2]

class WorkerOrchestration(unittest.TestCase):
    def run_workers(self, historical=False, failure=''):
        script = 'set -eu\n' + function('run_cohort_workers') + '''
batch_compose() {
  printf '%s|%s|%s|%s|%s\\n' "$*" "$COHORT_NAME" "$INTAKE_BATCH_INDEX" "$INTAKE_BATCH_SIZE" "$OPERATOR_BATCH_INDEX"
  case "$*" in *"$FAILURE") [ -z "$FAILURE" ] || return 7;; esac
}
run_cohort_workers proposals 2 2
'''
        return subprocess.run(['sh', '-c', script], text=True, capture_output=True,
            env=dict(os.environ, BABYCDF_HISTORICAL_REPLAY_ENABLED='true' if historical else '', FAILURE=failure))

    def test_separate_consumers_reuse_each_created_manifest(self):
        result = self.run_workers()
        self.assertEqual(0, result.returncode, result.stderr)
        rows = [line.split('|') for line in result.stdout.splitlines() if '|' in line]
        self.assertEqual(6, len(rows))
        for offset in range(2):
            group = rows[offset * 3:offset * 3 + 3]
            self.assertEqual(['run --rm --no-deps -T '+role for role in
                              ('cohort-capture','round-opener','vote-importer')], [row[0] for row in group])
            self.assertEqual(1, len({row[1] for row in group}))
            self.assertEqual([str(2 + offset)] * 3, [row[2] for row in group])
        self.assertIn('Historical attestor disabled', result.stdout)

    def test_historical_attestor_runs_after_importer_only_when_enabled(self):
        result = self.run_workers(historical=True)
        self.assertEqual(0, result.returncode, result.stderr)
        rows = result.stdout.splitlines()
        self.assertEqual(8, len(rows))
        self.assertIn('historical-attestor|', rows[3])
        self.assertIn('historical-attestor|', rows[7])

    def test_worker_progress_blocks_destructive_cleanup(self):
        import tempfile
        with tempfile.TemporaryDirectory(dir=os.environ['BABYCDF_BUILD_ROOT']) as directory:
            progress = Path(directory) / 'vote-importer-cohort.progress'
            progress.write_text('unreconciled progress')
            result = subprocess.run(['sh',str(HERE / 'compose/check-journal.sh'),directory],
                                    text=True,capture_output=True)
            self.assertEqual(2,result.returncode)
            self.assertIn('explicit reconciliation',result.stderr)
            self.assertEqual('unreconciled progress',progress.read_text())

    def test_capture_failure_stops_consumers(self):
        result = self.run_workers(failure='cohort-capture')
        self.assertEqual(7, result.returncode)
        self.assertNotIn('round-opener', result.stdout)
        self.assertNotIn('vote-importer', result.stdout)

if __name__ == '__main__':
    unittest.main()
