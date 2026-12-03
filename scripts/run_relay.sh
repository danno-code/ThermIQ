#!/usr/bin/env bash
set -euo pipefail

repo=$(cd "$(dirname "$0")/.." && pwd)
debug_flags=${THERMIQ_DEBUG:-}
raw_log_path=${THERMIQ_RAW_LOG_PATH:-}
caddy_config=${THERMIQ_CADDYFILE:-"$HOME/.config/thermiq/Caddyfile"}
explicit_caddy=0
use_caddy=1
detach=0
local_mode=0
build_flag="--build"
host=${THERMIQ_API_HOST:-127.0.0.1}
port=${THERMIQ_API_PORT:-8000}

usage() {
  cat <<'EOF'
Usage: bash scripts/run_relay.sh [options]

Start ThermIQ's relay receiver (Docker Compose by default, or --local Uvicorn)
and optional Caddy TLS reverse proxy.

Options:
  --debug storelog       Write received raw telemetry to logs/raw_telemetry.jsonl
  --raw-log-path PATH    Override raw telemetry JSONL output path (--local mode)
  --caddy-config PATH    Caddyfile path (default: ~/.config/thermiq/Caddyfile)
  --no-caddy             Do not start Caddy
  --detach               Start Compose in background and exit without starting Caddy
  --no-build             Skip docker compose --build
  --local                Run apps/api/main.py locally instead of Docker Compose
  -h, --help             Show this help message
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --debug)
      [[ $# -ge 2 ]] || { echo "Missing value for --debug (supported: storelog)" >&2; exit 2; }
      debug_flags="${debug_flags:+$debug_flags,}$2"
      shift 2
      ;;
    --debug=*)
      debug_flags="${debug_flags:+$debug_flags,}${1#*=}"
      shift
      ;;
    --raw-log-path)
      [[ $# -ge 2 ]] || { echo "Missing value for --raw-log-path" >&2; exit 2; }
      raw_log_path=$2
      shift 2
      ;;
    --raw-log-path=*)
      raw_log_path=${1#*=}
      shift
      ;;
    --caddy-config)
      [[ $# -ge 2 ]] || { echo "Missing value for --caddy-config" >&2; exit 2; }
      caddy_config=$2
      explicit_caddy=1
      shift 2
      ;;
    --caddy-config=*)
      caddy_config=${1#*=}
      explicit_caddy=1
      shift
      ;;
    --no-caddy)
      use_caddy=0
      shift
      ;;
    --detach)
      detach=1
      shift
      ;;
    --no-build)
      build_flag=""
      shift
      ;;
    --local)
      local_mode=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
done

if [[ -n "$debug_flags" ]]; then
  normalized=$(printf '%s' "$debug_flags" | tr ', ' '\n\n' | tr '[:upper:]' '[:lower:]' | awk 'NF')
  while IFS= read -r token; do
    if [[ "$token" != "storelog" ]]; then
      echo "Unsupported debug option: $token (supported: storelog)" >&2
      exit 2
    fi
  done <<< "$normalized"
fi

mkdir -p "$repo/logs"
if [[ "$local_mode" -eq 0 ]]; then
  chmod 0777 "$repo/logs"
  if [[ -f "$repo/logs/raw_telemetry.jsonl" ]]; then
    chmod 0666 "$repo/logs/raw_telemetry.jsonl"
  fi
fi

if [[ "$local_mode" -eq 1 ]]; then
  api="$repo/apps/api"
  python_bin="$api/.venv/bin/python"
  [[ -x "$python_bin" ]] || python_bin=${THERMIQ_PYTHON:-python3}
  if [[ -f "$repo/.env" ]]; then
    set -a
    # shellcheck disable=SC1091
    source "$repo/.env"
    set +a
  fi
  api_args=("$api/main.py" --host "$host" --port "$port")
  if [[ -n "$debug_flags" ]]; then
    api_args+=(--debug "$debug_flags")
  fi
  if [[ -n "$raw_log_path" ]]; then
    api_args+=(--raw-log-path "$raw_log_path")
  fi
  if [[ "$use_caddy" -eq 0 || "$detach" -eq 1 ]]; then
    exec "$python_bin" "${api_args[@]}"
  fi
  "$python_bin" "${api_args[@]}" &
  api_pid=$!
  trap 'kill "$api_pid" 2>/dev/null || true; wait "$api_pid" 2>/dev/null || true' EXIT INT TERM
else
  cd "$repo"
  compose_args=(up -d --wait)
  if [[ -n "$build_flag" ]]; then
    compose_args+=("$build_flag")
  fi
  if [[ "$debug_flags" == *"storelog"* ]]; then
    export THERMIQ_RAM_SIZE="${THERMIQ_RAM_SIZE:-256m}"
  fi
  THERMIQ_DEBUG="$debug_flags" docker compose "${compose_args[@]}"
  echo "ThermIQ Compose stack is up (THERMIQ_DEBUG=${debug_flags:-off})."
  if [[ -n "$debug_flags" ]]; then
    echo "Raw telemetry storelog: $repo/logs/raw_telemetry.jsonl"
  fi
fi

if [[ "$detach" -eq 1 || "$use_caddy" -eq 0 ]]; then
  exit 0
fi

if [[ ! -f "$caddy_config" ]]; then
  if [[ "$explicit_caddy" -eq 1 ]]; then
    echo "Caddyfile not found: $caddy_config" >&2
    exit 1
  fi
  echo "No Caddyfile at $caddy_config; skipping Caddy startup."
  if [[ "$local_mode" -eq 1 ]]; then
    wait "$api_pid"
  fi
  exit 0
fi

if ! command -v caddy >/dev/null 2>&1; then
  echo "caddy binary not found on PATH." >&2
  exit 1
fi

echo "Starting Caddy with $caddy_config ..."
if [[ "$local_mode" -eq 1 ]]; then
  caddy run --config "$caddy_config" --adapter caddyfile
else
  exec caddy run --config "$caddy_config" --adapter caddyfile
fi
