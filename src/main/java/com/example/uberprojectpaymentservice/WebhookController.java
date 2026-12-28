package com.example.uberprojectpaymentservice;

import com.example.websupport.PublicPaths;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Called by the provider, which has no token. The signature proves who it is. */
@RestController
class WebhookController {

    private final PaymentProvider provider;
    private final PaymentService payments;

    WebhookController(PaymentProvider provider, PaymentService payments) {
        this.provider = provider;
        this.payments = payments;
    }

    @Configuration
    static class Open {

        @Bean
        PublicPaths webhookPath() {
            return new PublicPaths("/webhooks/*");
        }
    }

    @PostMapping("/webhooks/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void receive(@PathVariable String name, @RequestBody String body, @RequestHeader HttpHeaders headers) {
        if (!name.equals(provider.name())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        payments.onWebhook(provider.verify(body, headers).orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Wrong signature")));
    }
}
