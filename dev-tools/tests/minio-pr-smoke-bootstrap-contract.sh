#!/usr/bin/env bash
# shellcheck disable=SC2016 # Assert literal workflow and shell syntax.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORKFLOW="$ROOT_DIR/.github/workflows/runtime-images.yml"
VERIFY_SMOKE="$ROOT_DIR/dev-tools/verify-smoke-images.sh"
OVERLAY="$ROOT_DIR/docker/docker-compose.pr-local-minio.override.yml"
TRUSTED_PUBLISH_WORKFLOW="$ROOT_DIR/.github/workflows/publish-trusted-minio-source-images.yml"
TRUSTED_BUILD_WORKFLOW="$ROOT_DIR/.github/workflows/build-trusted-minio-source-images.yml"

require_contains() {
  local contents="$1"
  local expected="$2"
  if ! grep -Fq -- "$expected" <<<"$contents"; then
    echo "PR MinIO smoke bootstrap contract is missing: $expected" >&2
    exit 1
  fi
}

require_count() {
  local contents="$1"
  local expected="$2"
  local count
  count="$(grep -Fc -- "$expected" <<<"$contents" || true)"
  if [[ "$count" != "$3" ]]; then
    echo "PR MinIO smoke bootstrap contract expected $3 occurrence(s) of $expected, found $count" >&2
    exit 1
  fi
}

job="$(sed -n '/^  pr-local-smoke:$/,/^  pr-controller-smoke:$/p' "$WORKFLOW")"
[[ -n "$job" ]] || {
  echo "PR Full-Stack Smoke job was not found." >&2
  exit 1
}
require_contains "$job" 'timeout-minutes: 45'
require_contains "$job" "SMOKE_MINIO_LOCAL_ONLY: 'true'"
require_contains "$job" 'SMOKE_MINIO_SERVER_IMAGE: >-'
require_contains "$job" 'firemud-minio-server-smoke:${{ github.run_id }}-${{ github.run_attempt }}'
require_contains "$job" 'SMOKE_MINIO_CLIENT_IMAGE: >-'
require_contains "$job" 'firemud-minio-client-smoke:${{ github.run_id }}-${{ github.run_attempt }}'
require_contains "$job" 'contents: read'
if grep -Eq 'packages:[[:space:]]*write|docker/login-action|docker push' <<<"$job"; then
  echo "PR Full-Stack Smoke must not receive registry publish credentials or publish images." >&2
  exit 1
fi

require_contains "$job" 'id: minio-source'
require_contains "$job" "needs.image-meta.outputs.runtime_smoke_required == 'true'"
require_contains "$job" 'bash ./dev-tools/minio/build-and-smoke-images.sh'
if grep -Fq 'EXPORT_TRUSTED_MINIO_IMAGE_ARTIFACT' <<<"$job"; then
  echo "PR Full-Stack Smoke must not opt in to trusted MinIO image artifact export." >&2
  exit 1
fi
require_contains "$job" '"$SMOKE_MINIO_SERVER_IMAGE" "$SMOKE_MINIO_CLIENT_IMAGE"'
require_count "$job" 'SMOKE_MINIO_SERVER_IMAGE_ID: >-' 3
require_count "$job" 'SMOKE_MINIO_CLIENT_IMAGE_ID: >-' 3
require_count "$job" 'steps.minio-source.outputs.server_image_id' 5
require_count "$job" 'steps.minio-source.outputs.client_image_id' 5
require_count "$job" '-f docker/docker-compose.pr-local-minio.override.yml' 2
require_contains "$job" "steps.minio-source.outputs.server_image_id != ''"
require_contains "$job" "steps.minio-source.outputs.client_image_id != ''"
require_contains "$job" 'if [[ "$FIREMUD_SMOKE_HELD_PLAY_PHASE" == login ]]; then'
require_contains "$job" 'bash ./dev-tools/verify-smoke-images.sh --keep-running'

trusted_publisher="$(<"$TRUSTED_PUBLISH_WORKFLOW")"
require_contains "$trusted_publisher" 'docker image rm "$image_ref"'
require_contains "$trusted_publisher" 'docker image inspect "$image_ref"'
require_contains "$trusted_publisher" 'remove_local_image_reference "$SERVER_IMAGE"'
require_contains "$trusted_publisher" 'remove_local_image_reference "$SERVER_IMAGE_NAME:$PUBLISH_TAG"'
require_contains "$trusted_publisher" 'remove_local_image_reference "$SERVER_IMAGE_NAME@$SERVER_DIGEST"'
require_contains "$trusted_publisher" 'remove_local_image_reference "$CLIENT_IMAGE"'
require_contains "$trusted_publisher" 'remove_local_image_reference "$CLIENT_IMAGE_NAME:$PUBLISH_TAG"'
require_contains "$trusted_publisher" 'remove_local_image_reference "$CLIENT_IMAGE_NAME@$CLIENT_DIGEST"'
require_contains "$trusted_publisher" 'DOCKER_CONFIG="$anonymous_docker_config" verify_anonymous_pull "$SERVER_IMAGE_NAME@$SERVER_DIGEST"'
require_contains "$trusted_publisher" 'DOCKER_CONFIG="$anonymous_docker_config" verify_anonymous_pull "$CLIENT_IMAGE_NAME@$CLIENT_DIGEST"'

trusted_builder="$(<"$TRUSTED_BUILD_WORKFLOW")"
classifier="$(sed -n '/^  classify:$/,/^  build-and-smoke:$/p' "$TRUSTED_BUILD_WORKFLOW")"
build_job="$(sed -n '/^  build-and-smoke:$/,$p' "$TRUSTED_BUILD_WORKFLOW")"
require_contains "$classifier" 'fetch-depth: 0'
require_contains "$classifier" 'changed_paths="$(git diff --name-only "$BASE_SHA...$HEAD_SHA")"'
require_contains "$classifier" '"$BASE_REF" == main || "$BASE_REF" == develop'
require_contains "$classifier" 'docker/minio/*|dev-tools/minio/*) has_source_change=true'
require_contains "$classifier" '.github/workflows/build-trusted-minio-source-images.yml) has_workflow_change=true'
require_contains "$classifier" 'if [[ "$has_source_change" == true && "$has_workflow_change" == false ]]; then'
require_contains "$classifier" 'should_build=false'
require_contains "$build_job" 'needs: classify'
require_contains "$build_job" "if: needs.classify.outputs.should_build == 'true'"
require_contains "$trusted_builder" "EXPORT_TRUSTED_MINIO_IMAGE_ARTIFACT: \${{ github.event_name == 'push' && 'true' || 'false' }}"
require_contains "$trusted_builder" 'run: bash ./dev-tools/minio/build-and-smoke-images.sh "$SERVER_IMAGE" "$CLIENT_IMAGE"'
require_contains "$trusted_builder" 'if: github.event_name == '\''push'\'''
require_contains "$trusted_builder" 'uses: actions/upload-artifact@'

# No paths filter: change detection, the PR smoke scope and the refresh
# selector each name MinIO sources.
python3 - "$WORKFLOW" <<'PY'
import sys
import yaml
jobs = yaml.safe_load(open(sys.argv[1], encoding="utf-8"))["jobs"]
for job in ("changes", "image-meta", "dispatch-pr-base-refreshes"):
    if '"dev-tools/minio/"' not in str(jobs[job]):
        sys.exit(f"{job} must classify dev-tools/minio/ changes")
PY

overlay="$(<"$OVERLAY")"
require_contains "$overlay" 'minio:'
require_contains "$overlay" 'image: "${SMOKE_MINIO_SERVER_IMAGE:?server tag required}"'
require_contains "$overlay" 'minio-setup:'
require_contains "$overlay" 'image: "${SMOKE_MINIO_CLIENT_IMAGE:?client tag required}"'
require_count "$overlay" 'pull_policy: never' 2
require_contains "$overlay" 'busybox wget -q -T 3 -O /dev/null'
require_contains "$overlay" 'http://localhost:9000/minio/health/live'
if grep -Fq 'quay.io/minio' <<<"$overlay"; then
  echo "The optional PR MinIO overlay must not retain a Quay fallback." >&2
  exit 1
fi

require_contains "$(<"$VERIFY_SMOKE")" 'SMOKE_MINIO_LOCAL_ONLY="${SMOKE_MINIO_LOCAL_ONLY:-false}"'
require_contains "$(<"$VERIFY_SMOKE")" 'COMPOSE_FILES+=( -f "$DOCKER_DIR/docker-compose.pr-local-minio.override.yml" )'
require_contains "$(<"$VERIFY_SMOKE")" 'docker image inspect --format '\''{{.Id}}'\'' "$image_ref"'
require_contains "$(<"$VERIFY_SMOKE")" '"$local_image_id" == "$image_id"'
require_contains "$(<"$VERIFY_SMOKE")" 'docker compose "${COMPOSE_FILES[@]}" config --format json'
require_contains "$(<"$VERIFY_SMOKE")" 'service.get("image") != image_ref'
require_contains "$(<"$VERIFY_SMOKE")" 'service.get("pull_policy") != "never"'
require_contains "$(<"$VERIFY_SMOKE")" 'bash "$WS_SMOKE_SCRIPT"'
require_contains "$(<"$VERIFY_SMOKE")" 'bash "$TCP_SMOKE_SCRIPT"'

require_contains "$(<"$ROOT_DIR/dev-tools/minio/build-and-smoke-images.sh")" 'trusted_base_images(Path(os.environ["MINIO_SOURCE_WORKSPACE"]))'
require_contains "$(<"$TRUSTED_PUBLISH_WORKFLOW")" 'trusted_base_images(Path(os.environ["GITHUB_WORKSPACE"]))'
require_contains "$(<"$TRUSTED_PUBLISH_WORKFLOW")" 'ref: ${{ github.event.workflow_run.head_sha }}'
python3 - "$ROOT_DIR" <<'PY_PROOF'
import importlib.util
from pathlib import Path
import re
import sys
import tempfile

root = Path(sys.argv[1])
spec = importlib.util.spec_from_file_location("minio_base_images", root / "dev-tools/minio/base_image_refs.py")
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
refs = module.trusted_base_images(root)
assert set(refs) == {"builder", "runtime"}
assert all(re.fullmatch(r"[^ ]+@sha256:[0-9a-f]{64}", ref) for ref in refs.values())
with tempfile.TemporaryDirectory() as temporary:
    candidate = Path(temporary)
    (candidate / "docker/minio").mkdir(parents=True)
    original = {name: (root / f"docker/minio/{name}.Dockerfile").read_text() for name in ("server", "client")}
    cases = {
        "missing-stage": "FROM alpine:3.0@sha256:" + "a" * 64 + "\n",
        "floating": original["server"].replace(refs["builder"], "golang:latest"),
        "unsupported": original["server"].replace(refs["builder"], "evil/golang:1@sha256:" + "a" * 64),
        "malformed-digest": original["server"].replace(refs["builder"], "golang:1@sha256:bad"),
        "disagreement": original["server"].replace(refs["builder"], "golang:1@sha256:" + "a" * 64),
    }
    for name, content in cases.items():
        for service in ("server", "client"):
            (candidate / f"docker/minio/{service}.Dockerfile").write_text(original[service])
        (candidate / "docker/minio/server.Dockerfile").write_text(content)
        try:
            module.trusted_base_images(candidate)
        except ValueError:
            pass
        else:
            raise AssertionError(f"accepted unsafe MinIO base image authority: {name}")
PY_PROOF

echo "PR pinned-source MinIO full-stack smoke contract checks passed"
