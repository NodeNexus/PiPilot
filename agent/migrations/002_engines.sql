-- Milestone 2+: approvals with device signatures, deployment plans, backups, AI metadata.

-- Public key (SPKI, base64 DER) of a biometric-bound Android Keystore key.
-- Approvals of sensitive operations must be signed with it.
ALTER TABLE devices ADD COLUMN public_key TEXT;

ALTER TABLE approvals ADD COLUMN summary TEXT CHECK (summary IS NULL OR json_valid(summary));
ALTER TABLE approvals ADD COLUMN requested_by TEXT;     -- 'ai' | device id
ALTER TABLE approvals ADD COLUMN target_id TEXT;        -- backup id / registry id / deployment id
CREATE INDEX idx_approvals_deployment ON approvals(deployment_id);

-- Full plan presented for approval: checks, estimates, rollback plan, exposure.
ALTER TABLE deployments ADD COLUMN plan TEXT CHECK (plan IS NULL OR json_valid(plan));
ALTER TABLE deployments ADD COLUMN request TEXT CHECK (request IS NULL OR json_valid(request));
ALTER TABLE deployments ADD COLUMN result TEXT CHECK (result IS NULL OR json_valid(result));
ALTER TABLE deployments ADD COLUMN error TEXT;
ALTER TABLE deployments ADD COLUMN job_id TEXT;

ALTER TABLE backup_records ADD COLUMN label TEXT;
ALTER TABLE backup_records ADD COLUMN deployment_id TEXT REFERENCES deployments(id) ON DELETE SET NULL;
ALTER TABLE backup_records ADD COLUMN file_count INTEGER;
CREATE INDEX idx_backups_created ON backup_records(created_at);

ALTER TABLE conversations ADD COLUMN last_task_id TEXT;
ALTER TABLE ai_tasks ADD COLUMN cancel_requested INTEGER NOT NULL DEFAULT 0;

-- Rule for Tailscale connectivity (evaluated by the watchdog, threshold unused).
INSERT INTO notification_rules (id, metric, comparator, threshold, duration_sec, severity, enabled, created_at, updated_at)
VALUES ('default-swap', 'swap_used_pct', '>=', 80, 300, 'warning', 1, CAST(unixepoch('subsec')*1000 AS INTEGER), CAST(unixepoch('subsec')*1000 AS INTEGER));
