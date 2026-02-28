package com.demo.telemetry.model;

import java.time.Instant;

public class Order {
    private Long id;
    private String customerId;
    private String product;
    private double amount;
    private String status;  // PENDING, PROCESSING, COMPLETED, FAILED
    private Instant createdAt;

    public Order() {}

    public Order(Long id, String customerId, String product, double amount) {
        this.id = id;
        this.customerId = customerId;
        this.product = product;
        this.amount = amount;
        this.status = "PENDING";
        this.createdAt = Instant.now();
    }

    // Getters and setters
    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getCustomerId() { return customerId; }
    public void setCustomerId(String customerId) { this.customerId = customerId; }

    public String getProduct() { return product; }
    public void setProduct(String product) { this.product = product; }

    public double getAmount() { return amount; }
    public void setAmount(double amount) { this.amount = amount; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
