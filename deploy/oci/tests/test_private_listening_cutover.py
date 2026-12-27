"""Offline checks for the private listening TTS rollout boundary."""

import hashlib
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from test_deployment import FakeDocker, IMAGE, RECOVERY_IMAGE, RECOVERY_SHA, RID, SHA, config, d

CUTOVER = '2099-01-02T03:04:05.123Z'
LABEL = 'io.translacat.ll.private-tts-cutover-sha256'
YAML = Path(__file__).resolve().parents[3] / 'config/application-prod.yaml'
SETTINGS = {
    'since_utc': CUTOVER,
    'jobs_paused': False,
    'profile': 'runpod/example-revision/pcm24000-s16le-mono/opus24k-cbr-mono-v1',
    'generation': 'fixture-generation-1',
    'cache_paused': False,
}
SHARED = {
    'LL_TTS_URL': 'http://127.0.0.1:1',
    'LL_TTS_TOKEN': 'test-fixture-token-only',
    'LL_TTS_VOICE_1': 'fixture-voice-1',
    'LL_TTS_VOICE_2': 'fixture-voice-2',
}


class ListeningCutoverDocker(FakeDocker):
    """보존되는 컨테이너 라벨과 생성 시점의 앱 설정을 기록한다."""

    def __init__(self, previous_labels):
        super().__init__()
        self.objects['translacat-ll']['Config']['Labels'].update(previous_labels)
        self.created_apps = []
        self.created_non_apps = []

    def run(self, args, **kwargs):
        """고정 이미지 YAML을 반환하고 컨테이너 생성에 쓰인 라벨을 보존한다."""
        args = list(map(str, args))
        if args[:2] == ['docker', 'run']:
            self.commands.append(args)
            return YAML.read_text(encoding='utf-8')

        result = super().run(args, **kwargs)
        if args[:2] != ['docker', 'create']:
            return result
        name = args[args.index('--name') + 1]
        values = dict(args[index + 1].split('=', 1) for index, arg in enumerate(args) if arg == '--label')
        self.objects[name]['Config']['Labels'].update(values)
        if name != 'translacat-ll':
            self.created_non_apps.append(values)
            return result

        mount = next(arg for arg in args if 'dst=/run/config,readonly' in arg)
        runtime = Path(mount.split('src=', 1)[1].split(',dst=', 1)[0])
        settings = dict(line.split('=', 1) for line in (runtime / 'runtime.env').read_text().splitlines())
        private = {name: value for name, value in settings.items() if name.startswith('LL_TTS_PRIVATE_')}
        self.created_apps.append((args[-1], values, private))
        return result


class ListeningCutoverDeploymentTests(unittest.TestCase):
    """활성화 전 호환과 활성화 이후 실제 배포·복구의 경계를 검증한다."""

    def exercise(self, *, settings=SETTINGS, labels=None, recover=False):
        """실제 deploy 함수에 고정된 합성 입력과 가짜 Docker 수명주기를 연결한다."""
        backend = ListeningCutoverDocker(labels or {})
        encoded = d.parse_private_tts_env(json.dumps(settings).encode()) if settings is not None else {}
        with tempfile.TemporaryDirectory() as staging:
            root = Path(staging)
            token = root / 'registry-token'
            token.write_text('fixture-only')
            with patch.object(d, 'ROOT', root), patch.object(d, 'll_private_tts_env', return_value=encoded), \
                 patch.object(d, 'shared_tts_env', return_value=SHARED), \
                 patch.object(d, 'run', side_effect=backend.run), patch.object(d, 'inspect', side_effect=backend.inspect), \
                 patch.object(d, 'network'), patch.object(d, 'volume'), patch.object(d, 'assert_vm_role'), \
                 patch.object(d, 'external_preflight'), patch.object(d, 'validation_schema', return_value='44'), \
                 patch.object(d, 'wait_ready', side_effect=(False, True) if recover else (True,)), \
                 patch.object(d.os, 'geteuid', return_value=0), patch.object(d.os, 'chown'):
                recovery = {'recovery_image': RECOVERY_IMAGE, 'recovery_sha': RECOVERY_SHA} if recover else {}
                failure = None
                try:
                    d.deploy(config(), IMAGE, SHA, RID, token, **recovery)
                except d.DeployError as error:
                    failure = str(error)
            receipt = json.loads((root / 'll/releases' / RID / 'result.json').read_text())
            self.assertFalse(token.exists())
        return backend, failure, receipt

    def protected_hash(self, timestamp=CUTOVER):
        """증분 구현과 별도로 기대하는 단일 SHA-256 라벨을 산출한다."""
        return hashlib.sha256(timestamp.encode('ascii')).hexdigest()

    def assert_stopped_before_mutation(self, backend, receipt):
        """차단 경로가 이전 앱과 스키마를 그대로 두는지 확인한다."""
        self.assertEqual(receipt['migration_state'], 'NOT_STARTED')
        self.assertEqual(backend.objects['translacat-ll']['Id'], 'previous')
        self.assertTrue(backend.objects['translacat-ll']['State']['Running'])
        self.assertFalse(backend.created_apps)
        self.assertFalse(backend.created_non_apps)
        self.assertFalse(any(cmd[1] == 'stop' for cmd in backend.commands))

    def test_legacy_app_with_no_file_has_no_cutover_label(self):
        backend, failure, _ = self.exercise(settings=None)
        self.assertIsNone(failure)
        _, labels, env = backend.created_apps[0]
        self.assertNotIn(LABEL, labels)
        self.assertEqual(env, {})

    def test_first_configured_app_carries_only_cutover_sha(self):
        backend, failure, _ = self.exercise()
        self.assertIsNone(failure)
        _, labels, env = backend.created_apps[0]
        self.assertEqual(labels[LABEL], self.protected_hash())
        self.assertEqual(env['LL_TTS_PRIVATE_JOBS_SINCE_UTC'], CUTOVER)
        self.assertEqual(set(labels), {'tc.owner', 'tc.service', LABEL})
        self.assertTrue(all(LABEL not in labels for labels in backend.created_non_apps))

    def test_missing_file_after_activation_keeps_current_app_running(self):
        existing = {LABEL: self.protected_hash()}
        backend, failure, receipt = self.exercise(settings=None, labels=existing)
        self.assertEqual(failure, 'LL_PRIVATE_TTS_CUTOVER_REQUIRED')
        self.assert_stopped_before_mutation(backend, receipt)

    def test_different_instant_before_or_after_activation_is_blocked(self):
        for candidate in ('2099-01-02T03:04:04.123Z', '2099-01-02T03:04:06.123Z', '2099-01-02T03:04:05.123000001Z'):
            with self.subTest(candidate=candidate):
                settings = dict(SETTINGS, since_utc=candidate)
                backend, failure, receipt = self.exercise(settings=settings, labels={LABEL: self.protected_hash()})
                self.assertEqual(failure, 'LL_PRIVATE_TTS_CUTOVER_CHANGED')
                self.assert_stopped_before_mutation(backend, receipt)

    def test_invalid_previous_label_does_not_place_its_value_in_error(self):
        backend, failure, receipt = self.exercise(labels={LABEL: 'fixture-invalid-label'})
        self.assertEqual(failure, 'LL_PRIVATE_TTS_CUTOVER_LABEL_INVALID')
        self.assertEqual(receipt['failure_code'], failure)
        self.assert_stopped_before_mutation(backend, receipt)

    def test_stop_resume_and_generation_change_preserve_cutover(self):
        existing = {LABEL: self.protected_hash()}
        for paused in (True, False):
            settings = dict(
                SETTINGS, since_utc='2099-01-02T03:04:05.123000000Z',
                jobs_paused=paused, cache_paused=paused, generation='fixture-generation-2',
            )
            backend, failure, _ = self.exercise(settings=settings, labels=existing)
            self.assertIsNone(failure)
            _, existing, env = backend.created_apps[0]
            self.assertEqual(existing[LABEL], self.protected_hash())
            self.assertEqual(env['LL_TTS_PRIVATE_JOBS_PAUSED'], str(paused).lower())
            self.assertEqual(env['LL_TTS_PRIVATE_CACHE_PAUSED'], str(paused).lower())
            self.assertEqual(env['LL_TTS_PRIVATE_CACHE_GENERATION'], 'fixture-generation-2')

    def test_configured_recovery_preserves_app_label_and_runtime_values(self):
        backend, failure, receipt = self.exercise(labels={LABEL: self.protected_hash()}, recover=True)
        self.assertEqual(failure, 'APPLICATION_READINESS_FAILED')
        self.assertEqual(receipt['recovery_status'], 'RECOVERY_READY')
        original, recovered = backend.created_apps
        self.assertEqual(original[0], IMAGE)
        self.assertEqual(recovered[0], RECOVERY_IMAGE)
        self.assertEqual(original[1:], recovered[1:])
        self.assertEqual(recovered[1][LABEL], self.protected_hash())
        self.assertEqual(len(backend.created_non_apps), 2)
        self.assertTrue(all(LABEL not in labels for labels in backend.created_non_apps))

    def test_chat_and_non_app_containers_never_receive_cutover_label(self):
        for service, mode in (('chat', {}), ('ll', {'migration': True}), ('ll', {'validation': True})):
            with self.subTest(service=service, mode=mode):
                args = d.base_args(
                    config(service), Path('/fixture'), 'fixture', IMAGE,
                    private_tts_cutover=self.protected_hash(), **mode,
                )
                self.assertFalse(any(arg.startswith(LABEL + '=') for arg in args))


if __name__ == '__main__':
    unittest.main()
