ALTER TABLE interview_session ADD COLUMN plan_error TEXT;
COMMENT ON COLUMN interview_session.plan_error IS '面试计划生成失败原因（仅保存脱敏的用户提示）';
