#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."
out=build/fixtures
mkdir -p "$out"
if (( $# == 0 )); then
    set -- guild preprod mainnet
fi

for name in "$@"; do
    case "$name" in
        guild|preprod|mainnet) ;;
        *) echo "Unknown CBOR fixture: $name" >&2; exit 2 ;;
    esac
    asset="$name.cbor"
    checksum=$(awk -v file="$asset" '$2 == file { print $1 }' scripts/fixtures.sha256)
    [[ "$checksum" =~ ^[a-f0-9]{64}$ ]] || { echo "Missing checksum for $asset" >&2; exit 1; }
    if [[ -f "$out/$asset" ]] && printf '%s  %s\n' "$checksum" "$out/$asset" | sha256sum --check --status; then
        continue
    fi

    tmp=$(mktemp -d "$out/.download.XXXXXXXX")
    trap 'rm -rf -- "$tmp"' EXIT
    gh release download fixtures-v1 --repo AndrewWestberg/kotlinx-cbor --pattern "$asset.zst" --dir "$tmp"
    zstd -q -d --stdout -- "$tmp/$asset.zst" > "$tmp/$asset"
    printf '%s  %s\n' "$checksum" "$tmp/$asset" | sha256sum --check
    mv -- "$tmp/$asset" "$out/$asset"
    rm -rf -- "$tmp"
    trap - EXIT
done
