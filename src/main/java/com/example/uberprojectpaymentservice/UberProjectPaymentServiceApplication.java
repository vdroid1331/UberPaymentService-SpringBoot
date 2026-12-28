package com.example.uberprojectpaymentservice;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class UberProjectPaymentServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(UberProjectPaymentServiceApplication.class, args);
    }
}
