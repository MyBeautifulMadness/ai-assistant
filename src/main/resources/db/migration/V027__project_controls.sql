ALTER TABLE github_projects ADD COLUMN paused boolean NOT NULL DEFAULT false;
ALTER TABLE project_issue_versions ADD COLUMN decision_version bigint NOT NULL DEFAULT 0;

-- One short-lived preview per owner project and interface. Selection includes the revision of each issue.
CREATE TABLE project_previews (
    project_id uuid NOT NULL REFERENCES github_projects(id),
    channel text NOT NULL CHECK (channel IN ('CLI','TELEGRAM')),
    action text NOT NULL CHECK (action IN ('APPROVED','REJECTED')),
    selection text NOT NULL,
    code integer NOT NULL CHECK (code BETWEEN 100000 AND 999999),
    expires_at timestamptz NOT NULL,
    PRIMARY KEY (project_id,channel)
);

CREATE TABLE project_actions (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    project_id uuid NOT NULL REFERENCES github_projects(id),
    channel text NOT NULL CHECK (channel IN ('CLI','TELEGRAM')),
    telegram_update bigint,
    action text NOT NULL CHECK (action IN ('APPROVED','REJECTED','PAUSE','RESUME')),
    selection text,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (project_id, telegram_update)
);

-- A future scheduler must link work to the exact approved revision in the enqueue transaction.
CREATE TABLE project_task_links (
    task_id uuid PRIMARY KEY REFERENCES tasks(id) ON DELETE CASCADE,
    project_id uuid NOT NULL,
    number integer NOT NULL,
    revision integer NOT NULL,
    FOREIGN KEY (project_id, number, revision) REFERENCES project_issue_versions(project_id, number, revision)
);
