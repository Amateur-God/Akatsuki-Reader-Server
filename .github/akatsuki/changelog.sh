#!/usr/bin/env bash
# Akatsuki fork: appends the release notes to <file>.
#
# - "Changes": the Akatsuki commits that the previous release did not have. The branch is rebased onto each new
#   upstream release, so commits are matched by subject, not by hash.
# - "Upstream": when the upstream base moved since the previous release, upstream's release notes for the new base
#   tag, or else its commit subjects and a compare link.
#
# Run before the new release is created, from a full clone with tags.
# Env: GITHUB_REPOSITORY and UPSTREAM_REPO (owner/name), GH_TOKEN.
set -euo pipefail

out="${1:?usage: changelog.sh <file>}"
: "${UPSTREAM_REPO:?UPSTREAM_REPO is required}"
: "${GITHUB_REPOSITORY:?GITHUB_REPOSITORY is required}"
BASE_FILE=.akatsuki/upstream-base
LIMIT=40

base="$(cut -d' ' -f1 "$BASE_FILE")"
base_ref="$(cut -s -d' ' -f2 "$BASE_FILE")"

# gh prints an API error's body on stdout: only a successful answer counts
prev="$(gh api "repos/$GITHUB_REPOSITORY/releases/latest" --jq .tag_name 2>/dev/null)" || prev=""
prev_base=""
if [[ -n "$prev" ]] && git rev-parse -q --verify "refs/tags/$prev" >/dev/null; then
  prev_base="$(git show "$prev:$BASE_FILE" 2>/dev/null | cut -d' ' -f1 || true)"
fi

# The fork's own commits on top of an upstream base, oldest first
ours() { git log --no-merges --reverse --format='%s' "$1..$2"; }

capped() {
  local lines count
  lines="$(cat)"
  count="$(grep -c . <<<"$lines" || true)"
  [[ "$count" == 0 ]] && return 0
  head -n "$LIMIT" <<<"$lines" | sed 's/^/- /'
  if (( count > LIMIT )); then echo "- …and $((count - LIMIT)) more"; fi
}

{
  echo
  echo "## Changes"
  if [[ -n "$prev_base" ]]; then
    changes="$(ours "$base" HEAD | grep -vxF -f <(ours "$prev_base" "$prev") || true)"
    if [[ -n "$changes" ]]; then
      capped <<<"$changes"
    else
      echo "No Akatsuki changes since $prev."
    fi
  else
    ours "$base" HEAD | capped
  fi

  if [[ -n "$prev_base" && "$prev_base" != "$base" ]]; then
    echo
    notes=""
    if [[ "$base_ref" =~ ^v[0-9] ]]; then
      notes="$(gh api "repos/$UPSTREAM_REPO/releases/tags/$base_ref" --jq .body 2>/dev/null)" || notes=""
    fi
    if [[ -n "$notes" ]]; then
      echo "## Upstream $base_ref"
      echo
      # Upstream's own headings sit one level below ours
      sed -E 's/^(#+) /\1# /' <<<"$notes"
    else
      echo "## Upstream changes"
      git log --no-merges --format='%s' "$prev_base..$base" | capped
    fi
    echo
    echo "Full upstream diff: https://github.com/$UPSTREAM_REPO/compare/${prev_base:0:12}...${base:0:12}"
  fi
} >> "$out"
