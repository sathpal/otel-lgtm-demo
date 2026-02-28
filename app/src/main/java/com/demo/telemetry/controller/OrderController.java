package com.demo.telemetry.controller;

import com.demo.telemetry.model.Order;
import com.demo.telemetry.service.OrderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * Order REST Controller
 *
 * The OTel Java Agent automatically instruments every @RequestMapping method:
 * - Creates an HTTP server span with name "GET /api/orders/{id}" etc.
 * - Injects trace_id + span_id into Logback MDC
 * - Records http.server.request.duration metrics with exemplars
 *
 * You do NOT need any OTel annotations here — the agent handles everything.
 */
@RestController
@RequestMapping("/api")
public class OrderController {

    private static final Logger log = LoggerFactory.getLogger(OrderController.class);

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    // ── Order CRUD ───────────────────────────────────────────────────────────

    /**
     * Create a new order.
     * POST /api/orders
     * Body: {"customerId":"cust-1","product":"Widget","amount":49.99}
     */
    @PostMapping("/orders")
    public ResponseEntity<Order> createOrder(@RequestBody Order order) {
        // trace_id is already in MDC — this log line will have it automatically
        log.info("POST /api/orders received customerId={} product={}",
            order.getCustomerId(), order.getProduct());
        Order created = orderService.createOrder(order);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    /**
     * Get order by ID.
     * GET /api/orders/{id}
     */
    @GetMapping("/orders/{id}")
    public ResponseEntity<Order> getOrder(@PathVariable Long id) {
        log.info("GET /api/orders/{} received", id);
        Order order = orderService.getOrder(id);
        return ResponseEntity.ok(order);
    }

    /**
     * List all orders.
     * GET /api/orders
     */
    @GetMapping("/orders")
    public ResponseEntity<List<Order>> getAllOrders() {
        log.info("GET /api/orders received");
        return ResponseEntity.ok(orderService.getAllOrders());
    }

    // ── Simulation endpoints (for demo/testing) ───────────────────────────────

    /**
     * Simulate a slow request to create high-latency traces.
     * POST /api/simulate/slow
     * Body: {"product":"SlowWidget"}
     */
    @PostMapping("/simulate/slow")
    public ResponseEntity<Order> simulateSlow(@RequestBody Map<String, String> body) {
        String product = body.getOrDefault("product", "demo-product");
        log.info("Simulating slow order for product={}", product);
        Order order = orderService.simulateSlowOrder(product);
        return ResponseEntity.ok(order);
    }

    /**
     * Simulate an error to create error traces and error logs.
     * POST /api/simulate/error
     * Body: {"type":"validation"}  -- options: validation, database, timeout
     */
    @PostMapping("/simulate/error")
    public ResponseEntity<Map<String, String>> simulateError(@RequestBody Map<String, String> body) {
        String errorType = body.getOrDefault("type", "validation");
        log.info("Simulating error type={}", errorType);
        orderService.simulateError(errorType);
        return ResponseEntity.ok(Map.of("status", "ok"));  // never reached
    }

    // ── Exception handlers ───────────────────────────────────────────────────

    @ExceptionHandler(OrderService.OrderNotFoundException.class)
    public ResponseEntity<Map<String, String>> handleNotFound(OrderService.OrderNotFoundException e) {
        // This error log will have trace_id in MDC — visible in Loki query
        log.warn("Order not found: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
            .body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> handleValidationError(IllegalArgumentException e) {
        log.warn("Validation error: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<Map<String, String>> handleError(RuntimeException e) {
        // ERROR level log — use in Grafana: {service_name="order-service"} |= "ERROR"
        log.error("Unhandled error: {}", e.getMessage(), e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
            .body(Map.of("error", e.getMessage()));
    }
}
