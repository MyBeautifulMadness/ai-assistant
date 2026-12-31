-- Discovery is a project job without an Issue. It cannot grant an Issue approval.
CREATE TABLE project_idea_runs (
    task_id uuid PRIMARY KEY REFERENCES tasks(id),
    project_id uuid NOT NULL REFERENCES github_projects(id),
    scan_day date NOT NULL,
    base_sha text CHECK(base_sha ~ '^[0-9a-f]{40}$'),
    fingerprint text,
    result text CHECK(result IN ('EMPTY','DUPLICATE','PROPOSED','UNCHANGED')),
    UNIQUE(project_id,scan_day)
);

CREATE TABLE project_ideas (
    id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    project_id uuid NOT NULL REFERENCES github_projects(id),
    task_id uuid NOT NULL UNIQUE REFERENCES project_idea_runs(task_id),
    draft jsonb NOT NULL,
    state text NOT NULL DEFAULT 'PENDING' CHECK(state IN
        ('PENDING','DECLINED','READY','POSTING','DENIED','SENT','LINKED','HOLD')),
    created_at timestamptz NOT NULL DEFAULT now(),
    decided_at timestamptz,
    sent_at timestamptz,
    issue_body text NOT NULL,
    issue_number integer CHECK(issue_number>0),
    github_id bigint CHECK(github_id>0),
    notice_token uuid,
    retry_at timestamptz,
    notified_at timestamptz,
    UNIQUE(project_id,issue_number)
);

CREATE UNIQUE INDEX project_one_open_idea ON project_ideas(project_id)
    WHERE state IN ('PENDING','READY','POSTING','SENT','DENIED');

CREATE VIEW project_idea_dispatchable AS
    SELECT r.task_id,r.project_id,p.owner_id,p.repository,p.github_id,p.last_success_at
    FROM project_idea_runs r JOIN github_projects p ON p.id=r.project_id
    WHERE NOT p.paused AND p.sync_token IS NULL AND p.last_error IS NULL AND r.result IS NULL
      AND NOT EXISTS (SELECT 1 FROM project_ideas i WHERE i.project_id=p.id
        AND i.state IN ('PENDING','READY','POSTING','SENT','DENIED'));

ALTER TABLE project_previews DROP CONSTRAINT project_previews_action_check;
ALTER TABLE project_previews ADD CHECK (action IN
    ('APPROVED','REJECTED','TARGET_REVISION','REREVIEW','ACCEPT_IDEA','DECLINE_IDEA'));
ALTER TABLE project_actions DROP CONSTRAINT project_actions_action_check;
ALTER TABLE project_actions ADD CHECK (action IN
    ('APPROVED','REJECTED','PAUSE','RESUME','REVISE','TARGET_REVISION','REREVIEW','ACCEPT_IDEA','DECLINE_IDEA'));
