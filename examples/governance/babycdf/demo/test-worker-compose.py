#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Actual offline Compose rendering; no container lifecycle operations."""
import json
import os
from pathlib import Path
import subprocess
import unittest

HERE = Path(__file__).resolve().parent

class WorkerComposeTest(unittest.TestCase):
    def render(self, historical=False, auth=False):
        env = dict(os.environ, INTAKE_BATCH_KIND="proposals", INTAKE_BATCH_INDEX="0",
                   OPERATOR_BATCH_INDEX="1", COHORT_NAME="proposals-1-size-1-item-0")
        for key in list(env):
            if key.startswith("BABYCDF_HISTORICAL_") or key == "INTAKE_GITHUB_TOKEN_FILE":
                env.pop(key)
        if historical:
            env.update(BABYCDF_HISTORICAL_OPENING_ENABLED="true", BABYCDF_HISTORICAL_DECIDER_PARTY="decider",
                       BABYCDF_HISTORICAL_DECIDER_CREDENTIAL_CID="credential", BABYCDF_HISTORICAL_REPLAY_ENABLED="true",
                       BABYCDF_HISTORICAL_AUTHORIZATION_CID="authorization", BABYCDF_HISTORICAL_AUTHORIZED_DELEGATE="owner")
        command = ["docker", "compose", "-p", "babycdf-live", "--profile", "agents", "--profile", "batch",
                   "--profile", "historical", "-f", "compose/compose.yaml", "-f", "compose/intake-batch.yaml"]
        if auth:
            env["INTAKE_GITHUB_TOKEN_FILE"] = "/synthetic/config-only-token"
            command += ["-f", "compose/intake-auth.yaml", "-f", "compose/intake-batch-auth.yaml"]
        result = subprocess.run(command + ["config", "--format", "json"], cwd=HERE, env=env,
                                capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stderr)
        return json.loads(result.stdout)

    def test_full_and_historical_flags_remain_independent(self):
        services = self.render(historical=True)['services']
        self.assertEqual('full',services['intake-full']['environment']['INTAKE_LIFECYCLE'])
        self.assertEqual('incremental',services['intake']['environment']['INTAKE_LIFECYCLE'])
        self.assertEqual(['historical'],services['historical-attestor']['profiles'])
        self.assertNotIn('BABYCDF_HISTORICAL_REPLAY_ENABLED',services['intake-full']['environment'])

    def test_explicit_roles_and_catalogue_compatibility_aliases(self):
        services = self.render()["services"]
        for role in ("cohort-capture", "round-opener", "vote-importer", "historical-attestor"):
            self.assertEqual([role], services[role]["command"])
        for name, lifecycle in (("intake", "incremental"), ("intake-full", "full")):
            self.assertEqual(["cataloguer"], services[name]["command"])
            self.assertEqual(lifecycle, services[name]["environment"]["INTAKE_LIFECYCLE"])
            self.assertFalse(any(k.startswith("BABYCDF_HISTORICAL_") or k.startswith("INTAKE_DELEGATED_")
                                 for k in services[name]["environment"]))
        self.assertNotIn("intake-batch", services)

    def test_shared_immutable_manifest_and_independent_progress(self):
        services = self.render()["services"]
        journals = []
        manifests = []
        for role in ("cohort-capture", "round-opener", "vote-importer", "historical-attestor"):
            service = services[role]
            journal = next(v for v in service["volumes"] if v["target"] == "/journal")
            cohort = next(v for v in service["volumes"] if v["target"] == "/cohorts")
            journals.append(journal["source"])
            manifests.append(service["environment"]["COHORT_MANIFEST"])
            self.assertEqual(role in ("vote-importer", "historical-attestor"), cohort.get("read_only", False))
            self.assertEqual("cohort-manifests", cohort["source"])
            self.assertTrue(service["read_only"])
            self.assertEqual(["ALL"], service["cap_drop"])
        self.assertEqual(4, len(set(journals)))
        self.assertEqual(1, len(set(manifests)))

    def test_authority_config_is_not_union(self):
        services = self.render(historical=True)["services"]
        for role in ("intake", "intake-full", "cohort-capture", "round-opener", "historical-attestor"):
            self.assertNotIn("INTAKE_DELEGATED_IDENTITY_FILE", services[role]["environment"])
        self.assertIn("INTAKE_DELEGATED_IDENTITY_FILE", services["vote-importer"]["environment"])
        for role in ("intake", "intake-full", "cohort-capture", "round-opener", "vote-importer"):
            self.assertNotIn("BABYCDF_HISTORICAL_AUTHORIZATION_CID", services[role]["environment"])
        self.assertEqual("authorization", services["historical-attestor"]["environment"]["BABYCDF_HISTORICAL_AUTHORIZATION_CID"])
        self.assertEqual("", self.render()["services"]["historical-attestor"]["environment"]["BABYCDF_HISTORICAL_REPLAY_ENABLED"])

    def test_token_mounts_only_fetching_workers(self):
        services = self.render(auth=True)["services"]
        for name in ("resolver", "executor", "reviewer", "cohort-capture"):
            self.assertFalse(services[name].get("secrets"), name)
        for name in ("intake", "intake-full", "round-opener", "vote-importer", "historical-attestor"):
            self.assertEqual("intake_github_token", services[name]["secrets"][0]["source"])

if __name__ == "__main__":
    unittest.main()
