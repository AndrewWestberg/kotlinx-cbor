#!/usr/bin/env bash
set -euo pipefail

repo_root=$(git rev-parse --show-toplevel)
cd "$repo_root"

raw_git_dir=$(git rev-parse --git-dir)
if [[ "$raw_git_dir" == /* ]]; then
    git_dir="$raw_git_dir"
else
    git_dir="$repo_root/$raw_git_dir"
fi
git_dir=$(cd "$git_dir" && pwd -P)

is_full_ktlint_trigger_path() {
    case "$1" in
        .editorconfig|*/.editorconfig) return 0 ;;
        build.gradle.kts|*/build.gradle.kts) return 0 ;;
        settings.gradle.kts|*/settings.gradle.kts) return 0 ;;
        gradle.properties|*/gradle.properties) return 0 ;;
        gradlew|gradlew.bat|gradle/*) return 0 ;;
        buildSrc/*) return 0 ;;
        *) return 1 ;;
    esac
}

full_ktlint_check=0
has_non_kotlin_staged=0
staged_targets=()

while IFS= read -r -d '' status_field; do
    case "$status_field" in
        R*|C*)
            IFS= read -r -d '' old_path
            IFS= read -r -d '' path
            if is_full_ktlint_trigger_path "$old_path" || is_full_ktlint_trigger_path "$path"; then
                full_ktlint_check=1
            fi
            ;;
        *)
            IFS= read -r -d '' path
            if is_full_ktlint_trigger_path "$path"; then
                full_ktlint_check=1
            fi
            ;;
    esac

    if [[ "$status_field" != D* ]]; then
        case "$path" in
            *.kt|*.kts)
                staged_targets+=("$path")
                ;;
            *)
                has_non_kotlin_staged=1
                ;;
        esac
    fi
done < <(git --no-pager diff --cached --name-status -z)
if (( BASH_VERSINFO[0] > 4 || (BASH_VERSINFO[0] == 4 && BASH_VERSINFO[1] >= 4) )); then
    wait "$!"
fi

if (( full_ktlint_check == 0 && ${#staged_targets[@]} == 0 && has_non_kotlin_staged == 0 )); then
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
tmp_dir=$(mktemp -d "$tmp_base/kotlinx-cbor-pre-commit.XXXXXXXX")
export_dir="$tmp_dir/export"
new_paths_file="$tmp_dir/paths.nul"
mkdir -p "$export_dir"

git checkout-index --all --prefix="$export_dir/"
git --no-pager ls-files --cached -z > "$new_paths_file"

state_dir="$git_dir/pre-commit-staged"
snapshot_dir="$state_dir/workspace"
paths_file="$state_dir/paths.nul"
mkdir -p "$snapshot_dir"

prune_empty_parents() {
    local dir=$1
    while [[ "$dir" != "$snapshot_dir" && "$dir" == "$snapshot_dir/"* ]]; do
        rmdir "$dir" 2>/dev/null || break
        dir=$(dirname "$dir")
    done
}

if [[ -f "$paths_file" ]]; then
    while IFS= read -r -d '' old_rel; do
        [[ -n "$old_rel" ]] || continue
        if [[ -d "$export_dir/$old_rel" || ( ! -e "$export_dir/$old_rel" && ! -L "$export_dir/$old_rel" ) ]]; then
            rm -rf -- "${snapshot_dir:?}/${old_rel:?}"
            prune_empty_parents "$(dirname "$snapshot_dir/$old_rel")"
        fi
    done < "$paths_file"
fi

while IFS= read -r -d '' existing_path; do
    rel_path=${existing_path#"$snapshot_dir/"}
    if [[ -d "$export_dir/$rel_path" || ( ! -e "$export_dir/$rel_path" && ! -L "$export_dir/$rel_path" ) ]]; then
        rm -f -- "$existing_path"
        prune_empty_parents "$(dirname "$existing_path")"
    fi
done < <(
    find "$snapshot_dir" \
        \( -name .gradle -o -name build -o -name .kotlin \) -prune \
        -o \( -type f -o -type l \) -print0
)
if (( BASH_VERSINFO[0] > 4 || (BASH_VERSINFO[0] == 4 && BASH_VERSINFO[1] >= 4) )); then
    wait "$!"
fi

while IFS= read -r -d '' rel_path; do
    [[ -n "$rel_path" ]] || continue
    src_file="$export_dir/$rel_path"
    if [[ ! -e "$src_file" && ! -L "$src_file" ]]; then
        continue
    fi
    dst_file="$snapshot_dir/$rel_path"
    if [[ -L "$src_file" || -L "$dst_file" ]]; then
        rm -rf -- "$dst_file"
        mkdir -p "$(dirname "$dst_file")"
        cp -P "$src_file" "$dst_file"
    elif [[ -f "$dst_file" ]] && cmp -s "$src_file" "$dst_file"; then
        if [[ -x "$src_file" && ! -x "$dst_file" ]]; then
            chmod +x "$dst_file"
        elif [[ ! -x "$src_file" && -x "$dst_file" ]]; then
            chmod -x "$dst_file"
        fi
    else
        rm -rf -- "$dst_file"
        mkdir -p "$(dirname "$dst_file")"
        cp -p "$src_file" "$dst_file"
    fi
done < "$new_paths_file"

cp "$new_paths_file" "$paths_file"
rm -rf -- "$export_dir"

if (( full_ktlint_check == 1 || ${#staged_targets[@]} > 0 )); then
    targets_rel=".gradle/ktlint-staged-targets.nul"
    targets_file="$snapshot_dir/$targets_rel"
    mkdir -p "$snapshot_dir/.gradle"
    if (( full_ktlint_check == 1 )); then
        printf '*\0' > "$targets_file"
    else
        printf '%s\0' "${staged_targets[@]}" > "$targets_file"
    fi
    gradle_args=(
        ktlintCheck
        :buildSrc:ktlintCheck
        -PisGithubActions
        "-PktlintStagedTargetsFile=$targets_rel"
    )
else
    gradle_args=(
        checkLineEndings
        checkScriptsAndWorkflows
        -PisGithubActions
    )
fi

(
    cd "$snapshot_dir"
    unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_PREFIX
    export GIT_CEILING_DIRECTORIES="${state_dir}${GIT_CEILING_DIRECTORIES:+:$GIT_CEILING_DIRECTORIES}"
    exec "$snapshot_dir/gradlew" --project-dir "$snapshot_dir" "${gradle_args[@]}"
) &
gradle_pid=$!
if wait "$gradle_pid"; then
    gradle_pid=""
else
    status=$?
    gradle_pid=""
    exit "$status"
fi
