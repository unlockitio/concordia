#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Offline host coordination and current service-label shutdown guards."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

HERE=Path(__file__).resolve().parent
SOURCE=(HERE/'run-demo.sh').read_text()
class WorkerLifetime(unittest.TestCase):
    def environment(self, root):
        return dict(os.environ,STATE=str(root),HELPER=str(HERE/'worker-lifetime.sh'))
    def test_shutdown_lock_blocks_new_launch_without_running_command(self):
        with tempfile.TemporaryDirectory(dir=os.environ['BABYCDF_BUILD_ROOT']) as directory:
            script='''. "$HELPER"
worker_lifetime_acquire || exit $?
worker_lifetime_run sh -c 'echo LAUNCHED'
code=$?
worker_lifetime_release
exit "$code"
'''
            result=subprocess.run(['sh','-c',script],env=self.environment(directory),text=True,capture_output=True)
            self.assertEqual(2,result.returncode)
            self.assertNotIn('LAUNCHED',result.stdout)
            self.assertFalse((Path(directory)/'worker-lifetime.lock').exists())
    def test_launch_lock_blocks_shutdown_for_entire_command(self):
        with tempfile.TemporaryDirectory(dir=os.environ['BABYCDF_BUILD_ROOT']) as directory:
            script='''. "$HELPER"
worker_lifetime_run sh -c '. "$HELPER"; worker_lifetime_acquire || exit $?; echo DESTROYED'
'''
            result=subprocess.run(['sh','-c',script],env=self.environment(directory),text=True,capture_output=True)
            self.assertEqual(2,result.returncode)
            self.assertNotIn('DESTROYED',result.stdout)
            self.assertFalse((Path(directory)/'worker-lifetime.lock').exists())
    def test_each_current_and_legacy_oneshot_refuses_before_stop_or_delete(self):
        start=SOURCE.index("    batch_running=''")
        end=SOURCE.index('\n    fi',SOURCE.index('if [ -n "$batch_running" ]',start))+len('\n    fi')
        guard=SOURCE[start:end]
        for role in ('intake-batch','cohort-capture','cohort-status','round-opener','vote-importer','historical-attestor'):
            with self.subTest(role=role):
                script='''set -eu
docker() {
  case "$*" in *"label=com.docker.compose.service=$ACTIVE "*) echo 'id active-worker';; esac
}
'''+guard+"\necho STOPPED_OR_DELETED\n"
                result=subprocess.run(['sh','-c',script],env=dict(os.environ,ACTIVE=role),text=True,capture_output=True)
                self.assertEqual(2,result.returncode,result.stdout+result.stderr)
                self.assertNotIn('STOPPED_OR_DELETED',result.stdout)
                self.assertIn('Nothing was stopped',result.stderr)
    def test_continuous_down_refusal_gives_explicit_stop_commands(self):
        start=SOURCE.index("    batch_running=''")
        end=SOURCE.index('\n    fi',SOURCE.index('if [ -n "$batch_running" ]',start))+len('\n    fi')
        guard=SOURCE[start:end]
        for role in ('vote-importer','historical-attestor'):
            with self.subTest(role=role):
                script='''set -eu
docker() {
  case "$*" in *"label=com.docker.compose.service=$ACTIVE "*) printf 'id babycdf-live-%s-continuous\\n' "$ACTIVE" ;; esac
}
'''+guard+'\necho STOPPED_OR_DELETED\n'
                result=subprocess.run(['sh','-c',script],env=dict(os.environ,ACTIVE=role),text=True,capture_output=True)
                self.assertEqual(2,result.returncode,result.stdout+result.stderr)
                self.assertNotIn('STOPPED_OR_DELETED',result.stdout)
                self.assertIn('babycdf-live-'+role+'-continuous',result.stderr)
                self.assertIn('./run-demo.sh worker '+role+' stop',result.stderr)
                self.assertIn('Nothing was stopped',result.stderr)
                self.assertNotIn('Wait for it to finish',result.stderr)
                self.assertIn('finite workers',result.stderr)

    def test_down_acquires_before_observation_and_batch_run_uses_same_lock(self):
        down=SOURCE.split('  down)\n',1)[1]
        self.assertLess(down.index('worker_lifetime_acquire'),down.index('batch_running='))
        start=SOURCE.index('batch_compose() {')
        function=SOURCE[start:SOURCE.index('\n}',start)+2]
        self.assertIn('run) worker_lifetime_run batch_compose_unlocked "$@"',function)
        self.assertIn("trap 'worker_lifetime_release' EXIT",down)
    def test_historical_narration_matches_enabled_authority_and_optional_filter(self):
        self.assertIn('Historical attestor enabled with provisioned authorization',SOURCE)
        self.assertNotIn('Replay remains separately configured and off',SOURCE)
        self.assertNotIn('Opening is additionally gated on an explicitly configured proposal',SOURCE)
        self.assertIn('explicit empty selects none',SOURCE)

    def test_stale_lock_is_retained_and_refused(self):
        with tempfile.TemporaryDirectory(dir=os.environ['BABYCDF_BUILD_ROOT']) as directory:
            lock=Path(directory)/'worker-lifetime.lock';lock.mkdir();(lock/'pid').write_text('999999999\n')
            result=subprocess.run(['sh','-c','. "$HELPER"; worker_lifetime_acquire'],env=self.environment(directory),text=True,capture_output=True)
            self.assertEqual(2,result.returncode)
            self.assertEqual('999999999\n',(lock/'pid').read_text())

    def test_lock_records_metadata_and_stale_lock_is_recoverable(self):
        with tempfile.TemporaryDirectory(dir=os.environ['BABYCDF_BUILD_ROOT']) as directory:
            lock=Path(directory)/'worker-lifetime.lock'
            script='''. "$HELPER"
WORKER_LIFETIME_OPERATION='worker resolver restart'
worker_lifetime_run sh -c 'cat "$STATE/worker-lifetime.lock/operation" "$STATE/worker-lifetime.lock/started"; . "$HELPER"; worker_lifetime_probe'
'''
            result=subprocess.run(['sh','-c',script],env=self.environment(directory),text=True,capture_output=True)
            self.assertEqual(0,result.returncode,result.stderr)
            lines=result.stdout.splitlines()
            self.assertEqual('worker resolver restart',lines[0])
            self.assertRegex(lines[1],r'^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$')
            self.assertEqual('held',lines[2])
            self.assertFalse(lock.exists())
            lock.mkdir();(lock/'pid').write_text('999999999\n');(lock/'operation').write_text('worker vote-importer restart\n')
            refused=subprocess.run(['sh','-c','. "$HELPER"; worker_lifetime_acquire'],env=self.environment(directory),text=True,capture_output=True)
            self.assertEqual(2,refused.returncode)
            self.assertIn('worker vote-importer restart',refused.stderr)
            self.assertIn('./run-demo.sh worker-lock recover',refused.stderr)
            probe=subprocess.run(['sh','-c','. "$HELPER"; worker_lifetime_probe'],env=self.environment(directory),text=True,capture_output=True)
            self.assertEqual('stale\n',probe.stdout)
            (lock/'pid').write_text(str(os.getpid())+'\n')
            live=subprocess.run(['sh','-c','. "$HELPER"; worker_lifetime_recover'],env=self.environment(directory),text=True,capture_output=True)
            self.assertEqual(2,live.returncode)
            self.assertTrue(lock.exists())
            (lock/'pid').write_text('999999999\n')
            recovered=subprocess.run(['sh','-c','. "$HELPER"; worker_lifetime_recover'],env=self.environment(directory),text=True,capture_output=True)
            self.assertEqual(0,recovered.returncode,recovered.stderr)
            self.assertFalse(lock.exists())
        self.assertIn('  worker-lock)\n',SOURCE)
        for pid in ('', 'not-a-pid'):
            with tempfile.TemporaryDirectory(dir=os.environ['BABYCDF_BUILD_ROOT']) as directory:
                lock=Path(directory)/'worker-lifetime.lock';lock.mkdir()
                if pid: (lock/'pid').write_text(pid+'\n')
                probe=subprocess.run(['sh','-c','. "$HELPER"; worker_lifetime_probe; worker_lifetime_recover'],env=self.environment(directory),text=True,capture_output=True)
                self.assertTrue(probe.stdout.startswith('held\n'),probe.stdout)
                self.assertEqual(2,probe.returncode)
                self.assertTrue(lock.exists())

if __name__=='__main__': unittest.main()
