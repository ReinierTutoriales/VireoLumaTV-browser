#!/usr/bin/env bash
# Publish the resolved changes and promote only the exact revision tested by CI.
set -euo pipefail
repo=$(gh repo view --json nameWithOwner --jq .nameWithOwner)
owner=${repo%/*}
test "$(gh api user --jq .login)" = "$owner" || { echo "Sign in with the repository owner's account." >&2; exit 1; }
base=$(gh api "repos/$repo" --jq .default_branch)
parent=$(git rev-parse HEAD)
test "$parent" = "$(gh api "repos/$repo/git/ref/heads/$base" --jq .object.sha)" || {
  echo "The default branch moved. Start again from its latest commit." >&2; exit 1;
}

# Stage only the paths produced by the resolver in this isolated checkout.
git diff --quiet && { echo "All checked dependencies are current."; exit 0; }
summary_args=()
if [[ -n "${DEPENDENCY_SUMMARY_FILE:-}" && -f "${DEPENDENCY_SUMMARY_FILE}" ]]; then
  summary_args=(--summary-file "$DEPENDENCY_SUMMARY_FILE")
fi
new_version=$(python3 scripts/update-dependencies.py --prepare-release "${summary_args[@]}")
if gh api "repos/$repo/releases/tags/v$new_version" >/dev/null 2>&1; then
  echo "Release v$new_version already exists." >&2
  exit 1
fi
if git ls-remote --exit-code --tags origin "refs/tags/v$new_version" >/dev/null 2>&1; then
  echo "Tag v$new_version already exists." >&2
  exit 1
fi
git diff --check
owner_id=$(gh api user --jq .id)
git -c user.name="$owner" -c user.email="$owner_id+$owner@users.noreply.github.com" \
    -c commit.gpgsign=false commit -am "Actualizar dependencias y preparar v$new_version"
revision=$(git rev-parse HEAD)
branch="mantenimiento/dependencias-${revision:0:12}"
git -c credential.helper= -c 'credential.helper=!gh auth git-credential' push origin "HEAD:refs/heads/$branch"
gh workflow run ci.yml --repo "$repo" --ref "$branch"
endpoint="repos/$repo/actions/workflows/ci.yml/runs?branch=$branch&head_sha=$revision&event=workflow_dispatch"
run=""
for attempt in {1..40}; do
  run=$(gh api "$endpoint" --jq '.workflow_runs[0].id // empty')
  if [[ -n "$run" ]]; then break; fi
  sleep 3
done
test -n "$run" || { echo "GitHub did not return the requested CI run." >&2; exit 1; }
ci_url="https://github.com/$repo/actions/runs/$run"
echo "$ci_url"
gh run watch "$run" --repo "$repo" --exit-status --interval 30
result=$(gh api "repos/$repo/actions/runs/$run" --jq '[.head_sha,.conclusion] | join(" ")')
test "$result" = "$revision success"
gh api -X PATCH "repos/$repo/git/refs/heads/$base" -f sha="$revision" -F force=false --jq .object.sha
gh api -X DELETE "repos/$repo/git/refs/heads/$branch" >/dev/null 2>&1 || true
gh workflow run release.yml --repo "$repo" --ref "$base" -f version="$new_version" -f prerelease=release
if [[ -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
  {
    echo "Updated dependencies, integrated \`$revision\` into \`$base\`, and dispatched \`release.yml\` for \`v$new_version\`."
    echo "- CI run: $ci_url"
    if [[ -n "${DEPENDENCY_SUMMARY_FILE:-}" && -s "${DEPENDENCY_SUMMARY_FILE}" ]]; then
      echo "- Updates:"
      sed 's/^/  - /' "$DEPENDENCY_SUMMARY_FILE"
    fi
  } >> "$GITHUB_STEP_SUMMARY"
fi
