#!/usr/bin/env bash
# play-proof.sh run must accept only the images its build made from the
# checkout's exact commit. Uses a scratch Git repo and a fake Docker; no
# Gradle, images or clusters.
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
scratch=$(mktemp -d /tmp/fm-play.XXXXXX)
trap 'rm -rf "$scratch"' EXIT
repo=$scratch/repo
mkdir -p "$repo/dev-tools/hosted/account-bootstrap/installed-smoke"
cp "$here/play-proof.sh" "$repo/dev-tools/hosted/account-bootstrap/installed-smoke/"
# Never join this computer's real job queue or its build lock.
unset HEAVY_JOB_RUNNER FAKE_RUNTIME_SESSION_LOG
unset FIREMUD_LOCAL_RESOURCE_SESSION_FD FIREMUD_LOCAL_RESOURCE_SESSION_PID FIREMUD_LOCAL_RESOURCE_SESSION_START FIREMUD_LOCAL_RESOURCE_SESSION_OWNER
export FIREMUD_LOCK_GRADLE_RESOURCE_DIR=$scratch/resource-lock
git -C "$repo" init -q
git -C "$repo" -c user.name=t -c user.email=t@example.invalid commit -q --allow-empty -m one
mkdir -p "$repo/config"
printf "KIND_NODE_IMAGE_VERSION=v1\nKIND_NODE_IMAGE_DIGEST=sha256:fixture\n" > "$repo/config/workflow-tool-versions.env"
mkdir -p "$repo/dev-tools/validation" "$repo/docker" "$repo/services"
cp "$here"/../../../validation/{run-locked-gradle.sh,heavy-job-runner.sh,gradle-run-supervisor.py} "$repo/dev-tools/validation/"
printf 'FROM fixture\n' > "$repo/docker/base.Dockerfile"
printf '.gradle/\n' > "$repo/.gitignore"
git -C "$repo" add -A
git -C "$repo" -c user.name=t -c user.email=t@example.invalid commit -q -m two
head=$(git -C "$repo" rev-parse HEAD)

images=$scratch/images.db
cat > "$scratch/docker" <<'EOF'
#!/usr/bin/env bash
# fake: "image inspect REF --format ..." prints "ID SOURCE" from images.db
[[ ${DOCKER_HOST:-} == unix:///var/run/docker.sock && ! -v DOCKER_CONTEXT ]] || exit 25
if [[ ${FAKE_KIND_DOCKER:-} == 1 ]]; then
    [[ $1 == ps ]] || exit 25
else
    [[ $1 == --host && $2 == unix:///var/run/docker.sock ]] || exit 25
    shift 2
fi
if [[ $1 == ps ]]; then
    [[ ${FAKE_DOCKER_PS_FAIL:-} != 1 ]] || exit 42
    if [[ -n ${FAKE_DOCKER_PS_NAMES:-} ]]; then printf '%s\n' "$FAKE_DOCKER_PS_NAMES"; fi
    exit 0
fi
if [[ $1 == buildx ]]; then
    python3 dev-tools/validation/gradle-run-supervisor.py --verify-resource-session || exit 24
    printf 'docker %s\n' "$FIREMUD_LOCAL_RESOURCE_SESSION_OWNER" >> "$FAKE_SESSION_LOG"
    for ((i=1; i<$#; i++)); do
        if [[ ${!i} == --tag ]]; then
            j=$((i+1)); ref=${!j}; break
        fi
    done
    printf '%s sha256:built %s\n' "$ref" "${ref##*:}" >> "$FAKE_IMAGES"
    exit 0
fi
[[ $1 == image && $2 == inspect ]] || exit 1
line=$(grep -m1 -F -- "$3 " "$FAKE_IMAGES") || exit 1
printf '%s\n' "${line#* }"
EOF
chmod +x "$scratch/docker"
export FIREMUD_PLAY_DOCKER=$scratch/docker FAKE_IMAGES=$images
unset FIREMUD_INSTALLED_SMOKE_GRPC_PYTHON

refs=(account-service automation-scripting-service entity-management-service game-design-service
    game-logic-service game-session-service social-groups-service spring-cloud-gateway
    tcp-proxy-service world-management-service)
build_dir() {
    local dir=$1 source=${2:-$head}
    mkdir -p "$dir"
    : > "$dir/images.tsv"
    : > "$images"
    for service in "${refs[@]}"; do
        printf 'ghcr.io/benhook1013/%s:%s\tsha256:%s\t%s\n' "$service" "$source" "$service" "$source" >> "$dir/images.tsv"
        printf 'ghcr.io/benhook1013/%s:%s sha256:%s %s\n' "$service" "$source" "$service" "$source" >> "$images"
    done
    printf 'firemud-game-session-migration-driver:%s\tsha256:driver\t%s\n' "$source" "$source" >> "$dir/images.tsv"
    printf 'firemud-game-session-migration-driver:%s sha256:driver %s\n' "$source" "$source" >> "$images"
    printf '%s\n' "$source" > "$dir/build.json"
}

expect() {
    local want=$1 dir=$2 out
    shift 2
    if out=$(cd "$repo" && bash dev-tools/hosted/account-bootstrap/installed-smoke/play-proof.sh run "$dir" "$@" 2>&1); then
        printf 'FAIL: run passed, want "%s"\n' "$want" >&2
        exit 1
    fi
    [[ $out == *"$want"* ]] || { printf 'FAIL: want "%s", got: %s\n' "$want" "$out" >&2; exit 1; }
}

expect "holds no finished build" "$scratch/none"

build_dir "$scratch/ok"
# Every check passes, so it stops only at the first run setting.
expect "FIREMUD_INSTALLED_SMOKE_GRPC_PYTHON" "$scratch/ok"
expect "unknown transport" "$scratch/ok" ssh

build_dir "$scratch/old" 0123456789abcdef0123456789abcdef01234567
expect "were built from 0123456789abcdef0123456789abcdef01234567" "$scratch/old"

build_dir "$scratch/rebuilt"
sed -i 's/sha256:game-logic-service/sha256:other/' "$images"
expect "changed after the build" "$scratch/rebuilt"

build_dir "$scratch/relabelled"
sed -i "s/^\(ghcr.io\/benhook1013\/tcp-proxy-service:[0-9a-f]* sha256:tcp-proxy-service\) .*/\1 someone-else/" "$images"
expect "changed after the build" "$scratch/relabelled"

build_dir "$scratch/missing"
grep -v world-management "$images" > "$images.new" && mv "$images.new" "$images"
expect "is missing" "$scratch/missing"

build_dir "$scratch/short"
sed -i '$d' "$scratch/short/images.tsv"
expect "wrong number of images" "$scratch/short"

build_dir "$scratch/dirty"
touch "$repo/untracked"
expect "uncommitted changes" "$scratch/dirty"
rm "$repo/untracked"

if (cd "$repo" && bash dev-tools/hosted/account-bootstrap/installed-smoke/play-proof.sh build "$scratch/b" >/dev/null 2>&1); then
    echo "FAIL: build passed without a pinned base" >&2
    exit 1
fi


# A fake installed-smoke runner owns only new private directories. Its
# --verify-cleanup must see the same directory as the run and receipt.
export FIREMUD_PLAY_TOOLS=$scratch/tools FIREMUD_INSTALLED_SMOKE_GRPC_PYTHON=fixture
export FAKE_RUNS=$scratch/runs FAKE_CLEANUPS=$scratch/cleanups FAKE_FAIL=$scratch/fail-websocket FAKE_UNCLEAN=$scratch/unclean-websocket
mkdir -p "$FIREMUD_PLAY_TOOLS/python-3.15.3/bin"
cat > "$FIREMUD_PLAY_TOOLS/python-3.15.3/bin/python" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
shift # Python script path
if [[ -n ${FAKE_DOCKER_CHILD_LOG:-} ]]; then
    # The native Python caller passes the fixed option; Kind uses the fixed
    # environment and resolves "docker" from PATH.
    docker --host unix:///var/run/docker.sock ps >/dev/null || exit 26
    FAKE_KIND_DOCKER=1 docker ps >/dev/null || exit 27
    printf '%s\n' "$1" >> "$FAKE_DOCKER_CHILD_LOG"
fi
if [[ -n ${FAKE_RUNTIME_SESSION_LOG:-} ]]; then
    python3 dev-tools/validation/gradle-run-supervisor.py --verify-resource-session
    printf '%s %s\n' "$1" "$FIREMUD_LOCAL_RESOURCE_SESSION_OWNER" >> "$FAKE_RUNTIME_SESSION_LOG"
fi
if [[ $1 == --verify-cleanup ]]; then
    [[ -f $2/disposed ]] || exit 23
    printf '%s\n' "$2" >> "$FAKE_CLEANUPS"
    exit 0
fi
while [[ $# -gt 0 ]]; do
    if [[ $1 == --run-directory ]]; then path=$2; break; fi
    shift
done
[[ ! -e $path ]] || exit 22
mkdir -m 700 "$path"
printf '%s\n' "$path" >> "$FAKE_RUNS"
transport=$FIREMUD_SMOKE_INSTALLED_POSITIVE_TRANSPORT
[[ $transport == websocket && -e $FAKE_UNCLEAN ]] || touch "$path/disposed"
if [[ $transport == websocket && -e $FAKE_FAIL ]]; then
    exit 37
fi
printf '%s\n' "$transport" > "$path/positive-$transport-player-receipt.json"
if [[ -n ${FAKE_MUTATE:-} && -e $FAKE_MUTATE ]]; then touch checkout-changed; fi
EOF
chmod +x "$FIREMUD_PLAY_TOOLS/python-3.15.3/bin/python"

# A failed observation is not an empty/clean observation. The mock runner
# must not start or dispose anything when either prerequisite is unavailable.
mkdir -p "$scratch/git-bin"
export FAKE_REAL_GIT
FAKE_REAL_GIT=$(command -v git)
cat > "$scratch/git-bin/git" <<'EOF'
#!/usr/bin/env bash
if [[ $1 == status && $2 == --porcelain && ${FAKE_GIT_STATUS_FAIL:-} == 1 ]]; then exit 42; fi
exec "$FAKE_REAL_GIT" "$@"
EOF
chmod +x "$scratch/git-bin/git"
build_dir "$scratch/status"
PATH="$scratch/git-bin:$PATH" FAKE_GIT_STATUS_FAIL=1 expect "cannot verify checkout status" "$scratch/status" telnet
[[ ! -e $FAKE_RUNS && ! -e $FAKE_CLEANUPS && ! -e $scratch/status/telnet ]]
build_dir "$scratch/ps"
FAKE_DOCKER_PS_FAIL=1 expect "cannot verify prior isolated fixtures" "$scratch/ps" telnet
[[ ! -e $FAKE_RUNS && ! -e $FAKE_CLEANUPS && ! -e $scratch/ps/telnet ]]
FAKE_DOCKER_PS_NAMES=firemud-play-fixture expect "a prior isolated fixture needs its disposal verified" "$scratch/ps" telnet
[[ ! -e $FAKE_RUNS && ! -e $FAKE_CLEANUPS && ! -e $scratch/ps/telnet ]]

build_dir "$scratch/retry"
touch "$FAKE_FAIL"
set +e
(cd "$repo" && bash dev-tools/hosted/account-bootstrap/installed-smoke/play-proof.sh run "$scratch/retry")
status=$?
set -e
[[ $status -eq 37 ]] || { echo "FAIL: original transport error $status" >&2; exit 1; }
mapfile -t prior < "$FAKE_RUNS"
[[ ${#prior[@]} -eq 2 && -s ${prior[0]}/positive-telnet-player-receipt.json && -f ${prior[1]}/disposed ]]
rm "$FAKE_FAIL"
(cd "$repo" && bash dev-tools/hosted/account-bootstrap/installed-smoke/play-proof.sh run "$scratch/retry")
mapfile -t all < "$FAKE_RUNS"
[[ ${#all[@]} -eq 4 && ${all[0]} != "${all[2]}" && ${all[1]} != "${all[3]}" ]]
[[ -s ${all[2]}/positive-telnet-player-receipt.json && -s ${all[3]}/positive-websocket-player-receipt.json ]]
(cd "$repo" && bash dev-tools/hosted/account-bootstrap/installed-smoke/play-proof.sh run "$scratch/retry" websocket)
mapfile -t all < "$FAKE_RUNS"
[[ ${#all[@]} -eq 5 && ${all[1]} != "${all[4]}" && ${all[3]} != "${all[4]}" ]]
for attempt in "${all[@]}"; do grep -Fxq "$attempt" "$FAKE_CLEANUPS"; done
# A prior failed cleanup remains a hold. Do not create another cluster merely
# because the previous attempt directory's transport name is no longer reused.
rm "${all[4]}/disposed"
expect "prior attempt cleanup" "$scratch/retry" websocket
[[ $(wc -l < "$FAKE_RUNS") -eq 5 ]]
# A new run with both a transport and cleanup refusal preserves the primary
# failure while reporting the custody hold; later retry cannot skip it.
build_dir "$scratch/unclean"
touch "$FAKE_FAIL" "$FAKE_UNCLEAN"
set +e
out=$(cd "$repo" && bash dev-tools/hosted/account-bootstrap/installed-smoke/play-proof.sh run "$scratch/unclean" websocket 2>&1)
status=$?
set -e
[[ $status -eq 37 && $out == *"attempt cleanup is not verified"* ]]
expect "prior attempt cleanup" "$scratch/unclean" websocket
[[ $(wc -l < "$FAKE_RUNS") -eq 6 ]]

# A real isolated supervisor owns both Gradle invocations and all image
# builds. Fake executables verify the actual inherited session, not a flag.
unset FIREMUD_LOCAL_RESOURCE_SESSION_FD FIREMUD_LOCAL_RESOURCE_SESSION_PID FIREMUD_LOCAL_RESOURCE_SESSION_START FIREMUD_LOCAL_RESOURCE_SESSION_OWNER
unset CI
export FAKE_SESSION_LOG=$scratch/session.log FIREMUD_LOCK_GRADLE_EXEC=$scratch/gradle
cat > "$scratch/gradle" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
python3 dev-tools/validation/gradle-run-supervisor.py --verify-resource-session
printf 'gradle %s\n' "$FIREMUD_LOCAL_RESOURCE_SESSION_OWNER" >> "$FAKE_SESSION_LOG"
EOF
cat > "$scratch/queue" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
printf 'queue\n' >> "$FAKE_SESSION_LOG"
exec "$@"
EOF
chmod +x "$scratch/gradle" "$scratch/queue"
export HEAVY_JOB_RUNNER=$scratch/queue
export FIREMUD_PLAY_BASE_IMAGE=ghcr.io/benhook1013/firemud-base@sha256:fixture FIREMUD_PLAY_BASE_SOURCE=$head
printf '%s sha256:base %s\n' "$FIREMUD_PLAY_BASE_IMAGE" "$head" > "$images"
# Refuse unsupported Docker selectors before creating output or admission to the queue.
for selector in "$scratch/docker --host tcp://remote.invalid:2375" "$scratch/docker --context remote" \
                "$scratch/docker --host unix:///var/run/docker.sock --tlsverify" "$scratch/docker"$'\n--context remote'; do
    for stage in build run; do
        if out=$(cd "$repo" && FIREMUD_PLAY_DOCKER="$selector" bash \
            dev-tools/hosted/account-bootstrap/installed-smoke/play-proof.sh "$stage" "$scratch/bad-docker" 2>&1); then
            echo "FAIL: inconsistent Docker selector accepted" >&2; exit 1
        fi
        [[ $out == *"Docker must use unix:///var/run/docker.sock"* && ! -e $scratch/bad-docker &&
           ! -e $FAKE_SESSION_LOG ]] || { printf 'FAIL: Docker selector guard: %s\n' "$out" >&2; exit 1; }
    done
done

# Refuse unignored in-checkout output before creating it or joining the queue.
reject_build_dir() {
    local path=$1 out
    if out=$(cd "$repo" && bash dev-tools/hosted/account-bootstrap/installed-smoke/play-proof.sh build "$path" 2>&1); then
        echo "FAIL: unignored output accepted: $path" >&2; exit 1
    fi
    [[ $out == *"RUN_DIR must be outside the checkout or an ignored directory"* ]] || {
        printf 'FAIL: unexpected output-directory error: %s\n' "$out" >&2; exit 1;
    }
    [[ ! -e $FAKE_SESSION_LOG ]]
}
reject_build_dir "$repo/unignored"
[[ ! -e $repo/unignored ]]
reject_build_dir "$repo/./unignored"
reject_build_dir "."
mkdir "$repo/empty-unignored"
reject_build_dir "empty-unignored"
[[ -z $(find "$repo/empty-unignored" -mindepth 1 -print) ]]
ln -s "$repo" "$scratch/repo-alias"
reject_build_dir "$scratch/repo-alias/unignored"
[[ ! -e $repo/unignored ]]

(cd "$repo" && DOCKER_HOST=tcp://remote.invalid:2375 DOCKER_CONTEXT=remote \
    FIREMUD_PLAY_DOCKER="$scratch/docker --host unix:///var/run/docker.sock" \
    bash dev-tools/hosted/account-bootstrap/installed-smoke/play-proof.sh build "$scratch/qualified")
[[ $(grep -c '^queue$' "$FAKE_SESSION_LOG") -eq 1 ]]
[[ $(grep -c '^gradle ' "$FAKE_SESSION_LOG") -eq 2 ]]
[[ $(grep -c '^docker ' "$FAKE_SESSION_LOG") -eq 11 ]]
[[ $(awk 'NF == 2 {print $2}' "$FAKE_SESSION_LOG" | sort -u | wc -l) -eq 1 ]]
[[ $(cat "$scratch/qualified/build.json") == "$head" ]]
# An already-ignored output path remains valid, including a symlink to it.
rm "$FAKE_SESSION_LOG"
ln -s "$repo/.gradle" "$scratch/ignored-alias"
(cd "$repo" && bash dev-tools/hosted/account-bootstrap/installed-smoke/play-proof.sh build "$scratch/ignored-alias/qualified")
[[ $(grep -c '^queue$' "$FAKE_SESSION_LOG") -eq 1 ]]
[[ $(grep -c '^gradle ' "$FAKE_SESSION_LOG") -eq 2 ]]
[[ $(grep -c '^docker ' "$FAKE_SESSION_LOG") -eq 11 ]]
[[ $(cat "$repo/.gradle/qualified/build.json") == "$head" ]]
[[ -z $(git -C "$repo" status --porcelain) ]]

unset HEAVY_JOB_RUNNER

# A counterfeit inherited flag must not start either stage.
before=$(wc -l < "$FAKE_SESSION_LOG")
for stage in build run; do
    if out=$(cd "$repo" && FIREMUD_LOCAL_RESOURCE_SESSION_FD=999 bash \
        dev-tools/hosted/account-bootstrap/installed-smoke/play-proof.sh "$stage" "$scratch/forged" 2>&1); then
        echo "FAIL: forged resource session accepted" >&2; exit 1
    fi
    [[ $out == *"Invalid inherited local resource session"* ]]
done
[[ $(wc -l < "$FAKE_SESSION_LOG") -eq $before && ! -e $scratch/forged ]]

# Changes while a cluster runs must not prevent exact cleanup, but must stop
# the next transport and any positive checkout-keyed result.
rm "$FAKE_FAIL" "$FAKE_UNCLEAN"
export FAKE_MUTATE=$scratch/mutate
touch "$FAKE_MUTATE"
build_dir "$scratch/changed"
before=$(wc -l < "$FAKE_RUNS")
expect "checkout moved during the player proof attempt" "$scratch/changed"
[[ $(wc -l < "$FAKE_RUNS") -eq $((before+1)) ]]
grep -Fxq "$scratch/changed/telnet" "$FAKE_CLEANUPS"
rm "$repo/checkout-changed" "$FAKE_MUTATE"

# The same rule applies to the last (or only) transport.
touch "$FAKE_MUTATE"
build_dir "$scratch/last"
expect "checkout moved during the player proof attempt" "$scratch/last" websocket
grep -Fxq "$scratch/last/websocket" "$FAKE_CLEANUPS"
rm "$repo/checkout-changed" "$FAKE_MUTATE"

# RUN_DIR is relative to the invoking directory, even from a nested checkout.
build_dir "$scratch/relative"
(cd "$repo/config" && bash ../dev-tools/hosted/account-bootstrap/installed-smoke/play-proof.sh \
    run ../../relative telnet)
[[ -s $scratch/relative/telnet/positive-telnet-player-receipt.json ]]
grep -Fxq "$scratch/relative/telnet" "$FAKE_CLEANUPS"

# Without CI, an inherited resource session, or a queue prefix, the run stage
# must still own one verified session across prior cleanup, both attempts,
# and both exact disposals.
export FAKE_RUNTIME_SESSION_LOG=$scratch/runtime-session.log
build_dir "$scratch/runtime"
mkdir -m 700 "$scratch/runtime/telnet"
touch "$scratch/runtime/telnet/disposed"
(cd "$repo" && bash dev-tools/hosted/account-bootstrap/installed-smoke/play-proof.sh run "$scratch/runtime")
[[ $(awk '{print $1}' "$FAKE_RUNTIME_SESSION_LOG" | paste -sd ' ' -) == "--verify-cleanup --repo --verify-cleanup --repo --verify-cleanup" ]]
[[ $(awk '{print $2}' "$FAKE_RUNTIME_SESSION_LOG" | sort -u | wc -l) -eq 1 ]]
[[ -s $scratch/runtime/telnet.2/positive-telnet-player-receipt.json ]]
[[ -s $scratch/runtime/websocket/positive-websocket-player-receipt.json ]]

# A configured outer queue is entered exactly once for the complete run, and
# the fake installed runner sees the same verified owner on both calls.
rm "$FAKE_RUNTIME_SESSION_LOG" "$FAKE_SESSION_LOG"
build_dir "$scratch/owned-run"
(cd "$repo" && HEAVY_JOB_RUNNER="$scratch/queue" bash \
    dev-tools/hosted/account-bootstrap/installed-smoke/play-proof.sh run "$scratch/owned-run" websocket)
[[ $(cat "$FAKE_SESSION_LOG") == queue ]]
[[ $(awk '{print $1}' "$FAKE_RUNTIME_SESSION_LOG" | paste -sd ' ' -) == "--repo --verify-cleanup" ]]
[[ $(awk '{print $2}' "$FAKE_RUNTIME_SESSION_LOG" | sort -u | wc -l) -eq 1 ]]
[[ -s $scratch/owned-run/websocket/positive-websocket-player-receipt.json ]]

# The Unix socket path budget counts bytes, not UTF-8 characters. Exercise
# actual fake-runner commands under a UTF-8 locale, not just a length helper.
(
    export LC_ALL=C.UTF-8
    long_dir="$scratch/$(printf 'é%.0s' {1..20})"
    attempt=$long_dir/telnet
    [[ ${#attempt} -le 54 && $(printf '%s' "$attempt" | wc -c) -gt 54 ]]
    build_dir "$long_dir"
    before=$(wc -l < "$FAKE_RUNS")
    before_cleanup=$(wc -l < "$FAKE_CLEANUPS")
    expect "too long for the proof's sockets" "$long_dir" telnet
    [[ ! -e $attempt && $(wc -l < "$FAKE_RUNS") -eq $before &&
        $(wc -l < "$FAKE_CLEANUPS") -eq $before_cleanup ]]

    # A multibyte attempt at the exact byte limit remains usable.
    remaining=$((54 - $(printf '%s' "$scratch//telnet" | wc -c)))
    leaf=
    while ((remaining >= 2)); do
        leaf+=é
        remaining=$((remaining - 2))
    done
    if ((remaining == 1)); then leaf+=x; fi
    boundary=$scratch/$leaf
    [[ $(printf '%s' "$boundary/telnet" | wc -c) -eq 54 ]]
    build_dir "$boundary"
    (cd "$repo" && bash dev-tools/hosted/account-bootstrap/installed-smoke/play-proof.sh run "$boundary" telnet)
    [[ -s $boundary/telnet/positive-telnet-player-receipt.json ]]
    grep -Fxq "$boundary/telnet" "$FAKE_CLEANUPS"
)

# The selected executable need not be named docker or be on PATH. Prevent
# accidental use of any real daemon even when testing the old implementation.
cp "$scratch/docker" "$scratch/selected-docker"
mkdir -p "$scratch/unselected-bin"
cat > "$scratch/unselected-bin/docker" <<'EOF'
#!/usr/bin/env bash
exit 29
EOF
chmod +x "$scratch/unselected-bin/docker"
build_dir "$scratch/docker-child"
mkdir -m 700 "$scratch/docker-child/telnet"
touch "$scratch/docker-child/telnet/disposed"
(
    cd "$repo"
    PATH="$scratch/unselected-bin:$PATH" \
        FIREMUD_PLAY_DOCKER="$scratch/selected-docker --host unix:///var/run/docker.sock" \
        DOCKER_HOST=tcp://remote.invalid:2375 DOCKER_CONTEXT=remote \
        FAKE_DOCKER_CHILD_LOG="$scratch/docker-child-calls" \
        bash dev-tools/hosted/account-bootstrap/installed-smoke/play-proof.sh run "$scratch/docker-child" websocket
)
[[ $(paste -sd ' ' "$scratch/docker-child-calls") == "--verify-cleanup --repo --verify-cleanup" ]]
[[ -s $scratch/docker-child/websocket/positive-websocket-player-receipt.json ]]
[[ -z $(find "$scratch/docker-child" -maxdepth 1 -name ".docker-path.*" -print) ]]

echo "play-proof checks passed"
