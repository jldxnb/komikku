#!/usr/bin/env bash
#
# sync-upstream.sh — 把 personal 的基座对齐到「上游最新 release tag」
#
# 用法（在项目根目录执行，用 Git Bash）：
#   bash scripts/sync-upstream.sh --check    # 只检查：上游有没有新版本、personal 需不需要搬家（不改任何东西）
#   bash scripts/sync-upstream.sh            # 同步：master 镜像跟上上游 + personal rebase 到最新 v* tag
#   bash scripts/sync-upstream.sh v1.14.2    # 指定目标 tag
#
# 设计要点：全程**不切换分支**。
#   1. git fetch upstream --tags                → 拿到官方最新 tag，并更新上游 master 镜像
#   2. TARGET = 最新 v* tag（或手动指定）
#   3. git update-ref refs/heads/master         → 让 master 指向上游 master，但不检出它
#   4. git rebase --onto $TARGET <merge-base>   → 把 personal 的补丁整体搬到目标 tag 上
#
# 为什么搬家的目标是 tag 而不是 upstream master？
#   我们的发布流程跟的是「官方 release tag」（stable 分支的正式版）；
#   master 与 stable 的内容可能不同，搬到 master 会让本地/产物与正式版不一致。
#
# 为什么不用 "git checkout master && git merge --ff-only" 那种写法？
#   当前工作区所在的环境里，切换到目标树差异较大的分支时会静默丢失部分文件，
#   随后 rebase 会因"工作区有未暂存改动"而失败。不切分支就完全绕开了这个坑，
#   而且更快、更简单。相关说明见本地 .local/ 文档。
#
# 前提：工作区必须干净；且当前不能停在 master 上（master 是上游镜像，不承载改动）。

set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
REPO_DIR="$(cd -- "$SCRIPT_DIR/.." && pwd)"

UPSTREAM_REMOTE="upstream"
MIRROR_BRANCH="upstream-master"
BASE_BRANCH="master"
WORK_BRANCH="personal"

CHECK_ONLY=0
TARGET_TAG=""
for arg in "$@"; do
  case "$arg" in
    --check) CHECK_ONLY=1 ;;
    -*)      printf '未知参数：%s\n' "$arg" >&2; exit 1 ;;
    *)       TARGET_TAG="$arg" ;;
  esac
done

if [ ! -d "$REPO_DIR/.git" ]; then
  printf '找不到仓库：%s\n' "$REPO_DIR" >&2
  exit 1
fi

cd "$REPO_DIR"

# ---- 0. 前置检查 ----
CURRENT_BRANCH="$(git branch --show-current)"

if [ "$CURRENT_BRANCH" = "$BASE_BRANCH" ]; then
  printf '你当前停在 %s 上，而它是上游镜像，不承载任何改动。\n' "$BASE_BRANCH"
  printf '请先切到工作分支再同步：git checkout %s\n' "$WORK_BRANCH"
  exit 1
fi

if [ -n "$(git status --porcelain)" ]; then
  printf '！！工作区有未提交的改动，先 commit 或 stash 再同步：\n'
  git status --short
  exit 1
fi

# ---- 1. 拉取上游（tag + master 镜像）----
printf '==> 拉取 %s ...\n' "$UPSTREAM_REMOTE"
git fetch "$UPSTREAM_REMOTE" --tags --prune

if [ -z "$TARGET_TAG" ]; then
  TARGET_TAG="$(git tag --list 'v[0-9]*' | sort -V | tail -n 1)"
fi
if [ -z "$TARGET_TAG" ]; then
  printf '找不到 v* tag，可手动指定：bash scripts/sync-upstream.sh v1.14.2\n' >&2
  exit 1
fi
if ! git rev-parse -q --verify "refs/tags/$TARGET_TAG" > /dev/null; then
  printf 'tag 不存在：%s\n' "$TARGET_TAG" >&2
  exit 1
fi

OLD_MASTER="$(git rev-parse "$BASE_BRANCH")"
if git rev-parse -q --verify "refs/heads/$MIRROR_BRANCH" > /dev/null; then
  NEW_MASTER="$(git rev-parse "refs/heads/$MIRROR_BRANCH")"
elif git rev-parse -q --verify "refs/remotes/$UPSTREAM_REMOTE/master" > /dev/null; then
  NEW_MASTER="$(git rev-parse "refs/remotes/$UPSTREAM_REMOTE/master")"
else
  git fetch "$UPSTREAM_REMOTE" master
  NEW_MASTER="$(git rev-parse FETCH_HEAD)"
fi
TARGET_SHA="$(git rev-parse "$TARGET_TAG")"
CURRENT_BASE="$(git merge-base "$CURRENT_BRANCH" "$TARGET_TAG")"

printf '==> 目标版本：%s（%s）\n' "$TARGET_TAG" "$(git rev-parse --short "$TARGET_SHA")"
printf '==> %s 当前基座：%s\n' "$CURRENT_BRANCH" "$(git rev-parse --short "$CURRENT_BASE")"

NEEDED=1
if [ "$CURRENT_BASE" = "$TARGET_SHA" ]; then
  NEEDED=0
  printf '==> 已经对齐到目标版本，无需搬家。\n'
else
  printf '==> 落后目标 %s 个官方提交：\n' "$(git rev-list --count "$CURRENT_BASE..$TARGET_TAG")"
  git log --oneline --no-decorate "$CURRENT_BASE..$TARGET_TAG" | head -n 20
fi

if [ "$OLD_MASTER" != "$NEW_MASTER" ]; then
  printf '==> 上游 master 也有新提交（%s 个）—— master 镜像会一起更新，但它不参与构建。\n' \
    "$(git rev-list --count "$OLD_MASTER..$NEW_MASTER")"
fi

if [ "$CHECK_ONLY" = "1" ]; then
  printf '==> --check 模式，未做任何改动。\n'
  exit 0
fi

# ---- 2. master 镜像跟上上游（不检出 master）----
if [ "$OLD_MASTER" != "$NEW_MASTER" ]; then
  git update-ref "refs/heads/$BASE_BRANCH" "$NEW_MASTER"
  printf '==> 已更新 %s 镜像 -> %s\n' "$BASE_BRANCH" "$(git rev-parse --short "$NEW_MASTER")"
fi

if [ "$NEEDED" = "0" ]; then
  printf '==> 无需搬家，结束。\n'
  exit 0
fi

# ---- 3. 在当前分支上把补丁整体搬到目标 tag ----
OWN_COUNT="$(git rev-list --count "$CURRENT_BASE..$CURRENT_BRANCH")"
printf '==> 在 %s 上重放 %s 个自有补丁 → %s ...\n' "$CURRENT_BRANCH" "$OWN_COUNT" "$TARGET_TAG"
git rebase --onto "$TARGET_TAG" "$CURRENT_BASE" "$CURRENT_BRANCH"

printf '\n==> 同步完成。\n'
printf '    目标 tag   %s = %s\n' "$TARGET_TAG" "$(git rev-parse --short "$TARGET_TAG")"
printf '    分支       %s = %s\n' "$CURRENT_BRANCH" "$(git rev-parse --short "$CURRENT_BRANCH")"
printf '    补丁栈：\n'
git log --oneline --no-decorate "$TARGET_TAG..$CURRENT_BRANCH"

printf '\n下一步：./gradlew spotlessCheck → 单测 → :app:assembleRelease 验证；\n'
printf '        然后推送：git push --force-with-lease origin personal（历史被改写）。\n'
