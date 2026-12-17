-- [jooq ignore start]
DO $$
BEGIN
    IF NOT social_runtime_family_catalog_installed() OR NOT EXISTS (
        SELECT 1 FROM social_runtime_family_catalog_epoch epoch
        WHERE epoch.catalog_epoch=(SELECT max(catalog_epoch) FROM social_runtime_family_catalog_epoch)
          AND epoch.catalog_bytes=social_runtime_family_catalog_bytes(epoch.catalog_epoch)
    ) THEN
        RAISE EXCEPTION 'Exact previous Social catalog epoch required' USING ERRCODE='23514';
    END IF;
END;
$$;
-- [jooq ignore stop]

-- Passive Social-owned storage. Admission must resolve the exact tenant, namespace,
-- character and faction before accessing it. No legacy standing rows are imported.
CREATE TABLE social_factions (
    tenant_id UUID NOT NULL CHECK (tenant_id <> '00000000-0000-0000-0000-000000000000'),
    faction_id UUID NOT NULL CHECK (faction_id <> '00000000-0000-0000-0000-000000000000'),
    PRIMARY KEY (tenant_id, faction_id)
);

CREATE TABLE social_faction_standings (
    tenant_id UUID NOT NULL,
    playable_state_namespace_id UUID NOT NULL
        CHECK (playable_state_namespace_id <> '00000000-0000-0000-0000-000000000000'),
    character_id UUID NOT NULL CHECK (character_id <> '00000000-0000-0000-0000-000000000000'),
    faction_id UUID NOT NULL,
    reputation INTEGER NOT NULL,
    PRIMARY KEY (tenant_id, playable_state_namespace_id, character_id, faction_id),
    FOREIGN KEY (tenant_id, faction_id) REFERENCES social_factions (tenant_id, faction_id)
);

-- [jooq ignore start]
-- Replace the three enum checks and their combined role/disposition/owner check.
-- Identify the V1004 checks by their bound columns rather than PostgreSQL-generated names.
DO $$
DECLARE
    v_name NAME;
    v_removed INTEGER := 0;
BEGIN
    FOR v_name IN
        SELECT DISTINCT c.conname FROM pg_constraint c
        JOIN pg_attribute a ON a.attrelid=c.conrelid AND a.attnum=ANY(c.conkey)
        WHERE c.conrelid='social_runtime_family_classification'::regclass AND c.contype='c'
          AND a.attname IN ('family_role','fresh_disposition','target_owner')
    LOOP
        EXECUTE format('ALTER TABLE social_runtime_family_classification DROP CONSTRAINT %I',v_name);
        v_removed := v_removed+1;
    END LOOP;
    IF v_removed<>4 THEN
        RAISE EXCEPTION 'Expected four previous Social classification checks' USING ERRCODE='23514';
    END IF;
END;
$$;

ALTER TABLE social_runtime_family_classification
    ADD CONSTRAINT social_classification_role_check CHECK (family_role IN
        ('GUILD_DEFINITION_ACL','GUILD_MEMBERSHIP_ACL','SOCIAL_RELATIONSHIP','OWNERSHIP_DRIFT',
         'PLAYER_HISTORY','EFFECT_REPLAY','ACCOUNT_IDENTITY_CARRIER','OPERATIONAL_EVIDENCE',
         'MIGRATION_HISTORY','CATALOG','SOCIAL_FACTION_STATE')),
    ADD CONSTRAINT social_classification_disposition_check CHECK (fresh_disposition IN
        ('GUILD_SUBJECT_TYPE_UNSUPPORTED','GUILD_CHILD_TENANT_IDENTITY_UNPROVEN',
         'RELATIONSHIP_BLOCK_LIFECYCLE_UNIMPLEMENTED','ACCOUNT_PAIR_SCOPE_DRIFT',
         'ENTITY_VALUE_OWNERSHIP_DRIFT_BLOCKING',
         'CHAT_HISTORY_RETENTION_VIEW_AND_WHISPER_SCOPE_UNPROVEN',
         'CHAT_EFFECT_REPLAY_DIGEST_AND_HORIZON_UNPROVEN',
         'MAIL_HISTORY_RETENTION_AND_ACKNOWLEDGEMENT_UNPROVEN',
         'ACCOUNT_IDENTITY_CARRIER_ONLY','SAGA_ADOPTER_UNRESOLVED',
         'MIGRATION_HISTORY_ONLY','CATALOG_ONLY','SOCIAL_FACTION_STORAGE_ADOPTION_UNPROVEN')),
    ADD CONSTRAINT social_classification_owner_check CHECK (target_owner IN
        ('NONE','ACCOUNT_SERVICE','ENTITY_MANAGEMENT_SERVICE','SOCIAL_GROUPS_SERVICE')),
    ADD CONSTRAINT social_classification_pairing_check CHECK (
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
        OR (fresh_disposition='SOCIAL_FACTION_STORAGE_ADOPTION_UNPROVEN'
            AND family_role='SOCIAL_FACTION_STATE' AND target_owner='SOCIAL_GROUPS_SERVICE')
    );

INSERT INTO social_runtime_family_classification
    (family_id, relation_name, component_name, family_role, fresh_disposition, target_owner)
VALUES
    ('social_factions','social_factions','','SOCIAL_FACTION_STATE','SOCIAL_FACTION_STORAGE_ADOPTION_UNPROVEN','SOCIAL_GROUPS_SERVICE'),
    ('social_faction_standings','social_faction_standings','','SOCIAL_FACTION_STATE','SOCIAL_FACTION_STORAGE_ADOPTION_UNPROVEN','SOCIAL_GROUPS_SERVICE');

CREATE OR REPLACE FUNCTION social_runtime_family_catalog_installed() RETURNS BOOLEAN
LANGUAGE SQL STABLE SET search_path = "${serviceSchema}", pg_catalog AS $$
    SELECT EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1004' AND script='V1004__social_owner_runtime_family_catalog.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1005' AND script='V1005__social_catalog_view_options.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1006' AND script='V1006__social_catalog_snapshot_exact_frames.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}"
        WHERE version='1007' AND script='V1007__social_faction_standing_storage.sql' AND success);
$$;

CREATE OR REPLACE FUNCTION social_runtime_family_catalog_bytes(p_epoch BIGINT) RETURNS BYTEA
LANGUAGE plpgsql STABLE
SET search_path = "${serviceSchema}", pg_catalog
AS $$
DECLARE
    v_families JSONB;
    v_facts JSONB;
BEGIN
    IF p_epoch IS NULL OR p_epoch <= 0 THEN
        RAISE EXCEPTION 'Positive Social catalog epoch required' USING ERRCODE='23514';
    END IF;
    IF EXISTS (
        SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
        WHERE n.nspname='${serviceSchema}' AND c.relkind IN ('r','p','f')
        EXCEPT SELECT relation_name FROM social_runtime_family_classification WHERE component_name=''
    ) OR EXISTS (
        SELECT 1 FROM social_runtime_family_classification f
        LEFT JOIN pg_namespace n ON n.nspname='${serviceSchema}'
        LEFT JOIN pg_class c ON c.relnamespace=n.oid AND c.relname=f.relation_name AND c.relkind IN ('r','p','f')
        WHERE c.oid IS NULL OR (f.component_name<>'' AND NOT EXISTS (
            SELECT 1 FROM pg_attribute a WHERE a.attrelid=c.oid AND a.attname=f.component_name
                AND a.attnum>0 AND NOT a.attisdropped))
    ) THEN
        RAISE EXCEPTION 'Unclassified or changed Social schema family' USING ERRCODE='23514';
    END IF;

    SELECT jsonb_agg(jsonb_build_object('familyId',family_id,'relation',relation_name,
        'component',component_name,'role',family_role,'freshDisposition',fresh_disposition,
        'targetOwner',target_owner) ORDER BY family_id COLLATE "C")
    INTO v_families FROM social_runtime_family_classification;

    WITH relations AS (
        SELECT c.* FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
        WHERE n.nspname='${serviceSchema}'
    ), definitions(kind,identity,definition) AS (
        SELECT 'TABLE',c.relname::TEXT,jsonb_build_array(c.relkind,c.relpersistence,
            c.relrowsecurity,c.relforcerowsecurity,c.reloptions,pg_get_partkeydef(c.oid))::TEXT
        FROM relations c WHERE c.relkind IN ('r','p','f')
        UNION ALL
        SELECT 'COLUMN',c.relname||'.'||a.attname,jsonb_build_array(a.attnum,
            format_type(a.atttypid,a.atttypmod),a.attnotnull,a.attidentity,a.attgenerated,
            pg_get_expr(d.adbin,d.adrelid),co.collname)::TEXT
        FROM relations c JOIN pg_attribute a ON a.attrelid=c.oid
        LEFT JOIN pg_attrdef d ON d.adrelid=c.oid AND d.adnum=a.attnum
        LEFT JOIN pg_collation co ON co.oid=a.attcollation
        WHERE c.relkind IN ('r','p','f','v','m') AND a.attnum>0 AND NOT a.attisdropped
        UNION ALL
        SELECT 'CONSTRAINT',c.relname||'.'||k.conname,
            jsonb_build_array(pg_get_constraintdef(k.oid,true),k.convalidated,k.condeferrable,k.condeferred)::TEXT
        FROM relations c JOIN pg_constraint k ON k.conrelid=c.oid
        UNION ALL
        SELECT 'INDEX',c.relname::TEXT,jsonb_build_array(pg_get_indexdef(c.oid),i.indisvalid,i.indisready)::TEXT
        FROM relations c JOIN pg_index i ON i.indexrelid=c.oid
        UNION ALL
        SELECT 'TRIGGER',c.relname||'.'||t.tgname,jsonb_build_array(pg_get_triggerdef(t.oid,true),t.tgenabled)::TEXT
        FROM relations c JOIN pg_trigger t ON t.tgrelid=c.oid WHERE NOT t.tgisinternal
        UNION ALL
        SELECT 'POLICY',c.relname||'.'||p.polname,
            jsonb_build_array(p.polcmd,p.polpermissive,
                (SELECT jsonb_agg(r.rolname ORDER BY r.rolname COLLATE "C") FROM pg_roles r WHERE r.oid=ANY(p.polroles)),
                pg_get_expr(p.polqual,p.polrelid),pg_get_expr(p.polwithcheck,p.polrelid))::TEXT
        FROM relations c JOIN pg_policy p ON p.polrelid=c.oid
        UNION ALL
        SELECT 'RULE',c.relname||'.'||r.rulename,pg_get_ruledef(r.oid,true)
        FROM relations c JOIN pg_rewrite r ON r.ev_class=c.oid
        UNION ALL
        SELECT 'ROUTINE',p.proname||'('||pg_get_function_identity_arguments(p.oid)||')',pg_get_functiondef(p.oid)
        FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
        WHERE n.nspname='${serviceSchema}' AND p.prokind IN ('f','p')
        UNION ALL
        SELECT 'SEQUENCE',c.relname::TEXT,(to_jsonb(s)-'seqrelid')::TEXT
        FROM relations c JOIN pg_sequence s ON s.seqrelid=c.oid
        UNION ALL
        SELECT 'VIEW',c.relname::TEXT,jsonb_build_array(pg_get_viewdef(c.oid,true),c.reloptions)::TEXT
        FROM relations c WHERE c.relkind IN ('v','m')
        UNION ALL
        SELECT 'TYPE',t.typname::TEXT,jsonb_build_array(t.typtype,t.typnotnull,t.typdefault,
            (SELECT jsonb_agg(e.enumlabel ORDER BY e.enumsortorder) FROM pg_enum e WHERE e.enumtypid=t.oid))::TEXT
        FROM pg_type t JOIN pg_namespace n ON n.oid=t.typnamespace WHERE n.nspname='${serviceSchema}'
        UNION ALL
        SELECT 'MIGRATION',installed_rank::TEXT||':'||coalesce(version,'repeatable')||':'||script,
            jsonb_build_array(version,type,script,checksum,success)::TEXT
        FROM "${flyway:table}" WHERE version IS DISTINCT FROM '1004' AND version IS DISTINCT FROM '1005'
            AND version IS DISTINCT FROM '1006' AND version IS DISTINCT FROM '1007'
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1004','V1004__social_owner_runtime_family_catalog.sql'
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1005','V1005__social_catalog_view_options.sql'
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1006','V1006__social_catalog_snapshot_exact_frames.sql'
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1007','V1007__social_faction_standing_storage.sql'
    )
    SELECT jsonb_agg(jsonb_build_object('kind',kind,'identity',identity,
        'definitionDigest','sha256:'||encode(sha256(convert_to(definition,'UTF8')),'hex'))
        ORDER BY (kind||'/'||identity) COLLATE "C") INTO v_facts FROM definitions;

    IF jsonb_array_length(v_families)>512 OR jsonb_array_length(v_facts)>16384 THEN
        RAISE EXCEPTION 'Complete Social catalog exceeds source bounds' USING ERRCODE='23514';
    END IF;
    RETURN convert_to(jsonb_build_object('schema','social-runtime-family-catalog/v1',
        'owner','social-groups-service','catalogEpoch',p_epoch::TEXT,
        'families',v_families,'schemaFacts',v_facts,
        'unimplementedContracts',jsonb_build_array(
            'CHAT_RESTRICTION_AND_REVISION',
            'DIRECTIONAL_BLOCK_LIFECYCLE',
            'ENTITY_ESCROW_REFERENCE_FAMILIES',
            'GAMEPLAY_WHISPER_NAMESPACE_SCOPE',
            'SAFETY_EVIDENCE_AND_CONTENT_FREE_RECEIPTS',
            'SOCIAL_PLAYER_STANDING_OWNER',
            'SOCIAL_SAGA_ADOPTER_CLASSIFICATION'))::TEXT,'UTF8');
END;
$$;

-- Replace every affected routine before sealing the next exact owner-local epoch.
INSERT INTO social_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM social_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT social_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
