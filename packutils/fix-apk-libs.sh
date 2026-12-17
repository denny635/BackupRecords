#!/bin/bash

set -uo pipefail

APP_DIR=${1:?用法：$0 APK目录}

# 转成绝对路径，避免后面 cd 到临时目录后相对路径失效
APP_DIR=$(cd "$APP_DIR" && pwd) || exit 1

shopt -s nullglob

# 支持的 ABI：「split 文件名中的 ABI 名」:「APK 内 lib 目录名」
# 例如 split_config.armeabi_v7a.apk 对应 lib/armeabi-v7a/
ABI_SPLITS=(
  "arm64_v8a:arm64-v8a"
  "armeabi_v7a:armeabi-v7a"
)

# lib 目录名 -> 对应 split APK 的绝对路径
declare -A TARGET_BY_ABI=()
TARGETS=()

for pair in "${ABI_SPLITS[@]}"; do
  split_abi=${pair%%:*}
  abi_dir=${pair#*:}
  apk="${APP_DIR}/split_config.${split_abi}.apk"
  if [ -f "$apk" ]; then
    TARGET_BY_ABI["$abi_dir"]=$apk
    TARGETS+=("$apk")
  fi
done

if [ "${#TARGETS[@]}" -eq 0 ]; then
  echo "未找到 split_config.arm64_v8a.apk 或 split_config.armeabi_v7a.apk" >&2
  exit 1
fi

is_target() {
  local f=$1 t
  for t in "${TARGETS[@]}"; do
    [ "$f" = "$t" ] && return 0
  done
  return 1
}

for src in "$APP_DIR"/*.apk; do
  [ -f "$src" ] || continue

  # 跳过作为目标的 split APK，它们自身的库保持不动
  is_target "$src" && continue

  name=${src##*/}

  # 该 APK 里 lib/ 下的实际文件（排除目录条目）
  lib_count=$(unzip -Z1 "$src" 'lib/*' 2>/dev/null | grep -vc '/$' || true)
  [ "${lib_count:-0}" -eq 0 ] && continue

  moved=0

  # 按 ABI 把库移动到各自的目标 split
  for abi_dir in "${!TARGET_BY_ABI[@]}"; do
    target=${TARGET_BY_ABI[$abi_dir]}

    abi_count=$(unzip -Z1 "$src" "lib/${abi_dir}/*" 2>/dev/null | grep -vc '/$' || true)
    [ "${abi_count:-0}" -gt 0 ] || continue

    echo "移动 lib/${abi_dir}/：$name -> ${target##*/}（${abi_count} 个文件）"

    work=$(mktemp -d) || exit 1

    if ! unzip -q -o "$src" "lib/${abi_dir}/*" -d "$work"; then
      echo "解压失败：$src（lib/${abi_dir}/）" >&2
      rm -rf "$work"
      continue
    fi

    # 从 work 目录打包，保证包内路径是 lib/... 而不是绝对路径；
    # target 已转成绝对路径，因此 cd 之后仍然有效。
    if ! (cd "$work" && zip -q -r "$target" "lib/${abi_dir}"); then
      echo "写入目标 APK 失败：$target" >&2
      rm -rf "$work"
      continue
    fi

    rm -rf "$work"
    moved=1
  done

  if [ "$moved" -eq 0 ]; then
    echo "移除 lib/：$name（没有可迁移到目标 split 的库）"
  fi

  # 源 APK 中所有 lib（包括未迁移的 ABI）都必须移除
  zip -q -d "$src" 'lib/*' 'lib/' >/dev/null 2>&1 || zip -q -d "$src" 'lib/*' >/dev/null 2>&1
done

echo "完成：${TARGETS[*]##*/}"
