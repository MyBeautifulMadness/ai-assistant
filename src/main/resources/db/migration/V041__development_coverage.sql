-- Keep the verdict that admitted a local tip to REVIEW before real coverage was checked.
-- The current verdict remains on the step so normal repair limits, restart and retries apply.
ALTER TABLE project_development_steps ADD COLUMN check_version smallint NOT NULL DEFAULT 0
    CHECK (check_version >= 0);
CREATE TABLE project_final_rechecks (
    task_id uuid PRIMARY KEY REFERENCES project_development_steps(task_id),
    commit_sha text NOT NULL,
    previous_checks text NOT NULL,
    previous_image text,
    previous_verified_at timestamptz,
    previous_outcome text NOT NULL CHECK (previous_outcome = 'PASSED'),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE VIEW project_pending_coverage AS
    SELECT q.project_id,q.task_id,q.number,q.revision,q.decision_version,q.analysis_id,q.feedback_id,
           q.dev_commit,p.owner_id,p.repository,p.last_success_at,pos.repair_number
    FROM project_pipeline q JOIN github_projects p ON p.id=q.project_id
    JOIN project_development_steps s ON s.task_id=q.task_id
    JOIN project_development_positions pos ON pos.dev_review=q.feedback_id AND pos.turn=q.dev_turn
    WHERE q.stage='REVIEW' AND q.status='SUCCEEDED' AND q.decision='APPROVED'
      AND q.issue_state='open' AND cardinality(q.blockers)=0 AND q.criteria>0 AND q.input_bytes<=24000
      AND s.outcome='PASSED' AND s.check_version<4
      AND NOT p.paused AND p.sync_token IS NULL AND p.last_error IS NULL
      AND EXISTS (SELECT 1 FROM project_task_links l JOIN project_development_steps d ON d.task_id=l.task_id
                  WHERE l.dev_review=q.feedback_id AND (d.files @> '["scripts/collect-coverage.py"]'
                        OR d.files @> '["tests/prepare_admission_fixture.py"]' OR d.files @> '["tests/pr-admission.md"]'));
