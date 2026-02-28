package com.demo.telemetry.service;

import com.demo.telemetry.model.Order;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Order Service — demonstrating end-to-end telemetry correlation.
 *
 * HOW CORRELATION WORKS IN THIS CLASS:
 * ======================================
 *
 * 1. TRACE CONTEXT IN LOGS (automatic, zero code required):
 *    The OTel Java Agent automatically intercepts every Logback log call
 *    and injects the current span's trace_id + span_id into MDC.
 *    logstash-logback-encoder then serialises MDC into the JSON log output.
 *    Result: every log.info/warn/error call below will include:
 *      "trace_id": "abc123def456...",  <- links this log to a Tempo trace
 *      "span_id":  "abc123def456"      <- links to the exact span
 *
 * 2. PROMETHEUS EXEMPLARS (automatic via micrometer-tracing-bridge-otel):
 *    When timer.record() or counter.increment() is called, Micrometer
 *    checks for an active OTel span via the bridge and captures the trace_id
 *    as an exemplar label in the Prometheus exposition format.
 *    Result: Prometheus histogram buckets will show:
 *      order_processing_seconds_bucket{...} 5 # {trace_id="abc123"} 0.042
 *      This lets you click from a latency spike in Grafana → exact trace.
 *
 * 3. MANUAL CHILD SPANS (explicit code for detailed tracing):
 *    We create child spans with tracer.nextSpan() to give each business
 *    operation its own span in the trace. This makes the trace tree richer
 *    and lets you see exactly where time is spent.
 */
@Service
public class OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);
    private static final Random random = new Random();

    private final Map<Long, Order> orders = new ConcurrentHashMap<>();
    private final AtomicLong idSequence = new AtomicLong(1);

    // Micrometer Tracer — bridged to OTel by micrometer-tracing-bridge-otel
    private final Tracer tracer;
    private final MeterRegistry registry;

    // Metrics — exemplars are auto-populated from the current OTel trace context
    private final Timer orderProcessingTimer;
    private final Counter ordersCreated;
    private final Counter ordersFailed;

    public OrderService(Tracer tracer, MeterRegistry registry) {
        this.tracer = tracer;
        this.registry = registry;

        // Timer with histogram buckets — enables Prometheus exemplars per bucket
        this.orderProcessingTimer = Timer.builder("order.processing.seconds")
            .description("Time to process an order end-to-end")
            .tag("service", "order-service")
            .publishPercentileHistogram()   // <-- enables exemplar storage per bucket
            .register(registry);

        this.ordersCreated = Counter.builder("orders.created.total")
            .description("Total orders created")
            .register(registry);

        this.ordersFailed = Counter.builder("orders.failed.total")
            .description("Total orders that failed processing")
            .register(registry);
    }

    /**
     * Create and process a new order.
     *
     * This method demonstrates how trace context flows through:
     * 1. HTTP request arrives → OTel agent creates root span, injects trace_id to MDC
     * 2. We create a child span "validate-order" for the validation step
     * 3. We create a child span "persist-order" for the storage step
     * 4. Each log.info() call automatically gets trace_id + span_id from MDC
     * 5. Timer.record() captures the trace_id as a Prometheus exemplar
     */
    public Order createOrder(Order order) {
        long id = idSequence.getAndIncrement();
        order.setId(id);

        // At this point, MDC already has trace_id from the OTel agent (HTTP span)
        log.info("Creating order id={} customerId={} product={} amount={}",
            id, order.getCustomerId(), order.getProduct(), order.getAmount());

        Timer.Sample sample = Timer.start(registry);  // Start timing (will capture exemplar)

        try {
            // ── Child span 1: Validation ────────────────────────────────────────
            // Creating a child span makes this validation step visible as its own
            // segment in the Tempo trace UI, showing exact start/end times.
            Span validateSpan = tracer.nextSpan().name("validate-order")
                .tag("order.id", String.valueOf(id))
                .start();
            try (Tracer.SpanInScope ws = tracer.withSpan(validateSpan)) {
                // MDC now has the validateSpan's span_id
                log.debug("Validating order id={}", id);
                validateOrder(order);
                log.info("Order validation passed id={}", id);
            } catch (IllegalArgumentException e) {
                validateSpan.error(e);
                validateSpan.tag("error", "true");
                log.warn("Order validation failed id={} reason={}", id, e.getMessage());
                throw e;
            } finally {
                validateSpan.end();
            }

            // ── Child span 2: Persistence ───────────────────────────────────────
            Span persistSpan = tracer.nextSpan().name("persist-order")
                .tag("order.id", String.valueOf(id))
                .start();
            try (Tracer.SpanInScope ws = tracer.withSpan(persistSpan)) {
                log.debug("Persisting order id={}", id);
                simulateDbWrite(order);
                orders.put(id, order);
                order.setStatus("COMPLETED");
                log.info("Order persisted successfully id={} status={}", id, order.getStatus());
            } finally {
                persistSpan.end();
            }

            ordersCreated.increment();
            log.info("Order created successfully id={}", id);
            return order;

        } catch (Exception e) {
            order.setStatus("FAILED");
            ordersFailed.increment();
            log.error("Order creation failed id={} error={}", id, e.getMessage(), e);
            throw e;
        } finally {
            // record() captures current trace_id as Prometheus exemplar automatically
            sample.stop(orderProcessingTimer);
        }
    }

    public Order getOrder(Long id) {
        log.info("Fetching order id={}", id);
        Order order = orders.get(id);
        if (order == null) {
            log.warn("Order not found id={}", id);
            throw new OrderNotFoundException("Order not found: " + id);
        }
        log.info("Order retrieved id={} status={}", id, order.getStatus());
        return order;
    }

    public List<Order> getAllOrders() {
        log.info("Listing all orders count={}", orders.size());
        return new ArrayList<>(orders.values());
    }

    public Order simulateSlowOrder(String product) {
        log.warn("Simulating slow order for product={}", product);
        Order order = new Order(idSequence.getAndIncrement(), "slow-customer", product, 99.99);
        orders.put(order.getId(), order);

        // Simulate slow processing to create interesting latency traces
        Span slowSpan = tracer.nextSpan().name("slow-external-call").start();
        try (Tracer.SpanInScope ws = tracer.withSpan(slowSpan)) {
            int delay = 1000 + random.nextInt(3000);
            log.info("Slow operation started id={} expected_delay_ms={}", order.getId(), delay);
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                slowSpan.error(e);
            }
            log.info("Slow operation completed id={}", order.getId());
        } finally {
            slowSpan.end();
        }

        order.setStatus("COMPLETED");
        return order;
    }

    public void simulateError(String errorType) {
        log.warn("Simulating error type={}", errorType);
        switch (errorType) {
            case "validation" -> throw new IllegalArgumentException("Simulated validation error");
            case "database"   -> throw new RuntimeException("Simulated database connection error");
            case "timeout"    -> throw new RuntimeException("Simulated downstream timeout");
            default -> throw new RuntimeException("Unknown error: " + errorType);
        }
    }

    /**
     * Background task: periodically generates synthetic load to keep the
     * metrics/traces/logs flowing even without manual requests.
     * Runs every 30 seconds.
     */
    @Scheduled(fixedDelay = 30_000)
    public void generateBackgroundLoad() {
        String[] products = {"Widget-A", "Gadget-B", "Doohickey-C", "Thingamajig-D"};
        int count = 3 + random.nextInt(5);
        log.info("Background load generator started batch_size={}", count);

        for (int i = 0; i < count; i++) {
            try {
                Order order = new Order(null,
                    "bg-customer-" + random.nextInt(100),
                    products[random.nextInt(products.length)],
                    10.0 + random.nextDouble() * 200.0);
                createOrder(order);
            } catch (Exception e) {
                // expected occasionally — part of the demo
                log.debug("Background order failed (expected for demo): {}", e.getMessage());
            }
        }
        log.info("Background load generator completed batch_size={}", count);
    }

    // ── Private helpers ──────────────────────────────────────────────────────

    private void validateOrder(Order order) {
        if (order.getAmount() <= 0) {
            throw new IllegalArgumentException("Amount must be positive, got: " + order.getAmount());
        }
        if (order.getCustomerId() == null || order.getCustomerId().isBlank()) {
            throw new IllegalArgumentException("Customer ID is required");
        }
        if (order.getProduct() == null || order.getProduct().isBlank()) {
            throw new IllegalArgumentException("Product is required");
        }
        // Occasionally fail random orders for demo purposes (~5% of the time)
        if (random.nextInt(20) == 0) {
            throw new IllegalArgumentException("Random validation failure for demo purposes");
        }
    }

    private void simulateDbWrite(Order order) {
        // Simulate variable DB write latency (1-50ms) to create interesting histograms
        try {
            Thread.sleep(1 + random.nextInt(50));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static class OrderNotFoundException extends RuntimeException {
        public OrderNotFoundException(String message) { super(message); }
    }
}
