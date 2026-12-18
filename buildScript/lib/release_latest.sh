#!/bin/bash

# 算 release.yml 里 gh release create 的 Latest / 预发布标志，每行输出一个。
# 用法：release_latest.sh <tag> [y]；第二个参数为 y 表示预发布。查询用环境变量 GH_REPO、GH_TOKEN。
#
# 要在删除旧 release 之前算：删了再查，重跑当前正式版时查到的是上一版。
# 只有不低于当前 Latest 的正式版才标 Latest，重跑旧 tag 不会顶掉它。
# 只有确认还没有任何正式 release（查询返回 HTTP 404）才按首发处理；超时、权限、服务端错误等
# 其他查询失败直接以非零退出，发布中止、现有 release 保持原样，不能当成首发把旧版标成 Latest。
# 预发布在创建时就带 --prerelease：事后再改的话，发布后到改完之间它是正式 release，会短暂顶掉 Latest

set -euo pipefail

TAG="${1:?usage: release_latest.sh <tag> [y]}"
PRERELEASE="${2:-}"

if [ "$PRERELEASE" = "y" ]; then
  printf '%s\n' --latest=false --prerelease
  exit 0
fi

ERR=$(mktemp)
trap 'rm -f "$ERR"' EXIT
# gh api 失败时 stdout 也会带出错误响应的 JSON，只有成功时才用它的输出
if CURRENT=$(gh api "repos/$GH_REPO/releases/latest" --jq .tag_name 2> "$ERR"); then
  :
elif grep -q '(HTTP 404)' "$ERR"; then
  CURRENT=""
else
  echo "cannot query the latest release of $GH_REPO; aborting so the existing release is kept: $(head -c 300 "$ERR")" >&2
  exit 1
fi

if [ -z "$CURRENT" ] || [ "$(printf '%s\n%s\n' "$CURRENT" "$TAG" | sort -V | tail -n 1)" = "$TAG" ]; then
  echo --latest=true
else
  echo --latest=false
fi
