#!/usr/bin/env python3
"""Exercise real runner selection with stdin-consuming transport and no live services."""
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

HERE = Path(__file__).resolve().parent


class VerdictRunnerTest(unittest.TestCase):
    def test_all_candidates_snapshotted_and_refusal_precedes_markers(self):
        runner = (HERE / 'run-demo.sh').read_text()
        for refused in (False, True):
            with self.subTest(refused=refused), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                (root / 'bootstrap.json').write_text('{}')
                (root / 'run-id.json').write_text('"run"')
                (root / 'package-gate.py').write_text('pass\n')
                rows = [dict(roundId='round/1'), dict(roundId='round/2')]
                (root / 'candidates').write_text(json.dumps(rows))
                (root / 'select-manual-round.py').write_text(
                    'from pathlib import Path\nimport sys\n'
                    'files=list(Path(sys.argv[2]).glob("*.verdict"))\n'
                    'assert len(files)==2, files\n'
                    'assert all(f.read_text()=="fixture" for f in files)\n'
                    + ('raise SystemExit(2)\n' if refused else 'print("round/1")\n'))
                functions = []
                for name in ('run_step', 'step_lock_acquire', 'step_lock_release', 'step_cleanup'):
                    match = re.search(r'(?ms)^' + name + r'\(\) \{.*?^\}\n', runner)
                    self.assertIsNotNone(match, name)
                    functions.append(match.group(0))
                harness = '''set -eu
STATE="$ROOT"; HERE="$ROOT"; RAW_DIR="$ROOT"; LEDGER_PORT=0
STEP4_LOCK=''; STEP4_CHILD=''; STEP4_UNCERTAIN=''
agent_log_summary() { :; }
compose() { received=$(cat); [ -z "$received" ] || { echo CONSUMED >> "$ROOT/stdin-consumed"; }; echo READ >> "$ROOT/reads"; printf fixture; }
render_step() {
 case "$*" in *manualRoundCandidates*)
   previous=''; for arg in "$@"; do [ "$previous" != --output-file ] || cp "$ROOT/candidates" "$arg"; previous=$arg; done ;;
 *) echo dispatch >> "$ROOT/dispatched"; return 9 ;;
 esac
}
''' + '\n'.join(functions) + '\nrun_step 3\n'
                done = subprocess.run(['sh', '-c', harness], input=b'runner-stdin-must-not-be-consumed\n', env=dict(os.environ, ROOT=str(root)), capture_output=True)
                self.assertEqual(done.returncode, 2 if refused else 9, done.stderr)
                if refused:
                    self.assertFalse((root / 'step-3.attempted').exists())
                    self.assertFalse((root / 'step-3.lock').exists())
                    self.assertFalse((root / 'dispatched').exists())
                self.assertFalse((root / 'stdin-consumed').exists())
                self.assertEqual(len((root / 'reads').read_text().splitlines()), 2 if refused else 3)
                self.assertEqual(list(root.glob('manual-verdicts-*')), [])


if __name__ == '__main__':
    unittest.main()
