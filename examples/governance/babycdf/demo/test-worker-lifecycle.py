#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Offline worker lifecycle API: Docker and Compose are shell stubs."""
import json
import os
from pathlib import Path
import signal
import subprocess
import tempfile
import time
import unittest

HERE = Path(__file__).resolve().parent
SOURCE = (HERE / 'run-demo.sh').read_text()
CONTROL = HERE / 'worker-control.sh'
LIFETIME = HERE / 'worker-lifetime.sh'
ROLES = ('resolver', 'executor', 'reviewer', 'vote-importer', 'historical-attestor', 'round-opener')


def function(name, end='\n}\n'):
    start = SOURCE.index(name)
    return SOURCE[start:SOURCE.index(end, start) + len(end)]


WORKER = SOURCE.split('  worker)\n', 1)[1].split('\n  provision)\n', 1)[0]
STUBS = '''
docker() {
  printf 'DOCKER %s\\n' "$*" >> "$LOG"
  python3 "$FAKE_DOCKER" "$@"
}
compose() { printf 'COMPOSE %s|%s\\n' "$*" "${WR_GITHUB_OVERLAY:-0}" >> "$LOG"; }
batch_compose_unlocked() { printf 'BATCH %s|%s|%s\\n' "$*" "${WORKER_MODE:-}" "${INTAKE_BATCH_SIZE:-}" >> "$LOG"; }
'''
FAKE_DOCKER = r"""
import json, os, sys
rows = [line.split('|') for line in os.environ.get('CONTAINERS', '').splitlines() if line]
args = sys.argv[1:]
if args[0] == 'ps':
    filters, everything, ids = [], False, False
    i = 1
    while i < len(args):
        if args[i] == '--filter':
            filters.append(args[i + 1]); i += 2; continue
        if args[i] in ('-a', '--all'): everything = True
        if args[i] in ('-q',): ids = True
        i += 1
    for name, project, service, oneoff, status, health in rows:
        labels = {'com.docker.compose.project': project, 'com.docker.compose.service': service,
                  'com.docker.compose.oneoff': oneoff}
        if not everything and status != 'running':
            continue
        if all(f.startswith('label=') and labels.get(f[6:].split('=', 1)[0]) == f[6:].split('=', 1)[1] for f in filters):
            print('id-' + name if ids else name)
elif args[0] == 'inspect':
    target = args[-1].removeprefix('id-')
    row = next((r for r in rows if r[0] == target), None)
    if row is None:
        sys.exit(1)
    name, project, service, oneoff, status, health = row
    if '--format' in args:
        fmt = args[args.index('--format') + 1]
        if 'ExitCode' in fmt:
            print(status, 0 if status == 'running' else 3, health, 'sha256:0123456789abcdef0123456789abcdef')
        elif 'Running' in fmt:
            print('true' if status == 'running' else 'false')
        else:
            print(status)
    else:
        mounts = [{'Destination': '/run/secrets/' + s} for s in os.environ.get('SECRET_MOUNTS', '').split() if s]
        env = [e for e in os.environ.get('CONTAINER_ENV', '').split('\n') if e]
        print(json.dumps([{'Mounts': mounts, 'Config': {'Env': env}}]))
"""


class WorkerLifecycle(unittest.TestCase):
    def setUp(self):
        root = Path(os.environ['BABYCDF_BUILD_ROOT']).resolve(strict=True)
        self.temp = tempfile.TemporaryDirectory(prefix='worker-lifecycle-', dir=root)
        self.addCleanup(self.temp.cleanup)
        self.state = Path(self.temp.name)
        self.log = self.state / 'calls'
        self.fake = self.state / 'fake-docker.py'
        self.fake.write_text(FAKE_DOCKER)
        (self.state / 'bootstrap.json').write_text(json.dumps({'userName': 'run-a', 'opener': 'opener::a'}))

    def environment(self, live, containers=None):
        if containers is None:
            oneoff = 'True' if live in ('vote-importer', 'historical-attestor', 'round-opener') else 'False'
            containers = [('babycdf-live-%s-1' % live, 'babycdf-live', live, oneoff, 'running', 'healthy')] if live else []
        env = {k: v for k, v in os.environ.items()
               if not k.startswith(('LLM_', 'AGENT_', 'BABYCDF_LLM', 'INTAKE_GITHUB', 'DEMO_AGENT'))}
        env.update(STATE=str(self.state), LOG=str(self.log), FAKE_DOCKER=str(self.fake),
                   CONTAINERS='\n'.join('|'.join(c) for c in containers))
        return env

    def run_worker(self, *args, live='', extra='', containers=None, env=None):
        script = ('set -eu\nHERE=' + str(HERE) + '\n. "' + str(LIFETIME) + '"\n. "' + str(CONTROL) + '"\n'
                  + function('consumer_authority_scope() {') + function('start_up_consumer() (', '\n)\n')
                  + function('worker_build_and_run() {') + function('worker_build_and_run_unlocked() {')
                  + function('historical_export() {') + STUBS + extra
                  + 'case "$1" in worker)\n' + WORKER + '\nesac\n')
        env = dict(self.environment(live, containers), **(env or {}))
        result = subprocess.run(['sh', '-c', script, 'run-demo.sh', 'worker', *args],
                                env=env, text=True, capture_output=True)
        return result, self.log.read_text() if self.log.exists() else ''

    def test_every_role_accepts_status_and_status_is_read_only(self):
        for role in ROLES:
            for live, code in (('', 3), (role, 0)):
                with self.subTest(role=role, live=live):
                    self.log.unlink(missing_ok=True)
                    result, calls = self.run_worker(role, 'status', live=live)
                    self.assertEqual(code, result.returncode, result.stderr)
                    self.assertIn('role=' + role, result.stdout)
                    self.assertIn('operation=none', result.stdout)
                    self.assertNotIn('COMPOSE', calls)
                    self.assertNotIn('BATCH', calls)
                    self.assertFalse((self.state / 'worker-lifetime.lock').exists())
                    for mutation in (' stop', ' rm', ' run', ' up', ' build', ' kill'):
                        self.assertNotIn('DOCKER' + mutation, calls)

    def test_status_reports_held_lock_without_taking_it_and_prints_no_identifiers(self):
        lock = self.state / 'worker-lifetime.lock'
        lock.mkdir()
        (lock / 'pid').write_text(str(os.getpid()) + '\n')
        result, _ = self.run_worker('resolver', 'status', live='resolver')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('operation=held', result.stdout)
        self.assertIn('image=sha256:0123456789ab ', result.stdout)
        self.assertNotIn('0123456789abcdef0123', result.stdout)
        self.assertEqual(str(os.getpid()) + '\n', (lock / 'pid').read_text())
        (self.state / 'historical-decider.json').write_text(json.dumps({'credentialCid': 'secret-cid'}))
        result, _ = self.run_worker('historical-attestor', 'status', live='historical-attestor')
        for leak in ('secret-cid', 'CID', 'TOKEN', 'babycdf-live-historical-attestor-1'):
            self.assertNotIn(leak, result.stdout + result.stderr)

    def test_round_opener_refuses_lifecycle_verbs_with_actionable_guidance(self):
        for verb in ('start', 'restart', 'rebuild'):
            with self.subTest(verb=verb):
                result, calls = self.run_worker('round-opener', verb)
                self.assertEqual(2, result.returncode)
                self.assertIn('worker round-opener proposals --batch N --size M', result.stderr)
                self.assertEqual('', calls)

    def test_start_refuses_a_live_instance(self):
        for role in ROLES[:5]:
            with self.subTest(role=role):
                self.log.unlink(missing_ok=True)
                extra = 'historical_export() { :; }\n' if role == 'historical-attestor' else ''
                result, calls = self.run_worker(role, 'start', live=role, extra=extra)
                self.assertEqual(2, result.returncode)
                self.assertIn('already has a live instance', result.stderr)
                self.assertNotIn('COMPOSE up', calls)
                self.assertNotIn('BATCH', calls)

    def test_start_and_restart_refuse_a_foreign_demo_run(self):
        (self.state / 'historical-decider.json').unlink(missing_ok=True)
        for role in ROLES[:4]:
            (self.state / ('worker-launch-' + role + '.json')).write_text(json.dumps(dict(
                demoRunId='run-old', INTAKE_BATCH_KIND='proposals', INTAKE_BATCH_INDEX='0', INTAKE_BATCH_SIZE='1',
                OPERATOR_BATCH_INDEX='independent', COHORT_NAME='independent', WORKER_MODE='watch')))
            for verb in ('start', 'restart'):
                with self.subTest(role=role, verb=verb):
                    self.log.unlink(missing_ok=True)
                    result, calls = self.run_worker(role, verb)
                    self.assertEqual(2, result.returncode)
                    self.assertIn("recorded demoRunId 'run-old'", result.stderr)
                    self.assertNotIn('COMPOSE up', calls)
                    self.assertNotIn('BATCH run', calls)

    def test_restart_restores_the_persisted_launch_record(self):
        subprocess.run(['python3', str(HERE / 'worker-launch-record.py'), 'write', str(self.state), 'resolver'],
                       env=dict(self.environment(''), INTAKE_BATCH_SIZE='7'), check=True)
        result, calls = self.run_worker('resolver', 'restart', live='resolver',
                                        extra='worker_service_up() { printf "UP %s\\n" "$INTAKE_BATCH_SIZE" >> "$LOG"; }\n')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('UP 7', calls)
        self.assertEqual('7', json.loads((self.state / 'worker-launch-resolver.json').read_text())['INTAKE_BATCH_SIZE'])

    def counting(self):
        return ('eval "$(sed -n \'/^worker_lifetime_acquire() {/,/^}/p\' "' + str(LIFETIME)
                + '" | sed \'1s/worker_lifetime_acquire/_real_acquire/\')"\n'
                'worker_lifetime_acquire() { echo ACQUIRE >> "$LOG"; _real_acquire; }\n'
                'worker_wait_stopped() { :; }\nworker_remove_exited() { :; }\n')

    def test_restart_and_rebuild_acquire_once_and_never_touch_volumes(self):
        for role in ROLES[:5]:
            for verb in ('restart', 'rebuild', 'start', 'stop'):
                with self.subTest(role=role, verb=verb):
                    self.log.unlink(missing_ok=True)
                    live = '' if verb == 'start' else role
                    extra = self.counting()
                    if role == 'historical-attestor':
                        extra += 'historical_export() { :; }\n'
                    result, calls = self.run_worker(role, verb, live=live, extra=extra)
                    self.assertEqual(0, result.returncode, result.stderr + calls)
                    self.assertEqual(1, calls.count('ACQUIRE'), calls)
                    self.assertFalse((self.state / 'worker-lifetime.lock').exists())
                    for line in calls.splitlines():
                        words = line.split()
                        for flag in ('-v', '-V', '--volumes', '--renew-anon-volumes'):
                            self.assertNotIn(flag, words, line)
                        self.assertNotIn('volume rm', line)
                        self.assertNotIn(' down', line)

    def test_resolver_rebuild_replaces_the_manual_command(self):
        result, calls = self.run_worker('resolver', 'rebuild', live='resolver', extra=self.counting())
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('COMPOSE up -d --no-deps --build --force-recreate --wait --wait-timeout 600 resolver', calls)
        self.assertLess(calls.index('COMPOSE stop resolver'), calls.index('COMPOSE up'))
        self.log.unlink()
        result, calls = self.run_worker('reviewer', 'restart', live='reviewer', extra=self.counting())
        self.assertIn('COMPOSE up -d --no-deps --force-recreate reviewer', calls)
        self.assertNotIn('--build', calls)

    def test_consumer_restart_stops_gracefully_before_recreate(self):
        result, calls = self.run_worker('vote-importer', 'restart', live='vote-importer', extra=self.counting())
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertLess(calls.index('DOCKER stop babycdf-live-vote-importer-1\n'),
                        calls.index('BATCH run -d --rm --no-deps --name babycdf-live-vote-importer-continuous vote-importer|watch'))
        self.assertNotIn('BATCH build', calls)

    def test_historical_start_without_provisioning_refuses(self):
        for verb in ('start', 'run-once', 'watch', 'restart'):
            with self.subTest(verb=verb):
                self.log.unlink(missing_ok=True)
                result, calls = self.run_worker('historical-attestor', verb)
                self.assertEqual(2, result.returncode)
                self.assertIn('provision historical-attestor', result.stderr)
                self.assertNotIn('BATCH', calls)

    def test_legacy_consumer_forms_keep_their_paths(self):
        for mode in ('run-once',):
            result, calls = self.run_worker('vote-importer', mode)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn('BATCH build vote-importer', calls)
            self.assertIn('BATCH run --rm --no-deps -T vote-importer|run-once', calls)
        self.log.unlink()
        result, calls = self.run_worker('round-opener', 'proposals', '--batch', '2', '--size', '50')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('BATCH run --rm --no-deps -T round-opener', calls)
        self.assertNotIn('worker_role', SOURCE.split('start_agents() {', 1)[1].split('\n}', 1)[0])

    def run_watch(self, replace_before_interrupt):
        script = ('set -eu\nHERE=' + str(HERE) + '\n. "' + str(LIFETIME) + '"\n. "' + str(CONTROL) + '"\n'
                  + function('consumer_authority_scope() {') + function('start_up_consumer() (', '\n)\n')
                  + function('worker_build_and_run_unlocked() {') + STUBS + '''
worker_remove_exited() { :; }
batch_compose_unlocked() {
  printf 'BATCH %s\\n' "$*" >> "$LOG"
  [ "$1" != run ] || printf 'original|babycdf-live|vote-importer|True|running|none\\n' > "$STATE/containers"
}
docker() {
  printf 'DOCKER %s\\n' "$*" >> "$LOG"
  case "$1" in
    logs) [ -d "$STATE/worker-lifetime.lock" ] && echo LOCK-HELD-DURING-LOGS >> "$LOG"; echo FOLLOWING >> "$LOG"; exec sleep 30 ;;
    stop) sed -i.bak "s/^${2#id-}|\\(.*\\)|running|/${2#id-}|\\1|exited|/" "$STATE/containers"; return 0 ;;
  esac
  CONTAINERS=$(cat "$STATE/containers" 2>/dev/null || :) python3 "$FAKE_DOCKER" "$@"
}
worker_role vote-importer
worker_watch
''')
        env = self.environment('')
        process = subprocess.Popen(['sh', '-c', script], env=env, text=True,
                                   stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        deadline = time.time() + 20
        while time.time() < deadline and 'FOLLOWING' not in (self.log.read_text() if self.log.exists() else ''):
            time.sleep(0.1)
        self.assertFalse((self.state / 'worker-lifetime.lock').exists())
        if replace_before_interrupt:
            (self.state / 'containers').write_text(
                'original|babycdf-live|vote-importer|True|exited|none\n'
                'replacement|babycdf-live|vote-importer|True|running|none\n')
        process.send_signal(signal.SIGINT)
        _, err = process.communicate(timeout=20)
        return process.returncode, self.log.read_text(), (self.state / 'containers').read_text(), err

    def test_watch_releases_the_lock_after_launch_and_interrupt_stops_its_own_container(self):
        code, calls, containers, err = self.run_watch(False)
        self.assertEqual(130, code, calls + err)
        self.assertNotIn('LOCK-HELD-DURING-LOGS', calls)
        self.assertLess(calls.index('BATCH run -d --rm --no-deps --name babycdf-live-vote-importer-continuous'),
                        calls.index('DOCKER logs -f id-original'))
        self.assertIn('DOCKER stop id-original', calls)
        self.assertIn('original|babycdf-live|vote-importer|True|exited', containers)

    def test_watch_interrupt_never_stops_a_replacement_container(self):
        code, calls, containers, err = self.run_watch(True)
        self.assertEqual(130, code, calls + err)
        self.assertNotIn('DOCKER stop', calls)
        self.assertIn('replacement|babycdf-live|vote-importer|True|running', containers)

    def test_discovery_honours_project_service_and_oneoff_labels(self):
        cases = [
            ('vote-importer', [('x', 'other-project', 'vote-importer', 'True', 'running', 'none')], 3),
            ('vote-importer', [('x', 'babycdf-live', 'vote-importer', 'False', 'running', 'none')], 3),
            ('vote-importer', [('x', 'babycdf-live', 'vote-importer', 'true', 'running', 'none')], 3),
            ('resolver', [('x', 'babycdf-live', 'resolver', 'True', 'running', 'healthy')], 3),
            ('resolver', [('x', 'babycdf-live', 'resolver', 'false', 'running', 'healthy')], 3),
            ('resolver', [('x', 'Babycdf-live', 'resolver', 'False', 'running', 'healthy')], 3),
            ('resolver', [('x', 'babycdf-live', 'resolver-health', 'False', 'running', 'healthy')], 3),
            ('resolver', [('x', 'babycdf-live', 'resolver', 'False', 'running', 'healthy')], 0),
            ('resolver', [('x', 'babycdf-live', 'resolver', 'False', 'exited', 'none')], 4),
            ('resolver', [('x', 'babycdf-live', 'resolver', 'False', 'running', 'starting')], 5),
            ('resolver', [('x', 'babycdf-live', 'resolver', 'False', 'running', 'unhealthy')], 5),
            ('vote-importer', [('a', 'babycdf-live', 'vote-importer', 'True', 'running', 'none'),
                               ('b', 'babycdf-live', 'vote-importer', 'True', 'running', 'none')], 6),
            ('vote-importer', [('a', 'babycdf-live', 'vote-importer', 'True', 'running', 'none'),
                               ('b', 'other-project', 'vote-importer', 'True', 'running', 'none')], 0),
        ]
        for role, containers, code in cases:
            with self.subTest(role=role, containers=containers):
                result, _ = self.run_worker(role, 'status', containers=containers)
                self.assertEqual(code, result.returncode, result.stdout + result.stderr)
        duplicate = [('a', 'babycdf-live', 'vote-importer', 'True', 'running', 'none'),
                     ('b', 'babycdf-live', 'vote-importer', 'True', 'running', 'none')]
        result, _ = self.run_worker('vote-importer', 'status', containers=duplicate)
        self.assertIn('state=duplicate', result.stdout)
        for verb in ('start', 'restart', 'rebuild'):
            self.log.unlink(missing_ok=True)
            result, calls = self.run_worker('vote-importer', verb, containers=duplicate, extra=self.counting())
            self.assertEqual(2, result.returncode, verb)
            self.assertNotIn('DOCKER stop', calls)
            self.assertNotIn('BATCH run', calls)

    def test_reviewer_relaunch_keeps_github_auth_and_llm_settings_or_refuses(self):
        running = dict(SECRET_MOUNTS='intake_github_token llm_api_key',
                       CONTAINER_ENV='BABYCDF_LLM_ENABLED=1\nLLM_MODEL=model-a\nAGENT_INTERVAL=10\nLLM_API_KEY=')
        token = str(self.state / 'token'); key = str(self.state / 'key')
        complete = dict(running, INTAKE_GITHUB_TOKEN_FILE=token, BABYCDF_LLM_ENABLED='1',
                        LLM_API_KEY_FILE=key, LLM_MODEL='model-a')
        result, calls = self.run_worker('reviewer', 'restart', live='reviewer', env=complete, extra=self.counting())
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('COMPOSE up -d --no-deps --force-recreate reviewer|1', calls)
        self.assertIn('Effective overlays for reviewer: compose.yaml llm-auth.yaml intake-auth.yaml agents-github-auth.yaml',
                      result.stderr)
        for secret_value in (token, key, 'model-a'):
            self.assertNotIn(secret_value, result.stdout + result.stderr)
        record = json.loads((self.state / 'worker-launch-reviewer.json').read_text())
        self.assertEqual(['intake_github_token', 'llm_api_key'], record['secrets'])
        self.assertNotIn('model-a', json.dumps(record))
        for missing, variable in (('INTAKE_GITHUB_TOKEN_FILE', 'export INTAKE_GITHUB_TOKEN_FILE'),
                                  ('LLM_API_KEY_FILE', 'export BABYCDF_LLM_ENABLED=1 and LLM_API_KEY_FILE'),
                                  ('LLM_MODEL', 'export LLM_MODEL')):
            for verb in ('restart', 'rebuild'):
                with self.subTest(missing=missing, verb=verb):
                    self.log.unlink(missing_ok=True)
                    env = dict(complete); env.pop(missing)
                    result, calls = self.run_worker('reviewer', verb, live='reviewer', env=env, extra=self.counting())
                    self.assertEqual(2, result.returncode, result.stderr)
                    self.assertIn(variable, result.stderr)
                    self.assertNotIn('COMPOSE stop', calls)
                    self.assertNotIn('COMPOSE up', calls)

    def test_stopped_reviewer_start_uses_the_recorded_auth(self):
        token = str(self.state / 'token')
        subprocess.run(['python3', str(HERE / 'worker-launch-record.py'), 'write', str(self.state), 'reviewer'],
                       env=dict(self.environment(''), INTAKE_GITHUB_TOKEN_FILE=token, WR_GITHUB_OVERLAY='1'), check=True)
        result, calls = self.run_worker('reviewer', 'start')
        self.assertEqual(2, result.returncode)
        self.assertIn('recorded reviewer mounts secret intake_github_token; export INTAKE_GITHUB_TOKEN_FILE', result.stderr)
        self.assertNotIn('COMPOSE up', calls)
        self.log.unlink(missing_ok=True)
        result, calls = self.run_worker('reviewer', 'start', env=dict(INTAKE_GITHUB_TOKEN_FILE=token))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('COMPOSE up -d --no-deps reviewer|1', calls)

    def test_consumer_relaunch_refuses_to_drop_its_source_token(self):
        running = dict(SECRET_MOUNTS='intake_github_token')
        result, calls = self.run_worker('vote-importer', 'restart', live='vote-importer', env=running, extra=self.counting())
        self.assertEqual(2, result.returncode)
        self.assertIn('export INTAKE_GITHUB_TOKEN_FILE', result.stderr)
        self.assertNotIn('DOCKER stop', calls)
        self.log.unlink()
        result, calls = self.run_worker('vote-importer', 'restart', live='vote-importer', extra=self.counting(),
                                        env=dict(running, INTAKE_GITHUB_TOKEN_FILE=str(self.state / 'token')))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('Effective overlays for vote-importer: compose.yaml intake-batch.yaml intake-batch-auth.yaml', result.stderr)

    def test_failed_consumer_relaunch_after_stop_says_what_to_do(self):
        extra = self.counting() + 'worker_consumer_run() { return 7; }\n'
        result, calls = self.run_worker('vote-importer', 'restart', live='vote-importer', extra=extra)
        self.assertEqual(2, result.returncode)
        self.assertIn('was stopped but its relaunch failed; its journal volume is intact', result.stderr)
        self.assertIn('./run-demo.sh worker vote-importer start', result.stderr)


class LaunchRecord(unittest.TestCase):
    def test_write_then_check_round_trips_and_detects_run_change(self):
        with tempfile.TemporaryDirectory(dir=os.environ['BABYCDF_BUILD_ROOT']) as directory:
            state = Path(directory)
            (state / 'bootstrap.json').write_text(json.dumps({'userName': 'run-a'}))
            tool = ['python3', str(HERE / 'worker-launch-record.py')]
            env = dict(os.environ, INTAKE_BATCH_SIZE='9', WORKER_MODE='watch')
            subprocess.run(tool + ['write', directory, 'vote-importer'], env=env, check=True)
            out = subprocess.run(tool + ['check', directory, 'vote-importer'], text=True, capture_output=True, check=True)
            self.assertIn('INTAKE_BATCH_SIZE=9', out.stdout)
            (state / 'bootstrap.json').write_text(json.dumps({'userName': 'run-b'}))
            refused = subprocess.run(tool + ['check', directory, 'vote-importer'], text=True, capture_output=True)
            self.assertNotEqual(0, refused.returncode)
            self.assertIn("current 'run-b'", refused.stderr)
            (state / 'bootstrap.json').write_text(json.dumps({'userName': 'run-a', 'opener': 'opener::other'}))
            same_name = subprocess.run(tool + ['check', directory, 'vote-importer'], text=True, capture_output=True)
            self.assertNotEqual(0, same_name.returncode)
            self.assertIn('another bootstrap', same_name.stderr)
            self.assertNotEqual(0, subprocess.run(tool + ['check', directory, 'round-opener'], capture_output=True).returncode)


if __name__ == '__main__':
    unittest.main()
