#!/usr/bin/env bash
# Pre-v1 Compose-only smoke entrypoint for Account (not production qualification). Runs as root only long enough to
# install the stand-in protected bindings with the ownership Account's protected readers require,
# then drops to the firemud user for the ordinary service start. Owed before v1: real protected
# mounts delivered by the cluster.
set -euo pipefail

fixtures=/pre-v1-fixtures
install -d -o root -g root -m 0555 /etc/firemud /etc/firemud/account-jwt-api \
  /etc/firemud/account-jwt-materializer /etc/firemud/account-jwt-readiness
install -o root -g root -m 0444 "$fixtures/account-jwt-api/binding.json" \
  "$fixtures/account-jwt-api/serving-ca.pem" /etc/firemud/account-jwt-api/
# The validator inventory reader refuses a world-readable file.
install -o root -g firemud -m 0440 "$fixtures/account-jwt-api/validator-inventory.json" \
  /etc/firemud/account-jwt-api/validator-inventory.json
install -o root -g root -m 0444 "$fixtures/materializer-binding/binding.properties" \
  /etc/firemud/account-jwt-materializer/binding.properties
install -o root -g root -m 0444 "$fixtures/readiness-binding/binding.properties" \
  /etc/firemud/account-jwt-readiness/binding.properties

install -d -o root -g root -m 0755 /var/run/secrets/firemud
# Mirror a Kubernetes projected token: token -> ..pre-v1/token, all root-owned.
token_root=/var/run/secrets/firemud/account-jwt-api-token
install -d -o root -g firemud -m 0750 "$token_root" "$token_root/..pre-v1"
install -o root -g firemud -m 0440 "$fixtures/api-token/token" "$token_root/..pre-v1/token"
ln -sfn ..pre-v1/token "$token_root/token"

for keyring in request-digest response-envelope; do
  install -d -o root -g firemud -m 0750 "/var/run/secrets/firemud/$keyring"
  install -o root -g firemud -m 0440 "$fixtures/keyrings/$keyring/keyring" \
    "/var/run/secrets/firemud/$keyring/keyring"
done

# Use a dedicated numeric reader group shared with the Compose signer writer.
# Preserve firemud's existing supplementary groups; this group grants only
# read/search access to the fixture's read-only private slot volume.
signer_reader_gid="${FIREMUD_PRE_V1_SIGNER_READER_GID:?missing Compose signer reader group}"
if [[ ! "$signer_reader_gid" =~ ^[1-9][0-9]{0,8}$ ]]; then
  echo "Invalid Compose signer reader group." >&2
  exit 1
fi
if getent group "$signer_reader_gid" >/dev/null; then
  echo "The Compose signer reader group is already in use." >&2
  exit 1
else
  # Only getent's "key not found" status proves the group is not assigned.
  group_lookup_status=$?
  if (( group_lookup_status != 2 )); then
    echo "Could not check the Compose signer reader group." >&2
    exit 1
  fi
fi
firemud_groups=$(id -G firemud | tr ' ' ',')
exec setpriv --reuid=firemud --regid=firemud --groups="${firemud_groups},${signer_reader_gid}" \
  /usr/local/bin/start-service.sh "$@"
