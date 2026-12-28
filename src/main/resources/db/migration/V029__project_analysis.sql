-- One bounded, separately budgeted model call per round, including follow-ups.
ALTER TABLE project_task_links ADD COLUMN analysis_round integer NOT NULL DEFAULT 0
    CHECK (analysis_round BETWEEN 0 AND 2);
DROP INDEX project_step_once;
CREATE UNIQUE INDEX project_step_once ON project_task_links
    (project_id,number,revision,stage,decision_version,analysis_round);

CREATE TABLE project_analyses (
    task_id uuid PRIMARY KEY REFERENCES project_task_links(task_id),
    base_sha text NOT NULL CHECK (base_sha ~ '^[0-9a-f]{40}$'),
    sources jsonb NOT NULL,
    report jsonb NOT NULL,
    markdown text,
    diagram text,
    created_at timestamptz NOT NULL DEFAULT now(),
    CHECK ((markdown IS NULL) = (diagram IS NULL))
);

CREATE TABLE project_questions (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    task_id uuid NOT NULL REFERENCES project_analyses(task_id),
    question text NOT NULL,
    options jsonb NOT NULL CHECK (jsonb_array_length(options) BETWEEN 2 AND 3),
    answer text,
    answered_at timestamptz,
    channel text CHECK (channel IN ('TELEGRAM','CLI')),
    telegram_update bigint,
    notice_token uuid,
    retry_at timestamptz,
    notified_at timestamptz,
    CHECK ((answer IS NULL) = (answered_at IS NULL) AND (answer IS NULL) = (channel IS NULL))
);
CREATE INDEX project_questions_job ON project_questions(task_id,id);

-- A completed call can mean "waiting for clarification". Only a validated document opens development.
CREATE OR REPLACE VIEW project_pipeline AS
    SELECT b.project_id, b.number, b.revision, b.decision, v.decision_version,
           b.content->>'title' AS title, b.content->>'priority' AS priority,
           b.content->>'state' AS issue_state, jsonb_array_length(b.content->'criteria') AS criteria,
           octet_length(b.content::text) AS input_bytes,
           ARRAY(SELECT d.blocked_by FROM project_dependencies d
                 WHERE d.project_id=b.project_id AND d.number=b.number
                   AND NOT EXISTS (SELECT 1 FROM project_finished f
                                   WHERE f.project_id=d.project_id AND f.number=d.blocked_by)
                 ORDER BY 1) AS blockers,
           CASE WHEN f.number IS NOT NULL THEN 'DONE'
                WHEN b.content->>'state'='closed' THEN 'CLOSED'
                WHEN b.decision<>'APPROVED' THEN 'BACKLOG'
                WHEN s.status IS DISTINCT FROM 'SUCCEEDED' THEN coalesce(s.stage,'ANALYSIS')
                WHEN s.stage='ANALYSIS' AND s.ready THEN 'DEVELOPMENT'
                WHEN s.stage='ANALYSIS' AND s.waiting THEN 'QUESTIONS'
                WHEN s.stage='ANALYSIS' AND s.follow_up THEN 'ANALYSIS'
                WHEN s.stage='ANALYSIS' THEN 'INCOMPLETE'
                WHEN s.stage='DEVELOPMENT' THEN 'REVIEW'
                ELSE 'DELIVERY' END AS stage,
           s.task_id, CASE WHEN s.follow_up THEN NULL ELSE s.status END AS status,
           s.resume_at, s.pause_reason, s.error_code,
           coalesce(s.analysis_round,0) + CASE WHEN s.follow_up THEN 1 ELSE 0 END AS analysis_round
    FROM project_backlog b JOIN project_issue_versions v USING(project_id,number,revision)
    LEFT JOIN project_finished f USING(project_id,number,revision)
    LEFT JOIN LATERAL (
        SELECT l.task_id,l.stage,l.analysis_round,t.status,t.resume_at,t.pause_reason,t.error->>'code' AS error_code,
               a.markdown IS NOT NULL AS ready, questions.pending>0 AS waiting,
               t.status='SUCCEEDED' AND l.stage='ANALYSIS' AND l.analysis_round<2
                   AND questions.total>0 AND questions.pending=0 AS follow_up
        FROM project_task_links l JOIN tasks t ON t.id=l.task_id
        LEFT JOIN project_analyses a ON a.task_id=l.task_id
        CROSS JOIN LATERAL (SELECT count(*) AS total, count(*) FILTER (WHERE answer IS NULL) AS pending
                            FROM project_questions x WHERE x.task_id=l.task_id) questions
        WHERE l.project_id=b.project_id AND l.number=b.number AND l.revision=b.revision
          AND (l.decision_version IS NULL OR l.decision_version=v.decision_version
               OR (t.status='SUCCEEDED' AND a.markdown IS NOT NULL))
        ORDER BY t.created_at DESC,t.id DESC LIMIT 1
    ) s ON true;

CREATE OR REPLACE VIEW project_dispatchable AS
    SELECT q.project_id,q.number,q.revision,q.decision,q.decision_version,q.title,q.priority,q.issue_state,
           q.criteria,q.input_bytes,q.blockers,q.stage,q.task_id,q.status,q.resume_at,q.pause_reason,q.error_code,
           p.owner_id,p.repository,p.last_success_at,q.analysis_round FROM project_pipeline q
    JOIN github_projects p ON p.id=q.project_id
    WHERE NOT p.paused AND p.sync_token IS NULL AND p.last_error IS NULL
      AND q.stage='ANALYSIS' AND q.criteria>0 AND q.input_bytes<=24000 AND cardinality(q.blockers)=0
      AND (q.status IS NULL OR q.status IN ('QUEUED','RUNNING'));

CREATE VIEW project_open_questions AS
    SELECT x.*,q.project_id,q.number,q.revision,q.blockers,p.owner_id,p.repository,p.paused,p.sync_token,
           p.last_error,p.last_success_at
    FROM project_questions x JOIN project_pipeline q ON q.task_id=x.task_id
    JOIN github_projects p ON p.id=q.project_id
    WHERE q.stage='QUESTIONS' AND x.answer IS NULL;
