ALTER TABLE wa.team_admission_operation
    DROP CONSTRAINT ck_team_admission_action,
    ADD CONSTRAINT ck_team_admission_action CHECK (action IN ('ADMIT_PASSENGER', 'ISSUE_DRIVER_INVITE',
        'RENEW_DRIVER_INVITE', 'ISSUE_TEST_PASSENGER_INVITE', 'APPROVE_TEST_LINK', 'REJECT_TEST_LINK',
        'RECTIFY_TEST_POINT', 'APPROVE_TEST_POINT', 'CLOSE_TEST_LINK', 'DEMO_NOTICE'));

CREATE TABLE wa.team_demo_notice (
    outbox_id UUID PRIMARY KEY REFERENCES wa.message_outbox (id),
    operation_id UUID NOT NULL UNIQUE REFERENCES wa.team_admission_operation (id),
    recipient_identity_id UUID NOT NULL,
    recipient_source_event_id UUID NOT NULL,
    environment TEXT NOT NULL CHECK (btrim(environment) <> ''),
    instance_id TEXT NOT NULL CHECK (btrim(instance_id) <> ''),
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT fk_team_demo_notice_recipient FOREIGN KEY (recipient_source_event_id, recipient_identity_id)
        REFERENCES wa.integration_inbox (id, identity_id)
);

CREATE INDEX ix_team_demo_notice_recipient_created ON wa.team_demo_notice (recipient_identity_id, created_at);
