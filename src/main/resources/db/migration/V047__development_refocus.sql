-- Refocusing a stopped edit consumes an owner confirmation, never a new model request round.
ALTER TABLE project_previews DROP CONSTRAINT project_previews_action_check;
ALTER TABLE project_previews ADD CHECK (action IN
    ('APPROVED','REJECTED','TARGET_REVISION','REREVIEW','ACCEPT_IDEA','DECLINE_IDEA','REFOCUS'));
ALTER TABLE project_actions DROP CONSTRAINT project_actions_action_check;
ALTER TABLE project_actions ADD CHECK (action IN
    ('APPROVED','REJECTED','PAUSE','RESUME','REVISE','TARGET_REVISION','REREVIEW','ACCEPT_IDEA','DECLINE_IDEA','REFOCUS'));
