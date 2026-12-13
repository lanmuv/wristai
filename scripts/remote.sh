#!/bin/sh
# 开发机 → 构建服务器：同步源码并执行 Gradle 任务。
# 用法：scripts/remote.sh [gradle 任务...]   默认 assembleRelease
# 依赖开发机上的 ~/bsh（sshpass 包装，连接 buildsrv）。
set -e
cd "$(dirname "$0")/.."
REMOTE_DIR=/root/wristai-build
TASKS=${*:-assembleRelease}

tar czf - --exclude=.git --exclude=build --exclude=app/build --exclude=app/.cxx --exclude=.gradle . \
  | ~/bsh "rm -rf $REMOTE_DIR/app/src && mkdir -p $REMOTE_DIR && cd $REMOTE_DIR && tar xzf - \
      && cp /root/wristai-signing/signing.properties . \
      && printf 'sdk.dir=/opt/android-sdk\n' > local.properties"

# 先把完整日志写到文件再过滤，退出码取 Gradle 本身的（管道末尾的 tail 会把构建失败掩盖成成功）
~/bsh "cd $REMOTE_DIR && export ANDROID_HOME=/opt/android-sdk && \
  if [ -x ./gradlew ]; then G=./gradlew; else G=/opt/gradle-8.9/bin/gradle; fi; \
  \$G --console=plain $TASKS > /tmp/wristai-gradle.log 2>&1; rc=\$?; \
  grep -v -E '^(> Task|Download|\s*$)' /tmp/wristai-gradle.log | tail -80; exit \$rc"
