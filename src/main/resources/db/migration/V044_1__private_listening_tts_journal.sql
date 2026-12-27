-- 개인 듣기 전용 합성의 발행과 전체 삭제 확인을 한 원장에서 추적한다.
-- 먼저 시도한 구간이 실패해도 다음 요청은 덜 시도한 구간부터 선택한다.
CREATE TABLE language_learning_private_listening_tts (
    job_id BIGINT NOT NULL,
    segment_no SMALLINT UNSIGNED NOT NULL,
    user_id BIGINT NOT NULL,
    handle VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    deadline_ms BIGINT NOT NULL,
    provider_job_id CHAR(32) CHARACTER SET ascii COLLATE ascii_bin NULL,
    deletion_id CHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    confirmed BOOLEAN NOT NULL DEFAULT FALSE,
    attempt_count BIGINT UNSIGNED NOT NULL DEFAULT 0,
    PRIMARY KEY (job_id, segment_no),
    UNIQUE KEY uk_ll_private_listening_tts_handle (handle),
    KEY ix_ll_private_listening_tts_progress (user_id, confirmed, attempt_count, job_id, segment_no)
) ENGINE=InnoDB;
