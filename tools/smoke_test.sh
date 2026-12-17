#!/usr/bin/env bash
set -euo pipefail

HOST="${1:-${PORTAL_HOST:-}}"
PORT="${PORTAL_PORT:-8080}"

if [[ -z "$HOST" ]]; then
  echo "Usage: $0 <portal-ip-or-host>  (or set PORTAL_HOST env var)"
  exit 2
fi

BASE_URL="http://${HOST}:${PORT}"
FAILURES=0

check_endpoint() {
  local name="$1"
  local path="$2"
  local resp_file
  resp_file="$(mktemp)"
  local code
  code="$(curl -sS -m 10 -o "$resp_file" -w "%{http_code}" "${BASE_URL}${path}" || echo "000")"
  if [[ "$code" == "200" && -s "$resp_file" ]]; then
    echo "[PASS] ${name} (${path}) -> HTTP ${code}"
  else
    echo "[FAIL] ${name} (${path}) -> HTTP ${code}"
    FAILURES=$((FAILURES + 1))
  fi
  cat "$resp_file"
  rm -f "$resp_file"
}

echo "=== Portal-Frame Wireless Smoke Test (${BASE_URL}) ==="

STATUS_BODY="$(check_endpoint "Status" "/api/status" | tail -n +2)"
echo ""
SLIDES_BODY="$(check_endpoint "Slides" "/api/slides" | tail -n +2)"
echo ""
MEDIA_BODY="$(check_endpoint "Media Status" "/api/media/status" | tail -n +2)"
echo ""

LOGS_FILE="$(mktemp)"
LOGS_CODE="$(curl -sS -m 10 -o "$LOGS_FILE" -w "%{http_code}" "${BASE_URL}/api/debug/logs" || echo "000")"
if [[ "$LOGS_CODE" != "200" || ! -s "$LOGS_FILE" ]]; then
  echo "[FAIL] Debug Logs (/api/debug/logs) -> HTTP ${LOGS_CODE}"
  rm -f "$LOGS_FILE"
  exit 1
fi

echo "[PASS] Debug Logs (/api/debug/logs) -> HTTP ${LOGS_CODE}"
python3 - "$LOGS_FILE" << 'PYEOF'
import json, sys

with open(sys.argv[1], "r", encoding="utf-8") as f:
    data = json.load(f)

print(f"  App: v{data.get('versionName')} (code {data.get('versionCode')}) | PID: {data.get('pid')} | Uptime: {data.get('uptimeMs')} ms")

last_crash = data.get("lastCrash")
if last_crash:
    print("[FAIL] lastCrash is non-null:")
    print(last_crash[:500])
    sys.exit(1)

logcat = data.get("logcat", "")
if "FATAL EXCEPTION" in logcat or "AndroidRuntime" in logcat:
    print("[FAIL] Fatal exception detected in logcat!")
    sys.exit(1)

err_lines = [ln for ln in logcat.splitlines() if " E/" in ln]
if err_lines:
    print(f"[WARN] {len(err_lines)} error line(s) in recent logcat (last 3):")
    for ln in err_lines[-3:]:
        print("  ", ln)
else:
    print("[PASS] No recent E/ errors or crashes in logcat")
PYEOF
PY_EXIT=$?
rm -f "$LOGS_FILE"

if [[ $PY_EXIT -ne 0 || $FAILURES -ne 0 ]]; then
  exit 1
fi

echo "=== All Wireless Smoke Checks Passed ==="
