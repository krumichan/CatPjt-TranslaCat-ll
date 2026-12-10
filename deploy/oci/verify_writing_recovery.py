#!/usr/bin/env python3
"""Offline admission and opt-in isolated schema recovery proof. Never adopts existing resources."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import secrets
import subprocess
import sys
import time
import uuid
from pathlib import Path

OWNER = "translacat-writing-recovery-v1"
CAPABILITY = "io.translacat.ll.database-validation"
BASE_REVISION = "61224432a166c8582341a83d9c85ac090832eb37"
POLICY = "curated-writing-feedback-v14"
CONFIG_HASHES = {
    "src/main/resources/application.yaml": "20ed92b2e46ee5a6f9881b08b25fbaeef915361e1af3446f23cfb5a71a76b53f",
    "config/application-prod.yaml": "08b645ae807d31edb797e32c27e72fe2f7653f14735927c21ea2cab748ce97fe",
}
DISABLED_FLAGS = {"curatedEnabled", "feedbackEnabled", "qaOnly", "variableNEnabled"}
ARTIFACT_ROOT = Path(__file__).resolve().parents[3] / ".codex-workspace/verification/shared/writing-production-release-20261018/rollback-fix"
SHA256 = re.compile(r"[0-9a-f]{64}")
REVISION = re.compile(r"[0-9a-f]{40}")
PIN = re.compile(r"(?:sha256:[0-9a-f]{64}|[a-z0-9][a-z0-9./:_-]*@sha256:[0-9a-f]{64})")


class RecoveryError(Exception):
    def __init__(self, code, evidence=None):
        super().__init__(code)
        self.evidence = evidence or {}


def need(condition, code):
    if not condition:
        raise RecoveryError(code)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()


# 실제 경로가 승인된 아티팩트 루트 안에 있을 때만 반환하고, 벗어나면 고정 오류로 거절한다.
def confined(path, root):
    resolved = Path(path).resolve()
    need(resolved.is_relative_to(root.resolve()), "ARTIFACT_PATH_OUTSIDE_OWNED_ROOT")
    return resolved


def file_sha(path):
    return sha(path.read_bytes())


# 이미지 매니페스트를 역할별로 검사한다. 앱 역할은 고정 이미지에 더해 커밋과 비활성 운용 모드도 요구한다.
def image_spec(value, name, *, revision=True):
    keys = {"image", "expectedImageId", "expectedRevision", "runtimeOperatingMode"} if revision else {"image", "expectedImageId"}
    need(isinstance(value, dict) and set(value) == keys, "INVALID_IMAGE_FIELDS:" + name)
    need(isinstance(value["image"], str) and PIN.fullmatch(value["image"]), "IMMUTABLE_IMAGE_REQUIRED:" + name)
    need(re.fullmatch(r"sha256:[0-9a-f]{64}", value["expectedImageId"]) is not None, "IMAGE_ID_REQUIRED:" + name)

    # 이미지 참조의 형식을 확인한 뒤 앱 역할에 한해 고정 커밋과 운영 조건을 대조한다.
    if revision:
        need(REVISION.fullmatch(value["expectedRevision"]) is not None, "REVISION_REQUIRED:" + name)
        mode = value["runtimeOperatingMode"]
        need(isinstance(mode, dict) and set(mode) == DISABLED_FLAGS | {"mode"}
             and mode["mode"] == "CURATED_DISABLED"
             and all(mode[key] is False for key in DISABLED_FLAGS),
             "CURATED_DISABLED_OPERATING_MODE_REQUIRED:" + name)
    return value


# 소스 파일 원본 바이트, 경로 집합, 공개 설정의 고정값을 검증해 복구 이미지 출처의 증빙을 반환한다.
def source_proof(path, expected_sha, root, expected_revision):
    # 복구 context의 전체 경로집합과 각 바이트를 묶는다. 선언하지 않은 파일도 거절한다.
    need(SHA256.fullmatch(expected_sha) is not None and file_sha(path) == expected_sha, "SOURCE_MANIFEST_HASH_MISMATCH")
    doc = json.loads(path.read_text(encoding="utf-8"))
    need(
        set(doc) == {
            "baseRevision", "revision", "sourceRoot", "exactPatchPaths", "files",
            "operatingConditions", "canonicalConfigSha256"
        },
        "SOURCE_MANIFEST_FIELDS"
    )
    need(doc["baseRevision"] == BASE_REVISION and doc["revision"] == expected_revision, "SOURCE_REVISION_MISMATCH")
    conditions = doc["operatingConditions"]
    need(isinstance(conditions, dict) and set(conditions) == DISABLED_FLAGS
         and all(conditions[key] is False for key in DISABLED_FLAGS),
         "SOURCE_OPERATING_CONDITIONS_REQUIRED")
    need(doc["canonicalConfigSha256"] == CONFIG_HASHES, "CANONICAL_CONFIG_PINS_MISMATCH")
    source_root = confined(doc["sourceRoot"], root)
    need(source_root.is_dir(), "SOURCE_ROOT_MISSING")
    files = doc["files"]
    need(isinstance(files, list) and files, "EMPTY_SOURCE_MANIFEST")

    # 선언된 경로와 해시를 먼저 검사한다. 이후 디렉터리를 다시 세어 매니페스트에서 빠진 파일도 잡는다.
    seen = set()
    for row in files:
        need(isinstance(row, dict) and set(row) == {"path", "sha256"}, "SOURCE_FILE_FIELDS")
        rel = row["path"]
        need(isinstance(rel, str) and rel and "\\" not in rel and not Path(rel).is_absolute(), "INVALID_SOURCE_PATH")
        current = confined(source_root / rel, source_root)
        need(not current.is_symlink() and rel not in seen, "DUPLICATE_OR_LINK_SOURCE")
        need(current.is_file() and SHA256.fullmatch(row["sha256"]) and file_sha(current) == row["sha256"], "SOURCE_FILE_HASH_MISMATCH")
        seen.add(rel)
    actual = set()
    for current in source_root.rglob("*"):
        need(not current.is_symlink(), "SOURCE_LINK_FORBIDDEN")
        if current.is_file():
            actual.add(current.relative_to(source_root).as_posix())
    need(actual == seen, "SOURCE_PATH_SET_MISMATCH")
    # 공개 설정 pin만 CRLF를 LF로 정규화한다. 위 파일 manifest는 원본 바이트 SHA를 그대로 검사한다.
    for rel, expected in CONFIG_HASHES.items():
        need(rel in seen and sha((source_root / rel).read_bytes().replace(b"\r\n", b"\n")) == expected, "CANONICAL_CONFIG_BYTES_MISMATCH")
    patches = doc["exactPatchPaths"]
    need(isinstance(patches, list) and patches and len(set(patches)) == len(patches) and set(patches) <= seen, "PATCH_PATH_SET_INVALID")
    return {"sha256": expected_sha, "baseRevision": BASE_REVISION, "revision": expected_revision,
            "fileCount": len(seen), "exactPatchPaths": patches, "operatingConditions": conditions, "canonicalConfigSha256": CONFIG_HASHES,
            "imageConfigurationStatus": "NOT_RUN_REQUIRES_DEPLOYMENT_PREFLIGHT"}


# Docker 호출 전에 입력·소스·테스트 CA가 격리 스키마 증명 계약을 만족하는지 확인한다.
def admission(manifest_path, artifact_root):
    # 실제 자격 파일·운영 주소·임의 Docker 인자는 받지 않는다.
    manifest_path = confined(manifest_path, artifact_root)
    doc = json.loads(manifest_path.read_text(encoding="utf-8"))
    need(set(doc) == {"schemaVersion", "mode", "sourceManifestPath", "sourceManifestSha256",
                      "candidate", "recovery", "mysql", "testCa", "expected"}, "MANIFEST_FIELDS")
    need(doc["schemaVersion"] == 1 and doc["mode"] == "schema-only", "UNSUPPORTED_PROOF_MODE")
    candidate = image_spec(doc["candidate"], "candidate")
    recovery = image_spec(doc["recovery"], "recovery")
    image_spec(doc["mysql"], "mysql", revision=False)
    need(candidate["image"] != recovery["image"] and candidate["expectedImageId"] != recovery["expectedImageId"]
         and candidate["expectedRevision"] != recovery["expectedRevision"], "SAME_IMAGE_FALLBACK_FORBIDDEN")
    need(doc["expected"] == {"schemaVersion": 41, "migrationCount": 40, "tableCount": 69}, "SCHEMA_EXPECTATION_MISMATCH")
    source = source_proof(confined(doc["sourceManifestPath"], artifact_root), doc["sourceManifestSha256"],
                          artifact_root, recovery["expectedRevision"])

    # 소스의 운용 조건을 확정한 뒤 지정 경로 안의 공개 테스트 인증서만 증빙에 포함한다.
    ca = doc["testCa"]
    need(isinstance(ca, dict) and set(ca) == {"path", "sha256"}, "CA_FIELDS")
    ca_path = confined(ca["path"], artifact_root)
    ca_bytes = ca_path.read_bytes()
    need(SHA256.fullmatch(ca["sha256"]) and sha(ca_bytes) == ca["sha256"], "TEST_PUBLIC_CA_HASH_MISMATCH")
    need(ca_bytes.count(b"-----BEGIN CERTIFICATE-----") == 1 and b"PRIVATE KEY" not in ca_bytes, "PUBLIC_TEST_CA_REQUIRED")
    return doc, {"manifestSha256": file_sha(manifest_path), "source": source, "testCaSha256": ca["sha256"]}


# 원본 바이트 해시가 있으면 보존하고, 없으면 결과 텍스트의 UTF-8 바이트로 비교용 지문을 만든다.
def output_hashes(result):
    pinned = getattr(result, "output_byte_hashes", None)
    if pinned is not None:
        return dict(pinned)
    return {"stdoutSha256": sha(result.stdout.encode("utf-8")),
            "stderrSha256": sha(result.stderr.encode("utf-8"))}


# DB 출력에서 허용된 진단 유형과 SQL 메타데이터만 추려 영수증용 값으로 반환한다.
def safe_database_diagnostics(stdout, stderr):
    # 원문 문장 대신 기존 Main의 고정 타입·분류·SQL 메타데이터만 수집한다.
    classes = {
        "IllegalStateException", "IllegalArgumentException", "RuntimeException",
        "FlywayException", "FlywayValidateException", "FlywayMigrateException", "FlywaySqlException",
        "PoolInitializationException", "SQLException", "SQLInvalidAuthorizationSpecException",
        "SQLNonTransientConnectionException", "SQLTransientConnectionException", "SQLTimeoutException",
        "CommunicationsException", "CJCommunicationsException", "SocketException",
        "SocketTimeoutException", "UnknownHostException", "SSLException", "SSLHandshakeException",
    }
    categories = {"TLS", "AUTHENTICATION", "TIMEOUT", "CONNECTION", "SCHEMA_OR_MIGRATION", "UNKNOWN"}
    # 허용 목록을 먼저 확정하고 두 스트림을 같은 규칙으로 읽어 임의 진단 문자열이 영수증에 섞이지 않게 한다.
    diagnostics = {"classes": [], "categories": [], "sqlStates": [], "sqlCodes": []}
    for line in (stdout + "\n" + stderr).splitlines():
        match = re.fullmatch(r"LL_MIGRATION_(?:FAILED|CAUSE_[0-8]): ([A-Za-z][A-Za-z0-9_$]{0,99})", line)
        if match:
            value = match[1] if match[1] in classes else "OTHER"
            if value not in diagnostics["classes"]:
                diagnostics["classes"].append(value)
            continue
        match = re.fullmatch(r"LL_MIGRATION_CATEGORY: ([A-Z_]+)", line)
        if match and match[1] in categories:
            diagnostics["categories"].append(match[1])
            continue
        match = re.fullmatch(r"LL_MIGRATION_SQLSTATE_[0-8]: ([A-Za-z0-9]{5})", line)
        if match:
            diagnostics["sqlStates"].append(match[1])
            continue
        match = re.fullmatch(r"LL_MIGRATION_SQLCODE_[0-8]: (-?[0-9]{1,10})", line)
        if match and -(2 ** 31) <= int(match[1]) < 2 ** 31:
            diagnostics["sqlCodes"].append(int(match[1]))
    return diagnostics


class Docker:
    # Docker 명령을 제한 시간 안에 실행한다. 반환값은 디코딩한 출력과 바이트 해시이며 오류 증빙에는 원문을 넣지 않는다.
    def run(self, args, *, data=None, timeout=120, check=True):
        # Windows text-mode stdin의 LF→CRLF 변환을 막는다. 출력 SHA도 변환 전 bytes에 고정한다.
        wire_data = data.encode("utf-8") if isinstance(data, str) else data
        need(wire_data is None or isinstance(wire_data, bytes), "DOCKER_INPUT_MUST_BE_UTF8_BYTES")
        try:
            raw = subprocess.run(["docker", *args], input=wire_data, stdout=subprocess.PIPE,
                                 stderr=subprocess.PIPE, text=False, timeout=timeout)
        except (OSError, subprocess.TimeoutExpired):
            raise RecoveryError("DOCKER_UNAVAILABLE_OR_TIMEOUT") from None

        # 디코딩이 실패해도 원본 출력의 동일성을 검증할 수 있게 먼저 지문을 만든다.
        hashes = {"stdoutSha256": sha(raw.stdout), "stderrSha256": sha(raw.stderr)}
        try:
            # DB snapshot stdout에는 개행/대체 문자 정규화를 하지 않는다.
            stdout = raw.stdout.decode("utf-8", errors="strict")
        except UnicodeDecodeError:
            raise RecoveryError("DOCKER_STDOUT_NOT_UTF8", {
                "command": args[0], "exitCode": raw.returncode, "stdoutDecodeFailed": True,
                "diagnostics": safe_database_diagnostics("", raw.stderr.decode("utf-8", errors="replace")),
                **hashes,
            }) from None
        stderr = raw.stderr.decode("utf-8", errors="replace")
        result = subprocess.CompletedProcess(raw.args, raw.returncode, stdout, stderr)
        result.output_byte_hashes = hashes
        if check and result.returncode != 0:
            # argv·SQL·드라이버 원문은 노출하지 않고 bytes SHA와 종료 코드만 보존한다.
            raise RecoveryError("DOCKER_COMMAND_FAILED:" + args[0] + ":" + str(result.returncode),
                                {"command": args[0], "exitCode": result.returncode, **hashes})
        return result

    # Docker 종류와 식별자를 받아 정확히 한 검사 레코드만 반환한다. 누락되거나 여러 건이면 거절한다.
    def inspect(self, kind, target):
        result = self.run([kind, "inspect", target])
        rows = json.loads(result.stdout)
        need(isinstance(rows, list) and len(rows) == 1, "INVALID_DOCKER_INSPECT")
        return rows[0]

# 로컬에 있는 불변 이미지를 조회해 ID, 커밋, 검증 기능, 저장소 지문을 역할 명세와 대조한다.
def verify_image(docker, spec, name):
    info = docker.inspect("image", spec["image"])
    need(info.get("Id") == spec["expectedImageId"], "IMAGE_ID_MISMATCH:" + name)
    if "expectedRevision" in spec:
        labels = info.get("Config", {}).get("Labels") or {}
        need(labels.get("org.opencontainers.image.revision") == spec["expectedRevision"], "OCI_REVISION_MISMATCH:" + name)
        need(labels.get(CAPABILITY) == "strict-v1", "VALIDATE_CAPABILITY_REQUIRED:" + name)
    # 이미지 ID와 요청한 registry digest는 서로 다른 식별자이므로 둘 다 보존한다.
    if "@" in spec["image"]:
        need(spec["image"] in (info.get("RepoDigests") or []), "REPOSITORY_DIGEST_MISMATCH:" + name)
    return {"requestedImage": spec["image"], "imageId": info["Id"],
            "repoDigests": sorted(info.get("RepoDigests") or []),
            "runtimeOperatingMode": spec.get("runtimeOperatingMode"),
            "imageConfigurationStatus": "NOT_RUN_REQUIRES_DEPLOYMENT_PREFLIGHT",
            "labels": {key: value for key, value in (info.get("Config", {}).get("Labels") or {}).items()
                       if key in {CAPABILITY, "org.opencontainers.image.revision"}}}


# 읽기 전용 검사 출력에서 완료 표시와 스키마 버전을 확인한다. 적용된 마이그레이션이 있으면 실패로 처리한다.
def parse_validation(stdout):
    need(len(re.findall(r"(?m)^LL_DATABASE_VALIDATION_COMPLETE$", stdout)) == 1, "VALIDATION_MARKER_MISSING_OR_DUPLICATE")
    versions = re.findall(r"(?m)^LL_DATABASE_SCHEMA_VERSION: ([0-9]{1,9})$", stdout)
    executions = re.findall(r"(?m)^LL_DATABASE_MIGRATIONS_EXECUTED: ([0-9]+)$", stdout)
    need(len(versions) == 1 and int(versions[0]) == 41, "VALIDATION_SCHEMA_NOT_41")

    # 스키마가 맞더라도 완료 메시지가 마이그레이션 실행을 숨기지 않는지 따로 확인한다.
    need(executions == ["0"], "VALIDATION_APPLIED_MIGRATIONS")
    need("LL_MIGRATION_COMPLETE" not in stdout, "VALIDATION_RAN_MIGRATE")
    return {"schemaVersion": 41, "migrationsExecuted": 0}


# 격리 DB에 넣는 합성 데이터 SQL과 결과 JSON을 함께 반환한다. 결과를 같은 바이트로 인코딩해 저장·비교한다.
def synthetic_seed_sql():
    # 이 자료는 실제 사용자·답안과 무관하며 FK/CHECK 및 저장 JSON 보존만 검증한다.
    h = "a" * 64
    result = {"policyVersion": POLICY, "resultPolicy": "REFERENCE_ONLY", "fixtureKind": "SYNTHETIC_RECOVERY_V14",
              "requirementCoverage": [], "necessaryCorrections": [], "optionalImprovements": []}
    packed = canonical(result)
    hex_json = "CONVERT(0x" + packed.hex() + " USING utf8mb4)"
    sql = f"""
INSERT INTO language_learning_learner(user_id,status,identity_version,created_at,updated_at) VALUES(910000001,'ACTIVE',0,NOW(6),NOW(6));
INSERT INTO language_learning_curated_writing_catalog(id,version,content_hash,release_id,review_status,origin_language,learning_language,writing_type,target_band,semantic_key,topic_key,content_json,created_at,updated_at)
VALUES('recovery-synthetic',1,'{h}','recovery-synthetic','AUTO_REVIEWED','ko','ja','GUIDED',2,'recovery-synthetic','recovery-synthetic',JSON_OBJECT(),NOW(6),NOW(6));
INSERT INTO language_learning_curated_writing_set(id,user_id,learning_date,writing_type,policy_version,result_policy,release_id,origin_language,learning_language,base_band,status,target_item_count,planned_slots_json,created_at,updated_at)
VALUES(910000001,910000001,'2026-10-18','GUIDED','curated-writing-variable-n-v1','REFERENCE_ONLY','recovery-synthetic','ko','ja',2,'COMPLETED',1,JSON_ARRAY(),NOW(6),NOW(6));
INSERT INTO language_learning_curated_writing_item(id,set_id,user_id,item_order,difficulty,target_band,catalog_id,catalog_version,content_hash,semantic_key,public_json,private_json,content_revision,item_policy_version,created_at,updated_at)
VALUES(910000001,910000001,910000001,1,'NORMAL',2,'recovery-synthetic',1,'{h}','recovery-synthetic',JSON_OBJECT(),JSON_OBJECT(),'{h}','curated-writing-variable-n-v1',NOW(6),NOW(6));
INSERT INTO language_learning_curated_writing_answer(id,item_id,user_id,attempt_date,answer_text,content_revision,submitted_at)
VALUES(910000001,910000001,910000001,'2026-10-18','SYNTHETIC_RECOVERY_ANSWER','{h}',NOW(6));
INSERT INTO language_learning_curated_writing_feedback(answer_id,item_id,set_id,user_id,policy_version,status,answer_hash,content_revision,source_hash,request_hash,result_json,result_hash,created_at,updated_at)
VALUES(910000001,910000001,910000001,910000001,'{POLICY}','SUCCEEDED','{h}','{h}','{h}','{h}',{hex_json},'{sha(packed)}',NOW(6),NOW(6));
"""
    return sql, result


class IsolatedProof:
    # 승인된 매니페스트로 작업 고유 식별자와 임시 자격을 준비한다. 생성한 자원과 정리 결과는 호출별로 기록한다.
    def __init__(self, docker, doc, artifact_root):
        self.docker = docker
        self.doc = doc
        self.root = artifact_root
        self.task = uuid.uuid4().hex
        self.name = "ll-recovery-" + self.task
        self.network = None
        self.containers = []
        self.password = secrets.token_hex(24)
        self.runtime_password = secrets.token_hex(24)
        self.private = artifact_root / ("private-" + self.task)
        self.cleanup_receipt = []
        self.evidence = {}

    def owned_labels(self):
        return ["--label", "io.translacat.verification.owner=" + OWNER,
                "--label", "io.translacat.verification.task=" + self.task]

    # 자원의 고정 ID와 작업 라벨, 컨테이너의 호스트 포트 제한을 대조한 뒤 검사 정보를 반환한다.
    def assert_owned(self, kind, identifier):
        info = self.docker.inspect(kind, identifier)
        labels = (info.get("Config", {}).get("Labels") if kind == "container" else info.get("Labels")) or {}
        need(
            labels.get("io.translacat.verification.owner") == OWNER
            and labels.get("io.translacat.verification.task") == self.task,
            "CLEANUP_OWNERSHIP_MISMATCH"
        )
        need(info.get("Id") == identifier, "RESOURCE_ID_MISMATCH")
        if kind == "container":
            need(not info.get("HostConfig", {}).get("PortBindings"), "UNEXPECTED_HOST_PORT")
        return info

    # 작업 라벨을 붙여 컨테이너를 만들고 실제 ID를 기록한다. 소유권 검사를 통과한 ID만 실행 단계에 돌려준다.
    def create_container(self, args):
        result = self.docker.run(["create", *self.owned_labels(), *args])
        identifier = result.stdout.strip()
        need(re.fullmatch(r"[0-9a-f]{64}", identifier) is not None, "CONTAINER_ID_INVALID")

        # 생성 결과를 먼저 등록해야 검사나 초기화 중 실패해도 소유권 확인 후 정리를 시도할 수 있다.
        self.containers.append(identifier)
        self.assert_owned("container", identifier)
        return identifier

    # 격리 MySQL에 SQL을 실행한다. runtime은 제한 계정, check는 비정상 종료를 예외로 바꿀지 결정한다.
    def sql(self, text, *, runtime=False, check=True):
        # 비밀번호는 argv/env/로그 대신 Docker exec stdin에만 넣는다.
        username = "recovery_runtime" if runtime else "root"
        password = self.runtime_password if runtime else self.password
        script = f"export MYSQL_PWD='{password}'\nexec mysql --protocol=socket --batch --raw --skip-column-names -u{username} translacat_ll <<'RECOVERY_SQL'\n{text}\nRECOVERY_SQL\n"
        return self.docker.run(["exec", "-i", self.mysql, "sh"], data=script, check=check)

    # 현재 스키마와 합성 자료가 기준을 충족하는지 확인하고, 복구 전후 비교에 쓸 지문을 반환한다.
    def snapshot(self):
        # 전체 history와 CHECK 정의, 합성 행, 공식 데이터 테이블의 개수를 출력 없이 해시한다.
        queries = {
            "history": "SELECT installed_rank,version,description,type,script,checksum,success FROM flyway_schema_history ORDER BY installed_rank;",
            "checks": "SELECT tc.TABLE_NAME,tc.CONSTRAINT_NAME,cc.CHECK_CLAUSE FROM information_schema.TABLE_CONSTRAINTS tc JOIN information_schema.CHECK_CONSTRAINTS cc ON tc.CONSTRAINT_SCHEMA=cc.CONSTRAINT_SCHEMA AND tc.CONSTRAINT_NAME=cc.CONSTRAINT_NAME WHERE tc.CONSTRAINT_SCHEMA=DATABASE() AND tc.CONSTRAINT_TYPE='CHECK' ORDER BY tc.TABLE_NAME,tc.CONSTRAINT_NAME;",
            "synthetic": "SELECT * FROM language_learning_curated_writing_feedback ORDER BY id;",
            "owners": "SELECT * FROM language_learning_learner ORDER BY user_id;",
            "catalog": "SELECT * FROM language_learning_curated_writing_catalog ORDER BY id,version;",
            "sets": "SELECT * FROM language_learning_curated_writing_set ORDER BY id;",
            "items": "SELECT * FROM language_learning_curated_writing_item ORDER BY id;",
            "answers": "SELECT * FROM language_learning_curated_writing_answer ORDER BY id;",
            "writingRows": "SELECT 'set',COUNT(*) FROM language_learning_curated_writing_set UNION ALL SELECT 'item',COUNT(*) FROM language_learning_curated_writing_item UNION ALL SELECT 'answer',COUNT(*) FROM language_learning_curated_writing_answer;",
        }
        proof = {key: sha(self.sql(query).stdout.encode()) for key, query in queries.items()}

        # 내용 지문만으로 비어 있거나 틀린 스키마를 통과시키지 않도록 버전·행 수·실패 이력을 함께 검증한다.
        metadata = self.sql("SELECT MAX(CAST(version AS UNSIGNED)),COUNT(*),SUM(success=0) FROM flyway_schema_history; SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE();").stdout.strip().splitlines()
        need(len(metadata) == 2, "SCHEMA_METADATA_INVALID")
        version, count, failed = [int(x) for x in metadata[0].split("\t")]
        need((version, count, failed, int(metadata[1])) == (41, 40, 0, 69), "SCHEMA_METADATA_MISMATCH")
        proof["schemaVersion"] = version
        proof["migrationCount"] = count
        proof["tableCount"] = 69
        return proof

    # 고정 이미지의 DB 전용 명령을 실행한다. 종료 코드와 안전한 증빙을 정리 전에 기록하고 성공한 표준 출력만 반환한다.
    def database_job(self, key, *, migrate):
        destination = self.private / key
        destination.mkdir(mode=0o755)
        ca = Path(self.doc["testCa"]["path"]).read_bytes()
        for name in ("service-ca.pem", "mysql-ca.pem"):
            (destination / name).write_bytes(ca)
        values = {
            "TZ": "UTC", "DB_JDBC_URL": f"jdbc:mysql://{self.name}-mysql:3306/translacat_ll?sslMode=DISABLED&allowPublicKeyRetrieval=true",
            "DB_USERNAME": "root" if migrate else "recovery_runtime",
            "DB_PASSWORD": self.password if migrate else self.runtime_password,
        }
        if migrate:
            values["LL_ALLOW_MIGRATIONS"] = "true"
        (destination / "runtime.env").write_text("".join(f"{name}={value}\n" for name, value in values.items()), encoding="utf-8", newline="\n")
        for path in destination.iterdir():
            os.chmod(path, 0o644)
        # 실행 image는 사전 검사한 불변 ID이며 DB 단독 명령만 전달한다.
        image = self.doc[key]["expectedImageId"]
        identifier = self.create_container(["--name", self.name + "-" + key, "--network", self.network,
            "--cap-drop", "ALL", "--security-opt", "no-new-privileges",
            "--tmpfs", "/tmp:rw,nosuid,nodev,size=96m",
            image, "--migrate-database" if migrate else "--validate-database"])
        # Docker Desktop의 D bind 경로에 의존하지 않는다. 시작 전 합성 설정만 복사한다.
        self.docker.run(["cp", str(destination), identifier + ":/run/config"])
        result = self.docker.run(["start", "--attach", identifier], timeout=360, check=False)

        # 종료 코드와 함께 컨테이너 상태를 확인한다. 상태 조회가 실패해도 원래 종료 결과는 남긴다.
        state = {}
        try:
            state = self.assert_owned("container", identifier).get("State") or {}
        except RecoveryError:
            pass
        job = {
            "role": key, "image": self.doc[key]["image"], "imageId": image,
            "containerId": identifier, "exitCode": result.returncode,
            "oomKilled": state.get("OOMKilled") if isinstance(state.get("OOMKilled"), bool) else None,
            "containerExitCode": state.get("ExitCode") if isinstance(state.get("ExitCode"), int) else None,
            **output_hashes(result),
            "diagnostics": safe_database_diagnostics(result.stdout, result.stderr),
        }
        self.evidence.setdefault("databaseJobs", []).append(job)
        # 실패 원인과 출력 해시는 컨테이너 정리 전에 journal에 고정한다.
        self.checkpoint("DATABASE_JOB_FINISHED_" + key.upper())
        if result.returncode != 0:
            raise RecoveryError("DOCKER_COMMAND_FAILED:start:" + str(result.returncode), job)
        return result.stdout

    # 새 격리 DB에서 후보 스키마를 준비한 후 복구 검사가 데이터를 바꾸지 않는지 증명한다. 생성 자원은 종료 시 정리한다.
    def execute(self):
        images = {key: verify_image(self.docker, self.doc[key], key) for key in ("candidate", "recovery", "mysql")}
        self.private.mkdir(mode=0o700)
        self.evidence["images"] = images
        self.checkpoint("IMAGES_VERIFIED")
        try:
            # 새 private network만 사용하며 기존 network·DB·container를 채택하지 않는다.
            output = self.docker.run(["network", "create", "--internal", *self.owned_labels(), self.name])
            self.network = output.stdout.strip()
            need(re.fullmatch(r"[0-9a-f]{64}", self.network) is not None, "NETWORK_ID_INVALID")
            self.assert_owned("network", self.network)
            mysql_env = self.private / "mysql.env"
            mysql_env.write_text("MYSQL_ROOT_PASSWORD=" + self.password + "\nMYSQL_DATABASE=translacat_ll\nMYSQL_ROOT_HOST=%\n", encoding="utf-8", newline="\n")
            os.chmod(mysql_env, 0o600 if os.name != "nt" else 0o644)
            self.mysql = self.create_container(["--name", self.name + "-mysql", "--network", self.network,
                "--network-alias", self.name + "-mysql", "--env-file", str(mysql_env),
                "--tmpfs", "/var/lib/mysql:rw,nosuid,nodev,size=768m", "--tmpfs", "/var/run/mysqld:rw,nosuid,nodev,size=16m",
                "--memory", "1g", "--cpus", "1", self.doc["mysql"]["expectedImageId"]])
            self.docker.run(["start", self.mysql])
            # 임시 bootstrap 서버의 socket ping은 TCP 접속 준비를 보장하지 않는다.
            # 후보 JVM과 같은 TCP 경계에서 인증·대상 catalog 쿼리가 성공해야 진행한다.
            ready = False
            readiness_script = (
                f"export MYSQL_PWD='{self.password}'\n"
                "exec mysql --protocol=TCP -h127.0.0.1 --port=3306 --connect-timeout=2 "
                "--batch --skip-column-names -uroot translacat_ll -e 'SELECT 1'\n"
            )
            for _ in range(60):
                result = self.docker.run(["exec", "-i", self.mysql, "sh"], data=readiness_script, check=False)
                if result.returncode == 0 and result.stdout.strip() == "1":
                    ready = True
                    break
                time.sleep(1)
            need(ready, "ISOLATED_MYSQL_NOT_READY")

            # TCP 접속이 확인된 다음 후보를 적용한다. 이후의 제한 계정과 합성 레코드는 이 스키마에 맞춘다.
            migrated = self.database_job("candidate", migrate=True)
            need("LL_MIGRATION_COMPLETE" in migrated, "CANDIDATE_MIGRATION_MARKER_MISSING")
            seed, result = synthetic_seed_sql()
            self.sql(seed)
            self.sql(f"CREATE USER 'recovery_runtime'@'%' IDENTIFIED BY '{self.runtime_password}'; GRANT SELECT,INSERT,UPDATE,DELETE ON translacat_ll.* TO 'recovery_runtime'@'%';")
            # FK/CHECK의 음성 대조는 원래 행을 바꾸지 못한 채 거절되어야 한다.
            negative = self.sql("UPDATE language_learning_curated_writing_feedback SET policy_version='unapproved-recovery-policy';", check=False)
            need(negative.returncode != 0 and re.search(r"ERROR 3819\b", negative.stderr), "INVALID_POLICY_CHECK_NOT_PROVEN")
            ddl_negative = self.sql("CREATE TABLE recovery_ddl_must_not_exist(id INT);", runtime=True, check=False)
            need(ddl_negative.returncode != 0 and re.search(r"ERROR 1142\b", ddl_negative.stderr), "RUNTIME_DDL_DENIAL_NOT_PROVEN")

            # 거절 증거를 확인한 뒤 직전 상태를 고정해 읽기 전용 검사의 영향만 전후로 비교한다.
            before = self.snapshot()
            self.evidence.update(images=images, before=before, syntheticResultSha256=sha(canonical(result)))
            self.checkpoint("BEFORE_RECOVERY_VALIDATE")
            validation = parse_validation(self.database_job("recovery", migrate=False))
            after = self.snapshot()
            self.evidence.update(validation=validation, after=after)
            self.checkpoint("AFTER_RECOVERY_VALIDATE")
            need(before == after, "VALIDATION_MUTATED_SCHEMA_OR_DATA")
            return {"status": "SCHEMA_VALIDATED_READER_NOT_RUN", "deploymentReady": False,
                    "images": images, "validation": validation, "before": before, "after": after,
                    "syntheticResultSha256": sha(canonical(result)), "invalidPolicyRejected": True,
                    "runtimeDdlRejected": True, "reader": {"status": "NOT_RUN", "reason": "NO_APPROVED_STORED_READER_CONFIGURATION"},
                    "providerCalls": 0, "applicationWorkersStarted": 0}
        finally:
            self.cleanup()
            # 합성 자격 파일만 정리하고 검증 기록·receipt·source manifest는 보존한다.
            if self.private.exists():
                for path in sorted(self.private.rglob("*"), reverse=True):
                    if path.is_file():
                        path.unlink()
                    elif path.is_dir():
                        path.rmdir()
                self.private.rmdir()

    def checkpoint(self, phase):
        journal = self.root / (self.name + "-journal.jsonl")
        with journal.open("a", encoding="utf-8") as stream:
            stream.write(json.dumps({"phase": phase, "evidence": self.evidence}, sort_keys=True) + "\n")

    # 확인된 자체 컨테이너와 네트워크의 제거 결과를 남긴다. 자원별 정리 오류도 호출자가 확인할 수 있다.
    def cleanup(self):
        # 생성 당시 ID와 owner/task label이 모두 일치한 자원만 정리한다.
        for identifier in reversed(self.containers):
            try:
                self.assert_owned("container", identifier)
                self.docker.run(["rm", "--force", identifier])
                self.cleanup_receipt.append({"kind": "container", "id": identifier, "removed": True})
            except RecoveryError as error:
                self.cleanup_receipt.append({"kind": "container", "id": identifier, "removed": False, "code": str(error)})

        # 네트워크는 컨테이너가 먼저 연결을 놓아야 제거할 수 있다.
        if self.network:
            try:
                self.assert_owned("network", self.network)
                self.docker.run(["network", "rm", self.network])
                self.cleanup_receipt.append({"kind": "network", "id": self.network, "removed": True})
            except RecoveryError as error:
                self.cleanup_receipt.append({"kind": "network", "id": self.network, "removed": False, "code": str(error)})


# 입장 계약을 확인하고 선택된 경우에만 격리 시험을 실행한다. 기존 파일을 덮지 않고 결과와 종료 코드를 남긴다.
def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--execute-isolated", action="store_true", help="Requires separate current approval; creates only owned temporary resources.")
    args = parser.parse_args(argv)
    output = confined(args.output, ARTIFACT_ROOT)
    need(not output.exists(), "OUTPUT_ALREADY_EXISTS")
    receipt = {"schemaVersion": 1, "toolSha256": file_sha(Path(__file__)), "status": "FAILED", "deploymentReady": False}

    # 입력 검사가 끝난 뒤에만 엔진이 만들어진다. 엔진이 만들어진 경우에는 실패해도 정리 영수증을 반영한다.
    engine = None
    exit_code = 1
    try:
        doc, proof = admission(args.manifest, ARTIFACT_ROOT)
        receipt["admission"] = proof
        if args.execute_isolated:
            engine = IsolatedProof(Docker(), doc, ARTIFACT_ROOT)
            receipt.update(engine.execute())
        else:
            receipt.update(status="ADMITTED_EXECUTION_NOT_RUN", reader={"status": "NOT_RUN"}, providerCalls=0)
        exit_code = 0
    except (RecoveryError, OSError, ValueError, KeyError, TypeError):
        # 원문 파일·Docker 출력 대신 고정 오류 코드만 보고한다.
        error = sys.exc_info()[1]
        receipt["errorCode"] = str(error) if isinstance(error, RecoveryError) else "INVALID_INPUT_OR_IO"
        if isinstance(error, RecoveryError) and error.evidence:
            receipt["failureEvidence"] = error.evidence
    if engine is not None:
        receipt.update(engine.evidence)
        receipt["cleanup"] = engine.cleanup_receipt
        if any(not row["removed"] for row in engine.cleanup_receipt):
            receipt["status"] = "FAILED_CLEANUP_INCOMPLETE"
            exit_code = 1

    # 정리 오류까지 포함한 최종 상태를 만든 뒤 배타 생성으로 기록한다.
    output.parent.mkdir(parents=True, exist_ok=True)
    with output.open("x", encoding="utf-8") as stream:
        json.dump(receipt, stream, ensure_ascii=False, indent=2)
        stream.write("\n")
    print("WRITING_RECOVERY_RECEIPT: " + receipt["status"])
    return exit_code


if __name__ == "__main__":
    raise SystemExit(main())
