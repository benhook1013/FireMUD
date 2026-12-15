#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"

# Check lexical ancestors before mkdir/OpenSSL can follow a retained link.
require_safe_directory_path() {
  local path="$1"
  [[ "$path" == /* ]] || path="$PWD/$path"
  while [[ "$path" != / && "$path" == */ ]]; do path="${path%/}"; done
  while :; do
    if [[ -L "$path" || ( -e "$path" && ! -d "$path" ) ]]; then
      echo "Certificate directory and ancestors must be real directories: $path" >&2
      return 1
    fi
    [[ "$path" != / ]] || break
    path="$(dirname -- "$path")"
  done
}

require_safe_file_path() {
  local path="$1"
  [[ "$path" == /* ]] || path="$PWD/$path"
  require_safe_directory_path "$(dirname -- "$path")" || return 1
  if [[ -L "$path" || ( -e "$path" && ( ! -f "$path" || -z "$(find "$path" -prune -type f -links 1 -print)" ) ) ]]; then
    echo "Certificate paths must be regular files without symlinks or hardlinks: $path" >&2
    return 1
  fi
}

certificate_matches_key() {
  local cert_public key_public
  cert_public="$(openssl x509 -in "$1" -pubkey -noout | openssl pkey -pubin -outform DER | sha256sum)" || return 1
  key_public="$(openssl pkey -in "$2" -passin pass: -pubout -outform DER | sha256sum)" || return 1
  [[ "$cert_public" == "$key_public" ]]
}

if [[ "${1:-}" == "--workload" ]]; then
  umask 077
  if [[ $# -lt 7 || $# -gt 8 ]]; then
    echo "usage: $0 --workload <ca.crt> <ca.key> <output.crt> <output.key> <runtime-namespace> <workload> [smoke-wss-server|smoke-bridge-client]" >&2
    exit 1
  fi

  ca_cert="$2"
  ca_key="$3"
  output_cert="$4"
  output_key="$5"
  runtime_namespace="$6"
  workload="$7"
  # Preflight every input/output before creating directories or writing a key.
  for managed_file in "$ca_cert" "$ca_key" "$output_cert" "$output_key"; do
    require_safe_file_path "$managed_file"
  done
  for output_file in "$output_cert" "$output_key"; do
    if [[ -e "$output_file" ]]; then
      echo "Refusing to overwrite retained workload output: $output_file" >&2
      exit 1
    fi
  done
  certificate_matches_key "$ca_cert" "$ca_key" || {
    echo "Invalid workload certificate authority or mismatched key." >&2
    exit 1
  }
  openssl verify -check_ss_sig -CAfile "$ca_cert" "$ca_cert" >/dev/null 2>&1 || {
    echo "Invalid or expired workload certificate authority; refusing to sign workload certificate." >&2
    exit 1
  }
  for required_file in "$ca_cert" "$ca_key"; do
    [[ -f "$required_file" ]] || {
      echo "missing certificate authority file: $required_file" >&2
      exit 1
    }
  done
  [[ "$runtime_namespace" =~ ^[a-z0-9]([-a-z0-9]*[a-z0-9])?$ ]] || {
    echo "invalid runtime namespace for workload certificate: $runtime_namespace" >&2
    exit 1
  }
  case "$workload" in
    account-service|spring-cloud-gateway|automation-scripting-service|entity-management-service|game-design-service|game-logic-service|game-session-service|logging-admin-service|social-groups-service|tcp-proxy-service|world-management-service)
      ;;
    *)
      echo "unsupported gRPC workload identity: $workload" >&2
      exit 1
      ;;
  esac

  local_purpose="${8-grpc}"
  case "$local_purpose:$runtime_namespace:$workload" in
    "grpc:$runtime_namespace:$workload") workload_eku="serverAuth,clientAuth" ;;
    smoke-wss-server:dev:spring-cloud-gateway) workload_eku="serverAuth" ;;
    smoke-bridge-client:dev:spring-cloud-gateway|smoke-bridge-client:dev:tcp-proxy-service) workload_eku="clientAuth" ;;
    *)
      echo "Unsupported local smoke workload certificate purpose." >&2
      exit 1
      ;;
  esac

  mkdir -p "$(dirname "$output_cert")" "$(dirname "$output_key")"
  workload_config="$(mktemp)"
  workload_request="$(mktemp)"
  workload_serial="$(mktemp)"
  trap 'rm -f "$workload_config" "$workload_request" "$workload_serial"' EXIT
  # OpenSSL versions differ on whether an empty -CAserial file can seed a new
  # certificate. Initialize a unique serial explicitly before signing.
  openssl rand -hex 16 >"$workload_serial"
  cat >"$workload_config" <<EOF
[req]
distinguished_name = req_distinguished_name
req_extensions = v3_req
prompt = no

[req_distinguished_name]
CN = firemud-grpc-${workload}

[v3_req]
basicConstraints = critical,CA:false
keyUsage = critical,digitalSignature,keyEncipherment
extendedKeyUsage = ${workload_eku}
subjectAltName = @alt_names

[alt_names]
URI.1 = spiffe://firemud/ns/${runtime_namespace}/sa/${workload}
DNS.1 = ${workload}
DNS.2 = ${workload}.${runtime_namespace}
DNS.3 = ${workload}.${runtime_namespace}.svc
DNS.4 = ${workload}.${runtime_namespace}.svc.cluster.local
EOF
  if [[ "$workload" == "spring-cloud-gateway" ]]; then
    printf 'DNS.5 = gateway\n' >>"$workload_config"
  fi
  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$output_key" \
    >/dev/null 2>&1
  openssl req -new -key "$output_key" -config "$workload_config" -out "$workload_request"
  openssl x509 -req -in "$workload_request" -CA "$ca_cert" -CAkey "$ca_key" \
    -CAserial "$workload_serial" -out "$output_cert" -days 365 -sha256 \
    -extensions v3_req -extfile "$workload_config" >/dev/null || {
    echo "failed to sign gRPC workload identity certificate: $workload" >&2
    exit 1
  }
  chmod 644 "$output_cert"
  chmod 600 "$output_key"
  exit 0
fi

# Generate self-signed CA and a shared mTLS certificate for local dev and preview.
TARGET="${1:-}"
if [ -n "$TARGET" ]; then
  CERT_DIR="$TARGET"
else
  CERT_DIR="${CERT_DIR:-$SCRIPT_DIR}"
fi

required_files=(ca.crt ca.key server.crt server.key client.crt client.key dev-ca.pem dev-cert.pem dev-key.pem)
managed_files=("${required_files[@]}" ca.srl server.csr dev-cert.cnf)
require_safe_directory_path "$CERT_DIR"
retained=0
for filename in "${managed_files[@]}"; do
  require_safe_file_path "$CERT_DIR/$filename"
  if [[ -e "$CERT_DIR/$filename" ]]; then
    retained=1
  fi
done

if ((retained)); then
  for filename in "${required_files[@]}"; do
    if [[ ! -f "$CERT_DIR/$filename" ]]; then
      echo "Incomplete retained development certificate bundle; refusing to replace material: $CERT_DIR" >&2
      echo "Only for disposable generated local material (for example interrupted generation), explicitly clean and retry:" >&2
      printf '  bash %q %q\n' "$SCRIPT_DIR/clean-dev-certs.sh" "$CERT_DIR" >&2
      echo "Preserve externally managed material; select a fresh dedicated directory instead." >&2
      exit 1
    fi
  done
  # Validate without changing retained bytes, modes, or directory permissions.
  valid=1
  certificate_matches_key "$CERT_DIR/ca.crt" "$CERT_DIR/ca.key" || valid=0
  openssl verify -check_ss_sig -CAfile "$CERT_DIR/ca.crt" "$CERT_DIR/ca.crt" >/dev/null 2>&1 || valid=0
  cmp -s "$CERT_DIR/ca.crt" "$CERT_DIR/dev-ca.pem" || valid=0
  for name in server client dev; do
    if [[ "$name" == dev ]]; then
      certificate="$CERT_DIR/dev-cert.pem"
      private_key="$CERT_DIR/dev-key.pem"
    else
      certificate="$CERT_DIR/$name.crt"
      private_key="$CERT_DIR/$name.key"
    fi
    certificate_matches_key "$certificate" "$private_key" || valid=0
    openssl verify -CAfile "$CERT_DIR/ca.crt" "$certificate" >/dev/null 2>&1 || valid=0
  done
  if (( ! valid )); then
    echo "Invalid retained development certificate bundle; refusing to replace material: $CERT_DIR" >&2
    echo "Only for disposable generated local material (for example expired), explicitly clean and retry:" >&2
    printf '  bash %q %q\n' "$SCRIPT_DIR/clean-dev-certs.sh" "$CERT_DIR" >&2
    echo "Preserve externally managed material; select a fresh dedicated directory instead." >&2
    exit 1
  fi
  echo "Dev certificates already exist in $CERT_DIR"
  exit 0
fi

mkdir -p "$CERT_DIR"

# CA
openssl genrsa -out "$CERT_DIR/ca.key" 2048
openssl req -x509 -new -nodes -key "$CERT_DIR/ca.key" -sha256 -days 365 \
  -subj "/CN=FireMUD-CA" -out "$CERT_DIR/ca.crt"

# Shared mTLS certificate. It is used by both gRPC servers and gRPC clients in
# preview/local environments, so it must be valid for localhost and the in-cluster
# service DNS names clients dial.
cat >"$CERT_DIR/dev-cert.cnf" <<'EOF'
[req]
distinguished_name = req_distinguished_name
req_extensions = v3_req
prompt = no

[req_distinguished_name]
CN = firemud-grpc

[v3_req]
subjectAltName = @alt_names
extendedKeyUsage = serverAuth, clientAuth
keyUsage = digitalSignature, keyEncipherment

[alt_names]
DNS.1 = localhost
DNS.2 = account-service
DNS.3 = automation-scripting-service
DNS.4 = entity-management-service
DNS.5 = game-design-service
DNS.6 = game-logic-service
DNS.7 = game-session-service
DNS.8 = logging-admin-service
DNS.9 = social-groups-service
DNS.10 = spring-cloud-gateway
DNS.11 = tcp-proxy-service
DNS.12 = world-management-service
IP.1 = 127.0.0.1
EOF

openssl genrsa -out "$CERT_DIR/server.key" 2048
openssl req -new -key "$CERT_DIR/server.key" -config "$CERT_DIR/dev-cert.cnf" \
  -out "$CERT_DIR/server.csr"
openssl x509 -req -in "$CERT_DIR/server.csr" -CA "$CERT_DIR/ca.crt" -CAkey "$CERT_DIR/ca.key" \
  -CAcreateserial -out "$CERT_DIR/server.crt" -days 365 -sha256 \
  -extensions v3_req -extfile "$CERT_DIR/dev-cert.cnf"

# Keep the historical file names that local scripts and preview secret generation
# already consume. The shared certificate is valid for both client and server use.
cp "$CERT_DIR/server.crt" "$CERT_DIR/client.crt"
cp "$CERT_DIR/server.key" "$CERT_DIR/client.key"

cp "$CERT_DIR/ca.crt" "$CERT_DIR/dev-ca.pem"
cp "$CERT_DIR/client.crt" "$CERT_DIR/dev-cert.pem"
cp "$CERT_DIR/client.key" "$CERT_DIR/dev-key.pem"

rm -f -- "$CERT_DIR/server.csr" "$CERT_DIR/ca.srl"
rm -f "$CERT_DIR/dev-cert.cnf"

# Containers run as a non-root application user in CI and local Docker.
# Make the generated development certificates world-readable so bind mounts
# remain readable inside the container regardless of host UID/GID.
chmod 755 "$CERT_DIR"
for filename in "${required_files[@]}"; do
  chmod 644 "$CERT_DIR/$filename"
done

echo "Certificates generated in $(cd "$CERT_DIR" && pwd)"
