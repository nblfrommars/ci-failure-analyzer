#!/usr/bin/env bash
set -euo pipefail
umask 077

root=/opt/ci-sandbox-production
image_repo=ghcr.io/nblfrommars/ci-sandbox
state_file="$root/last-healthy-image"
commit=${1:-}
digest=${2:-}

if [[ ! $commit =~ ^[0-9a-f]{40}$ || ! $digest =~ ^sha256:[0-9a-f]{64}$ ]]; then
    echo 'status=invalid_image_arguments' >&2
    exit 2
fi

exec 9>"$root/promote.lock"
if ! flock -n 9; then
    echo 'status=deployment_in_progress' >&2
    exit 3
fi

production_compose() {
    local image=$1
    shift
    CI_SANDBOX_IMAGE="$image" docker compose --project-name ci-sandbox-production --env-file /dev/null -f "$root/compose.yml" "$@"
}

deploy_image() {
    production_compose "$1" up -d --wait --wait-timeout 60 \
        && curl --fail --silent --show-error --max-time 5 --output /dev/null http://127.0.0.1:5174/api/health
}

previous=''
if [[ -f $state_file ]]; then
    read -r previous < "$state_file"
    if [[ ! $previous =~ ^ghcr\.io/nblfrommars/ci-sandbox@sha256:[0-9a-f]{64}$ ]]; then
        echo 'status=invalid_rollback_image' >&2
        exit 4
    fi
fi

tag="$image_repo:sha-$commit"
candidate="$image_repo@$digest"
if ! timeout 90 docker pull "$tag"; then
    echo 'status=image_pull_failed' >&2
    exit 5
fi

repo_digests=$(docker image inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "$tag")
if ! grep -Fxq -- "$candidate" <<< "$repo_digests"; then
    echo 'status=image_digest_mismatch' >&2
    exit 6
fi

if deploy_image "$candidate" && printf '%s\n' "$candidate" > "$state_file.tmp" && mv -f "$state_file.tmp" "$state_file"; then
    printf 'status=deployed\ncommit=%s\nimage=%s\n' "$commit" "$candidate"
    exit 0
fi

if [[ -z $previous ]]; then
    if production_compose "$candidate" down; then
        echo 'status=deploy_failed_no_baseline' >&2
    else
        echo 'status=deploy_failed_cleanup_failed' >&2
    fi
elif (docker image inspect "$previous" >/dev/null 2>&1 || timeout 45 docker pull "$previous") && deploy_image "$previous"; then
    printf 'status=deploy_failed_rolled_back\nimage=%s\n' "$previous" >&2
else
    printf 'status=deploy_failed_rollback_failed\nimage=%s\n' "$previous" >&2
fi
exit 7
