ALTER TABLE defense_session_assignment ADD COLUMN booking_request_key VARCHAR(64),
    ADD CONSTRAINT defense_booking_request_key_self_service
        CHECK (booking_request_key IS NULL OR (source = 'STUDENT' AND expected_round = 1));

-- A cancelled or used booking still owns the key of the successful request.
CREATE UNIQUE INDEX idx_defense_booking_request_key
    ON defense_session_assignment (student_id, booking_request_key) WHERE booking_request_key IS NOT NULL;
