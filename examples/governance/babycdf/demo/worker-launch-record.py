#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
import hashlib
import json
import os
from pathlib import Path
import sys

KEYS = ('INTAKE_BATCH_KIND', 'INTAKE_BATCH_INDEX', 'INTAKE_BATCH_SIZE',
        'OPERATOR_BATCH_INDEX', 'COHORT_NAME', 'WORKER_MODE')
DEFAULTS = dict(zip(KEYS, ('proposals', '0', '1', 'independent', 'independent', 'watch')))
ROLES = ('resolver', 'executor', 'reviewer', 'vote-importer', 'historical-attestor')
CONSUMERS = ('vote-importer', 'historical-attestor')
RUNTIME = {
    'resolver': {'SERVICE_POLL_ATTEMPTS': '86400', 'SERVICE_POLL_MILLIS': '1000'},
    'executor': {'SERVICE_POLL_ATTEMPTS': '86400', 'SERVICE_POLL_MILLIS': '1000'},
    'reviewer': {'AGENT_INTERVAL': '10', 'DEMO_AGENT_VERBOSE': '', 'AGENT_EVIDENCE_MODE': '',
                 'BABYCDF_LLM_ENABLED': '0', 'BABYCDF_LLM_MAX_ASSESSMENTS': '', 'LLM_BASE_URL': '',
                 'LLM_MODEL': '', 'LLM_API_KEY': ''},
}
for consumer in CONSUMERS:
    RUNTIME[consumer] = {'INTAKE_SOURCE_INTERVAL_MILLIS': '30000', 'INTAKE_VOTING_WINDOW': '21d',
                         'INTAKE_POLL_ATTEMPTS': '86400', 'INTAKE_POLL_MILLIS': '1000'}
PRESENCE_ONLY = {'LLM_API_KEY'}
SECRETS = {'intake_github_token': ('INTAKE_GITHUB_TOKEN_FILE',),
           'llm_api_key': ('BABYCDF_LLM_ENABLED', 'LLM_API_KEY_FILE')}

operation, state, role = sys.argv[1:4]
container = sys.argv[4] if len(sys.argv) > 4 else ''
if role not in ROLES:
    raise SystemExit('no launch record for role ' + role)
state = Path(state)
record = state / ('worker-launch-' + role + '.json')


def regular(path):
    return path.is_file() and not path.is_symlink()


if not regular(state / 'bootstrap.json'):
    raise SystemExit('Refused: no bootstrap.json for the current network; run up first.')
bootstrap_bytes = (state / 'bootstrap.json').read_bytes()
run_id = json.loads(bootstrap_bytes).get('userName')
if not isinstance(run_id, str) or not run_id:
    raise SystemExit('Refused: bootstrap.json has no demoRunId (userName).')
bootstrap_identity = hashlib.sha256(bootstrap_bytes).hexdigest()


def fingerprint(key, value):
    if key in PRESENCE_ONLY:
        return 'set' if value else 'empty'
    return hashlib.sha256(value.encode()).hexdigest()


def environment_value(key):
    return os.environ.get(key, RUNTIME[role][key])


def secret_available(name):
    if name == 'llm_api_key':
        return os.environ.get('BABYCDF_LLM_ENABLED') == '1' and bool(os.environ.get('LLM_API_KEY_FILE'))
    return bool(os.environ.get('INTAKE_GITHUB_TOKEN_FILE'))


def overlays(github_overlay):
    names = ['compose.yaml']
    token = bool(os.environ.get('INTAKE_GITHUB_TOKEN_FILE'))
    if role in CONSUMERS:
        names.append('intake-batch.yaml')
        if token:
            names.append('intake-batch-auth.yaml')
        return names
    if os.environ.get('BABYCDF_LLM_ENABLED') == '1' and os.environ.get('LLM_API_KEY_FILE'):
        names.append('llm-auth.yaml')
    if token:
        names.append('intake-auth.yaml')
    if github_overlay:
        names.append('agents-github-auth.yaml')
    return names


def refuse(message):
    raise SystemExit('Refused: ' + message + ' Nothing was stopped or started.')


if operation == 'check':
    if record.is_symlink() or (record.exists() and not record.is_file()):
        refuse('launch record for ' + role + ' is not a regular file.')
    values = dict(DEFAULTS)
    stored = None
    if record.exists():
        stored = json.loads(record.read_text(encoding='utf-8'))
        if not isinstance(stored, dict) or stored.get('bootstrapIdentity') != bootstrap_identity:
            refuse('the ' + role + ' launch record belongs to another bootstrap (recorded demoRunId %r, current %r). '
                   'Run down then up for a fresh network.'
                   % (stored.get('demoRunId') if isinstance(stored, dict) else None, run_id))
        for key in KEYS:
            value = stored.get(key)
            if not isinstance(value, str) or not value or any(c.isspace() for c in value):
                refuse('launch record for ' + role + ' has an invalid ' + key + '.')
            values[key] = value
    if container:
        try:
            details = json.loads(sys.stdin.read())[0]
        except (ValueError, IndexError, KeyError):
            refuse('cannot read the running ' + role + ' container configuration.')
        required = sorted({m.get('Destination', '')[len('/run/secrets/'):] for m in details.get('Mounts') or []
                           if m.get('Destination', '').startswith('/run/secrets/')})
        current = {}
        for item in details.get('Config', {}).get('Env') or []:
            key, _, value = item.partition('=')
            current[key] = value
        expected = {key: fingerprint(key, current[key]) for key in RUNTIME[role] if key in current}
        source = 'running'
    elif stored is not None:
        required = sorted(stored.get('secrets') or [])
        expected = dict(stored.get('runtime') or {})
        source = 'recorded'
    else:
        required, expected, source = [], {}, None
    for name in required:
        variables = SECRETS.get(name)
        if variables is None:
            refuse('the %s %s mounts secret %s, which this command cannot reproduce.' % (source, role, name))
        if not secret_available(name):
            refuse('the %s %s mounts secret %s; export %s to keep it.' % (source, role, name, ' and '.join(
                v + ('=1' if v == 'BABYCDF_LLM_ENABLED' else '') for v in variables)))
    for key, wanted in sorted(expected.items()):
        if key in RUNTIME[role] and fingerprint(key, environment_value(key)) != wanted:
            refuse('%s differs from the %s %s; export %s with the value it was launched with.' % (key, source, role, key))
    github_overlay = role == 'reviewer' and bool(os.environ.get('INTAKE_GITHUB_TOKEN_FILE'))
    print('Effective overlays for ' + role + ': ' + ' '.join(overlays(github_overlay)), file=sys.stderr)
    for key in KEYS:
        print(key + '=' + values[key])
    print('WR_GITHUB_OVERLAY=' + ('1' if github_overlay else '0'))
elif operation == 'write':
    github_overlay = os.environ.get('WR_GITHUB_OVERLAY') == '1'
    values = {key: os.environ.get(key) or DEFAULTS[key] for key in KEYS}
    secrets = []
    if role in CONSUMERS or github_overlay:
        if os.environ.get('INTAKE_GITHUB_TOKEN_FILE'):
            secrets.append('intake_github_token')
    if role == 'reviewer' and secret_available('llm_api_key'):
        secrets.append('llm_api_key')
    values.update(demoRunId=run_id, bootstrapIdentity=bootstrap_identity, role=role, secrets=secrets,
                  overlays=overlays(github_overlay),
                  runtime={key: fingerprint(key, environment_value(key)) for key in RUNTIME[role]})
    temporary = record.with_name(record.name + '.next')
    temporary.write_text(json.dumps(values, sort_keys=True) + '\n', encoding='utf-8')
    os.replace(temporary, record)
else:
    raise SystemExit('unknown launch record operation ' + operation)
