#!/usr/bin/env bash
#
# Copyright The Reshapr Authors.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
# http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#

# MCP Events, webhook delivery: subscribe a callback, keep the subscription alive, unsubscribe on exit.
# It starts webhook-receiver.py locally (the callback endpoint), then plays the client SDK loop:
#   events/subscribe -> (refresh before refreshBefore, always passing the last persisted cursor) -> events/unsubscribe
# Usage: ./mcp-events-webhook.sh <mcp-endpoint-url> <api-key> [event-name] [arguments-json]
#   e.g. ./mcp-events-webhook.sh http://localhost:7777/mcp/<expositionId> <api-key> orderCreated '{"org":"foobar"}'
# Webhook delivery needs an authenticated exposition (import with `--apiKey`). The gateway must accept the local
# http callback, so start it with RESHAPR_GATEWAY_EVENTS_WEBHOOK_ALLOW_INSECURE=true (development only).
set -euo pipefail
cd "$(dirname "$0")"

URL="${1:?usage: $0 <mcp-endpoint-url> <api-key> [event-name] [arguments-json]}"
KEY="${2:?usage: $0 <mcp-endpoint-url> <api-key> [event-name] [arguments-json]}"
NAME="${3:-orderCreated}"
ARGS="${4:-{\}}"
PORT="${WEBHOOK_PORT:-8099}"
CALLBACK="http://localhost:$PORT/hook"
PV="2026-07-28"
CURSOR_FILE="$(mktemp)"

# The client generates the signing secret: whsec_ + base64 of 32 random bytes.
export WEBHOOK_SECRET="whsec_$(openssl rand -base64 32)"

call() { # method params-json
  curl -sS -H "x-reshapr-key: $KEY" -H 'Content-Type: application/json' -H "MCP-Protocol-Version: $PV" \
    -H "Mcp-Method: $1" -H "Mcp-Name: $NAME" \
    -d "{\"jsonrpc\":\"2.0\",\"id\":$RANDOM,\"method\":\"$1\",\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"$PV\"},\"name\":\"$NAME\",\"arguments\":$ARGS,\"delivery\":{\"mode\":\"webhook\",\"url\":\"$CALLBACK\",\"secret\":\"$WEBHOOK_SECRET\"}$2}}" \
    "$URL"
}

cleanup() {
  trap - EXIT INT TERM
  echo "== events/unsubscribe"
  call events/unsubscribe "" | jq -c '.result // .error' || true
  kill "$RECEIVER" 2>/dev/null || true
  rm -f "$CURSOR_FILE"
}
trap cleanup EXIT INT TERM

./webhook-receiver.py "$PORT" "$CURSOR_FILE" &
RECEIVER=$!
sleep 1

TTL_MS="${TTL_MS:-60000}"
while true; do
  CURSOR=null
  [ -s "$CURSOR_FILE" ] && CURSOR="\"$(cat "$CURSOR_FILE")\""
  echo "== events/subscribe $NAME $ARGS (ttlMs=$TTL_MS, cursor=$CURSOR)"
  RESPONSE="$(call events/subscribe ",\"cursor\":$CURSOR,\"ttlMs\":$TTL_MS")"
  echo "$RESPONSE" | jq -c '.result // .error'
  REFRESH_BEFORE="$(echo "$RESPONSE" | jq -r '.result.refreshBefore // empty')"
  [ -n "$REFRESH_BEFORE" ] || exit 1
  # Refresh at half of what was granted.
  NOW=$(date +%s); UNTIL=$(date -d "$REFRESH_BEFORE" +%s)
  SLEEP=$(( (UNTIL - NOW) / 2 )); [ "$SLEEP" -lt 1 ] && SLEEP=1
  sleep "$SLEEP"
done
