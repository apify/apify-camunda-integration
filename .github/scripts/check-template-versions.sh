#!/usr/bin/env bash
# Fails when an element template's JSON changed between two refs but its "version" did not go up.
# Formatting-only changes pass because both sides are normalized with jq.
# Usage: check-template-versions.sh <base-ref> <head-ref>
set -euo pipefail

base=$1
head=$2
status=0

while IFS= read -r file; do
  old=$(git show "$base:$file")
  new=$(git show "$head:$file")

  # A new template id (e.g. :v1 -> :v2) is a new template, so its version may start over.
  if [ "$(jq -r '.id' <<<"$old")" != "$(jq -r '.id' <<<"$new")" ]; then
    echo "$file: template id changed, skipping the version check"
    continue
  fi

  if [ "$(jq -S 'del(.version)' <<<"$old")" = "$(jq -S 'del(.version)' <<<"$new")" ]; then
    continue
  fi

  old_version=$(jq '.version' <<<"$old")
  new_version=$(jq '.version' <<<"$new")
  if [ "$new_version" -le "$old_version" ]; then
    echo "::error file=$file::Template JSON changed but \"version\" is still $new_version. Bump it (see RELEASING.md)."
    status=1
  else
    echo "$file: version $old_version -> $new_version"
  fi
done < <(git diff --name-only --diff-filter=M "$base" "$head" -- 'element-templates/*.json')

exit "$status"
