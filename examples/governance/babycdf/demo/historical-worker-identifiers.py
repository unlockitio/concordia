#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
import json
from pathlib import Path
import sys

state = Path(sys.argv[1])
def load(name):
    path = state / name
    if path.is_symlink() or not path.is_file():
        raise SystemExit('missing regular historical state artifact: ' + name)
    value = json.loads(path.read_text(encoding='utf-8'))
    if not isinstance(value, dict):
        raise SystemExit('historical state artifact must be an object: ' + name)
    return value

bootstrap = load('bootstrap.json')
value = load('historical-decider.json')
if 'historicalBound' in value:
    raise SystemExit('unsupported legacy bound-bearing authority artifact; revised authority requires fresh bootstrap; old deployed contracts require a separately authorized transition')
opener = bootstrap.get('opener')
expected = {'opener': opener, 'electorateSize': 7, 'permanentSize': 5,
            'alternateSize': 2, 'deciderInElectorate': False,
            'deciderVotingRights': 0, 'electorateVotingRights': 7,
            'deciderGithubId': 51727488}
for key, wanted in expected.items():
    actual = value.get(key)
    if type(actual) is not type(wanted) or actual != wanted:
        raise SystemExit('historical provisioning invariant mismatch: ' + key)
keys = ('deciderParty', 'credentialCid', 'authorizationCid', 'authorizedDelegate')
ids = [value.get(key) for key in keys]
if any(not isinstance(item, str) or not item or any(c.isspace() for c in item) for item in ids):
    raise SystemExit('historical identifiers must be nonblank')
if not isinstance(opener, str) or not opener or ids[0] == opener or ids[3] != opener:
    raise SystemExit('historical opener or delegate mismatch')
print('\n'.join(ids))
