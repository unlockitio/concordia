#!/usr/bin/env python3
"""Select only a fresh Intake-observed no-vote round; never access GitHub."""
import argparse
import datetime as dt
import hashlib
import json
from pathlib import Path
import sys


CAPTURE_BUDGET_MILLIS = 130000
"""One voteCapture's own sequential transport deadlines, from SourceEvidenceCollector:
10 s for the issue object plus 60 s each for the comments and events arrays."""


def cycle_bound(interval, rounds):
    if not 1 <= interval <= 3600000 or not 1 <= rounds <= 50:
        raise ValueError('invalid bounded Intake cadence')
    return min(3600000, interval + rounds * CAPTURE_BUDGET_MILLIS)


def timestamp(value):
    import re
    value = re.sub(r'(\.\d{6})\d+(?=Z|[+-]\d\d:\d\d$)', r'\1', value)
    return dt.datetime.fromisoformat(value.replace('Z', '+00:00'))


def select(candidates, journal, step, selector, now, max_age, identity=None):
    if not 1 <= max_age <= 3600000:
        raise ValueError('maximum age must be 1..3600000 milliseconds')
    eligible = []
    for candidate in candidates:
        if candidate['reason'] != 'ELIGIBLE':
            continue
        round_id = candidate['roundId']
        name = 'babycdf-no-vote-v1-' + hashlib.sha256(round_id.encode()).hexdigest() + '.verdict'
        try:
            path = journal / name
            if path.is_symlink() or path.stat().st_size > 1000000:
                continue
            verdict = json.loads(path.read_bytes())
            if not isinstance(verdict, list) or len(verdict) != 9:
                continue
            schema, bound, repo, number, kind, url, digest, comment, observed = verdict
            at = timestamp(observed)
            if identity is not None and hashlib.sha256(path.read_bytes()).hexdigest() != identity:
                continue
            if (schema != 'babycdf-no-vote-verdict/v1' or bound != round_id
                    or url != candidate['subjectUrl'] or kind != ('proposal' if step == 3 else 'milestone')
                    or not isinstance(digest, str) or len(digest) != 64
                    or any(c not in '0123456789abcdef' for c in digest)
                    or not isinstance(comment, int) or comment <= 0
                    or not isinstance(number, int) or number <= 0
                    or url != 'https://github.com/' + repo + ('/pull/' if kind == 'proposal' else '/issues/') + str(number)
                    or not 0 <= (now - at).total_seconds() * 1000 < max_age):
                continue
            eligible.append(candidate)
        except (OSError, ValueError, TypeError, KeyError, OverflowError):
            continue
    selected = [c for c in eligible if not selector or selector in (c['roundId'], c['roundId'].split('/')[-1])]
    if len(selected) != 1:
        lines = ['No eligible round.' if not selected else 'Several eligible rounds; an explicit selector is required.']
        for candidate in candidates:
            lines.append('round {roundId}; subject {subjectUrl}; closesAt {closesAt}; reason {reason}'.format(**candidate))
        for candidate in eligible:
            lines.append('./run-demo.sh step ' + str(step) + ' ' + candidate['roundId'])
        lines.append('Missing, stale or uncertain Intake evidence is NOT eligible. Nothing submitted; no marker written.')
        raise ValueError('\n'.join(lines))
    return selected[0]['roundId']


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('candidates', type=Path)
    parser.add_argument('journal', type=Path)
    parser.add_argument('step', type=int, choices=(3, 4))
    parser.add_argument('--selector', default='')
    parser.add_argument('--max-age-millis', type=int)
    parser.add_argument('--interval-millis', type=int, default=1000)
    parser.add_argument('--identity')
    args = parser.parse_args()
    try:
        candidates = json.loads(args.candidates.read_bytes())
        max_age = args.max_age_millis if args.max_age_millis is not None else cycle_bound(args.interval_millis, max(1, len(candidates)))
        print(select(candidates, args.journal, args.step, args.selector,
                     dt.datetime.now(dt.timezone.utc), max_age, args.identity))
    except (ValueError, OSError, TypeError, KeyError) as error:
        print('Refused step ' + str(args.step) + ': ' + str(error), file=sys.stderr)
        return 2
    return 0


if __name__ == '__main__':
    sys.exit(main())
