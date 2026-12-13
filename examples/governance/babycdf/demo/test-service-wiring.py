#!/usr/bin/env python3
"""Offline production entrypoint and manual coexistence checks. No live Docker."""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest

HERE = Path(__file__).resolve().parent

class ServiceWiring(unittest.TestCase):
    def test_actual_entrypoints_and_health_never_select_other_role(self):
        for role in ('resolver', 'executor'):
            with self.subTest(role=role), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                (root/'journal').mkdir()
                (root/'readback').write_text('41000 opener '+'a'*64+' governor user-'+role+'\n')
                (root/'executable').write_text('b'*64+'\n')
                (root/'java').write_text('#!/bin/sh\nprintf "%s\\n" "$@"\n')
                (root/'java').chmod(0o755)
                env = dict(os.environ, PATH=str(root)+os.pathsep+os.environ['PATH'], READBACK_FILE=str(root/'readback'),
                           SERVICE_JOURNAL=str(root/'journal'), EXECUTABLE_PACKAGE_FILE=str(root/'executable'))
                for mode in (role, role+'-health'):
                    result = subprocess.run(['sh',str(HERE/'compose/agents/entrypoint.sh'),mode],env=env,text=True,capture_output=True)
                    self.assertEqual(0,result.returncode,result.stderr)
                    args = result.stdout.splitlines()
                    self.assertIn('org.concordia.babycdf.'+role.capitalize(),args)
                    self.assertIn('health' if mode.endswith('-health') else role,args)
                    self.assertIn('user-'+role,args)
                    self.assertNotIn('org.concordia.babycdf.Intake',args)
                (root/'readback').write_text('41000 opener '+'a'*64+' governor user-intake\n')
                refused = subprocess.run(['sh',str(HERE/'compose/agents/entrypoint.sh'),role],env=env,text=True,capture_output=True)
                self.assertEqual(2,refused.returncode)
                self.assertEqual('',refused.stdout)

    def test_manual_votes_leave_services_running_and_preserve_exit_status(self):
        source = (HERE/'run-demo.sh').read_text()
        start = source.index('run_manual_step() {')
        function = source[start:source.index('\n}',start)+2]
        for mode in ('success','failed-step','uncertain-stop','previously-stopped'):
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as directory:
                root=Path(directory)
                script='''set -eu
compose() {
  printf '%s\\n' "$*" >> "$LOG"
  case "$1" in
    ps) if [ "$STOPPED" = 1 ]; then
          if [ "$MODE" = uncertain-stop ]; then echo '[{"State":"running"}]'; else echo '[{"State":"exited"}]'; fi
        elif [ "$MODE" = previously-stopped ]; then echo '[{"State":"exited"}]'; else echo '[{"State":"running"}]'; fi ;;
    stop) STOPPED=1 ;;
    start) : ;;
    *) return 99 ;;
  esac
}
run_step() { echo SUBMIT >> "$LOG"; [ "$MODE" != failed-step ]; }
STOPPED=0
'''+function+'\nrun_manual_step 3\n'
                result=subprocess.run(['sh','-c',script],env=dict(os.environ,MODE=mode,LOG=str(root/'calls')),text=True,capture_output=True)
                calls=(root/'calls').read_text()
                self.assertEqual(result.returncode==0,mode!='failed-step',result.stderr)
                self.assertEqual(calls, 'SUBMIT\n')
                self.assertNotIn('stop resolver executor',calls)
                self.assertNotIn('start resolver',calls)
                self.assertNotIn('start executor',calls)

    def test_service_journals_refuse_unresolved_and_preserve_distinct_stems(self):
        for role in ('resolve', 'execute'):
            with self.subTest(role=role), tempfile.TemporaryDirectory() as directory:
                root=Path(directory)
                stem='babycdf-'+role+'-v1-'+'a'*64
                (root/(stem+'.intent')).write_text('persisted command')
                command=['sh',str(HERE/'compose/check-journal.sh'),str(root)]
                self.assertNotEqual(0,subprocess.run(command,capture_output=True).returncode)
                (root/(stem+'.receipt')).write_text('actual exercise proof')
                self.assertEqual(0,subprocess.run(command,capture_output=True).returncode)

    def test_concurrent_batches_never_share_a_journal_or_a_container_name(self):
        """Config-only: distinct chunks resolve to distinct journal volumes.

        SourceOpenerQueue takes an exclusive fail-fast lock on its journal root, so
        two openers sharing one journal directory means all but the first die at
        startup. Isolation therefore has to hold at the volume level, and no
        container_name may pin a single instance.
        """
        compose = HERE/'compose/compose.yaml'
        overlay = HERE/'compose/intake-batch.yaml'
        env = os.environ.copy()
        for key in ('INTAKE_BATCH_KIND','INTAKE_BATCH_INDEX','INTAKE_BATCH_SIZE','INTAKE_GITHUB_TOKEN_FILE','LLM_API_KEY_FILE','BABYCDF_LLM_ENABLED'):
            env.pop(key,None)
        import json
        def journal(kind,index):
            model=json.loads(subprocess.check_output(
                ['docker','compose','--profile','batch','-f',str(compose),'-f',str(overlay),
                 'config','--format','json'],text=True,
                env=dict(env,INTAKE_BATCH_KIND=kind,INTAKE_BATCH_INDEX=str(int(index)-1),
                         OPERATOR_BATCH_INDEX=index,COHORT_NAME=kind+'-'+index)))
            service=model['services']['round-opener']
            self.assertNotIn('container_name',service)
            mounts=[v for v in service['volumes'] if v['target']=='/journal']
            self.assertEqual(1,len(mounts))
            return model['volumes'][mounts[0]['source']]['name']
        chunks=[('proposals','1'),('proposals','2'),('milestones','1')]
        names={chunk:journal(*chunk) for chunk in chunks}
        self.assertEqual(len(chunks),len(set(names.values())),names)
        for name in names.values():
            self.assertNotEqual('babycdf-live_intake-journal',name)
        # Deterministic, so re-running the same chunk reuses its own journal.
        self.assertEqual(names[('proposals','2')],journal('proposals','2'))

    def test_every_batch_run_builds_the_batch_image_from_current_sources(self):
        """The batch image is its OWN image, so `up --build` does not refresh it.

        intake-batch extends intake, which shares the build DEFINITION but not the
        built image: Compose names the image after the service. A `run` with no
        build therefore reuses whatever code was current when that image was first
        built, and a batch silently reports an outcome for stale code. Asserted on
        the script text rather than by running Docker, like the manual-step check
        above.
        """
        source = (HERE/'run-demo.sh').read_text()
        start = source.index('run_batch() {')
        run_batch = source[start:source.index('\n}', start)+2]
        self.assertIn('batch_build_image', run_batch,
                      'run_batch must build the batch image before running it')
        build_at = run_batch.index('batch_build_image')
        run_at = run_batch.index('run_cohort_workers')
        self.assertLess(build_at, run_at,
                        'the build must happen BEFORE the batch run, not after it')
        start = source.index('batch_build_image() {')
        builder = source[start:source.index('\n}', start)+2]
        self.assertIn('build cohort-capture round-opener vote-importer historical-attestor', builder,
                      'batch_build_image must build every independently selected worker')
        # Both paths must share ONE chunk-environment helper: the overlay requires
        # those variables for `build` as much as for `run`, and a duplicated export
        # list already caused a refused batch once.
        self.assertIn('batch_in_chunk_environment', builder)
        self.assertIn('run_cohort_workers', run_batch)
        worker_start = source.index('run_cohort_workers() {')
        workers = source[worker_start:source.index('\n}', worker_start)+2]
        for role in ('cohort-capture','round-opener','vote-importer','historical-attestor'):
            self.assertIn('run --rm --no-deps -T '+role, workers)
        self.assertNotIn('export INTAKE_BATCH', builder)
        self.assertNotIn('export INTAKE_BATCH', run_batch)
        for forbidden in ('mkdir', 'rmdir', 'trap ', 'kill -0', 'pid-', 'batch-image-build.lock'):
            self.assertNotIn(forbidden, builder, 'the batch build must not acquire a shell lock')
        self.assertNotIn('batch-image-build.lock', source)

if __name__ == '__main__': unittest.main()
