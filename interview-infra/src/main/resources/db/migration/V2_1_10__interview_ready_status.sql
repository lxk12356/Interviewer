-- 旧版用 PLANNING 同时表示生成中和待开始；只迁移已有计划且尚未开始的会话。
UPDATE interview_session
SET status = 'READY', updated_at = now()
WHERE status = 'PLANNING'
  AND plan_json IS NOT NULL
  AND started_at IS NULL
  AND ended_at IS NULL
  AND current_round_id IS NULL
  AND evaluation_status IS NULL;
