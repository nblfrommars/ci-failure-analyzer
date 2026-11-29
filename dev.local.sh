#!/usr/bin/env bash
# Chạy dự án bằng JDK 21, không đụng tới Java 11 mặc định của máy.
export JAVA_HOME="/c/Program Files/Eclipse Adoptium/jdk-21.0.7.6-hotspot"
export PATH="$JAVA_HOME/bin:$PATH"

cd "$(dirname "$0")" || exit 1

docker compose up -d

if [ $# -eq 0 ]; then
  set -- spring-boot:run
fi
./mvnw "$@"