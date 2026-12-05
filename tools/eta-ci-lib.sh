#!/bin/sh
# ETA 远程 CI 公共库（2026-12-04 定稿）
#
# 铁律：
#   1. 只有 donglihu 可以提交/推送；两个构建 fork 只同步 + 构建，绝不提交。
#   2. 手机端不再跑 Gradle（发热），编译与单测一律交给 GitHub Actions。
#   3. 每个 fork 用自己账号的 token：跨账号访问对方私有 fork 一律 404。
#
# 被 eta-ci.sh（验证）与 eta-release.sh（出包）共同 source。

WS=/workspace
REPO=$WS/projects/ETA/Eta
BUILD_DIR=$WS/projects/ETA/build
BRANCH=branch
KEEP_APK=15
UPSTREAM=donglihu/Eta-por
FORK_A=kingbot8/Eta-por
FORK_B=donglihu999-boop/Eta-por
GH_RESOLVE=github.com:443:140.82.113.3
TOK_A=/root/.github-token-kingbot8
TOK_B=/root/.github-token-donglihu999

say(){ echo "$*"; }
die(){ echo "[ERROR] $*" >&2; exit 1; }

[ -f "$TOK_A" ] || die "缺少 $TOK_A"
[ -f "$TOK_B" ] || die "缺少 $TOK_B"

api(){ tok=$1; shift; curl -s --max-time 60 -H "Authorization: Bearer $(cat "$tok")" -H "Accept: application/vnd.github+json" "$@"; }
jf(){ python3 -c "import json,sys;print(json.load(sys.stdin).get('$1',''))" 2>/dev/null; }

# ---------- 提交（只 donglihu） ----------
do_commit(){
  msg="$1"
  [ -n "$msg" ] || die "缺少提交说明"
  cd "$REPO" || die "仓库不存在"
  if [ -z "$(git status --porcelain)" ]; then say "[commit] 无改动，跳过"; return 0; fi
  git add -A || die "git add 失败"
  git -c user.name=donglihu -c user.email="donglihu@users.noreply.github.com" commit -q -m "$msg" || die "commit 失败"
  sha=$(git rev-parse HEAD)
  say "[commit] 已提交 $(echo "$sha" | cut -c1-7)"
  git -c http.curloptResolve=$GH_RESOLVE -c credential.helper=store \
      push origin "HEAD:$BRANCH" >/tmp/eta-push.log 2>&1 || { tail -5 /tmp/eta-push.log; die "push 失败"; }
  tail -2 /tmp/eta-push.log
}

# ---------- 同步 fork 到指定提交 ----------
sync_fork(){
  fork=$1; sha=$2; tk=$3
  r=$(api "$tk" -X POST "https://api.github.com/repos/$fork/merge-upstream" -d "{\"branch\":\"$BRANCH\"}")
  case "$r" in
    *fast-forward*|*none*) say "[sync] $fork OK（$(echo "$r"|jf merge_type)）"; return 0 ;;
    *"merge conflicts"*)
      say "[sync] $fork 冲突，强制对齐 $(echo "$sha" | cut -c1-7)"
      c=$(api "$tk" -o /dev/null -w '%{http_code}' -X PATCH \
          "https://api.github.com/repos/$fork/git/refs/heads/$BRANCH" -d "{\"sha\":\"$sha\",\"force\":true}")
      [ "$c" = 200 ] && { say "[sync] $fork 强制对齐 OK"; return 0; }
      say "[sync] $fork 强制对齐失败 HTTP $c"; return 1 ;;
    *) say "[sync] $fork 异常：$(echo "$r" | head -c 150)"; return 1 ;;
  esac
}

# ---------- 触发 workflow ----------
# $1 fork  $2 token  $3 workflow 文件名  $4 额外 dispatch 字段（可空）
dispatch(){
  fork=$1; tk=$2; wf=$3; extra=$4
  body="{\"ref\":\"$BRANCH\"${extra:+,$extra}}"
  c=$(api "$tk" -o /tmp/eta-disp.out -w '%{http_code}' -X POST \
      "https://api.github.com/repos/$fork/actions/workflows/$wf/dispatches" -d "$body")
  [ "$c" = 204 ] && { say "[ci] $fork 触发 $wf OK"; return 0; }
  say "[ci] $fork 触发 $wf 失败 HTTP $c $(head -c 200 /tmp/eta-disp.out)"; return 1
}

# ---------- 等 run 结束 ----------
# $1 fork  $2 token  $3 workflow 名  $4 轮询次数  → 成功 0 / 失败 1，run_id 写入 /tmp/eta-run-id
# $1 fork  $2 token  $3 workflow 名  $4 轮询次数  $5 目标 sha（可选，给了就精确匹配）
wait_run(){
  fork=$1; tk=$2; wfname=$3; rounds=${4:-60}; want=${5:-}; i=0
  sleep 12
  while [ $i -lt "$rounds" ]; do
    api "$tk" "https://api.github.com/repos/$fork/actions/runs?per_page=20" > /tmp/eta-runs.json
    line=$(python3 -c "
import json
want='$want'
try:
    runs=json.load(open('/tmp/eta-runs.json'), strict=False)['workflow_runs']
    hit=[r for r in runs if r.get('name')=='$wfname']
    if want:
        exact=[r for r in hit if r.get('head_sha','').startswith(want)]
        hit=exact
    if not hit:
        print('NONE|||')
    else:
        w=hit[0]
        print('%s|%s|%s|%s' % (w.get('status',''), w.get('conclusion') or '', w.get('head_sha','')[:7], w.get('id','')))
except Exception:
    print('ERR|||')" 2>/dev/null)
    st=${line%%|*}; rest=${line#*|}; con=${rest%%|*}; rest=${rest#*|}; hs=${rest%%|*}; rid=${rest#*|}
    say "[ci] 轮询$i status=$st conclusion=$con sha=$hs"
    case "$st" in
      completed)
        echo "$rid" > /tmp/eta-run-id
        # 0=通过，1=流水线结论失败（代码/测试问题，换账号没有意义）
        [ "$con" = "success" ] && return 0 || return 1 ;;
      # 2=调度层面异常（查不到运行、API 报错），换账号可能有用
      NONE|ERR|"") return 2 ;;
    esac
    i=$((i+1)); sleep 30
  done
  # 轮询用尽仍未完成：同样属于调度层面，允许换账号
  return 2
}
