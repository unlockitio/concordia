#!/usr/bin/env python3
"""Offline operator-documentation and synthetic historical handoff regressions."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

HERE = Path(__file__).resolve().parent


class WorkerDocsTest(unittest.TestCase):
    def test_historical_handoff_validates_before_export(self):
        text = (HERE / 'WORKERS.md').read_text()
        block = text.split('<!-- historical-handoff-start -->', 1)[1].split('<!-- historical-handoff-end -->', 1)[0]
        shell = block.split('```sh\n', 1)[1].split('```', 1)[0]
        self.assertNotIn('eval ', shell)
        self.assertNotIn('source ', shell)
        root = Path(os.environ['BABYCDF_BUILD_ROOT']).resolve(strict=True)
        with tempfile.TemporaryDirectory(dir=root, prefix='worker-docs-') as name:
            directory = Path(name)
            state = directory / 'compose' / 'state'
            state.mkdir(parents=True)
            (state / 'bootstrap.json').write_text(json.dumps({'opener': 'fixture-opener'}))
            value = dict(opener='fixture-opener', electorateSize=7, permanentSize=5,
                         alternateSize=2, deciderInElectorate=False, deciderVotingRights=0,
                         electorateVotingRights=7, deciderGithubId=51727488,
                         deciderParty='fixture-decider',
                         credentialCid='fixture-credential', authorizationCid='fixture-authorization',
                         authorizedDelegate='fixture-opener')
            artifact = state / 'historical-decider.json'
            output = "\nprintf '%s\\n' \"$BABYCDF_HISTORICAL_DECIDER_PARTY\" \"$BABYCDF_HISTORICAL_DECIDER_CREDENTIAL_CID\" \"$BABYCDF_HISTORICAL_AUTHORIZATION_CID\" \"$BABYCDF_HISTORICAL_AUTHORIZED_DELEGATE\" \"$BABYCDF_HISTORICAL_OPENING_ENABLED\" \"$BABYCDF_HISTORICAL_REPLAY_ENABLED\"\n"
            def invoke():
                return subprocess.run(['sh', '-c', shell + output], cwd=directory,
                                      text=True, capture_output=True)
            artifact.write_text(json.dumps(value))
            result = invoke()
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(['fixture-decider', 'fixture-credential', 'fixture-authorization',
                              'fixture-opener', 'true', 'true'], result.stdout.splitlines())
            for legacy_bound in (None, '', '2026-04-28T00:00:00Z'):
                with self.subTest(legacy_bound=legacy_bound):
                    artifact.write_text(json.dumps(dict(value, historicalBound=legacy_bound)))
                    result = invoke()
                    self.assertNotEqual(0, result.returncode)
                    self.assertEqual('', result.stdout)
                    self.assertIn('unsupported legacy bound-bearing authority artifact', result.stderr)
                    self.assertIn('separately authorized transition', result.stderr)
            for key, bad in [('authorizationCid', None), ('authorizedDelegate', 'foreign'),
                             ('deciderInElectorate', True), ('electorateSize', True),
                             ('credentialCid', 'has whitespace')]:
                with self.subTest(key=key):
                    changed = dict(value)
                    changed[key] = bad
                    artifact.write_text(json.dumps(changed))
                    result = invoke()
                    self.assertNotEqual(0, result.returncode)
                    self.assertEqual('', result.stdout)
            artifact.write_text('{broken')
            result = invoke()
            self.assertNotEqual(0, result.returncode)
            self.assertEqual('', result.stdout)
            artifact.unlink()
            result = invoke()
            self.assertNotEqual(0, result.returncode)
            self.assertEqual('', result.stdout)
            target = directory / 'synthetic.json'
            target.write_text(json.dumps(value))
            artifact.symlink_to(target)
            result = invoke()
            self.assertNotEqual(0, result.returncode)
            self.assertEqual('', result.stdout)

    def test_startup_docs_do_not_deny_automatic_consumers(self):
        demo = ' '.join((HERE / 'DEMO.md').read_text().split())
        self.assertNotIn('`up` performs no source opening, vote import or historical attestation', demo)
        self.assertIn('`up` starts continuous vote import and, with `--historical-attestor`, continuous historical attestation', demo)
        self.assertIn('never captures a selection or opens a source round', demo)

    def test_supported_role_guidance(self):
        workers = (HERE / 'WORKERS.md').read_text()
        self.assertIn('exports do not persist in your parent shell', workers)
        self.assertIn('explicitly blank selects none', workers)
        self.assertIn('authorization\nCID/delegate only to attestor', workers)
        demo = (HERE / 'DEMO.md').read_text()
        self.assertIn('explicit milestone opening selection', demo)
        self.assertIn('./run-demo.sh worker round-opener proposals --batch INDEX --size N', demo)
        self.assertIn('catalogue-only', demo)
        self.assertNotIn('./run-demo.sh batch proposals 2 &', demo)
        source = (HERE.parent / 'java' / 'SOURCE-OPENER.md').read_text()
        self.assertIn('worker round-opener proposals --batch INDEX --size N', source)
        self.assertIn('not a completed current catalogue or an operator cohort', source)
        for obsolete in ('then drains queued openings without recollecting',
                         'Replay is NOT enabled by this flag',
                         'after that wait has timed out no longer needs an operator',
                         'Different chunks have different journals, so several run concurrently'):
            self.assertNotIn(obsolete, demo)
        self.assertNotIn('flag provisions the identity only', source)
        self.assertNotIn('Replay discovery requires a completed FULL', source)
        intake = (HERE / 'INTAKE.md').read_text()
        self.assertNotIn('FULL collects evidence once per source and drains all', intake)
        self.assertNotIn('INCREMENTAL opens its milestones on the next cycle', intake)
        self.assertNotIn('Intake keeps its existing opening and delegated-cast actions', intake)
        self.assertIn('standalone workers validate the structured historical-decider state', source)
        self.assertIn('No parent-shell export', source)

    def test_worker_lifecycle_api_is_documented(self):
        workers = ' '.join((HERE / 'WORKERS.md').read_text().split())
        for required in ('./run-demo.sh worker resolver rebuild', './run-demo.sh provision historical-attestor',
                         './run-demo.sh worker-lock recover', 'exited(CODE)', 'duplicate',
                         '0 running, 3 absent, 4 exited, 5 starting or unhealthy, 6 duplicate',
                         'never prints contract IDs or credentials', 'demoRunId',
                         'follows `docker logs -f ID` without it', 'a replacement container started meanwhile is left alone',
                         'missing or malformed pid is treated as held', 'deliberately unlocked',
                         'exits with the `docker logs` exit code', 'agents-github-auth.yaml',
                         'even when the `demoRunId` text is the same', 'stop_grace_period: 15s',
                         'creates no second authorization', 'never starts `round-opener`'):
            self.assertIn(required, workers)
        help_text = (HERE / 'run-demo.sh').read_text().split('  help)', 1)[1]
        for role in ('resolver', 'executor', 'reviewer', 'vote-importer', 'historical-attestor', 'round-opener'):
            self.assertIn(role, help_text)
        for verb in ('status', 'restart', 'rebuild', 'provision historical-attestor', 'run-once|watch'):
            self.assertIn(verb, help_text)


if __name__ == '__main__':
    unittest.main()
