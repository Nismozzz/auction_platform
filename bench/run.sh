#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
peak="${1:-32}"
seconds="${2:-3}"
run="$(date -u +%Y%m%dT%H%M%SZ)-$(uuidgen | cut -c1-8 | tr 'A-F' 'a-f')"
report="bench/reports/$run.md"
java_bin="${JAVA_HOME:+$JAVA_HOME/bin/}java"
javac_bin="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
if ! "$java_bin" -version >/dev/null 2>&1 && [[ -x /opt/homebrew/opt/openjdk@21/bin/java ]]; then
  java_bin=/opt/homebrew/opt/openjdk@21/bin/java
  javac_bin=/opt/homebrew/opt/openjdk@21/bin/javac
fi
classes="$(mktemp -d)"
trap 'rm -rf "$classes"' EXIT
docker compose exec -T mysql mysql --version
"$javac_bin" --release 21 -d "$classes" bench/src/*.java
revision="$(git rev-parse --short HEAD 2>/dev/null || printf uncommitted)"
if [[ -n "$(git status --porcelain)" ]]; then revision="$revision (working tree modified)"; fi
rc=0
"$java_bin" -cp "$classes" AuctionBench http://127.0.0.1:8080 "$run" "$peak" "$seconds" "$revision" "$report" || rc=$?
mkdir -p bench/reports
if [[ -f "$report" ]]; then
  {
    printf '\n## MySQL 不变式校验\n\n| 检查 | 违规数 |\n|---|---:|\n'
    if result="$({ printf "SET @run_id='%s';\n" "$run"; cat bench/sql/verify.sql; } | docker compose exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -u "$MYSQL_USER" "$MYSQL_DATABASE" -N -B')"; then
      printf '%s\n' "$result" | awk -F '\t' '{printf "| %s | %s |\n",$1,$2}'
      if ! printf '%s\n' "$result" | awk -F '\t' 'NF!=2 || $2!=0 {bad=1} END {exit bad}'; then rc=1; fi
    else
      printf '\nSQL 校验执行失败。\n'
      rc=1
    fi
  } >> "$report"
fi
printf 'Report: %s\n' "$report"
exit "$rc"
