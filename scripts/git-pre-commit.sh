#!/usr/bin/env bash
set -euo pipefail

repo_root=$(git rev-parse --show-toplevel)
cd "$repo_root"

is_editorconfig_path() {
    case "$1" in
        .editorconfig|*/.editorconfig) return 0 ;;
        *) return 1 ;;
    esac
}

editorconfig_changed=0
staged_targets=()

while IFS= read -r -d '' status_field; do
    case "$status_field" in
        R*|C*)
            IFS= read -r -d '' old_path
            IFS= read -r -d '' path
            if is_editorconfig_path "$old_path" || is_editorconfig_path "$path"; then
                editorconfig_changed=1
            fi
            ;;
        *)
            IFS= read -r -d '' path
            if is_editorconfig_path "$path"; then
                editorconfig_changed=1
            fi
            ;;
    esac

    if [[ "$status_field" != D* ]]; then
        case "$path" in
            *.kt|*.kts)
                staged_targets+=("$path")
                ;;
        esac
    fi
done < <(git --no-pager diff --cached --name-status -z)
if (( BASH_VERSINFO[0] > 4 || (BASH_VERSINFO[0] == 4 && BASH_VERSINFO[1] >= 4) )); then
    wait "$!"
fi

if (( editorconfig_changed == 0 && ${#staged_targets[@]} == 0 )); then
    exit 0
fi

tmp_dir=""
gradle_pid=""
cleanup() {
    if [[ -n "$gradle_pid" ]]; then
        kill -TERM "$gradle_pid" 2>/dev/null || true
        wait "$gradle_pid" 2>/dev/null || true
    fi
    if [[ -n "$tmp_dir" && -e "$tmp_dir" ]]; then
        rm -rf -- "$tmp_dir"
    fi
}
on_signal() {
    local exit_code=$1
    trap - EXIT INT TERM HUP
    cleanup
    exit "$exit_code"
}
trap cleanup EXIT
trap 'on_signal 130' INT
trap 'on_signal 143' TERM
trap 'on_signal 129' HUP

tmp_base=${TMPDIR:-/tmp}
tmp_base=${tmp_base%/}
[[ -n "$tmp_base" ]] || tmp_base=/
tmp_dir=$(mktemp -d "$tmp_base/kotlinx-cbor-ktlint.XXXXXXXX")
snapshot_dir="$tmp_dir/snapshot"
mkdir -p "$snapshot_dir"

git checkout-index --all --prefix="$snapshot_dir/"

gradle_args=(
    ktlintCheck
    :buildSrc:ktlintCheck
    -PisGithubActions
    "-PktlintStagedDir=$snapshot_dir"
)

if (( editorconfig_changed == 0 )); then
    targets_file="$tmp_dir/staged-targets.nul"
    printf '%s\0' "${staged_targets[@]}" > "$targets_file"
    gradle_args+=("-PktlintStagedTargetsFile=$targets_file")
fi

"$repo_root/gradlew" "${gradle_args[@]}" &
gradle_pid=$!
if wait "$gradle_pid"; then
    gradle_pid=""
else
    status=$?
    gradle_pid=""
    exit "$status"
fi
