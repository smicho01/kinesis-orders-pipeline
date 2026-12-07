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
import software.amazon.awssdk.services.kinesis.model.PutRecordsRequest;
import software.amazon.awssdk.services.kinesis.model.PutRecordsRequestEntry;
import software.amazon.awssdk.services.kinesis.model.PutRecordsResponse;
import software.amazon.awssdk.services.kinesis.model.PutRecordsResultEntry;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Publishes order events to the Kinesis Data Stream.
 *
 * <p>Key decisions:
 * <ul>
 *   <li>The customer id is the partition key, so all orders of one customer go to
 *       the same shard and keep their order.</li>
 *   <li>Each record is a JSON object followed by a newline. Firehose writes records
 *       to S3 exactly as received, and Athena needs one JSON object per line.</li>
 *   <li>Batches are split into chunks of 500 records, the PutRecords limit per call.
 *       Partially failed chunks are counted and logged; failed records are not retried.</li>
 * </ul>
 */
@Service
public class OrderEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(OrderEventPublisher.class);
    private static final int MAX_RECORDS_PER_PUT = 500;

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

    public BatchPublishResult publishAll(List<OrderEvent> events) {
        int failed = 0;
        for (int start = 0; start < events.size(); start += MAX_RECORDS_PER_PUT) {
            int end = Math.min(start + MAX_RECORDS_PER_PUT, events.size());
            failed += putChunk(events.subList(start, end));
        }
        int succeeded = events.size() - failed;
        log.info("Batch published: {} requested, {} succeeded, {} failed", events.size(), succeeded, failed);
        return new BatchPublishResult(events.size(), succeeded, failed);
    }

    private int putChunk(List<OrderEvent> chunk) {
        List<PutRecordsRequestEntry> entries = chunk.stream()
                .map(event -> PutRecordsRequestEntry.builder()
                        .partitionKey(event.customerId())
                        .data(toRecordData(event))
                        .build())
                .toList();

        PutRecordsResponse response = kinesisClient.putRecords(PutRecordsRequest.builder()
                .streamName(streamName)
                .records(entries)
                .build());

        if (response.failedRecordCount() > 0) {
            Map<String, Long> failuresByErrorCode = response.records().stream()
                    .map(PutRecordsResultEntry::errorCode)
                    .filter(Objects::nonNull)
                    .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
            log.warn("{} of {} records rejected: {}", response.failedRecordCount(), chunk.size(), failuresByErrorCode);
        }
        return response.failedRecordCount();
    }

    private SdkBytes toRecordData(OrderEvent event) {
        String jsonLine = jsonMapper.writeValueAsString(event) + "\n";
        return SdkBytes.fromString(jsonLine, StandardCharsets.UTF_8);
    }
}