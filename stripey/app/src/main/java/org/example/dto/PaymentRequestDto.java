package org.example.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record PaymentRequestDto(
    @JsonProperty("userId") String userId,
    @JsonProperty("idempotencyKey") String idempotencyKey,
    @JsonProperty("amount") long amount,
    @JsonProperty("currency") String currency
) {}
