#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
CERT_DIR="${1:-${CERT_DIR:-$SCRIPT_DIR}}"
GENERATOR="$SCRIPT_DIR/generate-dev-certs.sh"
COMPOSE_MTLS_STAGE_ROOT=""
COMPOSE_MTLS_STAGE_DIR=""
COMPOSE_MTLS_LEAF_STAGE_DIR=""

cleanup_compose_mtls_stage() {
  if [[ -n "$COMPOSE_MTLS_STAGE_DIR" && "$COMPOSE_MTLS_STAGE_DIR" == "$COMPOSE_MTLS_STAGE_ROOT"/.workloads.* && -d "$COMPOSE_MTLS_STAGE_DIR" && ! -L "$COMPOSE_MTLS_STAGE_DIR" ]]; then
    rm -rf -- "$COMPOSE_MTLS_STAGE_DIR"
  fi
  if [[ -n "$COMPOSE_MTLS_LEAF_STAGE_DIR" && "$COMPOSE_MTLS_LEAF_STAGE_DIR" == "$COMPOSE_MTLS_STAGE_ROOT"/.world-management-service-leaf.* && -d "$COMPOSE_MTLS_LEAF_STAGE_DIR" && ! -L "$COMPOSE_MTLS_LEAF_STAGE_DIR" ]]; then
    rm -rf -- "$COMPOSE_MTLS_LEAF_STAGE_DIR"
  fi
}

compose_certificate_matches_private_key() {
  local certificate="$1" private_key="$2" certificate_public_key private_key_public_key
  certificate_public_key="$(openssl x509 -in "$certificate" -pubkey -noout | openssl pkey -pubin -outform DER | sha256sum | awk '{print $1}')" || return 1
  private_key_public_key="$(openssl pkey -in "$private_key" -passin pass: -pubout -outform DER | sha256sum | awk '{print $1}')" || return 1
  [[ "$certificate_public_key" == "$private_key_public_key" ]]
}

# Read the verified leaf's typed SAN bytes rather than searching OpenSSL's
# comma-formatted display text. Other GeneralNames (e.g. DNS aliases) do not
# establish a workload's service identity.
compose_workload_has_exact_uri_san() {
  openssl x509 -in "$1" -outform DER | python3 -c '
import sys


def fields(data):
    while data:
        if len(data) < 2 or data[0] & 31 == 31:
            raise ValueError
        tag, size = data[:2]
        start = 2
        if size & 128:
            width = size & 127
            if not 1 <= width <= 3 or len(data) < start + width:
                raise ValueError
            size = int.from_bytes(data[start:start + width], "big")
            start += width
        end = start + size
        if end > len(data):
            raise ValueError
        yield tag, data[start:end]
        data = data[end:]


try:
    der = memoryview(sys.stdin.buffer.read(65537))
    if len(der) > 65536:
        raise ValueError
    (certificate_tag, certificate), = fields(der)
    (tbs_tag, tbs), _, _ = fields(certificate)
    if (certificate_tag, tbs_tag) != (0x30, 0x30):
        raise ValueError
    extensions, = (body for tag, body in fields(tbs) if tag == 0xA3)
    (extension_tag, extension_sequence), = fields(extensions)
    if extension_tag != 0x30:
        raise ValueError
    # 2.5.29.17 is subjectAltName; [6] is the URI GeneralName.
    san, = (
        extension
        for tag, body in fields(extension_sequence)
        if tag == 0x30
        and (extension := list(fields(body)))
        and extension[0] == (0x06, b"\x55\x1d\x11")
    )
    if [tag for tag, _ in san] not in ([0x06, 0x04], [0x06, 0x01, 0x04]):
        raise ValueError
    (san_tag, names), = fields(san[-1][1])
    uris = [uri for tag, uri in fields(names) if tag == 0x86]
    valid = san_tag == 0x30 and uris == [sys.argv[1].encode("ascii")]
except ValueError:
    valid = False
sys.exit(0 if valid else 1)
' "$2"
}

compose_validate_transport_leaf() {
  local authority="$1" directory="$2" role="$3" expected_service="$4" purpose="$5" wrong_purpose="$6"
  local peer_grpc_key="$7"
  local certificate="$directory/$role.crt" key="$directory/$role.key"
  local -a verify_hostname=()
  if [[ "$purpose" == sslserver ]]; then
    verify_hostname=(-verify_hostname gateway)
  fi
  compose_certificate_matches_private_key "$certificate" "$key" \
    && ! compose_certificate_matches_private_key "$certificate" "$directory/client.key" \
    && ! compose_certificate_matches_private_key "$certificate" "$peer_grpc_key" \
    && compose_workload_has_exact_uri_san "$certificate" "spiffe://firemud/ns/dev/sa/$expected_service" \
    && openssl verify -trusted "$authority" -purpose "$purpose" "${verify_hostname[@]}" "$certificate" >/dev/null \
    && ! openssl verify -trusted "$authority" -purpose "$wrong_purpose" "$certificate" >/dev/null 2>&1
}

migrate_legacy_world_management_leaf() {
  local requested_root="$1" authority_dir="$2" service_dir="$3"
  local staged_certificate staged_private_key san_output

  # The only upgradeable shape is the original generic authority/client pair,
  # copied byte-for-byte into the WMS fixture and still using the same CA.
  if ! cmp -s "$service_dir/client.crt" "$authority_dir/client.crt" \
    || ! cmp -s "$service_dir/client.key" "$authority_dir/client.key" \
    || ! cmp -s "$service_dir/ca.crt" "$authority_dir/ca.crt" \
    || ! compose_certificate_matches_private_key "$service_dir/client.crt" "$service_dir/client.key"; then
    return 1
  fi

  COMPOSE_MTLS_STAGE_ROOT="$requested_root"
  COMPOSE_MTLS_LEAF_STAGE_DIR="$(mktemp -d "$requested_root/.world-management-service-leaf.XXXXXX")" || return 1
  chmod 700 "$COMPOSE_MTLS_LEAF_STAGE_DIR" || return 1
  staged_certificate="$COMPOSE_MTLS_LEAF_STAGE_DIR/client.crt"
  staged_private_key="$COMPOSE_MTLS_LEAF_STAGE_DIR/client.key"
  "$GENERATOR" --workload \
    "$authority_dir/ca.crt" "$authority_dir/ca.key" \
    "$staged_certificate" "$staged_private_key" dev world-management-service || return 1
  chmod 444 "$staged_certificate" "$staged_private_key" || return 1

  # -trusted uses only the supplied anchors, unlike -CAfile.
  openssl verify -trusted "$authority_dir/ca.crt" "$staged_certificate" >/dev/null || return 1
  san_output="$(openssl x509 -in "$staged_certificate" -noout -ext subjectAltName)" || return 1
  if [[ "$san_output" != *"URI:spiffe://firemud/ns/dev/sa/world-management-service"* ]] \
    || ! compose_certificate_matches_private_key "$staged_certificate" "$staged_private_key"; then
    echo "Generated Compose mTLS WMS leaf failed identity or key validation." >&2
    return 1
  fi

  # Both validated files are staged on the fixture filesystem; each rename
  # atomically replaces only the corresponding WMS leaf file.
  mv -fT -- "$staged_certificate" "$service_dir/client.crt" || return 1
  mv -fT -- "$staged_private_key" "$service_dir/client.key" || return 1
  openssl verify -trusted "$service_dir/ca.crt" "$service_dir/client.crt" >/dev/null || return 1
  compose_certificate_matches_private_key "$service_dir/client.crt" "$service_dir/client.key" || return 1
}

ensure_compose_mtls_certs() {
  local requested_root="$1" mode="$2"
  local ownership_helper="$SCRIPT_DIR/../smoke/run-owned-compose.sh"
  # The smoke wrappers claim/require the project before invoking this mode.
  # Re-derive the run-owned location here so an arbitrary host path cannot be
  # mounted into a Compose application container.
  # shellcheck disable=SC1090,SC1091 # The ownership helper is resolved relative to this script at runtime.
  source "$ownership_helper"
  _firemud_smoke_prepare "$mode" || return 1

  local expected_root="$FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED/$FIREMUD_SMOKE_PROJECT_KEY.grpc-mtls"
  if [[ "$requested_root" != "$expected_root" || "$requested_root" != /* ]]; then
    echo "Compose mTLS certificates must use this run-owned project's fixture root." >&2
    return 1
  fi

  local owner_id authority_dir workloads_dir service
  owner_id="$(id -u)"
  if [[ ! -d "$FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED" || -L "$FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED" ]]; then
    echo "run-owned smoke ownership directory is unavailable." >&2
    return 1
  fi
  if [[ ! -e "$requested_root" ]]; then
    [[ "$mode" != reuse-only ]] || { echo "Retained Compose mTLS root is missing." >&2; return 1; }
    mkdir -m 700 -- "$requested_root"
  fi
  if [[ -L "$requested_root" || ! -d "$requested_root" || "$(stat -Lc '%u %a %F' "$requested_root")" != "$owner_id 700 directory" ]]; then
    echo "Compose mTLS fixture root must be an owner-only (0700) directory owned by this user." >&2
    return 1
  fi

  workloads_dir="$requested_root/workloads"
  if [[ -L "$workloads_dir" || ( -e "$workloads_dir" && ! -d "$workloads_dir" ) ]]; then
    echo "Compose mTLS workloads path must be a real directory." >&2
    return 1
  fi
  authority_dir="$requested_root/authority"
  if [[ ! -e "$authority_dir" ]]; then
    if [[ "$mode" == reuse-only || -e "$workloads_dir" ]]; then
      echo "Retained Compose mTLS authority is missing." >&2
      echo "Start a new claimed smoke run to generate a fresh certificate fixture." >&2
      return 1
    fi
    mkdir -m 700 -- "$authority_dir"
  fi
  if [[ -L "$authority_dir" || ! -d "$authority_dir" ]]; then
    echo "Compose mTLS authority path must be a real directory." >&2
    return 1
  fi
  if [[ "$(stat -Lc '%u %a %F' "$authority_dir")" != "$owner_id 700 directory" ]]; then
    echo "Compose mTLS authority fixture must be an owner-only (0700) directory." >&2
    return 1
  fi
  if [[ ! -f "$authority_dir/ca.crt" || ! -f "$authority_dir/ca.key" || ! -f "$authority_dir/client.crt" || ! -f "$authority_dir/client.key" ]]; then
    if [[ "$mode" == reuse-only || -e "$workloads_dir" || -n "$(find "$authority_dir" -mindepth 1 -maxdepth 1 -print -quit)" ]]; then
      echo "Compose mTLS authority fixture is incomplete; refusing to replace existing material." >&2
      return 1
    fi
    (umask 077; "$GENERATOR" "$authority_dir") || return 1
    # The general-purpose generator makes its output directory traversable.
    # Restore this run-owned authority's private mode before reuse can see it.
    chmod 700 -- "$authority_dir" || return 1
    chmod 600 -- "$authority_dir/ca.key" "$authority_dir/client.key" || return 1
    chmod 644 -- "$authority_dir/ca.crt" "$authority_dir/client.crt" || return 1
  fi
  local authority_file
  for authority_file in ca.crt ca.key client.crt client.key; do
    if [[ -L "$authority_dir/$authority_file" || ! -f "$authority_dir/$authority_file" ]]; then
      echo "Compose mTLS authority fixture is missing a regular $authority_file file." >&2
      return 1
    fi
  done
  for authority_file in ca.key client.key; do
    if [[ "$(stat -Lc '%u %a' "$authority_dir/$authority_file")" != "$owner_id 600" ]]; then
      echo "Retained Compose mTLS authority/$authority_file must already be owned by the invoking user and have mode 0600." >&2
      echo "Start a new claimed smoke run to generate a fresh certificate fixture." >&2
      return 1
    fi
  done
  if ! compose_certificate_matches_private_key "$authority_dir/ca.crt" "$authority_dir/ca.key" 2>/dev/null; then
    echo "Compose mTLS authority certificate and private key do not match or could not be read." >&2
    echo "Start a new claimed smoke run to generate a fresh certificate fixture." >&2
    return 1
  fi
  openssl verify -trusted "$authority_dir/ca.crt" "$authority_dir/client.crt" >/dev/null

  local -a services=(
    account-service gateway automation-scripting-service entity-management-service
    game-design-service game-logic-service game-session-service logging-admin-service
    social-groups-service tcp-proxy-service world-management-service
  )
  local validate_workloads=0
  if [[ -e "$workloads_dir" || -L "$workloads_dir" ]]; then
    validate_workloads=1
    if [[ -L "$workloads_dir" || ! -d "$workloads_dir" ]]; then
      echo "Compose mTLS workloads path must be a real directory." >&2
      return 1
    fi
  else
    [[ "$mode" != reuse-only ]] || { echo "Retained Compose mTLS workloads are missing." >&2; return 1; }
    COMPOSE_MTLS_STAGE_ROOT="$requested_root"
    COMPOSE_MTLS_STAGE_DIR="$(mktemp -d "$requested_root/.workloads.XXXXXX")"
    chmod 700 "$COMPOSE_MTLS_STAGE_DIR"
    for service in "${services[@]}"; do
      local service_dir="$COMPOSE_MTLS_STAGE_DIR/$service"
      mkdir -m 755 -- "$service_dir"
      if [[ "$service" == account-service || "$service" == game-session-service || "$service" == entity-management-service || "$service" == world-management-service || "$service" == game-design-service || "$service" == game-logic-service || "$service" == tcp-proxy-service ]]; then
        "$GENERATOR" --workload \
          "$authority_dir/ca.crt" "$authority_dir/ca.key" \
          "$service_dir/client.crt" "$service_dir/client.key" dev "$service"
      elif [[ "$service" == gateway ]]; then
        # The authenticated Game Session gameplay listener admits only the Gateway identity.
        "$GENERATOR" --workload \
          "$authority_dir/ca.crt" "$authority_dir/ca.key" \
          "$service_dir/client.crt" "$service_dir/client.key" dev spring-cloud-gateway
      else
        cp -- "$authority_dir/client.crt" "$service_dir/client.crt"
        cp -- "$authority_dir/client.key" "$service_dir/client.key"
      fi
      if [[ "$service" == gateway ]]; then
        "$GENERATOR" --workload "$authority_dir/ca.crt" "$authority_dir/ca.key" \
          "$service_dir/websocket-server.crt" "$service_dir/websocket-server.key" dev spring-cloud-gateway smoke-wss-server
        "$GENERATOR" --workload "$authority_dir/ca.crt" "$authority_dir/ca.key" \
          "$service_dir/bridge-client.crt" "$service_dir/bridge-client.key" dev spring-cloud-gateway smoke-bridge-client
      elif [[ "$service" == tcp-proxy-service ]]; then
        "$GENERATOR" --workload "$authority_dir/ca.crt" "$authority_dir/ca.key" \
          "$service_dir/bridge-client.crt" "$service_dir/bridge-client.key" dev tcp-proxy-service smoke-bridge-client
      fi
      cp -- "$authority_dir/ca.crt" "$service_dir/ca.crt"
      chmod 444 "$service_dir"/*.crt "$service_dir"/*.key
    done
    chmod 755 "$COMPOSE_MTLS_STAGE_DIR"
    mv -- "$COMPOSE_MTLS_STAGE_DIR" "$workloads_dir"
    COMPOSE_MTLS_STAGE_DIR=""
    validate_workloads=1
  fi

  if ((validate_workloads)); then
    local identity_recovery="Start a new claimed smoke run to generate a fresh certificate fixture."
    if [[ -L "$workloads_dir" ]]; then
      echo "Compose mTLS workloads path must be a real directory." >&2
      return 1
    fi
    if [[ "$(stat -Lc '%u %a %F' "$workloads_dir")" != "$owner_id 755 directory" ]]; then
      echo "Compose mTLS workload fixture must be an owner-owned (0755) directory." >&2
      return 1
    fi
    for service in "${services[@]}"; do
      local service_dir="$workloads_dir/$service"
      if [[ -L "$service_dir" || ! -d "$service_dir" || "$(stat -Lc '%u %a %F' "$service_dir")" != "$owner_id 755 directory" ]]; then
        echo "Compose mTLS workload directory is missing or has unsafe permissions: $service" >&2
        return 1
      fi
      local found_count=0 file
      local -a expected_files=(client.crt client.key ca.crt)
      if [[ "$service" == gateway ]]; then
        expected_files+=(websocket-server.crt websocket-server.key bridge-client.crt bridge-client.key)
      elif [[ "$service" == tcp-proxy-service ]]; then
        expected_files+=(bridge-client.crt bridge-client.key)
      fi
      for file in "$service_dir"/* "$service_dir"/.[!.]* "$service_dir"/..?*; do
        [[ -e "$file" || -L "$file" ]] || continue
        found_count=$((found_count + 1))
        if [[ -L "$file" || ! -f "$file" || "$(stat -Lc '%u %a %F' "$file")" != "$owner_id 444 regular file" ]]; then
          echo "Compose mTLS workload files must be regular, read-only, container-readable files: $service" >&2
          return 1
        fi
      done
      for file in "${expected_files[@]}"; do
        if [[ ! -f "$service_dir/$file" ]]; then
          echo "Compose mTLS workload fixture is missing $service/$file." >&2
          echo "$identity_recovery" >&2
          return 1
        fi
      done
      if ((found_count != ${#expected_files[@]})); then
        echo "Compose mTLS workload fixture contains unexpected files: $service" >&2
        return 1
      fi
      if ! cmp -s "$authority_dir/ca.crt" "$service_dir/ca.crt" \
        || ! openssl verify -trusted "$authority_dir/ca.crt" "$service_dir/client.crt" >/dev/null; then
        echo "Compose mTLS workload does not match the claimed run CA: $service" >&2
        echo "$identity_recovery" >&2
        return 1
      fi
      if ! compose_certificate_matches_private_key "$service_dir/client.crt" "$service_dir/client.key"; then
        echo "Compose mTLS workload certificate and private key do not match: $service" >&2
        return 1
      fi
    done
    local found_service_count=0 entry
    for entry in "$workloads_dir"/*; do
      [[ -e "$entry" || -L "$entry" ]] || continue
      if [[ -L "$entry" || ! -d "$entry" ]]; then
        echo "Compose mTLS workload fixture contains an unexpected path." >&2
        return 1
      fi
      found_service_count=$((found_service_count + 1))
    done
    if ((found_service_count != ${#services[@]})); then
      echo "Compose mTLS workload fixture contains an unexpected service directory." >&2
      return 1
    fi
    if ! compose_workload_has_exact_uri_san "$workloads_dir/gateway/client.crt" \
      spiffe://firemud/ns/dev/sa/spring-cloud-gateway; then
      echo "Compose mTLS workload has the wrong SPIFFE identity: gateway" >&2
      echo "$identity_recovery" >&2
      return 1
    fi
    if ! openssl verify -trusted "$authority_dir/ca.crt" -purpose sslserver \
      -verify_hostname gateway "$workloads_dir/gateway/client.crt" >/dev/null; then
      echo "Compose mTLS workload has the wrong server certificate for hostname gateway." >&2
      echo "$identity_recovery" >&2
      return 1
    fi
    if ! compose_validate_transport_leaf "$authority_dir/ca.crt" "$workloads_dir/gateway" \
        websocket-server spring-cloud-gateway sslserver sslclient "$workloads_dir/tcp-proxy-service/client.key" \
      || ! compose_validate_transport_leaf "$authority_dir/ca.crt" "$workloads_dir/gateway" \
        bridge-client spring-cloud-gateway sslclient sslserver "$workloads_dir/tcp-proxy-service/client.key" \
      || ! compose_validate_transport_leaf "$authority_dir/ca.crt" "$workloads_dir/tcp-proxy-service" \
        bridge-client tcp-proxy-service sslclient sslserver "$workloads_dir/gateway/client.key" \
      || compose_certificate_matches_private_key "$workloads_dir/gateway/websocket-server.crt" \
        "$workloads_dir/gateway/bridge-client.key" \
      || compose_certificate_matches_private_key "$workloads_dir/gateway/bridge-client.crt" \
        "$workloads_dir/tcp-proxy-service/bridge-client.key" \
      || compose_certificate_matches_private_key "$workloads_dir/gateway/websocket-server.crt" \
        "$workloads_dir/tcp-proxy-service/bridge-client.key"; then
      echo "Compose mTLS transport leaves must match their distinct keys, claimed CA, and exact role." >&2
      echo "$identity_recovery" >&2
      return 1
    fi
    for service in tcp-proxy-service game-logic-service; do
      if ! compose_workload_has_exact_uri_san "$workloads_dir/$service/client.crt" \
        "spiffe://firemud/ns/dev/sa/$service"; then
        echo "Compose mTLS workload has the wrong SPIFFE identity: $service" >&2
        echo "$identity_recovery" >&2
        return 1
      fi
    done
    for service in gateway tcp-proxy-service; do
      local leaf="$workloads_dir/$service/client.crt" eku_output
      if ! eku_output="$(LC_ALL=C openssl x509 -in "$leaf" -noout -ext extendedKeyUsage)" \
        || ! grep -Eq '(^|,)[[:space:]]*TLS Web Client Authentication[[:space:]]*(,|$)' <<<"$eku_output" \
        || ! openssl verify -trusted "$authority_dir/ca.crt" -purpose sslclient "$leaf" >/dev/null; then
        echo "Compose mTLS workload has the wrong client certificate purpose: $service" >&2
        echo "$identity_recovery" >&2
        return 1
      fi
    done
    for service in account-service game-session-service entity-management-service world-management-service game-design-service; do
      local san_output
      san_output="$(openssl x509 -in "$workloads_dir/$service/client.crt" -noout -ext subjectAltName)"
      if [[ "$service" == game-design-service ]]; then
        local -a gds_uri_sans=()
        mapfile -t gds_uri_sans < <(printf '%s\n' "$san_output" \
          | tr ',' '\n' | awk '{sub(/^[[:space:]]+/, ""); if ($0 ~ /^URI:/) print}')
        if [[ "${#gds_uri_sans[@]}" -ne 1 \
          || "${gds_uri_sans[0]:-}" != URI:spiffe://firemud/ns/dev/sa/game-design-service ]]; then
          echo "Compose mTLS workload has the wrong SPIFFE identity: $service" >&2
          echo "$identity_recovery" >&2
          return 1
        fi
        continue
      fi
      if [[ "$san_output" != *"URI:spiffe://firemud/ns/dev/sa/$service"* ]]; then
        if [[ "$mode" == reuse-only || "$service" != world-management-service ]] \
          || ! migrate_legacy_world_management_leaf \
            "$requested_root" "$authority_dir" "$workloads_dir/$service"; then
          echo "Compose mTLS workload has the wrong SPIFFE identity: $service" >&2
          echo "$identity_recovery" >&2
          return 1
        fi
      fi
    done
  fi

  echo "Compose mTLS workload certificates are ready in $workloads_dir"
}

if [[ "${1:-}" == "--compose-mtls" ]]; then
  if [[ $# -lt 2 || $# -gt 3 || ( $# -eq 3 && "$3" != reuse-only ) ]]; then
    echo "usage: $0 --compose-mtls <run-owned-fixture-root> [reuse-only]" >&2
    exit 2
  fi
  trap cleanup_compose_mtls_stage EXIT
  ensure_compose_mtls_certs "$2" "${3:-create-or-verify}"
  exit $?
fi

# The generator owns complete-bundle validation and read-only retained reuse.
"$GENERATOR" "$CERT_DIR"
