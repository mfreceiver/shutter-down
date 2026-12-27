#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
# Host-only release automation. See docs/RELEASE.md.
set +x
set +v
set -euo pipefail

usage() {
    printf '%s\n' '用法：scripts/release.sh [--dry-run] [--note-file PATH] X.Y.Z "一句话摘要"'
}

die() {
    printf '发版停止：%s\n' "$*" >&2
    exit 1
}

dry_run=false
note_file=
args=()
while (( $# )); do
    case "$1" in
        --dry-run) dry_run=true ;;
        --note-file)
            [[ $# -ge 2 && -n "$2" ]] || die '请为 --note-file 指定文件路径。'
            [[ -z "$note_file" ]] || die '--note-file 只接受一个文件。'
            note_file=$2
            shift
            ;;
        -h|--help) usage; exit 0 ;;
        --) shift; args+=("$@"); break ;;
        -*) die "未知选项 $1" ;;
        *) args+=("$1") ;;
    esac
    shift
done
(( ${#args[@]} == 2 )) || { usage >&2; exit 2; }
ver=${args[0]}
summary=${args[1]}
version_pattern='^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$'
[[ "$ver" =~ $version_pattern ]] || die '版本号格式应为 X.Y.Z。'
[[ "$summary" =~ [^[:space:]] && "$summary" != *$'\n'* && "$summary" != *$'\r'* ]] ||
    die '请提供非空的单行摘要。'
if [[ -n "$note_file" ]]; then
    [[ -f "$note_file" && -r "$note_file" ]] || die '无法读取 --note-file 指定的文件。'
    override_note=$(<"$note_file")
    [[ "$override_note" =~ [^[:space:]] ]] || die '--note-file 内容为空。'
fi

cd "$(dirname -- "$0")/.."
tag="v$ver"
tag_ref="refs/tags/$tag"
gradle_file=app/build.gradle.kts
changelog=docs/CHANGELOG.md
release_files=("$gradle_file" "$changelog")
apk_src=app/build/outputs/apk/release/app-release.apk
apk="ShutterDown-$tag.apk"
receipt="app/build/release-artifacts/$tag.receipt"
github=https://github.com
api=https://api.github.com
uploads=https://uploads.github.com
# Target GitHub repository (owner/name) is derived from the `origin` remote; see repo_from_url below.
repo=

note=$(awk -v tag="$tag" '
    /^##[[:blank:]]/ {
        heading = $0
        sub(/^##[[:blank:]]+/, "", heading)
        sub(/[[:space:]]+$/, "", heading)
        section = (heading == tag || index(heading, tag "（") == 1 ||
                   index(heading, tag "(") == 1 || index(heading, tag " ") == 1)
        if (section) count++
        next
    }
    section && (content || /[^[:space:]]/) { print; content = 1 }
    END { if (count != 1 || !content) exit 1 }
' "$changelog") || die "$changelog 应有且仅有一个非空的 ## $tag 小节。"
note_source="$changelog 的 ## $tag 小节"
if [[ -n "$note_file" ]]; then
    note=$override_note
    note_source=$note_file
fi
# 空标题或占位文字不是可发布的说明；在 dry-run 阶段也要停止。
printf '%s\n' "$note" | python3 -c '
import re, sys
text = sys.stdin.read()
for line in text.splitlines():
    if re.match(r"^\s*#+(?:\s|$)", line):
        continue
    line = re.sub(r"^\s*(?:#+\s*|[-*+]\s*|\d+[.)]\s*)", "", line).strip()
    if not line or re.fullmatch(r"(?i)(?:todo|tbd|待补充|待填写|占位|暂无|n/?a|[.。…—_-]+)[.!。…\s]*", line):
        continue
    if re.fullmatch(r"[\W_]+", line):
        continue
    sys.exit(0)
sys.exit(1)
' || die '发布说明为空或仅含占位文字，请先填写并核对。'

read_version() {
    awk '
        /^[[:blank:]]*versionName[[:blank:]]*=[[:blank:]]*"[0-9.]+"[[:blank:]]*$/ {
            split($0, fields, /"/); name = fields[2]; names++
        }
        /^[[:blank:]]*versionCode[[:blank:]]*=[[:blank:]]*[0-9]+[[:blank:]]*$/ {
            sub(/.*=[[:blank:]]*/, ""); sub(/[[:blank:]]*$/, ""); code = $0; codes++
        }
        END {
            if (names != 1 || codes != 1 || code !~ /^[1-9][0-9]*$/ || code + 0 > 2100000000) exit 1
            print name, code
        }
    ' "$@"
}

branch=$(git symbolic-ref --quiet --short HEAD) || die '请在发版分支上运行。'
head_sha=$(git rev-parse --verify HEAD)
head_version=$(git show "$head_sha:$gradle_file" | read_version) || die '无法读取 HEAD 的应用版本。'
work_version=$(read_version "$gradle_file") || die "无法读取 $gradle_file 的应用版本。"
read -r head_name head_code <<< "$head_version"
work_name=${work_version%% *}
[[ "$head_name" =~ $version_pattern && "$work_name" =~ $version_pattern ]] ||
    die "$gradle_file 中的 versionName 格式无效。"

check_worktree() {
    local status excludes=() file
    if [[ "$head_name" != "$ver" ]]; then
        for file in "${release_files[@]}"; do
            excludes+=(":(exclude)$file")
        done
    fi
    status=$(git --no-optional-locks status --porcelain --untracked-files=all -- . "${excludes[@]}")
    [[ -z "$status" ]] || die '请先整理工作区。新版本只允许版本文件和 CHANGELOG 有待提交改动，续传需要干净工作区。'
}

check_worktree

local_tag_sha=
if git show-ref --verify --quiet "$tag_ref"; then
    local_tag_sha=$(git rev-parse --verify "$tag_ref^{commit}") || die "本地 $tag 无法解析到提交。"
fi

# 补发：发版记录已存在而 HEAD 已前进。沿用记录中的提交与保留的
# APK，只核对并补齐远端 Release 和附件，不构建、不提交、不推送分支。
republish=false
sha=$head_sha
if [[ -f "$receipt" && ! -L "$receipt" ]] && [[ "$(<"$receipt")" != "$head_sha "* ]]; then
    republish=true
    sha=$(awk '{print $1; exit}' "$receipt")
    [[ "$sha" =~ ^[0-9a-f]{40}$ ]] || die '发版记录中的提交无效，请先核对保留的产物。'
    [[ "$local_tag_sha" == "$sha" ]] || die "本地 $tag 须指向发版记录的提交，才能补发。"
fi

if ! $republish; then
    if [[ -n "$local_tag_sha" ]]; then
        [[ "$head_name" == "$ver" && "$local_tag_sha" == "$head_sha" ]] ||
            die "本地 $tag 与当前版本的 HEAD 不一致。"
    fi
    new_code=$head_code
    if [[ "$head_name" != "$ver" ]]; then
        [[ "$(printf '%s\n' "$head_name" "$ver" | LC_ALL=C sort -V | tail -n 1)" == "$ver" ]] ||
            die "目标版本 $ver 低于当前版本 $head_name。"
        (( head_code < 2100000000 )) || die 'versionCode 已达上限。'
        new_code=$((head_code + 1))
        [[ "$work_version" == "$head_version" || "$work_version" == "$ver $new_code" ]] ||
            die "版本文件应保持 $head_name ($head_code)，或更新为 $ver ($new_code)。"
    fi
fi

# 目标仓库不写死：从 origin 的读取/推送地址解析 GitHub owner/name，两者须一致。
repo_from_url() {
    # Accept https://github.com/owner/name with optional ".git"/trailing slash, or
    # git@github.com:owner/name. POSIX ERE has no lazy quantifiers, so strip the
    # suffixes first and then match strictly.
    local url="${1%/}"
    url="${url%.git}"
    url="${url%/}"
    [[ "$url" =~ ^(https://github\.com/|git@github\.com:)([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)$ ]] &&
        printf '%s' "${BASH_REMATCH[2]}"
}

origin_fetch=$(git remote get-url --all origin) || die '未配置 origin 远端：请先把 origin 指向目标 GitHub 仓库。'
origin_push=$(git remote get-url --push --all origin) || die '无法读取 origin 的推送地址。'
repo_fetch=$(repo_from_url "$origin_fetch") || die 'origin 的读取地址须为 GitHub 仓库（https://github.com/owner/name 或 git@github.com:owner/name）。'
repo_push=$(repo_from_url "$origin_push") || die 'origin 的推送地址须为 GitHub 仓库（https://github.com/owner/name 或 git@github.com:owner/name）。'
[[ "$repo_fetch" == "$repo_push" ]] || die 'origin 的读取与推送地址须指向同一 GitHub 仓库。'
repo=$repo_fetch
releases="$api/repos/$repo/releases"

if $dry_run; then
    printf 'Dry-run %s，分支 %s，HEAD %s\n' "$tag" "$branch" "$head_sha"
    printf '目标仓库：%s\n发布说明来源：%s\n' "$repo" "$note_source"
    if $republish; then
        printf '补发 %s：发版提交 %s，沿用保留的 %s 与发版记录。\n' "$tag" "$sha" "$apk"
        printf '计划：核对 origin 的 %s 与保留的 APK，必要时补齐 GitHub Release 和附件。\n' "$tag_ref"
    else
        printf '应用版本 %s (%s) -> %s (%s)\n' "$head_name" "$head_code" "$ver" "$new_code"
        printf '计划：验证构建与签名，记录 %s 的大小和 SHA-256，必要时提交 %s。\n' "$apk" "${release_files[*]}"
        printf '计划：核对 origin 的 %s，必要时仅推送当前分支与该 tag，再核对 GitHub Release 和 APK。\n' "$tag_ref"
    fi
    exit 0
fi

remote_tag_commit() {
    local refs
    refs=$(git ls-remote --tags origin "$tag_ref" "$tag_ref^{}") || return 1
    # An annotated tag advertises both the tag object and its peeled commit.
    awk -v ref="$tag_ref" '
        $2 == ref { direct = $1 }
        $2 == ref "^{}" { peeled = $1 }
        END { if (direct != "") print (peeled != "" ? peeled : direct) }
    ' <<< "$refs"
}

remote_sha=$(remote_tag_commit) || die "无法查询远端 $tag。"
if [[ -n "$remote_sha" ]]; then
    [[ "$remote_sha" == "$sha" && ( $republish || "$head_name" == "$ver" ) ]] ||
        die "远端 $tag 与发版提交不一致。"
elif $republish; then
    die "远端缺少 $tag，补发前请先核对并手动推送该 tag。"
fi

apk_facts() {
    local size hash
    size=$(stat -c %s -- "$1") || return 1
    hash=$(sha256sum -- "$1") || return 1
    printf '%s %s\n' "$size" "${hash%% *}"
}

verify_build() {
    bash scripts/verify.sh --release
}

if [[ -e "$receipt" || -L "$receipt" ]]; then
    [[ ( $republish || "$head_name" == "$ver" ) && -f "$receipt" && ! -L "$receipt" ]] ||
        die '已有该版本的发版记录，请从对应提交续传。'
    [[ ! -L "$apk" ]] || die '保留的 APK 须为实际文件。'
    facts=$(apk_facts "$apk") || die '未找到上次发版保留的 APK。'
    [[ "$(<"$receipt")" == "$sha $facts" ]] ||
        die '上次发版的提交或 APK 与记录不符，请先核对保留的产物。'
else
    if [[ "$work_name" != "$ver" ]]; then
        sed -i -E \
            -e "s/^([[:blank:]]*versionName[[:blank:]]*=[[:blank:]]*)\"[0-9.]+\"([[:blank:]]*)$/\\1\"$ver\"\\2/" \
            -e "s/^([[:blank:]]*versionCode[[:blank:]]*=[[:blank:]]*)[0-9]+([[:blank:]]*)$/\\1$new_code\\2/" "$gradle_file"
    fi
    files_before_build=$(git hash-object -- "${release_files[@]}")
    verify_build
    check_worktree
    [[ "$(git rev-parse HEAD)" == "$head_sha" && "$(git symbolic-ref --quiet --short HEAD)" == "$branch" &&
       "$(git hash-object -- "${release_files[@]}")" == "$files_before_build" ]] ||
        die '验证期间发版分支、提交或文件发生变化，请重新核对。'

    [[ -f keystore.properties && -s "$apk_src" ]] || die "缺少 release 签名配置或签名产物 $apk_src。"
    sdk_dir=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
    if ! signer=$(command -v apksigner); then
        [[ -n "$sdk_dir" ]] || die '请设置 ANDROID_HOME 或将 apksigner 加入 PATH。'
        signer=$(compgen -G "$sdk_dir/build-tools/*/apksigner" | sort -V | tail -n 1) ||
            die 'Android SDK Build Tools 中缺少 apksigner。'
    fi
    "$signer" verify "$apk_src"
    python3 - "${apk_src%/*}/output-metadata.json" "${apk_src##*/}" "$ver" "$new_code" <<'PY'
import json
import sys

path, filename, version, code = sys.argv[1:]
with open(path, encoding="utf-8") as metadata:
    outputs = json.load(metadata)["elements"]
if not any(output["outputFile"] == filename and output["versionName"] == version
           and output["versionCode"] == int(code) for output in outputs):
    sys.exit("release APK 的构建版本与计划不一致。")
PY
    facts=$(apk_facts "$apk_src")
    if [[ ! -e "$apk" && ! -L "$apk" ]]; then
        cp --no-clobber -- "$apk_src" "$apk"
    fi
    [[ ! -L "$apk" && "$(apk_facts "$apk")" == "$facts" ]] ||
        die "已保留的 $apk 与本次构建不同，请先核对。"
fi
read -r apk_size apk_sha <<< "$facts"
printf '签名 APK %s/%s\n大小 %s 字节\nSHA-256 %s\n' "$PWD" "$apk" "$apk_size" "$apk_sha"

if ! $republish; then
    sha=$head_sha
    if [[ "$head_name" != "$ver" ]]; then
        git diff --check HEAD -- "${release_files[@]}"
        git add -- "${release_files[@]}"
        expected_tree=$(git write-tree)
        git commit --only -m "$ver: $summary" -- "${release_files[@]}"
        sha=$(git rev-parse HEAD)
        [[ "$(git rev-parse "$sha^{tree}")" == "$expected_tree" &&
           "$(git rev-parse "$sha^")" == "$head_sha" ]] ||
            die '发版提交与通过门禁的文件不一致。'
    fi
fi

umask 077
tmp_dir=$(mktemp -d)
trap 'rm -rf -- "$tmp_dir"' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
if [[ ! -f "$receipt" ]]; then
    mkdir -p -- "${receipt%/*}"
    printf '%s %s\n' "$sha" "$facts" > "$receipt"
fi

# 只取首行并消费其余输出，避免 pipefail 把凭证命令的额外输出当成失败。
# 凭证优先取环境变量 GITHUB_TOKEN，否则读取本机 gh 的登录态；仅经临时 header 文件传给 curl。
unset github_token
github_token=${GITHUB_TOKEN:-}
if [[ -z "$github_token" ]]; then
    github_token=$(gh auth token 2>/dev/null | { head -n 1; cat >/dev/null; }) ||
        die '无法读取发版凭证，请设置 GITHUB_TOKEN 或先执行 gh auth login。'
fi
[[ "$github_token" =~ ^[A-Za-z0-9._~-]+$ ]] || die '发版凭证首行格式无效。'
# bearer 仅供下载端点使用；auth 另含 API 版本与 Accept，不能与 octet-stream 混用。
printf 'Authorization: Bearer %s\n' "$github_token" > "$tmp_dir/bearer"
{ cat "$tmp_dir/bearer"; printf 'X-GitHub-Api-Version: 2022-11-28\nAccept: application/vnd.github+json\n'; } > "$tmp_dir/auth"
unset github_token

request() {
    # -q 关闭本机 curl 配置，响应体仅写入文件。
    curl -q --silent --show-error --proto '=https' --connect-timeout 15 --max-time 600 \
        --header "@$tmp_dir/auth" --write-out '%{http_code}' "$@"
}

check_remote_tag() {
    remote_sha=$(remote_tag_commit) || die "无法核对远端 $tag。"
    [[ "$remote_sha" == "$sha" ]] || die "远端 $tag 与发版提交不一致。"
}

# 私有仓库对无权访问同样返回 404，先确认凭证能访问仓库，再区分 Release 缺失。
http_status=$(request --output "$tmp_dir/repo.json" "$api/repos/$repo") || die '查询 GitHub 仓库失败。'
[[ "$http_status" == 200 ]] || die "查询 GitHub 仓库返回 HTTP $http_status，请核对 gh 凭证与仓库权限。"

get_release() {
    http_status=$(request --output "$tmp_dir/release.json" "$releases/tags/$tag") ||
        die '查询 GitHub Release 失败。'
    case "$http_status" in
        200|404) ;;
        *) die "查询 GitHub Release 返回 HTTP $http_status。" ;;
    esac
}

get_release
if [[ -z "$remote_sha" ]]; then
    [[ "$http_status" == 404 ]] || die "GitHub Release 已存在，但远端缺少 $tag，请人工核对。"
    if [[ -z "$local_tag_sha" ]]; then
        git tag -a "$tag" "$sha" -m "$tag: $summary"
    fi
    git push --atomic --no-follow-tags --recurse-submodules=no origin "$sha:refs/heads/$branch" "$tag_ref:$tag_ref"
    check_remote_tag
    get_release
else
    check_remote_tag
fi

if [[ "$http_status" == 404 ]]; then
    printf '%s' "$note" | python3 -c '
import json, sys
tag, commit = sys.argv[1:]
print(json.dumps(dict(tag_name=tag, target_commitish=commit, name=tag, body=sys.stdin.read())))
' "$tag" "$sha" > "$tmp_dir/create.json"
    http_status=$(request --output "$tmp_dir/result.json" --header 'Content-Type: application/json' \
        --data-binary "@$tmp_dir/create.json" "$releases") || die '创建 Release 中断，请重跑以核对当前状态。'
    [[ "$http_status" == 201 ]] || die "创建 Release 返回 HTTP $http_status，请重跑以核对当前状态。"
    get_release
fi

inspect_release() {
    [[ "$http_status" == 200 ]] || die "GitHub 尚未返回 $tag 的 Release。"
    local info
    info=$(python3 - "$tmp_dir/release.json" "$tag" "$apk" "$apk_size" <<'PY'
import json
import re
import sys

path, tag, filename, size = sys.argv[1:]
with open(path, encoding="utf-8") as response:
    release = json.load(response)
release_id = release.get("id")
target = release.get("target_commitish", "")
assets = release.get("assets")
if (type(release_id) is not int or release_id < 1 or release.get("tag_name") != tag
        or release.get("draft") is not False or not isinstance(target, str) or not target
        or not isinstance(assets, list)):
    sys.exit("Release 元数据不符，请人工核对。")

matches = [asset for asset in assets if asset.get("name") == filename]
if len(matches) > 1:
    sys.exit("Release 有多个同名 APK，请人工核对。")

print(release_id)
print(target)
if matches:
    asset = matches[0]
    if asset.get("size") != int(size):
        sys.exit("同名 APK 大小与本地记录不符，请人工核对。")
    digest = asset.get("digest") or ""
    asset_id = asset.get("id")
    if re.fullmatch(r"sha256:[0-9a-f]{64}", digest):
        print(digest)
    elif type(asset_id) is int and asset_id > 0:
        # digest 缺失时只给资产 id，下载地址由 bash 经 API 换取且不回显。
        print("asset:%d" % asset_id)
    else:
        sys.exit("同名 APK 缺少可核对的 SHA-256 或下载地址，请人工核对。")
PY
    ) || die '无法确认 Release 或 APK。'
    mapfile -t release_info <<< "$info"
    [[ "${#release_info[@]}" -ge 2 ]] || die '无法确认 Release 或 APK。'
    # tag 已存在时 GitHub 可能回显分支名而非 SHA，提交关联以远端 tag 剥离结果为准。
    [[ ! "${release_info[1]}" =~ ^[0-9a-f]{7,64}$ || "$sha" == "${release_info[1]}"* ]] ||
        die 'Release 的 target_commitish 与发版提交不一致。'
}

inspect_release
if [[ -z "${release_info[2]:-}" ]]; then
    check_remote_tag
    http_status=$(request --output "$tmp_dir/result.json" --header 'Content-Type: application/octet-stream' \
        --data-binary "@$apk" "$uploads/repos/$repo/releases/${release_info[0]}/assets?name=$apk") ||
        die '上传 APK 中断，请重跑以核对当前状态。'
    [[ "$http_status" == 201 ]] || die "上传 APK 返回 HTTP $http_status，请重跑以核对当前状态。"
    get_release
    inspect_release
fi

asset_proof=${release_info[2]:-}
case "$asset_proof" in
    "sha256:$apk_sha") ;;
    asset:*)
        # 签名下载地址只留在内存，不落盘不回显；下载本身不带凭证。
        download=$(curl -q --silent --show-error --proto '=https' --connect-timeout 15 --max-time 600 \
            --header "@$tmp_dir/bearer" --header 'X-GitHub-Api-Version: 2022-11-28' \
            --header 'Accept: application/octet-stream' --output "$tmp_dir/download.apk" \
            --write-out '%{http_code} %{redirect_url}' \
            "$api/repos/$repo/releases/assets/${asset_proof#asset:}") || die '下载 APK 校验失败。'
        read -r http_status location <<< "$download"
        if [[ "$http_status" == 302 ]]; then
            [[ "$location" =~ ^https:// ]] || die '下载地址无效，请人工核对。'
            http_status=$(curl -q --silent --show-error --proto '=https' --location --max-redirs 3 \
                --proto-redir '=https' --connect-timeout 15 --max-time 600 \
                --output "$tmp_dir/download.apk" --write-out '%{http_code}' "$location") ||
                die '下载 APK 校验失败。'
        fi
        [[ "$http_status" == 200 && "$(apk_facts "$tmp_dir/download.apk")" == "$facts" ]] ||
            die '已发布的 APK 与本地记录不符，请人工核对。'
        ;;
    *) die '发布附件缺失或 SHA-256 不符，请人工核对。' ;;
esac
check_remote_tag
printf '发版完成 %s @ %s\n' "$tag" "$sha"
