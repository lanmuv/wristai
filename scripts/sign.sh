#!/bin/sh
# 开发机上执行：把 GitHub 给当前提交（或指定的提交）打好的安装包放到服务器上，准备测试和发布。
# 用法：scripts/sign.sh [提交]
# 主分支的包在 GitHub 上已经签好；别的分支拿不到密钥，在服务器上签（/root/wristai-signing）。
# 签好的放在服务器 /root/wristai-out/wristai-<版本号>.apk。
set -e
cd "$(dirname "$0")/.."
[ -n "$1" ] || [ -z "$(git status --porcelain -- app '*.kts' '*.properties')" ] || { echo "有没提交的改动，GitHub 上的包里没有它们"; exit 1; }
SHA=$(git rev-parse "${1:-HEAD}")
VN=$(git show "$SHA:version.properties" | grep '^versionName=' | cut -d= -f2)
REPO=lanmuv/wristai
RUN=$(gh run list -R $REPO --workflow build.yml --commit "$SHA" --status success --limit 1 --json databaseId --jq '.[0].databaseId // empty')
[ -n "$RUN" ] || { echo "GitHub 上还没有 $SHA 的成功构建，用 gh run list -R $REPO 查看"; exit 1; }
DIR=$(mktemp -d)
trap 'rm -rf "$DIR"' EXIT
gh run download -R $REPO "$RUN" -n signed -D "$DIR" 2>/dev/null || gh run download -R $REPO "$RUN" -n apk -D "$DIR"
# 传完、签好再换掉旧的
~/bsh "set -e; mkdir -p /root/wristai-out; cd /root/wristai-out; trap 'rm -f new.apk new.apk.idsig' EXIT; cat > new.apk
  BT=\$(ls -d /opt/android-sdk/build-tools/* | sort -V | tail -1)
  if ! \"\$BT/apksigner\" verify --print-certs new.apk 2>/dev/null | grep -Fq a32707a8e078b1f00628e77faccb5a79196bc22aafc6892d459e91afd65223fb; then
    prop() { sed -n \"s/^\$1=//p\" /root/wristai-signing/signing.properties | tr -d '\r'; }
    export P=\"\$(prop storePassword)\" K=\"\$(prop keyPassword)\"
    \"\$BT/apksigner\" sign --ks \"\$(prop storeFile)\" --ks-key-alias \"\$(prop keyAlias)\" --ks-pass env:P --key-pass env:K new.apk
    echo 在服务器上签名
  fi
  mv new.apk wristai-$VN.apk; ls -l wristai-$VN.apk" < "$(find "$DIR" -name '*.apk')"
