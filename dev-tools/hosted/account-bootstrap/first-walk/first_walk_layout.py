"""Fixed names of the ordinary first walk. They match startup's FirstWalkPorts and mount paths."""

import sys
from pathlib import Path

BOOTSTRAP = Path(__file__).resolve().parent.parent
REPO = BOOTSTRAP.parents[2]
for _path in (REPO / "dev-tools/smoke", BOOTSTRAP / "installed-smoke", BOOTSTRAP):
    if str(_path) not in sys.path:
        sys.path.insert(0, str(_path))

NAMESPACE = "playable-dev"
CLUSTER = "firemud-playable-dev"
NODE = CLUSTER + "-control-plane"
DOMAIN = f"{NAMESPACE}.svc.cluster.local"
OVERLAY = REPO / "k8s/overlays/playable-dev"
# One node directory per volume. They live in the Kind node and survive its restart.
NODE_DATA = "/var/lib/firemud-playable-dev"
NODE_OWNER = "/firemud-playable-dev"

ACCOUNT = "account-service"
AUTOMATION = "automation-scripting-service"
ENTITY = "entity-management-service"
GAME_DESIGN = "game-design-service"
GAME_LOGIC = "game-logic-service"
GAME_SESSION = "game-session-service"
WORLD = "world-management-service"
GATEWAY = "spring-cloud-gateway"
TCP_PROXY = "tcp-proxy-service"

# The complete list of services with a database here. TCP Proxy and Gateway have no datasource in
# their normal first-walk start, so an eighth database refuses.
DATABASES = {
    name: name.replace("-", "_")
    for name in (ACCOUNT, AUTOMATION, ENTITY, GAME_DESIGN, GAME_LOGIC, GAME_SESSION, WORLD)
}
INGRESS = (GATEWAY, TCP_PROXY)
SERVICES = (*DATABASES, *INGRESS)
REDIS = ("redis-cache", "redis-coord", "redis-coord-replica")
BACKING = ("postgres", *REDIS)
DATA_UID = 999

GENERATION = "first-walk-v1"
OPERATOR_URI = f"spiffe://firemud/ns/{NAMESPACE}/sa/playable-dev-installation-operator"
# Listener ports on Pod loopback. They must never appear in a Service.
OPERATOR_PORTS = {WORLD: 17619, ACCOUNT: 17669, GAME_SESSION: 17679, GATEWAY: 17689}
ASSIGNMENT_OPERATOR_PORT = 17678

# Account's signer lifecycle. The materializer is the only writer of the signer Secret.
MATERIALIZER = "account-jwt-materializer"
TELNET_EDGE = "telnet-edge"  # The proxy in front of a public installation. It is no workload.
READINESS_HARNESS = "account-jwt-readiness-harness"
SIGNER_SECRET = "jwt-signing-keys"

TENANT_SLUG = "first-walk"
WORLD_SLUG = "school-and-forest"
# What WORLDS shows, and so what a player types to choose this world.
WORLD_CHOICE = f"{TENANT_SLUG}/{WORLD_SLUG}"
WORLD_NAME = "School and Forest"
REALM_SLUG = "main"
CHARACTER_CHOICE = "FIRST_WALK_ACTOR"
START_ROOM, FAR_ROOM = "Schoolroom", "Forest Clearing"

# Every account this tool registers, before each installation adds its own random part to both names: the world's creator, who never plays, and the players. Account allows eight.
PEOPLE = {
    "creator": ("firstwalkcreator", "creator@playable-dev.invalid"),
    "player": ("firstwalkplayer", "player@playable-dev.invalid"),
    "second-player": ("secondwalkplayer", "second-player@playable-dev.invalid"),
}
PLAYERS = ("player", "second-player")


def workload_uri(service):
    return f"spiffe://firemud/ns/{NAMESPACE}/sa/{service}"


def service_dns(service):
    return f"{service}.{DOMAIN}"
