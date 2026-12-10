#!/usr/bin/env python3
"""로컬 smoke용 단기 토큰 생성. 운영 로그인/사용자 검증을 대신하는 서버 API가 아니다."""
from __future__ import annotations
import argparse
import base64
import hashlib
import hmac
import json
import os
import sys
import time


def encode(value: bytes) -> str:
    return base64.urlsafe_b64encode(value).decode("ascii").rstrip("=")


# 로컬 확인에 쓰는 내부 토큰을 반환한다. 사용자 번호·키 길이·수명이 허용 범위를 벗어나면 ValueError를 발생시킨다.
def mint(user_id: int, admin: bool, key: bytes, now: int, ttl: int, issuer: str, audience: str) -> str:
    if not 1 <= user_id <= 9223372036854775807:
        raise ValueError("user-id는 양수 Long 범위여야 합니다.")
    if not 32 <= len(key) <= 128 or not 1 <= ttl <= 120:
        raise ValueError("키 길이 또는 TTL이 유효하지 않습니다.")

    # 범위를 확인한 뒤 발급 시각과 만료 시각을 같은 입력 시각에서 계산한다.
    payload = {"iss": issuer, "aud": audience, "sub": str(user_id), "service": "translacat-be",
               "tokenUse": "ll-internal", "roles": ["ADMIN" if admin else "USER"], "iat": now, "exp": now + ttl}
    header = {"alg": "HS256", "typ": "JWT"}
    parts = [encode(json.dumps(value, separators=(",", ":")).encode()) for value in (header, payload)]

    # 헤더와 본문을 먼저 고정해 서명에 사용하는 표현과 출력하는 값을 일치시킨다.
    signing = ".".join(parts).encode("ascii")
    return signing.decode("ascii") + "." + encode(hmac.new(key, signing, hashlib.sha256).digest())


# 명령줄 인자와 로컬 환경에서 입력을 읽어 테스트 토큰을 출력한다. 유효성 실패는 오류 코드 2로 끝낸다.
def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--user-id", type=int, required=True)
    parser.add_argument("--admin", action="store_true")
    parser.add_argument("--ttl", type=int, default=60)
    parser.add_argument("--issuer", default="translacat-be")
    parser.add_argument("--audience", default="translacat-ll")
    args = parser.parse_args()

    # 키는 환경에서만 읽고 실패 메시지에는 받은 원문이나 예외 내용을 포함하지 않는다.
    try:
        key = base64.b64decode(os.environ.get("LL_INTERNAL_JWT_SECRET_BASE64", ""), validate=True)
        print(mint(args.user_id, args.admin, key, int(time.time()), args.ttl, args.issuer, args.audience))
    except (ValueError, TypeError) as error:
        print("내부 토큰 생성 실패: 키 환경변수와 입력 범위를 확인해 주세요.", file=sys.stderr)
        raise SystemExit(2) from None


if __name__ == "__main__":
    main()
