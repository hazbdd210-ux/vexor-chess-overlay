#!/usr/bin/env bash
# Copy one job's evidence into the ci-proof branch so the screenshots and logs can be
# read without downloading a build artifact. The workflow only triggers on main, so a
# push to ci-proof cannot start another run.
#
# This step is load-bearing: a green job whose evidence never landed is worse than a red
# one, because the missing proof reads as proof. So every path here either publishes or
# fails the step. Two things lost run 53031764742's evidence silently:
#   1. every error path ended in `exit 0`, so the step went green with nothing pushed;
#   2. the artifacts dir now contains the optional chess.com download (a ~200 MB XAPK),
#      and GitHub rejects any push that contains a file over 100 MB, so every push
#      attempt failed. Files too big to push are now left out and listed in the branch.
set -uo pipefail

SUBDIR="${1:?usage: publish-proof.sh <subdir> [source-dir]}"
SRC="${2:-artifacts}"
# GitHub refuses a push containing a file over 100 MB. Keep a wide margin.
MAX_BYTES="${MAX_PUBLISH_BYTES:-45000000}"

note() { echo "$*"; }
fail() {
  echo "::error title=proof publish failed ($SUBDIR)::$*"
  echo "FAILED: $*" >&2
  exit 1
}
annotate() { echo "::warning title=proof publish ($SUBDIR)::$*"; }

[ -d "$SRC" ] || fail "no artifacts directory at '$SRC', so this run's evidence cannot be published"
SRC_ABS="$(cd "$SRC" && pwd)" || fail "cannot resolve the artifacts directory '$SRC'"
[ -n "$(ls -A "$SRC_ABS" 2>/dev/null)" ] || fail "artifacts directory '$SRC_ABS' is empty, so this run's evidence cannot be published"
[ -n "${GITHUB_TOKEN:-}" ] || fail "GITHUB_TOKEN is not set, so the evidence cannot be pushed to ci-proof"

STAGE="$(mktemp -d)" || fail "mktemp failed"
TMP=""
trap 'rm -rf "$STAGE" ${TMP:+"$TMP"}' EXIT

# Stage everything small enough to push, and record what was left out and why.
mkdir -p "$STAGE/tree"
: > "$STAGE/oversized.txt"
while IFS= read -r -d '' f; do
  rel="${f#"$SRC_ABS"/}"
  size="$(stat -c%s "$f" 2>/dev/null || echo 0)"
  if [ "$size" -gt "$MAX_BYTES" ]; then
    printf '%s\t%s bytes\tsha256=%s\n' "$rel" "$size" "$(sha256sum "$f" | cut -d' ' -f1)" >> "$STAGE/oversized.txt"
    continue
  fi
  mkdir -p "$STAGE/tree/$(dirname "$rel")" || fail "cannot create the staging directory for '$rel'"
  cp -p "$f" "$STAGE/tree/$rel" || fail "cannot stage '$rel'"
done < <(find "$SRC_ABS" -type f -print0)

if [ -s "$STAGE/oversized.txt" ]; then
  {
    echo "# Files left out of this publish"
    echo
    echo "These files were in the artifacts directory but are larger than the"
    echo "${MAX_BYTES} byte per-file limit for a push to the proof branch."
    echo "GitHub rejects a push that contains a file over 100 MB."
    echo "They are still in this run's uploaded artifact (30 days)."
    echo
    cat "$STAGE/oversized.txt"
  } > "$STAGE/tree/published-with-omissions.txt"
  annotate "$(wc -l < "$STAGE/oversized.txt") artifact(s) too large to push; they are listed in proof/$SUBDIR/published-with-omissions.txt"
fi

[ -n "$(ls -A "$STAGE/tree" 2>/dev/null)" ] || fail "nothing left to publish after dropping oversized files"

# Keep the token out of the remote URL so it cannot show up in a git error message.
export GIT_TERMINAL_PROMPT=0
export GIT_CONFIG_COUNT=1
export GIT_CONFIG_KEY_0=credential.helper
export GIT_CONFIG_VALUE_0='!f() { echo username=x-access-token; echo "password=${GITHUB_TOKEN}"; }; f'
REMOTE="https://github.com/${GITHUB_REPOSITORY:-hazbdd210-ux/vexor-chess-overlay}.git"

for attempt in 1 2 3; do
  TMP="$(mktemp -d)"
  cd "$TMP" || fail "cannot enter '$TMP'"
  ready=0
  if git clone --quiet --depth 1 --branch ci-proof "$REMOTE" repo >/dev/null 2>&1; then
    cd repo || fail "cannot enter the clone"
    ready=1
  else
    note "the ci-proof branch was not directly cloneable; fetching it into an empty repo"
    mkdir -p repo && cd repo || fail "cannot create the clone directory"
    git init -q || fail "git init failed"
    git remote add origin "$REMOTE" || fail "git remote add failed"
    if git fetch --quiet --depth 1 origin ci-proof >/dev/null 2>&1 \
       && git checkout -q -B ci-proof FETCH_HEAD; then
      ready=1
    fi
  fi
  if [ "$ready" != 1 ]; then
    note "clone/fetch attempt $attempt failed"
    cd / || true
    rm -rf "$TMP"
    TMP=""
    sleep 8
    continue
  fi
  git config user.name "vexor-proof-bot"
  git config user.email "proof-bot@users.noreply.github.com"
  rm -rf "proof/$SUBDIR"
  mkdir -p "proof/$SUBDIR" || fail "cannot create proof/$SUBDIR"
  cp -a "$STAGE/tree/." "proof/$SUBDIR/" || fail "cannot copy the staged evidence into the clone"
  git add -A || fail "git add failed"
  if git diff --cached --quiet; then
    note "proof/$SUBDIR on the ci-proof branch already matches this run; nothing to publish"
    exit 0
  fi
  git commit -q -m "proof($SUBDIR): run ${GITHUB_RUN_ID:-local} attempt ${GITHUB_RUN_ATTEMPT:-1} ${GITHUB_SHA:-unknown} [skip ci]" \
    || fail "git commit failed"
  if git push --quiet origin HEAD:refs/heads/ci-proof 2>&1; then
    sha="$(git rev-parse --short HEAD)"
    note "published proof/$SUBDIR to the ci-proof branch as $sha"
    if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
      printf -- '- published `proof/%s` for run `%s` attempt `%s` (`%s`) to `ci-proof` as `%s`\n' \
        "$SUBDIR" "${GITHUB_RUN_ID:-local}" "${GITHUB_RUN_ATTEMPT:-1}" "${GITHUB_SHA:-unknown}" "$sha" \
        >> "$GITHUB_STEP_SUMMARY" || true
    fi
    exit 0
  fi
  note "push attempt $attempt failed"
  cd / || true
  rm -rf "$TMP"
  TMP=""
  sleep 8
done

fail "could not publish proof/$SUBDIR to the ci-proof branch after 3 attempts; this run's evidence is NOT on the branch (see the push output above)"
