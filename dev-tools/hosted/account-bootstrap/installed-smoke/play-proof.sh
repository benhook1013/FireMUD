#!/usr/bin/env bash
# Local installed PLAY proof in two stages, so each holds the PC's heavy slot
# for only its own part, and a failed cluster run can be repeated without
# rebuilding:
#
#   play-proof.sh build RUN_DIR   bootJars, readiness tests and runtime images
#   play-proof.sh run RUN_DIR [TRANSPORT...]
#                                 kind cluster proof per transport (default:
#                                 telnet then websocket), each with its own
#                                 fresh cluster, players and clean-up check
#
# `run` accepts only images that `build` made from the same commit: the
# checkout must still be clean at that commit and every image must carry its
# recorded ID and source label. RUN_DIR must be outside the checkout or ignored.
#
# Environment:
#   FIREMUD_PLAY_BASE_IMAGE   build: pinned base, ghcr.io/benhook1013/firemud-base@sha256:...
#   FIREMUD_PLAY_BASE_SOURCE  build: commit whose docker/base.Dockerfile built that base
#   FIREMUD_PLAY_TOOLS        kind and Python install (default ~/.local/state/firemud-gameplay/installed-smoke)
#   FIREMUD_INSTALLED_SMOKE_GRPC_PYTHON   run: Python with the installed-smoke gRPC packages
#   FIREMUD_PLAY_DOCKER       Docker executable, optionally with --host unix:///var/run/docker.sock
#                            Other endpoints, contexts and arguments are not supported.
#   FIREMUD_PLAY_GRADLE_WORKERS  Gradle --max-workers for build (default 1)
set -euo pipefail
umask 077

usage() {
    sed -n '2,13p' "$0" | sed 's/^# \{0,1\}//' >&2
    exit 2
}

[[ $# -ge 2 ]] || usage
stage=$1
run_directory=$2
shift 2
root=$(git rev-parse --show-toplevel)
docker_selection=${FIREMUD_PLAY_DOCKER:-docker}
tools=${FIREMUD_PLAY_TOOLS:-$HOME/.local/state/firemud-gameplay/installed-smoke}
label=net.firedevops.firemud.play.source
services=(
    account-service automation-scripting-service entity-management-service game-design-service
    game-logic-service game-session-service social-groups-service spring-cloud-gateway
    tcp-proxy-service world-management-service
)

fail() {
    printf 'play-proof: %s\n' "$1" >&2
    exit 1
}

# Resolve relative RUN_DIR against the caller's directory before changing to
# the checkout root. require_output_directory still rechecks its safety.
run_directory=$(realpath -m -- "$run_directory") || fail "cannot resolve RUN_DIR"
cd "$root"

# Installed native proof, image checks, and Kind use the same fixed local daemon.
# Reject inconsistent settings before any output, resource queue, or Docker work.
[[ $docker_selection != *$'\n'* && $docker_selection != *$'\r'* ]] || fail "Docker must use unix:///var/run/docker.sock"
read -r -a docker_cmd <<< "$docker_selection"
if [[ ${#docker_cmd[@]} -eq 1 ]]; then
    docker_cmd+=(--host unix:///var/run/docker.sock)
elif [[ ${#docker_cmd[@]} -ne 3 || ${docker_cmd[1]} != --host ||
        ${docker_cmd[2]} != unix:///var/run/docker.sock ]]; then
    fail "Docker must use unix:///var/run/docker.sock"
fi
# Resolve the selected executable before adding a Docker name for child
# processes. Keep the absolute path for this script's own commands too.
docker_executable=$(type -P -- "${docker_cmd[0]}") || fail "selected Docker executable is unavailable"
docker_executable=$(realpath -ms -- "$docker_executable") || fail "cannot resolve selected Docker executable"
[[ -f $docker_executable && -x $docker_executable ]] || fail "selected Docker executable is unavailable"
docker_cmd[0]=$docker_executable
# Context selection must not divert child Docker/Kind calls from the same daemon.
unset DOCKER_CONTEXT
export DOCKER_HOST=unix:///var/run/docker.sock

# Canonicalize before checking the checkout: an external symlink can lead inside
# it, and a non-existent directory still needs to be ignored before we write.
require_output_directory() {
    local checkout relative tracked
    checkout=$(realpath -e -- "$root") || fail "cannot resolve checkout"
    run_directory=$(realpath -m -- "$run_directory") || fail "cannot resolve RUN_DIR"
    [[ $run_directory != "$checkout" ]] || fail "RUN_DIR must be outside the checkout or an ignored directory"
    if [[ $run_directory == "$checkout/"* ]]; then
        relative=${run_directory#"$checkout/"}
        tracked=$(git ls-files -- ":(literal)$relative/") || fail "cannot check RUN_DIR tracked paths"
        if [[ -n $tracked ]] || ! git check-ignore --quiet -- "./$relative/"; then
            fail "RUN_DIR must be outside the checkout or an ignored directory"
        fi
    fi
}

# Python helpers and Kind invoke "docker" from PATH. A private temporary
# launcher preserves the selected executable even if its basename is not
# docker, without relying on a pre-existing PATH entry or changing the daemon.
install_docker_path() {
    docker_path_dir=$(mktemp -d -- "$run_directory/.docker-path.XXXXXX") || fail "cannot create Docker launcher directory"
    trap 'rm -f -- "$docker_path_dir/docker" || true; rmdir -- "$docker_path_dir" || true' EXIT
    printf '#!/bin/bash\nexec %q "$@"\n' "$docker_executable" > "$docker_path_dir/docker"
    chmod 700 "$docker_path_dir/docker"
    export PATH="$docker_path_dir:$PATH"
}

clean_head() {
    local status
    status=$(git status --porcelain) || fail "cannot verify checkout status"
    [[ -z $status ]] || fail "the checkout has uncommitted changes"
    git rev-parse HEAD
}

image_record() {
    "${docker_cmd[@]}" image inspect "$1" --format "{{.Id}} {{index .Config.Labels \"$label\"}}"
}

# Records one built image as REF<tab>ID<tab>SOURCE after checking its label.
record_image() {
    local ref=$1 head=$2 id source
    read -r id source <<< "$(image_record "$ref")"
    [[ -n $id && $source == "$head" ]] || fail "$ref does not carry its source commit"
    printf '%s\t%s\t%s\n' "$ref" "$id" "$source" >> "$run_directory/images.tsv.partial"
}

build() {
    local head base_source pinned_base gradle ref driver
    head=$(clean_head)
    pinned_base=${FIREMUD_PLAY_BASE_IMAGE:?set FIREMUD_PLAY_BASE_IMAGE to the pinned base image}
    base_source=${FIREMUD_PLAY_BASE_SOURCE:?set FIREMUD_PLAY_BASE_SOURCE to the commit that built the base image}
    [[ $pinned_base == ghcr.io/benhook1013/firemud-base@sha256:* ]] || fail "the base image must be pinned by digest"
    git show "$base_source:docker/base.Dockerfile" | cmp -s - docker/base.Dockerfile \
        || fail "docker/base.Dockerfile differs from the one that built the base image"
    "${docker_cmd[@]}" image inspect "$pinned_base" > /dev/null
    [[ ! -e $run_directory/build.json ]] || fail "$run_directory already holds a build"
    install -d -m 700 "$run_directory" "$run_directory/tmp" "$run_directory/docker-client"
    printf '{}\n' > "$run_directory/docker-client/config.json"
    export TMPDIR="$run_directory/tmp" DOCKER_CONFIG="$run_directory/docker-client"
    install_docker_path
    printf 'Building player proof images for %s\n' "$head"
    gradle=(bash dev-tools/validation/run-locked-gradle.sh --no-daemon --no-configuration-cache
        "--max-workers=${FIREMUD_PLAY_GRADLE_WORKERS:-1}" -Dorg.gradle.jvmargs=-Xmx2560m -PincludeLoadTesting=false)
    local boot_tasks=()
    for service in "${services[@]}"; do boot_tasks+=(":$service:bootJar"); done
    "${gradle[@]}" "${boot_tasks[@]}" :game-session-service:gameSessionMigrationDriverDist \
        2>&1 | tee "$run_directory/targeted-build.log"
    "${gradle[@]}" \
        :common-platform-core:test --tests 'net.firedevops.firemud.common.smoke.RunOwnedFixtureOwnerHoldClientTest' \
        :game-session-service:test --tests 'net.firedevops.firemud.gamesession.websocket.AuthenticatedGameplayListenerConfigurationTest' --tests 'net.firedevops.firemud.gamesession.data.RunOwnedFixtureFirstOpenCoordinatorTest' \
        :spring-cloud-gateway:test --tests 'net.firedevops.firemud.springcloudgateway.config.TcpProxyTlsListenerTest' \
        :tcp-proxy-service:test --tests 'net.firedevops.firemud.tcpproxy.health.GatewayGameplayReadinessProbeTest' \
        2>&1 | tee "$run_directory/targeted-readiness-tests.log"
    [[ $(clean_head) == "$head" ]] || fail "the checkout moved during the build"
    : > "$run_directory/images.tsv.partial"
    for service in "${services[@]}"; do
        ref="ghcr.io/benhook1013/$service:$head"
        "${docker_cmd[@]}" buildx build --load --platform linux/amd64 --provenance=false --sbom=false \
            --build-context "repo_root=$root" --build-arg "BASE_IMAGE=$pinned_base" --label "$label=$head" \
            --file "services/$service/Dockerfile" --tag "$ref" "services/$service/build/libs"
        record_image "$ref" "$head"
    done
    driver="firemud-game-session-migration-driver:$head"
    "${docker_cmd[@]}" buildx build --load --platform linux/amd64 --provenance=false --sbom=false \
        --build-arg "BASE_IMAGE=$pinned_base" --label "$label=$head" \
        --file k8s/game-session-migration-driver/Dockerfile --tag "$driver" "$root"
    record_image "$driver" "$head"
    [[ $(clean_head) == "$head" ]] || fail "the checkout moved during the image builds"
    mv "$run_directory/images.tsv.partial" "$run_directory/images.tsv"
    printf '%s\n' "$head" > "$run_directory/build.json.partial"
    mv "$run_directory/build.json.partial" "$run_directory/build.json"
    printf 'Built %s images for %s in %s\n' "$(wc -l < "$run_directory/images.tsv")" "$head" "$run_directory"
}

check_build() {
    local head=$1 recorded ref id source actual expected=$(( ${#services[@]} + 1 ))
    [[ -s $run_directory/build.json && -s $run_directory/images.tsv ]] || fail "$run_directory holds no finished build"
    recorded=$(cat "$run_directory/build.json")
    [[ $recorded == "$head" ]] || fail "the images were built from $recorded, but the checkout is at $head"
    [[ $(wc -l < "$run_directory/images.tsv") -eq $expected ]] || fail "the build recorded the wrong number of images"
    while IFS=$'\t' read -r ref id source; do
        [[ $ref == *":$head" && $source == "$head" ]] || fail "$ref was not built from $head"
        actual=$(image_record "$ref") || fail "$ref is missing"
        [[ $actual == "$id $head" ]] || fail "$ref changed after the build"
    done < "$run_directory/images.tsv"
}

run() {
    local head transports=("$@") transport result cleanup_result python kind version digest prior attempt number attempt_bytes fixtures
    [[ ${#transports[@]} -gt 0 ]] || transports=(telnet websocket)
    head=$(clean_head)
    check_build "$head"
    : "${FIREMUD_INSTALLED_SMOKE_GRPC_PYTHON:?set FIREMUD_INSTALLED_SMOKE_GRPC_PYTHON}"
    export TMPDIR="$run_directory/tmp" DOCKER_CONFIG="$run_directory/docker-client"
    install_docker_path
    kind="$tools/bin/kind-0.33.0"
    version=$(sed -n 's/^KIND_NODE_IMAGE_VERSION=//p' config/workflow-tool-versions.env)
    digest=$(sed -n 's/^KIND_NODE_IMAGE_DIGEST=//p' config/workflow-tool-versions.env)
    python="$tools/python-3.15.3/bin/python"
    local python_lib
    python_lib="$(dirname "$(readlink -f "$python")")/../lib"
    export LD_LIBRARY_PATH="$python_lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
    export PYTHONUNBUFFERED=1
    export FIREMUD_SMOKE_INSTALLED_ISSUER_BOOTSTRAP=true
    export FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT=true
    export FIREMUD_SMOKE_INSTALLED_CANONICAL_ENTITLEMENT_PROOF=true
    export FIREMUD_SMOKE_INSTALLED_INITIAL_ACCOUNT_BARRIER=true
    export FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_PROVISIONAL=true
    export FIREMUD_SMOKE_INSTALLED_ACCOUNT_CAPACITY_BIRTH_ENABLED=true
    export FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK=true
    export FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_FINAL=true
    export FIREMUD_SMOKE_INSTALLED_ACCOUNT_CAPACITY_MAX_REFUSALS=8
    export FIREMUD_SMOKE_INSTALLED_ACCOUNT_CAPACITY_REQUIRED_HEADROOM=1
    # Existing attempts are kept as evidence. Recheck the clean-up of each one
    # before starting another cluster.
    for prior in "$run_directory"/{telnet,websocket}{,.[0-9]*}; do
        [[ -e $prior || -L $prior ]] || continue
        "$python" dev-tools/hosted/account-bootstrap/installed-smoke/run_installed_smoke.py \
            --verify-cleanup "$prior" || fail "prior attempt cleanup is not verified: $prior"
    done
    # A refusal ends this attempt after its disposal is verified.
    for transport in "${transports[@]}"; do
        fixtures=$("${docker_cmd[@]}" ps --filter name=firemud-play --format '{{.Names}}') \
            || fail "cannot verify prior isolated fixtures"
        [[ -z $fixtures ]] || fail "a prior isolated fixture needs its disposal verified before starting this run"
        # First attempt: telnet; retries: telnet.2, telnet.3. The names stay short
        # because the runner binds Unix sockets below them, which allow 107 bytes.
        # The runner creates the directory and refuses one that exists.
        attempt=$run_directory/$transport
        number=2
        while [[ -e $attempt || -L $attempt ]]; do
            attempt=$run_directory/$transport.$number
            number=$((number + 1))
        done
        # AF_UNIX counts pathname bytes even when the invoking locale is UTF-8.
        attempt_bytes=$(printf '%s' "$attempt" | wc -c) || fail "cannot measure RUN_DIR socket pathname"
        [[ $attempt_bytes -le 54 ]] || fail "$run_directory is too long for the proof's sockets; use a shorter RUN_DIR"
        [[ $(clean_head) == "$head" ]] || fail "the checkout moved before starting a player proof attempt"
        printf 'Player proof attempt for %s: %s\n' "$transport" "$attempt"
        export FIREMUD_SMOKE_INSTALLED_POSITIVE_TRANSPORT="$transport"
        result=0
        "$python" dev-tools/hosted/account-bootstrap/installed-smoke/run_installed_smoke.py \
            --repo "$root" --run-directory "$attempt" --kind-binary "$kind" \
            --node-image "kindest/node:$version@$digest" --image-tag "$head" --checkout-sha "$head" || result=$?
        cleanup_result=0
        "$python" dev-tools/hosted/account-bootstrap/installed-smoke/run_installed_smoke.py \
            --verify-cleanup "$attempt" || cleanup_result=$?
        if [[ $cleanup_result -ne 0 ]]; then
            printf 'play-proof: attempt cleanup is not verified: %s\n' "$attempt" >&2
            [[ $result -ne 0 ]] && exit "$result"
            exit "$cleanup_result"
        fi
        [[ $result -eq 0 ]] || exit "$result"
        test -s "$attempt/positive-$transport-player-receipt.json"
        [[ $(clean_head) == "$head" ]] || fail "the checkout moved during the player proof attempt"
        # The images must still be the built ones after each cluster.
        check_build "$head"
    done
    [[ $(clean_head) == "$head" ]] || fail "the checkout moved before reporting the player proof"
    printf 'Player proof passed for %s on %s\n' "$head" "${transports[*]}"
}

# Own one local resource session for the complete selected stage, including
# all runtime attempts and cleanup. An inherited descriptor must be verified,
# never accepted as an environment flag.
require_resource_session() {
    local ci=${CI:-}
    if [[ -n ${FIREMUD_LOCAL_RESOURCE_SESSION_FD+x} ]]; then
        python3 "$root/dev-tools/validation/gradle-run-supervisor.py" --verify-resource-session
    elif [[ $ci != 1 && ${ci,,} != true ]]; then
        exec bash "$root/dev-tools/validation/run-locked-gradle.sh" --resource-session \
            bash "$root/dev-tools/hosted/account-bootstrap/installed-smoke/play-proof.sh" "$stage" "$run_directory" "$@"
    fi
}

case $stage in
    build)
        [[ $# -eq 0 ]] || usage
        require_output_directory
        require_resource_session
        build ;;
    run)
        require_output_directory
        for transport in "$@"; do
            [[ $transport == telnet || $transport == websocket ]] || fail "unknown transport $transport"
        done
        require_resource_session "$@"
        run "$@" ;;
    *) usage ;;
esac
