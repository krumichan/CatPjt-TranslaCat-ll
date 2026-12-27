-- 개인 음성의 합성 임대와 기존 LL WAV에 대한 포인터만 보존한다.
-- 같은 계정의 동일 입력만 공유하며 다른 합성의 오디오 원문을 복제하지 않는다.
CREATE TABLE language_learning_private_listening_cache (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    identity_version BIGINT NOT NULL,
    input_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    audio_id BIGINT NULL,
    lease_token VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    lease_until DATETIME(6) NULL,
    resume_until DATETIME(6) NOT NULL,
    available_until DATETIME(6) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_ll_private_listening_cache_input (user_id, identity_version, input_digest),
    KEY ix_ll_private_listening_cache_expire (available_until, id),
    KEY ix_ll_private_listening_cache_resume (audio_id, resume_until, id),
    CONSTRAINT fk_ll_private_listening_cache_audio
        FOREIGN KEY (audio_id) REFERENCES language_learning_listening_audio (id) ON DELETE CASCADE
) ENGINE=InnoDB;
