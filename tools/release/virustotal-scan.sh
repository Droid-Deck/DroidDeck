#!/usr/bin/env bash
# Usage: virustotal-scan.sh <file>...
# Scans each file on VirusTotal and writes the verdicts to $GITHUB_STEP_SUMMARY.
# With FAIL_ON_DETECTION=1, every file must have a usable report with zero detections.
set -euo pipefail

API=${VT_API:-https://www.virustotal.com/api/v3}
: "${VT_API_KEY:?VT_API_KEY is not set}"
POLL_SECONDS=${POLL_SECONDS:-30}
TIMEOUT_SECONDS=${TIMEOUT_SECONDS:-1200}
SUMMARY=${GITHUB_STEP_SUMMARY:-/dev/stdout}

vt() {
  curl -sS --fail-with-body --retry 5 --retry-delay 20 --retry-all-errors \
    -H "x-apikey: $VT_API_KEY" "$@"
}

# Workflow commands end at a newline and decode %XX sequences.
warn() {
  local message=$1
  message=${message//'%'/'%25'}
  message=${message//$'\r'/'%0D'}
  message=${message//$'\n'/'%0A'}
  printf '::warning title=VirusTotal::%s\n' "$message"
}

# The free API allows 4 requests a minute; poll slowly.
wait_for_analysis() {
  local id=$1 waited=0 status
  while :; do
    status=$(vt "$API/analyses/$id" | jq -er .data.attributes.status) || return 1
    [ "$status" = completed ] && return 0
    [ "$waited" -ge "$TIMEOUT_SECONDS" ] && return 1
    sleep "$POLL_SECONDS"
    waited=$((waited + POLL_SECONDS))
  done
}

if [ "$#" -eq 0 ]; then
  echo "::error title=VirusTotal::no APKs to scan"
  exit 1
fi

flagged_total=0
unverified=0
{
  echo "### VirusTotal"
  echo
  echo "| File | Flagged | Engines | Detections |"
  echo "| --- | --- | --- | --- |"
} >> "$SUMMARY"

for file in "$@"; do
  name=$(basename "$file")
  sha=$(sha256sum "$file" | cut -d' ' -f1)
  link="https://www.virustotal.com/gui/file/$sha"

  known=$(curl -sS --retry 5 --retry-delay 20 -o /dev/null -w '%{http_code}' \
    -H "x-apikey: $VT_API_KEY" "$API/files/$sha")
  if [ "$known" != 200 ] && [ "$known" != 404 ]; then
    echo "::error title=VirusTotal::hash lookup for $name returned HTTP $known"
    exit 1
  fi
  if [ "$known" = 404 ]; then
    # Files over 32 MB need a one-time upload URL.
    url=$(vt "$API/files/upload_url" | jq -r .data)
    id=$(vt -X POST -F "file=@$file" "$url" | jq -r .data.id)
    echo "uploaded $name ($sha), analysis $id"
    if ! wait_for_analysis "$id"; then
      warn "$name was still being analysed after ${TIMEOUT_SECONDS}s: $link"
      echo "| [$name]($link) | pending | | |" >> "$SUMMARY"
      unverified=$((unverified + 1))
      continue
    fi
  fi

  report=$(vt "$API/files/$sha")
  if ! stats=$(jq -er '
      def count: type == "number" and . >= 0 and floor == .;
      .data.attributes.last_analysis_stats
      | select(type == "object" and (.malicious | count) and (.suspicious | count) and all(.[]; count))
      | select(.malicious + .suspicious + (.harmless // 0) + (.undetected // 0) > 0)
      | [(.malicious + .suspicious), ([.[]] | add)] | @tsv
      ' <<<"$report"); then
    warn "$name has no usable VirusTotal verdict: $link"
    echo "| [$name]($link) | unavailable | | |" >> "$SUMMARY"
    unverified=$((unverified + 1))
    continue
  fi
  IFS=$'\t' read -r flagged engines <<<"$stats"
  detections=$(jq -r '[(.data.attributes.last_analysis_results // {})[]
      | select(.category == "malicious" or .category == "suspicious")
      | "\(.engine_name): \(.result)"] | join("<br>")' <<<"$report")
  flagged_total=$((flagged_total + flagged))
  echo "$name: $flagged/$engines flagged $link"
  echo "| [$name]($link) | $flagged | $engines | ${detections:-none} |" >> "$SUMMARY"
  if [ "$flagged" -gt 0 ]; then
    warn "$name flagged by $flagged/$engines engines: ${detections//<br>/, } $link"
  fi
done

if [ "${FAIL_ON_DETECTION:-0}" = 1 ]; then
  if [ "$flagged_total" -gt 0 ]; then
    echo "::error title=VirusTotal::At least one engine flagged an APK"
  fi
  if [ "$unverified" -gt 0 ]; then
    echo "::error title=VirusTotal::At least one APK has no verified scan result"
  fi
  if [ "$flagged_total" -gt 0 ] || [ "$unverified" -gt 0 ]; then exit 1; fi
fi
