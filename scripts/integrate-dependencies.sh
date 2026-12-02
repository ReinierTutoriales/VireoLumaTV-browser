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
git diff --check
owner_id=$(gh api user --jq .id)
git -c user.name="$owner" -c user.email="$owner_id+$owner@users.noreply.github.com" \
    -c commit.gpgsign=false commit -am "Actualizar las dependencias a sus versiones estables"
revision=$(git rev-parse HEAD)
branch="mantenimiento/dependencias-${revision:0:12}"
git -c credential.helper= -c 'credential.helper=!gh auth git-credential' push origin "HEAD:refs/heads/$branch"
gh workflow run ci.yml --repo "$repo" --ref "$branch"
endpoint="repos/$repo/actions/workflows/ci.yml/runs?branch=$branch&head_sha=$revision&event=workflow_dispatch"
for attempt in {1..30}; do
  run=$(gh api "$endpoint" --jq '.workflow_runs[0].id // empty')
  if [[ -n "$run" ]]; then break; fi
  sleep 3
done
test -n "$run" || { echo "GitHub did not return the requested CI run." >&2; exit 1; }
echo "https://github.com/$repo/actions/runs/$run"
gh run watch "$run" --repo "$repo" --exit-status --interval 30
result=$(gh api "repos/$repo/actions/runs/$run" --jq '[.head_sha,.conclusion] | join(" ")')
test "$result" = "$revision success"
gh api -X PATCH "repos/$repo/git/refs/heads/$base" -f sha="$revision" -F force=false --jq .object.sha
