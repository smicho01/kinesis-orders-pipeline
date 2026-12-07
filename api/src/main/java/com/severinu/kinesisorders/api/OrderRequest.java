package com.severinu.kinesisorders.api;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

/**
 * Request body for creating an order.
 *
 * <p>Validated before anything is sent to Kinesis, so the stream only ever
 * receives well-formed events and consumers do not need to defend against bad data.
 */
public record OrderRequest(
        @NotBlank String customerId,
        @NotBlank String product,
        @NotBlank String category,
        @Min(1) @Max(100) int quantity,
        @NotNull @DecimalMin("0.01") BigDecimal unitPrice,
        @NotBlank @Size(min = 2, max = 2) String country
) {
}