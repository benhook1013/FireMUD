#!/usr/bin/env bash
# Shared by the two local builders. A requested tag alone says nothing about the source.
firemud_check_image_source() {
  local head changes
  head=$(git -C "$image_checkout" rev-parse --verify HEAD)
  changes=$(git -C "$image_checkout" status --porcelain --untracked-files=normal)
  if [[ "$head" != "$image_commit" || -n "$changes" ]]; then
    echo "Image build requires a clean checkout of $image_commit, including no untracked files" >&2
    return 1
  fi
}

firemud_begin_images() {
  image_checkout=$1
  image_commit=$2
  firemud_check_image_source
  image_batch=$(python3 -c 'import uuid; print(uuid.uuid4().hex)')
  staged_images=()
  final_images=()
  trap firemud_discard_staged_images EXIT
}

firemud_stage_image() {
  # Keep existing good tags intact if the checkout changes during Gradle or Docker.
  firemud_check_image_source
  local temporary="firemud-local-build:$image_batch-${#staged_images[@]}"
  staged_images+=("$temporary")
  final_images+=("$1")
  shift
  docker build --tag "$temporary" --label "net.firedevops.firemud.play.source=$image_commit" "$@"
}

firemud_publish_images() {
  firemud_check_image_source
  local index
  for index in "${!staged_images[@]}"; do
    docker image tag "${staged_images[index]}" "${final_images[index]}"
  done
}

firemud_discard_staged_images() {
  if (( ${#staged_images[@]} )); then
    docker image rm "${staged_images[@]}"
  fi
}
