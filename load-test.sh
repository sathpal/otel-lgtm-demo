#!/bin/bash
# ============================================================================
# Load Test Script — generates traffic to populate metrics, logs, and traces
# ============================================================================
# Usage: ./load-test.sh [duration_seconds]
# Default: runs for 120 seconds

set -e

BASE_URL="http://localhost:8080"
DURATION=${1:-120}
END_TIME=$((SECONDS + DURATION))

echo "Starting load test for ${DURATION} seconds..."
echo "Grafana: http://localhost:3000"
echo "Alloy UI: http://localhost:12345"
echo ""

COUNTER=0
while [ $SECONDS -lt $END_TIME ]; do
  COUNTER=$((COUNTER + 1))

  # ── Create normal orders ────────────────────────────────────────────────
  curl -s -X POST "${BASE_URL}/api/orders" \
    -H "Content-Type: application/json" \
    -d "{\"customerId\":\"cust-${RANDOM}\",\"product\":\"Widget-$(( RANDOM % 5 + 1 ))\",\"amount\":$(( RANDOM % 200 + 10 ))}" \
    > /dev/null

  # ── Get an order (may 404 — intentional) ───────────────────────────────
  curl -s "${BASE_URL}/api/orders/$(( RANDOM % 20 + 1 ))" > /dev/null

  # ── Every 10 requests: simulate a slow request ─────────────────────────
  if (( COUNTER % 10 == 0 )); then
    echo "  [${COUNTER}] Sending slow request..."
    curl -s -X POST "${BASE_URL}/api/simulate/slow" \
      -H "Content-Type: application/json" \
      -d '{"product":"SlowWidget"}' \
      > /dev/null &
  fi

  # ── Every 15 requests: simulate an error ───────────────────────────────
  if (( COUNTER % 15 == 0 )); then
    ERRORS=("validation" "database" "timeout")
    ERR=${ERRORS[$((RANDOM % 3))]}
    echo "  [${COUNTER}] Simulating ${ERR} error..."
    curl -s -X POST "${BASE_URL}/api/simulate/error" \
      -H "Content-Type: application/json" \
      -d "{\"type\":\"${ERR}\"}" \
      > /dev/null
  fi

  # ── List orders ─────────────────────────────────────────────────────────
  if (( COUNTER % 5 == 0 )); then
    curl -s "${BASE_URL}/api/orders" > /dev/null
    echo "  [${COUNTER}] Requests sent: ${COUNTER} | Time left: $((END_TIME - SECONDS))s"
  fi

  sleep 0.5
done

echo ""
echo "Load test complete! Sent ${COUNTER} requests."
echo ""
echo "Now open Grafana at http://localhost:3000 and:"
echo "  1. Go to the 'Order Service — Telemetry Correlation' dashboard"
echo "  2. In the Latency panel, look for exemplar dots (◆) and click one → Tempo trace"
echo "  3. In the Logs panel, find a log line and click the TraceID link → Tempo trace"
echo "  4. In Tempo, open a trace and click 'Logs for this trace' → Loki logs"
