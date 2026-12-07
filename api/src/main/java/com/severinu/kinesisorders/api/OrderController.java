package com.severinu.kinesisorders.api;

import com.severinu.kinesisorders.model.OrderEvent;
import com.severinu.kinesisorders.service.BatchPublishResult;
import com.severinu.kinesisorders.service.OrderEventPublisher;
import com.severinu.kinesisorders.service.OrderGenerator;
import com.severinu.kinesisorders.service.PublishResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints that turn orders into events on the Kinesis stream.
 *
 * <ul>
 *   <li>{@code POST /api/orders} publishes one order described by the client.</li>
 *   <li>{@code POST /api/orders/simulate?count=N} generates N random orders and
 *       publishes them in batches, the quickest way to fill the pipeline with data.</li>
 * </ul>
 *
 * <p>Both return 202 Accepted: events are in the stream, but downstream processing
 * (Lambda, Firehose, S3) happens asynchronously.
 */
@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderEventPublisher publisher;
    private final OrderGenerator generator;

    public OrderController(OrderEventPublisher publisher, OrderGenerator generator) {
        this.publisher = publisher;
        this.generator = generator;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public PublishResult createOrder(@Valid @RequestBody OrderRequest request) {
        return publisher.publish(OrderEvent.from(request));
    }

    @PostMapping("/simulate")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public BatchPublishResult simulateOrders(
            @RequestParam(defaultValue = "100") @Min(1) @Max(5000) int count) {
        return publisher.publishAll(generator.generate(count));
    }
}