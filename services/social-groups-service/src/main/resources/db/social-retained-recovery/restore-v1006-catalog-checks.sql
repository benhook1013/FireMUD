-- Re-establish the exact retained V1006 definition after a qualified logical restore.
-- Run only as the Social schema owner, in restore quarantine after normal Flyway validation.
-- The connection's current schema must be the exact restored Social schema.
DO $restore$
DECLARE
    owner_schema NAME := current_schema();
    sealed_epoch BIGINT;
    sealed_bytes BYTEA;
    current_bytes BYTEA;
    known_change RECORD;
    expected_restored JSONB;
    fact_index INTEGER;
BEGIN
    PERFORM pg_catalog.set_config('search_path', pg_catalog.quote_ident(owner_schema)
        || ', pg_catalog, pg_temp', true);

    LOCK TABLE social_runtime_family_classification IN ACCESS EXCLUSIVE MODE;
    LOCK TABLE social_runtime_family_catalog_epoch, social_runtime_family_catalog_snapshot
        IN SHARE MODE;

    SELECT catalog_epoch, catalog_bytes INTO STRICT sealed_epoch, sealed_bytes
    FROM social_runtime_family_catalog_epoch ORDER BY catalog_epoch DESC LIMIT 1;

    IF sealed_epoch <> 3 OR NOT social_runtime_family_catalog_installed() THEN
        RAISE EXCEPTION 'Expected the retained Social V1006 catalog';
    END IF;

    current_bytes := social_runtime_family_catalog_bytes(sealed_epoch);
    IF current_bytes = sealed_bytes THEN
        RETURN;
    END IF;
    expected_restored := convert_from(sealed_bytes, 'UTF8')::jsonb;

    -- With PostgreSQL 18, logical restore deparses the four original varchar IN checks
    -- as text-array comparisons with equivalent text casts on each literal.
    FOR known_change IN SELECT * FROM (VALUES
        ('social_runtime_family_classification_check1',
         'sha256:d943d0f1e0dcac3a475c9082b88ee6c0d2853e273a8b49f2110144918b3732b8',
         'sha256:6c9337f1e407d826aed64cbf4c3ac643447d4ddc0b9d3d18b687889c8ee9be82'),
        ('social_runtime_family_classification_family_role_check',
         'sha256:0982817efb67f766cfd8b428a9a62b784c5638454df70f758318750b4dd32e36',
         'sha256:9d4aa6280f7770a586752005d7dc3c03cbca098a9a7f397c54fd5d9e242f44e5'),
        ('social_runtime_family_classification_fresh_disposition_check',
         'sha256:81d27aa490ecd9dd81de78d8e30eee54a4ae7e4ed748039e333e95c0ded23063',
         'sha256:917e0075107abcc89a884abf65dc78a4e7c37236a34430ae95a79ec71551fb22'),
        ('social_runtime_family_classification_target_owner_check',
         'sha256:514b13fa4cfce2a815be1aa5bce1b56090a8494297a7d5a6825763d5306df44d',
         'sha256:4efb4c0d5d9f9b64aefe9bc2c257ecc37fa3f1f44910e2972044bfd873052c4f')
    ) AS expected(constraint_name, sealed_digest, restored_digest) LOOP
        SELECT ordinality - 1 INTO STRICT fact_index
        FROM jsonb_array_elements(expected_restored->'schemaFacts') WITH ORDINALITY AS facts(fact, ordinality)
        WHERE fact->>'kind' = 'CONSTRAINT'
          AND fact->>'identity' = 'social_runtime_family_classification.' || known_change.constraint_name
          AND fact->>'definitionDigest' = known_change.sealed_digest;
        expected_restored := jsonb_set(expected_restored,
            ARRAY['schemaFacts', fact_index::text, 'definitionDigest'],
            to_jsonb(known_change.restored_digest));
    END LOOP;

    IF convert_from(current_bytes, 'UTF8')::jsonb IS DISTINCT FROM expected_restored THEN
        RAISE EXCEPTION 'Social restore drift exceeds the four qualified CHECK definitions';
    END IF;

    -- The following four predicates are the original V1004 definitions.
    ALTER TABLE social_runtime_family_classification
        DROP CONSTRAINT social_runtime_family_classification_family_role_check,
        DROP CONSTRAINT social_runtime_family_classification_fresh_disposition_check,
        DROP CONSTRAINT social_runtime_family_classification_target_owner_check,
        DROP CONSTRAINT social_runtime_family_classification_check1,
        ADD CONSTRAINT social_runtime_family_classification_family_role_check CHECK (family_role IN
        ('GUILD_DEFINITION_ACL','GUILD_MEMBERSHIP_ACL','SOCIAL_RELATIONSHIP','OWNERSHIP_DRIFT',
         'PLAYER_HISTORY','EFFECT_REPLAY','ACCOUNT_IDENTITY_CARRIER','OPERATIONAL_EVIDENCE',
         'MIGRATION_HISTORY','CATALOG')),
        ADD CONSTRAINT social_runtime_family_classification_fresh_disposition_check CHECK (fresh_disposition IN
        ('GUILD_SUBJECT_TYPE_UNSUPPORTED','GUILD_CHILD_TENANT_IDENTITY_UNPROVEN',
         'RELATIONSHIP_BLOCK_LIFECYCLE_UNIMPLEMENTED','ACCOUNT_PAIR_SCOPE_DRIFT',
         'ENTITY_VALUE_OWNERSHIP_DRIFT_BLOCKING',
         'CHAT_HISTORY_RETENTION_VIEW_AND_WHISPER_SCOPE_UNPROVEN',
         'CHAT_EFFECT_REPLAY_DIGEST_AND_HORIZON_UNPROVEN',
         'MAIL_HISTORY_RETENTION_AND_ACKNOWLEDGEMENT_UNPROVEN',
         'ACCOUNT_IDENTITY_CARRIER_ONLY','SAGA_ADOPTER_UNRESOLVED',
         'MIGRATION_HISTORY_ONLY','CATALOG_ONLY')),
        ADD CONSTRAINT social_runtime_family_classification_target_owner_check CHECK (target_owner IN
        ('NONE','ACCOUNT_SERVICE','ENTITY_MANAGEMENT_SERVICE')),
        ADD CONSTRAINT social_runtime_family_classification_check1 CHECK (
        (fresh_disposition = 'GUILD_SUBJECT_TYPE_UNSUPPORTED'
            AND family_role IN ('GUILD_DEFINITION_ACL','GUILD_MEMBERSHIP_ACL') AND target_owner='NONE')
        OR (fresh_disposition IN ('GUILD_CHILD_TENANT_IDENTITY_UNPROVEN',
                                  'RELATIONSHIP_BLOCK_LIFECYCLE_UNIMPLEMENTED',
                                  'ACCOUNT_PAIR_SCOPE_DRIFT')
            AND family_role='SOCIAL_RELATIONSHIP' AND target_owner='NONE')
        OR (fresh_disposition='ENTITY_VALUE_OWNERSHIP_DRIFT_BLOCKING'
            AND family_role='OWNERSHIP_DRIFT' AND target_owner='ENTITY_MANAGEMENT_SERVICE')
        OR (fresh_disposition IN ('CHAT_HISTORY_RETENTION_VIEW_AND_WHISPER_SCOPE_UNPROVEN',
                                  'MAIL_HISTORY_RETENTION_AND_ACKNOWLEDGEMENT_UNPROVEN')
            AND family_role='PLAYER_HISTORY' AND target_owner='NONE')
        OR (fresh_disposition='CHAT_EFFECT_REPLAY_DIGEST_AND_HORIZON_UNPROVEN'
            AND family_role='EFFECT_REPLAY' AND target_owner='NONE')
        OR (fresh_disposition='ACCOUNT_IDENTITY_CARRIER_ONLY'
            AND family_role='ACCOUNT_IDENTITY_CARRIER' AND target_owner='ACCOUNT_SERVICE')
        OR (fresh_disposition='SAGA_ADOPTER_UNRESOLVED'
            AND family_role='OPERATIONAL_EVIDENCE' AND target_owner='NONE')
        OR (fresh_disposition='MIGRATION_HISTORY_ONLY'
            AND family_role='MIGRATION_HISTORY' AND target_owner='NONE')
        OR (fresh_disposition='CATALOG_ONLY' AND family_role='CATALOG' AND target_owner='NONE')
    );

    IF social_runtime_family_catalog_bytes(sealed_epoch) IS DISTINCT FROM sealed_bytes THEN
        RAISE EXCEPTION 'Restored Social schema does not match the retained catalog';
    END IF;
END;
$restore$;
