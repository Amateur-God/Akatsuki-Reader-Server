#!/usr/bin/env bash
# Akatsuki fork: rebase the fork's patch stack onto the newest upstream release.
#
# The fork branch is upstream at the commit recorded in .akatsuki/upstream-base, plus the Akatsuki commits on top.
# When upstream publishes a release tag that is not yet contained in that base, the Akatsuki commits are replayed
# onto the tag. On a conflict nothing is pushed and the script exits with code 2 (the workflow opens an issue).
#
# Env: UPSTREAM_URL (required), TAG_REGEX (default: plain vX.Y.Z), BRANCH (default: current branch).
# Writes "changed=true|false", "tag=<tag>" and, on conflict, "conflicts=<files>" to $GITHUB_OUTPUT when set.
set -euo pipefail

: "${UPSTREAM_URL:?UPSTREAM_URL is required}"
TAG_REGEX="${TAG_REGEX:-^v[0-9]+\.[0-9]+\.[0-9]+$}"
BRANCH="${BRANCH:-$(git rev-parse --abbrev-ref HEAD)}"
BASE_FILE=.akatsuki/upstream-base
OUT="${GITHUB_OUTPUT:-/dev/null}"

git config user.name "akatsuki-sync[bot]"
git config user.email "akatsuki-sync@users.noreply.github.com"

git remote get-url upstream >/dev/null 2>&1 || git remote add upstream "$UPSTREAM_URL"
git fetch --quiet --tags upstream

base="$(cut -d' ' -f1 "$BASE_FILE")"
latest_tag="$(git tag -l --sort=-v:refname | grep -E "$TAG_REGEX" | head -n1 || true)"
if [[ -z "$latest_tag" ]]; then
  echo "No upstream release tag matches $TAG_REGEX"
  echo "changed=false" >> "$OUT"
  exit 0
fi
latest_sha="$(git rev-list -n1 "$latest_tag")"

if git merge-base --is-ancestor "$latest_sha" "$base"; then
  echo "Up to date: $latest_tag is already part of the base ${base:0:12}"
  echo "changed=false" >> "$OUT"
  echo "tag=$latest_tag" >> "$OUT"
  exit 0
fi

# Some upstreams (Suwayomi) cut each release as a commit beside master, so a release tag is not always an
# ancestor of a newer master base. Never move the fork back onto a release older than its base: that would drop
# upstream commits the Akatsuki changes may rely on.
if (( $(git log -1 --format=%ct "$latest_sha") <= $(git log -1 --format=%ct "$base") )); then
  echo "Up to date: $latest_tag ($(git log -1 --format=%cs "$latest_sha")) is not newer than the base ${base:0:12} ($(git log -1 --format=%cs "$base"))"
  echo "changed=false" >> "$OUT"
  echo "tag=$latest_tag" >> "$OUT"
  exit 0
fi

echo "Rebasing $BRANCH from ${base:0:12} onto $latest_tag (${latest_sha:0:12})"
if ! git rebase --onto "$latest_sha" "$base" "$BRANCH"; then
  conflicts="$(git diff --name-only --diff-filter=U | tr '\n' ' ')"
  git rebase --abort || true
  echo "Conflict while rebasing onto $latest_tag: $conflicts"
  echo "changed=false" >> "$OUT"
  echo "tag=$latest_tag" >> "$OUT"
  echo "conflicts=$conflicts" >> "$OUT"
  exit 2
fi

echo "$latest_sha $latest_tag" > "$BASE_FILE"
git add "$BASE_FILE"
git commit --quiet -m "Akatsuki: rebase onto upstream $latest_tag"
echo "changed=true" >> "$OUT"
echo "tag=$latest_tag" >> "$OUT"
