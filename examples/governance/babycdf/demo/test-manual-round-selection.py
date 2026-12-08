#!/usr/bin/env python3
import datetime as dt
import hashlib
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest

spec = importlib.util.spec_from_file_location('selection', Path(__file__).with_name('select-manual-round.py'))
selection = importlib.util.module_from_spec(spec)
spec.loader.exec_module(selection)


class SelectionTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.journal = Path(self.temp.name)
        self.now = dt.datetime(2026, 12, 2, tzinfo=dt.timezone.utc)

    def candidate(self, number, step=3, age=0, reason='ELIGIBLE'):
        kind = 'proposal' if step == 3 else 'milestone'
        url = 'https://github.com/example/repo/' + ('pull/' if step == 3 else 'issues/') + str(number)
        round_id = url + '/9001'
        row = dict(roundId=round_id, subjectUrl=url, closesAt='2026-12-03T00:00:00Z', reason=reason)
        verdict = ['babycdf-no-vote-verdict/v1', round_id, 'example/repo', number, kind, url,
                   'a' * 64, 9001, (self.now - dt.timedelta(milliseconds=age)).isoformat()]
        path = self.journal / ('babycdf-no-vote-v1-' + hashlib.sha256(round_id.encode()).hexdigest() + '.verdict')
        path.write_text(json.dumps(verdict))
        return row, path

    def test_full_cycle_age_identity_and_fractional_timestamps(self):
        row, path = self.candidate(817, age=2000)
        bound = selection.cycle_bound(1000, 1)
        identity = hashlib.sha256(path.read_bytes()).hexdigest()
        self.assertEqual(selection.select([row], self.journal, 3, '', self.now, bound, identity), row['roundId'])
        verdict = json.loads(path.read_text())
        for suffix in ('Z', '.123Z', '.123456Z', '.123456789Z'):
            verdict[8] = '2026-12-01T23:59:58' + suffix
            path.write_text(json.dumps(verdict))
            self.assertEqual(selection.select([row], self.journal, 3, '', self.now, bound), row['roundId'])
        with self.assertRaises(ValueError):
            selection.select([row], self.journal, 3, '', self.now, bound, identity)

    def test_one_non_curated_proposal_and_milestone(self):
        for step in (3, 4):
            row, _ = self.candidate(817 + step, step)
            self.assertEqual(selection.select([row], self.journal, step, '', self.now, 1000), row['roundId'])

    def test_multiple_list_urls_closes_and_exact_selector(self):
        first, _ = self.candidate(817)
        second, _ = self.candidate(818)
        with self.assertRaises(ValueError) as failure:
            selection.select([first, second], self.journal, 3, '', self.now, 1000)
        for row in (first, second):
            self.assertIn(row['subjectUrl'], str(failure.exception))
            self.assertIn(row['closesAt'], str(failure.exception))
            self.assertIn('./run-demo.sh step 3 ' + row['roundId'], str(failure.exception))
        self.assertEqual(selection.select([first, second], self.journal, 3, second['roundId'], self.now, 1000), second['roundId'])

    def test_missing_stale_uncertain_closed_and_resolved_excluded(self):
        for mode in ('missing', 'stale', 'uncertain', 'closed', 'resolved', 'receipt'):
            row, path = self.candidate(817, age=1000 if mode == 'stale' else 0,
                                       reason=mode if mode in ('closed', 'resolved', 'receipt') else 'ELIGIBLE')
            if mode == 'missing':
                path.unlink()
            if mode == 'uncertain':
                path.write_text('null')
            with self.assertRaises(ValueError):
                selection.select([row], self.journal, 3, '', self.now, 1000)


if __name__ == '__main__':
    unittest.main()
