package com.demo.telemetry;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class TelemetryDemoApplication {
    public static void main(String[] args) {
        SpringApplication.run(TelemetryDemoApplication.class, args);
    }
}
