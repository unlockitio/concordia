#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
import itertools
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

HERE = Path(__file__).resolve().parent
SOURCE = (HERE / "run-demo.sh").read_text()
START = SOURCE.index('case "${1:-help}" in\n  up)')
END = SOURCE.index('    credential_validity_seconds=', START)
PARSER = SOURCE[START:END] + '\n    printf "selected:%s:%s\\n" "$UP_INTAKE_FULL" "$UP_HISTORICAL_DECIDER"\n    ;;\nesac\n'


class HistoricalAttestorCli(unittest.TestCase):
    def run_parser(self, args):
        root = os.environ.get("BABYCDF_BUILD_ROOT")
        self.assertTrue(root, "BABYCDF_BUILD_ROOT must name an existing scratch directory")
        with tempfile.TemporaryDirectory(dir=root) as work:
            effects = Path(work) / "effects"
            script = Path(work) / "parser.sh"
            script.write_text('set -eu\n' + PARSER + '\nprintf side-effect > "$EFFECTS"\n')
            env = dict(os.environ, EFFECTS=str(effects))
            result = subprocess.run(["sh", str(script), "up", *args], env=env,
                                    text=True, capture_output=True)
            return result, effects.exists()

    def test_valid_combinations(self):
        cases = [((), "0:0"), (("--full",), "1:0")]
        for alias in ("--historical-attestor", "--historical-decider"):
            cases.append(((alias,), "0:1"))
            cases.extend((args, "1:1") for args in itertools.permutations((alias, "--full")))
        for args, selected in cases:
            with self.subTest(args=args):
                result, effects = self.run_parser(args)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(result.stdout.strip(), "selected:" + selected)
                self.assertTrue(effects)

    def test_invalid_arguments_have_no_side_effects(self):
        aliases = ("--historical-attestor", "--historical-decider")
        invalid = [("--full", "--full"), ("--unknown",), ("extra",)]
        invalid.extend(itertools.product(aliases, repeat=2))
        invalid.extend(tuple(args) for pair in itertools.product(aliases, repeat=2)
                       for args in set(itertools.permutations((*pair, "--full"))))
        for alias in aliases:
            invalid.extend(set(itertools.permutations(("--full", "--full", alias))))
            invalid.extend(((alias, "extra"), (alias, "--unknown"),
                            ("--full", alias, "extra")))
        for args in invalid:
            with self.subTest(args=args):
                result, effects = self.run_parser(args)
                self.assertEqual(result.returncode, 2, result.stderr)
                self.assertFalse(effects)
                self.assertEqual(result.stdout, "")
                self.assertIn(str(Path("parser.sh")), result.stderr)
                self.assertIn("--historical-attestor", result.stderr)
                self.assertIn("--historical-decider", result.stderr)

    def test_alias_uses_existing_provisioning_switch(self):
        self.assertIn('export UP_INTAKE_FULL UP_HISTORICAL_DECIDER', PARSER)
        self.assertIn('--historical-attestor|--historical-decider)', PARSER)

    def provision(self, state, dpm_status=0):
        begin = SOURCE.index('historical_export() {')
        functions = SOURCE[begin:SOURCE.index('\n}\n', begin) + 3]
        begin = SOURCE.index('provision_historical_attestor() {')
        functions += SOURCE[begin:SOURCE.index('\n}\n', begin) + 3]
        value = dict(opener='opener::a', electorateSize=7, permanentSize=5, alternateSize=2,
                     deciderInElectorate=False, deciderVotingRights=0, electorateVotingRights=7,
                     deciderGithubId=51727488, deciderParty='decider::a', credentialCid='credential-a',
                     authorizationCid='authorization-a', authorizedDelegate='opener::a')
        script = 'set -eu\nHERE=' + str(HERE) + '\n' + functions + '''
up_stage() { shift 2; printf 'DPM\\n' >> "$STATE/calls"; [ "$DPM_STATUS" = 0 ] || return "$DPM_STATUS"; printf '%s' "$ARTIFACT" > "$STATE/historical-decider.json"; }
provision_historical_attestor 3600
printf '%s\\n' "$BABYCDF_HISTORICAL_AUTHORIZATION_CID" "$BABYCDF_HISTORICAL_REPLAY_ENABLED"
'''
        import json
        return subprocess.run(['sh', '-c', script], text=True, capture_output=True,
                              env=dict(os.environ, STATE=str(state), DPM_STATUS=str(dpm_status), LEDGER_PORT='41000',
                                       ARTIFACT=json.dumps(value)))

    def test_single_provisioning_function_reuses_and_refuses_foreign_state(self):
        import json
        self.assertEqual(1, SOURCE.count('HistoricalDeciderSetup:provisionHistoricalDecider'))
        self.assertEqual(2, SOURCE.count('provision_historical_attestor "$credential_validity_seconds"'))
        with tempfile.TemporaryDirectory(dir=os.environ["BABYCDF_BUILD_ROOT"]) as work:
            state = Path(work)
            (state / 'bootstrap.json').write_text(json.dumps({'userName': 'run-a', 'opener': 'opener::a'}))
            first = self.provision(state)
            self.assertEqual(0, first.returncode, first.stderr)
            self.assertEqual(['authorization-a', 'true'], first.stdout.splitlines())
            second = self.provision(state)
            self.assertEqual(0, second.returncode, second.stderr)
            self.assertIn('reusing it, no second authorization created', second.stdout)
            self.assertEqual('DPM\n', (state / 'calls').read_text())
            (state / 'bootstrap.json').write_text(json.dumps({'userName': 'run-b', 'opener': 'opener::a'}))
            foreign = self.provision(state)
            self.assertEqual(2, foreign.returncode)
            self.assertIn('No second authorization was created', foreign.stderr)
            self.assertEqual('DPM\n', (state / 'calls').read_text())
            (state / 'historical-decider.json').unlink()
            (state / 'bootstrap.json').write_text(json.dumps({'userName': 'run-a', 'opener': 'opener::a'}))
            interrupted = self.provision(state)
            self.assertEqual(2, interrupted.returncode)
            self.assertEqual('DPM\n', (state / 'calls').read_text())


if __name__ == "__main__":
    unittest.main()
