ALTER TABLE inbound_event DROP CONSTRAINT inbound_event_status_check;
ALTER TABLE inbound_event ADD CONSTRAINT inbound_event_status_check
    CHECK (status IN ('PREPARED', 'SENT', 'FAILED', 'EXPIRED', 'SKIPPED'));
