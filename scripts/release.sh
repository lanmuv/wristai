#!/bin/sh
# 开发机上执行：把服务器上签好的安装包和 latest.json 发布到对象存储（rclone 凭据只在服务器上），再发到 GitHub Release。
# 用法：scripts/release.sh "更新说明" [GitHub 上的说明.md]    先用 scripts/sign.sh 取包
set -e
cd "$(dirname "$0")/.."
VC=$(grep '^versionCode=' version.properties | cut -d= -f2)
VN=$(grep '^versionName=' version.properties | cut -d= -f2)
# 更新说明走标准输入，不拼进远程命令
printf '%s' "${1:-}" | ~/bsh "VC='$VC' VN='$VN' sh -c '$(cat <<'X'
set -e
cat > /tmp/wristai-notes.txt
NAME=wristai-$VN.apk
APK=/root/wristai-out/$NAME
[ -f "$APK" ] || { echo "找不到 $APK，先运行 scripts/sign.sh"; exit 1; }
# 发布前核对安装包本身：包名、版本号、签名，不能把上一版或别的签名的包发出去
BT=$(ls -d /opt/android-sdk/build-tools/* | sort -V | tail -1)
B=$("$BT/aapt2" dump badging "$APK" | head -1 | tr "\047" "\042")
for want in "name=\"com.wristai\"" "versionCode=\"$VC\"" "versionName=\"$VN\""; do
  echo "$B" | grep -Fq "$want" || { echo "安装包不符（$want）：$B"; exit 1; }
done
"$BT/apksigner" verify --print-certs "$APK" | grep -Fq a32707a8e078b1f00628e77faccb5a79196bc22aafc6892d459e91afd65223fb || { echo "签名不是正式密钥"; exit 1; }
SHA=$(sha256sum "$APK" | cut -d" " -f1)
SIZE=$(stat -c %s "$APK")
python3 -c "
import json, sys
vc, vn, name, sha, size = sys.argv[1:]
print(json.dumps({\"versionCode\": int(vc), \"versionName\": vn, \"apk\": name, \"sha256\": sha,
                  \"size\": int(size), \"notes\": open(\"/tmp/wristai-notes.txt\").read()}, ensure_ascii=False))
" "$VC" "$VN" "$NAME" "$SHA" "$SIZE" > /tmp/wristai-latest.json
# 清单最后传，避免先看到新版本却还下载不到
DEST=rains3b:mumu/wristai
rclone copyto "$APK" "$DEST/$NAME"
rclone copyto "$APK" "$DEST/latest.apk"
rclone copyto /tmp/wristai-latest.json "$DEST/latest.json"
echo "已发布 $VN ($VC)"
X
)'"
scripts/github-release.sh "${2:-}"
