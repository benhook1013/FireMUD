"""Move an installation to another version and keep its world.

Everything that can be known beforehand is checked before anything changes. Then every service, the database and
Redis stop, their data is copied inside the node, and the new version starts on the original. If it can't show the
same characters in the same rooms, the copy and the old version are put back.
"""

import copy
import json
from base64 import b64decode

import first_walk_layout as layout
from first_walk_cluster import wait_until
from first_walk_manifests import deployments
from first_walk_migration import create_command_operator
from first_walk_proof import still_there
from first_walk_registration import installed_scripts
from first_walk_release import applied_migrations, conflicts, image_migrations, pending, reads_retained_state
from kind_native_backing import require, write_private

STEP = "update"
_BEFORE = "update-before.json"
_STORES = {f"{name}-tls" for name in layout.REDIS if name != "redis-cache"}
# A migration match alone says nothing about how these services interpret unfinished work.
_READERS = {
    layout.ACCOUNT: ("Account", "enforces browser logout"),
    layout.GAME_SESSION: ("Game Session", "resumes ENTITY_DISPATCHED effects"),
}
# These hold the data, or outlive every version. Putting one back could mean making it again, so no update changes them.
_FIXED = {"Namespace", "PersistentVolume", "PersistentVolumeClaim", "StorageClass"}
_SERVER_FIELDS = ("creationTimestamp", "generation", "managedFields", "resourceVersion", "selfLink", "uid")
_POSITIONS = ("SELECT coalesce(json_object_agg(character_id, runtime_room_instance_id), '{}'::json)"
              " FROM character_location;")
# Game Session keeps every old command record while this is set.
_GAME = layout.DATABASES[layout.GAME_SESSION]
_RESTORED = f"UPDATE {_GAME}.gs_command_cutoff SET restore_pending = true;"
_IS_RESTORED = f"SELECT restore_pending FROM {_GAME}.gs_command_cutoff;"
_SETTLED = (f"UPDATE {_GAME}.gs_command_cutoff SET restore_pending = false"
            f" WHERE NOT EXISTS (SELECT FROM {_GAME}.gs_region_command)"
            f" AND NOT EXISTS (SELECT FROM {_GAME}.gs_command_region WHERE open_batch_id IS NOT NULL)"
            " RETURNING 'settled';")


class NeedsNewWorld(RuntimeError):
    """This version can't run on the installed data. Nothing was changed."""


class PutBack(RuntimeError):
    """The update failed. The old version runs again on its old data."""


def positions(cluster):
    return json.loads(cluster.sql(layout.DATABASES[layout.WORLD], _POSITIONS))


def update(tool, release):
    """Returns whether anything was changed."""
    before = tool.journal.receipt("images")
    if tool.journal.state(STEP) == "ATTEMPTED":
        put_back(tool)
        raise PutBack("An earlier update was cut off. The version before it runs again; start this update once more")
    # The same commit can be built again, for example on a repaired base image.
    if release["commit"] == before["head"] and release["images"] == before.get("release"):
        tool.out(f"update: {before['head']} is already installed")
        return False
    if tool.journal.state("characters") != "DONE":
        # Its services kept answers to repeated commands in another Redis, where the new ones wouldn't look for them.
        raise NeedsNewWorld("This installation was made before characters had names and before the services kept their"
                            " coordination records apart from their caches. It can't be updated: make a new"
                            " installation. Nothing was changed")
    tool.out(f"update: checking {release['commit']}")
    tool.require_whole_coordination()
    images = tool.import_images()
    try:
        objects = tool.objects(images)
        for person in layout.PLAYERS:
            tool.keys.sign_in(person)  # The check at the end logs in with these.
    except (KeyError, FileNotFoundError):
        raise NeedsNewWorld("This version needs a key or password that an installation gets only when it is made."
                            " Nothing was changed") from None
    replaced = replaced_by(tool.cluster, objects)
    _require_same_world(tool, before, images, objects, replaced)
    # A copy left by an earlier command holds older data, and undoing this update must never bring that back.
    tool.cluster.forget_copy()
    require(tool.cluster.data_can_be_copied(), "The node has too little free disk space for a copy of the data")
    write_before(tool, objects, replaced)
    tool.journal.attempt(STEP)
    try:
        tool.out("update: stopping every service")
        tool.stop_services()
        where = positions(tool.cluster)  # Nobody can move any more, or before the check below: ``play`` is closed.
        tool.cluster.stop(*layout.BACKING)
        tool.cluster.copy_data()
        tool.journal.mark_update_copy()
        tool.out("update: starting the new version")
        delete(tool.cluster, replaced)
        tool.apply_objects(objects, force=True)  # Also over a setting that somebody changed by hand.
        _check_stopped_readers(tool.cluster, images)
        tool.cluster.start(*layout.BACKING)
        tool.start_services()
        create_command_operator(tool.cluster)
        tool.open_browser()
        tool.ensure_registered()
        tool.out("update: logging both players in, without moving them")
        still_there(tool.cluster, tool.keys, tool.answering, out=tool.out)
        require(positions(tool.cluster) == where, "A character is not where it was before the update")
    except Exception as failure:  # noqa: BLE001 -- every failure puts the old version back
        # The command inside a failed call may hold private input, so only this tool's own words are shown.
        text = str(failure) if isinstance(failure, (RuntimeError, ValueError)) else type(failure).__name__
        tool.out(f"update: failed ({text}); putting the old version back")
        put_back(tool)
        raise PutBack(f"The new version did not work: {text}. The old version runs again on its old data") from None
    tool.journal.finish_together({"images": images, STEP: {"from": before["head"], "to": images["head"]}})
    _clean_up(tool, lambda: tool.cluster.forget_images({*_references(before), *_references(images)}))
    tool.out(f"update: {images['head']} is installed; both players and their positions are kept")
    return True


def _reader(cluster, images, service, deployment):
    image = images["workloads"].get(service)
    containers = (deployment or {}).get("spec", {}).get("template", {}).get("spec", {}).get("containers", [])
    return (len(containers) == 1 and containers[0].get("name") == service and containers[0].get("image") == image
            and reads_retained_state(cluster.ctr, service, image, images["head"]))


def _check_stopped_readers(cluster, images, saved=None):
    source = "saved" if saved is not None else "deployed"
    for service, (name, behavior) in _READERS.items():
        deployment = saved.get(service) if saved is not None else cluster.find("deployment", service)
        require(_reader(cluster, images, service, deployment),
                f"Cannot prove the {source} {name} image {behavior}. Keep the services stopped")
        require(deployment["spec"].get("replicas") == 0,
                f"The {source} {name} Deployment must have zero replicas. Keep the services stopped")


def _store_settings(cluster, objects):
    """Whether the configuration or the observer's login changes. The services' own logins may change."""
    def settings(data):
        users = b64decode(data["users.acl"]).decode("ascii").splitlines()
        return b64decode(data["redis.conf"]), [line for line in users if line.startswith("user coord_ops_ro ")]

    return any(settings(row["data"]) != settings(cluster.find("secret", row["metadata"]["name"])["data"])
               for row in objects if row["kind"] == "Secret" and row["metadata"]["name"] in _STORES)


def _name(row):
    return [row["kind"].lower(), row["metadata"]["name"]]


def delete(cluster, names):
    for kind, name in names:
        cluster.change("delete", kind, name, "--ignore-not-found")


def replaced_by(cluster, objects):
    """This tool's own Secrets and ConfigMaps can't be edited, so one with other content is made again."""
    names = []
    for row in objects:
        if row.get("immutable"):
            live = cluster.find(*_name(row))
            if live is not None and any(live.get(part, {}) != row.get(part, {}) for part in ("data", "binaryData")):
                names.append(_name(row))
    return names


def _references(images):
    return {images["driver"], images["materializer"], *images["workloads"].values()}


# These migrations change how the services read an existing publication or its Draft.
# Flyway can add the tables, but it cannot rewrite the installed world's records.
_NEW_WORLD = {
    layout.ACCOUNT: {"V1064"},
    layout.GAME_DESIGN: {"V1039", "V1040", "V1041", "V1042"},
    layout.WORLD: {"V1082", "V1083"},
}


def world_conflicts(service, applied, packaged):
    reasons = conflicts(applied, packaged)
    for version in pending(applied, packaged):
        if version in _NEW_WORLD.get(service, ()):
            reasons.append(f"{version} requires a new installation because this world uses the older publication format")
    return reasons


def _require_same_world(tool, before, images, objects, replaced):
    """Everything that would make the new version refuse, or lose, what is installed here."""
    reasons = []
    proposed = deployments(objects)
    for service, (name, behavior) in _READERS.items():
        if not _reader(tool.cluster, before, service, tool.cluster.find("deployment", service)):
            reasons.append(f"Cannot prove the installed {name} image {behavior} on rollback")
        if not _reader(tool.cluster, images, service, proposed.get(service)):
            reasons.append(f"Cannot prove the new {name} image {behavior}")
    for service, database in layout.DATABASES.items():
        applied = applied_migrations(tool.cluster, database)
        packaged = image_migrations(images["local"][service], tool.runner)
        reasons += [f"{service}: migration {reason}" for reason in world_conflicts(service, applied, packaged)]
        added = pending(applied, packaged)
        if added:
            tool.out(f"update: {service} brings {', '.join(added)}")
    if images["workloads"]["redis-coord"] != before["workloads"]["redis-coord"]:
        reasons.append("Coordination Redis has another version, and Account's evidence covers only the installed one")
    if _store_settings(tool.cluster, objects):
        reasons.append("Coordination Redis has other settings, and Game Session knows its store by them")
    major = tool.postgres_major()
    installed = tool.cluster.exec("postgres", "sh", "-c", 'cat "$PGDATA/PG_VERSION"').strip()
    if major != installed:
        reasons.append(f"PostgreSQL {major} can't open the data of PostgreSQL {installed}")
    registered = tool.operators.read_registration()
    cohort = {} if registered is None else json.loads(registered["artifact"])["issuerCohort"]
    scripts = installed_scripts()
    if {name: cohort.get(name) for name in scripts} != scripts:
        reasons.append("Game Session's Redis scripts changed, and the world was launched with the old ones")
    if not reasons:
        try:
            tool.cluster.apply([row for row in objects if _name(row) not in replaced], only_try=True)
        except RuntimeError:
            reasons.append("Kubernetes refuses the new manifests on the installed objects")
        else:
            reasons += [f"{' '.join(_name(row))} would change, and an update can't put that back"
                        for row in objects if row["kind"] in _FIXED and _changes(tool.cluster, row)]
    if reasons:
        raise NeedsNewWorld("This version can't keep the installed world. Nothing was changed.\n- "
                            + "\n- ".join(reasons))


def _changes(cluster, row):
    live = cluster.find(*_name(row))
    return live is None or _appliable(cluster.would_become(row)) != _appliable(live)


def write_before(tool, objects=(), replaced=()):
    """The live objects that the update will overwrite, exactly as they can be applied again."""
    kept, added = [], []
    for row in objects:
        if row["kind"] in _FIXED:
            continue  # ``_require_same_world`` has shown that they stay as they are.
        live = tool.cluster.find(*_name(row))
        if live is None:
            added.append(_name(row))
        else:
            kept.append(_appliable(live))
    path = tool.folder / _BEFORE
    path.unlink(missing_ok=True)
    write_private(path, json.dumps({"objects": kept, "added": added, "replaced": [*replaced]}))


def _appliable(live):
    row = copy.deepcopy(live)
    row.pop("status", None)
    for name in _SERVER_FIELDS:
        row["metadata"].pop(name, None)
    row["metadata"].get("annotations", {}).pop("deployment.kubernetes.io/revision", None)
    if row["kind"] == "Deployment":
        row["spec"]["replicas"] = 0  # Services start one by one, in order.
    return row


def put_back(tool):
    """Runs after a failure and after a cut-off update. It may itself be cut off and run again.

    It doesn't register the installation: only the old version's own tool can describe the old version. Its next
    ``play``, ``walk`` or ``reregister`` does.
    """
    with tool.registration.everything_stops():
        # World first: once it is gone nothing serves the registration. Redis last, after its two users are gone.
        tool.cluster.stop(layout.WORLD)
        tool.stop_services()
        tool.cluster.stop(*layout.BACKING)
        copied = tool.cluster.has_copy()
        require(copied or not tool.journal.update_copy_required(),
                "The required update copy is missing. Keep the services stopped and recover the copy first")
        installed = tool.journal.receipt("images")
        if copied:
            before = json.loads((tool.folder / _BEFORE).read_bytes())
            if before["objects"] or tool.journal.update_copy_required():
                _check_stopped_readers(tool.cluster, installed, deployments(before["objects"]))
            tool.cluster.copy_back()
            delete(tool.cluster, [*before["added"], *before["replaced"]])
            tool.cluster.apply(before["objects"], force=True)
            # The copy was made after the revocation, so the old database says revoked too.
            tool.journal.registration = None
        _check_stopped_readers(tool.cluster, installed)
        tool.cluster.start(*layout.BACKING)
        if copied:
            mark_restored(tool.cluster)
        tool.start_services()
    tool.journal.finish(STEP, {"putBack": True})
    _clean_up(tool)


def mark_restored(cluster):
    """Before Game Session starts and could clean anything up."""
    cluster.admin_sql(_GAME, _RESTORED)


def settle_restored(tool, seconds=120):
    """Lets Game Session clean up old command records again, once data that was put back has no open work.

    The copy was made of every store at one moment with every service stopped, so nothing else can disagree. World
    must be registered, because it answers what was still open. If that takes too long, the next command tries again.
    """
    if tool.cluster.sql(_GAME, _IS_RESTORED) != "t":
        return
    try:
        wait_until(lambda: tool.cluster.uncovered_sql(_GAME, _SETTLED) == "settled", seconds,
                   "the commands that were open in the data put back")
    except RuntimeError:
        tool.out("Some commands from the data put back are still open, so old command records are kept for now")


def _clean_up(tool, more=lambda: None):
    """The journal already says how the update ended, and no cleanup may say otherwise."""
    try:
        tool.cluster.forget_copy()
        (tool.folder / _BEFORE).unlink(missing_ok=True)
        more()
    except Exception:  # noqa: BLE001 -- what is left takes only space
        tool.out("update: the old copy or old images are still in the node; the next update removes them")


def forget_before(tool, receipt):
    tool.journal.finish(STEP, receipt)
    (tool.folder / _BEFORE).unlink(missing_ok=True)
