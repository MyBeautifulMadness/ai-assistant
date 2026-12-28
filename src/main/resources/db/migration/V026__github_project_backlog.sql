-- Read-only mirror. No task or approval can be created by GitHub labels.
CREATE TABLE github_projects (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_id uuid NOT NULL REFERENCES owners(id),
    repository text NOT NULL,
    github_id bigint CHECK (github_id > 0),
    last_attempt_at timestamptz,
    last_success_at timestamptz,
    last_error text,
    sync_token uuid,
    lease_until timestamptz,
    CHECK ((sync_token IS NULL) = (lease_until IS NULL))
);
CREATE UNIQUE INDEX github_project_owner_repo ON github_projects(owner_id, lower(repository));

CREATE TABLE project_issues (
    project_id uuid NOT NULL REFERENCES github_projects(id),
    number integer NOT NULL CHECK (number > 0),
    github_id bigint NOT NULL CHECK (github_id > 0),
    revision integer NOT NULL CHECK (revision > 0),
    present boolean NOT NULL,
    github_updated_at timestamptz NOT NULL,
    PRIMARY KEY (project_id, number),
    UNIQUE (project_id, github_id)
);

-- A decision only applies to this exact revision, even if an old description reappears.
CREATE TABLE project_issue_versions (
    project_id uuid NOT NULL,
    number integer NOT NULL,
    revision integer NOT NULL,
    captured_at timestamptz NOT NULL DEFAULT now(),
    content jsonb NOT NULL CHECK (jsonb_typeof(content) = 'object'
        AND content->>'state' IN ('open','closed') AND jsonb_typeof(content->'blockedBy') = 'array'),
    decision text NOT NULL DEFAULT 'PROPOSED' CHECK (decision IN ('PROPOSED','APPROVED','REJECTED')),
    PRIMARY KEY (project_id, number, revision),
    FOREIGN KEY (project_id, number) REFERENCES project_issues(project_id, number)
);
ALTER TABLE project_issues ADD CONSTRAINT project_issue_current_revision
    FOREIGN KEY (project_id, number, revision)
    REFERENCES project_issue_versions(project_id, number, revision)
    DEFERRABLE INITIALLY DEFERRED;

CREATE VIEW project_backlog AS
    SELECT i.*, v.content, v.decision, v.captured_at
    FROM project_issues i JOIN project_issue_versions v USING(project_id, number, revision)
    WHERE i.present;

-- Derive the graph from the same revision as the requirements, including closed dependencies.
CREATE VIEW project_dependencies AS
    SELECT b.project_id, b.number, dep.value::integer AS blocked_by
    FROM project_backlog b CROSS JOIN LATERAL jsonb_array_elements_text(b.content->'blockedBy') dep;
