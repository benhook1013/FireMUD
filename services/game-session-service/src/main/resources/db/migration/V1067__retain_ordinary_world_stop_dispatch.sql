ALTER TABLE game_instances
    ADD COLUMN stop_request_id UUID,
    ADD COLUMN stop_expected_active_epoch BIGINT,
    ADD CONSTRAINT chk_game_instance_ordinary_stop_dispatch CHECK (
        (stop_request_id IS NULL AND stop_expected_active_epoch IS NULL)
        OR (stop_request_id IS NOT NULL AND status = 'STOPPING'
            AND (stop_expected_active_epoch IS NULL OR stop_expected_active_epoch > 0))
    );
