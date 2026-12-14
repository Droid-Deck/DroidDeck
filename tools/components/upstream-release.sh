#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT

applies() {
  local log
  if log=$(bash "$root/tools/components/apply-series.sh" "$1" "$2" 2>&1); then
    echo "The series in \`${1#"$root/"}\` applies to $3."
  else
    printf 'The series in `%s` does not apply to %s:\n\n```\n%s\n```\n' "${1#"$root/"}" "$3" "$(tail -n 30 <<<"$log")"
    return 1
  fi
}

check() {
  local name=$1 repo=$2 dir=$root/tools/$1/patches
  local pinned latest title result sub existing
  pinned=$(tr -d '[:space:]' < "$dir/release")
  latest=$(gh api "repos/$repo/releases/latest" --jq .tag_name)
  if [ "$(printf '%s\n%s\n' "$pinned" "$latest" | sort -V | tail -n 1)" = "$pinned" ]; then
    echo "$name: $pinned is not older than the latest release $latest"
    return
  fi
  title="$name $latest is out"
  existing=$(gh issue list -R "$GITHUB_REPOSITORY" --state all --search "\"$title\" in:title" --json title --jq '.[].title')
  if grep -qxF "$title" <<<"$existing"; then
    echo "$name: an issue for $latest exists"
    return
  fi
  git clone -q --depth=1 --branch "$latest" "https://github.com/$repo.git" "$work/$name"
  if result=$(applies "$dir" "$work/$name" "$latest"); then
    for sub in "$dir"/*/; do
      compgen -G "$sub*.patch" > /dev/null || continue
      result+=$'\n\n'$(applies "${sub%/}" "$work/$name" "$latest") || true
    done
  fi
  gh issue create -R "$GITHUB_REPOSITORY" --title "$title" --body "$repo released $latest; DroidDeck builds $pinned.

$result

Moving to it means setting \`tools/$name/patches/release\` to $latest in a pull request, then the matching pins in DroidDeck-Proton."
  echo "$name: opened an issue for $latest"
}

check dxvk doitsujin/dxvk
check vkd3d-proton HansKristian-Work/vkd3d-proton
