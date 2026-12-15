#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Offline deployment-boundary regression tests; never starts Docker or a JVM."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

HERE = Path(__file__).resolve().parent
ENTRYPOINT = HERE / "compose/agents/entrypoint.sh"
PACKAGE = "a" * 64


class WorkerEntrypointTest(unittest.TestCase):
    def setUp(self):
        root = Path(os.environ["BABYCDF_BUILD_ROOT"]).resolve(strict=True)
        self.temp = tempfile.TemporaryDirectory(prefix="worker-wiring-", dir=root)
        self.addCleanup(self.temp.cleanup)
        self.directory = Path(self.temp.name)
        (self.directory / "journal").mkdir()
        (self.directory / "manifest").write_text("synthetic; Java validates manifest contents\n")
        (self.directory / "package").write_text(PACKAGE + "\n")
        (self.directory / "readback").write_text(f"41000 owner {PACKAGE} governor demo-intake\n")
        (self.directory / "java").write_text('#!/bin/sh\nprintf "%s\\n" "$@" > "$ARGS_FILE"\n')
        (self.directory / "java").chmod(0o700)
        self.environment = dict(os.environ, PATH=str(self.directory) + os.pathsep + os.environ["PATH"],
            ARGS_FILE=str(self.directory / "args"), READBACK_FILE=str(self.directory / "readback"),
            INTAKE_PACKAGE_FILE=str(self.directory / "package"),
            INTAKE_JOURNAL=str(self.directory / "journal"),
            WORKER_JOURNAL=str(self.directory / "journal"),
            COHORT_MANIFEST=str(self.directory / "manifest"), INTAKE_BATCH_KIND="proposals",
            INTAKE_BATCH_INDEX="0", INTAKE_BATCH_SIZE="50", COHORT_FILTER_SCOPE="ALL",
            INTAKE_DISCOVERY_MODE="live", INTAKE_LIFECYCLE="full")

    def invoke(self, role):
        result = subprocess.run(["sh", str(ENTRYPOINT), role], env=self.environment,
                                text=True, capture_output=True)
        args = self.directory / "args"
        return result, args.read_text().splitlines() if args.exists() else []

    def test_capture_and_status_dispatch(self):
        for operation in ('capture','status'):
            with self.subTest(operation=operation):
                result, args = self.invoke('cohort-'+operation)
                self.assertNotEqual(0, result.returncode)
                self.assertNotIn('org.concordia.babycdf.CatalogueCohortCli', args)

    def test_explicit_cataloguer_dispatch(self):
        result, args = self.invoke("cataloguer")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["--worker-role", "cataloguer", "--integrated-demo"],
                         args[args.index("org.concordia.babycdf.Intake") + 1:][:3])

    def test_consumers_discover_rounds_without_manifest(self):
        self.environment["COHORT_MANIFEST"] = str(self.directory / "missing")
        for role in ("vote-importer", "historical-attestor"):
            for mode in ("run-once", "watch"):
                with self.subTest(role=role, mode=mode):
                    self.environment["WORKER_MODE"] = mode
                    result, args = self.invoke(role)
                    self.assertEqual(0, result.returncode, result.stderr)
                    actual = args[args.index("org.concordia.babycdf.Intake") + 1:]
                    self.assertEqual(["--worker-role", role, "--rounds", "6865", "owner",
                        PACKAGE, PACKAGE, "governor", "demo-intake",
                        str(self.directory / "journal"), mode], actual)

    def test_opener_dispatches_finite_selection(self):
        self.environment.update(OPENER_SELECTION="explicit", OPENER_LIMIT="range", OPENER_BATCH="2", OPENER_SIZE="50")
        result, args = self.invoke("round-opener")
        self.assertEqual(0, result.returncode, result.stderr)
        actual = args[args.index("org.concordia.babycdf.Intake") + 1:]
        self.assertEqual(["--worker-role", "round-opener", "--ledger", "6865", "owner",
            PACKAGE, PACKAGE, "governor", "demo-intake", str(self.directory / "journal"),
            "proposals", "--batch", "2", "--size", "50"], actual)

    def test_legacy_intake_refuses_with_migration_guidance(self):
        result, args = self.invoke("intake")
        self.assertEqual(2, result.returncode)
        self.assertIn("cataloguer", result.stderr)
        self.assertFalse(args)

    def test_missing_selection_rejected_before_java(self):
        self.environment.pop("OPENER_SELECTION", None)
        result, args = self.invoke("round-opener")
        self.assertEqual(2, result.returncode)
        self.assertIn("explicit ledger opening selection required", result.stderr)
        self.assertFalse(args)

    def test_valid_selection_ignores_nonexistent_manifest(self):
        self.environment.update(OPENER_SELECTION="explicit", OPENER_LIMIT="range",
            OPENER_BATCH="2", OPENER_SIZE="50", COHORT_MANIFEST=str(self.directory / "missing"))
        self.assertFalse(Path(self.environment["COHORT_MANIFEST"]).exists())
        result, args = self.invoke("round-opener")
        self.assertEqual(0, result.returncode, result.stderr)
        actual = args[args.index("org.concordia.babycdf.Intake") + 1:]
        self.assertEqual(["--worker-role", "round-opener", "--ledger", "6865", "owner",
            PACKAGE, PACKAGE, "governor", "demo-intake", str(self.directory / "journal"),
            "proposals", "--batch", "2", "--size", "50"], actual)

    def test_unknown_role_rejected_before_java(self):
        result, args = self.invoke("all-workers")
        self.assertEqual(2, result.returncode)
        self.assertFalse(args)


if __name__ == "__main__":
    unittest.main()
