#!/usr/bin/env python3
import hashlib
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from datetime import datetime, timedelta, timezone

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location('publisher', HERE / 'publish-delegation.py')
publisher = importlib.util.module_from_spec(spec)
spec.loader.exec_module(publisher)


class PublicationTest(unittest.TestCase):
    def fixture(self, path):
        now = datetime.now(timezone.utc)
        rows = [dict(party=f'party-{n}', handle=f'handle-{n}') for n in range(7)]
        result = dict(opener='opener', authorizedDelegate='opener', governor='governor',
                      identities=rows, configDigest=publisher.digest(rows),
                      consentCids=[f'consent-{n}' for n in range(7)], authorization='authorization',
                      validFrom=(now - timedelta(minutes=1)).isoformat(),
                      expiresAt=(now - timedelta(minutes=1) + timedelta(hours=1)).isoformat(),
                      credentialValiditySeconds=3600)
        (path / 'delegation-input.json').write_text(json.dumps(dict(credentialValiditySeconds=3600)))
        (path / 'bootstrap.json').write_text(json.dumps(dict(opener='opener', governor='governor')))
        (path / 'delegation.json').write_text(json.dumps(result))
        return result

    def test_shared_unicode_digest_vector(self):
        rows = [dict(party=f'delegated-voter-{n}', handle='café😀' if n == 1 else f'handle-{n}')
                for n in range(1, 8)]
        self.assertEqual(publisher.digest(rows), 'd4df0afd0c94025d8d1c4dba3d5be5a2de6f2263e442929f8158c37ac2218fa3')

    def test_real_daml_output(self):
        from unittest.mock import patch
        result = json.loads((HERE / 'fixtures' / 'delegation.json').read_text())
        instant = datetime.fromisoformat(result['validFrom'].replace('Z', '+00:00'))
        class Clock:
            @staticmethod
            def now(zone):
                return instant
            fromisoformat = staticmethod(datetime.fromisoformat)
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)
            (path / 'delegation.json').write_text(json.dumps(result))
            (path / 'bootstrap.json').write_text(json.dumps(dict(opener=result['opener'], governor=result['governor'])))
            (path / 'delegation-input.json').write_text(json.dumps(dict(credentialValiditySeconds=86400)))
            with patch.object(publisher, 'datetime', Clock):
                publisher.publish(path)
            self.assertEqual(json.loads((path / 'delegated-identities.json').read_text())['identities'], result['identities'])

    def test_success_and_rerun(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)
            result = self.fixture(path)
            publisher.publish(path)
            first = (path / 'delegated-identities.json').read_bytes()
            publisher.publish(path)
            self.assertEqual(first, (path / 'delegated-identities.json').read_bytes())
            self.assertEqual(json.loads(first)['identities'], result['identities'])
            self.assertEqual((path / 'delegated-governor').read_text(), 'governor\n')

    def test_fail_closed(self):
        mutations = [
            lambda r: r.update(governor='other'),
            lambda r: r.update(configDigest='wrong'),
            lambda r: r.update(credentialValiditySeconds=7200),
            lambda r: r.update(authorizedDelegate='other'),
            lambda r: r.update(consentCids=r['consentCids'][:6]),
            lambda r: r.update(expiresAt='2000-01-01T00:00:00+00:00'),
            lambda r: r['identities'][0].update(party='party-1'),
            lambda r: r['identities'][0].update(handle='HANDLE-1'),
        ]
        for mutate in mutations:
            with self.subTest(mutation=mutate), tempfile.TemporaryDirectory() as directory:
                path = Path(directory)
                result = self.fixture(path)
                mutate(result)
                (path / 'delegation.json').write_text(json.dumps(result))
                with self.assertRaises(ValueError):
                    publisher.publish(path)
                self.assertFalse((path / 'delegated-identities.json').exists())
                self.assertFalse((path / 'delegated-governor').exists())


if __name__ == '__main__':
    unittest.main()
