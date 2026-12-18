#!/bin/bash
# The isolated installation creates this run's immutable API trust after observing its Pods.
set -euo pipefail
export PATH=/opt/java/openjdk/bin:/usr/local/bin:/usr/bin:/bin

fixtures=/pre-v1-fixtures
trust_source="$fixtures/account-jwt-api"
trust_root=/etc/firemud/account-jwt-api
trust_files=(binding.json serving-ca.pem validator-inventory.json)

# The Account environment comes from the immutable authored fixture inputs.
# Validate that configured group against the node owner's read-only signer
# backing, and keep the image's ordinary supplementary groups.
signer_groups() {
  local signer_root=$1 signer_reader_gid lookup_status ordinary_groups
  signer_reader_gid="${FIREMUD_PRE_V1_SIGNER_READER_GID:?missing fixture signer reader group}"
  [[ "$signer_reader_gid" =~ ^[1-9][0-9]{0,8}$ ]] || return 1
  [[ -d "$signer_root" && ! -L "$signer_root" ]] || return 1
  [[ "$(stat -c '%g:%a' -- "$signer_root")" == "$signer_reader_gid:750" ]] || return 1
  if getent group "$signer_reader_gid" >/dev/null; then
    return 1
  else
    lookup_status=$?
    (( lookup_status == 2 )) || return 1
  fi
  ordinary_groups=$(id -G firemud) || return 1
  [[ "$ordinary_groups" =~ ^[0-9]+(\ [0-9]+)*$ ]] || return 1
  [[ " $ordinary_groups " != *" $signer_reader_gid "* ]] || return 1
  printf '%s,%s\n' "${ordinary_groups// /,}" "$signer_reader_gid"
}
groups=$(signer_groups /var/run/secrets/firemud/jwt) || {
  echo 'Account signer group does not match the isolated fixture backing.' >&2
  exit 1
}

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

# The kubelet token source is mounted read-only. Give Account its fixed root-owned
# reader path and follow the kubelet's generation rotation without exposing the token.
projected=/run/firemud-kube-token
protected=/var/run/secrets/firemud/account-jwt-api-token
install -d -o root -g firemud -m 0750 "$protected"

# Only the sole refresh loop owns these exact unpublished and predecessor generations.
pending_retirement=
pending_unpublished=
retire_bearer_generation() {
  local active generation="$1" allow_missing_link="$2"
  [[ -n "$generation" ]] || return 0
  [[ "$generation" =~ ^\.\.[a-zA-Z0-9._-]+$ ]] || return 1
  if active=$(readlink "$protected/token"); then
    [[ "$active" =~ ^\.\.[a-zA-Z0-9._-]+/token$ && "$active" != "$generation/token" ]] || return 1
  else
    [[ "$allow_missing_link" == true && ! -e "$protected/token" && ! -L "$protected/token" ]] || return 1
  fi
  [[ ! -L "$protected/$generation" ]] || return 1
  if [[ -d "$protected/$generation" ]]; then
    rm -f -- "$protected/$generation/token" || return 1
    rmdir -- "$protected/$generation" || return 1
  elif [[ -e "$protected/$generation" ]]; then
    return 1
  fi
}

retire_previous_bearer() {
  retire_bearer_generation "$pending_retirement" false || return 1
  pending_retirement=
}

retire_unpublished_bearer() {
  retire_bearer_generation "$pending_unpublished" true || return 1
  pending_unpublished=
}

refresh_bearer() {
  local generation current file staging temporary published
  retire_unpublished_bearer || return 1
  retire_previous_bearer || return 1
  generation=$(readlink "$projected/..data") || return 1
  [[ "$generation" =~ ^\.\.[a-zA-Z0-9._-]+$ ]] || return 1
  current=$(readlink "$protected/token") || current=
  [[ "$current" != "$generation/token" ]] || return 0
  file="$projected/$generation/token"
  [[ -f "$file" && ! -L "$file" && -s "$file" ]] || return 1
  [[ "$(stat -c '%u' "$file")" == 0 ]] || return 1
  # Reserve same-filesystem staging before copying any bearer bytes.
  staging=$(mktemp -d -- "$protected/.token-publish.XXXXXXXX") || return 1
  temporary="$staging/token"
  if ! install -d -o root -g firemud -m 0750 "$protected/$generation"; then
    rmdir -- "$staging"
    return 1
  fi
  if ! install -o root -g firemud -m 0440 "$file" "$protected/$generation/token" ||
      [[ "$(readlink "$projected/..data")" != "$generation" ]] ||
      ! ln -s -- "$generation/token" "$temporary" ||
      ! mv -Tf -- "$temporary" "$protected/token"; then
    rm -f -- "$temporary"
    rmdir -- "$staging"
    # Never remove a published target, or guess when the current link is unreadable.
    if published=$(readlink "$protected/token"); then
      [[ "$published" != "$generation/token" ]] || return 1
    elif [[ -e "$protected/token" || -L "$protected/token" ]]; then
      return 1
    fi
    pending_unpublished="$generation"
    retire_unpublished_bearer || return 1
    return 1
  fi
  if [[ "$current" =~ ^(\.\.[a-zA-Z0-9._-]+)/token$ ]]; then
    pending_retirement="${BASH_REMATCH[1]}"
  fi
  rmdir -- "$staging"
  retire_previous_bearer
}
# A kubelet generation may disappear during the first copy, just as it can
# during periodic refresh. Do not start Account without a complete token.
token_deadline=$((SECONDS + 30))
until refresh_bearer; do
  if (( SECONDS >= token_deadline )); then
    echo 'Timed out waiting for a stable Account kubelet token projection.' >&2
    exit 1
  fi
  sleep 1
done
(while sleep 10; do refresh_bearer || echo 'Account kubelet token refresh pending' >&2; done) &

exec setpriv --reuid=firemud --regid=firemud --groups="$groups" /usr/local/bin/start-service.sh
