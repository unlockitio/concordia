#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Exercise independent worker build/run ordering against a shell adapter."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

HERE = Path(__file__).resolve().parent
SOURCE = (HERE / 'run-demo.sh').read_text()
def function(name):
    start = SOURCE.index(name + '() {')
    return SOURCE[start:SOURCE.index('\n}', start) + 2]

class WorkerOrchestration(unittest.TestCase):
    def run_worker(self, role, failure=0, detached=False):
        script = 'set -eu\n' + function('worker_build_and_run') + '\n' + function('worker_build_and_run_unlocked') + '''
worker_lifetime_run() { printf 'lock\\n'; "$@"; }
batch_compose_unlocked() {
  printf '%s|%s\\n' "$*" "$INTAKE_BATCH_KIND"
  if [ "$1" = build ]; then return "$BUILD_STATUS"; fi
}
worker_build_and_run "$ROLE" $FLAGS
'''
        return subprocess.run(['sh','-c',script],text=True,capture_output=True,
            env=dict(os.environ,ROLE=role,BUILD_STATUS=str(failure),INTAKE_BATCH_KIND='proposals',
                     FLAGS='-d --rm --no-deps' if detached else '--rm --no-deps -T'))

    def test_selected_roles_build_before_independent_launch(self):
        for role in ('round-opener','vote-importer','historical-attestor'):
            with self.subTest(role=role):
                result=self.run_worker(role)
                self.assertEqual(0,result.returncode,result.stderr)
                self.assertEqual(['lock','build '+role+'|proposals','run --rm --no-deps -T '+role+'|proposals'],result.stdout.splitlines())

    def test_detached_consumer_preserves_build_order(self):
        result=self.run_worker('historical-attestor',detached=True)
        self.assertEqual(0,result.returncode,result.stderr)
        self.assertEqual('build historical-attestor|proposals',result.stdout.splitlines()[1])
        self.assertEqual('run -d --rm --no-deps historical-attestor|proposals',result.stdout.splitlines()[2])

    def test_worker_progress_blocks_destructive_cleanup(self):
        with tempfile.TemporaryDirectory(dir=os.environ['BABYCDF_BUILD_ROOT']) as directory:
            progress=Path(directory)/'vote-importer-cohort.progress'
            progress.write_text('unreconciled progress')
            result=subprocess.run(['sh',str(HERE/'compose/check-journal.sh'),directory],text=True,capture_output=True)
            self.assertEqual(2,result.returncode)
            self.assertIn('explicit reconciliation',result.stderr)
            self.assertEqual('unreconciled progress',progress.read_text())

    def test_failed_build_prevents_every_role_launch(self):
        for role in ('round-opener','vote-importer','historical-attestor'):
            result=self.run_worker(role,failure=4)
            self.assertEqual(4,result.returncode)
            self.assertEqual(['lock','build '+role+'|proposals'],result.stdout.splitlines())

    def test_retired_batch_refuses_before_launch(self):
        result=subprocess.run(['sh',str(HERE/'run-demo.sh'),'batch','proposals','1'],text=True,capture_output=True)
        self.assertEqual(2,result.returncode)
        self.assertIn('batch is retired',result.stderr)

    def test_automatic_consumers_do_not_restore_cohort_opening_chain(self):
        self.assertNotIn('run_cohort_workers() {',SOURCE)
        agents=function('start_agents')
        for role in ('round-opener','cohort-capture'):
            self.assertNotIn(role,agents)
        self.assertIn('start_up_consumer vote-importer',agents)
        self.assertIn('start_up_consumer historical-attestor',agents)

if __name__=='__main__': unittest.main()
