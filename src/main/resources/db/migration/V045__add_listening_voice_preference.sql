-- 새 리스닝 세트에서 사용할 소설 음성 preset을 계정마다 저장한다.
ALTER TABLE language_learning_user_setting
    ADD COLUMN listening_voice_id VARCHAR(32) NOT NULL DEFAULT 'fish-audio-01';
