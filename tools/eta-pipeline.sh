#!/bin/sh
# ETA 一体化流程（2026-12-04 定稿）
#
# 一条命令跑完：提交 → 推送 → 同步 fork → 触发流水线（单测→出包）→ 等结果
#               → 下载 APK 与报告 → 清理远端 run 与超量旧包。
#
# 为什么是一个脚本：
#   ① 单测与出包在同一个 workflow 里用 needs 串联，单测挂了不会白出一个包；
#   ② 本地加互斥锁，杜绝两个终端同时跑把缓存和产物搅乱；
#   ③ 手机不再跑 Gradle，全部计算在 GitHub 上完成。
#   ④ 默认只用一个账号跑一遍：流水线跑完但结论失败时不再换账号重跑（换账号结果一样，
#      只会把同样的单测+打包再烧一次）。只有调度层面异常才自动换账号。
#
# 用法：
#   sh tools/eta-pipeline.sh run [说明]    全链路（有改动才提交；无改动直接验证当前提交）
#   sh tools/eta-pipeline.sh test-only     只跑单测，不出包
#   sh tools/eta-pipeline.sh status        两个 fork 最近流水线状态 + 本地包体
#   sh tools/eta-pipeline.sh clean [run_id] 删除远端 run 与产物（默认最近一次）
#
# 环境变量：
#   ETA_FORCE_FALLBACK=1   即使代码/测试失败也换第二个账号重跑（排查账号差异时才用）
#   ETA_SKIP_BUILD=1       等价于 test-only，只跑单测不出包
#
# 产物：projects/ETA/build/*.apk、projects/ETA/build/构建文档/、projects/ETA/build/ci/<sha7>/

. "$(dirname "$0")/eta-ci-lib.sh"

WORKFLOW_FILE=android-release.yml
WORKFLOW_NAME="Eta Pipeline"
LOCK=/tmp/eta-pipeline.lock

# ---------- 本地互斥：同一时刻只允许一条流水线 ----------
acquire_lock(){
  if [ -e "$LOCK" ]; then
    pid=$(cat "$LOCK" 2>/dev/null)
    # 只有「进程还在 且 确实是本脚本」才算真的在跑：
    # job 被外部 stop 时 trap 不一定来得及执行，残留的 pid 可能已被系统复用给别的进程。
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null && grep -q "eta-pipeline" "/proc/$pid/cmdline" 2>/dev/null; then
      die "已有流水线在跑（pid $pid）。等它结束，或先执行：kill $pid && rm -f $LOCK"
    fi
    say "[lock] 清理残留锁（pid ${pid:-?} 不是存活的流水线进程）"
    rm -f "$LOCK"
  fi
  echo $$ > "$LOCK"
  trap 'rm -f "$LOCK"' EXIT INT TERM
}
release_lock(){ rm -f "$LOCK"; }

# ---------- 下载报告与产物 ----------
save_all(){
  fork=$1; tk=$2; run_id=$3; sha=$4; short=$5
  ci_dir="$BUILD_DIR/ci/$short"; doc="$BUILD_DIR/构建文档"
  mkdir -p "$ci_dir" "$doc"

  # ① job 日志（编译错误、测试失败堆栈都在这）
  api "$tk" "https://api.github.com/repos/$fork/actions/runs/$run_id/jobs" > /tmp/eta-jobs.json
  python3 -c "
import json
try:
    for j in json.load(open('/tmp/eta-jobs.json'), strict=False)['jobs']:
        print('%s|%s|%s' % (j['id'], j.get('conclusion') or 'none', j['name'].replace(' ','_')))
except Exception: pass" 2>/dev/null | while IFS='|' read -r jid jcon jname; do
    [ -n "$jid" ] || continue
    f="$ci_dir/$jname-$jcon.log"
    curl -sL --max-time 180 -H "Authorization: Bearer $(cat "$tk")" \
      -o "$f" "https://api.github.com/repos/$fork/actions/jobs/$jid/logs"
    [ -s "$f" ] && say "[docs] 日志 $(basename "$f") ($(stat -c%s "$f")B)"
  done

  # ② artifact：APK、单测报告、失败报告
  api "$tk" "https://api.github.com/repos/$fork/actions/runs/$run_id/artifacts" > "$ci_dir/artifacts.json"
  python3 -c "
import json
try:
    for a in json.load(open('$ci_dir/artifacts.json'), strict=False)['artifacts']:
        print('%s|%s' % (a['id'], a['name']))
except Exception: pass" 2>/dev/null | while IFS='|' read -r aid aname; do
    [ -n "$aid" ] || continue
    case "$aname" in
      *.apk)
        out="$BUILD_DIR/$aname"
        curl -sL --max-time 300 -H "Authorization: Bearer $(cat "$tk")" \
          -o "$out" "https://api.github.com/repos/$fork/actions/artifacts/$aid/zip"
        sz=$(stat -c%s "$out" 2>/dev/null || echo 0)
        if [ "$sz" -gt 1000000 ]; then
          say "[apk] $(basename "$out") (${sz}B)"
          say "[apk] sha256 $(sha256sum "$out" | cut -d' ' -f1)"
        else
          rm -f "$out"; say "[apk] 下载异常 ${sz}B，已丢弃"
        fi ;;
      *reports*)
        f="$ci_dir/$aname.zip"
        curl -sL --max-time 180 -H "Authorization: Bearer $(cat "$tk")" \
          -o "$f" "https://api.github.com/repos/$fork/actions/artifacts/$aid/zip"
        if [ -s "$f" ]; then
          say "[docs] 报告 $(basename "$f") ($(stat -c%s "$f")B)"
          ( cd "$ci_dir" && mkdir -p "$aname" && unzip -q -o "$f" -d "$aname" 2>/dev/null )
        fi ;;
    esac
  done

  # ③ 失败用例速览：直接看哪几个测试挂了
  xml_dir=$(find "$ci_dir" -type d -name testDebugUnitTest 2>/dev/null | head -1)
  if [ -n "$xml_dir" ]; then
    fails=$(grep -l '<failure\|<error' "$xml_dir"/TEST-*.xml 2>/dev/null | head -20)
    if [ -n "$fails" ]; then
      say "[docs] 失败用例："
      printf '%s\n' "$fails" | while read -r f; do
        grep -o 'testcase name="[^"]*"' "$f" | head -3 | sed 's/^/    /'
      done
    fi
  fi

  # ④ 清单
  {
    echo "# ETA 流水线记录"
    echo
    echo "- 时间：$(date '+%Y-%m-%d %H:%M:%S')"
    echo "- 仓库：$fork"
    echo "- 提交：$sha"
    echo "- run：$run_id"
    echo "- workflow：$WORKFLOW_FILE ($BRANCH)"
    for apk in "$BUILD_DIR"/*.apk; do
      [ -f "$apk" ] || continue
      echo "- APK：$(basename "$apk")（$(stat -c%s "$apk") B）"
      echo "- SHA256：$(sha256sum "$apk" | cut -d' ' -f1)"
    done
    echo "- 签名：未签名（unsigned release）"
  } > "$doc/$short-流水线清单.md"
  say "[docs] 已存 $ci_dir 与 $doc"
}

prune_apk(){
  list=""
  for f in "$BUILD_DIR"/*.apk; do [ -f "$f" ] || continue; list="$list$(stat -c '%Y %n' "$f")"$'\n'; done
  n=$(printf '%s' "$list" | grep -vc '^$')
  if [ "$n" -le "$KEEP_APK" ]; then say "[prune] $n/$KEEP_APK，无需清理"; return 0; fi
  printf '%s' "$list" | grep -v '^$' | sort -rn | cut -d' ' -f2- | tail -n +$((KEEP_APK+1)) \
    | while read -r old; do rm -f "$old" && say "[prune] 清理 $(basename "$old")"; done
  say "[prune] 完成，保留最新 $KEEP_APK 个"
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

# ---------- 主流程 ----------
do_pipeline(){
  msg=$1; skip_build=$2
  acquire_lock

  cd "$REPO" || die "仓库不存在"
  if [ -n "$(git status --porcelain)" ]; then
    [ -n "$msg" ] || die "工作区有改动，请给出提交说明：sh tools/eta-pipeline.sh run \"说明\""
    do_commit "$msg" || die "提交失败"
  else
    say "[commit] 工作区干净，直接验证当前提交"
  fi
  sha=$(git rev-parse HEAD)
  short=$(echo "$sha" | cut -c1-7)
  say "[pipeline] 目标提交 $short（$WORKFLOW_NAME，skip_build=$skip_build）"

  extra=""
  [ "$skip_build" = "1" ] && extra='"skip_build":true'

  # 默认只用主账号跑一遍。
  #
  # 以前是无条件 for 循环遍历两个 fork：主账号只要「未通过」就换第二个账号再完整跑一次
  # 单测 + 打包。可「未通过」绝大多数是代码/测试本身的问题，换账号结果一模一样，
  # 等于把同样的失败流程和 Action 时长白烧一遍。
  #
  # 现在只在「调度层面」失败时回退（fork 同步不上、dispatch 被拒、查不到运行/超时），
  # 这些换账号才可能好；流水线自己跑完但结论是 failure 时直接报错退出。
  # 需要强制换账号时显式设 ETA_FORCE_FALLBACK=1。
  for pair in "$FORK_A:$TOK_A" ${ETA_FORCE_FALLBACK:+"$FORK_B:$TOK_B"}; do
    fk=${pair%%:*}; tk=${pair##*:}
    if ! sync_fork "$fk" "$sha" "$tk"; then
      say "[pipeline] $fk 同步失败 → 换账号重试"
      continue
    fi
    if ! dispatch "$fk" "$tk" "$WORKFLOW_FILE" "$extra"; then
      say "[pipeline] $fk 触发失败 → 换账号重试"
      continue
    fi
    wait_run "$fk" "$tk" "$WORKFLOW_NAME" 120 "$sha"
    rc=$?
    rid=$(cat /tmp/eta-run-id 2>/dev/null)
    if [ "$rc" = "0" ]; then
      say "[pipeline] $fk 通过（run $rid）"
      save_all "$fk" "$tk" "$rid" "$sha" "$short"
      prune_apk
      purge_remote "$fk" "$tk" "$rid"
      release_lock
      return 0
    fi
    if [ "$rc" = "2" ]; then
      say "[pipeline] $fk 调度异常（查不到运行或超时）→ 换账号重试"
      continue
    fi
    # rc=1：流水线跑完了，结论是 failure —— 代码或测试的问题，换账号没有意义。
    say "[pipeline] $fk 流水线未通过（run ${rid:-?}）：代码/测试问题，不再换账号重跑"
    [ -n "$rid" ] && save_all "$fk" "$tk" "$rid" "$sha" "$short"
    release_lock
    die "流水线未通过，报告见 $BUILD_DIR/ci/$short/"
  done

  release_lock
  die "两个账号均无法完成调度（同步或触发失败），未产生新的运行记录"
}

case "$1" in
  run) do_pipeline "$2" 0 ;;
  test-only) do_pipeline "$2" 1 ;;
  clean)
    rid=$2
    for pair in "$FORK_A:$TOK_A" "$FORK_B:$TOK_B"; do
      fk=${pair%%:*}; tk=${pair##*:}
      if [ -z "$rid" ]; then
        api "$tk" "https://api.github.com/repos/$fk/actions/runs?per_page=10" > /tmp/eta-runs.json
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
      api "$tk" "https://api.github.com/repos/$fk/actions/runs?per_page=5" | python3 -c "
import json,sys
try:
    for r in json.load(sys.stdin)['workflow_runs'][:5]:
        print('  %-14s %-12s %-9s %s' % (r['name'], r['status'], r['conclusion'] or '-', r['head_sha'][:7]))
except Exception: print('  无 run')" 2>/dev/null
    done
    say "=== 本地包体 ==="
    for f in "$BUILD_DIR"/*.apk; do [ -f "$f" ] && echo "  $(basename "$f") ($(stat -c%s "$f")B)"; done ;;
  *) echo "用法: $0 run [说明] | test-only [说明] | clean [run_id] | status"; exit 1 ;;
esac
