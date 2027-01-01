"""Game Session's one-shot migration on empty storage, then the seven service databases.

Each database is created once, on the volumes the installation keeps. Nothing else runs yet: the
install lock and the exact two-Pod inventory take the place of Smoke's admission fence, which only
guarded a run that shared its cluster with other changers.
"""

import json
from copy import deepcopy
from types import SimpleNamespace

import first_walk_layout as layout
from first_walk_keys import secret_object
from first_walk_wire import digest
from kind_coordination_tls import PRIMARY_HOST, REDIS_PORT
from kind_native_backing import require
from kind_smoke_legacy_migration import (
    _CREDENTIALS,
    _DATABASE_DISPOSITION,
    _EXPECTED_SQL_MIGRATIONS,
    DB,
    STORAGE_USER,
    _digest,
    _json,
    _postgres_observation,
    _redis_observation,
    migration_postgres_pod,
    postgres_read,
)
from kind_smoke_migration_driver import run_fenced_migration

_REDIS_SECRET = "redis-coord-migration-tls"
_PODS = ("postgres", PRIMARY_HOST)
_READ_SECONDS = 50  # FirstWalkCluster.read's usual limit.

# PostgreSQL refuses REASSIGN OWNED for its first superuser, so each object moves by itself.
_TRANSFER = """
DO $$
DECLARE item record;
BEGIN
  EXECUTE 'ALTER DATABASE {db} OWNER TO {role}';
  FOR item IN SELECT nspname FROM pg_namespace n JOIN pg_roles r ON r.oid=n.nspowner
      WHERE r.rolname='{old}' AND nspname !~ '^pg_' AND nspname <> 'information_schema' LOOP
    EXECUTE format('ALTER SCHEMA %I OWNER TO {role}', item.nspname);
  END LOOP;
  FOR item IN SELECT n.nspname, c.relname, c.relkind FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
      JOIN pg_roles r ON r.oid=c.relowner WHERE r.rolname='{old}'
        AND n.nspname !~ '^pg_' AND n.nspname <> 'information_schema'
        AND c.relkind IN ('r','p','v','m','f') LOOP
    EXECUTE format('ALTER TABLE %I.%I OWNER TO {role}', item.nspname, item.relname);
  END LOOP;
  FOR item IN SELECT n.nspname, c.relname FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
      JOIN pg_roles r ON r.oid=c.relowner WHERE r.rolname='{old}'
        AND n.nspname !~ '^pg_' AND n.nspname <> 'information_schema' AND c.relkind='S' LOOP
    EXECUTE format('ALTER SEQUENCE %I.%I OWNER TO {role}', item.nspname, item.relname);
  END LOOP;
  FOR item IN SELECT p.oid::regprocedure AS signature FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
      JOIN pg_roles r ON r.oid=p.proowner WHERE r.rolname='{old}'
        AND n.nspname !~ '^pg_' AND n.nspname <> 'information_schema'
        AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.objid=p.oid AND d.deptype='e') LOOP
    EXECUTE format('ALTER ROUTINE %s OWNER TO {role}', item.signature);
  END LOOP;
  FOR item IN SELECT n.nspname, t.typname FROM pg_type t JOIN pg_namespace n ON n.oid=t.typnamespace
      JOIN pg_roles r ON r.oid=t.typowner WHERE r.rolname='{old}' AND t.typtype IN ('d','e')
        AND n.nspname !~ '^pg_' AND n.nspname <> 'information_schema' LOOP
    EXECUTE format('ALTER TYPE %I.%I OWNER TO {role}', item.nspname, item.typname);
  END LOOP;
END $$;
"""
_LEFT_BEHIND = f"""
SELECT (SELECT count(*) FROM pg_class c JOIN pg_roles r ON r.oid=c.relowner JOIN pg_namespace n ON n.oid=c.relnamespace
         WHERE r.rolname='{STORAGE_USER}' AND n.nspname !~ '^pg_' AND n.nspname <> 'information_schema')
     + (SELECT count(*) FROM pg_proc p JOIN pg_roles r ON r.oid=p.proowner JOIN pg_namespace n ON n.oid=p.pronamespace
         WHERE r.rolname='{STORAGE_USER}' AND n.nspname !~ '^pg_' AND n.nspname <> 'information_schema');
"""
COMMAND_OPERATOR = "firemud_command_operator"
_ROSTER = """
SELECT json_build_object(
  'roles', (SELECT json_agg(rolname ORDER BY rolname) FROM pg_roles WHERE rolcanlogin),
  'databases', (SELECT json_agg(json_build_array(datname, pg_get_userbyid(datdba)) ORDER BY datname)
     FROM pg_database WHERE NOT datistemplate AND datname <> 'postgres'));
"""


def administrator_sql(password):
    """The runtime administrator. A failed statement must not reach the server log with its password."""
    return (
        "SET log_min_error_statement=panic; SET log_statement='none';\n"
        f"CREATE ROLE postgres LOGIN SUPERUSER PASSWORD '{password}';\n"
        f"ALTER ROLE {STORAGE_USER} NOLOGIN;"
    )


def roles_sql(password_of):
    """One login role per service. None may connect to another service's database."""
    lines = ["SET log_min_error_statement=panic; SET log_statement='none';"]
    for service, database in layout.DATABASES.items():
        lines.append(f"CREATE ROLE {database} LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS "
                     f"PASSWORD '{password_of(service)}';")
        if database != DB:
            lines.append(f"CREATE DATABASE {database} OWNER {database};")
        lines.append(f"REVOKE ALL ON DATABASE {database} FROM PUBLIC;")
    lines += ["REVOKE CONNECT ON DATABASE postgres FROM PUBLIC;", "REVOKE CONNECT ON DATABASE template1 FROM PUBLIC;"]
    return "\n".join(lines)


def command_operator_sql():
    """Who may let one stuck batch of moves be sent again. Nobody logs in as it; an administrator takes it on."""
    schema = layout.DATABASES[layout.GAME_SESSION]
    return "\n".join([
        f"DO $$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = '{COMMAND_OPERATOR}') THEN",
        f"  CREATE ROLE {COMMAND_OPERATOR} NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS; END IF; END $$;",
        f"GRANT USAGE ON SCHEMA {schema} TO {COMMAND_OPERATOR};",
        f"GRANT SELECT ON {schema}.gs_command_region, {schema}.gs_command_batch TO {COMMAND_OPERATOR};",
        f"GRANT UPDATE (state) ON {schema}.gs_command_region TO {COMMAND_OPERATOR};",
        f"GRANT UPDATE (retry_state) ON {schema}.gs_command_batch TO {COMMAND_OPERATOR};",
    ])


def create_command_operator(cluster):
    """Its tables exist only once Game Session has started. Repeating this changes nothing."""
    cluster.admin_sql(layout.DATABASES[layout.GAME_SESSION], command_operator_sql())


def transfer_sql():
    return _TRANSFER.format(db=DB, role=layout.DATABASES[layout.GAME_SESSION], old=STORAGE_USER)


def expected_roster():
    return {
        "roles": sorted(["postgres", *layout.DATABASES.values()]),
        "databases": sorted([name, name] for name in layout.DATABASES.values()),
    }


def _bare_pod(deployment, **changes):
    template = deployment["spec"]["template"]
    pod = {
        "apiVersion": "v1", "kind": "Pod",
        "metadata": {"name": deployment["metadata"]["name"], "namespace": layout.NAMESPACE,
                     "labels": deepcopy(template["metadata"]["labels"])},
        "spec": {**deepcopy(template["spec"]), "restartPolicy": "Never", **changes},
    }
    return pod


def migration_objects(deployments, keys, base_config, driver_image):
    """Two bare Pods on the final volumes, with an observer-only Redis login."""
    postgres = migration_postgres_pod(_bare_pod(deployments["postgres"]), driver_image)
    # The migration driver only waits. Its own session starts the one-shot program.
    redis = _bare_pod(deployments[PRIMARY_HOST])
    for volume in redis["spec"]["volumes"]:
        if volume["name"] == "tls":
            volume["secret"]["secretName"] = _REDIS_SECRET
    files = keys.redis_files(PRIMARY_HOST, base_config, migration=True)
    return files, [
        secret_object(_CREDENTIALS, {
            "password": keys.password("migration-postgres"), "redis-password": keys.password("migration-redis"),
            "ca.crt": files["ca.crt"],
        }),
        secret_object(_REDIS_SECRET, files),
        redis,
        postgres,
    ]


def _pods(cluster, *, cap_timeout=None):
    pins = {}
    if cap_timeout is None:
        pods = cluster.items("pods")
    else:
        pods = json.loads(cluster.read("get", "pods", "-o", "json", timeout=cap_timeout(_READ_SECONDS)))["items"]
    for pod in pods:
        metadata, status = pod["metadata"], pod["status"]
        containers = {
            row["name"]: (row["containerID"], row["imageID"], row["restartCount"])
            for row in status.get("containerStatuses", ()) if row["ready"] and row["state"].get("running")
        }
        require(
            not metadata.get("deletionTimestamp") and status["phase"] == "Running"
            and pod["spec"]["nodeName"] == layout.NODE and len(containers) == len(pod["spec"]["containers"]),
            "A migration Pod is not running",
        )
        pins[metadata["name"]] = {"uid": metadata["uid"], "containers": containers}
    require(set(pins) == set(_PODS), "Only the two migration Pods may run during the migration")
    return pins


def storage_pins(cluster, *, cap_timeout=None):
    def get(kind, name):
        if cap_timeout is None:
            return cluster.get(kind, name)
        return json.loads(cluster.read("get", kind, name, "-o", "json", timeout=cap_timeout(_READ_SECONDS)))

    result = {}
    for name in layout.BACKING:
        claim, volume = get("pvc", f"{name}-data"), get("pv", f"{layout.NAMESPACE}-{name}")
        require(
            claim["status"]["phase"] == volume["status"]["phase"] == "Bound"
            and claim["spec"]["volumeName"] == volume["metadata"]["name"]
            and volume["spec"]["claimRef"]["uid"] == claim["metadata"]["uid"]
            and volume["spec"]["local"]["path"] == f"{layout.NODE_DATA}/{name}"
            and volume["spec"]["persistentVolumeReclaimPolicy"] == "Retain",
            f"The {name} volume is not the retained one",
        )
        result[name] = {"pvUid": volume["metadata"]["uid"], "pvcUid": claim["metadata"]["uid"]}
    return result


def run_migration(cluster, deployments, keys, base_config, driver_image, operations):
    """Migrate the empty database, check VERIFIED, add the administrator and remove the Pods."""
    files, objects = migration_objects(deployments, keys, base_config, driver_image)
    require(not cluster.items("pods") and cluster.node_empty(*layout.BACKING),
            "The migration needs empty storage and no running workload")
    cluster.apply(objects)
    cluster.read("wait", "--for=condition=Ready", *(f"pod/{name}" for name in _PODS), "--timeout=120s", timeout=135)
    observer = keys.password("migration-redis")
    redis = SimpleNamespace(transport=SimpleNamespace(ca_sha256=digest(files["ca.crt"])[7:], redis_files=files))
    pods, volumes = _pods(cluster), storage_pins(cluster)
    postgres = _postgres_observation(cluster)
    cache = _redis_observation(cluster, redis, observer)
    storage = {
        "kubernetesClusterUid": cluster.cluster_uid,
        "kubernetesNamespaceUid": cluster.namespace_uid,
        "producerPodUid": pods["postgres"]["uid"],
        "producerContainerId": pods["postgres"]["containers"]["postgres"][0],
        "producerNodeUid": cluster.scope.node_uid,
        "postgresSystemIdentifier": postgres["systemIdentifier"],
        "postgresDatabaseOid": postgres["databaseOid"],
        "postgresStorageUid": volumes["postgres"]["pvUid"],
        "redisRunId": cache["runId"],
        "redisStorageUid": volumes[PRIMARY_HOST]["pvUid"],
    }

    def require_fence(cap_timeout=None):
        require(_pods(cluster, cap_timeout=cap_timeout) == pods
                and storage_pins(cluster, cap_timeout=cap_timeout) == volumes, "The migration cohort changed")

    count = run_fenced_migration(
        cluster.scope, "pod/postgres",
        {
            "schema": "firemud.gs.migration-driver/v1", "kind": "initialize", "operation": "migrate-empty-cohort",
            "cohortId": operations("migration-cohort"), "legacyWriterFence": operations("migration-fence"),
            "storageIdentity": storage,
            "fenceDigest": _digest(_json({"pods": pods, "volumes": volumes, "storage": storage}).encode()),
            "redisHost": PRIMARY_HOST, "redisPort": REDIS_PORT,
        },
        require_fence=require_fence,
        observe_postgres=lambda cap: _postgres_observation(cluster, cap_timeout=cap),
        observe_redis=lambda cap: _redis_observation(cluster, redis, observer, cap_timeout=cap),
    )
    expected = disposition(postgres["systemIdentifier"], postgres["databaseOid"])
    require(postgres_read(cluster, _DATABASE_DISPOSITION) == expected
            and _redis_observation(cluster, redis, observer) == cache,
            "The migration did not leave the exact VERIFIED database and an empty Redis")
    postgres_read(cluster, administrator_sql(keys.password("postgres")))
    for name in _PODS:
        cluster.delete_pod(name, pods[name]["uid"])
    cluster.change("delete", "secret", _CREDENTIALS, _REDIS_SECRET)
    return {"disposition": expected, "observations": count, "volumes": volumes}


def start_over(cluster):
    """Remove what a cut-off migration left, so that it can run again on empty storage. No service has started yet."""
    pods = {pod["metadata"]["name"]: pod["metadata"]["uid"] for pod in cluster.items("pods")}
    require(set(pods) <= set(_PODS), "Another workload runs, so the migration's storage can't be emptied")
    for name, uid in pods.items():
        cluster.delete_pod(name, uid)
    cluster.change("delete", "secret", _CREDENTIALS, _REDIS_SECRET, "--ignore-not-found")
    cluster.empty_node(*layout.BACKING)
    (cluster.scope.root / "migration-driver.stderr").unlink(missing_ok=True)


def disposition(system_identifier, database_oid):
    return f"{system_identifier}|{database_oid}|VERIFIED|{_EXPECTED_SQL_MIGRATIONS}"


def require_verified(cluster, receipt):
    require(storage_pins(cluster) == receipt["volumes"], "A retained volume was replaced")
    require(cluster.sql(DB, _DATABASE_DISPOSITION) == receipt["disposition"],
            "The runtime database is not the exact VERIFIED one")


def roster(cluster):
    found = json.loads(cluster.sql("postgres", _ROSTER))
    return {"roles": found["roles"], "databases": sorted(found["databases"] or [])}


def create_databases(cluster, keys):
    """Give Game Session its migrated objects and create the other six databases."""
    cluster.admin_sql("postgres", roles_sql(lambda service: keys.password(f"database/{service}")))
    cluster.admin_sql(DB, transfer_sql())
    require_databases(cluster)


def require_databases(cluster):
    require(roster(cluster) == expected_roster() and cluster.sql(DB, _LEFT_BEHIND) == "0",
            "The seven service databases or their login roles are not exact")
