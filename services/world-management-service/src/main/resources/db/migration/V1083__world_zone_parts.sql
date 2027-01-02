-- Staging has no Draft visibility. A claim cannot acquire a second header, even across restarts.
CREATE TABLE world_draft_part (
    digest VARCHAR(71) PRIMARY KEY,
    content BYTEA NOT NULL CHECK (octet_length(content) BETWEEN 1 AND 262144)
);
CREATE TABLE world_draft_upload (
    commit_id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    version_id UUID NOT NULL,
    game_design_version_row_id BIGINT NOT NULL CHECK (game_design_version_row_id>0),
    binding_digest VARCHAR(71) NOT NULL CHECK (binding_digest ~ '^sha256:[0-9a-f]{64}$')
);
-- Expected digests and received pins are separate. Knowing a digest, even one used by
-- another commit, is not evidence that this upload delivered that part.
CREATE TABLE world_draft_part_slot (
    commit_id UUID NOT NULL REFERENCES world_draft_upload(commit_id),
    digest VARCHAR(71) NOT NULL,
    region_key VARCHAR(64) NOT NULL,
    zone_key VARCHAR(64) NOT NULL,
    part_number INTEGER NOT NULL,
    part_bytes INTEGER NOT NULL CHECK (part_bytes BETWEEN 1 AND 262144),
    PRIMARY KEY (commit_id,digest)
);
CREATE TABLE world_draft_part_pin (
    commit_id UUID NOT NULL REFERENCES world_draft_upload(commit_id),
    region_key VARCHAR(64) NOT NULL,
    zone_key VARCHAR(64) NOT NULL,
    part_number INTEGER NOT NULL CHECK (part_number >= 0),
    digest VARCHAR(71) NOT NULL REFERENCES world_draft_part(digest),
    PRIMARY KEY (commit_id,region_key,zone_key,part_number),
    UNIQUE (commit_id,digest),
    FOREIGN KEY (commit_id,digest) REFERENCES world_draft_part_slot(commit_id,digest)
);
-- Lead each index with the selective key. A freshly allocated version has no column statistics:
-- competing (commit_id, family, ...) prefixes can turn exact probes into whole-family scans.
CREATE INDEX world_part_places ON world_authored_topology_identity(template_id,commit_id,family);
CREATE INDEX world_part_templates ON world_authored_topology_identity(revision_id,commit_id,family,template_id);
CREATE INDEX world_part_runtime_parent ON world_canonical_instance_topology_identity(template_private_row_key,world_instance_id,family);

INSERT INTO world_runtime_family_classification
    (family_id, relation_name, family_role, state_class, fresh_disposition)
VALUES ('world_draft_part', 'world_draft_part', 'SOURCE', 'NOT_PAYLOAD', 'SOURCE_ONLY'),
    ('world_draft_upload', 'world_draft_upload', 'SOURCE', 'NOT_PAYLOAD', 'SOURCE_ONLY'),
    ('world_draft_part_slot', 'world_draft_part_slot', 'SOURCE', 'NOT_PAYLOAD', 'SOURCE_ONLY'),
    ('world_draft_part_pin', 'world_draft_part_pin', 'SOURCE', 'NOT_PAYLOAD', 'SOURCE_ONLY');

-- [jooq ignore start]
-- Private projections can be committed independently. They are not Draft tables.
-- Only the pin trigger writes them. The guarded writer consumes them at activation.
CREATE TABLE world_draft_part_place (
    commit_id UUID NOT NULL,
    digest VARCHAR(71) NOT NULL,
    family VARCHAR(16) NOT NULL CHECK (family IN ('ROOM','ROOM_EXIT')),
    template_id UUID NOT NULL,
    region_key VARCHAR(64) NOT NULL,
    private_row_key BIGINT NOT NULL,
    mapping_id BIGINT NOT NULL,
    epoch_id BIGINT NOT NULL,
    room_name VARCHAR(100),
    description TEXT,
    source_key BIGINT,
    destination UUID,
    destination_region VARCHAR(64),
    direction VARCHAR(32),
    PRIMARY KEY (template_id,commit_id),
    FOREIGN KEY (commit_id,digest) REFERENCES world_draft_part_pin(commit_id,digest)
);
-- Activation clears one commit. Batch reads supply all three keys, and destination
-- lookups still use the template-first primary key.
CREATE INDEX world_prepared_part ON world_draft_part_place(commit_id,digest,family);

-- The small activation receipt must commit with the original application, never alone.
-- It gives every transition the same locked owner and exact binding without copying
-- either into each room, exit, mapping and epoch.
CREATE TABLE world_draft_part_activation (
    transaction_id BIGINT PRIMARY KEY,
    commit_id UUID NOT NULL UNIQUE REFERENCES world_draft_upload(commit_id),
    tenant_id BIGINT NOT NULL,
    version_id BIGINT NOT NULL,
    binding_digest VARCHAR(71) NOT NULL
);
REVOKE ALL ON world_draft_part_activation FROM PUBLIC;
CREATE TRIGGER immutable_world_activation BEFORE UPDATE OR DELETE OR TRUNCATE ON world_draft_part_activation
    FOR EACH STATEMENT EXECUTE FUNCTION world_reject_authored_source_history_mutation();
CREATE FUNCTION world_require_part_application() RETURNS TRIGGER
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${serviceSchema}" AS $$
BEGIN
    IF NEW.transaction_id<>txid_current() OR NOT EXISTS (
        SELECT 1 FROM world_topology_draft_commit c JOIN world_draft_graph_application a
            USING(request_id,commit_id)
        WHERE c.commit_id=NEW.commit_id AND c.local_tenant_key=NEW.tenant_id
            AND c.local_version_key=NEW.version_id AND c.binding_digest=NEW.binding_digest
            AND c.application_transaction_id=NEW.transaction_id AND a.application_transaction_id=NEW.transaction_id
    ) THEN
        RAISE EXCEPTION 'World parts require the exact applied owner result' USING ERRCODE='23514';
    END IF;
    RETURN NULL;
END;
$$;
REVOKE ALL ON FUNCTION world_require_part_application() FROM PUBLIC;
CREATE CONSTRAINT TRIGGER require_world_part_application AFTER INSERT ON world_draft_part_activation
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION world_require_part_application();

-- Single-use exact NEW images for one bounded batch inside the locked writer.
CREATE TABLE world_draft_part_transition (
    transaction_id BIGINT NOT NULL,
    table_name VARCHAR(50) NOT NULL CHECK (table_name IN
        ('room','room_exit','world_design_aggregate_epoch','world_authored_topology_identity')),
    row_id BIGINT NOT NULL,
    expected_new JSONB NOT NULL,
    batch_number INTEGER NOT NULL,
    PRIMARY KEY (row_id,table_name,transaction_id)
);
-- The row trigger consumes a single key. The batch reader must also skip index entries for
-- rows consumed by earlier statements, which cannot be vacuumed in this transaction.
CREATE INDEX world_transition_batch ON world_draft_part_transition(batch_number,transaction_id,table_name);
REVOKE ALL ON world_draft_part_place,world_draft_part_transition FROM PUBLIC;

INSERT INTO world_runtime_family_classification
    (family_id, relation_name, family_role, state_class, fresh_disposition)
VALUES ('world_draft_part_place', 'world_draft_part_place', 'SOURCE', 'NOT_PAYLOAD', 'SOURCE_ONLY'),
    ('world_draft_part_activation', 'world_draft_part_activation', 'CONTROL', 'NOT_PAYLOAD', 'CONTROL_ONLY'),
    ('world_draft_part_transition', 'world_draft_part_transition', 'CONTROL', 'NOT_PAYLOAD', 'CONTROL_ONLY');

-- PostgreSQL computes the digest over the exact bytes, including on a direct database insert.
ALTER TABLE world_draft_part ADD CONSTRAINT ck_world_draft_part_digest
    CHECK (digest = 'sha256:' || encode(sha256(content),'hex'));

CREATE TRIGGER immutable_world_part_place BEFORE UPDATE OR TRUNCATE ON world_draft_part_place
    FOR EACH STATEMENT EXECUTE FUNCTION world_reject_authored_source_history_mutation();
-- The pinned bytes stay the source. Without these guards the service role could swap a
-- prepared row for one with other text between the upload and its application.
CREATE FUNCTION world_guard_part_place() RETURNS TRIGGER
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${serviceSchema}" AS $$
BEGIN
    IF TG_OP='INSERT' THEN
        IF pg_trigger_depth()<2 THEN
            RAISE EXCEPTION 'Only a pinned World part prepares its places' USING ERRCODE='23514';
        END IF;
    ELSIF EXISTS (SELECT 1 FROM removed r WHERE NOT EXISTS (SELECT 1 FROM world_draft_part_activation a
        WHERE a.commit_id=r.commit_id AND a.transaction_id=txid_current())) THEN
        RAISE EXCEPTION 'Only its own activation clears a prepared World part' USING ERRCODE='23514';
    END IF;
    RETURN NULL;
END;
$$;
REVOKE ALL ON FUNCTION world_guard_part_place() FROM PUBLIC;
CREATE TRIGGER guard_world_part_place_insert BEFORE INSERT ON world_draft_part_place
    FOR EACH STATEMENT EXECUTE FUNCTION world_guard_part_place();
CREATE TRIGGER guard_world_part_place_delete AFTER DELETE ON world_draft_part_place
    REFERENCING OLD TABLE AS removed FOR EACH STATEMENT EXECUTE FUNCTION world_guard_part_place();
CREATE TRIGGER immutable_world_part BEFORE UPDATE OR DELETE OR TRUNCATE ON world_draft_part
    FOR EACH STATEMENT EXECUTE FUNCTION world_reject_authored_source_history_mutation();
CREATE TRIGGER immutable_world_upload BEFORE UPDATE OR DELETE OR TRUNCATE ON world_draft_upload
    FOR EACH STATEMENT EXECUTE FUNCTION world_reject_authored_source_history_mutation();
CREATE TRIGGER immutable_world_slot BEFORE UPDATE OR DELETE OR TRUNCATE ON world_draft_part_slot
    FOR EACH STATEMENT EXECUTE FUNCTION world_reject_authored_source_history_mutation();
CREATE TRIGGER immutable_world_pin BEFORE UPDATE OR DELETE OR TRUNCATE ON world_draft_part_pin
    FOR EACH STATEMENT EXECUTE FUNCTION world_reject_authored_source_history_mutation();

-- The same UUIDv8 derivation as WorldManifest.placeId. Never include a Version or parent key.
CREATE FUNCTION world_place_id(tenant UUID, kind TEXT, place TEXT)
RETURNS UUID LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE AS $$
    SELECT encode(set_byte(set_byte(value,6,(get_byte(value,6)&15)|128),
        8,(get_byte(value,8)&63)|128),'hex')::UUID
    FROM (SELECT substring(sha256(convert_to('playable-dev-authored-place/v1' || E'\n' ||
        kind || E'\n' || tenant::TEXT || E'\n' || place, 'UTF8')) FROM 1 FOR 16) AS value) h;
$$;

-- An exact retry hits the existing pin and never fires this trigger. Resolve the
-- destination later because its part may not have arrived yet.
CREATE FUNCTION world_stage_zone_places() RETURNS TRIGGER
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${serviceSchema}" AS $$
DECLARE
    tenant UUID;
    part JSONB;
    node RECORD;
    source_id BIGINT;
BEGIN
    SELECT u.tenant_id,convert_from(p.content,'UTF8')::JSONB INTO STRICT tenant,part
    FROM world_draft_upload u JOIN world_draft_part_slot s USING(commit_id)
    JOIN world_draft_part p USING(digest)
    WHERE u.commit_id=NEW.commit_id AND s.digest=NEW.digest
        AND s.region_key=NEW.region_key AND s.zone_key=NEW.zone_key
        AND s.part_number=NEW.part_number AND s.part_bytes=octet_length(p.content);
    IF part->>'region' IS DISTINCT FROM NEW.region_key OR part->>'zone' IS DISTINCT FROM NEW.zone_key
        OR (part->>'number')::INTEGER IS DISTINCT FROM NEW.part_number THEN
        RAISE EXCEPTION 'World part identity differs' USING ERRCODE='23514';
    END IF;
    FOR node IN SELECT key,value FROM jsonb_each(part->'rooms') ORDER BY key COLLATE "C" LOOP
        source_id := nextval('room_id_seq');
        INSERT INTO world_draft_part_place(commit_id,digest,family,template_id,region_key,private_row_key,
            mapping_id,epoch_id,room_name,description)
        VALUES (NEW.commit_id,NEW.digest,'ROOM',world_place_id(tenant,'room',node.key),NEW.region_key,source_id,
            nextval('world_authored_topology_identity_id_seq'),nextval('world_design_aggregate_epoch_id_seq'),
            node.value->>'name',node.value->>'description');
        INSERT INTO world_draft_part_place(commit_id,digest,family,template_id,region_key,private_row_key,
            mapping_id,epoch_id,source_key,destination,destination_region,direction)
        SELECT NEW.commit_id,NEW.digest,'ROOM_EXIT',world_place_id(tenant,'exit',node.key || '/' || e.key),
            NEW.region_key,nextval('room_exit_id_seq'),nextval('world_authored_topology_identity_id_seq'),
            nextval('world_design_aggregate_epoch_id_seq'),source_id,world_place_id(tenant,'room',e.value->>'room'),
            e.value->>'region',upper(e.key)
        FROM jsonb_each(node.value->'exits') e ORDER BY e.key COLLATE "C";
    END LOOP;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION world_stage_zone_places() FROM PUBLIC;
CREATE TRIGGER prepare_zone_part AFTER INSERT ON world_draft_part_pin
    FOR EACH ROW EXECUTE FUNCTION world_stage_zone_places();

-- V1005 checks the full retained owner, source, OPEN fence, empty Version and region
-- epoch declarations under the same lock before constructing the file transitions.
-- No other caller can create one. Match and consume each image in its creating transaction.
DO $migration$
DECLARE
    original TEXT := pg_get_functiondef('"${serviceSchema}".world_consume_region_execution_manifest(text,text,jsonb,jsonb)'::REGPROCEDURE);
    marker TEXT := '    DELETE FROM "${serviceSchema}".world_region_draft_execution_manifest m
    USING "${serviceSchema}".world_authored_version_identity v,
        "${serviceSchema}".world_design_publication_fence_owner o';
BEGIN
    IF (length(original)-length(replace(original,marker,'')))/length(marker)<>1 THEN
        RAISE EXCEPTION 'Expected original World owner manifest';
    END IF;
    EXECUTE replace(original,marker,$guard$    IF actual_operation='INSERT' AND actual_old IS NULL AND actual_table IN
        ('room','room_exit','world_design_aggregate_epoch','world_authored_topology_identity') THEN
        DELETE FROM "${serviceSchema}".world_draft_part_transition t
        USING "${serviceSchema}".world_draft_part_activation a
        WHERE t.ctid=(SELECT found.ctid FROM (
                SELECT ctid,transaction_id,table_name,expected_new FROM "${serviceSchema}".world_draft_part_transition
                WHERE row_id=(actual_new->>'id')::BIGINT OFFSET 0
            ) found WHERE found.transaction_id=txid_current() AND found.table_name=actual_table
                AND found.expected_new=actual_new)
            AND a.transaction_id=txid_current()
            AND a.tenant_id=(actual_new->>'tenant_id')::BIGINT AND a.version_id=(actual_new->>'version_id')::BIGINT
            AND (actual_table<>'world_authored_topology_identity' OR
                (actual_new->>'commit_id'=a.commit_id::TEXT AND actual_new->>'family' IN ('ROOM','ROOM_EXIT')
                 AND actual_new->>'preparation_authority_kind' IS NULL))
            AND (actual_table<>'world_design_aggregate_epoch' OR
                (actual_new->>'aggregate_type' IN ('ROOM','ROOM_EXIT') AND actual_new->>'draft_revision_epoch'='1'));
        IF FOUND THEN RETURN TRUE; END IF;
    END IF;
$guard$ || marker);
END;
$migration$;

-- Create the bounded transaction-local manifest from the pin's private work. A destination
-- must exist in this same upload and in the region named by the exit. The private IDs are
-- reserved at upload, but only this transaction can advance the corresponding epochs.
CREATE FUNCTION world_install_zone_batch(
    parent world_authored_topology_identity, part_digest TEXT, zone_key BIGINT, edges BOOLEAN, batch INTEGER)
RETURNS VOID LANGUAGE plpgsql SET search_path = pg_catalog, "${serviceSchema}" AS $$
DECLARE
    kind TEXT := CASE WHEN edges THEN 'ROOM_EXIT' ELSE 'ROOM' END;
    planned BIGINT;
    written BIGINT;
BEGIN
    WITH selected AS MATERIALIZED (
        SELECT * FROM world_draft_part_place
        WHERE digest=part_digest AND commit_id=parent.commit_id AND family=kind
    ), images AS (
        SELECT p.*, to_jsonb(ROW(p.private_row_key,zone_key,p.room_name,p.description,
            parent.tenant_id,0,'','',parent.version_id)::room) AS content
        FROM selected p WHERE NOT edges
        UNION ALL
        SELECT p.*, to_jsonb(ROW(p.private_row_key,parent.tenant_id,p.source_key,
            target.private_row_key,1,0,p.direction,parent.version_id)::room_exit)
        FROM selected p CROSS JOIN LATERAL (
            SELECT commit_id,private_row_key,family,region_key FROM world_draft_part_place
            WHERE template_id=p.destination OFFSET 0
        ) target
        WHERE edges AND target.commit_id=parent.commit_id AND target.family='ROOM' AND target.region_key=p.destination_region
    ), transitions AS (
        INSERT INTO world_draft_part_transition
        SELECT txid_current(),t.name,t.key,t.image,batch FROM images p
        CROSS JOIN LATERAL (VALUES
            (lower(kind),p.private_row_key,p.content),
            ('world_authored_topology_identity',p.mapping_id,to_jsonb(ROW(
                p.mapping_id,parent.target_namespace,parent.canonical_tenant_id,parent.canonical_version_id,
                kind,p.template_id,p.private_row_key,parent.tenant_id,parent.version_id,
                parent.version_identity_operation_id,parent.request_id,parent.commit_id,parent.revision_id,
                parent.revision_order,NULL,NULL,NULL,NULL)::world_authored_topology_identity)),
            ('world_design_aggregate_epoch',p.epoch_id,to_jsonb(ROW(p.epoch_id,parent.tenant_id,
                parent.version_id,kind,p.private_row_key,1,CURRENT_TIMESTAMP::TIMESTAMP)::world_design_aggregate_epoch))
        ) t(name,key,image)
        RETURNING 1
    ) SELECT (SELECT count(*) FROM selected),count(*) INTO planned,written FROM transitions;
    IF written<>3*planned THEN
        RAISE EXCEPTION 'Unresolved World part destination' USING ERRCODE='23514';
    END IF;
    IF planned=0 THEN RETURN; END IF;
    INSERT INTO world_authored_topology_identity
    SELECT r.* FROM world_draft_part_transition t
    CROSS JOIN LATERAL jsonb_populate_record(NULL::world_authored_topology_identity,t.expected_new) r
    WHERE batch_number=batch AND transaction_id=txid_current() AND table_name='world_authored_topology_identity';
    IF edges THEN
        INSERT INTO room_exit
        SELECT r.* FROM world_draft_part_transition t
        CROSS JOIN LATERAL jsonb_populate_record(NULL::room_exit,t.expected_new) r
        WHERE batch_number=batch AND transaction_id=txid_current() AND table_name='room_exit';
    ELSE
        INSERT INTO room
        SELECT r.* FROM world_draft_part_transition t
        CROSS JOIN LATERAL jsonb_populate_record(NULL::room,t.expected_new) r
        WHERE batch_number=batch AND transaction_id=txid_current() AND table_name='room';
    END IF;
    INSERT INTO world_design_aggregate_epoch
    SELECT r.* FROM world_draft_part_transition t
    CROSS JOIN LATERAL jsonb_populate_record(NULL::world_design_aggregate_epoch,t.expected_new) r
    WHERE batch_number=batch AND transaction_id=txid_current() AND table_name='world_design_aggregate_epoch';
    IF EXISTS (SELECT 1 FROM world_draft_part_transition WHERE batch_number=batch AND transaction_id=txid_current()) THEN
        RAISE EXCEPTION 'Unconsumed World part transition' USING ERRCODE='23514';
    END IF;
END;
$$;
REVOKE ALL ON FUNCTION world_install_zone_batch(world_authored_topology_identity,TEXT,BIGINT,BOOLEAN,INTEGER) FROM PUBLIC;

-- Called only inside the original guarded fresh writer. Preserve the one-use OLD/NEW manifest,
-- mapping and zero-to-one CAS for every place. The enclosing region fence advances once.
CREATE FUNCTION world_insert_part_zone(
    p_owner JSONB, header JSONB, parent_mapping world_authored_topology_identity,
    place_id UUID, payload JSONB)
RETURNS BIGINT LANGUAGE plpgsql SET search_path = pg_catalog, "${serviceSchema}" AS $$
DECLARE
    m "${serviceSchema}".world_authored_topology_identity%ROWTYPE := parent_mapping;
    e "${serviceSchema}".world_design_aggregate_epoch%ROWTYPE;
    z "${serviceSchema}".zone%ROWTYPE;
    content JSONB;
BEGIN
    m.id := nextval('"${serviceSchema}".world_authored_topology_identity_id_seq');
    m.template_id := place_id;
    m.family := 'ZONE';
    m.private_row_key := nextval('zone_id_seq');
    INSERT INTO world_region_draft_execution_manifest VALUES (
        txid_current(),m.commit_id,'world_authored_topology_identity',m.id,'INSERT',
        m.version_identity_operation_id,m.tenant_id,m.version_id,p_owner,header,NULL,to_jsonb(m));
    INSERT INTO world_authored_topology_identity SELECT (m).*;

    content := payload || jsonb_build_object('id',m.private_row_key,'tenant_id',m.tenant_id,
        'version_id',m.version_id,'version',0);
    z := jsonb_populate_record(z,content);
    content := to_jsonb(z);
    INSERT INTO world_region_draft_execution_manifest VALUES (
        txid_current(),m.commit_id,'zone',m.private_row_key,'INSERT',
        m.version_identity_operation_id,m.tenant_id,m.version_id,p_owner,header,NULL,content);
    INSERT INTO zone SELECT (z).*;
    e.id := nextval('"${serviceSchema}".world_design_aggregate_epoch_id_seq');
    e.tenant_id := m.tenant_id;
    e.version_id := m.version_id;
    e.aggregate_type := 'ZONE';
    e.aggregate_id := m.private_row_key;
    e.draft_revision_epoch := 1;
    e.updated_at := CURRENT_TIMESTAMP;
    INSERT INTO world_region_draft_execution_manifest VALUES (
        txid_current(),m.commit_id,'world_design_aggregate_epoch',e.id,'INSERT',
        m.version_identity_operation_id,m.tenant_id,m.version_id,p_owner,header,NULL,to_jsonb(e));
    INSERT INTO world_design_aggregate_epoch SELECT (e).*;
    RETURN m.private_row_key;
END;
$$;
REVOKE ALL ON FUNCTION world_insert_part_zone(JSONB,JSONB,world_authored_topology_identity,UUID,JSONB) FROM PUBLIC;

-- Allocation and edge resolution both follow region, zone, part order. No room ID map or
-- aggregate of part bytes is needed. All target resolution is through indexed local identities.
CREATE FUNCTION world_apply_zone_parts(p_owner JSONB, p_binding JSONB)
RETURNS VOID LANGUAGE plpgsql SET search_path = pg_catalog, "${serviceSchema}" AS $$
DECLARE
    commit_key UUID := (p_binding->>'commitId')::UUID;
    tenant UUID := (p_binding->>'canonicalTenantId')::UUID;
    world JSONB := p_binding->'world';
    ref JSONB;
    raw BYTEA;
    part JSONB;
    header JSONB;
    region_map "${serviceSchema}".world_authored_topology_identity%ROWTYPE;
    zone_key BIGINT;
    source_template UUID;
    seq INTEGER;
    start_key BIGINT;
BEGIN
    IF EXISTS (SELECT 1 FROM world_draft_part_transition WHERE transaction_id=txid_current()) THEN
        RAISE EXCEPTION 'Unclaimed World part transition' USING ERRCODE='23514';
    END IF;
    IF (SELECT count(*) FROM world_draft_part_pin WHERE commit_id=commit_key)
        IS DISTINCT FROM jsonb_array_length(world->'parts') THEN
        RAISE EXCEPTION 'Incomplete world part set' USING ERRCODE='23514';
    END IF;
    SELECT jsonb_build_object('canonicalTenantId',tenant,'canonicalVersionId',p_binding->>'canonicalVersionId',
        'requestId',p_binding->>'requestId','commitId',commit_key,'bindingDigest',binding_digest) INTO STRICT header
        FROM world_draft_upload WHERE commit_id=commit_key AND tenant_id=tenant
            AND version_id=(p_binding->>'canonicalVersionId')::UUID
            AND game_design_version_row_id=(p_binding->'target'->>'gameDesignVersionRowId')::BIGINT;
    INSERT INTO world_draft_part_activation
    SELECT txid_current(),commit_key,local_tenant_key,local_version_key,header->>'bindingDigest'
    FROM world_authored_version_identity WHERE operation_id=(p_owner->>'versionIdentityOperationId')::UUID;
    FOR pass IN 1..2 LOOP
        seq := 0;
        FOR ref IN SELECT value FROM jsonb_array_elements(world->'parts') LOOP
            SELECT content INTO STRICT raw FROM world_draft_part_pin p JOIN world_draft_part USING(digest)
            WHERE p.commit_id=commit_key AND p.region_key=ref->>'region' AND p.zone_key=ref->>'zone'
                AND p.part_number=(ref->>'number')::INTEGER AND p.digest=ref->>'digest';
            IF octet_length(raw) IS DISTINCT FROM (ref->>'bytes')::INTEGER
                OR 'sha256:' || encode(sha256(raw),'hex') IS DISTINCT FROM ref->>'digest' THEN
                RAISE EXCEPTION 'World part bytes differ' USING ERRCODE='23514';
            END IF;
            part := convert_from(raw,'UTF8')::JSONB;
            IF part->'region' IS DISTINCT FROM ref->'region' OR part->'zone' IS DISTINCT FROM ref->'zone'
                OR part->'number' IS DISTINCT FROM ref->'number' THEN
                RAISE EXCEPTION 'World part identity differs' USING ERRCODE='23514';
            END IF;
            source_template := world_place_id(tenant,'region',ref->>'region');
            SELECT * INTO STRICT region_map FROM world_authored_topology_identity m
            WHERE m.commit_id=commit_key AND m.family='REGION'
                AND m.template_id=source_template;
            region_map.revision_id := world_place_id(tenant,'part',(ref->>'zone') || '/' || (ref->>'number'));
            region_map.revision_order := (jsonb_array_length(p_binding->'revisions')+seq)::TEXT;
            seq := seq+1;
            IF pass=1 THEN
                IF ref->>'number'='0' THEN
                    zone_key := world_insert_part_zone(p_owner,header,region_map,
                        world_place_id(tenant,'zone',ref->>'zone'),jsonb_build_object(
                            'region_id',region_map.private_row_key,'name',part->>'name'));
                ELSE
                    source_template := world_place_id(tenant,'zone',ref->>'zone');
                    SELECT z.id INTO STRICT zone_key FROM world_authored_topology_identity m JOIN zone z ON z.id=m.private_row_key
                    WHERE m.commit_id=commit_key AND m.family='ZONE'
                        AND m.template_id=source_template
                        AND z.region_id=region_map.private_row_key AND z.name=part->>'name';
                END IF;
            END IF;
            PERFORM world_install_zone_batch(region_map,ref->>'digest',zone_key,pass=2,2*seq+pass);
        END LOOP;
    END LOOP;
    source_template := world_place_id(tenant,'room',world->>'start');
    SELECT private_row_key INTO STRICT start_key FROM world_authored_topology_identity
        WHERE commit_id=commit_key AND family='ROOM' AND template_id=source_template;
    IF EXISTS (SELECT 1 FROM room_exit e WHERE e.tenant_id=region_map.tenant_id AND e.version_id=region_map.version_id
        AND NOT EXISTS (SELECT 1 FROM (
                SELECT to_room_id,direction FROM room_exit WHERE from_room_id=e.to_room_id OFFSET 0
            ) b WHERE b.to_room_id=e.from_room_id
            AND b.direction=CASE e.direction WHEN 'EAST' THEN 'WEST' WHEN 'WEST' THEN 'EAST'
                WHEN 'NORTH' THEN 'SOUTH' WHEN 'SOUTH' THEN 'NORTH' WHEN 'UP' THEN 'DOWN' WHEN 'DOWN' THEN 'UP' END))
        OR (WITH RECURSIVE reached(id) AS (SELECT start_key UNION
            -- Keep each frontier step an adjacency lookup even for a long, one-room-wide path.
            SELECT e.to_room_id FROM reached CROSS JOIN LATERAL (
                SELECT to_room_id FROM room_exit WHERE from_room_id=reached.id OFFSET 0
            ) e)
            SELECT count(*) FROM reached) IS DISTINCT FROM (world->>'rooms')::BIGINT THEN
        RAISE EXCEPTION 'World exits do not close from start' USING ERRCODE='23514';
    END IF;
    -- A rollback keeps the private projections for the same application to resume.
    DELETE FROM world_draft_part_place WHERE commit_id=commit_key;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'World part preparation is absent' USING ERRCODE='23514';
    END IF;
END;
$$;
REVOKE ALL ON FUNCTION world_apply_zone_parts(JSONB,JSONB) FROM PUBLIC;

DO $migration$
DECLARE
    original TEXT := pg_get_functiondef('"${serviceSchema}".world_store_guarded_uuid_topology(jsonb,jsonb,jsonb)'::REGPROCEDURE);
    anchor TEXT := $anchor$    IF EXISTS (SELECT 1 FROM "${serviceSchema}".world_region_draft_execution_manifest
        WHERE transaction_id = txid_current()) THEN
        RAISE EXCEPTION 'Unconsumed World topology execution manifest'$anchor$;
BEGIN
    IF (length(original)-length(replace(original,anchor,'')))/length(anchor)<>1 THEN
        RAISE EXCEPTION 'Expected guarded topology completion';
    END IF;
    EXECUTE replace(original,anchor,$replacement$    IF p_binding ? 'world' THEN
        PERFORM world_apply_zone_parts(p_owner,p_binding);
    END IF;
$replacement$ || anchor);
END;
$migration$;

-- Retain both complete source joins and their closure checks. The rows of a file header are
-- regions. All child mappings are checked against the declared counts and immutable pins.
DO $migration$
DECLARE
    original TEXT;
    owner_name TEXT;
    cardinality_guard TEXT := $anchor$END)) <> 5$anchor$;
    count_guard TEXT := $anchor$mapping_count <> jsonb_array_length(graph_json->'rows')$anchor$;
    guard REGPROCEDURE;
BEGIN
    FOREACH guard IN ARRAY ARRAY[
        '"${serviceSchema}".world_guard_selected_inbound_closure()'::REGPROCEDURE,
        '"${serviceSchema}".world_require_new_selected_digest_capture()'::REGPROCEDURE] LOOP
        owner_name := CASE WHEN guard='"${serviceSchema}".world_guard_selected_inbound_closure()'::REGPROCEDURE
            THEN 'graph_row' ELSE 'commit_row' END;
        original := pg_get_functiondef(guard);
        IF (length(original)-length(replace(original,cardinality_guard,'')))/length(cardinality_guard)<>1
            OR (length(original)-length(replace(original,count_guard,'')))/length(count_guard)<>1 THEN
            RAISE EXCEPTION 'Expected exact World graph checks';
        END IF;
        original := replace(original,cardinality_guard,replace($new$END)) <> (CASE WHEN
            _source_.binding_json::JSONB ? 'world' THEN 6 ELSE 5 END)
            OR (_source_.binding_json::JSONB ? 'world' AND (
                graph_json->>'worldDigest' IS DISTINCT FROM _source_.binding_digest
                OR NOT EXISTS (SELECT 1 FROM world_draft_upload WHERE commit_id=_source_.commit_id
                    AND binding_digest=_source_.binding_digest)))$new$,'_source_',owner_name));
        original := replace(original,count_guard,replace($new$mapping_count <> jsonb_array_length(graph_json->'rows')
            + coalesce((SELECT count(*) FROM jsonb_array_elements(_source_.binding_json::JSONB->'world'->'parts') pin
                WHERE pin->>'number'='0'),0)
            + coalesce((_source_.binding_json::JSONB->'world'->>'rooms')::INTEGER,0)
            + coalesce((_source_.binding_json::JSONB->'world'->>'exits')::INTEGER,0)$new$,'_source_',owner_name));
        EXECUTE original;
    END LOOP;
END;
$migration$;

-- The existing guarded materializer reads the immutable normalized projections by part. Check
-- the pin at point of use. Allocate all rooms before resolving exits in a second ordered pass.
CREATE FUNCTION world_frozen_part_revisions(p_commit UUID,p_tenant UUID,p_header JSONB)
RETURNS SETOF UUID LANGUAGE plpgsql SET search_path = pg_catalog, "${serviceSchema}" AS $$
DECLARE ref JSONB;
BEGIN
    FOR ref IN SELECT value FROM jsonb_array_elements(p_header->'parts') LOOP
        IF NOT EXISTS (SELECT 1 FROM world_draft_part_pin p JOIN world_draft_part USING(digest)
            WHERE commit_id=p_commit AND p.region_key=ref->>'region' AND p.zone_key=ref->>'zone'
            AND p.part_number=(ref->>'number')::INTEGER AND p.digest=ref->>'digest'
            AND octet_length(content)=(ref->>'bytes')::INTEGER
            AND encode(sha256(content),'hex')=substring(p.digest FROM 8)) THEN
            RAISE EXCEPTION 'Incomplete frozen zone' USING ERRCODE='23514';
        END IF;
        RETURN NEXT world_place_id(p_tenant,'part',(ref->>'zone') || '/' || (ref->>'number'));
    END LOOP;
END;
$$;
REVOKE ALL ON FUNCTION world_frozen_part_revisions(UUID,UUID,JSONB) FROM PUBLIC;

-- Preserve the exact single-use manifest consumed by the ordinary runtime triggers.
-- A part produces two manifest rows per place. They are the only staging storage. The
-- two INSERT ... SELECTs read them in the same transaction, then the guards consume them.
CREATE FUNCTION world_prepare_part_rows(
    p_capture world_canonical_frozen_topology, p_identity world_authored_version_identity,
    p_game UUID, p_world BIGINT, p_local_game BIGINT, p_digest TEXT,
    p_revision UUID, p_edges BOOLEAN)
RETURNS BIGINT LANGUAGE plpgsql SET search_path = pg_catalog, "${serviceSchema}" AS $$
DECLARE
    runtime_table TEXT := CASE WHEN p_edges THEN 'room_instance_exit' ELSE 'room_instance' END;
    place_family TEXT := CASE WHEN p_edges THEN 'ROOM_EXIT' ELSE 'ROOM' END;
    first_instance BIGINT;
    first_mapping BIGINT;
    planned BIGINT;
    written BIGINT;
BEGIN
    -- Each arm is a point lookup from a part mapping, including both sides of cross-region
    -- exits. Keep the part as the outer input even on a newly installed, unanalyzed world.
    WITH mappings AS MATERIALIZED (
        SELECT m.template_id, m.private_row_key,
            CASE WHEN p_edges THEN nextval('room_instance_exit_id_seq')
                 ELSE nextval('room_instance_id_seq') END AS runtime_id,
            nextval('world_canonical_instance_topology_identity_id_seq') AS mapping_id
        FROM (SELECT template_id,private_row_key,request_id,family,version_identity_operation_id
              FROM world_authored_topology_identity
              WHERE revision_id=p_revision AND commit_id=p_capture.commit_id OFFSET 0) m
        WHERE m.request_id=p_capture.request_id AND m.family=place_family
            AND m.version_identity_operation_id=p_identity.operation_id
        ORDER BY m.template_id
    ), places AS (
        SELECT m.*, to_jsonb(ROW(
            m.runtime_id,p_identity.local_tenant_key,p_local_game,m.runtime_id,m.private_row_key,
            (SELECT ti.runtime_row_id FROM (
                SELECT world_instance_id,runtime_row_id,family FROM world_canonical_instance_topology_identity
                WHERE template_private_row_key=z.region_id OFFSET 0
             ) ti WHERE ti.world_instance_id=p_world AND ti.family='REGION'),
            r.name,r.description,r.name_localized_variants_json,r.description_localized_variants_json,0,
            (SELECT ti.runtime_row_id FROM (
                SELECT world_instance_id,runtime_row_id,family FROM world_canonical_instance_topology_identity
                WHERE template_private_row_key=r.zone_id OFFSET 0
             ) ti WHERE ti.world_instance_id=p_world AND ti.family='ZONE')
        )::room_instance) AS image
        FROM mappings m
        CROSS JOIN LATERAL (SELECT * FROM room WHERE id=m.private_row_key OFFSET 0) r
        CROSS JOIN LATERAL (SELECT region_id FROM zone WHERE id=r.zone_id OFFSET 0) z
        WHERE NOT p_edges AND r.tenant_id=p_identity.local_tenant_key AND r.version_id=p_identity.local_version_key
        UNION ALL
        SELECT m.*, to_jsonb(ROW(
            m.runtime_id,p_identity.local_tenant_key,p_local_game,
            (SELECT ti.runtime_room_instance_id FROM (
                SELECT world_instance_id,runtime_room_instance_id,family FROM world_canonical_instance_topology_identity
                WHERE template_private_row_key=e.from_room_id OFFSET 0
             ) ti WHERE ti.world_instance_id=p_world AND ti.family='ROOM'),
            (SELECT ti.runtime_room_instance_id FROM (
                SELECT world_instance_id,runtime_room_instance_id,family FROM world_canonical_instance_topology_identity
                WHERE template_private_row_key=e.to_room_id OFFSET 0
             ) ti WHERE ti.world_instance_id=p_world AND ti.family='ROOM'),
            e.direction,e.cost,0
        )::room_instance_exit)
        FROM mappings m
        CROSS JOIN LATERAL (SELECT * FROM room_exit WHERE id=m.private_row_key OFFSET 0) e
        WHERE p_edges AND e.tenant_id=p_identity.local_tenant_key AND e.version_id=p_identity.local_version_key
    ), manifest AS (
        INSERT INTO world_canonical_instance_preparation_execution_manifest
            (transaction_id,table_name,row_id,canonical_game_instance_id,target_namespace,
             canonical_tenant_id,canonical_version_id,version_identity_operation_id,capture_id,
             local_tenant_key,input_digest,expected_new)
        SELECT txid_current(), x.kind, x.key, p_game, p_identity.target_namespace,
            p_identity.canonical_tenant_id,p_identity.canonical_version_id,p_identity.operation_id,
            p_capture.capture_id,p_identity.local_tenant_key,p_digest,x.image
        FROM places p
        CROSS JOIN LATERAL (VALUES
            (runtime_table,p.runtime_id,p.image),
            ('world_canonical_instance_topology_identity',p.mapping_id,
             to_jsonb(ROW(p.mapping_id,p_world,p_game,place_family,p.template_id,p.private_row_key,
                 p.runtime_id,NULL,CASE WHEN NOT p_edges THEN p.runtime_id END,NULL)::world_canonical_instance_topology_identity))
        ) x(kind,key,image)
        RETURNING table_name,row_id
    )
    SELECT min(row_id) FILTER (WHERE table_name=runtime_table),
        min(row_id) FILTER (WHERE table_name='world_canonical_instance_topology_identity'),
        (SELECT count(*) FROM mappings)
    INTO first_instance,first_mapping,planned FROM manifest;
    IF planned=0 THEN RETURN 0; END IF;

    -- The lower bound also skips index entries for already-consumed parts in this transaction.
    IF p_edges THEN
        INSERT INTO room_instance_exit
        SELECT r.* FROM world_canonical_instance_preparation_execution_manifest m
        CROSS JOIN LATERAL jsonb_populate_record(NULL::room_instance_exit,m.expected_new) r
        WHERE m.transaction_id=txid_current() AND m.table_name='room_instance_exit' AND m.row_id>=first_instance;
    ELSE
        INSERT INTO room_instance
        SELECT r.* FROM world_canonical_instance_preparation_execution_manifest m
        CROSS JOIN LATERAL jsonb_populate_record(NULL::room_instance,m.expected_new) r
        WHERE m.transaction_id=txid_current() AND m.table_name='room_instance' AND m.row_id>=first_instance;
    END IF;
    GET DIAGNOSTICS written = ROW_COUNT;
    IF written<>planned THEN
        RAISE EXCEPTION 'Incomplete part runtime allocation' USING ERRCODE='23514';
    END IF;
    INSERT INTO world_canonical_instance_topology_identity
    SELECT r.* FROM world_canonical_instance_preparation_execution_manifest m
    CROSS JOIN LATERAL jsonb_populate_record(NULL::world_canonical_instance_topology_identity,m.expected_new) r
    WHERE m.transaction_id=txid_current() AND m.table_name='world_canonical_instance_topology_identity'
        AND m.row_id>=first_mapping;
    GET DIAGNOSTICS written = ROW_COUNT;
    IF written<>planned THEN
        RAISE EXCEPTION 'Incomplete part runtime identity' USING ERRCODE='23514';
    END IF;
    RETURN written;
END;
$$;
REVOKE ALL ON FUNCTION world_prepare_part_rows(world_canonical_frozen_topology,
    world_authored_version_identity,UUID,BIGINT,BIGINT,TEXT,UUID,BOOLEAN) FROM PUBLIC;

-- The guarded function still prepares the bounded region and zone headers, verifies the launch
-- and finishes the association. File commits allocate all rooms before resolving any exits.
DO $migration$
DECLARE
    original TEXT := pg_get_functiondef('"${serviceSchema}".world_prepare_canonical_instance_v61_impl(text,text)'::REGPROCEDURE);
    first_line TEXT := '    FOR source_room IN';
    last_line TEXT := '    IF (SELECT count(*) FROM "${serviceSchema}".world_canonical_instance_preparation_execution_manifest';
    chunk TEXT;
BEGIN
    IF strpos(original,first_line)=0 OR strpos(original,last_line)<=strpos(original,first_line) THEN
        RAISE EXCEPTION 'Expected guarded preparation allocation loops';
    END IF;
    chunk := substring(original FROM strpos(original,first_line) FOR strpos(original,last_line)-strpos(original,first_line));
    IF strpos(chunk,'    FOR source_exit IN')=0 OR strpos(original,'source_zone RECORD;')=0 THEN
        RAISE EXCEPTION 'Expected room and exit preparation';
    END IF;
    original := replace(original,'source_zone RECORD;', 'source_zone RECORD; part_revision UUID; allocated BIGINT;');
    EXECUTE replace(original,chunk,$new$    IF capture_row.binding_json::JSONB ? 'world' THEN
        FOR phase IN 1..2 LOOP
            allocated := 0;
            FOR part_revision IN SELECT world_frozen_part_revisions(capture_row.commit_id,
                identity_row.canonical_tenant_id,capture_row.binding_json::JSONB->'world') LOOP
                allocated := allocated + world_prepare_part_rows(capture_row,identity_row,
                    (ident->>'canonicalGameInstanceId')::UUID,new_world_instance_id,local_game_instance_key,
                    p_input_digest,part_revision,phase=2);
            END LOOP;
            IF allocated IS DISTINCT FROM (CASE phase WHEN 1 THEN room_count ELSE exit_count END) THEN
                RAISE EXCEPTION 'Runtime part count differs from frozen inventory' USING ERRCODE='23514';
            END IF;
        END LOOP;
    ELSE
$new$ || chunk || E'    END IF;\n\n');
END;
$migration$;

-- One transaction writes a whole world, and a session keeps the plans it made while its tables
-- were small, or looked empty because the last world had consumed every row. A sequential scan
-- per row would then read the growing table again for each place. The lookups above fence their
-- selective key with OFFSET 0 for the same reason: statistics that do not know this world yet
-- must not choose an index that covers all of it. The guards run a few statements per row, and
-- once statistics exist PostgreSQL may plan each of them again every time, which costs several
-- times more than running it. One plan serves every row here.
ALTER FUNCTION world_store_guarded_uuid_topology(JSONB,JSONB,JSONB) SET enable_seqscan=off;
ALTER FUNCTION world_store_guarded_uuid_topology(JSONB,JSONB,JSONB) SET plan_cache_mode=force_generic_plan;
ALTER FUNCTION world_prepare_canonical_instance_v61_impl(TEXT,TEXT) SET enable_seqscan=off;
ALTER FUNCTION world_prepare_canonical_instance_v61_impl(TEXT,TEXT) SET plan_cache_mode=force_generic_plan;

DO $migration$
DECLARE
    original TEXT;
    anchor TEXT := $anchor$AND script='V1082__records_name_the_world_by_digest.sql' AND success);$anchor$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_installed()'::REGPROCEDURE)
        INTO STRICT original;
    IF (length(original)-length(replace(original,anchor,'')))/length(anchor)<>1 THEN
        RAISE EXCEPTION 'Expected exact V1082 catalog installation guard';
    END IF;
    EXECUTE replace(original,anchor,$replacement$AND script='V1082__records_name_the_world_by_digest.sql' AND success)
    AND EXISTS (SELECT 1 FROM "${flyway:table}" WHERE version='1083'
        AND script='V1083__world_zone_parts.sql' AND success);$replacement$);
END;
$migration$;

DO $migration$
DECLARE
    original TEXT;
    anchor TEXT := $anchor$SELECT 'MIGRATION','catalog-installation:1082','V1082__records_name_the_world_by_digest.sql'$anchor$;
    history TEXT := $history$AND version IS DISTINCT FROM '1082'$history$;
BEGIN
    SELECT pg_get_functiondef('"${serviceSchema}".world_runtime_family_catalog_bytes(bigint)'::REGPROCEDURE)
        INTO STRICT original;
    IF (length(original)-length(replace(original,anchor,'')))/length(anchor)<>1
        OR (length(original)-length(replace(original,history,'')))/length(history)<>1 THEN
        RAISE EXCEPTION 'Expected exact V1082 catalog migration fact and history exclusion';
    END IF;
    original := replace(original,history,history || $replacement$ AND version IS DISTINCT FROM '1083'$replacement$);
    original := replace(original,anchor,anchor || $replacement$
        UNION ALL
        SELECT 'MIGRATION','catalog-installation:1083','V1083__world_zone_parts.sql'$replacement$);
    EXECUTE original;
END;
$migration$;
INSERT INTO world_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)
SELECT next_epoch,bytes,'sha256:'||encode(sha256(bytes),'hex')
FROM (SELECT coalesce(max(catalog_epoch),0)+1 AS next_epoch FROM world_runtime_family_catalog_epoch) next
CROSS JOIN LATERAL (SELECT world_runtime_family_catalog_bytes(next.next_epoch) AS bytes) seal;
-- [jooq ignore stop]
