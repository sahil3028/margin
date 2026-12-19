#!/usr/bin/env bash
set -Eeuo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd -- "${SCRIPT_DIR}/.." && pwd)"
cd "${ROOT_DIR}"

if [[ -f .env ]]; then
  set -a
  # Local .env is a shell-compatible copy of .env.example.
  # shellcheck disable=SC1091
  source .env
  set +a
fi

API_HEALTH_URL="${API_HEALTH_URL:-http://127.0.0.1:8080}"
BASE_URL="${BASE_URL:-http://host.docker.internal:8080}"
AI_WORKER_URL="${AI_WORKER_URL:-http://127.0.0.1:8001}"
PROMETHEUS_METRICS_URL="${PROMETHEUS_METRICS_URL:-${API_HEALTH_URL}/actuator/prometheus}"
RESULTS_DIR="${SCRIPT_DIR}/results"
mkdir -p "${RESULTS_DIR}"

curl --fail --silent --show-error "${API_HEALTH_URL}/api/v1/health" >/dev/null || {
  echo "api-core is not healthy at ${API_HEALTH_URL}" >&2
  exit 1
}
curl --fail --silent --show-error "${AI_WORKER_URL}/health" >/dev/null || {
  echo "ai-worker is not healthy at ${AI_WORKER_URL}" >&2
  exit 1
}
command -v docker >/dev/null || { echo "docker is required" >&2; exit 1; }
command -v curl >/dev/null || { echo "curl is required" >&2; exit 1; }
command -v python3 >/dev/null || { echo "python3 is required" >&2; exit 1; }

SUMMARY_PATH="${RESULTS_DIR}/k6-summary.json"
REPORT_PATH="${RESULTS_DIR}/latest-benchmark.json"
SAMPLES_PATH="$(mktemp)"
SAMPLER_PID=""
K6_PID=""

cleanup() {
  if [[ -n "${SAMPLER_PID}" ]] && kill -0 "${SAMPLER_PID}" 2>/dev/null; then
    kill "${SAMPLER_PID}" 2>/dev/null || true
    wait "${SAMPLER_PID}" 2>/dev/null || true
  fi
  if [[ -n "${K6_PID}" ]] && kill -0 "${K6_PID}" 2>/dev/null; then
    kill "${K6_PID}" 2>/dev/null || true
    wait "${K6_PID}" 2>/dev/null || true
  fi
  rm -f "${SAMPLES_PATH}"
}
trap cleanup EXIT INT TERM

sample_hikari() {
  curl --fail --silent --show-error "${PROMETHEUS_METRICS_URL}" | awk '
    /^hikaricp_connections_active\{/ { active = $NF }
    /^hikaricp_connections_pending\{/ { pending = $NF }
    /^hikaricp_connections_timeout_total\{/ { timeouts = $NF }
    /^hikaricp_connections_max\{/ { maximum = $NF }
    END {
      if (active == "") active = 0
      if (pending == "") pending = 0
      if (timeouts == "") timeouts = 0
      if (maximum == "") maximum = 0
      print active, pending, timeouts, maximum
    }
  '
}

docker run --rm \
  --add-host=host.docker.internal:host-gateway \
  -v "${SCRIPT_DIR}:/benchmarks" \
  -e "BASE_URL=${BASE_URL}" \
  grafana/k6:2.4.0 run \
  --summary-export=/benchmarks/results/k6-summary.json \
  /benchmarks/k6/pool-isolation-benchmark.js &
K6_PID=$!

sample_hikari >>"${SAMPLES_PATH}"
(
  while kill -0 "${K6_PID}" 2>/dev/null; do
    sample_hikari >>"${SAMPLES_PATH}" || true
    sleep 1
  done
) &
SAMPLER_PID=$!

set +e
wait "${K6_PID}"
K6_STATUS=$?
set -e
K6_PID=""
if [[ -n "${SAMPLER_PID}" ]]; then
  kill "${SAMPLER_PID}" 2>/dev/null || true
  wait "${SAMPLER_PID}" 2>/dev/null || true
  SAMPLER_PID=""
fi

SAMPLES_PATH="${SAMPLES_PATH}" SUMMARY_PATH="${SUMMARY_PATH}" REPORT_PATH="${REPORT_PATH}" python3 - <<'PY'
import json
import os
from pathlib import Path

sample_rows = []
for line in Path(os.environ["SAMPLES_PATH"]).read_text(encoding="utf-8").splitlines():
    parts = line.split()
    if len(parts) == 4:
        try:
            sample_rows.append([float(part) for part in parts])
        except ValueError:
            continue

summary_path = Path(os.environ["SUMMARY_PATH"])
summary = json.loads(summary_path.read_text(encoding="utf-8")) if summary_path.exists() else {}
metrics = summary.get("metrics", {})

def metric(name: str, *keys: str) -> float | None:
    values = metrics.get(name, {}).get("values", {})
    for key in keys:
        value = values.get(key)
        if isinstance(value, (int, float)):
            return round(float(value), 4)
    return None

report = {
    "hikari": {
        "sampleCount": len(sample_rows),
        "peakActiveConnections": max((row[0] for row in sample_rows), default=0),
        "peakPendingThreads": max((row[1] for row in sample_rows), default=0),
        "connectionTimeoutTotal": sample_rows[-1][2] if sample_rows else 0,
        "poolMaximum": max((row[3] for row in sample_rows), default=0),
    },
    "k6": {
        "coreReadLatencyP50Ms": metric("core_read_latency_ms", "med"),
        "coreReadLatencyP95Ms": metric("core_read_latency_ms", "p(95)"),
        "coreReadLatencyP99Ms": metric("core_read_latency_ms", "p(99)"),
        "coreReadLatencyAvgMs": metric("core_read_latency_ms", "avg"),
        "coreWriteLatencyP50Ms": metric("core_write_latency_ms", "med"),
        "coreWriteLatencyP95Ms": metric("core_write_latency_ms", "p(95)"),
        "coreWriteLatencyP99Ms": metric("core_write_latency_ms", "p(99)"),
        "coreWriteLatencyAvgMs": metric("core_write_latency_ms", "avg"),
        "aiStreamDurationP50Ms": metric("ai_stream_duration_ms", "med"),
        "aiStreamDurationP95Ms": metric("ai_stream_duration_ms", "p(95)"),
        "aiStreamDurationP99Ms": metric("ai_stream_duration_ms", "p(99)"),
        "aiStreamDurationAvgMs": metric("ai_stream_duration_ms", "avg"),
        "httpRequestFailureRate": metric("http_req_failed", "rate", "value"),
    },
}
Path(os.environ["REPORT_PATH"]).write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
print(json.dumps(report, indent=2))
PY

echo "Benchmark report written to ${REPORT_PATH}"
exit "${K6_STATUS}"
