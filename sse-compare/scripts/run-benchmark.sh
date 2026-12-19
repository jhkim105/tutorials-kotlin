#!/usr/bin/env bash
set -euo pipefail

# SSE Compare 벤치마크 실행 스크립트
# 사용법:
#   ./scripts/run-benchmark.sh <arch> <scenario> [--runs=3] [--stages=100,1000] [--docker]
#   ./scripts/run-benchmark.sh --report
#
# 예시:
#   ./scripts/run-benchmark.sh mvc-vt S1
#   ./scripts/run-benchmark.sh webflux-r2dbc S1 --runs=3 --stages=100,500
#   ./scripts/run-benchmark.sh webflux-jdbc S2
#   ./scripts/run-benchmark.sh --report

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
TODAY="$(date +%Y%m%d)"
RESULTS_DIR="$ROOT_DIR/results/$TODAY"
PROMETHEUS_URL="${PROMETHEUS_URL:-http://localhost:9090}"

if [[ "${1:-}" == "--report" ]]; then
  cd "$ROOT_DIR"
  ./gradlew :loadgen:run --no-daemon --args="--mode=report --results-dir=$ROOT_DIR/results"
  exit 0
fi

if [[ $# -lt 2 ]]; then
  echo "Usage: $0 <mvc-vt|webflux-jdbc|webflux-r2dbc> <S1|S2|S3|S4> [--runs=3] [--stages=100,500] [--docker]"
  echo "       $0 --report"
  exit 1
fi

ARCH="$1"
SCENARIO="$2"
shift 2

RUNS=3
STAGES=""
USE_DOCKER=false

for arg in "$@"; do
  case "$arg" in
    --runs=*) RUNS="${arg#*=}" ;;
    --stages=*) STAGES="${arg#*=}" ;;
    --docker) USE_DOCKER=true ;;
    *) echo "Unknown arg: $arg"; exit 1 ;;
  esac
done

case "$ARCH" in
  mvc-vt)
    MODULE="app-mvc-sseemitter"
    DB_PROFILE="db-jpa"
    PORT=8081
    JOB="sse-compare-mvc-sseemitter"
    ;;
  webflux-jdbc)
    MODULE="app-webflux-flow"
    DB_PROFILE="db-jpa"
    PORT=8084
    JOB="sse-compare-webflux-flow"
    ;;
  webflux-r2dbc)
    MODULE="app-webflux-flow"
    DB_PROFILE="db-r2dbc"
    PORT=8084
    JOB="sse-compare-webflux-flow"
    ;;
  *)
    echo "Unknown architecture: $ARCH (expected mvc-vt, webflux-jdbc, webflux-r2dbc)"
    exit 1
    ;;
esac

PROFILES=""
if [[ "${SCENARIO^^}" == "S2" ]]; then
  PROFILES="$DB_PROFILE"
fi

APP_PID=""
cleanup() {
  if [[ "$USE_DOCKER" == "true" ]]; then
    docker compose -f "$ROOT_DIR/infra/compose.yml" --profile "$MODULE" stop "$MODULE" >/dev/null 2>&1 || true
  elif [[ -n "$APP_PID" ]]; then
    kill "$APP_PID" >/dev/null 2>&1 || true
    wait "$APP_PID" >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

cd "$ROOT_DIR"

if [[ "$USE_DOCKER" == "true" ]]; then
  echo "[run-benchmark] Starting $MODULE via Docker Compose (profiles=$PROFILES)..."
  SPRING_PROFILES_ACTIVE="$PROFILES" docker compose -f "$ROOT_DIR/infra/compose.yml" --profile "$MODULE" up -d --build "$MODULE"
else
  echo "[run-benchmark] Building :$MODULE:bootJar..."
  ./gradlew ":$MODULE:bootJar" --no-daemon -x test -q
  JAR_PATH="$(ls "$ROOT_DIR/$MODULE/build/libs/"*.jar | head -n 1)"
  echo "[run-benchmark] Starting $MODULE locally on port $PORT (profiles=$PROFILES)..."
  SPRING_PROFILES_ACTIVE="$PROFILES" java -Xmx512m -Xms512m -XX:+UseG1GC -jar "$JAR_PATH" > "$ROOT_DIR/results/${ARCH}.log" 2>&1 &
  APP_PID=$!
fi

echo "[run-benchmark] Waiting for http://localhost:$PORT/actuator/health..."
for i in $(seq 1 60); do
  if curl -sf "http://localhost:$PORT/actuator/health" >/dev/null 2>&1; then
    echo "[run-benchmark] App is UP."
    break
  fi
  if [[ $i -eq 60 ]]; then
    echo "[run-benchmark] Timed out waiting for app."
    exit 1
  fi
  sleep 1
done

mkdir -p "$RESULTS_DIR"
./gradlew :loadgen:installDist --no-daemon -x test -q
LOADGEN_BIN="$ROOT_DIR/loadgen/build/install/loadgen/bin/loadgen"

for run in $(seq 1 "$RUNS"); do
  echo "[run-benchmark] Running $ARCH / $SCENARIO (run $run/$RUNS)..."
  ARGS="--mode=run --combo=$ARCH --scenario=$SCENARIO --url=http://localhost:$PORT --prometheus=$PROMETHEUS_URL --prometheus-job=$JOB --run=$run --out=$RESULTS_DIR"
  if [[ -n "$STAGES" ]]; then
    ARGS="$ARGS --stages=$STAGES"
  fi
  "$LOADGEN_BIN" $ARGS
done

echo "[run-benchmark] Completed $ARCH / $SCENARIO ($RUNS runs). Results in $RESULTS_DIR"
