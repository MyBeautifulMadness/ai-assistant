-- A publication is bound to the exact code review. A receipt is not proof of delivery.
CREATE TABLE project_pull_requests (
    review_id uuid PRIMARY KEY REFERENCES project_code_reviews(task_id),
    project_id uuid NOT NULL REFERENCES github_projects(id),
    number integer NOT NULL,
    revision integer NOT NULL,
    decision_version bigint NOT NULL,
    base_sha text NOT NULL CHECK (base_sha ~ '^[0-9a-f]{40}$'),
    head_sha text NOT NULL CHECK (head_sha ~ '^[0-9a-f]{40}$'),
    pull_request integer CHECK (pull_request>0),
    phase text NOT NULL DEFAULT 'PUBLISH' CHECK (phase IN
        ('PUBLISH','CI','OWNER','GREEN','MERGING','MERGED','VERIFIED','CLOSED','BLOCKED')),
    detail text NOT NULL DEFAULT '',
    run_id bigint,
    attempt integer,
    merge_sha text CHECK (merge_sha ~ '^[0-9a-f]{40}$'),
    created_at timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz,
    updated_at timestamptz NOT NULL DEFAULT now(),
    next_poll timestamptz NOT NULL DEFAULT now(),
    lease uuid,
    UNIQUE(project_id,number,revision,decision_version),
    UNIQUE(project_id,pull_request),
    FOREIGN KEY(project_id,number,revision) REFERENCES project_issue_versions(project_id,number,revision)
);

-- All parts must refer to the same input, accepted plan and locally tested Sol commit.
CREATE VIEW project_reviewed_code AS
SELECT q.project_id,q.number,q.revision,q.decision_version,q.task_id AS review_id,q.feedback_id AS plan_id,
       r.base_sha,r.commit_sha AS head_sha
FROM project_pipeline q
JOIN project_code_reviews r ON r.task_id=q.task_id
JOIN project_development_steps s ON s.task_id=q.code_step AND s.commit_sha=r.commit_sha
JOIN project_task_links d ON d.task_id=s.task_id AND d.dev_review=q.feedback_id AND d.code_round=q.code_round
JOIN project_plan_reviews plan ON plan.task_id=d.dev_review AND plan.passed
JOIN project_analyses a ON a.task_id=q.analysis_id AND a.base_sha=r.base_sha
WHERE q.stage='CODE_REVIEWED' AND q.status='SUCCEEDED' AND q.decision='APPROVED'
    AND q.issue_state='open' AND cardinality(q.blockers)=0 AND q.dev_commit=r.commit_sha
    AND s.outcome='PASSED' AND s.verified_at IS NOT NULL AND s.check_version>=4 AND s.image_digest IS NOT NULL
    AND r.verdict='APPROVED' AND cardinality(r.missing)=0 AND r.part_count=q.code_part
    AND (SELECT count(*)=1 AND bool_and(c.state='SETTLED' AND c.model='chatgpt_plan/gpt-6.2-sol')
         FROM llm_budget_calls c WHERE c.task_id=s.task_id AND c.operation='CHAT')
    AND r.part_count=(SELECT count(*) FROM project_task_links l
         JOIN project_code_reviews part ON part.task_id=l.task_id
         JOIN tasks t ON t.id=l.task_id AND t.status='SUCCEEDED'
         WHERE l.code_step=q.code_step AND l.code_part BETWEEN 1 AND r.part_count AND l.dev_review=q.feedback_id
           AND l.code_round=q.code_round AND part.part_count=r.part_count AND part.base_sha=r.base_sha
           AND part.commit_sha=r.commit_sha AND part.fingerprint=r.fingerprint
           AND part.reviewer_model='chatgpt_plan/gpt-6.3-astra'
           AND part.verdict=CASE WHEN l.code_part=r.part_count THEN 'APPROVED' ELSE 'MORE' END
           AND (SELECT count(*)=1 AND bool_and(c.state='SETTLED' AND c.model=part.reviewer_model AND c.routing_reason='REVIEW')
                FROM llm_budget_calls c WHERE c.task_id=l.task_id AND c.operation='CHAT'));
