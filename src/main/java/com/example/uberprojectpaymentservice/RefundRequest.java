package com.example.uberprojectpaymentservice;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record RefundRequest(@NotNull @Positive Long amountPaise, @NotBlank @Size(max = 255) String reason) {
}
