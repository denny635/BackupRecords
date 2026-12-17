#!/bin/bash

if [ $# -eq 0 ] ; then
   echo "请输入apk所在的目录作为参数"
   exit 0
fi

cur_dir=$(cd $(dirname $0);pwd)

rm -rf ${cur_dir}/signed_out

uber-apk-signer --apks $1 \
   --ks /home/d/tool-normal-2.jks \
   --ksAlias key0 \
   --ksPass 123456 \
   --ksKeyPass 123456 \
   --out "$1"-signed \
   --allowResign

echo "签名文件已经重新签名到 "$1"-signed"
