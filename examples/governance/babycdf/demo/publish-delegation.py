#!/usr/bin/env python3
"""Validate ledger-checked synthetic delegation output before publication."""
import hashlib
import json
import os
from pathlib import Path
import sys
import tempfile
from datetime import datetime, timezone


def digest(identities):
    def field(value):
        return str(len(value)) + ':' + value
    payload = ''.join(field(row['party']) + field(row['handle'])
                      for row in sorted(identities, key=lambda row: row['party']))
    return hashlib.sha256(payload.encode('utf-8')).hexdigest()


def publish(state_dir):
    state_dir = Path(state_dir)
    bootstrap = json.loads((state_dir / 'bootstrap.json').read_text())
    result = json.loads((state_dir / 'delegation.json').read_text())
    rows = result['identities']
    if not isinstance(rows, list) or len(rows) != 7:
        raise ValueError('exactly seven delegated identities required')
    for row in rows:
        if any(not isinstance(row.get(key), str) or not row[key]
               or any(c.isspace() for c in row[key]) for key in ('party', 'handle')):
            raise ValueError('nonblank canonical party and handle required')
    if len({row['party'] for row in rows}) != 7 or len({row['handle'].lower() for row in rows}) != 7:
        raise ValueError('distinct delegated parties and handles required')
    if result['governor'] != bootstrap['governor'] or result['opener'] != bootstrap['opener']:
        raise ValueError('delegation governor or opener mismatch')
    if result['authorizedDelegate'] != bootstrap['opener']:
        raise ValueError('delegation delegate mismatch')
    if result['configDigest'] != digest(rows):
        raise ValueError('delegation digest mismatch')
    if len(result['consentCids']) != 7 or len(set(result['consentCids'])) != 7 or not result['authorization']:
        raise ValueError('complete collective and individual consent required')
    parse = lambda value: datetime.fromisoformat(value.replace('Z', '+00:00'))
    start, end = parse(result['validFrom']), parse(result['expiresAt'])
    if not start <= datetime.now(timezone.utc) < end:
        raise ValueError('delegation outside configured validity')
    configured = json.loads((state_dir / 'delegation-input.json').read_text())
    validity = configured['credentialValiditySeconds']
    reported = result['credentialValiditySeconds']
    if not isinstance(reported, int) or isinstance(reported, bool) or reported != validity or not isinstance(validity, int) or isinstance(validity, bool):
        raise ValueError('configured delegation validity mismatch')
    if not 3600 <= validity <= 365 * 86400 or validity % 3600:
        raise ValueError('invalid configured delegation validity')
    if (end - start).total_seconds() != validity:
        raise ValueError('delegation validity interval mismatch')
    publications = {
        'delegated-governor': result['governor'] + '\n',
        'delegated-identities.json': json.dumps({'identities': rows, 'configDigest': result['configDigest']}) + '\n',
    }
    for target, content in publications.items():
        fd, name = tempfile.mkstemp(prefix='delegation-next-', dir=state_dir)
        with os.fdopen(fd, 'w') as stream:
            stream.write(content)
        os.chmod(name, 0o644)
        os.replace(name, state_dir / target)


if __name__ == '__main__':
    publish(sys.argv[1])
