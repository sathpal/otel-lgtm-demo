# End-to-End Telemetry Correlation: Java + Alloy + LGTM

A production-grade demo showing how **metrics**, **logs**, and **traces** are correlated
using a single shared key — the **Trace ID** — so you can navigate freely between them.

## Stack

| Component | Role | Port |
|---|---|---|
| **Java Spring Boot** | Instrumented application (OTel agent) | 8080 |
| **Grafana Alloy** | Unified collector (OTLP receiver + Prometheus scraper) | 4317, 12345 |
| **Loki** | Log storage & query | 3100 |
| **Tempo** | Trace storage & query | 3200 |
| **Prometheus** | Metric storage with exemplar support | 9090 |
| **Grafana** | Visualization with correlation links | **3000** |

---

## Quick Start

```bash
cd otel-lgtm-demo
docker-compose up -d        # builds app (~3 min first time), starts all services
./load-test.sh              # generates traffic for 2 minutes
open http://localhost:3000  # open Grafana
```

Wait ~90 seconds after `docker-compose up` for the Java app to finish building and start.

Check everything is healthy:
```bash
docker-compose ps                           # all should be "running"
curl http://localhost:8080/actuator/health  # {"status":"UP"}
curl http://localhost:9090/targets          # Prometheus target list
open http://localhost:12345                 # Alloy pipeline UI
```

---

## Architecture

```
┌─────────────────────────────────────────────────────────────────────┐
│  Java App  (OTel Agent 2.10 auto-instruments Spring MVC + Logback)  │
│                                                                     │
│  HTTP Request arrives                                               │
│  ├── OTel agent creates Span { traceId: "abc123", spanId: "def" }   │
│  ├── Agent injects traceId + spanId into Logback MDC                │
│  ├── App emits logs → every line has trace_id in JSON               │
│  ├── App records metrics → Micrometer captures trace_id as exemplar │
│  └── Agent sends span via OTLP/gRPC  ──────────────────────────────┐│
│                                                                    ││
└────────────────────────────────────────────────────────────────────┼┘
                                                                     │
              ┌──────────────────────────────────────────────────────▼──┐
              │                  Grafana Alloy                           │
              │  otelcol.receiver.otlp "default" { port 4317 }          │
              │  ├── traces ──► batch ──► otelcol.exporter.otlp (Tempo) │
              │  ├── logs   ──► otelcol.exporter.loki ──► loki.write    │
              │  └── prometheus.scrape /actuator/prometheus              │
              │          └──► prometheus.remote_write (Prometheus)       │
              └──────────────────────────────────────────────────────────┘
                         │                │                │
                         ▼                ▼                ▼
                    Tempo:3200       Loki:3100      Prometheus:9090
                    (traces)         (logs)          (metrics + exemplars)
                         │                │                │
                         └────────────────┼────────────────┘
                                          ▼
                                    Grafana:3000
                             (datasources configured with
                              cross-signal correlation links)
```

---

## How Correlation Works

The entire correlation mechanism rests on one concept: **every request gets a `trace_id`
that is embedded in all three signal types**.

### The Correlation Key: Trace ID

A trace ID is a 128-bit (32-hex-char) unique identifier, e.g.:
```
abc123def456abc123def456abc123de
```

It is created once per request and flows through:
- The **trace** (as the root trace identifier)
- Every **log line** emitted during that request (injected by OTel agent into MDC)
- **Metric exemplars** (captured by Micrometer's OTel bridge)

---

### Correlation Flow 1: Metric → Trace (via Prometheus Exemplars)

**Scenario**: You see a latency spike in the dashboard. You want to find the slow trace.

```
Grafana metric panel (p99 latency spike at 14:05:30)
  └─► Click the ◆ exemplar dot on the spike
      └─► Grafana reads: exemplar {trace_id="abc123def456"} at that timestamp
          └─► Opens Tempo: trace abc123def456
              └─► You see the full call tree with each span's duration
```

**What makes this possible in code:**

Step 1 — Enable histogram buckets in `application.properties`:
```properties
# This switches Micrometer from simple counters to full histograms.
# Exemplars can only attach to histogram bucket observations.
management.metrics.distribution.percentiles-histogram.http.server.requests=true
```

Step 2 — The `micrometer-tracing-bridge-otel` dependency bridges Micrometer to OTel:
```xml
<!-- pom.xml -->
<dependency>
    <groupId>io.micrometer</groupId>
    <artifactId>micrometer-tracing-bridge-otel</artifactId>
</dependency>
```
This bridge makes Micrometer's `Tracer` read the current span from `GlobalOpenTelemetry`
(which the OTel Java Agent provides). When a histogram bucket is recorded, Micrometer
calls `tracer.currentSpan()` and extracts the `trace_id` as an exemplar label.

Step 3 — The Prometheus endpoint exposes exemplars in OpenMetrics format:
```
# HELP http_server_requests_seconds Duration of HTTP server requests
# TYPE http_server_requests_seconds histogram
http_server_requests_seconds_bucket{method="POST",uri="/api/orders",le="0.1"} 42 # {trace_id="abc123def456"} 0.087 1704067200.000
http_server_requests_seconds_bucket{method="POST",uri="/api/orders",le="0.25"} 48
```
The `# {trace_id="abc123"} 0.087` is the **exemplar** — it says "this bucket was last
filled by a request that took 0.087s and had trace_id=abc123".

Step 4 — Alloy scrapes in OpenMetrics format (preserving exemplars) and remote_writes to
Prometheus with `--enable-feature=exemplar-storage`.

Step 5 — Grafana Prometheus datasource links exemplars to Tempo:
```yaml
# grafana/provisioning/datasources/datasources.yaml
- name: Prometheus
  jsonData:
    exemplarTraceIdDestinations:
      - name: trace_id      # the exemplar label key
        datasourceUid: tempo # "click trace_id → open Tempo"
```

---

### Correlation Flow 2: Log → Trace (via Loki Derived Fields)

**Scenario**: You find an error in the logs. You want to see the full trace for that request.

```
Grafana Loki Explore
  └─► Query: {service_name="order-service"} |= "ERROR"
      └─► Log line: {..., "trace_id":"abc123def456", "message":"Order validation failed"}
          └─► Click the [TraceID] link next to the log line
              └─► Opens Tempo: trace abc123def456
                  └─► You see exactly which span failed and why
```

**What makes this possible in code:**

Step 1 — OTel agent auto-instruments Logback to inject trace context into MDC.
**No code required.** When the agent starts, it patches Logback's `AppenderBase` to call:
```java
// This happens inside the OTel agent — you don't write this
MDC.put("trace_id",   currentSpan.getSpanContext().getTraceId());
MDC.put("span_id",    currentSpan.getSpanContext().getSpanId());
MDC.put("trace_flags","01");
```

Step 2 — `logstash-logback-encoder` serialises all MDC keys into JSON.
Every log call in your application:
```java
// Your code — no OTel imports needed
log.info("Processing order id={} amount={}", order.getId(), order.getAmount());
```
Produces this JSON (trace context is automatic):
```json
{
  "timestamp": "2024-01-15T14:05:30.123Z",
  "level": "INFO",
  "logger_name": "com.demo.telemetry.service.OrderService",
  "message": "Processing order id=42 amount=99.99",
  "trace_id": "abc123def456abc123def456abc123de",
  "span_id": "abc123def456abc1",
  "trace_flags": "01",
  "service_name": "order-service"
}
```

Step 3 — Alloy's `otelcol.exporter.loki` converts OTLP log records to Loki entries,
preserving the structured JSON body and mapping OTel resource attributes to Loki labels.

Step 4 — Grafana Loki datasource uses **derived fields** to make `trace_id` clickable:
```yaml
# grafana/provisioning/datasources/datasources.yaml
- name: Loki
  jsonData:
    derivedFields:
      - name: TraceID
        # Regex extracts the trace_id value from the JSON log body
        matcherRegex: '"trace_id"\s*:\s*"(\w+)"'
        url: '${__value.raw}'
        # Link opens in Tempo datasource (not a raw URL)
        datasourceUid: tempo
```
Grafana applies this regex to every displayed log line. When it matches, a `[TraceID]`
link badge appears next to the log. Clicking it calls Tempo's trace API with the extracted
trace ID and opens the trace explorer.

---

### Correlation Flow 3: Trace → Log (via Tempo tracesToLogsV2)

**Scenario**: You're debugging a slow trace in Tempo. You want to see all log lines
emitted during that request.

```
Grafana Tempo trace explorer
  └─► Open any trace
      └─► Click "Logs" tab (or "Logs for this span" in span detail)
          └─► Grafana queries Loki: {trace_id="abc123def456"}
              └─► Shows every log.info/warn/error that happened during that trace
```

**What makes this possible:**

Configured in the Tempo datasource:
```yaml
# grafana/provisioning/datasources/datasources.yaml
- name: Tempo
  jsonData:
    tracesToLogsV2:
      datasourceUid: loki        # query THIS datasource for logs
      filterByTraceID: true      # filter Loki by the trace's trace_id
      spanStartTimeShift: '-100ms'
      spanEndTimeShift: '100ms'
      tags:
        - key: service.name      # OTel resource attribute
          value: service_name    # Loki label name
```

When you click "Logs for this trace", Grafana constructs a Loki query like:
```logql
{service_name="order-service", trace_id="abc123def456"}
```
This returns all log lines tagged with that trace ID during the trace's time window.

---

### Correlation Flow 4: Trace → Metrics (via tracesToMetrics)

**Scenario**: From a slow trace, you want to see if this was an isolated incident or
if many requests were slow at the same time.

```
Grafana Tempo trace explorer
  └─► Open a slow trace
      └─► Click "Metrics" tab
          └─► Grafana queries Prometheus with pre-defined queries filtered to:
              - service name from the trace
              - time window centered on the trace
              └─► Shows request rate, error rate, p99 latency for that service
                  during the time period
```

Configured in the Tempo datasource:
```yaml
tracesToMetrics:
  datasourceUid: prometheus
  queries:
    - name: 'Request rate'
      query: 'rate(http_server_requests_seconds_count{service="${__tags.service}"}[5m])'
    - name: 'P99 Latency'
      query: 'histogram_quantile(0.99, rate(http_server_requests_seconds_bucket{service="${__tags.service}"}[5m]))'
```

---

### Correlation Flow 5: Service Graph (Tempo metrics_generator)

Tempo automatically generates **RED metrics** (Rate, Errors, Duration) from spans and
writes them to Prometheus. This powers the service graph in Grafana.

```yaml
# tempo/config.yaml
metrics_generator:
  processors:
    - service-graphs   # generates edges between services
    - span-metrics     # generates per-span-name histograms
  storage:
    remote_write:
      - url: http://prometheus:9090/api/v1/write
```

Metrics generated by Tempo:
```promql
# Request rate between services
traces_service_graph_request_total

# Latency between services
traces_service_graph_request_duration_seconds_bucket

# Per-span metrics with histogram
traces_spanmetrics_duration_milliseconds_bucket
```

These appear in the Prometheus datasource and can be used in dashboards alongside
your application metrics.

---

## Code Walkthrough

### OrderService.java — Manual Spans + Metrics with Exemplars

```java
public Order createOrder(Order order) {
    // ① At this point, the OTel agent has ALREADY:
    //    - Created an HTTP server span for POST /api/orders
    //    - Injected trace_id + span_id into MDC
    //    This log line will have trace context automatically:
    log.info("Creating order id={}", order.getId());

    // ② Start a timer BEFORE starting child spans.
    //    When sample.stop() is called, Micrometer captures the CURRENT trace_id
    //    (the HTTP span's trace_id) as a Prometheus exemplar.
    Timer.Sample sample = Timer.start(registry);

    // ③ Create a child span for the validation step.
    //    This gives validation its own segment in the Tempo trace UI.
    Span validateSpan = tracer.nextSpan().name("validate-order")
        .tag("order.id", String.valueOf(order.getId()))
        .start();
    try (Tracer.SpanInScope ws = tracer.withSpan(validateSpan)) {
        // ④ While inside validateSpan, MDC has validateSpan's span_id.
        //    The trace_id remains the SAME (it's the root trace).
        log.debug("Validating order"); // → trace_id same, span_id is validateSpan's id
        validateOrder(order);
        log.info("Validation passed");
    } catch (Exception e) {
        validateSpan.error(e);   // marks this span as errored in Tempo
        throw e;
    } finally {
        validateSpan.end();
    }

    // ⑤ When sample.stop() is called, Micrometer calls tracer.currentSpan()
    //    to get the active trace context. It embeds the trace_id as an exemplar:
    //    order_processing_seconds_bucket{...} 1 # {trace_id="abc123"} 0.045
    sample.stop(orderProcessingTimer);

    return order;
}
```

### logback-spring.xml — JSON format with all MDC fields

```xml
<appender name="JSON_STDOUT" class="ch.qos.logback.core.ConsoleAppender">
  <encoder class="net.logstash.logback.encoder.LogstashEncoder">
    <!-- Static metadata on every log line -->
    <customFields>{"service_name":"order-service"}</customFields>
    <!-- LogstashEncoder automatically includes ALL MDC keys.
         The OTel agent populates MDC with: trace_id, span_id, trace_flags -->
  </encoder>
</appender>
```

### alloy/config.alloy — The Signal Router

```alloy
// ONE receiver handles both traces and logs from the OTel agent
otelcol.receiver.otlp "default" {
  grpc { endpoint = "0.0.0.0:4317" }
  output {
    traces = [otelcol.processor.batch.default.input]  // → Tempo
    logs   = [otelcol.exporter.loki.default.input]    // → Loki
  }
}

// Prometheus scrape WITH OpenMetrics format to preserve exemplars
prometheus.scrape "app" {
  targets      = [{"__address__" = "app:8080"}]
  metrics_path = "/actuator/prometheus"
  params = { "format" = ["openmetrics-text"] }  // preserves exemplars!
  forward_to   = [prometheus.remote_write.default.receiver]
}
```

---

## Hands-On Correlation Walkthrough

After running `./load-test.sh`:

### Exercise 1: Metric → Trace

1. Open http://localhost:3000
2. Go to **Dashboards → Order Service — Telemetry Correlation**
3. In the **"HTTP Latency Percentiles"** panel, look for ◆ diamond dots (exemplars)
4. Hover over a dot — it shows `trace_id: abc123...`
5. Click the dot → Tempo trace opens
6. Explore the span tree: `POST /api/orders` → `validate-order` → `persist-order`

### Exercise 2: Log → Trace

1. In the dashboard, find the **"Errors & Warnings"** logs panel
2. Find a log line with `"level":"WARN"` or `"level":"ERROR"`
3. Notice the **[TraceID]** badge on the right side of the log line
4. Click `[TraceID]` → Tempo trace for that exact request opens
5. See which span caused the error (it will be marked in red)

### Exercise 3: Trace → Log

1. In Grafana, go to **Explore** → select **Tempo** datasource
2. Click **Search** → Service: `order-service` → Run query
3. Click any trace row to open the trace detail
4. In the trace detail, click **"Logs"** tab
5. Loki shows all log lines with that `trace_id` — you can read exactly what happened

### Exercise 4: Trace → Metrics

1. In Tempo trace explorer, open a trace
2. Click on any span to expand its detail panel
3. Click the **"Related metrics"** link
4. Prometheus panels appear showing request rate and latency at that time window

---

## Simulating Interesting Scenarios

```bash
# Create a normal order
curl -X POST http://localhost:8080/api/orders \
  -H "Content-Type: application/json" \
  -d '{"customerId":"cust-1","product":"Widget","amount":49.99}'

# Simulate a slow request (1-4 second delay)
curl -X POST http://localhost:8080/api/simulate/slow \
  -H "Content-Type: application/json" \
  -d '{"product":"SlowWidget"}'

# Simulate validation error (400 Bad Request)
curl -X POST http://localhost:8080/api/simulate/error \
  -H "Content-Type: application/json" \
  -d '{"type":"validation"}'

# Simulate database error (500 Internal Server Error)
curl -X POST http://localhost:8080/api/simulate/error \
  -H "Content-Type: application/json" \
  -d '{"type":"database"}'

# Get all orders
curl http://localhost:8080/api/orders

# Get non-existent order (404 — creates warning log with trace_id)
curl http://localhost:8080/api/orders/9999
```

After each request, the Grafana dashboard auto-refreshes (30s) and you can:
- See the new request in the metrics panels
- See the log entry in the logs panel
- Find the trace in the Tempo panel

---

## How to Read Correlation in Raw Data

### Prometheus exemplar (from `/actuator/prometheus`):
```
# Histogram bucket with exemplar (OpenMetrics format)
http_server_requests_seconds_bucket{
  exception="none",method="POST",outcome="SUCCESS",
  status="201",uri="/api/orders",le="0.1"
} 15 # {trace_id="abc123def456abc123def456abc123de",span_id="def456abc123def4"} 0.087 1704067200.000
       ^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
       This is the EXEMPLAR — trace_id links this metric observation to a specific trace
```

### Loki log entry (from OTLP → Alloy → Loki):
```json
{
  "timestamp": "2024-01-15T14:05:30.123Z",
  "level": "INFO",
  "logger_name": "com.demo.telemetry.service.OrderService",
  "message": "Creating order id=42 amount=99.99",
  "trace_id": "abc123def456abc123def456abc123de",
  "span_id": "7890abcdef012345",
  "trace_flags": "01",
  "service_name": "order-service",
  "environment": "local"
}
```
The `trace_id` value is IDENTICAL to the one in the Prometheus exemplar above.

### Tempo trace (OTLP span data):
```
TraceID: abc123def456abc123def456abc123de   ← same trace_id in all signals
Spans:
  POST /api/orders          [0ms → 92ms]   ← HTTP server span (auto by OTel agent)
    validate-order          [2ms → 15ms]   ← manual child span
    persist-order           [16ms → 88ms]  ← manual child span
```

---

## Troubleshooting

**App not starting / OTel agent download fails:**
```bash
# Pre-download the agent if network is slow
docker exec order-service ls -la /app/opentelemetry-javaagent.jar
# If missing, rebuild: docker-compose build app
```

**No traces in Tempo:**
```bash
# Check Alloy is receiving data
open http://localhost:12345  # Alloy UI → check otelcol.receiver.otlp graph
# Check app is sending to Alloy
docker-compose logs app | grep "otlp"
```

**No logs in Loki:**
```bash
# Check Loki is healthy
curl http://localhost:3100/ready
# Check Alloy loki.write component
open http://localhost:12345  # → Graph view → loki.write node
```

**No exemplars in Prometheus:**
```bash
# Check Prometheus has exemplar storage enabled
curl http://localhost:9090/api/v1/query?query=http_server_requests_seconds_bucket | jq '.data.result[0]'
# Look for exemplar data in Prometheus UI
open http://localhost:9090/graph
# Query: http_server_requests_seconds_bucket{uri="/api/orders"}
```

**Grafana datasources not working:**
```bash
# Check datasource health
curl http://localhost:3000/api/datasources
```

---

## Service URLs

| Service | URL | Purpose |
|---|---|---|
| **Grafana** | http://localhost:3000 | Main visualization UI |
| **Alloy UI** | http://localhost:12345 | Pipeline health, component graph |
| **Prometheus** | http://localhost:9090 | Raw metrics + exemplar browser |
| **Loki** | http://localhost:3100/ready | Loki health check |
| **Tempo** | http://localhost:3200/ready | Tempo health check |
| **App** | http://localhost:8080/actuator | App health + metrics |
