"""LL의 선택 AI 연동과 OCI 배포 경계를 오프라인에서 검증한다."""
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from test_deployment import FakeDocker, IMAGE, RID, SHA, config, d


AI_FIELDS = ('ai_url', 'ai_api_key', 'tts_model')
AI_ENV = ('AI_SERVER_URL', 'AI_SERVER_API_KEY', 'LL_SPEAKING_TTS_MODEL')


def detached_config():
    """AI 필드가 존재하지 않는 LL 설정을 준비한다."""
    settings = config()
    settings['ll_ai_enabled'] = False
    for field in AI_FIELDS:
        del settings[field]
    return settings


class LlAiDetachTests(unittest.TestCase):
    def test_detached_ll_accepts_missing_ai_fields(self):
        """LL에 JSON false가 설정된 경우 AI 필드 없이 검사를 통과한다."""
        settings = detached_config()
        self.assertIs(d.validate(settings, 'll'), settings)

    def test_invalid_flag_does_not_disable_ll_ai(self):
        """문자열·숫자·null은 선택 연동 해제 조건이 될 수 없다."""
        for value in ('false', 0, None):
            with self.subTest(value=value):
                settings = config()
                settings['ll_ai_enabled'] = value
                with self.assertRaisesRegex(d.DeployError, 'LL_AI_ENABLED_BOOLEAN_REQUIRED'):
                    d.validate(settings, 'll')

    def test_attached_ll_still_requires_each_ai_field(self):
        """기존 설정과 명시적 true는 AI 주소·키·모델을 모두 요구한다."""
        for flag in ({}, {'ll_ai_enabled': True}):
            for field in AI_FIELDS:
                with self.subTest(flag=flag, field=field):
                    settings = config()
                    settings.update(flag)
                    del settings[field]
                    with self.assertRaises(KeyError) as failure:
                        d.validate(settings, 'll')
                    self.assertEqual(failure.exception.args, (field,))

    def test_detached_validation_still_checks_identity_audio_and_ca(self):
        """AI 해제는 LL 인증, 공개 오디오 경로, MySQL CA 검사를 바꾸지 않는다."""
        invalid_settings = {
            'internal_jwt_key_base64': ('aW52YWxpZA==', 'SHORT_SIGNING_KEY'),
            'audio_base_url': ('http://fixture.invalid', 'HTTPS_ORIGIN_REQUIRED'),
            'expected_mysql_ca_sha256': ('0' * 64, 'MYSQL_CA_HASH_MISMATCH'),
        }
        for field, (value, error) in invalid_settings.items():
            with self.subTest(field=field):
                settings = detached_config()
                settings[field] = value
                with self.assertRaisesRegex(d.DeployError, error):
                    d.validate(settings, 'll')

    def test_detached_runtime_keeps_auth_and_independent_tts(self):
        """원본 설정에 남아 있는 AI 값은 제외하고 별도 듣기 음성 설정을 유지한다."""
        settings = config()
        settings['ll_ai_enabled'] = False
        dedicated = {'LL_TTS_URL': 'http://172.18.0.1:18110', 'LL_TTS_TOKEN': 'fixture-token'}
        with tempfile.TemporaryDirectory() as temp, patch.object(d.os, 'geteuid', return_value=1000):
            with patch.object(d, 'shared_tts_env', return_value=dedicated):
                runtime = d.materialize(settings, Path(temp))
                migration = d.materialize(settings, Path(temp), migrate=True)

            env = dict(line.split('=', 1) for line in (runtime / 'runtime.env').read_text().splitlines())
            migration_env = (migration / 'runtime.env').read_text()
            self.assertTrue(set(AI_ENV).isdisjoint(env))
            self.assertTrue(all(name not in migration_env for name in AI_ENV))
            self.assertEqual(env['LL_INTERNAL_JWT_SECRET_BASE64'], settings['internal_jwt_key_base64'])
            self.assertEqual(env['LL_LEVEL_TEST_AUDIO_UPLOAD_BASE_URL'], settings['audio_base_url'])
            self.assertEqual(env['LL_TTS_URL'], dedicated['LL_TTS_URL'])
            self.assertEqual(env['LL_TTS_TOKEN'], dedicated['LL_TTS_TOKEN'])
            self.assertIn('sslMode=VERIFY_CA', env['DB_JDBC_URL'])
            self.assertEqual((runtime / 'runtime.env').stat().st_mode & 0o777, 0o600)

    def test_attached_runtime_keeps_the_existing_url_key_and_model(self):
        """연동된 LL은 기존 AI 설정값을 각 런타임 이름으로 전달한다."""
        settings = config()
        with tempfile.TemporaryDirectory() as temp, patch.object(d.os, 'geteuid', return_value=1000):
            with patch.object(d, 'shared_tts_env', return_value={}):
                runtime = d.materialize(settings, Path(temp))
            env = dict(line.split('=', 1) for line in (runtime / 'runtime.env').read_text().splitlines())

        self.assertEqual({name: env[name] for name in AI_ENV}, dict(
            zip(AI_ENV, (settings[field] for field in AI_FIELDS), strict=True)
        ))

    def test_chat_cannot_use_the_ll_switch_to_omit_ai_credentials(self):
        """CHAT은 LL 전용 플래그의 값과 무관하게 기존 자격 검사를 사용한다."""
        settings = config('chat')
        settings['ll_ai_enabled'] = False
        self.assertIs(d.validate(settings, 'chat'), settings)

        del settings['ai_api_key']
        with self.assertRaises(KeyError) as failure:
            d.validate(settings, 'chat')
        self.assertEqual(failure.exception.args, ('ai_api_key',))

    def exercise_release(self, settings, *, allow_probe):
        """실제 릴리스 제어 흐름에서 합성 Docker·인증서·소켓을 사용한다."""
        d.validate(settings, settings['service'])
        backend = FakeDocker()
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            token = root / 'token'
            token.write_text('fixture')
            with (
                patch.object(d, 'ROOT', root),
                patch.object(d, 'run', side_effect=backend.run),
                patch.object(d, 'inspect', side_effect=backend.inspect),
                patch.object(d, 'network'),
                patch.object(d, 'volume'),
                patch.object(d, 'ensure_redis'),
                patch.object(d, 'shared_tts_env', return_value={}),
                patch.object(d, 'assert_vm_role') as vm_role,
                patch.object(d, 'wait_ready', return_value=True),
                patch.object(d.os, 'geteuid', return_value=0),
                patch.object(d.os, 'chown'),
                patch('ssl.create_default_context') as ssl_context,
                patch('socket.create_connection', side_effect=None if allow_probe else OSError) as socket,
            ):
                error = None
                try:
                    d.deploy(settings, IMAGE, SHA, RID, token)
                except d.DeployError as failure:
                    error = str(failure)
            runtime = root / settings['service'] / 'releases' / RID
            receipt = json.loads((runtime / 'result.json').read_text())
            self.assertFalse(token.exists())
            self.assertFalse((runtime / 'migration').exists())
            self.assertFalse((runtime / 'registry').exists())
            vm_role.assert_called_once_with(settings)
            return error, receipt, backend, socket.call_args_list, ssl_context.call_args_list

    def test_detached_release_skips_ai_socket_and_reaches_readiness(self):
        """LL이 해제되면 AI를 호출하지 않고 DB 단계와 앱 준비 확인을 실행한다."""
        error, receipt, backend, sockets, contexts = self.exercise_release(detached_config(), allow_probe=False)

        self.assertIsNone(error)
        self.assertEqual(receipt['status'], 'DEPLOYED_READY')
        self.assertEqual(receipt['migration_state'], 'COMPLETED')
        self.assertTrue(backend.objects['translacat-ll']['State']['Running'])
        self.assertTrue(any(cmd[0] == 'curl' for cmd in backend.commands))
        self.assertEqual(sockets, [])
        self.assertEqual(contexts, [])

    def test_attached_ll_ai_probe_failure_keeps_previous_app_running(self):
        """연동된 LL은 AI TLS 소켓 장애를 배포 실패로 유지한다."""
        settings = config()
        error, receipt, backend, sockets, contexts = self.exercise_release(settings, allow_probe=False)

        self.assertEqual(error, 'REMOTE_HTTPS_PREFLIGHT_FAILED:ai_url')
        self.assertEqual(receipt['migration_state'], 'NOT_STARTED')
        self.assertEqual(backend.objects['translacat-ll']['Id'], 'previous')
        self.assertTrue(backend.objects['translacat-ll']['State']['Running'])
        self.assertEqual(len(sockets), 1)
        self.assertEqual(sockets[0].kwargs['timeout'], 8)
        self.assertEqual(Path(contexts[0].kwargs['cafile']).name, 'ca-bundle.pem')

    def test_chat_keeps_the_ai_and_be_probes_with_ll_flag_present(self):
        """CHAT의 승인된 구성은 기존 AI/BE 사전 검사 두 건을 유지한다."""
        settings = config('chat')
        settings['ll_ai_enabled'] = False
        error, receipt, _, sockets, contexts = self.exercise_release(settings, allow_probe=True)

        self.assertIsNone(error)
        self.assertEqual(receipt['status'], 'DEPLOYED_READY')
        self.assertEqual(len(sockets), 2)
        self.assertEqual(len(contexts), 1)
