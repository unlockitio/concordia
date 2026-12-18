#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Offline source-contract guards, not Compose or ledger acceptance."""
from pathlib import Path
import subprocess
import unittest

HERE = Path(__file__).resolve().parent

class IndependentWorkers(unittest.TestCase):
    def test_startup_has_consumers_without_automatic_opening(self):
        source = (HERE / 'run-demo.sh').read_text()
        startup = source.split('start_agents() {', 1)[1].split('\n}\n', 1)[0]
        self.assertNotIn('capture_initial_proposal_cohort_under_lifetime_lock', startup)
        self.assertNotIn('    start_batches\n', source)
        self.assertIn('resolver executor', startup)
        self.assertIn('reviewer intake', startup)
        self.assertIn('start_up_consumer vote-importer', startup)
        self.assertIn('start_up_consumer historical-attestor', startup)
        self.assertNotIn('round-opener', startup)

    def test_retired_batch_and_cohort_consumers_fail_without_services(self):
        for args in [('batch', 'proposals', '1'), ('worker', 'vote-importer', 'proposals', '1')]:
            result = subprocess.run(['sh', str(HERE / 'run-demo.sh'), *args], capture_output=True, text=True)
            self.assertEqual(2, result.returncode, result.stderr)
            self.assertRegex(result.stderr, 'retired')

    def test_stop_names_only_selected_role(self):
        source = (HERE / 'run-demo.sh').read_text()
        control = (HERE / 'worker-control.sh').read_text()
        stop = control.split('worker_stop_unlocked() {', 1)[1].split('\n}\n', 1)[0]
        self.assertIn('docker stop "$_wst_name"', stop)
        self.assertIn('label=com.docker.compose.service=$WR_ROLE', control)
        self.assertIn('worker_build_and_run_unlocked "$1" -d --rm --no-deps --name "babycdf-live-$1-continuous"', source)

    def test_worker_build_failure_prevents_launch_and_success_builds_first(self):
        source = (HERE / 'run-demo.sh').read_text()
        functions = source[source.index('worker_build_and_run() {'):source.index('batch_compose_unlocked() {')]
        adapter = '''
worker_lifetime_run() { printf 'lock\\n'; "$@"; }
batch_compose_unlocked() {
  printf '%s\\n' "$*"
  if [ "$1" = build ]; then return "$BUILD_STATUS"; fi
}
'''
        for role, flags in [('vote-importer', '--rm --no-deps -T'),
                            ('historical-attestor', '--rm --no-deps -T'),
                            ('vote-importer', '-d --rm --no-deps --name continuous'),
                            ('round-opener', '--rm --no-deps -T')]:
            for status in (0, 7):
                script = functions + adapter + '\nworker_build_and_run ' + role + ' ' + flags
                result = subprocess.run(['sh', '-c', script], env={'BUILD_STATUS': str(status)}, capture_output=True, text=True)
                lines = result.stdout.splitlines()
                self.assertEqual('lock', lines[0])
                self.assertEqual('build ' + role, lines[1])
                self.assertEqual(status, result.returncode)
                if status:
                    self.assertEqual(2, len(lines), result.stdout)
                else:
                    self.assertEqual('run ' + flags + ' ' + role, lines[2])

    def test_consumer_adapter_precedes_manifest_requirement(self):
        source = (HERE / 'compose/agents/entrypoint.sh').read_text()
        self.assertIn('--rounds 6865', source)
        self.assertNotIn('MANIFEST=${COHORT_MANIFEST:-}', source)
        self.assertIn('--worker-role round-opener --ledger', source)

if __name__ == '__main__':
    unittest.main()
