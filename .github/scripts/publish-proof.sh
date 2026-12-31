#!/usr/bin/env bash
# Copy one job's evidence into the ci-proof branch so the screenshots and logs can be
# read without downloading a build artifact. The workflow only triggers on main, so a
# push to ci-proof cannot start another run.
set -uo pipefail

SUBDIR="${1:?usage: publish-proof.sh <subdir> [source-dir]}"
SRC="${2:-artifacts}"
[ -d "$SRC" ] || { echo "no artifacts directory"; exit 0; }
SRC_ABS="$(cd "$SRC" && pwd)"
[ -n "$(ls -A "$SRC_ABS" 2>/dev/null)" ] || { echo "artifacts directory is empty"; exit 0; }
[ -n "${GITHUB_TOKEN:-}" ] || { echo "GITHUB_TOKEN not set; skipping publish"; exit 0; }

REMOTE="https://x-access-token:${GITHUB_TOKEN}@github.com/${GITHUB_REPOSITORY}.git"

for attempt in 1 2 3; do
  TMP="$(mktemp -d)"
  cd "$TMP" || exit 0
  if ! git clone --depth 1 --branch ci-proof "$REMOTE" repo >/dev/null 2>&1; then
    git clone --depth 1 "$REMOTE" repo >/dev/null 2>&1 || { echo "clone failed"; exit 0; }
  fi
  cd repo || exit 0
  git config user.name "vexor-proof-bot"
  git config user.email "proof-bot@users.noreply.github.com"
  rm -rf "proof/$SUBDIR"
  mkdir -p "proof/$SUBDIR"
  cp -a "$SRC_ABS/." "proof/$SUBDIR/"
  git add -A
  if git diff --cached --quiet; then
    echo "proof branch already up to date for $SUBDIR"
    exit 0
  fi
  git commit -q -m "proof($SUBDIR): run ${GITHUB_RUN_ID:-local} attempt ${GITHUB_RUN_ATTEMPT:-1} ${GITHUB_SHA:-unknown} [skip ci]"
  if git push origin HEAD:refs/heads/ci-proof 2>&1; then
    echo "published proof/$SUBDIR to ci-proof"
    exit 0
  fi
  echo "push attempt $attempt failed, retrying"
  sleep 8
done
echo "could not publish proof to ci-proof after 3 attempts"
exit 0
