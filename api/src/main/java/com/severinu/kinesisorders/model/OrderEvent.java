package com.severinu.kinesisorders.model;

import com.severinu.kinesisorders.api.OrderRequest;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.UUID;

/**
 * An order event as written to the Kinesis stream.
 *
 * <p>This is the contract with every downstream consumer: the Lambda function,
 * Firehose and the Athena table all rely on these field names.
 *
 * @param orderId     unique id assigned by the API
 * @param customerId  customer id, also used as the Kinesis partition key
 * @param product     product name
 * @param category    product category
 * @param quantity    number of items
 * @param unitPrice   price of a single item
 * @param totalAmount quantity multiplied by unit price
 * @param country     two-letter country code
 * @param createdAt   creation time, serialized as ISO-8601 in UTC
 */
public record OrderEvent(
        String orderId,
        String customerId,
        String product,
        String category,
        int quantity,
        BigDecimal unitPrice,
        BigDecimal totalAmount,
        String country,
        Instant createdAt
) {

    /**
     * Builds an event from a validated request, assigning id, timestamp and total.
     */
    public static OrderEvent from(OrderRequest request) {
        BigDecimal unitPrice = request.unitPrice().setScale(2, RoundingMode.HALF_UP);
        return new OrderEvent(
                UUID.randomUUID().toString(),
                request.customerId(),
                request.product(),
                request.category(),
                request.quantity(),
                unitPrice,
                unitPrice.multiply(BigDecimal.valueOf(request.quantity())),
                request.country().toUpperCase(),
                Instant.now()
        );
    }
}