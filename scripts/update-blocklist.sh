#!/usr/bin/env bash
# Refreshes the ad blocker's bundled host list (app/src/main/assets/adblock-hosts.txt) from
# oisd small (https://oisd.nl, GPL-3.0). Run it, look at the diff, rebuild, commit.
#
#   scripts/update-blocklist.sh            download the current list
#   scripts/update-blocklist.sh FILE       use a list already on disk (same format)
#
# Format in and out: one domain per line, each blocking itself and its subdomains; `#` comments.
set -euo pipefail

SOURCE_URL="https://small.oisd.nl/domainswild2"
MIN_ENTRIES=20000   # a much shorter list means a broken download, not a quiet week for ads

root="$(cd "$(dirname "$0")/.." && pwd)"
out="$root/app/src/main/assets/adblock-hosts.txt"
tmp="$(mktemp)"
trap 'rm -f "$tmp" "$tmp.out"' EXIT

if [ $# -ge 1 ]; then
  cp "$1" "$tmp"
else
  curl -fsSL --max-time 120 "$SOURCE_URL" -o "$tmp"
fi

bad="$(grep -vcE '^(#.*|[a-z0-9_-]+(\.[a-z0-9_-]+)+)?[[:space:]]*$' "$tmp" || true)"
if [ "$bad" -ne 0 ]; then
  echo "error: $bad lines are neither a domain nor a comment; the list format has changed" >&2
  exit 1
fi
entries="$(grep -cE '^[a-z0-9_-]+(\.[a-z0-9_-]+)+' "$tmp" || true)"
if [ "$entries" -lt "$MIN_ENTRIES" ]; then
  echo "error: only $entries domains (expected at least $MIN_ENTRIES)" >&2
  exit 1
fi

{
  echo "# Bundled ad and tracker host list for stream-whatever's ad blocker."
  echo "# Source: $SOURCE_URL  (oisd small, https://oisd.nl, GPL-3.0)"
  echo "# Do not edit by hand; refresh with scripts/update-blocklist.sh. The upstream header follows."
  echo "#"
  tr -d '\r' < "$tmp"
} > "$tmp.out"
mv "$tmp.out" "$out"
echo "wrote $entries domains to ${out#"$root"/}"
