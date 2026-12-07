package com.severinu.kinesisorders.api;

import com.severinu.kinesisorders.model.OrderEvent;
import com.severinu.kinesisorders.service.OrderEventPublisher;
import com.severinu.kinesisorders.service.PublishResult;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoint that turns incoming orders into events on the Kinesis stream.
 *
 * <p>Returns 202 Accepted rather than 201 Created: the event is safely in the stream,
 * but downstream processing (Lambda, Firehose, S3) happens asynchronously.
 */
@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderEventPublisher publisher;

    public OrderController(OrderEventPublisher publisher) {
        this.publisher = publisher;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public PublishResult createOrder(@Valid @RequestBody OrderRequest request) {
        return publisher.publish(OrderEvent.from(request));
    }
}