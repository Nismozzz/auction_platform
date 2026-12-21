#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
scenario="${1:-all}"
peak="${2:-32}"
seconds="${3:-3}"
size="${4:-100}"
warmup="${5:-2}"
case "$scenario" in all|s1|s2|s3|s4|s5|s6) ;; *) exit 2;; esac
for n in "$peak" "$seconds" "$size" "$warmup"; do [[ "$n" =~ ^(0|[1-9][0-9]{0,3})$ ]] || exit 2; done
((peak>=2 && peak<=128 && seconds>=1 && seconds<=120 && size>=2 && size<=1000 && warmup<=60)) || exit 2

compose=(docker compose -p auction-bench -f bench/compose.yml)
base=http://127.0.0.1:18080
java="${JAVA_HOME:+$JAVA_HOME/bin/}java"
javac="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
if ! "$java" -version >/dev/null 2>&1 && [[ -x /opt/homebrew/opt/openjdk@21/bin/java ]]; then
  java=/opt/homebrew/opt/openjdk@21/bin/java
  javac=/opt/homebrew/opt/openjdk@21/bin/javac
fi
mkdir -p bench/reports
lock=bench/.suite-lock
mkdir "$lock" || { echo 'Another suite is running' >&2; exit 1; }
classes="$(mktemp -d)"
restore=0
cleanup() {
  if [[ "$restore" == 1 ]]; then "${compose[@]}" start mysql redis backend >&2 || true; fi
  rm -rf "$classes"
  rmdir "$lock"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
"$javac" --release 21 -d "$classes" bench/src/*.java
revision="$(git rev-parse --short HEAD)"
if [[ -n "$(git status --porcelain)" ]]; then revision="$revision (working tree modified)"; fi
db() {
  "${compose[@]}" exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -u "$MYSQL_USER" "$MYSQL_DATABASE" -N -B'
}
query() { printf '%s\n' "$1" | db; }
http() { curl -sS --max-time 5 "$@"; }
ready() {
  local i
  for ((i=0;i<60;i++)); do
    if http -f "$base/api/auctions?campusId=0" >/dev/null 2>&1; then return; fi
    sleep 1
  done
  return 1
}
scope() { printf "title LIKE 'BENCH:%s:%%'" "$run"; }
append_sql() {
  local output
  if ! output="$({ printf "SET @run_id='%s', @scenario='%s', @expected=%s;\n" "$run" "$mode" "$expected"; cat bench/sql/suite.sql; } | db)"; then
    printf '\nSQL 校验执行失败。\n' >> "$report"
    return 1
  fi
  {
    printf '\n## MySQL 不变式校验\n\n| 检查 | 违规数 |\n|---|---:|\n'
    printf '%s\n' "$output" | awk -F '\t' '{printf "| %s | %s |\n",$1,$2}'
  } >> "$report"
  printf '%s\n' "$output" | awk -F '\t' 'NF!=2 || $2!="0" {bad=1} END {exit (bad || NR!=8)}'
}
wait_count() {
  local sql="$1" target="$2" count poll
  printf '\n| UTC 采样时间 | 已处理数量 |\n|---|---:|\n' >> "$report"
  for ((poll=0;poll<80;poll++)); do
    count="$(query "$sql")" || return 1
    printf '| %s | %s |\n' "$(date -u +%FT%TZ)" "$count" >> "$report"
    [[ "$count" != "$target" ]] || return 0
    sleep 0.5
  done
  return 1
}
lag_stats() {
  local result
  result="$(query "WITH delays AS ($1), ranked AS (SELECT delay_ms, ROW_NUMBER() OVER(ORDER BY delay_ms) rn, COUNT(*) OVER() total FROM delays)
    SELECT COUNT(*), ROUND(MIN(IF(rn>=CEIL(total*0.5),delay_ms,NULL)),2), ROUND(MIN(IF(rn>=CEIL(total*0.95),delay_ms,NULL)),2),
      ROUND(MIN(IF(rn>=CEIL(total*0.99),delay_ms,NULL)),2), ROUND(MAX(delay_ms),2), COALESCE(SUM(delay_ms<0),0) FROM ranked")" || return 1
  printf '\n%s\n' "$result" | awk -F '\t' 'BEGIN {print "| 样本 | P50 ms | P95 ms | P99 ms | 最大 ms | 负延迟 |\n|---:|---:|---:|---:|---:|---:|"} NF {printf "| %s | %s | %s | %s | %s | %s |\n",$1,$2,$3,$4,$5,$6; if ($1<1 || $6!=0) exit 1}' >> "$report"
}
expiry_metrics() {
  local sold=$(((size+1)/2)) orders violations
  printf '\n## S5 拍品集中到期\n' >> "$report"
  wait_count "SELECT COUNT(*) FROM auction WHERE $(scope) AND status IN ('ENDED_UNSOLD','ENDED_AWAITING_PAYMENT')" "$size" || return 1
  orders="$(query "SELECT COUNT(*) FROM trade_order t JOIN auction a USING(auction_id) WHERE $(scope) AND t.status='AWAITING_PAYMENT'")" || return 1
  [[ "$orders" == "$sold" ]] || return 1
  lag_stats "SELECT TIMESTAMPDIFF(MICROSECOND,a.end_at,l.created_at)/1000 delay_ms FROM auction a JOIN auction_status_log l USING(auction_id) WHERE $(scope) AND l.reason='EXPIRY_WORKER'" || return 1
  query "UPDATE trade_order t JOIN auction a USING(auction_id) SET t.payment_deadline=CURRENT_TIMESTAMP(3)+INTERVAL 3 SECOND WHERE $(scope) AND t.status='AWAITING_PAYMENT'" || return 1
  printf '\n## S5 未付款集中关单\n' >> "$report"
  wait_count "SELECT COUNT(*) FROM trade_order t JOIN auction a USING(auction_id) WHERE $(scope) AND t.status='PAYMENT_EXPIRED'" "$sold" || return 1
  lag_stats "SELECT TIMESTAMPDIFF(MICROSECOND,t.payment_deadline,t.updated_at)/1000 delay_ms FROM trade_order t JOIN auction a USING(auction_id) WHERE $(scope) AND t.status='PAYMENT_EXPIRED'" || return 1
  violations="$(query "SELECT COUNT(*) FROM trade_order t JOIN auction a USING(auction_id) WHERE $(scope) AND
    (a.status<>'PAYMENT_EXPIRED' OR EXISTS (SELECT 1 FROM wallet_ledger l WHERE l.trade_id=t.trade_id) OR
     (SELECT COUNT(*) FROM outbox_event e WHERE e.aggregate_id=t.auction_id AND e.event_type='PAYMENT_EXPIRED')<>1)")" || return 1
  printf '\n关单状态、无扣款和事件唯一性违规数 %s。\n' "$violations" >> "$report"
  [[ "$violations" == 0 ]]
}
fund_wallets() {
  local count=$((size<peak ? size : peak))
  local i
  BENCH_WALLET_BASE="$(query "SELECT GREATEST(100000,COALESCE(MAX(user_id)+1,0)) FROM wallet_account")" || return 1
  [[ "$BENCH_WALLET_BASE" =~ ^[0-9]+$ ]] || return 1
  export BENCH_WALLET_BASE
  {
    printf 'START TRANSACTION;\n'
    for ((i=0;i<3+2*count;i++)); do
      printf 'INSERT INTO wallet_account(user_id,available_cents) VALUES(%s,200000);\n' "$((BENCH_WALLET_BASE+i))"
    done
    printf 'UPDATE wallet_account SET available_cents=100000 WHERE user_id=%s;\n' "$((BENCH_WALLET_BASE+2))"
    printf "INSERT INTO wallet_ledger(biz_no,line_no,user_id,available_delta_cents,frozen_delta_cents,entry_type,trade_id) SELECT CONCAT('WALLET:OPEN:',user_id),1,user_id,available_cents,0,'OPENING_BALANCE',0 FROM wallet_account WHERE user_id BETWEEN %s AND %s;\n" \
      "$BENCH_WALLET_BASE" "$((BENCH_WALLET_BASE+2+2*count))"
    printf 'COMMIT;\n'
  } | db
}
fund_race() {
  local tag trade buyer seller expire at sql
  read -r tag trade buyer seller < <(awk '/^RACE [0-9]+ [0-9]+ [0-9]+$/' "$classes/client.log") || return 1
  expire="$(awk '/^EXPIRE [0-9]+$/{print $2}' "$classes/client.log")"
  [[ "$expire" =~ ^[0-9]+$ ]] || return 1
  sql="SET time_zone='+00:00'; SET @deadline=CURRENT_TIMESTAMP(3)+INTERVAL 4 SECOND;
    UPDATE trade_order t JOIN auction a USING(auction_id) SET payment_deadline=@deadline
    WHERE $(scope) AND trade_id IN ($trade,$expire) AND t.status='AWAITING_PAYMENT';
    SELECT DATE_FORMAT(@deadline,'%Y-%m-%dT%H:%i:%s.%fZ');"
  at="$(query "$sql")" || return 1
  [[ "$at" =~ ^[0-9T:Z.-]+$ ]] || return 1
  local rc=0
  BENCH_RACE_TRADE="$trade" BENCH_RACE_BUYER="$buyer" BENCH_RACE_SELLER="$seller" BENCH_RACE_AT="$at" \
    "$java" -cp "$classes" AuctionBench "$base" "$run" "$peak" "$seconds" "$revision" "$classes/race.md" s4-race "$size" 0 || rc=1
  printf '\n## S4 支付与关单争用\n\n本轮共享截止时间 `%s`。\n\n' "$at" >> "$report"
  sed -n '/^| 场景 /,/^$/p' "$classes/race.md" >> "$report" || return 1
  [[ "$rc" == 0 ]] || return 1
  wait_count "SELECT COUNT(*) FROM trade_order WHERE (trade_id=$trade AND status IN ('COMPLETED','PAYMENT_EXPIRED')) OR (trade_id=$expire AND status='PAYMENT_EXPIRED')" 2
}
probe() {
  local label="$1" url="$2" expected="$3" max="${4:-5}" result code
  result="$(curl -s --max-time "$max" -o /dev/null -w '%{http_code} | %{time_total}' "$url")" || true
  printf '| %s | %s | %s |\n' "$label" "$(date -u +%FT%TZ)" "$result" >> "$report"
  code="${result%% *}"
  [[ "$code" == "$expected" || ( "$expected" == failure && ( "$code" == 000 || "$code" == 5?? ) ) ]]
}
recover_probe() {
  local label="$1" url="$2" start="$3" i
  for ((i=0;i<45;i++)); do
    if probe "$label" "$url" 200 2; then
      printf '| %s | %s | — | %s |\n' '从启动命令到首次成功' "$(date -u +%FT%TZ)" "$(($(date +%s)-start))" >> "$report"
      return 0
    fi
    sleep 1
  done
  return 1
}
post_bid() {
  local url="$1" key="$2" payload="$3"
  shift 3
  http -H 'X-User-Id: 2001' -H "X-Request-Id: $key" -H 'Content-Type: application/json' -d "$payload" "$@" "$url"
}
recovery() {
  local id replay_id url key1 key2 payload1 payload2 code saved result started version
  id="$(awk '/^AUCTION [0-9]+$/{print $2}' "$classes/client.log")"
  replay_id="$(query "SELECT auction_id FROM auction WHERE $(scope) AND title LIKE '%:recovery-replay'")" || return 1
  [[ "$id" =~ ^[0-9]+$ && "$replay_id" =~ ^[0-9]+$ ]] || return 1
  url="$base/api/auctions/$replay_id/bids"
  key1="$(uuidgen | tr 'A-F' 'a-f')"
  key2="$(uuidgen | tr 'A-F' 'a-f')"
  payload1='{"amountCents":1100,"expectedVersion":0}'
  payload2='{"amountCents":1200,"expectedVersion":1}'
  printf '\n## S6 故障探测\n\n| 事件 | UTC | HTTP | 秒 |\n|---|---|---:|---:|\n' >> "$report"
  restore=1
  "${compose[@]}" stop redis || return 1
  probe 'Redis 停止后详情回源' "$base/api/auctions/$replay_id" 200 || return 1
  started="$(date +%s)"
  "${compose[@]}" start redis || return 1
  recover_probe 'Redis 恢复后详情' "$base/api/auctions/$replay_id" "$started" || return 1
  "${compose[@]}" stop mysql || return 1
  probe 'MySQL 停止后列表' "$base/api/auctions?campusId=0" failure || return 1
  started="$(date +%s)"
  "${compose[@]}" start mysql || return 1
  recover_probe 'MySQL 恢复后列表' "$base/api/auctions?campusId=0" "$started" || return 1
  post_bid "$url" "$key1" "$payload1" -f -o /dev/null || return 1
  saved="$(query "SELECT CONCAT(result_amount_cents,':',result_version) FROM bid_request WHERE user_id=2001 AND request_id='$key1' AND state='SUCCEEDED'")" || return 1
  [[ "$saved" == 1100:1 ]] || return 1
  "${compose[@]}" stop backend || return 1
  code="$(post_bid "$url" "$key2" "$payload2" -w '%{http_code}' -o /dev/null 2>/dev/null)" || true
  printf '| 应用停止后提交 | %s | %s | — |\n' "$(date -u +%FT%TZ)" "$code" >> "$report"
  [[ "$code" == 000 ]] || return 1
  [[ "$(query "SELECT COUNT(*) FROM bid_request WHERE user_id=2001 AND request_id='$key2'")" == 0 ]] || return 1
  query "UPDATE auction SET end_at=CURRENT_TIMESTAMP(3)+INTERVAL 2 SECOND WHERE auction_id=$id AND $(scope)" || return 1
  sleep 3
  started="$(date +%s)"
  "${compose[@]}" start backend || return 1
  recover_probe '应用恢复后列表' "$base/api/auctions?campusId=0" "$started" || return 1
  saved="$(post_bid "$url" "$key1" "$payload1" -f)" || return 1
  result="$(post_bid "$url" "$key2" "$payload2" -f)" || return 1
  grep -q '"version":1' <<< "$saved" && grep -q '"version":2' <<< "$result" || return 1
  [[ "$(query "SELECT COUNT(*) FROM bid_record WHERE auction_id=$replay_id AND user_id=2001 AND request_id IN ('$key1','$key2')")" == 2 ]] || return 1
  printf '\n丢弃首次响应后重放版本 1，停机期间未提交的请求恢复后写入版本 2。\n' >> "$report"
  wait_count "SELECT COUNT(*) FROM auction WHERE auction_id=$id AND status='ENDED_AWAITING_PAYMENT'" 1 || return 1
  version="$(query "SELECT version FROM auction WHERE auction_id=$id")" || return 1
  http -f "$base/api/auctions/$id" | grep -Eq "\"version\":$version([,}])" || return 1
  restore=0
}
snapshot() {
  docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}' $("${compose[@]}" ps -q)
  query "SHOW GLOBAL STATUS WHERE Variable_name IN ('Questions','Com_select','Threads_running')"
  http -f "$base/actuator/prometheus" | awk '/^(hikaricp_connections_(active|pending)|process_cpu_usage)[ {]/'
}
run_java() {
  local mode="$1" expected="$2" cache="${3:-true}" rc=0 id version actual compared=0
  run="$(date -u +%Y%m%dT%H%M%SZ)-$(uuidgen | cut -c1-8 | tr 'A-F' 'a-f')"
  report="bench/reports/$run.md"
  if [[ "$mode" == s4 ]]; then fund_wallets || return 1; fi
  snapshot > "$classes/before" || true
  "$java" -cp "$classes" AuctionBench "$base" "$run" "$peak" "$seconds" "$revision" "$report" "$mode" "$size" "$warmup" > "$classes/client.log" 2>&1 || rc=1
  cat "$classes/client.log"
  snapshot > "$classes/after" || true
  {
    printf '\n## 配置与资源快照\n\n- 场景 `%s`，缓存 `%s`，峰值 %s，每档 %ss，配置造数 %s，预热 %ss。\n' "$mode" "$cache" "$peak" "$seconds" "$size" "$warmup"
    printf '\n```text\n'; cat "$classes/before"; printf '\n---\n'; cat "$classes/after"; printf '```\n'
    awk '/^(详情成功=|METRIC )/{print "\n" $0}' "$classes/client.log"
  } >> "$report"
  if [[ "$mode" == s3-* ]]; then
    while read -r _ id version; do
      actual="$(query "SELECT version FROM auction WHERE auction_id=$id AND $(scope)")" || rc=1
      compared=$((compared+1))
      [[ "$actual" == "$version" ]] || rc=1
    done < <(awk '/^DETAIL [0-9]+ [0-9]+$/' "$classes/client.log")
    [[ "$compared" == "$size" ]] || rc=1
    printf '\n缓存与 MySQL 版本对比 %s / %s，状态 %s。\n' "$compared" "$size" "$([[ "$rc" == 0 ]] && echo 通过 || echo 失败)" >> "$report"
  fi
  if [[ "$rc" == 0 ]]; then
    case "$mode" in s4) fund_race || rc=1 ;; s5) expiry_metrics || rc=1 ;; s6-seed) recovery || rc=1 ;; esac
  fi
  append_sql || rc=1
  printf '\n**场景总结果 %s**\n' "$([[ "$rc" == 0 ]] && echo 通过 || echo 失败)" >> "$report"
  printf 'Report: %s\n' "$report"
  return "$rc"
}
BENCH_CACHE_ENABLED=true "${compose[@]}" up -d --build mysql redis backend
ready
suite_rc=0
for item in s1 s2 s3 s4 s5 s6; do
  [[ "$scenario" == all || "$scenario" == "$item" ]] || continue
  case "$item" in
    s1) run_java s1 2 || suite_rc=1 ;;
    s2) run_java s2 "$size" || suite_rc=1 ;;
    s3)
      for cache in false true; do
        BENCH_CACHE_ENABLED="$cache" "${compose[@]}" up -d --no-build backend
        ready
        for workload in read-uniform read-hot mixed-uniform mixed-hot; do
          run_java "s3-$workload" "$size" "$cache" || suite_rc=1
        done
      done
      ;;
    s4) count=$((size<peak ? size : peak)); run_java s4 "$((count*2+4))" || suite_rc=1 ;;
    s5) run_java s5 "$size" || suite_rc=1 ;;
    s6) run_java s6-seed 2 || suite_rc=1 ;;
  esac
done
exit "$suite_rc"
