#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
scenario="${1:-all}"
default_peak=32
default_seconds=3
default_size=100
default_warmup=2
max_peak=128
min_size=2
max_size=1000
case "$scenario" in
  s1-spike) default_peak=2000; default_seconds=1; default_size=3; default_warmup=0; max_peak=2000; min_size=1; max_size=10 ;;
  s2-capacity) default_peak=800; default_seconds=60; default_size=500; default_warmup=15; max_peak=800 ;;
  all|s1|s2|s3|s4|s5|s6) ;;
  *) echo "Unknown scenario: $scenario" >&2; exit 2 ;;
esac
peak="${2:-$default_peak}"
seconds="${3:-$default_seconds}"
size="${4:-$default_size}"
warmup="${5:-$default_warmup}"
for n in "$peak" "$seconds" "$size" "$warmup"; do [[ "$n" =~ ^(0|[1-9][0-9]{0,3})$ ]] || exit 2; done
((peak>=2 && peak<=max_peak && seconds>=1 && seconds<=120 && size>=min_size && size<=max_size && warmup<=60)) || exit 2
export BENCH_S2_P99_MS="${BENCH_S2_P99_MS:-100}"
export BENCH_S2_ERROR_PCT="${BENCH_S2_ERROR_PCT:-1}"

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
monitor_pid=
cleanup() {
  if [[ -n "$monitor_pid" ]]; then kill "$monitor_pid" 2>/dev/null || true; wait "$monitor_pid" 2>/dev/null || true; fi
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
capacity_monitor() {
  while true; do
    printf '\nUTC %s\n' "$(date -u +%FT%TZ)"
    snapshot
    http -f "$base/actuator/prometheus" | awk '/^(jvm_gc_pause_seconds_(count|sum)|jvm_memory_used_bytes|process_cpu_time_ns_total)[ {]/'
    sleep 5
  done
}
append_formal() {
  if [[ "$mode" == s2-capacity ]]; then
    {
      printf '\n## 列表容量验收\n\n| 轮次 | 并发 | 非 200 比例 | P99 ms | 开始 UTC | 结束 UTC | 判定 |\n|---:|---:|---:|---:|---|---|---|\n'
      sed -n 's/^CAPACITY //p' "$classes/client.log"
      printf '\n'
      sed -n 's/^SLO //p' "$classes/client.log"
      printf '\n- 采样期间资源时序：[资源记录](%s)\n' "$(basename "${report%.md}.resources.txt")"
    } >> "$report"
  elif [[ "$mode" == s1-spike ]]; then
    {
      printf '\n## 尖峰请求计数\n\n| 并发 | 轮次 | 客户端尝试 | 服务收到 | 服务完成 | 开始 UTC | 结束 UTC | 判定 |\n|---:|---:|---:|---:|---:|---|---|---|\n'
      sed -n 's/^SPIKE //p' "$classes/client.log"
    } >> "$report"
    audit_unknown
  fi
}
audit_unknown() {
  local unknown="$classes/unknown" output count
  awk '/^UNKNOWN / {
    if (NF!=5 || $2 !~ /^[0-9]+$/ || $3 !~ /^[0-9]+$/ ||
        length($4)!=36 || $4 !~ /^[a-f0-9-]+$/ || $5 !~ /^[0-9]+$/) exit 1
    print $2,$3,$4,$5
  }' "$classes/client.log" > "$unknown" || return 1
  count="$(wc -l < "$unknown" | tr -d ' ')"
  printf '\n## 超时和 5xx 的提交结果\n\n待核对请求 %s 条。\n' "$count" >> "$report"
  [[ "$count" != 0 ]] || return 0
  if ! output="$({
    printf 'CREATE TEMPORARY TABLE bench_unknown(auction_id BIGINT,user_id BIGINT,request_id CHAR(36),http_code INT);\n'
    awk '{printf "INSERT INTO bench_unknown VALUES(%s,%s,%c%s%c,%s);\n",$1,$2,39,$3,39,$4}' "$unknown"
    printf "SELECT u.auction_id,u.user_id,u.request_id,u.http_code,COALESCE(r.state,'未观察到提交'),COALESCE(CAST(b.version AS CHAR),'-') FROM bench_unknown u
      JOIN auction a ON a.auction_id=u.auction_id AND %s
      LEFT JOIN bid_request r ON r.auction_id=u.auction_id AND r.user_id=u.user_id AND r.request_id=u.request_id
      LEFT JOIN bid_record b ON b.auction_id=u.auction_id AND b.user_id=u.user_id AND b.request_id=u.request_id;\n" "$(scope)"
  } | db)"; then
    printf '\n提交状态查询失败。\n' >> "$report"
    return 1
  fi
  {
    printf '\n| 拍品 | 买家 | 请求 ID | HTTP | 事务状态 | 出价版本 |\n|---|---|---|---|---|---|\n'
    printf '%s\n' "$output" | awk -F '\t' '{printf "| %s | %s | %s | %s | %s | %s |\n",$1,$2,$3,$4,$5,$6}'
    printf '\n表内状态为请求结束后执行 SQL 时的数据库快照。\n'
  } >> "$report"
  printf '%s\n' "$output" | awk -F '\t' -v count="$count" 'NF!=6 {bad=1} END {exit(bad || NR!=count)}'
}
run_java() {
  local mode="$1" expected="$2" cache="${3:-true}" rc=0 id version actual compared=0
  run="$(date -u +%Y%m%dT%H%M%SZ)-$(uuidgen | cut -c1-8 | tr 'A-F' 'a-f')"
  report="bench/reports/$run.md"
  if [[ "$mode" == s4 ]]; then fund_wallets || return 1; fi
  snapshot > "$classes/before" || true
  if [[ "$mode" == s2-capacity ]]; then
    capacity_monitor > "${report%.md}.resources.txt" 2>&1 &
    monitor_pid=$!
  fi
  "$java" -cp "$classes" AuctionBench "$base" "$run" "$peak" "$seconds" "$revision" "$report" "$mode" "$size" "$warmup" > "$classes/client.log" 2>&1 || rc=1
  if [[ -n "$monitor_pid" ]]; then
    kill "$monitor_pid" 2>/dev/null || true
    wait "$monitor_pid" 2>/dev/null || true
    monitor_pid=
  fi
  cat "$classes/client.log"
  snapshot > "$classes/after" || true
  {
    printf '\n## 配置与资源快照\n\n- 场景 `%s`，缓存 `%s`，峰值 %s，每档 %ss，配置造数 %s，预热 %ss。\n' "$mode" "$cache" "$peak" "$seconds" "$size" "$warmup"
    if [[ "$mode" == s1-spike ]]; then printf '\n每档尖峰轮次 %s，共 %s 个拍品。\n' "$size" "$expected"; fi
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
  append_formal || rc=1
  append_sql || rc=1
  printf '\n**场景总结果 %s**\n' "$([[ "$rc" == 0 ]] && echo 通过 || echo 失败)" >> "$report"
  printf 'Report: %s\n' "$report"
  return "$rc"
}
BENCH_CACHE_ENABLED=true "${compose[@]}" up -d --build mysql redis backend
ready
suite_rc=0
for item in s1 s2 s3 s4 s5 s6 s1-spike s2-capacity; do
  [[ "$scenario" == "$item" || ( "$scenario" == all && "$item" != *-* ) ]] || continue
  case "$item" in
    s1-spike)
      tiers=1
      for tier in 128 500 1000; do if ((tier<peak)); then tiers=$((tiers+1)); fi; done
      run_java s1-spike "$((tiers*size))" || suite_rc=1
      ;;
    s2-capacity) run_java s2-capacity "$size" || suite_rc=1 ;;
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
