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
def batch_command(profiles=('batch',), auth=False):
    command = ["docker", "compose"]
    for profile in profiles:
        command += ["--profile", profile]
    command += ["-f", str(compose), "-f", str(compose.parent / 'intake-batch.yaml')]
    if auth:
        command += ["-f", str(compose.parent / 'intake-batch-auth.yaml')]
    return command
def batch_config(env, profiles=('batch',), auth=False):
    env = dict(env, COHORT_NAME=env.get('INTAKE_BATCH_KIND','proposals')+'-'+env.get('INTAKE_BATCH_INDEX','1'),
               OPERATOR_BATCH_INDEX=env.get('INTAKE_BATCH_INDEX','1'))
    return json.loads(subprocess.check_output(
        batch_command(profiles, auth) + ["config", "--format", "json"], text=True, env=env))
def batch_refusal(env, auth=False):
    """Config must FAIL, and say which variable is missing, without starting anything."""
    done = subprocess.run(batch_command(auth=auth) + ["config"], text=True,
                          capture_output=True, env=env)
    assert done.returncode != 0, done.stdout
    return done.stderr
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
    # Batch credentials: the same validated host file secret, never an inlined value.
    secret_text = synthetic.read_text().strip()
    authenticated_batch = batch_config(dict(environment, INTAKE_BATCH_KIND='proposals',
                                            INTAKE_BATCH_INDEX='2',
                                            INTAKE_GITHUB_TOKEN_FILE=str(synthetic)), auth=True)
    batch_authenticated = authenticated_batch['services']['round-opener']
    assert batch_authenticated['environment']['INTAKE_GITHUB_TOKEN_FILE'] == '/run/secrets/intake_github_token'
    assert batch_authenticated['secrets'] == [{'source': 'intake_github_token',
                                               'target': '/run/secrets/intake_github_token'}]
    assert authenticated_batch['secrets']['intake_github_token']['file'] == str(synthetic)
    assert secret_text not in json.dumps(authenticated_batch)
    assert secret_text not in (compose.parent / 'intake-batch.yaml').read_text()
    assert secret_text not in (compose.parent / 'intake-batch-auth.yaml').read_text()
    # The batch auth overlay must never be needed by, or leak into, a non-batch command.
    assert 'intake-batch' not in config(dict(environment, INTAKE_GITHUB_TOKEN_FILE=str(synthetic)), auth=True)['services']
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
    assert configured['command'] == ['cataloguer']
    assert configured['restart'] == 'no'
    assert configured['environment']['INTAKE_LIFECYCLE'] == lifecycle
    assert configured['environment']['INTAKE_DISCOVERY_MODE'] == 'live'
    assert 'INTAKE_DELEGATED_IDENTITY_FILE' not in configured['environment']
    assert 'INTAKE_GOVERNOR_CID_FILE' not in configured['environment']
    assert any(v['target'] == '/state' and v['read_only'] for v in configured['volumes'])
    assert not configured.get('secrets')
    assert authenticated['services'][role]['secrets'] == authenticated['services']['intake']['secrets']
for side_by_side, other in (('reviewer', 'intake'), ('intake', 'reviewer')):
    assert other not in (model['services'][side_by_side].get('depends_on') or {})
assert model['services']['intake-full']['build'] == model['services']['intake']['build']
assert model['services']['intake-full']['volumes'] == model['services']['intake']['volumes']
assert model['services']['intake']['environment']['INTAKE_INCREMENTAL_ADMIT'] == 'new'
for variant in (model, fixture, budget_model, mode_model):
    assert variant['services']['intake']['environment']['INTAKE_INCREMENTAL_ADMIT'] == 'new'
# A batch run is a separate container behind its own profile: never in a default
# `up`, never in the agents bring-up, and it must not require the batch variables
# of anybody who is not running a batch.
batch_environment = dict(environment)
for key in ('INTAKE_BATCH_KIND', 'INTAKE_BATCH_INDEX', 'INTAKE_BATCH_SIZE'):
    batch_environment.pop(key, None)
# The batch service is absent from the base project entirely: a demo that never
# runs a batch neither selects it nor has to supply its variables.
assert 'intake-batch' not in model['services']
assert 'intake-batch' not in (compose).read_text()
# Even with the overlay explicitly loaded AND the variables supplied, the service
# stays out of a default `up` and out of the agents bring-up; only --profile batch
# selects it.
selected = dict(batch_environment, INTAKE_BATCH_KIND='proposals', INTAKE_BATCH_INDEX='2',
                OPERATOR_BATCH_INDEX='2', COHORT_NAME='proposals-2')
def services(profiles=()):
    command = ['docker', 'compose']
    for profile in profiles:
        command += ['--profile', profile]
    command += ['-f', str(compose), '-f', str(compose.parent / 'intake-batch.yaml'),
                'config', '--services']
    return set(subprocess.check_output(command, text=True, env=selected).split())
default_up = services()
assert 'intake-batch' not in default_up, default_up
agents_only = services(('agents',))
assert 'intake-batch' not in agents_only, agents_only
assert agents_only == {'intake', 'intake-full', 'reviewer', 'resolver', 'executor', 'canton'}
assert {'cohort-capture','cohort-status','round-opener','vote-importer'} <= services(('batch',))
assert 'intake-batch' not in services(('batch',))
# Required kind and index: a missing OR EMPTY one fails at config time, naming the
# variable. Empty is checked separately because `${VAR:-default}` would still
# satisfy a missing-variable check while silently inventing a chunk.
for missing, present in (('INTAKE_BATCH_KIND', {'INTAKE_BATCH_INDEX': '2'}),
                         ('INTAKE_BATCH_INDEX', {'INTAKE_BATCH_KIND': 'proposals'})):
    for supplied in ({}, {missing: ''}):
        message = batch_refusal(dict(batch_environment, **present, **supplied))
        assert missing in message, (missing, supplied, message)
        # The SERVICE environment itself must refuse, not merely the journal name:
        # a `${VAR:-default}` there would invent a chunk while the volume still
        # complained, so the run would be refused for the wrong reason.
        assert 'services.round-opener.environment.' + missing in message, (missing, supplied, message)
    assert 'intake-batch' not in subprocess.check_output(
        ['docker', 'compose', '-f', str(compose), 'config', '--services'],
        text=True, env=batch_environment).split()
batch_selected = ('batch',)
both_profiles = ('agents', 'batch')
batch_model = batch_config(dict(batch_environment, INTAKE_BATCH_KIND='proposals', INTAKE_BATCH_INDEX='2'))
assert set(batch_model['services']) == {'canton','cohort-capture','cohort-status','round-opener','vote-importer'}, set(batch_model['services'])
batch_service = batch_model['services']['round-opener']
assert batch_service['profiles'] == ['batch'], batch_service['profiles']
assert batch_service['environment']['INTAKE_LIFECYCLE'] == 'batch'
assert batch_service['environment']['INTAKE_BATCH_KIND'] == 'proposals'
assert batch_service['environment']['INTAKE_BATCH_INDEX'] == '2'
# Default chunk size mirrors IntakeBatchPartition.DEFAULT_BATCH_SIZE.
assert batch_service['environment']['INTAKE_BATCH_SIZE'] == '50'
assert batch_config(dict(batch_environment, INTAKE_BATCH_KIND='proposals', INTAKE_BATCH_INDEX='2',
                         INTAKE_BATCH_SIZE='10'))['services']['round-opener']['environment']['INTAKE_BATCH_SIZE'] == '10'
# One-shot: the exit code is the run's result, so it must never be restarted.
assert batch_service['restart'] == 'no'
assert batch_service['command'] == ['round-opener']
# Same image and build definition as intake; never a duplicated one.
assert batch_service['read_only'] is True
assert 'ALL' in batch_service['cap_drop']
assert 'no-new-privileges:true' in batch_service['security_opt']
assert batch_service['network_mode'] == 'service:canton'
assert any(v['target'] == '/state' and v['read_only'] for v in batch_service['volumes'])
assert 'container_name' not in batch_service
assert not any(key.startswith(('LLM_', 'BABYCDF_LLM')) for key in batch_service['environment'])
side_by_side = batch_config(dict(batch_environment, INTAKE_BATCH_KIND='proposals',
                                 INTAKE_BATCH_INDEX='2'), profiles=both_profiles)
assert batch_service['build'] == side_by_side['services']['intake']['build']
coordination = []
for role in ('intake', 'cohort-capture'):
    service = side_by_side['services'][role]
    assert service['environment']['BABYCDF_CATALOGUE_COORDINATION'] == '/coordination'
    mounts = [v for v in service['volumes'] if v['target'] == '/coordination']
    assert len(mounts) == 1 and not mounts[0].get('read_only', False), mounts
    coordination.append(mounts[0]['source'])
assert coordination[0] == coordination[1], coordination
assert not any(v['target'] == '/coordination' for v in batch_service['volumes'])
# Journal isolation: own volume, keyed by kind and index, never INCREMENTAL's.
def batch_journal(model_json):
    mounts = [v for v in model_json['services']['round-opener']['volumes'] if v['target'] == '/journal']
    assert len(mounts) == 1 and mounts[0]['type'] == 'volume', mounts
    return model_json['volumes'][mounts[0]['source']]['name']
incremental_journal = side_by_side['volumes'][
    [v for v in side_by_side['services']['intake']['volumes'] if v['target'] == '/journal'][0]['source']]['name']
assert incremental_journal == 'babycdf-live_intake-journal'
assert batch_journal(side_by_side) != incremental_journal
observed = {}
for kind, index in (('proposals', '1'), ('proposals', '2'), ('milestones', '1'), ('milestones', '2')):
    keyed = batch_journal(batch_config(dict(batch_environment, INTAKE_BATCH_KIND=kind, INTAKE_BATCH_INDEX=index)))
    assert kind in keyed and index in keyed, keyed
    assert keyed != incremental_journal, keyed
    observed[(kind, index)] = keyed
# Distinct per chunk, so concurrent batches never contend for one opener lock.
assert len(set(observed.values())) == len(observed), observed
# Deterministic: the same chunk resolves to the same journal, which is what makes
# the S5 idempotent re-run reuse it and finish leftover rows.
assert batch_journal(batch_config(dict(batch_environment, INTAKE_BATCH_KIND='proposals',
                                       INTAKE_BATCH_INDEX='2'))) == observed[('proposals', '2')]
assert batch_journal(batch_config(dict(batch_environment, INTAKE_BATCH_KIND='proposals',
                                       INTAKE_BATCH_INDEX='2', INTAKE_BATCH_SIZE='7'))) == observed[('proposals', '2')]
assert not batch_service.get('secrets')
# The batch BUILD must resolve this overlay, not just the batch RUN.
#
# Compose interpolates `${VAR:?}` for EVERY command, `build` included, so a build
# step that does not set kind and index is refused at interpolation before Docker
# is reached and no batch runs at all. A static check on run-demo.sh missed that,
# so the environment run-demo.sh actually sets is RENDERED here against the real
# overlay instead of being described.
import re
demo_root = Path(__file__).resolve().parent
run_demo = (demo_root / 'run-demo.sh').read_text()
def shell_function(source, name):
    start = source.index(name + '() {')
    return source[start:source.index('\n}', start) + 2]
builder = shell_function(run_demo, 'batch_build_image')
assert 'build cohort-capture round-opener vote-importer historical-attestor' in builder, 'the batch path must build the batch image'
# Both the build and the run must go through ONE chunk-environment helper, so the
# two cannot drift apart again.
chunk_environment = shell_function(run_demo, 'batch_in_chunk_environment')
assert 'batch_in_chunk_environment' in builder, 'the build must use the shared chunk environment'
runner = shell_function(run_demo, 'run_batch')
assert 'run_cohort_workers' in runner, 'the run must sequence separate bounded cohort workers'
assert 'export INTAKE_BATCH' not in builder, 'the build must not keep its own copy of the exports'
assert 'export INTAKE_BATCH' not in runner, 'the run must not keep its own copy of the exports'
exported = set(re.findall(r'export (INTAKE_[A-Z_]+)=', chunk_environment))
required = set(re.findall(r'\$\{(INTAKE_[A-Z_]+):\?', (demo_root / 'compose/intake-batch.yaml').read_text()))
assert required, 'expected intake-batch.yaml to require batch variables'
assert required <= exported, 'the shared chunk environment is missing: ' + str(sorted(required - exported))
# Rendered under exactly the variables that helper sets: this must not raise.
samples = {'INTAKE_BATCH_KIND': 'proposals', 'INTAKE_BATCH_INDEX': '1', 'INTAKE_BATCH_SIZE': '50'}
build_environment = dict(batch_environment)
for name in ('INTAKE_BATCH_KIND', 'INTAKE_BATCH_INDEX', 'INTAKE_BATCH_SIZE'):
    build_environment.pop(name, None)
for name in exported:
    build_environment[name] = samples.get(name, '1')
built = batch_config(build_environment)
assert built['services']['round-opener']['environment']['INTAKE_BATCH_KIND'] == 'proposals'
assert built['services']['round-opener']['environment']['INTAKE_BATCH_INDEX'] == '1'
# And the build is reached through the same wrapper as the run, so both see one
# project, profile and overlay set, including the credential overlay selection.
assert 'batch_compose "$@"' in chunk_environment, 'the shared helper must delegate to batch_compose'
print("Batch build resolves the batch overlay under the shared chunk environment")
print("Compose lifecycle wiring, separate journals and secret isolation passed")

# Integrated startup has exactly the existing two processes; source rounds add no voter.
entrypoint=(Path(__file__).resolve().parent/'compose/agents/entrypoint.sh').read_text()
assert 'Intake --worker-role cataloguer --integrated-demo' in entrypoint
assert 'Intake --integrated-demo' not in entrypoint
assert "EVIDENCE_FLAGS='--integrated-agenda'" in entrypoint
assert 'Intake --offline-fixture' not in entrypoint
assert set(model['services']) == {'canton','intake-full','intake','reviewer','resolver','executor'}
