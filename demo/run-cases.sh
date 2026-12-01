#!/usr/bin/env bash
# 依次触发五个验证场景，把完整响应存成 JSON 并打印验收摘要。
# 前置：服务已按 mock profile 启动（见 docs/Agent触发与验证案例.md §2）
#   ILOC_BASE_URL  服务地址，默认 http://127.0.0.1:18080
#   ILOC_CASE_DIR  结果 JSON 存放目录，默认 /tmp/iloc-cases
set -euo pipefail

BASE="${ILOC_BASE_URL:-http://127.0.0.1:18080}"
OUT="${ILOC_CASE_DIR:-/tmp/iloc-cases}"
mkdir -p "$OUT"

echo "== health =="
curl -sS -f "$BASE/actuator/health"; echo

for CASE in ok skip qc_fail complex illegal; do
  FILE="$OUT/$CASE.json"
  echo "== case=$CASE =="
  curl -sS -f -X POST "$BASE/api/v1/localization/demo?case=$CASE" -o "$FILE"
  echo "   saved -> $FILE"
done

python3 - "$OUT" <<'PY'
import json, sys, pathlib
out = pathlib.Path(sys.argv[1])
print("\n%-9s %-20s %-6s %-42s %s" % ("CASE", "STATUS", "IMGS", "MODEL CALLS (v/t/q/d)", "FILES"))
print("-" * 108)
for case in ("ok", "skip", "qc_fail", "complex", "illegal"):
    d = json.loads((out / f"{case}.json").read_text())
    r, m = d["result"], d["modelCalls"]
    states = {}
    for i in r["images"]:
        states[i["status"]] = states.get(i["status"], 0) + 1
    calls = "%d/%d/%d/%d" % (m["visionCalls"], m["textCalls"], m["qcCalls"], m["decisionCalls"])
    state_s = ",".join(f"{k}x{v}" for k, v in sorted(states.items())) or "-"
    print("%-9s %-20s %-6d %-42s %d" % (case, r["status"], len(r["images"]), calls, len(d["outputFiles"])))
    print("           states=%s | warnings=%d | complianceHits=%d | outDir=%s" % (
        state_s, len(r["warnings"]), len(r.get("complianceHits", [])), d["outDir"]))
PY
