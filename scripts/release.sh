#!/bin/sh
# 在构建服务器上执行：把 release APK 和 latest.json 上传到 S3（rclone 远端 rains3b: 新桶、rains3: 旧桶，凭据只在服务器上）。
# 用法：scripts/release.sh "更新说明"
set -e
cd "$(dirname "$0")/.."
NOTES=${1:-""}
VC=$(grep '^versionCode=' version.properties | cut -d= -f2)
VN=$(grep '^versionName=' version.properties | cut -d= -f2)
APK=app/build/outputs/apk/release/app-release.apk
[ -f "$APK" ] || { echo "找不到 $APK，先构建"; exit 1; }
# 发布前核对安装包本身：包名、版本号必须和 version.properties 一致，且不能是 debug 签名
# （构建失败时服务器上可能还留着上一版的 APK，不能把它当新版发出去）
BT=$(ls -d /opt/android-sdk/build-tools/* | sort -V | tail -1)
BADGING=$("$BT/aapt2" dump badging "$APK" | head -1)
echo "$BADGING" | grep -Fq "name='com.wristai'" || { echo "包名不对：$BADGING"; exit 1; }
echo "$BADGING" | grep -Fq "versionCode='$VC'" || { echo "APK 的 versionCode 不是 $VC：$BADGING"; exit 1; }
echo "$BADGING" | grep -Fq "versionName='$VN'" || { echo "APK 的 versionName 不是 $VN：$BADGING"; exit 1; }
CERT=$("$BT/apksigner" verify --print-certs "$APK") || { echo "签名校验失败"; exit 1; }
echo "$CERT" | grep -Fq "CN=Android Debug" && { echo "这是 debug 签名的包，不能发布"; exit 1; }
NAME="wristai-$VN.apk"
SHA=$(sha256sum "$APK" | cut -d' ' -f1)
SIZE=$(stat -c %s "$APK")
python3 - "$VC" "$VN" "$NAME" "$SHA" "$SIZE" "$NOTES" > /tmp/wristai-latest.json <<'PY'
import json, sys
vc, vn, name, sha, size, notes = sys.argv[1:7]
print(json.dumps({"versionCode": int(vc), "versionName": vn, "apk": name,
                  "sha256": sha, "size": int(size), "notes": notes}, ensure_ascii=False))
PY
# 主发布地址：新桶 mumu（cn-nb2，只有 wristai/ 前缀公开可读）
rclone copyto "$APK" "rains3b:mumu/wristai/$NAME"
rclone copyto "$APK" "rains3b:mumu/wristai/latest.apk"
rclone copyto /tmp/wristai-latest.json "rains3b:mumu/wristai/latest.json"
# 过渡：0.5.0 及以前的版本还在旧桶检查更新，同步一份让它们能升级到新地址的版本
{
  rclone copyto "$APK" "rains3:muvmu/wristai/$NAME" &&
  rclone copyto "$APK" "rains3:muvmu/wristai/latest.apk" &&
  rclone copyto /tmp/wristai-latest.json "rains3:muvmu/wristai/latest.json"
} || echo "（旧桶同步失败，忽略）"
echo "已发布 $VN ($VC)"
echo "https://mumu.cn-nb2.rains3.com/wristai/latest.apk"
echo "https://mumu.cn-nb2.rains3.com/wristai/$NAME"
