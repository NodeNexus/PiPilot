-- PiPilot AI initial schema. Timestamps are Unix epoch milliseconds (INTEGER).
-- IDs are UUID strings unless noted. JSON columns are TEXT validated with json_valid().

CREATE TABLE nodes (
  id            TEXT PRIMARY KEY,
  name          TEXT NOT NULL,
  hostname      TEXT,
  is_local      INTEGER NOT NULL DEFAULT 0 CHECK (is_local IN (0,1)),
  created_at    INTEGER NOT NULL
);
INSERT INTO nodes (id, name, is_local, created_at) VALUES ('local', 'This Raspberry Pi', 1, CAST(unixepoch('subsec') * 1000 AS INTEGER));

CREATE TABLE devices (
  id            TEXT PRIMARY KEY,
  name          TEXT NOT NULL,
  platform      TEXT NOT NULL DEFAULT 'android',
  role          TEXT NOT NULL CHECK (role IN ('owner','operator','viewer')),
  capabilities  TEXT CHECK (capabilities IS NULL OR json_valid(capabilities)), -- optional restriction list
  created_at    INTEGER NOT NULL,
  last_seen_at  INTEGER,
  revoked_at    INTEGER
);

CREATE TABLE pairing_codes (
  id            TEXT PRIMARY KEY,
  code_hash     TEXT NOT NULL UNIQUE,
  role          TEXT NOT NULL CHECK (role IN ('owner','operator','viewer')),
  created_by    TEXT,              -- device id, or NULL when created from the Pi console
  created_at    INTEGER NOT NULL,
  expires_at    INTEGER NOT NULL,
  used_at       INTEGER,
  used_by       TEXT REFERENCES devices(id) ON DELETE SET NULL
);

CREATE TABLE sessions (
  id                  TEXT PRIMARY KEY,
  device_id           TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
  family_id           TEXT NOT NULL,
  refresh_token_hash  TEXT NOT NULL UNIQUE,
  created_at          INTEGER NOT NULL,
  expires_at          INTEGER NOT NULL,
  rotated_at          INTEGER,
  revoked_at          INTEGER,
  revoked_reason      TEXT,
  ip                  TEXT,
  user_agent          TEXT
);
CREATE INDEX idx_sessions_device ON sessions(device_id);
CREATE INDEX idx_sessions_family ON sessions(family_id);

CREATE TABLE conversations (
  id            TEXT PRIMARY KEY,
  device_id     TEXT REFERENCES devices(id) ON DELETE SET NULL,
  title         TEXT NOT NULL DEFAULT 'New conversation',
  created_at    INTEGER NOT NULL,
  updated_at    INTEGER NOT NULL,
  archived_at   INTEGER
);

CREATE TABLE messages (
  id              TEXT PRIMARY KEY,
  conversation_id TEXT NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
  role            TEXT NOT NULL CHECK (role IN ('user','assistant','tool','system')),
  kind            TEXT NOT NULL DEFAULT 'text', -- text | observation | proposal | result | tool_call | approval
  content         TEXT NOT NULL,
  tool_call_id    TEXT,
  metadata        TEXT CHECK (metadata IS NULL OR json_valid(metadata)),
  created_at      INTEGER NOT NULL
);
CREATE INDEX idx_messages_conv ON messages(conversation_id, created_at);

-- Durable background jobs (generic queue; AI tasks and deployments enqueue here).
CREATE TABLE jobs (
  id              TEXT PRIMARY KEY,
  kind            TEXT NOT NULL,
  status          TEXT NOT NULL CHECK (status IN ('queued','running','succeeded','failed','cancelled','interrupted')),
  idempotency_key TEXT UNIQUE,
  payload         TEXT NOT NULL CHECK (json_valid(payload)),
  result          TEXT CHECK (result IS NULL OR json_valid(result)),
  error           TEXT,
  attempts        INTEGER NOT NULL DEFAULT 0,
  max_attempts    INTEGER NOT NULL DEFAULT 1,
  run_after       INTEGER NOT NULL,
  created_by      TEXT,
  created_at      INTEGER NOT NULL,
  started_at      INTEGER,
  finished_at     INTEGER
);
CREATE INDEX idx_jobs_status ON jobs(status, run_after);

CREATE TABLE ai_tasks (
  id              TEXT PRIMARY KEY,
  conversation_id TEXT REFERENCES conversations(id) ON DELETE SET NULL,
  job_id          TEXT REFERENCES jobs(id) ON DELETE SET NULL,
  kind            TEXT NOT NULL,
  status          TEXT NOT NULL,
  idempotency_key TEXT UNIQUE,
  input           TEXT CHECK (input IS NULL OR json_valid(input)),
  result          TEXT CHECK (result IS NULL OR json_valid(result)),
  error           TEXT,
  created_by      TEXT,
  created_at      INTEGER NOT NULL,
  updated_at      INTEGER NOT NULL
);
CREATE INDEX idx_ai_tasks_status ON ai_tasks(status);

CREATE TABLE task_steps (
  id            TEXT PRIMARY KEY,
  task_id       TEXT NOT NULL REFERENCES ai_tasks(id) ON DELETE CASCADE,
  seq           INTEGER NOT NULL,
  name          TEXT NOT NULL,
  status        TEXT NOT NULL,
  detail        TEXT CHECK (detail IS NULL OR json_valid(detail)),
  started_at    INTEGER,
  finished_at   INTEGER,
  UNIQUE (task_id, seq)
);

CREATE TABLE approvals (
  id            TEXT PRIMARY KEY,
  task_id       TEXT REFERENCES ai_tasks(id) ON DELETE SET NULL,
  deployment_id TEXT,
  subject       TEXT NOT NULL,           -- what is being approved (e.g. deployment.execute)
  plan_hash     TEXT NOT NULL,
  status        TEXT NOT NULL CHECK (status IN ('pending','approved','rejected','expired','consumed','invalidated')),
  requested_at  INTEGER NOT NULL,
  expires_at    INTEGER NOT NULL,
  decided_at    INTEGER,
  decided_by    TEXT REFERENCES devices(id) ON DELETE SET NULL,
  reason        TEXT
);
CREATE INDEX idx_approvals_status ON approvals(status);

CREATE TABLE tool_executions (
  id            TEXT PRIMARY KEY,
  task_id       TEXT REFERENCES ai_tasks(id) ON DELETE SET NULL,
  tool_name     TEXT NOT NULL,
  arguments     TEXT CHECK (arguments IS NULL OR json_valid(arguments)), -- redacted
  status        TEXT NOT NULL,
  result        TEXT CHECK (result IS NULL OR json_valid(result)),
  error         TEXT,
  approval_id   TEXT REFERENCES approvals(id) ON DELETE SET NULL,
  duration_ms   INTEGER,
  created_at    INTEGER NOT NULL
);
CREATE INDEX idx_tool_exec_task ON tool_executions(task_id);

CREATE TABLE deployments (
  id                      TEXT PRIMARY KEY,
  node_id                 TEXT NOT NULL DEFAULT 'local' REFERENCES nodes(id),
  name                    TEXT NOT NULL,
  app_key                 TEXT NOT NULL,
  version                 TEXT,
  engine                  TEXT NOT NULL CHECK (engine IN ('docker','native')),
  state                   TEXT NOT NULL,
  manifest                TEXT CHECK (manifest IS NULL OR json_valid(manifest)),
  plan_hash               TEXT,
  idempotency_key         TEXT UNIQUE,
  previous_deployment_id  TEXT REFERENCES deployments(id) ON DELETE SET NULL,
  created_by              TEXT,
  created_at              INTEGER NOT NULL,
  updated_at              INTEGER NOT NULL,
  completed_at            INTEGER
);
CREATE INDEX idx_deployments_state ON deployments(state);

CREATE TABLE deployment_events (
  id            INTEGER PRIMARY KEY AUTOINCREMENT,
  deployment_id TEXT NOT NULL REFERENCES deployments(id) ON DELETE CASCADE,
  seq           INTEGER NOT NULL,
  from_state    TEXT,
  to_state      TEXT NOT NULL,
  message       TEXT,
  data          TEXT CHECK (data IS NULL OR json_valid(data)),
  created_at    INTEGER NOT NULL,
  UNIQUE (deployment_id, seq)
);

CREATE TABLE system_metrics (
  id            INTEGER PRIMARY KEY AUTOINCREMENT,
  node_id       TEXT NOT NULL DEFAULT 'local' REFERENCES nodes(id),
  ts            INTEGER NOT NULL,
  cpu_pct       REAL,
  load1         REAL,
  mem_used      INTEGER,
  mem_total     INTEGER,
  swap_used     INTEGER,
  temp_c        REAL,
  disk_used_pct REAL,
  net_rx_bps    REAL,
  net_tx_bps    REAL
);
CREATE INDEX idx_metrics_ts ON system_metrics(node_id, ts);

CREATE TABLE service_registry (
  id            TEXT PRIMARY KEY,
  node_id       TEXT NOT NULL DEFAULT 'local' REFERENCES nodes(id),
  kind          TEXT NOT NULL CHECK (kind IN ('systemd','pm2','docker')),
  ref           TEXT NOT NULL,         -- unit name / pm2 name / container name
  display_name  TEXT NOT NULL,
  owner         TEXT NOT NULL CHECK (owner IN ('pipilot','external')),
  protected     INTEGER NOT NULL DEFAULT 1 CHECK (protected IN (0,1)),
  permissions   TEXT NOT NULL CHECK (json_valid(permissions)), -- allowed actions
  notes         TEXT,
  created_at    INTEGER NOT NULL,
  updated_at    INTEGER NOT NULL,
  UNIQUE (node_id, kind, ref)
);

CREATE TABLE container_registry (
  id              TEXT PRIMARY KEY,
  node_id         TEXT NOT NULL DEFAULT 'local' REFERENCES nodes(id),
  container_name  TEXT NOT NULL,
  container_id    TEXT,
  image           TEXT,
  managed_by      TEXT NOT NULL CHECK (managed_by IN ('pipilot','external')),
  protected       INTEGER NOT NULL DEFAULT 1 CHECK (protected IN (0,1)),
  permissions     TEXT NOT NULL CHECK (json_valid(permissions)),
  deployment_id   TEXT REFERENCES deployments(id) ON DELETE SET NULL,
  created_at      INTEGER NOT NULL,
  updated_at      INTEGER NOT NULL,
  UNIQUE (node_id, container_name)
);

CREATE TABLE backup_records (
  id              TEXT PRIMARY KEY,
  node_id         TEXT NOT NULL DEFAULT 'local' REFERENCES nodes(id),
  kind            TEXT NOT NULL,      -- database | config | manifest | volume | native-config
  source          TEXT NOT NULL,
  path            TEXT NOT NULL UNIQUE,
  size_bytes      INTEGER,
  sha256          TEXT,
  status          TEXT NOT NULL CHECK (status IN ('running','completed','failed','verified','corrupt','deleted')),
  error           TEXT,
  created_at      INTEGER NOT NULL,
  verified_at     INTEGER,
  retention_until INTEGER
);

CREATE TABLE audit_logs (
  id            INTEGER PRIMARY KEY AUTOINCREMENT,
  ts            INTEGER NOT NULL,
  request_id    TEXT,
  actor_type    TEXT NOT NULL CHECK (actor_type IN ('device','ai','system','console')),
  actor_id      TEXT,
  action        TEXT NOT NULL,
  resource      TEXT,
  outcome       TEXT NOT NULL CHECK (outcome IN ('success','denied','failure')),
  detail        TEXT CHECK (detail IS NULL OR json_valid(detail)),
  ip            TEXT
);
CREATE INDEX idx_audit_ts ON audit_logs(ts);

CREATE TABLE notification_rules (
  id            TEXT PRIMARY KEY,
  metric        TEXT NOT NULL,
  comparator    TEXT NOT NULL CHECK (comparator IN ('>','>=','<','<=')),
  threshold     REAL NOT NULL,
  duration_sec  INTEGER NOT NULL DEFAULT 0,
  severity      TEXT NOT NULL CHECK (severity IN ('info','warning','critical')),
  enabled       INTEGER NOT NULL DEFAULT 1,
  created_at    INTEGER NOT NULL,
  updated_at    INTEGER NOT NULL
);

CREATE TABLE alerts (
  id              TEXT PRIMARY KEY,
  rule_id         TEXT REFERENCES notification_rules(id) ON DELETE SET NULL,
  kind            TEXT NOT NULL,
  severity        TEXT NOT NULL,
  message         TEXT NOT NULL,
  started_at      INTEGER NOT NULL,
  resolved_at     INTEGER,
  acknowledged_at INTEGER
);
CREATE INDEX idx_alerts_open ON alerts(resolved_at, started_at);

CREATE TABLE app_settings (
  key           TEXT PRIMARY KEY,
  value         TEXT NOT NULL CHECK (json_valid(value)),
  updated_at    INTEGER NOT NULL
);

CREATE TABLE idempotency_keys (
  actor_id      TEXT NOT NULL,
  key           TEXT NOT NULL,
  method        TEXT NOT NULL,
  route         TEXT NOT NULL,
  request_hash  TEXT NOT NULL,
  status        TEXT NOT NULL CHECK (status IN ('in_progress','completed')),
  status_code   INTEGER,
  response      TEXT,
  created_at    INTEGER NOT NULL,
  PRIMARY KEY (actor_id, key)
);

-- Default alert thresholds (configurable via API later).
INSERT INTO notification_rules (id, metric, comparator, threshold, duration_sec, severity, enabled, created_at, updated_at) VALUES
  ('default-cpu',  'cpu_pct',        '>=', 90, 120, 'warning',  1, CAST(unixepoch('subsec')*1000 AS INTEGER), CAST(unixepoch('subsec')*1000 AS INTEGER)),
  ('default-temp', 'temp_c',         '>=', 75,  60, 'critical', 1, CAST(unixepoch('subsec')*1000 AS INTEGER), CAST(unixepoch('subsec')*1000 AS INTEGER)),
  ('default-mem',  'mem_used_pct',   '>=', 90, 120, 'warning',  1, CAST(unixepoch('subsec')*1000 AS INTEGER), CAST(unixepoch('subsec')*1000 AS INTEGER)),
  ('default-disk', 'disk_used_pct',  '>=', 90,   0, 'critical', 1, CAST(unixepoch('subsec')*1000 AS INTEGER), CAST(unixepoch('subsec')*1000 AS INTEGER));
