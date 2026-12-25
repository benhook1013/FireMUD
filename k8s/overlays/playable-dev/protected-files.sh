#!/bin/bash
# Keeps root-owned, read-only copies of Account's trust files and Kubernetes token current.
# Kubernetes projects such files through links; Account accepts only plain trust files it cannot change.
# Its token reader follows a link, so the token is published as one: a reader never sees half a token.
# "check" succeeds once everything Account needs at its start is there.
set -euo pipefail
root=${PROTECTED_FILES_ROOT:-}
trust=$root/source/trust readiness=$root/source/readiness projected=$root/source/token
etc=$root/protected/etc token=$root/protected/token

if [[ ${1:-} == check ]]; then
  [[ -s $etc/account-jwt-api/binding.json && -s $etc/account-jwt-api/serving-ca.pem &&
    -s $etc/account-jwt-materializer/binding.properties && -s $token/token ]]
  exit
fi

# One projected generation at a time, so no copy ever mixes two of them.
generation() {
  local name
  name=$(readlink "$1/..data") && [[ $name =~ ^\.\.[a-zA-Z0-9._-]+$ ]] && printf '%s' "$name"
}

# The loop calls these behind "||", where "set -e" does nothing. So each one returns at its first failure,
# leaves the published file or link as it was, and the next round tries again.
copy() {
  local source=$1 target=$2
  [[ -s $source ]] || return 0
  cmp -s -- "$source" "$target" && return 0
  # Account refuses a file in a directory that even root may write, so it is writable only for the swap.
  chmod 0755 "${target%/*}" &&
    install -m 0440 -- "$source" "$target.new" &&
    mv -Tf -- "$target.new" "$target"
}

copy_files() {
  local current
  if current=$(generation "$trust"); then
    copy "$trust/$current/binding.json" "$etc/account-jwt-api/binding.json" || return 1
    copy "$trust/$current/serving-ca.pem" "$etc/account-jwt-api/serving-ca.pem" || return 1
    copy "$trust/$current/materializer.properties" "$etc/account-jwt-materializer/binding.properties" || return 1
  fi
  if current=$(generation "$readiness"); then
    copy "$readiness/$current/readiness.properties" "$etc/account-jwt-readiness/binding.properties" || return 1
    copy "$readiness/$current/validator-inventory.json" "$etc/account-jwt-api/validator-inventory.json" || return 1
  fi
}

copy_token() {
  local current published old
  current=$(generation "$projected") || return 0
  published=$(readlink "$token/token") || published=
  [[ $published != "$current/token" ]] || return 0
  install -d -m 0750 "$token/$current" &&
    install -m 0440 -- "$projected/$current/token" "$token/$current/token" &&
    ln -sfn -- "$current/token" "$token/.next" &&
    mv -Tf -- "$token/.next" "$token/token" || return 1
  for old in "$token"/..[!.]*; do
    # The previous one stays for a reader that has just followed the link.
    [[ $old == "$token/$current" || $old == "$token/${published%/token}" || ! -d $old ]] || rm -rf -- "$old"
  done
}

chmod 0755 "$etc" "$token"
install -d -m 0555 "$etc/account-jwt-api" "$etc/account-jwt-materializer" "$etc/account-jwt-readiness"
trap 'exit 0' TERM INT
while :; do
  copy_files || echo 'Account trust files are changing; trying again' >&2
  chmod 0555 "$etc"/*
  copy_token || echo 'Account token is changing; trying again' >&2
  sleep 5 &
  wait $!
done
