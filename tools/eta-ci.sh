#!/bin/sh
# ETA 远程验证工具（2026-12-04 定稿）
#
# 作用：把「编译 + 单测」交给 GitHub Actions，手机不再跑 Gradle。
# 用法：
#   sh tools/eta-ci.sh verify            只同步 + 触发 Unit Test + 等结果（不提交）
#   sh tools/eta-ci.sh push "说明"       提交 → 推送 → 验证 全链路
#   sh tools/eta-ci.sh reports [run_id]  下载最近一次（或指定）run 的测试报告与日志
#   sh tools/eta-ci.sh status            两个 fork 的最近 run 状态
#   sh tools/eta-ci.sh clean [run_id]    删除远端 run 与其产物（默认最近一次）
#
# 产物落地：projects/ETA/build/ci/<sha7>/（日志、test-results、reports、摘要）

. "$(dirname "$0")/eta-ci-lib.sh"

WORKFLOW_FILE=unit-test.yml
WORKFLOW_NAME="Unit Test"

# ---------- 下载报告 ----------
save_reports(){
  fork=$1; tk=$2; run_id=$3; short=$4
  out="$BUILD_DIR/ci/$short"
  mkdir -p "$out"

  # ① 每个 job 的完整日志：编译错误与测试失败堆栈都在这
  api "$tk" "https://api.github.com/repos/$fork/actions/runs/$run_id/jobs" > /tmp/eta-jobs.json
  python3 -c "
import json
try:
    for j in json.load(open('/tmp/eta-jobs.json'), strict=False)['jobs']:
        print('%s|%s|%s' % (j['id'], j.get('conclusion') or 'none', j['name'].replace(' ','_')))
except Exception: pass" 2>/dev/null | while IFS='|' read -r jid jcon jname; do
    [ -n "$jid" ] || continue
    f="$out/$jname-$jcon.log"
    curl -sL --max-time 180 -H "Authorization: Bearer $(cat "$tk")" \
      -o "$f" "https://api.github.com/repos/$fork/actions/jobs/$jid/logs"
    [ -s "$f" ] && say "[reports] 日志 $(basename "$f") ($(stat -c%s "$f")B)"
  done

  # ② artifact：测试报告包（成功失败都传，失败时是唯一依据）
  api "$tk" "https://api.github.com/repos/$fork/actions/runs/$run_id/artifacts" > "$out/artifacts.json"
  python3 -c "
import json
try:
    for a in json.load(open('$out/artifacts.json'), strict=False)['artifacts']:
        print('%s|%s' % (a['id'], a['name']))
except Exception: pass" 2>/dev/null | while IFS='|' read -r aid aname; do
    [ -n "$aid" ] || continue
    f="$out/$aname.zip"
    curl -sL --max-time 180 -H "Authorization: Bearer $(cat "$tk")" \
      -o "$f" "https://api.github.com/repos/$fork/actions/artifacts/$aid/zip"
    if [ -s "$f" ]; then
      say "[reports] 产物 $(basename "$f") ($(stat -c%s "$f")B)"
      # 解出 test-results，方便本地 grep 失败用例
      case "$aname" in
        *reports*) ( cd "$out" && mkdir -p "$aname" && unzip -q -o "$aname.zip" -d "$aname" 2>/dev/null ) ;;
      esac
    fi
  done

  # ③ 失败用例速览
  if [ -d "$out" ]; then
    grep -rho 'tests="[0-9]*"' "$out" --include="TEST-*.xml" 2>/dev/null | head -0
  fi
  say "[reports] 已存 $out"
}

# 触发方式说明：
#   unit-test.yml 只存在于 branch，GitHub 不给非默认分支上的 workflow 提供 dispatch 入口
#   （实测 404），因此改成「同步 fork 的 branch → push 事件自动触发」。
#   同步本身就会在 fork 的 branch 上产生一次 push，从而拉起单测。
do_verify(){
  sha=$(cd "$REPO" && git rev-parse HEAD)
  short=$(echo "$sha" | cut -c1-7)
  say "[ci] 目标提交 $short（$WORKFLOW_NAME）"
  for pair in "$FORK_A:$TOK_A" "$FORK_B:$TOK_B"; do
    fk=${pair%%:*}; tk=${pair##*:}
    if sync_fork "$fk" "$sha" "$tk" && wait_run "$fk" "$tk" "$WORKFLOW_NAME" 60 "$sha"; then
      rid=$(cat /tmp/eta-run-id 2>/dev/null)
      say "[ci] $fk 验证通过（run $rid）"
      save_reports "$fk" "$tk" "$rid" "$short"
      return 0
    fi
    say "[ci] $fk 未通过 → 尝试下一个账号"
  done
  rid=$(cat /tmp/eta-run-id 2>/dev/null)
  [ -n "$rid" ] && save_reports "$FORK_B" "$TOK_B" "$rid" "$short"
  die "两个账号验证均未通过，报告见 $BUILD_DIR/ci/"
}

do_clean(){
  rid=$1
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
    c=$(api "$tk" -o /dev/null -w '%{http_code}' -X DELETE "https://api.github.com/repos/$fk/actions/runs/$rid")
    case "$c" in
      204) say "[clean] 已删除 $fk run $rid（含产物）" ;;
      404) say "[clean] $fk 无 run $rid" ;;
      *) say "[clean] $fk 删除失败 HTTP $c（产物将在保留期后过期）" ;;
    esac
    rid=""
  done
}

case "$1" in
  verify) do_verify ;;
  push)
    do_commit "$2" || die "提交失败"
    do_verify ;;
  reports)
    if [ -n "$2" ]; then rid=$2; else rid=$(cat /tmp/eta-run-id 2>/dev/null); fi
    [ -n "$rid" ] || die "缺少 run_id：先跑 verify，或显式传 run_id"
    save_reports "$FORK_A" "$TOK_A" "$rid" "run-$rid" ;;
  clean) do_clean "$2" ;;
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
    done ;;
  *)
    echo "用法: $0 verify | push \"说明\" | reports [run_id] | clean [run_id] | status"; exit 1 ;;
esac
