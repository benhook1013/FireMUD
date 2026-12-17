-- A retained result is the exact terminal receipt for its original remote follow-up.
-- Its retention and any later payload minimization belong to separate owner policies.
-- [jooq ignore start]
CREATE FUNCTION reject_gs_remote_followup_result_update()
RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Remote follow-up result receipts cannot be updated' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER gs_remote_followup_result_immutable
    BEFORE UPDATE ON remote_followup_result
    FOR EACH ROW EXECUTE FUNCTION reject_gs_remote_followup_result_update();

DO $migration$
DECLARE
    definition TEXT;
    original TEXT := $needle$        ('1071.1','V1071.1__enforce_canonical_fixture_lifecycle_request_bytes.sql');$needle$;
    replacement TEXT := left(original,-1)||E',\n'||$entry$        ('1071.2','V1071.2__protect_remote_followup_result_receipts.sql');$entry$;
BEGIN
    SELECT pg_get_functiondef((quote_ident(current_schema())||'.gs_runtime_family_catalog_installers()')::regprocedure)
        INTO STRICT definition;
    IF (length(definition)-length(replace(definition,original,'')))/length(original)<>1 THEN
        RAISE EXCEPTION 'Expected exact predecessor catalog installer registry';
    END IF;
    EXECUTE replace(definition,original,replacement);
END;
$migration$;

INSERT INTO game_session_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT epoch,bytes,'sha256:'||encode(sha256(bytes),'hex') FROM (
    SELECT epoch,gs_runtime_family_catalog_bytes(epoch) AS bytes FROM (
        SELECT coalesce(max(catalog_epoch),0)+1 AS epoch FROM game_session_runtime_family_catalog_epoch
    ) next_epoch
) seal;
-- [jooq ignore stop]
