#!/bin/bash

set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)

if [ $# -eq 0 ]; then
  echo "用法：$0 应用目录（需包含 original-apks/ 和 base-new.apk）"
  exit 1
fi

APP_DIR=$(cd "$1" && pwd) || { echo "目录不存在：$1" >&2; exit 1; }

ORIG_DIR="${APP_DIR}/original-apks"
BASE_NEW="${APP_DIR}/base-new.apk"
OUT_DIR="${APP_DIR}/output"

# 1. 检查输入
if [ ! -d "$ORIG_DIR" ]; then
  echo "缺少目录：$ORIG_DIR" >&2
  exit 1
fi

# 20261210 12:53 新增 开始
HOOK_APK="${SCRIPT_DIR}/engine-apk/com.dcutils.dynamicmodule.hook.apk"
ENGINE_APK="${SCRIPT_DIR}/engine-apk/engine.apk"
TARGET_INSIDE="assets/lspatch/modules/com.dcutils.dynamicmodule.hook.apk"
if [ ! -f "$ENGINE_APK" ]; then
    echo "[ERROR] $ENGINE_APK not found"
    exit 1
fi

if [ -f "$HOOK_APK" ]; then
  md5_before=$(md5sum "$ENGINE_APK" | awk '{print $1}')
  # 临时构造目录结构，再 zip -u
  TMP_STAGE="./.tmp_zip_stage"
  rm -rf "$TMP_STAGE"
  mkdir -p "${TMP_STAGE}/$(dirname "$TARGET_INSIDE")"
  cp "$HOOK_APK" "${TMP_STAGE}/${TARGET_INSIDE}"

  ( cd "$TMP_STAGE" && zip -u -q "$ENGINE_APK" "$TARGET_INSIDE" )

  rm -rf "$TMP_STAGE"
  md5_after=$(md5sum "$ENGINE_APK" | awk '{print $1}')
  if [[ "$md5_before" != "$md5_after" ]] ; then
    echo "done: updated $TARGET_INSIDE inside $ENGINE_APK"
  else
    echo "not changed: updated $TARGET_INSIDE inside $ENGINE_APK"
  fi
  echo ""
  echo "ENGINE_APK pre: ${md5_before} --- ENGINE_APK after: ${md5_after}"
else 
  echo "[SKIP] $HOOK_APK not exist, no change"
fi

if [[ -f "$BASE_NEW" ]] ; then 
  rm "$BASE_NEW"
fi
echo ""

JAR_FILE="${SCRIPT_DIR}/container-builder-all.jar"
if [[ "$2" == "cleandex" ]] ; then
  JAR_FILE="${SCRIPT_DIR}/container-builder-all-cleandex.jar"
fi

java -jar "${JAR_FILE}" "${ORIG_DIR}/base.apk" -engine "${ENGINE_APK}" -dex -o "${BASE_NEW}" -f -extract -lspatch 
# -sigbypass-full -sigbypass
# 20261210 12:53 新增 结束


if [ ! -f "$BASE_NEW" ]; then
  echo "缺少文件：$BASE_NEW" >&2
  exit 1
fi

# echo "${JAR_FILE}"
# exit 0


# 2. 重建 output 目录
rm -rf "$OUT_DIR"
mkdir -p "$OUT_DIR"

# 3. 拷贝 split APK（排除 base.apk）和外层 base-new.apk
shopt -s nullglob
copied=0
for apk in "$ORIG_DIR"/*.apk; do
  [ -f "$apk" ] || continue
  name=${apk##*/}
  [ "$name" = "base.apk" ] && continue
  cp -f "$apk" "$OUT_DIR/"
  copied=$((copied + 1))
done

if [ "$copied" -eq 0 ]; then
  echo ""
  echo "警告：original-apks 中没有可用的 split APK（只有 base.apk 或为空）" >&2
fi

cp -f "$BASE_NEW" "$OUT_DIR/"
shopt -u nullglob

echo ""
echo "已拷贝到 ${OUT_DIR}："
ls -1 "$OUT_DIR"

# 4. 修复 lib 分布
echo
echo "==> 修复 lib 分布"
"$SCRIPT_DIR/fix-apk-libs.sh" "$OUT_DIR"

# 5. 签名
echo
echo "==> 签名"
"$SCRIPT_DIR/sign.sh" "$OUT_DIR"
