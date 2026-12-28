ALTER TABLE project_actions DROP CONSTRAINT project_actions_action_check;
ALTER TABLE project_actions ADD CHECK (action IN ('APPROVED','REJECTED','PAUSE','RESUME','REVISE'));

-- Opt in to already rejected plans explicitly. New reviews enable corrections in the same commit.
ALTER TABLE project_plan_reviews ADD COLUMN allow_revision boolean NOT NULL DEFAULT false;
ALTER TABLE project_task_links DROP CONSTRAINT project_task_links_stage_check;
ALTER TABLE project_task_links
    ADD COLUMN rework_round integer NOT NULL DEFAULT 0 CHECK (rework_round BETWEEN 0 AND 2),
    ADD COLUMN revision_of uuid UNIQUE REFERENCES project_plan_reviews(task_id),
    ADD CHECK (stage IN ('ANALYSIS','PLAN_REVISION','PLAN_REVIEW','DEVELOPMENT','REVIEW')),
    ADD CHECK ((stage='PLAN_REVISION') = (revision_of IS NOT NULL)),
    ADD CHECK (stage<>'PLAN_REVISION' OR rework_round>0),
    ADD CHECK (stage<>'ANALYSIS' OR rework_round=0);
DROP INDEX project_step_once;
CREATE UNIQUE INDEX project_step_once ON project_task_links
    (project_id,number,revision,stage,decision_version,analysis_round,rework_round);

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
                WHEN s.stage='ANALYSIS' AND s.ready AND s.author_model IS NULL THEN 'UNREVIEWED'
                WHEN s.needs_review THEN 'PLAN_REVIEW'
                WHEN s.needs_revision THEN 'PLAN_REVISION'
                WHEN s.stage='PLAN_REVIEW' AND s.passed THEN 'DEVELOPMENT'
                WHEN s.stage='PLAN_REVIEW' AND s.rework_round=2 THEN
                    CASE WHEN s.waiting THEN 'OWNER_DECISION' ELSE 'MANUAL' END
                WHEN s.stage='PLAN_REVIEW' THEN 'CHANGES_REQUIRED'
                WHEN s.stage='ANALYSIS' AND s.waiting THEN 'QUESTIONS'
                WHEN s.stage='ANALYSIS' AND s.follow_up THEN 'ANALYSIS'
                WHEN s.stage='ANALYSIS' THEN 'INCOMPLETE'
                WHEN s.stage='DEVELOPMENT' THEN 'REVIEW'
                ELSE 'DELIVERY' END AS stage,
           s.task_id, CASE WHEN s.follow_up OR s.needs_review OR s.needs_revision THEN NULL ELSE s.status END AS status,
           s.resume_at, s.pause_reason, s.error_code,
           coalesce(s.analysis_round,0) + CASE WHEN s.follow_up THEN 1 ELSE 0 END AS analysis_round,
           s.analysis_id, s.author_model,
           coalesce(s.rework_round,0) + CASE WHEN s.needs_revision THEN 1 ELSE 0 END AS rework_round,
           s.feedback_id
    FROM project_backlog b JOIN project_issue_versions v USING(project_id,number,revision)
    LEFT JOIN project_finished f USING(project_id,number,revision)
    LEFT JOIN LATERAL (
        SELECT l.task_id,l.stage,l.analysis_round,t.status,t.resume_at,t.pause_reason,t.error->>'code' AS error_code,
               a.task_id AS analysis_id, a.author_model, r.passed, l.rework_round,
               CASE WHEN l.stage='PLAN_REVIEW' THEN l.task_id ELSE l.revision_of END AS feedback_id,
               t.status='SUCCEEDED' AND l.stage='PLAN_REVIEW' AND NOT r.passed AND r.allow_revision
                   AND l.rework_round<2 AS needs_revision,
               t.status='SUCCEEDED' AND l.stage IN ('ANALYSIS','PLAN_REVISION') AND a.markdown IS NOT NULL
                   AND a.author_model IS NOT NULL AS needs_review,
               a.markdown IS NOT NULL AS ready, questions.pending>0 AS waiting,
               t.status='SUCCEEDED' AND l.stage='ANALYSIS' AND l.analysis_round<2
                   AND questions.total>0 AND questions.pending=0 AS follow_up
        FROM project_task_links l JOIN tasks t ON t.id=l.task_id
        LEFT JOIN project_task_links previous ON previous.task_id=l.revision_of
        LEFT JOIN project_analyses a ON a.task_id=CASE
            WHEN l.stage='PLAN_REVISION' AND t.status<>'SUCCEEDED' THEN previous.review_of
            ELSE coalesce(l.review_of,l.task_id) END
        LEFT JOIN project_plan_reviews r ON r.task_id=l.task_id
        CROSS JOIN LATERAL (SELECT count(*) AS total, count(*) FILTER (WHERE answer IS NULL) AS pending
                            FROM project_questions x WHERE x.task_id=a.task_id) questions
        WHERE l.project_id=b.project_id AND l.number=b.number AND l.revision=b.revision
          AND (l.decision_version IS NULL OR l.decision_version=v.decision_version)
        ORDER BY t.created_at DESC,t.id DESC LIMIT 1
    ) s ON true;

CREATE OR REPLACE VIEW project_dispatchable AS
    SELECT q.project_id,q.number,q.revision,q.decision,q.decision_version,q.title,q.priority,q.issue_state,
           q.criteria,q.input_bytes,q.blockers,q.stage,q.task_id,q.status,q.resume_at,q.pause_reason,q.error_code,
           p.owner_id,p.repository,p.last_success_at,q.analysis_round,q.analysis_id,q.author_model,q.rework_round,q.feedback_id FROM project_pipeline q
    JOIN github_projects p ON p.id=q.project_id
    WHERE NOT p.paused AND p.sync_token IS NULL AND p.last_error IS NULL
      AND q.stage IN ('ANALYSIS','PLAN_REVISION','PLAN_REVIEW') AND q.criteria>0 AND q.input_bytes<=24000 AND cardinality(q.blockers)=0
      AND (q.status IS NULL OR q.status IN ('QUEUED','RUNNING'));

CREATE OR REPLACE VIEW project_open_questions AS
    SELECT x.*,q.project_id,q.number,q.revision,q.blockers,p.owner_id,p.repository,p.paused,p.sync_token,
           p.last_error,p.last_success_at, q.stage AS question_stage
    FROM project_questions x JOIN project_pipeline q ON q.analysis_id=x.task_id
    JOIN github_projects p ON p.id=q.project_id
    WHERE q.stage IN ('QUESTIONS','OWNER_DECISION') AND x.answer IS NULL;
