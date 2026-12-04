#!/usr/bin/env python3
"""Validate demo-owned Docker names using config only; never contact the ledger.

Requires the pinned CIPS export to have been prepared already. Does not prepare
exports, create containers/networks, write state, or clean up directories.
"""
import json
import os
from pathlib import Path
import subprocess

compose = Path(__file__).resolve().parent / "compose" / "compose.yaml"
environment = os.environ.copy()
for key in ("INTAKE_DISCOVERY_MODE", "INTAKE_SOURCE_INTERVAL_MILLIS", "INTAKE_GITHUB_TOKEN_FILE", "LLM_API_KEY_FILE", "BABYCDF_LLM_ENABLED"):
    environment.pop(key, None)
def config(env, auth=False, llm=False):
    command = ["docker", "compose", "--profile", "agents", "-f", str(compose)]
    if auth:
        command += ['-f', str(compose.parent / 'intake-auth.yaml'), '-f', str(compose.parent / 'agents-github-auth.yaml')]
    if llm:
        command += ['-f', str(compose.parent / 'llm-auth.yaml')]
    return json.loads(subprocess.check_output(
        command + ["config", "--format", "json"], text=True, env=env))
reader = json.loads(subprocess.check_output(
    ['docker', 'compose', '-f', str(compose.parent / 'journal-reader.yaml'), 'config', '--format', 'json'],
    text=True, env=dict(environment, BABYCDF_JOURNAL_IMAGE='sha256:' + 'a' * 64)))
service = reader['services']['journal-reader']
assert set(reader['services']) == {'journal-reader'}
assert service['image'] == 'sha256:' + 'a' * 64
assert service['user'] == '65532:65532'
assert service['network_mode'] == 'none' and service['read_only'] is True
assert not service.get('depends_on') and not service.get('networks') and not service.get('build')
assert service['entrypoint'] == ['sh']
mount = service['volumes'][0]
assert mount['target'] == '/journal' and mount['read_only'] is True
assert mount['volume']['nocopy'] is True
assert reader['volumes']['intake-journal']['external'] is True
assert reader['volumes']['intake-journal']['name'] == 'babycdf-live_intake-journal'
model = config(environment)
budget_model = config(dict(environment, BABYCDF_LLM_MAX_ASSESSMENTS='6'))
for agent in ('reviewer',):
    assert budget_model['services'][agent]['environment']['BABYCDF_LLM_MAX_ASSESSMENTS'] == '6'
for other in ('intake','canton'):
    assert 'BABYCDF_LLM_MAX_ASSESSMENTS' not in budget_model['services'][other].get('environment', {})
mode_model = config(dict(environment, AGENT_EVIDENCE_MODE='offline'))
for agent in ('reviewer',):
    assert mode_model['services'][agent]['environment']['AGENT_EVIDENCE_MODE'] == 'offline'
for other in ('intake', 'canton'):
    assert 'AGENT_EVIDENCE_MODE' not in mode_model['services'][other].get('environment', {})

assert model["name"] == "babycdf-live", model["name"]
ports=model['services']['canton']['ports']
assert {(p['target'],str(p['published']),p['host_ip']) for p in ports} == {(6865,'41000','127.0.0.1'),(7575,'41001','127.0.0.1')}
http_override=config(dict(environment,LEDGER_HTTP_PORT='42001'))
assert any(p['target']==7575 and str(p['published'])=='42001' and p['host_ip']=='127.0.0.1' for p in http_override['services']['canton']['ports'])
assert set(model["services"]) == {"canton", "reviewer", "intake-full", "intake", "resolver", "executor"}
assert set(model["networks"]) == {"canton"}, model["networks"]
assert model["networks"]["canton"]["name"] == "babycdf-live_canton"
assert set(model["services"]["canton"]["networks"]) == {"canton"}
for name, service in model["services"].items():
    assert "credential" not in name
    assert "container_name" not in service, service.get("container_name")
    assert "credential" not in service.get("hostname", "")
    for network, attachment in service.get("networks", {}).items():
        assert "credential" not in network
        for alias in (attachment or {}).get("aliases", []):
            assert "credential" not in alias, alias
for agent in ("reviewer", "intake", "resolver", "executor"):
    assert model["services"][agent]["network_mode"] == "service:canton"
assert model['services']['intake']['environment']['INTAKE_DISCOVERY_MODE'] == 'live'
assert model['services']['intake']['environment']['INTAKE_SOURCE_INTERVAL_MILLIS'] == '30000'
assert model['services']['intake']['environment']['INTAKE_VOTING_WINDOW'] == '21d'
fixture_environment = dict(environment, INTAKE_DISCOVERY_MODE='fixture', INTAKE_SOURCE_INTERVAL_MILLIS='60000', INTAKE_VOTING_WINDOW='2h')
fixture = config(fixture_environment)
assert fixture['services']['intake']['environment']['INTAKE_DISCOVERY_MODE'] == 'live'
assert fixture['services']['intake']['environment']['INTAKE_SOURCE_INTERVAL_MILLIS'] == '60000'
assert fixture['services']['intake']['environment']['INTAKE_VOTING_WINDOW'] == '2h'
for agent in ('reviewer', 'intake', 'resolver', 'executor'):
    service = model['services'][agent]
    assert service['read_only'] is True
    assert service['restart'] == 'no'
    assert 'ALL' in service['cap_drop']
    assert 'no-new-privileges:true' in service['security_opt']
assert not any(key.startswith(('LLM_', 'BABYCDF_LLM')) for key in model['services']['intake']['environment'])
journal = [v for v in model['services']['intake']['volumes'] if v['target'] == '/journal']
assert len(journal) == 1 and journal[0]['type'] == 'volume'
assert model['volumes'][journal[0]['source']]['name'] == 'babycdf-live_intake-journal'
# Synthetic path only: config validation neither reads a credential nor starts services.
import tempfile
with tempfile.TemporaryDirectory() as tmp:
    synthetic = Path(tmp) / 'synthetic-secret'
    synthetic.write_text('synthetic-config-only-not-a-credential\n')
    authenticated = config(dict(environment, INTAKE_GITHUB_TOKEN_FILE=str(synthetic)), auth=True)
    intake = authenticated['services']['intake']
    assert intake['environment']['INTAKE_GITHUB_TOKEN_FILE'] == '/run/secrets/intake_github_token'
    assert len(intake['secrets']) == 1
    assert intake['secrets'][0]['source'] == 'intake_github_token'
    assert intake['secrets'][0]['target'] == '/run/secrets/intake_github_token'
    assert authenticated['secrets']['intake_github_token']['file'] == str(synthetic)
    for agent in ('reviewer',):
        assert authenticated['services'][agent]['secrets'][0]['source'] == 'intake_github_token'
        assert authenticated['services'][agent]['environment']['INTAKE_GITHUB_TOKEN_FILE'] == '/run/secrets/intake_github_token'
    assert not authenticated['services']['canton'].get('secrets')
    llm_model = config(dict(environment, BABYCDF_LLM_ENABLED='1',
                            LLM_API_KEY_FILE=str(synthetic)), llm=True)
    for agent in ('reviewer',):
        service = llm_model['services'][agent]
        assert service['environment']['LLM_API_KEY_FILE'] == '/run/secrets/llm_api_key'
        assert service['secrets'] == [{'source': 'llm_api_key', 'target': '/run/secrets/llm_api_key'}]
    for agent in ('intake', 'canton'):
        assert not llm_model['services'][agent].get('secrets')
        assert 'LLM_API_KEY_FILE' not in llm_model['services'][agent].get('environment', {})
    assert llm_model['secrets']['llm_api_key']['file'] == str(synthetic)
    combined = config(dict(environment, INTAKE_GITHUB_TOKEN_FILE=str(synthetic), LLM_API_KEY_FILE=str(synthetic), BABYCDF_LLM_ENABLED='1'), auth=True, llm=True)
    for variant in (model, fixture, budget_model, mode_model, authenticated, llm_model, combined):
        assert set(variant['services']) == {'canton','intake-full','intake','reviewer','resolver','executor'}
for role in ('resolver', 'executor'):
    service = model['services'][role]
    assert service['command'] == [role]
    assert service['healthcheck']['test'] == ['CMD', 'sh', '/app/entrypoint.sh', role + '-health']
    journal = [v for v in service['volumes'] if v['target'] == '/journal']
    assert len(journal) == 1 and model['volumes'][journal[0]['source']]['name'] == 'babycdf-live_' + role + '-journal'
    for variant in (model, authenticated, llm_model, combined):
        configured = variant['services'][role]
        assert not configured.get('secrets')
        assert not any(key.startswith(('LLM_', 'BABYCDF_LLM', 'INTAKE_GITHUB')) for key in configured.get('environment', {}))
for role, lifecycle in (('intake-full', 'full'), ('intake', 'incremental')):
    configured = model['services'][role]
    assert configured['command'] == ['intake']
    assert configured['restart'] == 'no'
    assert configured['environment']['INTAKE_LIFECYCLE'] == lifecycle
    assert configured['environment']['INTAKE_DISCOVERY_MODE'] == 'live'
    assert configured['environment']['INTAKE_DELEGATED_IDENTITY_FILE'] == '/state/delegated-identities.json'
    assert configured['environment']['INTAKE_GOVERNOR_CID_FILE'] == '/state/delegated-governor'
    assert any(v['target'] == '/state' and v['read_only'] for v in configured['volumes'])
    assert not configured.get('secrets')
    assert authenticated['services'][role]['secrets'] == authenticated['services']['intake']['secrets']
for side_by_side, other in (('reviewer', 'intake'), ('intake', 'reviewer')):
    assert other not in (model['services'][side_by_side].get('depends_on') or {})
assert model['services']['intake-full']['build'] == model['services']['intake']['build']
assert model['services']['intake-full']['volumes'] == model['services']['intake']['volumes']
print("Compose lifecycle wiring, separate journals and secret isolation passed")

# Integrated startup has exactly the existing two processes; source rounds add no voter.
entrypoint=(Path(__file__).resolve().parent/'compose/agents/entrypoint.sh').read_text()
assert 'Intake --integrated-demo' in entrypoint
assert "EVIDENCE_FLAGS='--integrated-agenda'" in entrypoint
assert 'Intake --offline-fixture' not in entrypoint
assert set(model['services']) == {'canton','intake-full','intake','reviewer','resolver','executor'}
