#!/usr/bin/env python3
"""GitHub runner -> optional BE ProxyJump -> OCI. No secret is interpolated into a shell script."""
import argparse, ipaddress, json, os, re, shlex, shutil, subprocess, sys, tempfile
from pathlib import Path
from urllib.parse import urlparse

class RemoteDeploymentFailed(RuntimeError):
    """SSH 연결 이후 원격 배포 명령이 실패했다."""

# 전송 또는 원격 배포 명령을 지정한 시간 안에 실행한다. 캡처 모드는 stdout, 스트리밍 모드는 빈 문자열을 반환한다.
def checked(argv, *, env=None, timeout=1800, input=None, show=False, remote_deployment=False):
    p=subprocess.run(argv,env=env,input=input,text=True,capture_output=not show,timeout=timeout)

    # 작업 종류와 종료 상태를 함께 판정해 원격 앱 실패와 전송 연결 장애를 구분한다.
    if p.returncode:
        # SSH의 255와 로컬 실행 오류는 원격 배포 명령의 종료 코드와 구분한다.
        if remote_deployment and 0 < p.returncode < 255:
            raise RemoteDeploymentFailed('remote deployment exit='+str(p.returncode))
        raise RuntimeError('transport command exit='+str(p.returncode))
    return '' if show else p.stdout

def release_failure_diagnostic(error):
    # 예외 메시지·명령 인자·출력에는 자격증명이 포함될 수 있어 출력하지 않는다.
    if isinstance(error,RemoteDeploymentFailed):
        return 'RELEASE_DEPLOYMENT_FAILED: remote deployment command failed; check deployment diagnostics above.'
    return 'RELEASE_TRANSPORT_FAILED: '+type(error).__name__+'; check SSH path/key/known_hosts and deployment status.'

# CI 릴리스 식별자와 이미지를 확인한 후 승인된 호스트에 설정을 보내 원격 배포를 호출한다. 임시 자료는 종료 시 정리한다.
def main():
    ap=argparse.ArgumentParser();ap.add_argument('--service',choices=['ll','chat'],required=True)
    ap.add_argument('--image',required=True)
    ap.add_argument('--recovery-image');ap.add_argument('--recovery-sha');a=ap.parse_args()
    sha=os.environ['GITHUB_SHA'];runid=os.environ['GITHUB_RUN_ID'];attempt=os.environ['GITHUB_RUN_ATTEMPT']
    if not re.fullmatch('[0-9a-f]{40}',sha) or not runid.isdigit() or not attempt.isdigit(): raise RuntimeError('invalid release identity')
    if not re.fullmatch(r'ghcr\.io/[a-z0-9_.-]+/[a-z0-9_.-]+@sha256:[0-9a-f]{64}',a.image): raise RuntimeError('immutable image required')
    # 복구 선택은 SSH/비밀 파일을 만들기 전에 동일한 불변 계약으로 검증한다.
    if bool(a.recovery_image)!=bool(a.recovery_sha): raise RuntimeError('recovery image and SHA required together')
    if a.recovery_image:
        if a.service!='ll': raise RuntimeError('recovery image only supported for LL')
        if not re.fullmatch(r'ghcr\.io/[a-z0-9_.-]+/[a-z0-9_.-]+@sha256:[0-9a-f]{64}',a.recovery_image): raise RuntimeError('immutable recovery image required')
        if not re.fullmatch('[0-9a-f]{40}',a.recovery_sha): raise RuntimeError('invalid recovery SHA')
        if a.recovery_image.split('@')[1]==a.image.split('@')[1] or a.recovery_sha==sha: raise RuntimeError('recovery must differ from candidate')

    # 이미지 쌍 검증 뒤 대상 환경과 릴리스 경로를 확정한다. 검증 실패에는 임시 파일이나 SSH 세션을 만들 필요가 없다.
    host=str(ipaddress.IPv4Address(os.environ['OCI_HOST'])); user=os.environ.get('OCI_USERNAME','ubuntu')
    if user!='ubuntu': raise RuntimeError('this package requires reviewed ubuntu sudo access')
    release=f'{sha}-{runid}-{attempt}';remote=f'/home/ubuntu/.local/translacat-incoming/{release}'
    env=dict(os.environ);agent_pid=None
    with tempfile.TemporaryDirectory(prefix='tc-release-') as tmp:
        tmp=Path(tmp);os.chmod(tmp,0o700)
        # 자격 자료를 릴리스의 임시 폴더 안에 제한 권한으로 기록하고 전송에서 참조할 경로만 반환한다.
        def secret(name,value):
            p=tmp/name;p.write_text(value,encoding='utf-8');p.chmod(0o600);return p

        # 서비스와 공개 호스트가 선택한 대상과 맞아야 전송에 필요한 파일을 만들 수 있다.
        config=json.loads(os.environ['RUNTIME_CONFIG_JSON'])
        if config.get('service')!=a.service: raise RuntimeError('runtime service mismatch')
        if urlparse(config.get('public_url','')).hostname!=host: raise RuntimeError('runtime public URL must match OCI_HOST')
        # Registry identity is derived from this workflow, not from an uploaded password.
        config['registry_user']=os.environ['GITHUB_ACTOR']
        runtime=secret('runtime.json',json.dumps(config,ensure_ascii=False))
        token=secret('registry-token',os.environ['GHCR_TOKEN'])
        secret('known_hosts',os.environ['SSH_KNOWN_HOSTS'].strip()+'\n')
        if 'PRIVATE KEY' in os.environ['SSH_KNOWN_HOSTS']: raise RuntimeError('known_hosts must contain server public host keys only')
        key=secret('target-key',os.environ['SSH_PRIVATE_KEY'].rstrip()+'\n')
        ask=tmp/'askpass.sh';ask.write_text('#!/bin/sh\nprintf "%s\\n" "$TC_KEY_PASSPHRASE"\n');ask.chmod(0o700)

        # 전송을 시작하기 전에 이 릴리스 범위의 에이전트와 호스트 검증 설정을 준비한다.
        out=checked(['ssh-agent','-s'])
        env['SSH_AUTH_SOCK']=re.search(r'SSH_AUTH_SOCK=([^;]+);',out).group(1)
        agent_pid=int(re.search(r'SSH_AGENT_PID=(\d+);',out).group(1))
        env.update(SSH_ASKPASS=str(ask),SSH_ASKPASS_REQUIRE='force',DISPLAY='unused:0',TC_KEY_PASSPHRASE=os.environ.get('SSH_PASSPHRASE',''))
        try:
            checked(['ssh-add',str(key)],env=env,timeout=30,input='')
            # Separate target and jump keys. Agent forwarding is never enabled.
            common=f'''  User ubuntu
  Port 22
  BatchMode yes
  IdentitiesOnly yes
  StrictHostKeyChecking yes
  UserKnownHostsFile {tmp}/known_hosts
  GlobalKnownHostsFile /dev/null
  UpdateHostKeys no
  ForwardAgent no
  ConnectTimeout 15
  ServerAliveInterval 20
  ServerAliveCountMax 3
'''
            text=f'Host target\n  HostName {host}\n  IdentityFile {key}\n'+common
            jump=os.environ.get('BE_JUMP_HOST','').strip()
            if jump:
                jump=str(ipaddress.IPv4Address(jump));jk=secret('jump-key',os.environ['BE_JUMP_PRIVATE_KEY'].rstrip()+'\n')
                env['TC_KEY_PASSPHRASE']=os.environ.get('BE_JUMP_PASSPHRASE','')
                checked(['ssh-add',str(jk)],env=env,timeout=30,input='')
                text+='  ProxyJump jump\nHost jump\n  HostName '+jump+'\n  IdentityFile '+str(jk)+'\n'+common
            secret('ssh_config',text)

            # 같은 SSH 구성으로 전송 경로를 먼저 준비하고 파일을 복사한 다음 원격 명령을 호출한다.
            ssh=['ssh','-F',str(tmp/'ssh_config')]
            checked(ssh+['target','umask 077; mkdir -p '+remote],env=env,timeout=45)
            checked(['scp','-q','-F',str(tmp/'ssh_config'),str(runtime),str(token),'deploy/oci/deploy.py','target:'+remote+'/'],env=env,timeout=60)
            command=['sudo','-n','python3',remote+'/deploy.py','--service',a.service,'--config',remote+'/runtime.json',
                '--image',a.image,'--sha',sha,'--release-id',release,'--registry-token',remote+'/registry-token']
            if a.recovery_image:
                command += ['--recovery-image',a.recovery_image,'--recovery-sha',a.recovery_sha]
            # deploy.py only emits allowlisted diagnostics; no remote docker/SQL output is streamed.
            checked(ssh+['target',shlex.join(command)],env=env,timeout=2400,show=True,remote_deployment=True)

        # 성공과 실패 모두에서 이 릴리스의 원격 임시 파일 제거를 시도하고 전용 에이전트를 종료한다.
        finally:
            try: checked(['ssh','-F',str(tmp/'ssh_config'),'target','rm -f '+remote+'/runtime.json '+remote+'/registry-token'],env=env,timeout=30)
            except Exception: pass
            if agent_pid:
                try: os.kill(agent_pid,15)
                except ProcessLookupError: pass
    return 0
if __name__=='__main__':
    try: sys.exit(main())
    except Exception as e:
        print(release_failure_diagnostic(e),file=sys.stderr)
        sys.exit(1)
