# First-walk install tool

Installs FireMUD's ordinary first walk in its own Kind cluster (`firemud-playable-dev`, namespace `playable-dev`) and walks a player between a schoolroom and a forest clearing. The world, the character and the position are kept: running the tool again continues where it stopped.

The manifests are in [`k8s/overlays/playable-dev`](../../../../k8s/overlays/playable-dev). Everything there is off (zero replicas) until this tool starts it.

**It cannot finish yet.** It stops by name at the two steps listed under [Missing interfaces](#missing-interfaces). Nothing here has run on a real cluster.

## Run it on the PC

Use Linux or WSL as the user with UID 1000 (Game Session runs as that UID and must own its private folder). You need Docker, `kubectl`, `kind-0.33.0` and Python 3.11 or newer with `grpcio`, `cryptography`, `PyYAML` and `websocket-client`. The Python used for the installed PLAY proof (`FIREMUD_INSTALLED_SMOKE_GRPC_PYTHON`) works if it has all four.

1. Put the checkout on the commit to run, with no uncommitted changes.
2. Build the images. This is the same build as the installed PLAY proof; its base-image settings are at the top of the script.

        export FIREMUD_PLAY_BASE_IMAGE=ghcr.io/benhook1013/firemud-base@sha256:...
        export FIREMUD_PLAY_BASE_SOURCE=<commit that built that base image>
        bash dev-tools/hosted/account-bootstrap/installed-smoke/play-proof.sh build ~/.local/state/firemud-play-build

3. Check that nothing runs, then install up to the first missing interface. The folder holds every key, so keep it private and outside any checkout. Keep its path short: a Unix socket in it may have at most 107 characters.

        kubectl kustomize k8s/overlays/playable-dev | grep -c 'replicas: 0'      # 13
        python3 dev-tools/hosted/account-bootstrap/first-walk/first_walk_install.py install \
            --folder ~/.local/state/firemud-first-walk --kind ~/.local/state/firemud-gameplay/installed-smoke/bin/kind-0.33.0

   Creating the tenant records your consent as its creator, so that step also needs `--accept-creator-terms`. `--until STEP` stops earlier, for example `--until coordination`.
4. If it stops, read the one-line reason and run the same command again. Finished steps are skipped.
5. Afterwards:

        ... first_walk_install.py status --folder ~/.local/state/firemud-first-walk
        ... first_walk_install.py walk --folder ~/.local/state/firemud-first-walk
        ... first_walk_install.py restart-services --folder ~/.local/state/firemud-first-walk
        ... first_walk_install.py reregister --folder ~/.local/state/firemud-first-walk

   Use `reregister` after a PC or Docker restart: every process is new then, so World refuses to serve until they are observed and registered again.

## Steps

`keys`, `cluster`, `images`, `manifests`, `backing`, `migration`, `databases`, `coordination`, `account-and-design`, `creator`, `tenant`, `draft`, `target`, `owners`, `deliver`, `commit`, `publish`, `game-session`, `register`, `launch`, `issuer`, `assignment`, `ingress`, `walk`.

- **Only changer.** One lock per folder. Don't change the namespace by hand while an installation exists.
- **Revoke first.** Every cluster change first revokes World's current registration and reads that back. If World still serves the old one, nothing is changed. Only a new observation, registered as a new artifact, restores it. Starting Gateway and TCP Proxy counts as a change too.
- **No blind retries.** Operation IDs are written down before use. A lost reply is read back, or the same operation ID is repeated where its owner defines that as the exact retry. A launch claim that was never used is replaced only after its 30 seconds are over and Game Session shows no attempt for it.
- **Keys.** A private key is mounted only in its own service's Pods; the tool refuses a manifest that says otherwise. The two CA keys, the operator key and the INITIAL signing key stay in the folder. Secrets reach `kubectl`, `psql` and `redis-cli` through standard input.
- **INITIAL barrier.** The tool signs Game Session's INITIAL reads with this installation's own RSA key while a walk runs. It refuses run-owned fixture trust, the fixture request format and a Redis that restarted after the registration.
- **Content.** [`school-and-forest.json`](school-and-forest.json) is the reviewed world. The Draft that Game Design prepares must match it exactly before the tool commits it.

## When a step was cut off

`keys`, `cluster`, `migration`, `databases` and `creator` cannot be repeated safely. If one was cut off and its result cannot be proven, the tool stops for good. Before `tenant` there is no world to lose, so start over: `kind delete cluster --name firemud-playable-dev`, then delete the folder. After `tenant`, don't delete anything; the cluster holds the world.

## Missing interfaces

Each is one function in [`first_walk_operators.py`](first_walk_operators.py) that refuses until its owner exists.

- `create_creator`: one operation on Account's operator listener that registers the first human (username, email, password) and returns the account ID.
- `assign_character`: one operation that assigns the preseeded character to that account (Account claim and settlement read, Game Session execution).

`launch` also needs Account's `ClaimFirstWalkLaunch` and Game Session's `LaunchFirstWalkRealm`, which are being built on their own branch.

## Proof

Run the tests with `python3 dev-tools/hosted/account-bootstrap/test-first-walk-install.py`. They cover the exact order, resume, refusals, key custody, the rendered overlay (needs `kubectl`), real mutual TLS on loopback (needs `grpcio`) and the signer's socket.

**Not proven, needs the real cluster:** Kind creation and the node folder mounts, image import, the migration Pods and V31 itself, service start with these Secrets, network policy, whether World accepts a live artifact, whether the signer answers inside its 10 seconds, every operator phase, the launch, both player connections and the restart.

**Known gaps:** services connect to PostgreSQL without checking its certificate, because their JDBC settings have no option for it. Each service has its own cache-Redis login, but those logins are not limited to their own keys. The registration records `automation-runtime` and `plugin-store` as unproven gaps with their writer off; that rests on the deployed settings, not on a check of their code.
