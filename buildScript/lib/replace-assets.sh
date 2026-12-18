#!/bin/bash

# Stage on the destination filesystem, so publishing uses directory renames
# rather than a cross-filesystem copy after the previous assets were removed.
set -e

SOURCE=$1
DESTINATION=$2
if [ -z "$SOURCE" ] || [ -z "$DESTINATION" ]; then
  echo "usage: $0 <source-dir> <destination-dir>" >&2
  exit 2
fi
PARENT=$(dirname "$DESTINATION")
mkdir -p "$PARENT"

# Two builds replacing the same directory would interleave the renames below and
# end up with "new/" nested inside the destination. mkdir is atomic on every
# runner; a lock whose recorded pid is gone is stale (SIGKILL) and reclaimed.
#
# 锁目录建好到写进 pid 之间有个空档：读不到 pid 的锁可能刚建好，也可能持有者恰好在这里被杀。
# 先等它写 pid，连续 NO_OWNER_GRACE 次都读不到（且还是同一个锁目录）才按失效处理。
# 回收时先把锁目录改名成自己独有的名字，核对改走的正是判定失效的那一把（同一个 inode、所有者没变）
# 才删；改走的是别人刚建的新锁就原样放回，两个等待者不会删掉对方的新锁。
# 读 pid 失败（文件还没写）不能让 set -e 退出整个脚本
LOCK="$PARENT/.asset-replacement.lock"
NO_OWNER_GRACE=${REPLACE_ASSETS_NO_OWNER_GRACE:-5}
lock_owner() { cat "$1/pid" 2>/dev/null || true; }
lock_inode() { ls -id "$1" 2>/dev/null | awk '{ print $1 }' || true; }
no_owner_inode=
no_owner_count=0
for _ in $(seq 1 600); do
  if mkdir "$LOCK" 2>/dev/null; then
    echo $$ > "$LOCK/pid"
    break
  fi
  inode=$(lock_inode "$LOCK")
  owner=$(lock_owner "$LOCK")
  stale=
  if [ -z "$inode" ]; then
    # 锁刚被释放，马上重试
    continue
  elif [ -z "$owner" ]; then
    if [ "$inode" = "$no_owner_inode" ]; then
      no_owner_count=$((no_owner_count + 1))
    else
      no_owner_inode=$inode
      no_owner_count=1
    fi
    [ "$no_owner_count" -gt "$NO_OWNER_GRACE" ] && stale=1
  else
    no_owner_inode=
    no_owner_count=0
    kill -0 "$owner" 2>/dev/null || stale=1
  fi
  if [ -n "$stale" ]; then
    reclaim="$PARENT/.asset-replacement.reclaim.$$"
    if mv "$LOCK" "$reclaim" 2>/dev/null; then
      if [ "$(lock_inode "$reclaim")" = "$inode" ] && [ "$(lock_owner "$reclaim")" = "$owner" ]; then
        rm -rf "$reclaim"
      elif [ ! -e "$LOCK" ]; then
        # 改走的是别人刚建的锁：放回原处
        mv "$reclaim" "$LOCK" 2>/dev/null || true
      fi
    fi
    no_owner_inode=
    no_owner_count=0
    continue
  fi
  sleep 1
done
[ "$(lock_owner "$LOCK")" = "$$" ] || { echo "asset replacement lock held by another build" >&2; exit 1; }

# A previous run killed between its two renames (SIGKILL, power loss) leaves the
# destination missing and the old assets in its staging dir: put them back before
# doing anything else, then drop every stale staging dir.
for stale in "$PARENT"/.asset-replacement.*; do
  [ -d "$stale" ] && [ "$stale" != "$LOCK" ] || continue
  if [ -d "$stale/previous" ] && [ ! -e "$DESTINATION" ]; then
    mv "$stale/previous" "$DESTINATION"
  fi
  rm -rf "$stale"
done

STAGING=$(mktemp -d "$PARENT/.asset-replacement.XXXXXX")

cleanup() {
  local status=$?
  if [ -d "$STAGING/previous" ] && [ ! -e "$DESTINATION" ]; then
    if ! mv "$STAGING/previous" "$DESTINATION"; then
      echo "failed to restore assets; previous files retained at $STAGING/previous" >&2
      # Never delete the only surviving copy when rollback itself fails.
      [ "$(lock_owner "$LOCK")" = "$$" ] && rm -rf "$LOCK"
      exit 1
    fi
  fi
  rm -rf "$STAGING"
  # 只删自己持有的锁
  [ "$(lock_owner "$LOCK")" = "$$" ] && rm -rf "$LOCK"
  exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

mkdir "$STAGING/new"
cp -R "$SOURCE/." "$STAGING/new/"
if [ -e "$DESTINATION" ]; then
  mv "$DESTINATION" "$STAGING/previous"
fi
mv "$STAGING/new" "$DESTINATION"
