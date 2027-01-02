"""One published version: its exact images, and the database migrations each of them brings.

Flyway refuses to start a service when a migration that was already applied has changed or is gone. Reading the
images beforehand answers that without touching anything.
"""

import io
import json
import re
import subprocess
import zlib
from hashlib import sha256
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZipFile

import first_walk_layout as layout
from kind_native_backing import require
from kind_smoke_images import image_chain
from kind_smoke_scope import DOCKER_ARGV_PREFIX

SCHEMA = "firemud-playable-release/v1"
DRIVER = "firemud-game-session-migration-driver"
IMAGES = (*layout.SERVICES, layout.MATERIALIZER, DRIVER)
_REFERENCE = re.compile(r"[a-z0-9][a-z0-9.:/_-]*@sha256:[0-9a-f]{64}")
_MIGRATION = re.compile(r"(?:.*/)?V([0-9]+(?:[._][0-9]+)*)__(.+)\.sql")
_FOLDER = "db/migration/"
_JAR = "/app/app.jar"
_READER_LABELS = {
    layout.ACCOUNT: ("net.firedevops.firemud.play.browser-logout", "bootstrap-and-login-v1"),
    layout.GAME_SESSION: ("net.firedevops.firemud.play.tick-effects", "entity-dispatched-v1"),
}


def reads_retained_state(ctr, service, reference, head):
    """Check the pinned image in the node, even if its original local tag is gone or has moved."""
    if (not isinstance(reference, str) or not _REFERENCE.fullmatch(reference)
            or not isinstance(head, str) or not re.fullmatch(r"[0-9a-f]{40}", head)):
        return False
    _, _, digest = image_chain(ctr, reference.split("@")[1])
    raw = subprocess.check_output([*ctr, "content", "get", digest], timeout=12)
    require("sha256:" + sha256(raw).hexdigest() == digest, f"{service} image configuration differs from its digest")
    config = json.loads(raw).get("config")
    labels = config.get("Labels") if isinstance(config, dict) else None
    key, required = _READER_LABELS[service]
    return (isinstance(labels, dict) and labels.get("net.firedevops.firemud.play.source") == head
            and labels.get(key) == required)


def read_release(path):
    """The file that names one commit and the published image of everything the installation runs."""
    body = json.loads(Path(path).read_bytes())
    require(isinstance(body, dict) and set(body) == {"schema", "commit", "images"} and body["schema"] == SCHEMA,
            f"The release file is not a {SCHEMA} file")
    require(re.fullmatch(r"[0-9a-f]{40}", str(body["commit"])) is not None, "The release file names no exact commit")
    images = body["images"]
    require(isinstance(images, dict) and set(images) == set(IMAGES),
            f"The release file must name exactly these images: {', '.join(IMAGES)}")
    require(all(isinstance(value, str) and _REFERENCE.fullmatch(value) for value in images.values()),
            "Every image in the release file must be named by its digest")
    return body


def recorded_service_release_identity(receipt):
    """Fingerprint the complete recorded published image set, not live service state."""
    head, images = receipt.get("head"), receipt.get("release")
    if (not isinstance(head, str) or not re.fullmatch(r"[0-9a-f]{40}", head)
            or not isinstance(images, dict) or set(images) != set(IMAGES)
            or not all(isinstance(value, str) and _REFERENCE.fullmatch(value) for value in images.values())):
        return None
    body = {"schema": SCHEMA, "commit": head, "images": images}
    encoded = json.dumps(body, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return "sha256:" + sha256(encoded).hexdigest()


def _version(text):
    """Flyway compares versions as numbers, so 1.0 is 1."""
    parts = [int(part) for part in re.split(r"[._]", text)]
    while len(parts) > 1 and parts[-1] == 0:
        parts.pop()
    return tuple(parts)


def _shown(version):
    return "V" + ".".join(map(str, version))


def checksum(content):
    """Flyway's own: CRC-32 over the lines without their ends, as a signed number."""
    lines = re.split(r"\r\n|\r|\n", content.decode("utf-8").removeprefix("\ufeff"))
    value = zlib.crc32("".join(lines).encode("utf-8"))
    return value - (1 << 32) if value >= 1 << 31 else value


def _scripts(archive, root):
    found = {}
    for name in archive.namelist():
        if not name.startswith(root + _FOLDER) or name.endswith(("/", ".sql.conf")):
            continue  # A .conf file holds only how Flyway runs its script.
        parts = _MIGRATION.fullmatch(name[len(root + _FOLDER):])
        require(parts is not None, f"The image holds a migration this tool can't compare: {Path(name).name}")
        version = _version(parts[1])
        require(version not in found, f"The image holds {_shown(version)} twice")
        found[version] = {"description": parts[2].replace("_", " "), "checksum": checksum(archive.read(name))}
    return found


def jar_migrations(path):
    """The service's own migrations and those of FireMUD's shared libraries inside its jar."""
    found = {}
    with ZipFile(path) as jar:
        parts = [_scripts(jar, "BOOT-INF/classes/")]
        for name in jar.namelist():
            if re.fullmatch(r"BOOT-INF/lib/common-[^/]*\.jar", name):
                with ZipFile(io.BytesIO(jar.read(name))) as library:
                    parts.append(_scripts(library, ""))
    for part in parts:
        require(not found.keys() & part.keys(), "Two parts of the image hold the same migration version")
        found.update(part)
    return found


def image_migrations(reference, runner):
    """Copy the jar out of a container that is created and never started."""
    docker = [*DOCKER_ARGV_PREFIX]
    with TemporaryDirectory() as folder:
        created = runner([*docker, "create", reference], None).strip()
        require(re.fullmatch(r"[0-9a-f]{64}", created) is not None, "Docker created no container to read the image")
        try:
            runner([*docker, "cp", f"{created}:{_JAR}", f"{folder}/app.jar"], None, timeout=120)
        finally:
            runner([*docker, "rm", created], None)
        return jar_migrations(f"{folder}/app.jar")


def applied_migrations(cluster, database):
    """What Flyway wrote down in one service's database. Its first row only says that the schema was created."""
    rows = json.loads(cluster.sql(database, (
        "SELECT json_agg(json_build_array(version, description, type, checksum, success) ORDER BY installed_rank)"
        f" FROM flyway_schema_history_{database} WHERE type <> 'SCHEMA';")))
    found = {}
    for version, description, kind, value, success in rows:
        require(kind == "SQL" and success and version is not None, f"{database} holds an unfinished or unknown migration")
        found[_version(version)] = {"description": description, "checksum": value}
    return found


def conflicts(applied, packaged):
    """Why Flyway would refuse this database, in words. Nothing means it only has newer migrations to add."""
    reasons = []
    for version, row in sorted(applied.items()):
        if version not in packaged:
            reasons.append(f"{_shown(version)} was applied here and no longer exists")
        elif packaged[version] != row:
            reasons.append(f"{_shown(version)} was applied here and has changed since")
    newest = max(applied)
    reasons += [f"{_shown(version)} is new but comes before {_shown(newest)}, which was already applied"
                for version in sorted(packaged.keys() - applied.keys()) if version < newest]
    return reasons


def pending(applied, packaged):
    return [_shown(version) for version in sorted(packaged.keys() - applied.keys())]
