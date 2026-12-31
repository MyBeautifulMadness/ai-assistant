-- Immutable public snapshot. The outbox records each destination independently.
CREATE TABLE project_devlogs (
    project_id uuid NOT NULL REFERENCES github_projects(id),
    day date NOT NULL,
    body text NOT NULL CHECK (length(body) BETWEEN 1 AND 3800),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (project_id,day)
);

CREATE TABLE project_devlog_outbox (
    project_id uuid NOT NULL,
    day date NOT NULL,
    destination text NOT NULL CHECK (destination IN ('PAGES','TELEGRAM')),
    target text NOT NULL,
    state text NOT NULL DEFAULT 'WAITING' CHECK (state IN ('WAITING','SENDING','SENT','RETRY','UNCERTAIN','BLOCKED')),
    attempt uuid,
    attempts integer NOT NULL DEFAULT 0,
    next_attempt timestamptz NOT NULL DEFAULT now(),
    receipt text,
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (project_id,day,destination),
    FOREIGN KEY (project_id,day) REFERENCES project_devlogs(project_id,day)
);
