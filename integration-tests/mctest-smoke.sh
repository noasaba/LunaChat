#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
MCTEST_BIN="${MCTEST_BIN:-mctest}"
TEST_DIR="$(mktemp -d "${TMPDIR:-/private/tmp}/lunachat-mctest-smoke-XXXXXX")"
SERVER_PORT="${MCTEST_PORT:-$((30000 + ($$ % 18000)))}"
RCON_PORT="${MCTEST_RCON_PORT:-$((50000 + ($$ % 14000)))}"

pick_free_port() {
  local candidate="$1"
  while (( candidate < 65536 )); do
    if ! command -v lsof >/dev/null 2>&1 || ! lsof -nP -iTCP:"$candidate" -sTCP:LISTEN >/dev/null 2>&1; then
      printf '%s\n' "$candidate"
      return 0
    fi
    candidate=$((candidate + 1))
  done
  return 1
}

if [[ -z "${MCTEST_PORT:-}" ]]; then
  SERVER_PORT="$(pick_free_port "$SERVER_PORT")"
fi
if [[ -z "${MCTEST_RCON_PORT:-}" ]]; then
  RCON_PORT="$(pick_free_port "$RCON_PORT")"
fi

PROJECT_SUFFIX="$(printf '%s' "${TEST_DIR##*/}" | tr '[:upper:]' '[:lower:]')"
export COMPOSE_PROJECT_NAME="lunachat-smoke-$PROJECT_SUFFIX"

cleanup() {
  "$MCTEST_BIN" down --dir "$TEST_DIR" --purge >/dev/null 2>&1 || true
}
trap cleanup EXIT

cd "$REPO_ROOT"
mvn -o clean verify

PAPER_JAR="$REPO_ROOT/lunachat-paper/target/LunaChat.jar"
PLUGIN_VERSION="$(unzip -p "$PAPER_JAR" plugin.yml | sed -n 's/^version: *//p' | head -1)"
[[ -n "$PLUGIN_VERSION" ]] || { echo "Could not read LunaChat version from Paper JAR" >&2; exit 1; }

"$MCTEST_BIN" up 26.2 \
  --dir "$TEST_DIR" \
  --port "$SERVER_PORT" \
  --rcon-port "$RCON_PORT" \
  --paper 1 \
  --memory 512M \
  --plugin "$PAPER_JAR" \
  --fresh \
  --timeout 180s

STATUS="$("$MCTEST_BIN" status --dir "$TEST_DIR" --json)"
printf '%s\n' "$STATUS"
grep -q '"status": "ready"' <<<"$STATUS" || {
  echo "Paper did not become ready" >&2
  exit 1
}

LOGS="$("$MCTEST_BIN" logs paper-1 --dir "$TEST_DIR" --tail 300)"
grep -F "Enabling LunaChat v$PLUGIN_VERSION" <<<"$LOGS" || {
  echo "LunaChat $PLUGIN_VERSION did not load in Paper" >&2
  exit 1
}
if grep -E "LunaChat.*(failed|SEVERE)|UnsupportedClassVersionError" <<<"$LOGS"; then
  echo "LunaChat startup failure found" >&2
  exit 1
fi
