#!/usr/bin/env python3
"""Offline startup sequencing: mock Compose, never start containers."""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest

HERE = Path(__file__).resolve().parent
tempfile.tempdir = os.environ.get('BABYCDF_BUILD_ROOT', tempfile.gettempdir())

class StartupSequencing(unittest.TestCase):
    def run_startup(self, failure='', full=False, historical=False):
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
    agents:up*reviewer*) return 19 ;;
  esac
}
start_up_consumer() { printf 'consumer %s\\n' "$*" >> "$LOG"; [ "$FAIL" != "$1" ] || return 20; }
up_stage() { shift 2; "$@"; }
capture_initial_proposal_cohort_under_lifetime_lock() { compose run --rm --no-deps -T cohort-capture; }
'''+function+'\nstart_agents\n'
            result = subprocess.run(['sh', '-c', script], text=True, capture_output=True,
                                    env=dict(os.environ, LOG=str(log), FAIL=failure,
                                             UP_INTAKE_FULL='1' if full else '0',
                                             UP_HISTORICAL_DECIDER='1' if historical else '0',
                                             BABYCDF_STARTUP_TIMEOUT='180'))
            return result, log.read_text().splitlines()

    def test_default_bring_up_skips_full_and_starts_services_then_reviewer(self):
        """Intake FULL is OPT-IN: the default bring-up must not run it."""
        result, calls = self.run_startup()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(3, len(calls))
        self.assertNotIn('intake-full', '\n'.join(calls))
        self.assertIn('--wait', calls[0])
        self.assertTrue(calls[0].endswith('resolver executor'))
        self.assertTrue(calls[1].endswith('reviewer intake'))

    def test_full_opt_in_runs_full_first_then_services_then_reviewer(self):
        result, calls = self.run_startup(full=True)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(4, len(calls))
        self.assertIn('--abort-on-container-exit --exit-code-from intake-full intake-full', calls[0])
        self.assertIn('--wait', calls[1])
        self.assertTrue(calls[1].endswith('resolver executor'))
        self.assertTrue(calls[2].endswith('reviewer intake'))
        self.assertNotIn('cohort-capture', '\n'.join(calls))

    def test_startup_never_captures_or_opens_rounds(self):
        source = (HERE / 'run-demo.sh').read_text()
        self.assertNotIn('capture_initial_proposal_cohort_under_lifetime_lock() {', source)
        for full in (False, True):
            result, calls = self.run_startup(full=full)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual('consumer vote-importer', calls[-1])
            for role in ('cohort-capture','round-opener','historical-attestor'):
                self.assertNotIn(role, '\n'.join(calls))

    def test_all_startup_modes_order_consumers_after_core(self):
        for full in (False, True):
            for historical in (False, True):
                with self.subTest(full=full, historical=historical):
                    result, calls = self.run_startup(full=full, historical=historical)
                    self.assertEqual(0, result.returncode, result.stderr)
                    expected = ['consumer vote-importer']
                    if historical:
                        expected.append('consumer historical-attestor')
                    self.assertEqual(expected, calls[3 if full else 2:])
                    self.assertTrue(calls[2 if full else 1].endswith('reviewer intake'))
                    self.assertNotIn('round-opener', '\n'.join(calls))
                    self.assertNotIn('cohort-capture', '\n'.join(calls))

    def test_core_and_consumer_failures_prevent_later_starts(self):
        for failure, code, last in [('agents', 19, 'reviewer intake'),
                                    ('vote-importer', 20, 'consumer vote-importer'),
                                    ('historical-attestor', 20, 'consumer historical-attestor')]:
            with self.subTest(failure=failure):
                result, calls = self.run_startup(failure, historical=True)
                self.assertEqual(code, result.returncode, result.stderr)
                self.assertTrue(calls[-1].endswith(last))
                self.assertFalse(any('stop' in call or 'down' in call for call in calls))

    def test_real_consumer_helper_build_run_environment_and_lock(self):
        import json
        source = (HERE / 'run-demo.sh').read_text()
        begin = source.index('start_up_consumer() (')
        helper = source[begin:source.index('\n)', begin) + 2]
        functions = self.extract(source, 'worker_build_and_run_unlocked() {')
        functions += self.extract(source, 'consumer_authority_scope() {')
        functions += '\n' + self.extract(source, 'start_agents() {') + '\n' + helper
        for full in (False, True):
            for historical in (False, True):
                for failure in ('', 'readiness', 'agents', 'build:vote-importer',
                                'run:vote-importer', 'build:historical-attestor',
                                'run:historical-attestor'):
                    if not historical and 'historical-attestor' in failure:
                        continue
                    with self.subTest(full=full, historical=historical, failure=failure), tempfile.TemporaryDirectory() as directory:
                        state = Path(directory)
                        log = state / 'calls'
                        child = state / 'child.py'
                        child.write_text('import json,os,sys\n'
                            'keys=["INTAKE_BATCH_KIND","INTAKE_BATCH_INDEX","INTAKE_BATCH_SIZE","OPERATOR_BATCH_INDEX","COHORT_NAME","WORKER_MODE"]\n'
                            'env={k:v for k,v in os.environ.items() if k in keys or k.startswith("BABYCDF_HISTORICAL_")}\n'
                            'with open(os.environ["LOG"],"a") as f: f.write(json.dumps({"args":sys.argv[1:],"env":env})+"\\n")\n')
                        script = '''set -eu
. "$HERE/worker-lifetime.sh"
up_stage() { shift 2; "$@"; }
compose() {
  case "$FAIL:$*" in readiness:*resolver*) return 18 ;; agents:*reviewer*) return 19 ;; esac
}
batch_compose_unlocked() {
  [ -d "$STATE/worker-lifetime.lock" ] || return 22
  if worker_lifetime_run true 2>/dev/null; then return 23; fi
  python3 "$CHILD" "$@"
  case "$FAIL:$*" in
    build:vote-importer:build\\ vote-importer|run:vote-importer:run*vote-importer|build:historical-attestor:build\\ historical-attestor|run:historical-attestor:run*historical-attestor) return 24 ;;
  esac
}
''' + functions + '\nworker_lifetime_run start_agents\n'
                        env = dict(os.environ, HERE=str(HERE), STATE=str(state), LOG=str(log),
                                   CHILD=str(child), FAIL=failure, UP_INTAKE_FULL=str(int(full)),
                                   UP_HISTORICAL_DECIDER=str(int(historical)))
                        authority = {'BABYCDF_HISTORICAL_OPENING_ENABLED': 'true',
                                     'BABYCDF_HISTORICAL_REPLAY_ENABLED': 'true',
                                     'BABYCDF_HISTORICAL_DECIDER_PARTY': 'decider',
                                     'BABYCDF_HISTORICAL_DECIDER_CREDENTIAL_CID': 'credential',
                                     'BABYCDF_HISTORICAL_AUTHORIZATION_CID': 'authorization',
                                     'BABYCDF_HISTORICAL_AUTHORIZED_DELEGATE': 'opener'}
                        env.update(authority)
                        env['BABYCDF_HISTORICAL_PROPOSALS'] = '184'
                        result = subprocess.run(['sh', '-c', script], env=env, text=True, capture_output=True)
                        self.assertEqual(0 if not failure else 18 if failure == 'readiness' else 19 if failure == 'agents' else 24,
                                         result.returncode, result.stderr)
                        self.assertFalse((state / 'worker-lifetime.lock').exists())
                        records = [json.loads(line) for line in log.read_text().splitlines()] if log.exists() else []
                        if failure in ('readiness', 'agents'):
                            self.assertEqual([], records)
                            continue
                        expected_roles = ['vote-importer'] + (['historical-attestor'] if historical else [])
                        expected = []
                        for role in expected_roles:
                            expected.append(['build', role])
                            if failure == 'build:' + role:
                                break
                            expected.append(['run', '-d', '--rm', '--no-deps', '--name', 'babycdf-live-' + role + '-continuous', role])
                            if failure == 'run:' + role:
                                break
                        self.assertEqual(expected, [record['args'] for record in records])
                        for record in records:
                            values = record['env']
                            self.assertEqual(['proposals', '0', '1', 'independent', 'independent', 'watch'],
                                [values[key] for key in ('INTAKE_BATCH_KIND', 'INTAKE_BATCH_INDEX', 'INTAKE_BATCH_SIZE', 'OPERATOR_BATCH_INDEX', 'COHORT_NAME', 'WORKER_MODE')])
                            historical_values = {k:v for k,v in values.items() if k.startswith('BABYCDF_HISTORICAL_')}
                            if record['args'][-1] == 'vote-importer':
                                self.assertEqual({}, historical_values)
                            else:
                                for key, value in authority.items():
                                    self.assertEqual(value, historical_values[key])
                                self.assertEqual('184', historical_values['BABYCDF_HISTORICAL_PROPOSALS'])
                                self.assertNotIn('BABYCDF_HISTORICAL_CUTOFF', historical_values)

    def test_up_accepts_only_the_allowlisted_options(self):
        """`--full` and `--historical-decider` are the only accepted options."""
        up = (HERE / 'run-demo.sh').read_text().split('  up)', 1)[1].split('  batch)', 1)[0]
        self.assertIn('only --full and --historical-attestor (--historical-decider alias) are accepted', up)
        self.assertIn('UP_INTAKE_FULL=1', up)
        self.assertIn('UP_INTAKE_FULL=0', up)
        self.assertIn('export UP_INTAKE_FULL', up)
        # Historical provisioning is opt-in on the same footing as FULL.
        self.assertIn('UP_HISTORICAL_DECIDER=0', up)
        self.assertIn('UP_HISTORICAL_DECIDER=1', up)
        self.assertIn('export UP_INTAKE_FULL UP_HISTORICAL_DECIDER', up)
        self.assertIn('if [ "${UP_HISTORICAL_DECIDER:-0}" = 1 ]; then', up)
        # Each option may appear at most once, so a duplicate is refused.
        self.assertIn('up: --full given twice.', up)
        self.assertIn('up: --historical-attestor given twice (--historical-decider is the same option).', up)
        # The FULL stage must be reached only through the opt-in flag.
        agents = self.function('start_agents')
        self.assertIn('if [ "${UP_INTAKE_FULL:-0}" = 1 ]; then', agents)
        self.assertLess(agents.index('UP_INTAKE_FULL'), agents.index('intake-full'))

    def run_up_options(self, *arguments):
        """The REAL `up` option check, run with docker and compose stubbed.

        The check is the first thing in the `up)` branch, so slicing up to
        `export UP_INTAKE_FULL` and stubbing both container commands proves a
        refusal happens before any side effect: a stub call would be logged.
        """
        source = (HERE / 'run-demo.sh').read_text()
        branch = source.split('  up)', 1)[1]
        block = branch[:branch.index('    export UP_INTAKE_FULL')
                       + len('    export UP_INTAKE_FULL')]
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / 'calls'
            log.touch()
            script = '''set -eu
compose() { printf 'COMPOSE %s\\n' "$*" >> "$LOG"; }
docker() { printf 'DOCKER %s\\n' "$*" >> "$LOG"; }
''' + block + '''
printf 'ACCEPTED full=%s historical=%s\\n' "$UP_INTAKE_FULL" "$UP_HISTORICAL_DECIDER"
'''
            # `sh -c script name args...` sets $0=name, so the subcommand itself
            # must be passed as the first ARGUMENT to reproduce the dispatch's
            # $1=up, $2=option and $# exactly.
            result = subprocess.run(['sh', '-c', script, 'harness', 'up', *arguments],
                                    text=True, capture_output=True,
                                    env=dict(os.environ, LOG=str(log)))
            return result, log.read_text()

    def test_up_accepts_both_options_in_either_order_preserving_both(self):
        """`--full` and `--historical-decider` compose, in both permutations."""
        for arguments in (('--full', '--historical-decider'),
                          ('--historical-decider', '--full')):
            result, calls = self.run_up_options(*arguments)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn('ACCEPTED full=1 historical=1', result.stdout,
                          'both flags must survive, in order ' + str(arguments))
            # Parsing alone must still touch no container.
            self.assertEqual('', calls, calls)

    def test_up_each_option_alone_sets_only_its_own_flag(self):
        """One flag must never imply the other."""
        result, _ = self.run_up_options('--full')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('ACCEPTED full=1 historical=0', result.stdout,
                      '--full must not enable historical provisioning')
        result, _ = self.run_up_options('--historical-decider')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('ACCEPTED full=0 historical=1', result.stdout,
                      '--historical-decider must not enable Intake FULL')
        result, _ = self.run_up_options()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('ACCEPTED full=0 historical=0', result.stdout,
                      'a bare up must enable neither')

    def test_up_refuses_a_duplicate_option_even_beside_the_other_one(self):
        """A repeat is refused by name, and a valid second flag does not excuse it."""
        for arguments, message in (
                (('--full', '--full'), 'up: --full given twice.'),
                (('--historical-decider', '--historical-decider'),
                 'up: --historical-attestor given twice (--historical-decider is the same option).'),
                (('--full', '--historical-decider', '--full'), 'up: --full given twice.'),
                (('--historical-decider', '--full', '--historical-decider'),
                 'up: --historical-attestor given twice (--historical-decider is the same option).')):
            result, calls = self.run_up_options(*arguments)
            self.assertEqual(2, result.returncode, result.stdout)
            self.assertIn(message, result.stderr)
            self.assertNotIn('ACCEPTED', result.stdout)
            self.assertEqual('', calls, calls)

    def test_up_refuses_a_trailing_argument_after_either_option(self):
        """The count refusal names the last accepted option, whichever it was."""
        result, _ = self.run_up_options('--historical-decider', 'extra')
        self.assertEqual(2, result.returncode, result.stdout)
        self.assertIn('up takes no further arguments; got 1 after --historical-decider.',
                      result.stderr)
        result, _ = self.run_up_options('--full', '--historical-decider', 'extra')
        self.assertEqual(2, result.returncode, result.stdout)
        self.assertIn('up takes no further arguments; got 1 after --historical-decider.',
                      result.stderr)
        # An unknown option is still named as such, never as a count problem.
        result, _ = self.run_up_options('--historical-decider', '--bogus')
        self.assertEqual(2, result.returncode, result.stdout)
        self.assertIn('Unknown up option --bogus', result.stderr)
        self.assertNotIn('no further arguments', result.stderr)

    def test_up_refuses_an_unknown_option_with_exit_2_and_no_side_effect(self):
        result, calls = self.run_up_options('--bogus')
        self.assertEqual(2, result.returncode, result.stdout)
        self.assertIn('Unknown up option --bogus; only --full and --historical-attestor (--historical-decider alias) are accepted.',
                      result.stderr)
        self.assertIn('up [--full] [--historical-attestor] (--historical-decider is a compatibility alias)', result.stderr)
        self.assertNotIn('ACCEPTED', result.stdout)
        # No container command may run before the refusal.
        self.assertEqual('', calls, calls)

    def test_up_refuses_an_extra_argument_rather_than_ignoring_it(self):
        """`up --full extra` must not silently drop `extra`."""
        result, calls = self.run_up_options('--full', 'extra')
        self.assertEqual(2, result.returncode, result.stdout)
        self.assertIn('up takes no further arguments; got 1 after --full.', result.stderr)
        self.assertIn('up [--full] [--historical-attestor] (--historical-decider is a compatibility alias)', result.stderr)
        self.assertNotIn('ACCEPTED', result.stdout)
        self.assertEqual('', calls, calls)
        # Two trailing arguments are counted, not just the first.
        more, more_calls = self.run_up_options('--full', 'extra', 'another')
        self.assertEqual(2, more.returncode, more.stdout)
        self.assertIn('got 2 after --full', more.stderr)
        self.assertEqual('', more_calls, more_calls)
        # An unknown option is still named as such, never as a count problem.
        unknown, _ = self.run_up_options('extra', 'another')
        self.assertEqual(2, unknown.returncode, unknown.stdout)
        self.assertIn('Unknown up option extra', unknown.stderr)
        self.assertNotIn('no further arguments', unknown.stderr)

    def test_up_accepts_nothing_and_bare_full(self):
        """The two legitimate forms still pass the check, with the right flag."""
        default, calls = self.run_up_options()
        self.assertEqual(0, default.returncode, default.stderr)
        self.assertIn('ACCEPTED full=0', default.stdout)
        self.assertEqual('', calls, calls)
        full, full_calls = self.run_up_options('--full')
        self.assertEqual(0, full.returncode, full.stderr)
        self.assertIn('ACCEPTED full=1', full.stdout)
        self.assertEqual('', full_calls, full_calls)

    def test_shutdown_covers_both_intake_lifecycles_before_journal_reads(self):
        source = '\n. "$HERE/worker-lifetime.sh"\n' + (HERE / 'run-demo.sh').read_text().split('  down)', 1)[1]
        stop = source.index('compose stop intake-full intake resolver executor')
        confirm = source.index('for writer in intake-full intake resolver executor')
        check = source.index('journal-reader.yaml')
        self.assertLess(stop, confirm)
        self.assertLess(confirm, check)

    def run_down(self, state='', volumes='', inspect_failure=False):
        source = '\n. "$HERE/worker-lifetime.sh"\n' + (HERE / 'run-demo.sh').read_text().split('  down)', 1)[1].split('    compose down --volumes', 1)[0]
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
                env=dict(os.environ, LOG=str(log), HERE=str(HERE), STATE=directory, WRITER_STATE=state,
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
        """When FULL is opted into, its failure still fails startup closed."""
        result, calls = self.run_startup('full', full=True)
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
        self.assertEqual(1, len(calls))
        self.assertIn('first-cycle', result.stderr)
        self.assertNotIn('reviewer intake', '\n'.join(calls))

    def function(self, name):
        """One shell function, newline-terminated so several can be concatenated."""
        source = (HERE / 'run-demo.sh').read_text()
        start = source.index(name + '() {')
        return source[start:source.index('\n}', start) + 2] + '\n'

    def run_retired_batch(self, *arguments):
        return subprocess.run(['sh',str(HERE/'run-demo.sh'),'batch',*arguments],text=True,capture_output=True)

    def test_batch_is_retired_for_both_source_kinds(self):
        for kind in ('proposals','milestones'):
            result=self.run_retired_batch(kind,'1')
            self.assertEqual(2,result.returncode)
            self.assertIn('batch is retired',result.stderr)

    def test_default_up_never_runs_any_source_chunk(self):
        source = (HERE / 'run-demo.sh').read_text()
        for retired in ('start_batches() {', 'start_first_batch() {', 'run_batch() {'):
            self.assertNotIn(retired, source)
        for full in (False, True):
            result, calls = self.run_startup(full=full)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertFalse(any('batch' in call or 'cohort' in call for call in calls))

    def test_no_approval_wait_is_needed_to_start_services(self):
        result, calls = self.run_startup()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue(calls[0].endswith('resolver executor'))
        self.assertNotIn('wait_for_approved_parent', self.function('start_agents'))

    def test_retired_batch_returns_failure_instead_of_silent_success(self):
        result=self.run_retired_batch('proposals','1')
        self.assertEqual(2,result.returncode)
        self.assertIn('worker round-opener',result.stderr)

    def test_consumers_but_not_opening_are_part_of_bring_up(self):
        source = (HERE / 'run-demo.sh').read_text()
        up = source.split('  up)', 1)[1].split('  cataloguer)', 1)[0]
        self.assertIn('worker_lifetime_run start_agents', up)
        self.assertNotIn('start_batches', up)
        agents = self.function('start_agents')
        for role in ('round-opener','cohort-capture'):
            self.assertNotIn(role, agents)
        self.assertIn('start_up_consumer vote-importer', agents)
        self.assertIn('start_up_consumer historical-attestor', agents)

    def assert_no_automatic_approval_wait(self):
        self.assertNotIn('wait_for_approved_parent() {', (HERE/'run-demo.sh').read_text())
        result, calls = self.run_startup()
        self.assertEqual(0,result.returncode,result.stderr)
        self.assertEqual(3,len(calls))

    def test_startup_has_no_automatic_approval_wait(self):
        self.assert_no_automatic_approval_wait()

    def test_startup_does_not_claim_source_outcomes(self):
        result, calls = self.run_startup()
        self.assertEqual(0,result.returncode,result.stderr)
        for outcome in ('ApprovedGrantProposal','Milestone batches','RAN proposals'):
            self.assertNotIn(outcome,result.stdout+result.stderr+'\n'.join(calls))

    def test_retired_batch_does_not_report_completion_or_empty_selection(self):
        result=self.run_retired_batch('milestones','1')
        self.assertEqual(2,result.returncode)
        self.assertNotIn('complete',result.stdout)
        self.assertNotIn('No milestones batches to run',result.stdout)

    def run_batch_auth(self, token=None):
        """T7: auth-overlay gating, absent and present."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            cips = root / 'compose/.cips/8e36c20e5106014efb8348f749d9535afbc48921/cn-credentials-standard/demo'
            cips.mkdir(parents=True)
            (cips / 'compose.yaml').write_text('{}\n')
            script = '''set -eu
HERE=''' + str(root) + '''
COMPOSE=''' + str(root) + '''/compose/compose.yaml
BATCH_OVERLAY=''' + str(root) + '''/compose/intake-batch.yaml
BATCH_AUTH_OVERLAY=''' + str(root) + '''/compose/intake-batch-auth.yaml
docker() { printf '%s\\n' "$*"; }
''' + self.function('batch_compose_unlocked') + self.function('batch_compose') + '\nbatch_compose config\n'
            env = dict(os.environ)
            env.pop('INTAKE_GITHUB_TOKEN_FILE', None)
            if token is not None:
                env['INTAKE_GITHUB_TOKEN_FILE'] = token
            return subprocess.run(['sh', '-c', script], text=True, capture_output=True, env=env)

    def test_batch_auth_overlay_absent_and_present(self):
        absent = self.run_batch_auth()
        self.assertEqual(0, absent.returncode, absent.stderr)
        self.assertIn('--profile batch', absent.stdout)
        self.assertIn('intake-batch.yaml', absent.stdout)
        self.assertNotIn('intake-batch-auth.yaml', absent.stdout)
        present = self.run_batch_auth('/absolute/token')
        self.assertEqual(0, present.returncode, present.stderr)
        self.assertIn('intake-batch-auth.yaml', present.stdout)
        # The overlay that DEFINES the service must precede the auth overlay.
        self.assertLess(present.stdout.index('intake-batch.yaml'),
                        present.stdout.index('intake-batch-auth.yaml'))
        # A relative credential path is refused rather than passed to compose.
        relative = self.run_batch_auth('relative/token')
        self.assertNotEqual(0, relative.returncode)
        self.assertIn('absolute host path', relative.stderr)

    def worker_child_environment(self, source, role='vote-importer', mode='run-once', *options):
        worker = source.split('  worker)',1)[1].split('  cohort)',1)[0].rsplit(';;',1)[0]
        script = '''set -eu
. "$CONTROL"
worker_lifetime_run() { "$@"; }
batch_compose_unlocked() {
  sh -c 'printf "%s|%s|%s|%s\\n" "$1" "${INTAKE_BATCH_KIND-unset}" "${INTAKE_BATCH_INDEX-unset}" "${INTAKE_BATCH_SIZE-unset}"' child "$1"
}
case "$1" in worker)
''' + worker + '\n;; esac\n'
        script = self.function('worker_build_and_run') + self.function('worker_build_and_run_unlocked') + script
        environment = dict(os.environ,STATE='/nonexistent-worker-test-state',BABYCDF_OPENER_SELECTION_ID='export-test',CONTROL=str(HERE/'worker-control.sh'))
        for name in ('INTAKE_BATCH_KIND','INTAKE_BATCH_INDEX','INTAKE_BATCH_SIZE'):
            environment.pop(name,None)
        return subprocess.run(['sh','-c',script,'harness','worker',role,mode,*options],env=environment,text=True,capture_output=True)

    def test_worker_variables_are_exported_before_build_and_run(self):
        source=(HERE/'run-demo.sh').read_text()
        for mode in ('run-once',):
            result=self.worker_child_environment(source,mode=mode)
            self.assertEqual(0,result.returncode,result.stderr)
            self.assertEqual(['build|proposals|0|1','run|proposals|0|1'],result.stdout.splitlines())
        result=self.worker_child_environment(source,'round-opener','proposals','--batch','2','--size','50')
        self.assertEqual(0,result.returncode,result.stderr)
        self.assertEqual(['build|proposals|0|1','run|proposals|0|1'],[row for row in result.stdout.splitlines() if row.startswith(('build|','run|'))])

    def test_missing_index_or_size_export_is_detected_by_external_child(self):
        source=(HERE/'run-demo.sh').read_text()
        original='export INTAKE_BATCH_KIND=proposals INTAKE_BATCH_INDEX=0 INTAKE_BATCH_SIZE=1'
        self.assertIn(original,source)
        for name in ('INTAKE_BATCH_INDEX','INTAKE_BATCH_SIZE'):
            replacement=original.replace(' '+name+'='+('0' if name.endswith('INDEX') else '1'),'')
            replacement+='\n    '+name+'='+('0' if name.endswith('INDEX') else '1')
            result=self.worker_child_environment(source.replace(original,replacement))
            self.assertEqual(0,result.returncode,result.stderr)
            self.assertNotEqual(['build|proposals|0|1','run|proposals|0|1'],result.stdout.splitlines())
            self.assertTrue(all('unset' in row for row in result.stdout.splitlines()))

    def run_batch_argument(self, *arguments):
        return subprocess.run(['sh',str(HERE/'run-demo.sh'),'batch',*arguments],text=True,capture_output=True)

    def test_retired_batch_refuses_old_index_arguments(self):
        for index in ('01', '007', '0', 'abc', '', '-1', '1.0'):
            with self.subTest(index=index):
                result = self.run_batch_argument('proposals', index)
                self.assertEqual(2, result.returncode, (index, result.stdout))
                self.assertNotIn('STARTED A CONTAINER', result.stdout)
        self.assertIn('batch is retired',self.run_batch_argument('proposals','01').stderr)

    def test_retired_batch_refuses_old_kind_and_size_arguments(self):
        for kind in ('proposal', 'milestone', 'bogus', ''):
            with self.subTest(kind=kind):
                result = self.run_batch_argument(kind, '1')
                self.assertEqual(2, result.returncode)
                self.assertNotIn('STARTED A CONTAINER', result.stdout)
        for size in ('0', '1001', 'x', ''):
            with self.subTest(size=size):
                result = self.run_batch_argument('proposals', '1', '--size', size)
                self.assertEqual(2, result.returncode)
                self.assertNotIn('STARTED A CONTAINER', result.stdout)
        self.assertEqual(2, self.run_batch_argument('proposals', '1', '--bogus', '5').returncode)

    def test_retired_batch_refuses_before_reporting_any_launch(self):
        result = self.run_batch_argument('proposals', '1')
        self.assertEqual(2, result.returncode)
        self.assertNotIn('STARTED A CONTAINER', result.stdout)
        self.assertIn('batch is retired', result.stderr)

    def run_worker_exit(self, code):
        script = 'set -eu\n' + self.function('worker_build_and_run_unlocked') + '''
batch_compose_unlocked() { case "$1" in build) return 0 ;; run) return "$RC" ;; esac; }
rc=0
worker_build_and_run_unlocked vote-importer --rm --no-deps -T || rc=$?
printf 'RETURNED=%s\\n' "$rc"
'''
        return subprocess.run(['sh','-c',script],text=True,capture_output=True,env=dict(os.environ,RC=str(code)))

    def test_worker_returns_the_container_exit_code_unchanged(self):
        for code in (0, 2, 3, 4, 5):
            with self.subTest(code=code):
                result = self.run_worker_exit(code)
                self.assertIn('RETURNED=%d' % code, result.stdout)
                self.assertEqual(0, result.returncode, result.stderr)

    def test_worker_preserves_generic_failure_status(self):
        result = self.run_worker_exit(1)
        self.assertIn('RETURNED=1', result.stdout)
        self.assertEqual(0, result.returncode, result.stderr)

    def run_down_tail(self, volumes, leftovers='', running='', gate=0):
        """The real down tail: running-batch refusal, exited cleanup, gate, removal.

        `gate` is the exit status the journal-reader stub returns for a BATCH
        journal, so an unresolved intent in a batch journal can be simulated
        without a container.
        """
        source = (HERE / 'run-demo.sh').read_text()
        # Anchored at the leftover cleanup, which is where the tail now begins: the running-batch
        # refusal moved ahead of the writer stop, so it is no longer part of the tail and is
        # covered by run_down_from_start instead.
        marker = '    # Exited leftovers from an interrupted'
        tail = marker + source.split(marker, 1)[1]
        tail = tail.split('    rm -f -- "$HERE/compose/state/readback"', 1)[0]
        script = '''set -eu
HERE=''' + str(HERE) + '''
journal_volumes=$(printf '%s\\n' "$VOLS")
compose() {
  printf 'COMPOSE %s\\n' "$*" >> "$ACT"
  case "$1" in images) printf 'abc123\\n' ;; esac
}
docker() {
  case "$1 $2" in
    "ps -a") printf '%s\\n' "$LEFTOVERS"; printf 'PS_ALL %s\\n' "$*" >> "$ACT" ;;
    "ps --filter") printf '%s\\n' "$RUNNING"; printf 'PS_RUNNING %s\\n' "$*" >> "$ACT" ;;
    "volume ls") printf '%s\\n' "$VOLS" ;;
    "volume rm") printf 'VOLUME_RM %s\\n' "$3" >> "$ACT" ;;
    "volume inspect") printf 'VOLUME_INSPECT %s\\n' "$3" >> "$ACT" ;;
    "rm "*|"rm") printf 'CONTAINER_RM %s\\n' "$2" >> "$ACT" ;;
    "compose -p")
      printf 'GATE %s\\n' "$BABYCDF_JOURNAL_VOLUME" >> "$ACT"
      case "$BABYCDF_JOURNAL_VOLUME" in
        *intake-batch*) return "$GATE" ;;
      esac
      return 0 ;;
  esac
  return 0
}
''' + tail
        with tempfile.TemporaryDirectory() as directory:
            act = Path(directory) / 'acts'
            act.touch()
            result = subprocess.run(['sh', '-c', script], text=True, capture_output=True,
                                    env=dict(os.environ, STATE=directory, ACT=str(act), VOLS='\n'.join(volumes),
                                             LEFTOVERS=leftovers, RUNNING=running,
                                             GATE=str(gate), BABYCDF_JOURNAL_VOLUME=''))
            return result, act.read_text()

    ALL_VOLUMES = ('babycdf-live_intake-journal', 'babycdf-live_resolver-journal',
                   'babycdf-live_executor-journal',
                   'babycdf-live_intake-batch-proposals-1-journal',
                   'babycdf-live_intake-batch-proposals-37-journal',
                   'babycdf-live_intake-batch-milestones-1-journal',
                   'other-project_intake-batch-proposals-1-journal')
    BATCH_VOLUMES = {'babycdf-live_intake-batch-proposals-1-journal',
                     'babycdf-live_intake-batch-proposals-37-journal',
                     'babycdf-live_intake-batch-milestones-1-journal'}

    def removed_volumes(self, acts):
        return {line.split(' ', 1)[1] for line in acts.splitlines()
                if line.startswith('VOLUME_RM ')}

    def test_down_removes_batch_journals_only_after_the_gate_passes(self):
        """R1: a batch journal is cleared with the other writer journals."""
        result, acts = self.run_down_tail(self.ALL_VOLUMES, gate=0)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(self.BATCH_VOLUMES, self.removed_volumes(acts))
        # Every removed batch journal was gated FIRST.
        gated = {line.split(' ', 1)[1] for line in acts.splitlines()
                 if line.startswith('GATE ')}
        self.assertTrue(self.BATCH_VOLUMES.issubset(gated), gated)
        for volume in self.BATCH_VOLUMES:
            self.assertLess(acts.index('GATE ' + volume), acts.index('VOLUME_RM ' + volume))
        # And the gate ran before the project teardown.
        self.assertLess(acts.index('GATE babycdf-live_intake-batch'),
                        acts.index('COMPOSE down --volumes'))

    def test_unresolved_intent_in_a_batch_journal_blocks_down(self):
        """R1: the same fail-closed gate the writer journals get."""
        result, acts = self.run_down_tail(self.ALL_VOLUMES, gate=2)
        self.assertNotEqual(0, result.returncode)
        self.assertIn('unresolved or unreadable batch journal', result.stderr)
        self.assertIn('all volumes retained', result.stderr)
        # Nothing removed and the project never torn down.
        self.assertEqual(set(), self.removed_volumes(acts))
        self.assertNotIn('COMPOSE down --volumes', acts)

    def test_down_removal_scope_stays_exactly_the_batch_journals(self):
        """R1: never another project's volume, never a writer journal."""
        removed = self.removed_volumes(self.run_down_tail(self.ALL_VOLUMES, gate=0)[1])
        for preserved in ('babycdf-live_intake-journal', 'babycdf-live_resolver-journal',
                          'babycdf-live_executor-journal',
                          'other-project_intake-batch-proposals-1-journal'):
            self.assertNotIn(preserved, removed)

    def test_down_tolerates_no_batch_journals(self):
        result, acts = self.run_down_tail(self.ALL_VOLUMES[:3])
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(set(), self.removed_volumes(acts))
        self.assertNotIn('GATE babycdf-live_intake-batch', acts)
        self.assertIn('No batch journal volumes to remove', result.stdout)

    def test_down_refuses_while_a_batch_container_is_running(self):
        """C2: live work is never killed, and it is named.

        Driven from the start of `down`, because the refusal now runs before the writer stop.
        """
        result, acts = self.run_down_from_start(
            running='abc123 babycdf-live-intake-batch-run-1', volumes=self.ALL_VOLUMES)
        self.assertNotEqual(0, result.returncode)
        self.assertIn('still running', result.stderr)
        self.assertIn('babycdf-live-intake-batch-run-1', result.stderr)
        self.assertNotIn('CONTAINER_RM', acts)
        self.assertEqual(set(), self.removed_volumes(acts))
        self.assertNotIn('COMPOSE down --volumes', acts)

    def run_down_from_start(self, running='', volumes=()):
        """The real down body from its FIRST statement, so ordering is actually exercised.

        run_down_tail starts at the running-batch marker and therefore cannot see whether the
        writer stop happens before or after the refusal. This runs the whole down body with
        `compose` and `docker` stubbed, which is the only way to prove nothing was stopped.
        """
        source = (HERE / 'run-demo.sh').read_text()
        body = source.split('  down)', 1)[1].split('    rm -f -- "$HERE/compose/state/readback"', 1)[0]
        script = '''set -eu
HERE=''' + str(HERE) + '''
compose() {
  printf 'COMPOSE %s\\n' "$*" >> "$ACT"
  case "$1" in
    ps) printf '[{"State":"exited"}]\\n' ;;
    images) printf 'abc123\\n' ;;
  esac
}
docker() {
  case "$1 $2" in
    "ps -a") printf '%s\\n' "$LEFTOVERS"; printf 'PS_ALL %s\\n' "$*" >> "$ACT" ;;
    "ps --filter") printf '%s\\n' "$RUNNING"; printf 'PS_RUNNING %s\\n' "$*" >> "$ACT" ;;
    "volume ls") printf '%s\\n' "$VOLS" ;;
    "volume rm") printf 'VOLUME_RM %s\\n' "$3" >> "$ACT" ;;
    "volume inspect") printf 'VOLUME_INSPECT %s\\n' "$3" >> "$ACT" ;;
    "rm "*|"rm") printf 'CONTAINER_RM %s\\n' "$2" >> "$ACT" ;;
    "compose -p") printf 'GATE %s\\n' "${BABYCDF_JOURNAL_VOLUME:-}" >> "$ACT" ;;
  esac
  return 0
}
set -- ''' + '\n. "$HERE/worker-lifetime.sh"\n' + body
        with tempfile.TemporaryDirectory() as directory:
            act = Path(directory) / 'acts'
            act.touch()
            result = subprocess.run(['sh', '-c', script], text=True, capture_output=True,
                                    env=dict(os.environ, STATE=directory, ACT=str(act), VOLS='\n'.join(volumes),
                                             LEFTOVERS='', RUNNING=running,
                                             BABYCDF_JOURNAL_VOLUME=''))
            return result, act.read_text()

    def test_a_refused_down_stops_nothing_and_leaves_the_agents_running(self):
        """C2: refusing must be non-destructive, so the refusal precedes the writer stop."""
        result, acts = self.run_down_from_start(
            running='abc123 babycdf-live-intake-batch-run-1', volumes=self.ALL_VOLUMES)
        self.assertNotEqual(0, result.returncode)
        self.assertIn('still running', result.stderr)
        self.assertIn('Nothing was stopped', result.stderr)
        # The whole point: no writer was stopped, so the agents are still up.
        self.assertNotIn('COMPOSE stop', acts)
        self.assertNotIn('stop intake-full intake resolver executor', acts)
        # And nothing else was torn down either.
        self.assertNotIn('COMPOSE down --volumes', acts)
        self.assertEqual(set(), self.removed_volumes(acts))
        self.assertNotIn('CONTAINER_RM', acts)
        self.assertNotIn('GATE ', acts)

    def test_the_running_batch_refusal_precedes_the_writer_stop_in_source(self):
        """The ordering is structural, not incidental."""
        down = (HERE / 'run-demo.sh').read_text().split('  down)', 1)[1].split('\n  step)', 1)[0]
        refusal = down.index('# A RUNNING batch is live work')
        stop = down.index('compose stop intake-full intake resolver executor')
        self.assertLess(refusal, stop,
                        'the refusal must run before any writer is stopped')
        # Exactly one refusal block, so the old later copy is gone.
        self.assertEqual(1, down.count('worker_running=$('))
        for role in ('cohort-capture','cohort-status','round-opener','vote-importer','historical-attestor'):
            self.assertIn(role,down)

    def test_an_unrefused_down_still_stops_the_writers_first(self):
        """The reorder must not skip the stop when no batch is running."""
        result, acts = self.run_down_from_start(running='', volumes=self.ALL_VOLUMES)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('COMPOSE stop intake-full intake resolver executor', acts)
        # The batch check happened, and the writers were still stopped before any journal gate.
        self.assertIn('PS_RUNNING', acts)
        self.assertLess(acts.index('PS_RUNNING'),
                        acts.index('COMPOSE stop intake-full intake resolver executor'))
        self.assertLess(acts.index('COMPOSE stop intake-full intake resolver executor'),
                        acts.index('GATE '))

    def test_down_removes_only_exited_leftover_batch_containers(self):
        """C2: exited leftovers go, with rm and never rm -f."""
        result, acts = self.run_down_tail(self.ALL_VOLUMES, leftovers='abc123\ndef456')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('CONTAINER_RM abc123', acts)
        self.assertIn('CONTAINER_RM def456', acts)
        self.assertIn('status=exited', acts)
        source = (HERE / 'run-demo.sh').read_text()
        down = source.split('  down)', 1)[1]
        self.assertNotIn('docker rm -f "$leftover"', down)
        self.assertIn('com.docker.compose.project=babycdf-live', acts)
        self.assertIn('com.docker.compose.service=intake-batch', acts)

    def test_down_removes_stopped_continuous_leftovers_for_all_three_roles(self):
        """CHK-V6: a stopped -continuous container must not block the volume removal."""
        result, acts = self.run_down_tail(self.ALL_VOLUMES, leftovers='stopped-id')
        self.assertEqual(0, result.returncode, result.stderr)
        for role in ('intake-batch', 'round-opener', 'vote-importer', 'historical-attestor'):
            self.assertIn('label=com.docker.compose.service=' + role + ' --filter status=exited', acts)
        self.assertLess(acts.index('CONTAINER_RM stopped-id'), acts.index('COMPOSE down --volumes'))
        self.assertLess(acts.index('CONTAINER_RM stopped-id'), acts.index('VOLUME_RM '))
        down = (HERE / 'run-demo.sh').read_text().split('  down)', 1)[1]
        self.assertNotIn('docker rm -f', down)

    def run_up_previous_state_guard(self, containers):
        source = (HERE / 'run-demo.sh').read_text()
        start = source.index("    if [ -n \"$(compose ps -q canton)\" ]; then")
        end = source.index('    for writer in intake resolver executor; do', start)
        script = '''set -eu
compose() { :; }
docker() { printf '%s\\n' "$*" >> "$LOG"; [ "$1 $2" != "ps -a" ] || printf '%s' "$CONTAINERS"; }
''' + source[start:end] + '\nprintf "up permitted\\n"\n'
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / 'calls'
            result = subprocess.run(['sh', '-c', script], text=True, capture_output=True,
                                    env=dict(os.environ, CONTAINERS=containers, LOG=str(log)))
            return result, log.read_text() if log.exists() else ''

    def test_up_refuses_containers_from_a_previous_run_and_never_resumes(self):
        for containers in ('babycdf-live-vote-importer-continuous\n', 'babycdf-live-resolver-1\n'):
            with self.subTest(containers=containers):
                result, calls = self.run_up_previous_state_guard(containers)
                self.assertEqual(2, result.returncode)
                self.assertNotIn('up permitted', result.stdout)
                self.assertIn(containers.strip(), result.stderr)
                self.assertIn('never resumes', result.stderr)
                self.assertIn('label=com.docker.compose.project=babycdf-live', calls)
        clean, _ = self.run_up_previous_state_guard('')
        self.assertEqual(0, clean.returncode, clean.stderr)
        up = (HERE / 'run-demo.sh').read_text().split('  up)', 1)[1].split('  cataloguer)', 1)[0]
        self.assertNotIn('round-opener', up)
        self.assertNotIn('OPENER_SELECTION', up)

    def test_up_records_launches_inside_the_lock_and_down_removes_records(self):
        source = (HERE / 'run-demo.sh').read_text()
        up = source.split('  up)', 1)[1].split('  cataloguer)', 1)[0]
        self.assertIn('worker_lifetime_run start_agents_recorded', up)
        recorded = self.extract(source, 'start_agents_recorded() {')
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory)
            (state / 'bootstrap.json').write_text('{"userName": "run-a", "opener": "o"}')
            script = 'set -eu\nHERE=' + str(HERE) + '\n. "$HERE/worker-lifetime.sh"\nstart_agents() { [ -d "$STATE/worker-lifetime.lock" ]; }\n' + recorded + 'worker_lifetime_run start_agents_recorded\n'
            for historical in ('0', '1'):
                result = subprocess.run(['sh', '-c', script], text=True, capture_output=True,
                                        env=dict(os.environ, STATE=directory, UP_HISTORICAL_DECIDER=historical))
                self.assertEqual(0, result.returncode, result.stderr)
                names = sorted(p.name for p in state.glob('worker-launch-*.json'))
                expected = ['worker-launch-executor.json', 'worker-launch-resolver.json',
                            'worker-launch-reviewer.json', 'worker-launch-vote-importer.json']
                if historical == '1':
                    expected.insert(1, 'worker-launch-historical-attestor.json')
                self.assertEqual(expected, names)
        down = source.split('  down)', 1)[1].split('\n  step)', 1)[0]
        for role in ('resolver', 'executor', 'reviewer', 'vote-importer', 'historical-attestor'):
            self.assertIn('"$STATE/worker-launch-' + role + '.json"', down)

    def test_down_takes_no_options(self):
        source = (HERE / 'run-demo.sh').read_text()
        down = source.split('  down)', 1)[1].split('  step)', 1)[0]
        self.assertIn('down takes no options', down)
        self.assertNotIn('BATCH_JOURNAL_CLEANUP', down)
        # The retired opt-in must not be advertised anywhere.
        self.assertNotIn('--batch-journals', source)

    def run_up_journal_guard(self, volumes):
        """The real up guard for pre-existing journals, docker stubbed."""
        source = (HERE / 'run-demo.sh').read_text()
        start = source.index('    for writer in intake resolver executor; do')
        end = source.index('    rm -f -- "$HERE/compose/state/readback"', start)
        script = '''set -eu
docker() {
  case "$1 $2" in
    "volume inspect") case "$VOLS" in *"$3"*) return 0 ;; *) return 1 ;; esac ;;
    "volume ls") printf '%s\\n' "$VOLS" ;;
  esac
  return 0
}
''' + source[start:end] + '\nprintf "up permitted\\n"\n'
        return subprocess.run(['sh', '-c', script], text=True, capture_output=True,
                              env=dict(os.environ, VOLS='\n'.join(volumes)))

    def test_up_refuses_a_stale_batch_journal(self):
        """R1 defence in depth: a leftover chunk journal blocks a fresh network."""
        result = self.run_up_journal_guard(
            ['babycdf-live_intake-batch-proposals-1-journal'])
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn('up permitted', result.stdout)
        self.assertIn('babycdf-live_intake-batch-proposals-1-journal', result.stderr)
        self.assertIn('ledger that no longer exists', result.stderr)

    def test_up_still_refuses_the_writer_journals_and_permits_a_clean_host(self):
        for writer in ('intake', 'resolver', 'executor'):
            with self.subTest(writer=writer):
                result = self.run_up_journal_guard(['babycdf-live_%s-journal' % writer])
                self.assertNotEqual(0, result.returncode)
                self.assertNotIn('up permitted', result.stdout)
        clean = self.run_up_journal_guard(['some-other-project_data'])
        self.assertEqual(0, clean.returncode, clean.stderr)
        self.assertIn('up permitted', clean.stdout)

    def extract(self, source, signature):
        """The REAL function text, so no copy of the logic can drift from it."""
        start = source.index(signature)
        return source[start:source.index('\n}', start) + 2] + '\n'

    def run_full_startup_under_lifetime_lock(self, capture_failure=False,
                                             competing=False):
        """The REAL lifetime lock composed with the REAL startup path.

        No container runs: compose and the consumer launcher are shell stubs. The
        lock is the real mkdir sidecar on a pinned STATE directory, so a second
        acquisition refuses exactly as it does on a live host. This is what the
        nested-call regression needed: each function passed its own unit test
        while `up --full` still died at the capture step.
        """
        source = (HERE / 'run-demo.sh').read_text()
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / 'calls'
            state = Path(directory) / 'state'
            state.mkdir()
            script = '''set -eu
BATCH_DEFAULT_SIZE=3
. "$HERE/worker-lifetime.sh"
compose() {
  printf 'compose %s\\n' "$*" >> "$LOG"
  if [ "$COMPETING" = 1 ]; then
    if worker_lifetime_run true 2>/dev/null; then
      printf 'competing-launch-admitted\\n' >> "$LOG"
    else
      printf 'competing-launch-rejected %s\\n' "$?" >> "$LOG"
    fi
    [ -d "$STATE/worker-lifetime.lock" ] || printf 'refusal-cleared-lock\\n' >> "$LOG"
  fi
  [ "$CAPTURE_FAILURE" = 0 ] || return 7
}
up_stage() { shift 2; "$@"; }
batch_compose_unlocked() {
  if [ -n "${WORKER_LIFETIME_LOCK:-}" ] && [ -d "$STATE/worker-lifetime.lock" ]; then
    printf 'capture-under-lock %s\\n' "$*" >> "$LOG"
  else
    printf 'capture-unprotected %s\\n' "$*" >> "$LOG"
  fi
  if [ "$COMPETING" = 1 ]; then
    if worker_lifetime_run true 2>/dev/null; then
      printf 'competing-launch-admitted\\n' >> "$LOG"
    else
      printf 'competing-launch-rejected %s\\n' "$?" >> "$LOG"
    fi
    [ -d "$STATE/worker-lifetime.lock" ] || printf 'refusal-cleared-lock\\n' >> "$LOG"
  fi
  [ "$CAPTURE_FAILURE" = 0 ] || return 7
}
''' + self.extract(source, 'start_agents() {') + '''
start_up_consumer() {
  [ -d "$STATE/worker-lifetime.lock" ] || return 21
  printf 'consumer-under-lock %s\\n' "$1" >> "$LOG"
}
worker_lifetime_run start_agents || printf 'startup-failed %s\\n' "$?" >> "$LOG"
if [ -d "$STATE/worker-lifetime.lock" ]; then
  printf 'lock-leaked\\n' >> "$LOG"
else
  printf 'lock-released\\n' >> "$LOG"
fi
'''
            result = subprocess.run(['sh', '-c', script], text=True, capture_output=True,
                                    env=dict(os.environ, LOG=str(log), HERE=str(HERE),
                                             STATE=str(state), UP_INTAKE_FULL='1',
                                             BABYCDF_STARTUP_TIMEOUT='180',
                                             CAPTURE_FAILURE=str(int(capture_failure)),
                                             COMPETING=str(int(competing))))
            self.assertTrue(log.exists(), result.stderr)
            return result, log.read_text().splitlines()

    def test_full_startup_reaches_services_under_one_lock_without_capture(self):
        """FULL is catalogue-only and startup releases its lifetime lock."""
        result, calls = self.run_full_startup_under_lifetime_lock()
        self.assertEqual(0, result.returncode, result.stderr)
        # The nested acquisition refused with this message and exit 2.
        self.assertNotIn('owns the lifetime lock', result.stderr)
        self.assertNotIn('startup-failed 2', calls)
        self.assertEqual(
            ['compose up --no-deps --build --abort-on-container-exit'
             ' --exit-code-from intake-full intake-full',
             'compose up -d --no-deps --build --wait --wait-timeout 180'
             ' resolver executor',
             'compose up -d --no-deps --build reviewer intake',
             'consumer-under-lock vote-importer',
             'lock-released'],
            calls)
        self.assertFalse(any(call.startswith('capture-') for call in calls))

    def test_startup_has_no_capture_and_leaves_no_lock(self):
        """Retired capture cannot reappear inside the startup lock."""
        _, calls = self.run_full_startup_under_lifetime_lock()
        capture = [call for call in calls if call.startswith('capture-')]
        self.assertEqual([], capture)
        self.assertNotIn('lock-leaked', calls)

    def test_a_competing_launch_is_rejected_while_startup_holds_the_lock(self):
        """External launches and shutdowns stay locked out during startup."""
        result, calls = self.run_full_startup_under_lifetime_lock(competing=True)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('competing-launch-rejected 2', calls)
        self.assertNotIn('competing-launch-admitted', calls)
        # A refused acquisition must never release the owner's lock.
        self.assertNotIn('refusal-cleared-lock', calls)
        self.assertIn('compose up -d --no-deps --build reviewer intake', calls)
        self.assertIn('lock-released', calls)

    def test_failed_full_releases_the_lock_and_starts_no_services(self):
        """A FULL failure stops startup without leaking its lifetime lock."""
        result, calls = self.run_full_startup_under_lifetime_lock(capture_failure=True)
        self.assertIn('startup-failed 7', calls)
        self.assertIn('lock-released', calls)
        self.assertNotIn('lock-leaked', calls)
        joined = '\n'.join(calls)
        self.assertNotIn('resolver executor', joined)
        self.assertNotIn('reviewer intake', joined)
        self.assertEqual(0, result.returncode, result.stderr)

    def test_manual_batch_commands_still_take_the_lifetime_lock(self):
        """The public wrapper is unchanged: manual `run` is still locked."""
        source = (HERE / 'run-demo.sh').read_text()
        wrapper = self.extract(source, 'batch_compose() {')
        self.assertIn('run) worker_lifetime_run batch_compose_unlocked "$@" ;;', wrapper)
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / 'calls'
            state = Path(directory) / 'state'
            state.mkdir()
            script = '''set -eu
. "$HERE/worker-lifetime.sh"
batch_compose_unlocked() {
  if [ -d "$STATE/worker-lifetime.lock" ]; then
    printf 'manual-under-lock %s\\n' "$*" >> "$LOG"
  else
    printf 'manual-unprotected %s\\n' "$*" >> "$LOG"
  fi
}
''' + wrapper + '''
batch_compose run --rm --no-deps -T cohort-capture
batch_compose config
'''
            result = subprocess.run(['sh', '-c', script], text=True, capture_output=True,
                                    env=dict(os.environ, LOG=str(log), HERE=str(HERE),
                                             STATE=str(state)))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(
                ['manual-under-lock run --rm --no-deps -T cohort-capture',
                 'manual-unprotected config'],
                log.read_text().splitlines())

    def test_retired_startup_capture_has_no_callable_helper(self):
        source = (HERE / 'run-demo.sh').read_text()
        self.assertNotIn('capture_initial_proposal_cohort_under_lifetime_lock() {', source)
        self.assertNotIn('capture_initial_proposal_cohort_under_lifetime_lock', self.extract(source, 'start_agents() {'))

if __name__ == '__main__':
    unittest.main()
