"""오프라인 전송 계약: SSH·OCI·Docker를 실행하거나 비밀정보를 출력하지 않는다."""
import importlib.util
import os
import subprocess
import unittest
from pathlib import Path
from unittest.mock import patch

HERE = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ship', HERE / 'ship.py')
ship = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ship)
SECRET = 'SYNTHETIC_SECRET_DO_NOT_PRINT'


class CommandClassificationTests(unittest.TestCase):
    # 원격 명령의 실패 코드를 배포 실패로 분류하고 합성 자격 문자열이 진단에 나타나지 않는지 검증한다.
    def test_remote_command_nonzero_is_deployment_failure(self):
        # 준비: SSH 연결 후 원격 명령이 반환한 종료 코드를 재현한다.
        for exit_code in (1, 2, 127, 254):
            with self.subTest(exit_code=exit_code):
                result = subprocess.CompletedProcess(['ssh'], exit_code, SECRET, SECRET)
                with patch.object(ship.subprocess, 'run', return_value=result):
                    # 실행
                    with self.assertRaises(ship.RemoteDeploymentFailed) as caught:
                        ship.checked(['ssh', SECRET], remote_deployment=True)

                # 검증: 원격 실패에는 SSH 키 점검 안내를 붙이지 않는다.
                diagnostic = ship.release_failure_diagnostic(caught.exception)
                self.assertTrue(diagnostic.startswith('RELEASE_DEPLOYMENT_FAILED:'))
                self.assertNotIn('SSH', diagnostic)
                self.assertNotIn(SECRET, str(caught.exception))
                self.assertNotIn(SECRET, diagnostic)

    # SSH 연결 실패 코드와 로컬 시그널 종료가 전송 실패로 분류되는지 확인한다.
    def test_ssh_255_and_local_signal_are_transport_failures(self):
        # 준비
        for exit_code in (255, -15):
            with self.subTest(exit_code=exit_code):
                result = subprocess.CompletedProcess(['ssh'], exit_code, SECRET, SECRET)
                with patch.object(ship.subprocess, 'run', return_value=result):
                    # 실행
                    with self.assertRaises(RuntimeError) as caught:
                        ship.checked(['ssh', SECRET], remote_deployment=True)

                # 검증
                self.assertNotIsInstance(caught.exception, ship.RemoteDeploymentFailed)
                diagnostic = ship.release_failure_diagnostic(caught.exception)
                self.assertTrue(diagnostic.startswith('RELEASE_TRANSPORT_FAILED:'))
                self.assertNotIn(SECRET, diagnostic)

    # 파일 복사 실패가 원격 앱의 배포 실패로 분류되지 않는지 확인한다.
    def test_setup_command_failure_remains_transport_failure(self):
        # 준비: scp 실패를 원격 배포 명령의 실패로 해석하지 않는다.
        result = subprocess.CompletedProcess(['scp'], 1, SECRET, SECRET)
        with patch.object(ship.subprocess, 'run', return_value=result):
            # 실행
            with self.assertRaises(RuntimeError) as caught:
                ship.checked(['scp', SECRET])

        # 검증
        self.assertNotIsInstance(caught.exception, ship.RemoteDeploymentFailed)
        self.assertTrue(ship.release_failure_diagnostic(caught.exception).startswith('RELEASE_TRANSPORT_FAILED:'))
        self.assertNotIn(SECRET, str(caught.exception))

    # 타임아웃과 로컬 실행 예외의 상세가 사용자 진단에 노출되지 않는지 확인한다.
    def test_execution_errors_never_render_exception_details(self):
        # 준비: subprocess 예외에는 인자와 부분 출력이 포함될 수 있다.
        errors = (
            subprocess.TimeoutExpired(['ssh', SECRET], 1, output=SECRET, stderr=SECRET),
            OSError(SECRET),
        )
        for error in errors:
            with self.subTest(error=type(error).__name__):
                with patch.object(ship.subprocess, 'run', side_effect=error):
                    # 실행
                    with self.assertRaises(type(error)) as caught:
                        ship.checked(['ssh', SECRET], remote_deployment=True)

                # 검증
                diagnostic = ship.release_failure_diagnostic(caught.exception)
                self.assertTrue(diagnostic.startswith('RELEASE_TRANSPORT_FAILED:'))
                self.assertNotIn(SECRET, diagnostic)

    # 정상 명령의 캡처와 스트리밍 결과 및 호출 인자가 각 계약대로 유지되는지 확인한다.
    def test_success_retains_capture_and_streaming_contract(self):
        # 준비
        result = subprocess.CompletedProcess(['ssh'], 0, 'safe fixture output', '')
        with patch.object(ship.subprocess, 'run', return_value=result) as run:
            # 실행
            captured = ship.checked(['ssh'], remote_deployment=True)
            streamed = ship.checked(['ssh'], show=True, remote_deployment=True)

        # 검증
        self.assertEqual(captured, 'safe fixture output')
        self.assertEqual(streamed, '')
        self.assertTrue(run.call_args_list[0].kwargs['capture_output'])
        self.assertFalse(run.call_args_list[1].kwargs['capture_output'])


class MainCleanupTests(unittest.TestCase):
    # 합성 원격 실패에서 명령, 비밀 경로 정리 시도, 전용 에이전트 종료를 검증하고 실제 배포 인자를 반환한다.
    def exercise(self, recovery=False):
        # 준비: 실제 프로세스 대신 성공한 연결과 실패한 배포를 재현한다.
        environment = {
            'GITHUB_SHA': 'a' * 40,
            'GITHUB_RUN_ID': '123',
            'GITHUB_RUN_ATTEMPT': '1',
            'OCI_HOST': '203.0.113.10',
            'OCI_USERNAME': 'ubuntu',
            'RUNTIME_CONFIG_JSON': '{"service":"ll","public_url":"https://203.0.113.10:8443"}',
            'GITHUB_ACTOR': 'fixture-owner',
            'GHCR_TOKEN': SECRET,
            'SSH_KNOWN_HOSTS': 'fixture-host ssh-ed25519 fixture-public-key',
            'SSH_PRIVATE_KEY': SECRET,
        }
        calls = []

        # 에이전트 시작과 배포 종료를 가짜 응답으로 분리하고 나머지 명령은 호출 기록에만 쌓는다.
        def checked(argv, **kwargs):
            calls.append((argv, kwargs))
            if argv[0] == 'ssh-agent':
                return 'SSH_AUTH_SOCK=/fixture/socket; SSH_AGENT_PID=123;'
            if kwargs.get('remote_deployment'):
                raise ship.RemoteDeploymentFailed(SECRET)
            return ''

        # 후보는 항상 고정하고 recovery의 포함 여부만 바꿔 공통 정리 동작을 비교한다.
        argv=['ship.py','--service','ll','--image','ghcr.io/owner/ll@sha256:'+'b'*64]
        if recovery:
            argv += ['--recovery-image','ghcr.io/owner/ll@sha256:'+'d'*64,'--recovery-sha','c'*40]
        with patch.dict(os.environ, environment, clear=True), \
                patch.object(ship.sys, 'argv', argv), \
                patch.object(ship, 'checked', side_effect=checked), \
                patch.object(ship.os, 'kill') as kill:
            # 실행
            with self.assertRaises(ship.RemoteDeploymentFailed) as caught:
                ship.main()

        # 검증: 배포 실패 뒤에도 원격 비밀 파일 삭제와 ssh-agent 종료를 시도한다.
        deployment = next(call for call in calls if call[1].get('remote_deployment'))
        self.assertTrue(deployment[1]['show'])
        self.assertEqual(deployment[1]['timeout'], 2400)
        cleanup = calls[-1]
        self.assertEqual(cleanup[0][0], 'ssh')
        self.assertIn('rm -f ', cleanup[0][-1])
        self.assertIn('/runtime.json ', cleanup[0][-1])
        self.assertIn('/registry-token', cleanup[0][-1])
        self.assertFalse(cleanup[1].get('remote_deployment', False))
        kill.assert_called_once_with(123, 15)
        self.assertNotIn(SECRET, ship.release_failure_diagnostic(caught.exception))
        return deployment[0][-1]

    def test_remote_failure_preserves_secret_cleanup_and_agent_shutdown(self):
        command=self.exercise()
        self.assertNotIn('--recovery-image',command)

    # 고정 복구 쌍이 원격 명령으로 전달되고 동일한 임시 자격 정리 계약을 지키는지 확인한다.
    def test_explicit_recovery_pair_forwarded_without_changing_cleanup(self):
        command=self.exercise(recovery=True)
        self.assertIn('--recovery-image ghcr.io/owner/ll@sha256:'+'d'*64,command)
        self.assertIn('--recovery-sha '+'c'*40,command)

    # 불완전하거나 후보와 겹치는 복구 쌍을 환경 비밀과 전송 전 단계에서 거절하는지 확인한다.
    def test_invalid_recovery_pair_never_starts_ssh_or_reads_secrets(self):
        env={'GITHUB_SHA':'a'*40,'GITHUB_RUN_ID':'123','GITHUB_RUN_ATTEMPT':'1'}
        for pair in [
            ['--recovery-image','image:latest','--recovery-sha','c'*40],
            ['--recovery-image','ghcr.io/owner/ll@sha256:'+'d'*64],
            ['--recovery-sha','c'*40],
            ['--recovery-image','ghcr.io/owner/ll@sha256:'+'b'*64,'--recovery-sha','c'*40],
            ['--recovery-image','ghcr.io/owner/ll@sha256:'+'d'*64,'--recovery-sha','a'*40],
        ]:
            argv=['ship.py','--service','ll','--image','ghcr.io/owner/ll@sha256:'+'b'*64]+pair
            with self.subTest(pair=pair),patch.dict(os.environ,env,clear=True),patch.object(ship.sys,'argv',argv),patch.object(ship,'checked') as checked:
                with self.assertRaises(RuntimeError): ship.main()
                checked.assert_not_called()


if __name__ == '__main__':
    unittest.main()
