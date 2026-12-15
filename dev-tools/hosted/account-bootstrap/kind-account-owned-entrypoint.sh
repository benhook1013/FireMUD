#!/bin/bash
# The isolated installation creates this run's immutable API trust after observing its Pods.
set -euo pipefail
export PATH=/usr/local/bin:/usr/bin:/bin

fixtures=/pre-v1-fixtures
trust_source="$fixtures/account-jwt-api"
trust_root=/etc/firemud/account-jwt-api
trust_files=(binding.json serving-ca.pem validator-inventory.json)

# Resolve one kubelet atomic-writer generation for all three files.
deadline=$((SECONDS + 900))
while :; do
  generation=$(readlink "$trust_source/..data") || generation=
  if [[ "$generation" =~ ^\.\.[a-zA-Z0-9._-]+$ ]]; then
    source="$trust_source/$generation"
    complete=true
    for name in "${trust_files[@]}"; do
      if [[ ! -f "$source/$name" || -L "$source/$name" || ! -s "$source/$name" ]]; then
        complete=false
        break
      fi
    done
    if "$complete"; then
      break
    fi
  fi
  if (( SECONDS >= deadline )); then
    echo 'Timed out waiting for run-owned Account API trust.' >&2
    exit 1
  fi
  sleep 1
done

install -d -o root -g root -m 0555 /etc/firemud "$trust_root" \
  /etc/firemud/account-jwt-materializer /etc/firemud/account-jwt-readiness
install -o root -g root -m 0444 "$source/binding.json" "$source/serving-ca.pem" "$trust_root/"
install -o root -g firemud -m 0440 "$source/validator-inventory.json" "$trust_root/validator-inventory.json"
[[ "$(readlink "$trust_source/..data")" == "$generation" ]]

install -o root -g root -m 0444 "$fixtures/materializer-binding/binding.properties" \
  /etc/firemud/account-jwt-materializer/binding.properties
install -o root -g root -m 0444 "$fixtures/readiness-binding/binding.properties" \
  /etc/firemud/account-jwt-readiness/binding.properties
for keyring in request-digest response-envelope; do
  target="/var/run/secrets/firemud/$keyring"
  install -d -o root -g firemud -m 0750 "$target"
  install -o root -g firemud -m 0440 "$fixtures/keyrings/$keyring/keyring" "$target/keyring"
done

exec setpriv --reuid=firemud --regid=firemud --init-groups /usr/local/bin/start-service.sh
