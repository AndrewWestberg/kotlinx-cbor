#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."
out=build/fixtures
mkdir -p "$out"
download_timeout="${FIXTURE_DOWNLOAD_TIMEOUT:-300}"
if ! [[ "$download_timeout" =~ ^[0-9]+([smhd])?$ ]] || [[ "$download_timeout" =~ ^0+([smhd])?$ ]]; then
    echo "Invalid FIXTURE_DOWNLOAD_TIMEOUT: $download_timeout (expected positive duration, e.g. 300)" >&2
    exit 2
fi
if command -v timeout >/dev/null 2>&1; then
    timeout_bin=timeout
elif command -v gtimeout >/dev/null 2>&1; then
    timeout_bin=gtimeout
else
    echo "Required 'timeout' (or 'gtimeout') command not found" >&2
    exit 1
fi
if (( $# == 0 )); then
    set -- guild preprod mainnet
fi

tmp=""
cleanup() {
    if [[ -n "$tmp" ]]; then
        rm -rf -- "$tmp"
    fi
}
trap cleanup EXIT
trap 'cleanup; exit 130' INT
trap 'cleanup; exit 143' TERM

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
    rc=0
    "$timeout_bin" -k 10 "$download_timeout" gh release download fixtures-v1 --repo AndrewWestberg/kotlinx-cbor --pattern "$asset.zst" --dir "$tmp" || rc=$?
    if (( rc != 0 )); then
        if (( rc == 124 || rc == 137 )); then
            echo "Timed out after ${download_timeout} downloading $asset.zst" >&2
        fi
        exit "$rc"
    fi
    zstd -q -d --stdout -- "$tmp/$asset.zst" > "$tmp/$asset"
    printf '%s  %s\n' "$checksum" "$tmp/$asset" | sha256sum --check
    mv -- "$tmp/$asset" "$out/$asset"
    rm -rf -- "$tmp"
    tmp=""
done
