#!/usr/bin/env bash
# Starts the real app in Docker, uses it like a client would, and writes the proof
# to target/verify/report.md. Every project copy gets its own port and database.
set -euo pipefail
cd "$(dirname "$0")/.."
docker_app=/Applications/Docker.app/Contents/Resources/bin
if [ -d "$docker_app" ]; then export PATH="$docker_app:$PATH"; fi
id=$(pwd | cksum | cut -d' ' -f1)
port=$((20000 + id % 10000)); db_port=$((30000 + id % 10000))
url="http://localhost:$port"; name="verify-$id"
out=target/verify; mkdir -p "$out"; report="$out/report.md"
export POSTGRES_PASSWORD=verify-only POSTGRES_PORT=$db_port

cat > "$out/compose.verify.yaml" <<Y
services:
  postgres:
    container_name: !reset null
  scheduler:
    container_name: !reset null
    ports: !override ["$port:8080"]
    environment:
      APP_WORKER_LEASE_DURATION: 5s
      APP_WORKER_HEARTBEAT_INTERVAL_MS: 1000
      APP_WORKER_REAPER_INTERVAL_MS: 1000
      APP_WORKER_RETRY_INITIAL_BACKOFF: 1s
networks:
  scheduler:
    name: $name
Y
dc() { docker compose -p "$name" -f compose.yaml -f "$out/compose.verify.yaml" "$@"; }
finish() { dc logs --no-color scheduler > "$out/app.log" 2>&1 || true; dc down -v >/dev/null 2>&1 || true; }
trap finish EXIT

field() { python3 -c 'import json,sys
v=json.load(sys.stdin)
for k in sys.argv[1].split("."): v=v[int(k)] if isinstance(v,list) else v[k]
print(v)' "$1"; }
submit() { curl -fsS -X POST "$url/api/jobs" -H 'Content-Type: application/json' -d "$1" | field id; }
status() { curl -fsS "$url/api/jobs/$1" | field "${2:-status}"; }
wait_for() {
  for _ in $(seq 1 60); do
    if [ "$(status "$1" 2>/dev/null || true)" = "$2" ]; then return 0; fi
    sleep 0.5
  done
  echo "FAILED: job $1 is $(status "$1" || echo unreachable), expected $2" | tee -a "$report" >&2
  exit 1
}
proof() { echo "- $1" | tee -a "$report"; }

echo "# Proof from the running app, $(date '+%Y-%m-%d %H:%M'), commit $(git rev-parse --short HEAD)" > "$report"
echo "Starting the app on $url ..."
dc up -d --build --wait > "$out/build.log" 2>&1 || { tail -40 "$out/build.log" >&2; exit 1; }

job=$(submit '{"type":"noop"}'); wait_for "$job" SUCCEEDED
proof "A normal job finished: SUCCEEDED"

job=$(submit '{"type":"always-fail","maxAttempts":2}'); wait_for "$job" FAILED
[ "$(status "$job" attempts)" = 2 ]
curl -fsS "$url/api/jobs/dead-letter?limit=50" | grep -q "$job"
proof "A broken job was tried 2 times, then moved to the dead-letter queue"

job=$(submit '{"type":"noop","delaySeconds":600}')
curl -fsS -X POST "$url/api/jobs/$job/cancel" >/dev/null; wait_for "$job" CANCELLED
proof "A waiting job was cancelled: CANCELLED"

job=$(submit '{"type":"sleep","payload":"{\"millis\":8000}"}'); wait_for "$job" RUNNING
dc kill -s SIGKILL scheduler >/dev/null 2>&1
dc up -d --wait scheduler >/dev/null 2>&1
wait_for "$job" SUCCEEDED
history=$(curl -fsS "$url/api/jobs/$job" | python3 -c 'import json,sys
print(" then ".join(a["outcome"] for a in sorted(json.load(sys.stdin)["attemptHistory"], key=lambda a: a["attemptNumber"])))')
[ "$history" = "ABANDONED then SUCCEEDED" ] || { echo "FAILED: crash history was $history" >&2; exit 1; }
proof "The server was killed in the middle of a job. After restart the job recovered: $history"
echo "All real-app checks passed. Proof: $report"
