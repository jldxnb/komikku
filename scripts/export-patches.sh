#!/usr/bin/env bash
#
# export-patches.sh — 把 personal 上的个人补丁导出成 .patch 文件（搬运/备份格式）
#
# 用法（在项目根目录执行，用 Git Bash）：
#   bash scripts/export-patches.sh                  # 基座 = 最新的 v* tag，输出 dist/patches
#   bash scripts/export-patches.sh v1.14.1          # 指定基座
#   bash scripts/export-patches.sh v1.14.1 out/dir  # 指定输出目录
#
# 说明：
#   * 主存储仍然是 personal 分支上的提交；这个脚本只是把补丁导出成"可搬运格式"，
#     用于跨机器复用、离线备份、或将来迁移成 patch-only 仓库。
#   * 输出目录默认 dist/patches —— dist/ 已在 .gitignore 里，不会污染仓库。
#   * 导出前请先同步基座（bash scripts/sync-upstream.sh），
#     这样导出的补丁才是"相对最新官方版本"的。

set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
REPO_DIR="$(cd -- "$SCRIPT_DIR/.." && pwd)"

cd "$REPO_DIR"

BASE="${1:-}"
if [ -z "$BASE" ]; then
  BASE="$(git tag --list 'v[0-9]*' | sort -V | tail -n 1)"
fi
if [ -z "$BASE" ]; then
  echo "找不到基座 tag，请手动传入，例如：bash scripts/export-patches.sh v1.14.1" >&2
  exit 1
fi

OUT="${2:-dist/patches}"

if ! git merge-base --is-ancestor "$BASE" personal 2>/dev/null; then
  echo "警告：$BASE 不是 personal 的祖先 —— 导出的补丁会混进官方改动的反向差异。" >&2
  echo "      建议先执行：bash scripts/sync-upstream.sh" >&2
fi

rm -f "$OUT"/*.patch 2>/dev/null || true
mkdir -p "$OUT"
git format-patch "$BASE..personal" -o "$OUT" >/dev/null

COUNT="$(ls -1 "$OUT"/*.patch 2>/dev/null | wc -l | tr -d ' ')"
echo "已导出 $COUNT 个补丁（基座 $BASE → $OUT）"
