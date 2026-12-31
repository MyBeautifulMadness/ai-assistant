-- Separate code revisions from test fixes. Review tasks never author a development step.
ALTER TABLE project_task_links DROP CONSTRAINT project_task_links_check5,
    ADD CONSTRAINT project_development_or_review CHECK ((stage IN ('DEVELOPMENT','REVIEW')) = (dev_review IS NOT NULL)),
    ADD COLUMN code_round smallint NOT NULL DEFAULT 0 CHECK (code_round BETWEEN 0 AND 2),
    ADD COLUMN code_step uuid REFERENCES project_development_steps(task_id),
    ADD COLUMN code_part smallint NOT NULL DEFAULT 0 CHECK (code_part BETWEEN 0 AND 8),
    ADD CHECK (code_round=0 OR stage IN ('DEVELOPMENT','REVIEW')),
    ADD CHECK ((stage='REVIEW')=(code_step IS NOT NULL)),
    ADD CHECK ((stage='REVIEW')=(code_part>0));

DROP INDEX project_step_once;
CREATE UNIQUE INDEX project_step_once ON project_task_links
    (project_id,number,revision,stage,decision_version,analysis_round,rework_round,dev_turn,code_round)
    WHERE rereview_of IS NULL AND dev_retry_of IS NULL AND stage<>'REVIEW';
CREATE UNIQUE INDEX project_code_part_once ON project_task_links(code_step,code_part) WHERE stage='REVIEW';

CREATE TABLE project_code_reviews (
    task_id uuid PRIMARY KEY REFERENCES project_task_links(task_id),
    base_sha text NOT NULL CHECK (base_sha ~ '^[0-9a-f]{40}$'),
    commit_sha text NOT NULL CHECK (commit_sha ~ '^[0-9a-f]{40}$'),
    reviewer_model text NOT NULL,
    fingerprint text NOT NULL CHECK (fingerprint ~ '^[0-9a-f]{64}$'),
    missing integer[] NOT NULL,
    part_count smallint NOT NULL CHECK (part_count BETWEEN 1 AND 8),
    verdict text NOT NULL CHECK (verdict IN ('MORE','APPROVED','CHANGES','OWNER')),
    report jsonb NOT NULL,
    feedback text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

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
                WHEN s.stage='PLAN_REVIEW' AND s.rework_round>=2 THEN
                    CASE WHEN s.waiting THEN 'OWNER_DECISION' ELSE 'MANUAL' END
                WHEN s.stage='PLAN_REVIEW' THEN 'CHANGES_REQUIRED'
                WHEN s.stage='ANALYSIS' AND s.waiting THEN 'QUESTIONS'
                WHEN s.stage='ANALYSIS' AND s.follow_up THEN 'ANALYSIS'
                WHEN s.stage='ANALYSIS' THEN 'INCOMPLETE'
                WHEN s.stage='REVIEW' AND s.verdict='APPROVED' THEN 'CODE_REVIEWED'
                WHEN s.stage='REVIEW' AND s.verdict='MORE' THEN 'REVIEW'
                WHEN s.stage='REVIEW' AND s.revise_code THEN 'DEVELOPMENT'
                WHEN s.stage='REVIEW' THEN 'CODE_BLOCKED'
                WHEN s.stage='DEVELOPMENT' AND s.outcome='PASSED' THEN 'REVIEW'
                WHEN s.stage='DEVELOPMENT' AND s.outcome='BLOCKED' THEN 'DEVELOPMENT_BLOCKED'
                WHEN s.stage='DEVELOPMENT' THEN 'DEVELOPMENT'
                ELSE 'DELIVERY' END AS stage,
           s.task_id, CASE WHEN s.follow_up OR s.needs_review OR s.needs_revision OR s.next_step OR s.revise_code OR s.verdict='MORE' THEN NULL ELSE s.status END AS status,
           s.resume_at, s.pause_reason, s.error_code,
           coalesce(s.analysis_round,0) + CASE WHEN s.follow_up THEN 1 ELSE 0 END AS analysis_round,
           s.analysis_id, s.author_model,
           coalesce(s.rework_round,0) + CASE WHEN s.needs_revision THEN 1 ELSE 0 END AS rework_round,
           s.feedback_id,
           coalesce(s.dev_turn,0) + CASE WHEN s.next_step AND NOT s.needs_fix THEN 1 ELSE 0 END AS dev_turn,
           s.dev_commit, CASE WHEN s.revise_code THEN 'REPAIR' ELSE s.outcome END AS dev_outcome,
           coalesce(s.code_round,0)+CASE WHEN s.revise_code THEN 1 ELSE 0 END AS code_round,
           s.code_step,CASE WHEN s.stage='DEVELOPMENT' AND s.outcome='PASSED' THEN 1
                            WHEN s.verdict='MORE' THEN s.code_part+1 ELSE coalesce(s.code_part,0) END AS code_part
    FROM project_backlog b JOIN project_issue_versions v USING(project_id,number,revision)
    LEFT JOIN project_finished f USING(project_id,number,revision)
    LEFT JOIN LATERAL (
        SELECT l.task_id,l.stage,l.analysis_round,t.status,t.resume_at,t.pause_reason,t.error->>'code' AS error_code,
               a.task_id AS analysis_id, a.author_model, r.passed, l.rework_round,
               CASE WHEN l.stage='PLAN_REVIEW' THEN l.task_id ELSE coalesce(l.dev_review,l.revision_of) END AS feedback_id,
               l.dev_turn, step.commit_sha AS dev_commit, l.code_round,l.code_part,c.verdict,
               CASE WHEN l.stage='DEVELOPMENT' AND step.outcome='PASSED' THEN step.task_id ELSE l.code_step END AS code_step,
               l.stage='REVIEW' AND t.status='SUCCEEDED' AND c.verdict='CHANGES' AND l.code_round<2 AS revise_code,
               CASE WHEN step.intermediate_passed IS FALSE AND step.outcome='STEP'
                    THEN 'REPAIR' ELSE step.outcome END AS outcome,
               step.intermediate_passed IS FALSE AS needs_fix,
               t.status='SUCCEEDED' AND ((l.stage='PLAN_REVIEW' AND r.passed)
                   OR (l.stage='DEVELOPMENT' AND step.outcome IN ('STEP','REPAIR'))) AS next_step,
               t.status='SUCCEEDED' AND l.stage='PLAN_REVIEW' AND NOT r.passed
                   AND ((l.rework_round<2 AND r.allow_revision)
                        OR (l.rework_round=2 AND r.target_criterion IS NOT NULL)) AS needs_revision,
               t.status='SUCCEEDED' AND l.stage IN ('ANALYSIS','PLAN_REVISION') AND a.markdown IS NOT NULL
                   AND a.author_model IS NOT NULL AS needs_review,
               a.markdown IS NOT NULL AS ready, questions.pending>0 AS waiting,
               t.status='SUCCEEDED' AND l.stage='ANALYSIS' AND l.analysis_round<2
                   AND questions.total>0 AND questions.pending=0 AS follow_up
        FROM project_task_links l JOIN tasks t ON t.id=l.task_id
        LEFT JOIN project_task_links previous ON previous.task_id=l.revision_of
        LEFT JOIN project_development_steps step ON step.task_id=coalesce(l.code_step,l.task_id)
        LEFT JOIN project_code_reviews c ON c.task_id=l.task_id
        LEFT JOIN project_task_links approved ON approved.task_id=l.dev_review
        LEFT JOIN project_analyses a ON a.task_id=CASE
            WHEN l.stage='PLAN_REVISION' AND t.status<>'SUCCEEDED' THEN previous.review_of
            ELSE coalesce(approved.review_of,l.review_of,l.task_id) END
        LEFT JOIN project_plan_reviews r ON r.task_id=l.task_id
        CROSS JOIN LATERAL (SELECT count(*) AS total, count(*) FILTER (WHERE answer IS NULL) AS pending
                            FROM project_questions x WHERE x.task_id=a.task_id) questions
        WHERE l.project_id=b.project_id AND l.number=b.number AND l.revision=b.revision
          AND (l.decision_version IS NULL OR l.decision_version=v.decision_version)
          -- Failed owner checks have no verdict. Keep the prior decision and pending question actionable.
          AND (l.rereview_of IS NULL OR t.status<>'FAILED')
        ORDER BY t.created_at DESC,t.id DESC LIMIT 1
    ) s ON true;

CREATE OR REPLACE VIEW project_dispatch_candidates AS
    SELECT q.project_id,q.number,q.revision,q.decision,q.decision_version,q.title,q.priority,q.issue_state,
           q.criteria,q.input_bytes,q.blockers,
           CASE WHEN req.task_id IS NOT NULL THEN 'DEVELOPMENT' ELSE q.stage END AS stage,
           q.task_id,q.status,q.resume_at,q.pause_reason,q.error_code,
           p.owner_id,p.repository,p.last_success_at,q.analysis_round,q.analysis_id,q.author_model,q.rework_round,q.feedback_id,
           q.dev_turn,q.dev_commit,
           CASE WHEN req.task_id IS NOT NULL THEN 'CONTEXT' ELSE q.dev_outcome END AS dev_outcome,
           q.code_round,q.code_step,q.code_part
    FROM project_pipeline q JOIN github_projects p ON p.id=q.project_id
    LEFT JOIN project_context_requests req ON req.task_id=q.task_id AND q.stage='DEVELOPMENT_BLOCKED'
       AND q.dev_outcome='BLOCKED' AND q.status='SUCCEEDED'
       AND EXISTS (SELECT 1 FROM project_development_steps s WHERE s.task_id=q.task_id AND s.files='[]'::jsonb)
    WHERE NOT p.paused AND p.sync_token IS NULL AND p.last_error IS NULL
      AND (q.stage IN ('ANALYSIS','PLAN_REVISION','PLAN_REVIEW','DEVELOPMENT') OR req.task_id IS NOT NULL
           OR (q.stage='REVIEW' AND EXISTS (
               SELECT 1 FROM project_development_steps checked JOIN project_task_links origin ON origin.task_id=checked.task_id
               WHERE checked.task_id=q.code_step AND checked.commit_sha=q.dev_commit
                 AND checked.outcome='PASSED' AND checked.check_version>=4 AND checked.verified_at IS NOT NULL
                 AND checked.image_digest IS NOT NULL AND origin.dev_review=q.feedback_id AND origin.code_round=q.code_round)))
      AND q.criteria>0 AND q.input_bytes<=24000 AND cardinality(q.blockers)=0;


CREATE OR REPLACE VIEW project_dispatchable AS
    SELECT * FROM project_dispatch_candidates WHERE status IS NULL OR status IN ('QUEUED','RUNNING');
