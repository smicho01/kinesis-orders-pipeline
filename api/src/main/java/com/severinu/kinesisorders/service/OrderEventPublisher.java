package com.severinu.kinesisorders.service;

import com.severinu.kinesisorders.config.KinesisProperties;
import com.severinu.kinesisorders.model.OrderEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.kinesis.model.PutRecordRequest;
import software.amazon.awssdk.services.kinesis.model.PutRecordResponse;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;

/**
 * Publishes order events to the Kinesis Data Stream.
 *
 * <p>Key decisions:
 * <ul>
 *   <li>The customer id is the partition key, so all orders of one customer go to
 *       the same shard and keep their order.</li>
 *   <li>Each record is a JSON object followed by a newline. Firehose writes records
 *       to S3 exactly as received, and Athena needs one JSON object per line.</li>
 * </ul>
 */
@Service
public class OrderEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(OrderEventPublisher.class);

    private final KinesisClient kinesisClient;
    private final JsonMapper jsonMapper;
    private final String streamName;

    public OrderEventPublisher(KinesisClient kinesisClient, JsonMapper jsonMapper, KinesisProperties properties) {
        this.kinesisClient = kinesisClient;
        this.jsonMapper = jsonMapper;
        this.streamName = properties.streamName();
    }

    public PublishResult publish(OrderEvent event) {
        PutRecordRequest request = PutRecordRequest.builder()
                .streamName(streamName)
                .partitionKey(event.customerId())
                .data(toRecordData(event))
                .build();

        PutRecordResponse response = kinesisClient.putRecord(request);
        log.info("Published order {} to {} with sequence number {}",
                event.orderId(), response.shardId(), response.sequenceNumber());
        return new PublishResult(event.orderId(), response.shardId(), response.sequenceNumber());
    }

    private SdkBytes toRecordData(OrderEvent event) {
        String jsonLine = jsonMapper.writeValueAsString(event) + "\n";
        return SdkBytes.fromString(jsonLine, StandardCharsets.UTF_8);
    }
}