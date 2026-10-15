#!/bin/sh
# 在构建服务器上执行：把 release APK 和 latest.json 上传到 S3（rclone 远端 rains3:，凭据只在服务器上）。
# 用法：scripts/release.sh "更新说明"
set -e
cd "$(dirname "$0")/.."
NOTES=${1:-""}
VC=$(grep '^versionCode=' version.properties | cut -d= -f2)
VN=$(grep '^versionName=' version.properties | cut -d= -f2)
APK=app/build/outputs/apk/release/app-release.apk
[ -f "$APK" ] || { echo "找不到 $APK，先构建"; exit 1; }
NAME="wristai-$VN.apk"
SHA=$(sha256sum "$APK" | cut -d' ' -f1)
SIZE=$(stat -c %s "$APK")
python3 - "$VC" "$VN" "$NAME" "$SHA" "$SIZE" "$NOTES" > /tmp/wristai-latest.json <<'PY'
import json, sys
vc, vn, name, sha, size, notes = sys.argv[1:7]
print(json.dumps({"versionCode": int(vc), "versionName": vn, "apk": name,
                  "sha256": sha, "size": int(size), "notes": notes}, ensure_ascii=False))
PY
rclone copyto "$APK" "rains3:muvmu/wristai/$NAME"
rclone copyto "$APK" "rains3:muvmu/wristai/latest.apk"
rclone copyto /tmp/wristai-latest.json "rains3:muvmu/wristai/latest.json"
echo "已发布 $VN ($VC)"
echo "https://muvmu.cn-nb1.rains3.com/wristai/latest.apk"
echo "https://muvmu.cn-nb1.rains3.com/wristai/$NAME"
