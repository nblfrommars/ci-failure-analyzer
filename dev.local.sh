#!/usr/bin/env bash
# Chạy dự án bằng JDK 21, không đụng tới Java 11 mặc định của máy.
export JAVA_HOME="/c/Program Files/Eclipse Adoptium/jdk-21.0.7.6-hotspot"
export PATH="$JAVA_HOME/bin:$PATH"

cd "$(dirname "$0")" || exit 1

# Nạp cấu hình riêng của máy theo cùng định dạng KEY=VALUE như dev.local.ps1.
# Đọc giá trị dưới dạng văn bản để không thực thi nội dung .env.local.
if [[ -f .env.local ]]; then
  while IFS= read -r line || [[ -n "$line" ]]; do
    if [[ "$line" =~ ^[[:space:]]*([a-zA-Z_][a-zA-Z0-9_]*)[[:space:]]*=(.*)$ ]]; then
      name=${BASH_REMATCH[1]}
      value=${BASH_REMATCH[2]}
      value=${value#"${value%%[![:space:]]*}"}
      value=${value%"${value##*[![:space:]]}"}
      case "$value" in
        \"*\") value=${value:1:-1} ;;
        \'*\') value=${value:1:-1} ;;
      esac
      export "$name=$value"
    fi
  done < .env.local
fi

docker compose up -d

if [ $# -eq 0 ]; then
  set -- spring-boot:run
fi
./mvnw "$@"
