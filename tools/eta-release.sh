#!/bin/sh
# ETA 出包工具（2026-12-04 定稿）
#
# 作用：把「assembleRelease 出包」交给 GitHub Actions，手机不再跑 Gradle。
# 用法：
#   sh tools/eta-release.sh build          同步 + 触发 Eta Build + 等结果 + 下载 APK
#   sh tools/eta-release.sh all "说明"     提交 → 推送 → 出包 全链路
#   sh tools/eta-release.sh status         两个 fork 最近 run 与本地包体
#   sh tools/eta-release.sh clean [run_id] 删除远端 run 与产物
#
# 约定：只出未签名 Release；包体落 projects/ETA/build/，只保留最新 15 个。

. "$(dirname "$0")/eta-ci-lib.sh"

WORKFLOW_FILE=android-release.yml
WORKFLOW_NAME="Eta Build"

prune_apk(){
  list=""
  for f in "$BUILD_DIR"/*.apk; do [ -f "$f" ] || continue; list="$list$(stat -c '%Y %n' "$f")"$'\n'; done
  n=$(printf '%s' "$list" | grep -vc '^$')
  if [ "$n" -le "$KEEP_APK" ]; then say "[prune] $n/$KEEP_APK，无需清理"; return 0; fi
  printf '%s' "$list" | grep -v '^$' | sort -rn | cut -d' ' -f2- | tail -n +$((KEEP_APK+1)) \
    | while read -r old; do rm -f "$old" && say "[prune] 清理 $(basename "$old")"; done
  say "[prune] 完成，保留最新 $KEEP_APK 个"
}

# ---------- 下载 APK + 构建文档 ----------
save_build(){
  fork=$1; tk=$2; run_id=$3; sha=$4; short=$5
  doc="$BUILD_DIR/构建文档"
  mkdir -p "$doc"

  # ① job 日志
  api "$tk" "https://api.github.com/repos/$fork/actions/runs/$run_id/jobs" > /tmp/eta-jobs.json
  python3 -c "
import json
try:
    for j in json.load(open('/tmp/eta-jobs.json'), strict=False)['jobs']:
        print('%s|%s|%s' % (j['id'], j.get('conclusion') or 'none', j['name'].replace(' ','_')))
except Exception: pass" 2>/dev/null | while IFS='|' read -r jid jcon jname; do
    [ -n "$jid" ] || continue
    f="$doc/$short-$jname-$jcon.log"
    curl -sL --max-time 180 -H "Authorization: Bearer $(cat "$tk")" \
      -o "$f" "https://api.github.com/repos/$fork/actions/jobs/$jid/logs"
    [ -s "$f" ] && say "[docs] 日志 $(basename "$f") ($(stat -c%s "$f")B)"
  done

  # ② 产物：APK 与失败报告
  api "$tk" "https://api.github.com/repos/$fork/actions/runs/$run_id/artifacts" > "$doc/$short-artifacts.json"
  python3 -c "
import json
try:
    for a in json.load(open('$doc/$short-artifacts.json'), strict=False)['artifacts']:
        print('%s|%s' % (a['id'], a['name']))
except Exception: pass" 2>/dev/null | while IFS='|' read -r aid aname; do
    [ -n "$aid" ] || continue
    case "$aname" in
      *.apk|*Eta*)
        out="$BUILD_DIR/$aname"
        curl -sL --max-time 300 -H "Authorization: Bearer $(cat "$tk")" \
          -o "$out" "https://api.github.com/repos/$fork/actions/artifacts/$aid/zip"
        sz=$(stat -c%s "$out" 2>/dev/null || echo 0)
        if [ "$sz" -gt 1000000 ]; then
          say "[build] APK $(basename "$out") (${sz}B)"
          say "[build] sha256 $(sha256sum "$out" | cut -d' ' -f1)"
        else
          rm -f "$out"; say "[build] 跳过非 APK 产物 $aname (${sz}B)"
        fi ;;
      *reports*)
        f="$doc/$short-$aname.zip"
        curl -sL --max-time 180 -H "Authorization: Bearer $(cat "$tk")" \
          -o "$f" "https://api.github.com/repos/$fork/actions/artifacts/$aid/zip"
        [ -s "$f" ] && say "[docs] 报告 $(basename "$f")" ;;
    esac
  done

  # ③ 构建清单
  {
    echo "# ETA 出包记录"
    echo
    echo "- 时间：$(date '+%Y-%m-%d %H:%M:%S')"
    echo "- 仓库：$fork"
    echo "- 提交：$sha"
    echo "- run：$run_id"
    echo "- workflow：$WORKFLOW_FILE ($BRANCH)"
    echo "- 签名：未签名（unsigned release）"
  } > "$doc/$short-构建清单.md"
  say "[docs] 构建文档已存 $doc"
}

purge_remote(){
  fork=$1; tk=$2; run_id=$3
  c=$(api "$tk" -o /dev/null -w '%{http_code}' -X DELETE \
      "https://api.github.com/repos/$fork/actions/runs/$run_id")
  case "$c" in
    204) say "[purge] 已删除 $fork run $run_id（含产物）" ;;
    404) say "[purge] $fork 无 run $run_id" ;;
    *) say "[purge] 删除失败 HTTP $c（产物将在保留期后过期）" ;;
  esac
}

do_build(){
  sha=$(cd "$REPO" && git rev-parse HEAD)
  short=$(echo "$sha" | cut -c1-7)
  say "[build] 目标提交 $short（$WORKFLOW_NAME）"
  for pair in "$FORK_A:$TOK_A" "$FORK_B:$TOK_B"; do
    fk=${pair%%:*}; tk=${pair##*:}
    if sync_fork "$fk" "$sha" "$tk" && dispatch "$fk" "$tk" "$WORKFLOW_FILE" && wait_run "$fk" "$tk" "$WORKFLOW_NAME" 80 "$sha"; then
      rid=$(cat /tmp/eta-run-id 2>/dev/null)
      say "[build] $fk 构建成功（run $rid）"
      save_build "$fk" "$tk" "$rid" "$sha" "$short"
      prune_apk
      purge_remote "$fk" "$tk" "$rid"
      return 0
    fi
    say "[build] $fk 失败 → 回退下一个账号"
  done
  die "两个账号构建均失败"
}

case "$1" in
  build) do_build ;;
  all) do_commit "$2" && do_build ;;
  clean)
    rid=$2
    for pair in "$FORK_A:$TOK_A" "$FORK_B:$TOK_B"; do
      fk=${pair%%:*}; tk=${pair##*:}
      if [ -z "$rid" ]; then
        api "$tk" "https://api.github.com/repos/$fk/actions/runs?per_page=5" > /tmp/eta-runs.json
        rid=$(python3 -c "
import json
try:
    runs=json.load(open('/tmp/eta-runs.json'), strict=False)['workflow_runs']
    hit=[r for r in runs if r.get('name')=='$WORKFLOW_NAME']
    print(hit[0]['id'] if hit else '')
except Exception: print('')" 2>/dev/null)
      fi
      [ -n "$rid" ] || continue
      purge_remote "$fk" "$tk" "$rid"
      rid=""
    done ;;
  status)
    for pair in "$FORK_A:$TOK_A" "$FORK_B:$TOK_B"; do
      fk=${pair%%:*}; tk=${pair##*:}
      say "=== $fk ==="
      api "$tk" "https://api.github.com/repos/$fk/actions/runs?per_page=3" | python3 -c "
import json,sys
try:
    for r in json.load(sys.stdin)['workflow_runs'][:3]:
        print('  %-14s %-10s %s' % (r['name'], r['conclusion'] or r['status'], r['head_sha'][:7]))
except Exception: print('  无 run')" 2>/dev/null
    done
    say "=== 本地包体 ==="
    for f in "$BUILD_DIR"/*.apk; do [ -f "$f" ] && echo "  $(basename "$f")"; done ;;
  *) echo "用法: $0 build | all \"说明\" | clean [run_id] | status"; exit 1 ;;
esac
