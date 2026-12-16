#!/usr/bin/env bash
# Sourceable helper: prepares the pre-v1 Compose-only Account JWT signer stand-in
# fixtures beside a run-owned Compose mTLS root and exports what
# docker/docker-compose.pre-v1-login.override.yml needs.

# Compose needs these values to parse the files for down, but never mounts
# the bind sources. Scope them to the teardown call, never startup or restart.
stop_run_owned_pre_v1_compose_project() {
  FIREMUD_PRE_V1_SIGNER_FIXTURES=/tmp/firemud-pre-v1-config-only \
  FIREMUD_PRE_V1_NAMESPACE_UID=config-only \
  FIREMUD_PRE_V1_CLUSTER_UID=config-only \
  FIREMUD_PRE_V1_CONFIG_MAP_UID=config-only \
  FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT=/tmp/firemud-compose-grpc-mtls-config-only \
  FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_DIR_HOST_PATH=/tmp/firemud-compose-authored-world-source-config-only \
  stop_run_owned_compose_project "$@"
}

prepare_pre_v1_signer_fixtures() {
  local cert_root="$1" root_dir out
  root_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
  if [[ -z "${FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED:-}" || -z "${FIREMUD_SMOKE_PROJECT_KEY:-}" ||
        "$cert_root" != "$FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED/$FIREMUD_SMOKE_PROJECT_KEY.grpc-mtls" ]]; then
    echo "Pre-v1 signer fixture root does not match the claimed project." >&2
    return 1
  fi
  out="$cert_root.pre-v1-signer"
  if [[ -f "$out/identity.json" ]]; then
    reuse_pre_v1_signer_fixtures "$cert_root"
    return
  fi
  rm -rf -- "$out"
  python3 "$root_dir/dev-tools/smoke/pre-v1-signer-fixtures.py" "$out" "$cert_root/authority" \
    --compose-bind-mounts --validator-leaf "$cert_root/workloads/game-session-service/client.crt" \
    --validator-ip 172.30.0.20 \
    --account-leaf "$cert_root/workloads/account-service/client.crt" || return 1
  _export_pre_v1_signer_fixtures "$out"
}

reuse_pre_v1_signer_fixtures() {
  local cert_root="$1" out="$1.pre-v1-signer" part path root_dir
  local -a files=(
    identity.json kube/tls.crt kube/tls.key kube/token
    account-jwt-api/binding.json account-jwt-api/serving-ca.pem
    account-jwt-api/validator-inventory.json api-token/token
    materializer/tls.crt materializer/tls.key materializer/ca.crt
    materializer-binding/binding.properties readiness-binding/binding.properties
    keyrings/request-digest/keyring keyrings/response-envelope/keyring
  )
  if [[ "$cert_root" != "$FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED/$FIREMUD_SMOKE_PROJECT_KEY.grpc-mtls" ||
        -L "$out" || ! -d "$out" || ! -O "$out" ]]; then
    echo "Retained pre-v1 signer fixtures do not match the claimed project; start a fresh claimed run." >&2
    return 1
  fi
  for path in "$out"/{kube,account-jwt-api,api-token,materializer,materializer-binding,readiness-binding,keyrings,keyrings/request-digest,keyrings/response-envelope}; do
    if [[ -L "$path" || ! -d "$path" || ! -O "$path" ]]; then
      echo "Retained pre-v1 signer fixtures are incomplete; start a fresh claimed run." >&2
      return 1
    fi
  done
  for part in "${files[@]}"; do
    path="$out/$part"
    if [[ -L "$path" || ! -f "$path" || ! -O "$path" || ! -r "$path" || ! -s "$path" ]]; then
      echo "Retained pre-v1 signer fixtures are incomplete; start a fresh claimed run." >&2
      return 1
    fi
  done
  root_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
  python3 "$root_dir/dev-tools/smoke/pre-v1-signer-fixtures.py" "$out" "$cert_root/authority" \
    --check-retained --compose-bind-mounts --validator-leaf "$cert_root/workloads/game-session-service/client.crt" \
    --account-leaf "$cert_root/workloads/account-service/client.crt" || return 1
  _export_pre_v1_signer_fixtures "$out"
}

_export_pre_v1_signer_fixtures() {
  local out="$1"
  FIREMUD_PRE_V1_SIGNER_FIXTURES="$out"
  FIREMUD_PRE_V1_NAMESPACE_UID="$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["expectedNamespaceUid"])' "$out/identity.json")" || return 1
  FIREMUD_PRE_V1_CLUSTER_UID="$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["expectedClusterIncarnationUid"])' "$out/identity.json")" || return 1
  FIREMUD_PRE_V1_CONFIG_MAP_UID="$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["configMapUid"])' "$out/identity.json")" || return 1
  export FIREMUD_PRE_V1_SIGNER_FIXTURES FIREMUD_PRE_V1_NAMESPACE_UID FIREMUD_PRE_V1_CLUSTER_UID \
    FIREMUD_PRE_V1_CONFIG_MAP_UID
  local probe_dir="$out/redis-owner-process"
  if [[ ! -e "$probe_dir" && ! -L "$probe_dir" ]]; then
    mkdir -m 755 -- "$probe_dir" || return 1
  fi
  if [[ -L "$probe_dir" || ! -d "$probe_dir" || ! -O "$probe_dir" ||
        "$(stat -c '%a' -- "$probe_dir")" != 755 ]]; then
    echo "The claimed Redis owner probe directory is invalid." >&2
    return 1
  fi
  _configure_pre_v1_fixture_issuer_selector || return 1
  unset FIREMUD_SMOKE_FIXTURE_WEBSOCKET_CERTIFICATE_SHA256
  if [[ "${FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED:-false}" == true \
      && "${FIREMUD_SMOKE_ADMISSION_QUALIFICATION:-baseline}" == baseline ]]; then
    prepare_run_owned_websocket_client "$cert_root" || return 1
  fi
}

# Issue a zero-key observation only after the wrappers dispose the entire fixture.
# A Redis restart with retained PostgreSQL is not a fresh observation boundary.
issue_fresh_pre_v1_redis_owner_probe() (
  [[ "${FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED:-false}" == true ]] || return 0
  _firemud_smoke_require_claim || return 1
  _firemud_smoke_validate_down_arguments "$@" || return 1
  local expected="$FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED/$FIREMUD_SMOKE_PROJECT_KEY.grpc-mtls.pre-v1-signer"
  local directory="$expected/redis-owner-process" status=0
  local -a compose=(docker compose --project-name "$FIREMUD_SMOKE_EXPECTED_PROJECT" "$@")
  if [[ "${FIREMUD_PRE_V1_SIGNER_FIXTURES:-}" != "$expected" || -L "$expected" ||
        ! -O "$expected" || -L "$directory" || ! -d "$directory" || ! -O "$directory" ||
        "$(stat -c '%a' -- "$directory")" != 755 ||
        ! "$FIREMUD_SMOKE_RUN_ID" =~ ^[a-z0-9][a-z0-9-]{0,127}$ ]]; then
    echo "Redis owner probe fixtures do not match the claimed run." >&2
    return 1
  fi
  _firemud_smoke_resource_status "$FIREMUD_SMOKE_EXPECTED_PROJECT" || status=$?
  if ((status != 1)); then
    echo "Redis owner probe installation requires an empty claimed Compose project." >&2
    return 1
  fi

  local receipt="$directory/process-probe.json" temporary container started current
  local native_id nonce script sha readback
  if [[ -e "$receipt" || -L "$receipt" ]]; then
    if [[ -L "$receipt" || ! -f "$receipt" || ! -O "$receipt" ]]; then
      echo "The prior Redis owner probe receipt is invalid." >&2
      return 1
    fi
    unlink -- "$receipt" || return 1
  fi
  "${compose[@]}" up -d --wait --wait-timeout 90 redis-coord || return 1
  container="$("${compose[@]}" ps --quiet redis-coord)" || return 1
  [[ "$container" =~ ^[a-f0-9]{64}$ ]] || return 1
  started="$(docker inspect --format '{{.State.Running}} {{.State.StartedAt}}' "$container")" || return 1
  [[ "$started" == true\ * ]] || return 1
  native_id="$(_read_pre_v1_native_redis_run_id "$container")" || return 1

  nonce="$(openssl rand -hex 48)" || return 1
  [[ "$nonce" =~ ^[a-f0-9]{96}$ ]] || return 1
  printf -v script "return '%s' -- firemud-compose-owner-probe %s\n" "$native_id" "$nonce"
  sha="$(printf '%s' "$script" | sha1sum)" || return 1
  sha="${sha%% *}"
  readback="$(printf '%s' "$script" |
    docker exec -i "$container" redis-cli -h 127.0.0.1 --raw -x SCRIPT LOAD)" || return 1
  if [[ ! "$sha" =~ ^[a-f0-9]{40}$ || "$readback" != "$sha" ]]; then
    echo "Redis owner probe script digest readback did not match." >&2
    return 1
  fi

  current="$(_read_pre_v1_native_redis_run_id "$container")" || return 1
  if [[ "$current" != "$native_id" ]]; then
    echo "Coordination Redis changed while loading the owner probe." >&2
    return 1
  fi

  # Use the existing synthetic Game Session ACL user for exact execution readback.
  # Pass its fixture password on stdin so Redis CLI and Docker argv omit it.
  readback="$(printf '%s\n' pre-v1-game-session-coordination |
    docker exec -i "$container" sh -ec '
      IFS= read -r REDISCLI_AUTH
      export REDISCLI_AUTH
      exec redis-cli -h 127.0.0.1 --user gamesession_coord_app --raw EVALSHA "$1" 0
    ' sh "$sha")" || return 1
  current="$(_read_pre_v1_native_redis_run_id "$container")" || return 1
  if [[ "$readback" != "$native_id" || "$current" != "$native_id" ||
        "$(docker inspect --format '{{.State.Running}} {{.State.StartedAt}}' "$container")" != "$started" ||
        "$("${compose[@]}" ps --quiet redis-coord)" != "$container" ]]; then
    echo "Redis owner probe did not read back from the same Coordination process." >&2
    return 1
  fi

  temporary="$(mktemp "$directory/.process-probe.XXXXXX")" || return 1
  trap 'rm -f -- "$temporary"' EXIT
  printf '{"schema":"firemud.redis-owner-process-probe/v1","runId":"%s","redisRunId":"%s","scriptSha1":"%s"}\n' \
    "$FIREMUD_SMOKE_RUN_ID" "$native_id" "$sha" >"$temporary" &&
    chmod 444 -- "$temporary" && ln -T -- "$temporary" "$receipt"
)

_read_pre_v1_native_redis_run_id() {
  local raw run_id
  raw="$(docker exec "$1" redis-cli -h 127.0.0.1 --raw INFO server)" || return 1
  run_id="$(printf '%s\n' "$raw" | awk '
    /^run_id:/ { sub(/\r$/, ""); value = substr($0, 8); count++ }
    END { if (count == 1) print value }
  ')"
  if [[ ! "$run_id" =~ ^[a-f0-9]{40}$ ]]; then
    echo "Coordination Redis native run_id readback was unavailable or malformed." >&2
    return 1
  fi
  printf '%s\n' "$run_id"
}

_configure_pre_v1_fixture_issuer_selector() {
  local component framed="" tag
  unset FIREMUD_PRE_V1_FIXTURE_ISSUER_SELECTOR
  if [[ "${FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED:-false}" != true ]]; then
    return 0
  fi
  # The pre-v1 issuer store uses layout 1 and one partition for Account's canonical issuer.
  for component in issuer-layout-tag/v1 1 firemud-account-service 0; do
    framed+="${#component}:$component"
  done
  tag="$(printf '%s' "$framed" | sha256sum)" || return 1
  tag="${tag%% *}"
  FIREMUD_PRE_V1_FIXTURE_ISSUER_SELECTOR="(resetkeys resetchannels -@all ~session:game:index:issuer:{il-v1-$tag}:firemud-account-service:0 +evalsha +type +pttl +hlen +hgetall +hset)"
  export FIREMUD_PRE_V1_FIXTURE_ISSUER_SELECTOR
}

# Only an explicit, verified baseline fixture can use the dedicated WebSocket client.
# Ordinary smoke stays on its established transport while admission is held.
# Never forward a caller-supplied fingerprint into a new or excluded stack.
configure_run_owned_websocket_client() {
  local cert_root="$1" mode="$2"
  unset FIREMUD_SMOKE_FIXTURE_WEBSOCKET_CERTIFICATE_SHA256
  if [[ "${FIREMUD_SMOKE_CANONICAL_TRANSPORT_FIXTURE_ENABLED:-false}" == true &&
        "${FIREMUD_SMOKE_ADMISSION_QUALIFICATION:-baseline}" == baseline &&
        "${FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED:-false}" == true &&
        -z "${FIREMUD_SMOKE_RUNTIME_DIGESTS:-}" ]]; then
    prepare_run_owned_websocket_client "$cert_root" "$mode"
  fi
}

prepare_run_owned_websocket_client() {
  local cert_root="$1" mode="${2:-create-or-verify}" directory stage cert key ca certificate_public_key private_public_key digest serial eku_output
  if [[ "$cert_root" != "$FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED/$FIREMUD_SMOKE_PROJECT_KEY.grpc-mtls" ]]; then
    echo "WebSocket fixture certificate root does not match the claimed project." >&2
    return 1
  fi
  directory="$cert_root/websocket-client"
  ca="$cert_root/authority/ca.crt"
  if ! openssl verify -trusted "$ca" -purpose sslserver \
      -verify_hostname game-session-service "$cert_root/workloads/game-session-service/client.crt" >/dev/null; then
    echo "Run-owned Game Session certificate cannot serve fixture WSS as game-session-service; use a fresh claimed project." >&2
    return 1
  fi
  case "$mode" in
    create-or-verify|reuse-only) ;;
    *) return 1 ;;
  esac
  if [[ ! -e "$directory" && ! -L "$directory" ]]; then
    if [[ "$mode" == reuse-only ]]; then
      echo "Restart requires the matching retained WebSocket fixture client." >&2
      return 1
    fi
    serial="$(openssl rand -hex 16)" || return 1
    stage="$(mktemp -d "$cert_root/.websocket-client.XXXXXX")" || return 1
    (
      umask 077
      trap 'rm -rf -- "$stage"' EXIT
      openssl req -new -newkey rsa:2048 -nodes -keyout "$stage/client.key" \
        -out "$stage/client.csr" -subj /CN=firemud-run-owned-websocket-client >/dev/null 2>&1 &&
        openssl x509 -req -in "$stage/client.csr" -CA "$ca" -CAkey "$cert_root/authority/ca.key" \
          -out "$stage/client.crt" -days 2 -sha256 -set_serial "0x$serial" \
          -extfile /dev/stdin >/dev/null 2>&1 <<'EXT' &&
basicConstraints=critical,CA:false
keyUsage=critical,digitalSignature
extendedKeyUsage=clientAuth
EXT
      rm -- "$stage/client.csr" && mv -T -- "$stage" "$directory"
    ) || return 1
  fi
  cert="$directory/client.crt"
  key="$directory/client.key"
  if [[ -L "$directory" || ! -d "$directory" ||
      "$(stat -Lc '%u %a' "$directory")" != "$(id -u) 700" ||
      -L "$cert" || ! -f "$cert" || -L "$key" || ! -f "$key" ||
      "$(stat -Lc '%u %a' "$key")" != "$(id -u) 600" ]]; then
    echo "The claimed WebSocket fixture client files are unavailable." >&2
    return 1
  fi
  eku_output="$(LC_ALL=C openssl x509 -in "$cert" -noout -ext extendedKeyUsage)" || return 1
  if [[ "$eku_output" != *$'\n'* ]] \
    || ! [[ "${eku_output#*$'\n'}" =~ ^[[:blank:]]*TLS\ Web\ Client\ Authentication[[:blank:]]*$ ]] \
    || ! openssl verify -purpose sslclient -trusted "$ca" "$cert" >/dev/null; then
    echo "WebSocket fixture leaf is not a valid client certificate for the run CA." >&2
    return 1
  fi
  certificate_public_key="$(openssl x509 -in "$cert" -noout -pubkey)" || return 1
  if ! private_public_key="$(openssl pkey -in "$key" -passin pass: -pubout </dev/null 2>/dev/null)"; then
    echo "The claimed WebSocket fixture client key is unusable." >&2
    return 1
  fi
  [[ "$certificate_public_key" == "$private_public_key" ]] || return 1
  digest="$(openssl x509 -in "$cert" -outform DER | sha256sum)" || return 1
  digest="${digest%% *}"
  [[ "$digest" =~ ^[a-f0-9]{64}$ ]] || return 1
  FIREMUD_SMOKE_FIXTURE_WEBSOCKET_CERTIFICATE_SHA256="$digest"
  export FIREMUD_SMOKE_FIXTURE_WEBSOCKET_CERTIFICATE_SHA256
}
