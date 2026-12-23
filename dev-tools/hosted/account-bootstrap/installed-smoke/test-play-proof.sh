#!/usr/bin/env bash
# play-proof.sh run must accept only the images its build made from the
# checkout's exact commit. Uses a scratch Git repo and a fake Docker; no
# Gradle, images or clusters.
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
repo=$scratch/repo
mkdir -p "$repo/dev-tools/hosted/account-bootstrap/installed-smoke"
cp "$here/play-proof.sh" "$repo/dev-tools/hosted/account-bootstrap/installed-smoke/"
git -C "$repo" init -q
git -C "$repo" -c user.name=t -c user.email=t@example.invalid commit -q --allow-empty -m one
git -C "$repo" add -A
git -C "$repo" -c user.name=t -c user.email=t@example.invalid commit -q -m two
head=$(git -C "$repo" rev-parse HEAD)

images=$scratch/images.db
cat > "$scratch/docker" <<'EOF'
#!/usr/bin/env bash
# fake: "image inspect REF --format ..." prints "ID SOURCE" from images.db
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

echo "play-proof checks passed"
