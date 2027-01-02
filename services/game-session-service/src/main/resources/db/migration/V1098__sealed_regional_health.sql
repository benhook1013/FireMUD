ALTER TABLE gs_command_batch
    ADD COLUMN health_plan BYTEA CHECK (octet_length(health_plan) > 0),
    ADD COLUMN health_allocation BYTEA CHECK (octet_length(health_allocation) > 0),
    ADD COLUMN health_receipt BYTEA CHECK (octet_length(health_receipt) > 0),
    ADD CHECK (health_plan IS NOT NULL OR health_allocation IS NULL),
    ADD CHECK (health_allocation IS NOT NULL OR health_receipt IS NULL),
    ADD CHECK (health_plan IS NULL OR health_receipt IS NOT NULL OR finished_at IS NULL);

-- [jooq ignore start]
DO $migration$
DECLARE definition text; original text; replacement text;
BEGIN
    SELECT pg_get_functiondef('gs_runtime_family_catalog_installers()'::regprocedure) INTO STRICT definition;
    original := $needle$        ('1097','V1097__region_command_actor_index.sql');$needle$;
    replacement := left(original,-1)||E',\n'||$entry$        ('1098','V1098__sealed_regional_health.sql');$entry$;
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
