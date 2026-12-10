-- GitHub projects deployed on the Pi and the quick tunnels that expose them.
CREATE TABLE projects (
  id            TEXT PRIMARY KEY,
  repo          TEXT NOT NULL,                 -- owner/name
  ref           TEXT NOT NULL,                 -- branch/tag requested
  sha           TEXT NOT NULL,                 -- commit that was reviewed and deployed
  kind          TEXT NOT NULL CHECK (kind IN ('static','node')),
  state         TEXT NOT NULL CHECK (state IN ('PLANNED','DEPLOYING','RUNNING','STOPPED','FAILED','CANCELLED')),
  port          INTEGER,
  want_tunnel   INTEGER NOT NULL DEFAULT 1,
  plan          TEXT NOT NULL CHECK (json_valid(plan)),
  plan_hash     TEXT NOT NULL,
  tarball_sha   TEXT NOT NULL,
  job_id        TEXT,
  error         TEXT,
  created_by    TEXT,
  created_at    INTEGER NOT NULL,
  updated_at    INTEGER NOT NULL,
  started_at    INTEGER
);
CREATE INDEX idx_projects_repo ON projects(repo);

CREATE TABLE tunnels (
  id          TEXT PRIMARY KEY,
  project_id  TEXT NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
  url         TEXT,
  status      TEXT NOT NULL CHECK (status IN ('starting','active','stopped','failed')),
  error       TEXT,
  started_at  INTEGER NOT NULL,
  stopped_at  INTEGER
);
CREATE INDEX idx_tunnels_project ON tunnels(project_id);
