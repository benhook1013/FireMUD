-- Post-PLAY speed fixture in a disposable schema. Synthetic rooms, characters and assignment
-- evidence, one region per instance. The registration, queue, receipts and movement guards use
-- their production SQL. The player alternates north and south on a distinct pair of rooms.
CREATE TABLE worlds AS
SELECT n::bigint id, gen_random_uuid() tenant, gen_random_uuid() instance,gen_random_uuid() region,
       gen_random_uuid() realm,gen_random_uuid() namespace,gen_random_uuid() version,gen_random_uuid() topology
FROM generate_series(1, :worlds) n;
CREATE TABLE players AS
SELECT n AS player, w.*, gen_random_uuid() AS account,gen_random_uuid() AS actor,gen_random_uuid() AS session,
       w.id*10000 + 2*(n/:worlds)+1 AS room
FROM generate_series(0,:players-1) n JOIN worlds w ON w.id=n%:worlds+1;
CREATE TABLE world_instance AS
SELECT id,tenant canonical_tenant_id,instance canonical_game_instance_id,id tenant_id,id game_instance_id,
       'ACTIVE'::text status,1::bigint lifecycle_epoch FROM worlds;
CREATE TABLE world_canonical_instance_association AS
SELECT id world_instance_id, tenant canonical_tenant_id,instance canonical_game_instance_id,
       namespace playable_state_namespace_id,'SHARED'::text playable_state_scope,version canonical_version_id FROM worlds;
CREATE TABLE region_instance AS
SELECT id,id world_instance_id,id tenant_id,id game_instance_id,region operational_region_id,
       topology canonical_region_instance_id FROM worlds;
CREATE TABLE room_instance AS
WITH rooms AS (
  SELECT key id,key room_instance_row_id,w.id tenant_id,w.id game_instance_id,w.id region_instance_id,key template_room_id,
         1 AS version,'Room '||key AS name,'Fixture '||key AS description
  FROM worlds w CROSS JOIN LATERAL generate_series(w.id*10000+1,w.id*10000+3000) AS key
)
-- Exercise normal source-text resolution on every LOOK, including exit destinations.
SELECT rooms.*,
       json_build_object('sourceLocaleTag','en-NZ','sourceText',name,
                         'localizedVariants',json_build_object())::text name_localized_variants_json,
       json_build_object('sourceLocaleTag','en-NZ','sourceText',description,
                         'localizedVariants',json_build_object())::text description_localized_variants_json
FROM rooms;
-- Match the World lookup keys from V12, V14, V22 and V1008. The source room joins on
-- its tenant, game instance and runtime room number, independently of its private row ID.
ALTER TABLE world_instance ADD PRIMARY KEY (id), ADD UNIQUE (tenant_id,game_instance_id),
    ADD UNIQUE (canonical_game_instance_id);
ALTER TABLE world_canonical_instance_association ADD PRIMARY KEY (canonical_game_instance_id),
    ADD UNIQUE (world_instance_id);
ALTER TABLE region_instance ADD PRIMARY KEY (id);
CREATE INDEX speed_region_scope ON region_instance(tenant_id,game_instance_id);
ALTER TABLE room_instance ADD PRIMARY KEY (id), ADD UNIQUE (tenant_id,game_instance_id,room_instance_row_id);
CREATE INDEX idx_room_instance_tenant_game ON room_instance(tenant_id,game_instance_id);
CREATE TABLE room_instance_exit AS
SELECT id,tenant_id,game_instance_id,id from_room_instance_record_id,
       CASE WHEN id%2=1 THEN id+1 ELSE id-1 END to_room_instance_record_id,
       CASE WHEN id%2=1 THEN 'north' ELSE 'south' END direction, 1 cost FROM room_instance;
INSERT INTO room_instance_exit SELECT id+10000000,tenant_id,game_instance_id,id,id-1,'east',1 FROM room_instance WHERE id%2=0;
ALTER TABLE room_instance_exit ADD PRIMARY KEY (id);
CREATE INDEX speed_exit ON room_instance_exit(from_room_instance_record_id);
CREATE TABLE world_canonical_instance_topology_identity AS
SELECT w.id world_instance_id,instance canonical_game_instance_id,'REGION'::text family,w.id runtime_row_id,
       topology runtime_identity,NULL::bigint runtime_room_instance_id,NULL::bigint template_private_row_key FROM worlds w
UNION ALL SELECT w.id,w.instance,'ROOM',r.id,NULL,r.id,r.id FROM worlds w JOIN room_instance r ON r.game_instance_id=w.id
UNION ALL SELECT w.id,w.instance,'ROOM_EXIT',e.id,NULL,NULL,NULL FROM worlds w JOIN room_instance_exit e ON e.game_instance_id=w.id;
-- V1009 resolves the mapping by family and private row. There is no dedicated production
-- index on the mapping's runtime room number.
ALTER TABLE world_canonical_instance_topology_identity ADD COLUMN id BIGSERIAL PRIMARY KEY,
    ADD UNIQUE (family,runtime_row_id);
CREATE INDEX speed_topology_world ON world_canonical_instance_topology_identity(world_instance_id,family,id);

CREATE TABLE character_location AS SELECT * FROM world_management_service.character_location WITH NO DATA;
ALTER TABLE character_location ADD PRIMARY KEY(canonical_tenant_id,playable_state_namespace_id,canonical_game_instance_id,character_id);
-- Give V1081 the V1019 index to replace in this schema before it searches World.
CREATE INDEX idx_world_character_location_occupants ON character_location(canonical_tenant_id,playable_state_namespace_id,canonical_game_instance_id,runtime_room_instance_id);
INSERT INTO character_location (canonical_tenant_id,realm_id,playable_state_namespace_id,playable_state_scope,
    canonical_game_instance_id,world_instance_id,canonical_account_id,character_id,canonical_version_id,
    active_lifecycle_epoch,runtime_room_instance_id,row_version,initial_lifecycle_evidence_bytes)
SELECT tenant,realm,namespace,'SHARED',instance,id,account,actor,version,1,room,0,
    decode(repeat('ab',247000),'hex') FROM players;

CREATE TABLE entity_preseeded_actor_runtime_projections AS
SELECT actor assignment_uuid,actor character_uuid,tenant tenant_uuid,namespace playable_state_namespace_id,
    instance::text game_instance_id,actor intent_digest, actor published_owner_proof_digest,
    'CURRENT'::text projection_state, player+1 runtime_entity_id,1 projection_generation,1 projection_fence FROM players;
CREATE UNIQUE INDEX speed_projection ON entity_preseeded_actor_runtime_projections(character_uuid);
CREATE TABLE entity_preseeded_actor_assignment_operations AS
SELECT actor assignment_uuid,actor character_uuid,tenant tenant_uuid,namespace playable_state_namespace_id,
    instance::text game_instance_id,actor intent_digest,actor published_owner_proof_digest, account account_uuid,
    realm realm_uuid, version canonical_version_uuid, player+1 source_account_row_id,'Actor '||player display_name, 'PLAYABLE_STATE_SCOPE_SHARED'::text playable_state_scope,
    'ASSIGNED'::text status,now() completed_at,'PLAYER'::text actor_kind,'CANONICAL_UUID'::text publication_evidence_format,
    actor original_grant_digest FROM players;
CREATE UNIQUE INDEX speed_assignment ON entity_preseeded_actor_assignment_operations(assignment_uuid);
CREATE TABLE characters AS
SELECT actor character_uuid,tenant tenant_uuid,namespace playable_state_namespace_id,account account_uuid,player+1 account_id,
       'Actor '||player name,'PLAYABLE_STATE_SCOPE_SHARED'::text playable_state_scope,'OWNER_RESOLVED'::text actor_identity_status,
       NULL::text actor_identity_quarantine_reason FROM players;
CREATE UNIQUE INDEX speed_actor ON characters(character_uuid);
CREATE TABLE room_ground_inventory(game_instance_id text);
CREATE TABLE container_instances(game_instance_id text);
CREATE TABLE item_instances(game_instance_id text);
CREATE TABLE item_stacks(game_instance_id text);
