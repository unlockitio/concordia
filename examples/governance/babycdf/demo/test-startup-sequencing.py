#!/usr/bin/env python3
"""Offline startup sequencing: mock Compose, never start containers."""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest

HERE = Path(__file__).resolve().parent

class StartupSequencing(unittest.TestCase):
    def run_startup(self, failure='', full=False):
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
capture_initial_proposal_cohort_under_lifetime_lock() { compose run --rm --no-deps -T cohort-capture; }
'''+function+'\nstart_agents\n'
            result = subprocess.run(['sh', '-c', script], text=True, capture_output=True,
                                    env=dict(os.environ, LOG=str(log), FAIL=failure,
                                             UP_INTAKE_FULL='1' if full else '0',
                                             BABYCDF_STARTUP_TIMEOUT='180'))
            return result, log.read_text().splitlines()

    def test_default_bring_up_skips_full_and_starts_services_then_reviewer(self):
        """Intake FULL is OPT-IN: the default bring-up must not run it."""
        result, calls = self.run_startup()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(2, len(calls))
        self.assertNotIn('intake-full', '\n'.join(calls))
        self.assertIn('--wait', calls[0])
        self.assertTrue(calls[0].endswith('resolver executor'))
        self.assertTrue(calls[1].endswith('reviewer intake'))

    def test_full_opt_in_runs_full_first_then_services_then_reviewer(self):
        result, calls = self.run_startup(full=True)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(4, len(calls))
        self.assertIn('--abort-on-container-exit --exit-code-from intake-full intake-full', calls[0])
        self.assertTrue(calls[1].endswith('cohort-capture'))
        self.assertIn('--wait', calls[2])
        self.assertTrue(calls[2].endswith('resolver executor'))
        self.assertTrue(calls[3].endswith('reviewer intake'))

    def test_initial_capture_uses_default_chunk_identity_before_consumers(self):
        source = (HERE / 'run-demo.sh').read_text()
        start = source.index('capture_initial_proposal_cohort_under_lifetime_lock() {')
        function = source[start:source.index('\n}', start) + 2]
        script = '''set -eu
BATCH_DEFAULT_SIZE=3
WORKER_LIFETIME_LOCK=$PWD
batch_compose_unlocked() {
  printf '%s|%s|%s|%s|%s|%s\\n' "$INTAKE_BATCH_KIND" "$OPERATOR_BATCH_INDEX" "$OPERATOR_BATCH_SIZE" "$INTAKE_BATCH_INDEX" "$COHORT_NAME" "$*"
}
''' + function + '\ncapture_initial_proposal_cohort_under_lifetime_lock\n'
        result = subprocess.run(['sh', '-c', script], text=True, capture_output=True)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual('proposals|1|3|0|proposals-1-size-3-item-0|run --rm --no-deps -T cohort-capture',
                         result.stdout.strip())

    def test_up_accepts_only_the_allowlisted_options(self):
        """`--full` and `--historical-decider` are the only accepted options."""
        up = (HERE / 'run-demo.sh').read_text().split('  up)', 1)[1].split('  batch)', 1)[0]
        self.assertIn('only --full and --historical-decider are accepted', up)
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
        self.assertIn('up: --historical-decider given twice.', up)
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
                 'up: --historical-decider given twice.'),
                (('--full', '--historical-decider', '--full'), 'up: --full given twice.'),
                (('--historical-decider', '--full', '--historical-decider'),
                 'up: --historical-decider given twice.')):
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
        self.assertIn('Unknown up option --bogus; only --full and --historical-decider are accepted.',
                      result.stderr)
        self.assertIn('Usage: ./run-demo.sh up [--full] [--historical-decider]', result.stderr)
        self.assertNotIn('ACCEPTED', result.stdout)
        # No container command may run before the refusal.
        self.assertEqual('', calls, calls)

    def test_up_refuses_an_extra_argument_rather_than_ignoring_it(self):
        """`up --full extra` must not silently drop `extra`."""
        result, calls = self.run_up_options('--full', 'extra')
        self.assertEqual(2, result.returncode, result.stdout)
        self.assertIn('up takes no further arguments; got 1 after --full.', result.stderr)
        self.assertIn('Usage: ./run-demo.sh up [--full] [--historical-decider]', result.stderr)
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

    def run_batches(self, approval=0, force=0):
        """The default `up` batch sequence, with run_batch and the wait stubbed.

        The real start_batches and start_first_batch run; only the container
        invocation and the ledger read are replaced, so the ORDER and the
        non-fatal handling are the actual ones.
        """
        script = '''set -eu
BATCH_LAST_LOG=""
run_batch() { printf 'RAN %s %s\\n' "$1" "$2" >> "$ORDER"; BATCH_LAST_LOG=$LOGF; return "$FORCE"; }
wait_for_approved_parent() { return "$APPROVAL"; }
''' + self.function('start_first_batch') + self.function('start_batches') + '\nstart_batches\n'
        with tempfile.TemporaryDirectory() as directory:
            order = Path(directory) / 'order'
            order.touch()
            result = subprocess.run(['sh', '-c', script], text=True, capture_output=True,
                                    env=dict(os.environ, ORDER=str(order),
                                             APPROVAL=str(approval), FORCE=str(force),
                                             LOGF=str(Path(directory) / 'batch.log')))
            return result, order.read_text().splitlines()

    def test_default_up_runs_only_chunk_one_of_each_kind(self):
        """The default `up` runs exactly ONE proposal and ONE milestone chunk, index 1."""
        result, ran = self.run_batches()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['RAN proposals 1', 'RAN milestones 1'], ran)
        # The milestone batch must come after the approval wait, never before.
        self.assertLess(ran.index('RAN proposals 1'), ran.index('RAN milestones 1'))
        # No newest/Nth chunk may be run by the default up.
        for line in ran:
            self.assertTrue(line.endswith(' 1'), line)

    def test_default_up_never_runs_a_second_chunk_of_either_kind(self):
        """Guards the index-1-only intent against a reintroduced newest-chunk run."""
        source = (HERE / 'run-demo.sh').read_text()
        batches = self.function('start_batches') + self.function('start_first_batch')
        self.assertNotIn('batch_count_from_log', source)
        self.assertNotIn('start_batch_pair', source)
        # Exactly one run_batch call, with a literal index 1, per kind.
        self.assertEqual(1, batches.count('run_batch '), batches)
        self.assertIn('run_batch "$_batch_kind" 1', batches)
        self.assertEqual(1, batches.count('start_first_batch proposals'))
        self.assertEqual(1, batches.count('start_first_batch milestones'))

    def test_approval_timeout_skips_milestone_batches_without_failing_up(self):
        result, ran = self.run_batches(approval=2)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['RAN proposals 1'], ran)
        self.assertIn('Milestone batches SKIPPED', result.stderr)
        self.assertIn('not a failure', result.stderr)

    def test_failing_batch_is_reported_without_crashing_up(self):
        result, ran = self.run_batches(force=3)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['RAN proposals 1', 'RAN milestones 1'], ran)
        self.assertIn('exited 3; continuing', result.stderr)

    def test_batches_run_after_the_bounded_agents_bring_up(self):
        """Batches must not consume the service-readiness bound."""
        source = (HERE / 'run-demo.sh').read_text()
        up = source.split('  up)', 1)[1].split('  batch)', 1)[0]
        self.assertLess(up.index('    worker_lifetime_run start_agents'), up.index('    start_batches'))
        agents = self.function('start_agents')
        self.assertNotIn('run_batch', agents)
        self.assertNotIn('start_batches', agents)

    def run_approval_wait(self, votes_output, votes_status=0, timeout='1', poll='1'):
        """T7: the real wait_for_approved_parent against a stubbed ledger.sh.

        A stub ledger.sh is placed in a private HERE, so nothing contacts a
        ledger and the bound is exercised in well under a second.
        """
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'ledger.sh').write_text(
                '#!/bin/sh\nprintf \'%%s\\n\' "$VOTES_OUTPUT"\nexit %s\n' % votes_status)
            script = '''set -eu
HERE=''' + str(root) + '''
''' + self.function('wait_for_approved_parent') + '''
rc=0
wait_for_approved_parent || rc=$?
printf 'WAIT_RC=%s\\n' "$rc"
'''
            return subprocess.run(['sh', '-c', script], text=True, capture_output=True,
                                  env=dict(os.environ, VOTES_OUTPUT=votes_output,
                                           BABYCDF_BATCH_APPROVAL_TIMEOUT=timeout,
                                           BABYCDF_BATCH_APPROVAL_POLL=poll))

    APPROVALS = 'Counts:\n  AgendaProposal         4\n  ApprovedGrantProposal  %s\n'

    def test_approval_wait_returns_zero_when_an_approval_exists(self):
        result = self.run_approval_wait(self.APPROVALS % '2')
        self.assertIn('WAIT_RC=0', result.stdout)
        self.assertIn('2 approved grant proposal(s)', result.stdout)

    def test_approval_wait_times_out_on_a_genuine_zero(self):
        result = self.run_approval_wait(self.APPROVALS % '0', timeout='0')
        self.assertIn('WAIT_RC=2', result.stdout)
        self.assertIn('the ledger reported zero', result.stderr)

    def test_approval_wait_distinguishes_a_read_error_from_zero(self):
        """N5: a failing ledger.sh must not read as "no approval"."""
        failed = self.run_approval_wait('', votes_status=1)
        self.assertIn('WAIT_RC=3', failed.stdout)
        self.assertIn('ledger.sh votes exited 1', failed.stderr)
        self.assertNotIn('reported zero', failed.stderr)
        # A successful call whose output carries no usable count is also a read
        # error, not a zero.
        unusable = self.run_approval_wait('Counts:\n  AgendaProposal 4\n')
        self.assertIn('WAIT_RC=3', unusable.stdout)
        self.assertIn('no usable ApprovedGrantProposal line', unusable.stderr)

    def test_approval_wait_reports_misconfiguration_as_configuration_error(self):
        """N5: an invalid bound is code 4, never "no approved parent"."""
        for timeout in ('abc', '', '9999999'):
            with self.subTest(timeout=timeout):
                result = self.run_approval_wait(self.APPROVALS % '1', timeout=timeout)
                self.assertIn('WAIT_RC=4', result.stdout)
                self.assertIn('BABYCDF_BATCH_APPROVAL_TIMEOUT', result.stderr)
                self.assertNotIn('No approved grant proposal', result.stderr)
        bad_poll = self.run_approval_wait(self.APPROVALS % '0', timeout='1', poll='0')
        self.assertIn('WAIT_RC=4', bad_poll.stdout)
        self.assertIn('BABYCDF_BATCH_APPROVAL_POLL', bad_poll.stderr)

    def test_start_batches_narrates_each_wait_outcome_distinctly(self):
        """N5/T7: a read error is a distinct, honest skip message."""
        for code, expected in ((2, 'no approved parent proposal yet'),
                               (3, 'could not be read'),
                               (4, 'misconfigured')):
            with self.subTest(code=code), tempfile.TemporaryDirectory() as directory:
                order = Path(directory) / 'order'
                order.touch()
                script = '''set -eu
start_first_batch() { printf 'BATCH %s\\n' "$1" >> "$ORDER"; }
wait_for_approved_parent() { return ''' + str(code) + ''' ; }
''' + self.function('start_batches') + '\nstart_batches\n'
                result = subprocess.run(['sh', '-c', script], text=True, capture_output=True,
                                        env=dict(os.environ, ORDER=str(order)))
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(['BATCH proposals'], order.read_text().split('\n')[:-1])
                self.assertIn(expected, result.stderr)
        # And code 3 must not claim that no approval exists.
        script = '''set -eu
start_first_batch() { :; }
wait_for_approved_parent() { return 3; }
''' + self.function('start_batches') + '\nstart_batches\n'
        result = subprocess.run(['sh', '-c', script], text=True, capture_output=True)
        self.assertIn('UNKNOWN', result.stderr)
        self.assertIn('not evidence that no approval exists', result.stderr)

    def run_pair_with_log(self, log_text, code=0):
        """T7: start_first_batch against a real log file written by a stub run_batch."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            log = root / 'batch.log'
            log.write_text(log_text)
            order = root / 'order'
            order.touch()
            script = '''set -eu
BATCH_LAST_LOG=""
run_batch() { printf 'RAN %s %s\\n' "$1" "$2" >> "$ORDER"; BATCH_LAST_LOG=$LOGF; return "$CODE"; }
''' + self.function('start_first_batch') + '\nstart_first_batch proposals\n'
            result = subprocess.run(['sh', '-c', script], text=True, capture_output=True,
                                    env=dict(os.environ, ORDER=str(order), LOGF=str(log),
                                             CODE=str(code)))
            return result, order.read_text().splitlines()

    def test_a_failing_first_chunk_is_reported_and_runs_nothing_else(self):
        """T7: a chunk-1 failure is narrated and never triggers another index."""
        result, ran = self.run_pair_with_log('container died before printing a start line\n',
                                             code=3)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['RAN proposals 1'], ran)
        self.assertIn('First proposals batch exited 3; continuing', result.stderr)
        for line in ran:
            self.assertNotEqual('RAN proposals ', line)
            self.assertNotEqual('RAN proposals', line.rstrip())

    def test_empty_partition_is_narrated_as_no_batches_not_as_a_failure(self):
        """FYI 8: 0 batches is a legitimate state, not an error."""
        result, ran = self.run_pair_with_log(
            'INTAKE_BATCH_INDEX 1: no valid batch indexes (0 batches) for kind=milestones\n',
            code=1)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['RAN proposals 1'], ran)
        self.assertIn('No proposals batches to run', result.stdout)
        self.assertNotIn('exited 1; continuing', result.stderr)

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

    def test_batch_variables_are_exported_not_prefixed_on_a_function(self):
        """N3/N4: POSIX leaves a function-prefixed assignment unspecified."""
        run = self.function('run_batch')
        environment = self.function('batch_in_chunk_environment')
        self.assertIn('export INTAKE_BATCH_KIND=', environment)
        self.assertIn('export INTAKE_BATCH_INDEX=', environment)
        self.assertIn('export INTAKE_BATCH_SIZE=', environment)
        self.assertIn('run_cohort_workers', run)
        self.assertIn('batch_in_chunk_environment', self.function('batch_build_image'))
        self.assertNotIn('INTAKE_BATCH_KIND="$_bkind" INTAKE_BATCH_INDEX=', run)
        self.assertIn('run_cohort_workers "$_bkind" "$_bindex" "$_bsize" < /dev/null', run)
        self.assertIn('-T round-opener < /dev/null', self.function('run_cohort_workers'))

    def run_batch_argument(self, *arguments, holder='', running='running-canton'):
        """Real run_batch argument validation; docker/compose stubbed out."""
        script = '''set -eu
HERE=/nonexistent
COMPOSE=/nonexistent/compose.yaml
BATCH_DEFAULT_SIZE=50
BATCH_MAX_SIZE=1000
compose() { printf '%s' "$RUNNING"; }
docker() { case "$*" in ps*) printf '%s' "$HOLDER" ;; esac; return 0; }
batch_compose() { echo 'STARTED A CONTAINER'; return 0; }
''' + self.function('batch_valid_index') + self.function('batch_journal_volume') \
            + self.function('run_batch') + '\nrun_batch "$@"\n'
        result = subprocess.run(['sh', '-c', script, 'harness', *arguments],
                                text=True, capture_output=True,
                                env=dict(os.environ, HOLDER=holder, RUNNING=running))
        return result

    def test_batch_refuses_non_canonical_index_before_touching_compose(self):
        for index in ('01', '007', '0', 'abc', '', '-1', '1.0'):
            with self.subTest(index=index):
                result = self.run_batch_argument('proposals', index)
                self.assertEqual(2, result.returncode, (index, result.stdout))
                self.assertNotIn('STARTED A CONTAINER', result.stdout)
        # The refusal of a leading zero must name the canonical form.
        self.assertIn('use 1, not 01', self.run_batch_argument('proposals', '01').stderr)

    def test_batch_validates_kind_and_size(self):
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

    def test_batch_requires_a_running_stack(self):
        result = self.run_batch_argument('proposals', '1', running='')
        self.assertEqual(2, result.returncode)
        self.assertNotIn('STARTED A CONTAINER', result.stdout)
        self.assertIn('not up', result.stderr)

    def test_batch_refuses_a_duplicate_run_of_the_same_chunk(self):
        result = self.run_batch_argument('proposals', '1', holder='existing-batch-container')
        self.assertEqual(2, result.returncode)
        self.assertNotIn('STARTED A CONTAINER', result.stdout)
        self.assertIn('already holds its journal', result.stderr)
        self.assertIn('babycdf-live_intake-batch-proposals-1-journal', result.stderr)

    def run_batch_exit(self, code, extra='[Intake] batch kind=proposals index=1/37 size=50'):
        with tempfile.TemporaryDirectory() as directory:
            script = '''set -eu
HERE=''' + directory + '''
COMPOSE=''' + directory + '''/compose.yaml
BATCH_DEFAULT_SIZE=50
BATCH_MAX_SIZE=1000
RAW_DIR=''' + directory + '''/raw
compose() { echo running-canton; }
docker() { return 0; }
batch_compose() {
  [ "$INTAKE_BATCH_KIND" = proposals ] && [ "$INTAKE_BATCH_SIZE" = 1 ] && [ "$OPERATOR_BATCH_INDEX" = 1 ] && [ -n "$COHORT_NAME" ] || return 99
  case "$1" in build) return 0 ;; run) printf '%s\\n' "$EXTRA"; return "$RC" ;; *) return 99 ;; esac
}
babycdf_build_root() { BABYCDF_BUILD_ROOT=$HERE; }
''' + self.function('batch_valid_index') + self.function('batch_journal_volume') \
                + self.function('batch_in_chunk_environment') + self.function('batch_build_image') + self.function('run_cohort_workers') \
                + self.function('run_batch') + '''
rc=0
run_batch proposals 1 || rc=$?
printf 'RETURNED=%s\\n' "$rc"
printf 'LOGGED=%s\\n' "$(cat "$BATCH_LAST_LOG")"
'''
            return subprocess.run(['sh', '-c', script], text=True, capture_output=True,
                                  env=dict(os.environ, RC=str(code), EXTRA=extra))

    def test_batch_returns_the_container_exit_code_unchanged(self):
        for code in (0, 2, 3, 4, 5):
            with self.subTest(code=code):
                result = self.run_batch_exit(code)
                self.assertIn('RETURNED=%d' % code, result.stdout)
                self.assertIn('finished: exit %d' % code, result.stdout)
        # BATCH_LAST_LOG still names this run's own log, which start_first_batch
        # greps for the empty-partition message.
        self.assertIn('index=1/37', self.run_batch_exit(0).stdout)

    def test_batch_reports_a_lock_exit_as_outside_the_contract(self):
        result = self.run_batch_exit(1, extra='opener writer already active')
        self.assertIn('RETURNED=1', result.stdout)
        self.assertIn('journal lock', result.stderr)
        self.assertIn('NOT a batch outcome', result.stderr)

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

        No container runs: compose and the batch one-shot are shell stubs. The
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
compose() { printf 'compose %s\\n' "$*" >> "$LOG"; }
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
''' + self.extract(source, 'batch_compose() {') \
    + self.extract(source, 'capture_initial_proposal_cohort_under_lifetime_lock() {') \
    + self.extract(source, 'start_agents() {') + '''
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

    def test_full_startup_captures_once_under_one_lock_and_reaches_services(self):
        """`up --full` must survive the capture and go on to the services."""
        result, calls = self.run_full_startup_under_lifetime_lock()
        self.assertEqual(0, result.returncode, result.stderr)
        # The nested acquisition refused with this message and exit 2.
        self.assertNotIn('owns the lifetime lock', result.stderr)
        self.assertNotIn('startup-failed 2', calls)
        self.assertEqual(
            ['compose up --no-deps --build --abort-on-container-exit'
             ' --exit-code-from intake-full intake-full',
             'capture-under-lock run --rm --no-deps -T cohort-capture',
             'compose up -d --no-deps --build --wait --wait-timeout 180'
             ' resolver executor',
             'compose up -d --no-deps --build reviewer intake',
             'lock-released'],
            calls)
        self.assertEqual(1, calls.count('capture-under-lock run --rm --no-deps -T cohort-capture'))

    def test_initial_capture_holds_the_outer_lock_not_a_second_one(self):
        """The capture runs INSIDE the startup lock, never unprotected."""
        _, calls = self.run_full_startup_under_lifetime_lock()
        capture = [call for call in calls if call.startswith('capture-')]
        self.assertEqual(['capture-under-lock run --rm --no-deps -T cohort-capture'], capture)
        self.assertNotIn('lock-leaked', calls)

    def test_a_competing_launch_is_rejected_while_the_capture_holds_the_lock(self):
        """External launches and shutdowns stay locked out during the capture."""
        result, calls = self.run_full_startup_under_lifetime_lock(competing=True)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('competing-launch-rejected 2', calls)
        self.assertNotIn('competing-launch-admitted', calls)
        # A refused acquisition must never release the owner's lock.
        self.assertNotIn('refusal-cleared-lock', calls)
        self.assertIn('compose up -d --no-deps --build reviewer intake', calls)
        self.assertIn('lock-released', calls)

    def test_a_failed_capture_propagates_releases_the_lock_and_starts_nothing(self):
        """A capture failure must stop startup, not leave the lock behind."""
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

    def test_the_startup_capture_helper_refuses_outside_the_lifetime_lock(self):
        """The unlocked path is private: it fails closed if misused."""
        source = (HERE / 'run-demo.sh').read_text()
        helper = self.extract(source, 'capture_initial_proposal_cohort_under_lifetime_lock() {')
        script = '''set -eu
BATCH_DEFAULT_SIZE=3
batch_compose_unlocked() { printf 'CAPTURED\\n'; }
''' + helper + '''
capture_initial_proposal_cohort_under_lifetime_lock || printf 'refused %s\\n' "$?"
'''
        result = subprocess.run(['sh', '-c', script], text=True, capture_output=True,
                                env=dict(os.environ, WORKER_LIFETIME_LOCK=''))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('refused 2', result.stdout)
        self.assertNotIn('CAPTURED', result.stdout)
        self.assertIn('only while the worker lifetime lock is held', result.stderr)

if __name__ == '__main__':
    unittest.main()
