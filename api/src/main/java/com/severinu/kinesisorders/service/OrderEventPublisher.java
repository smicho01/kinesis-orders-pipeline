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
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Publishes order events to the Kinesis Data Stream.
 *
 * <p>Key decisions:
 * <ul>
 *   <li>The customer id is the partition key, so all orders of one customer go to
 *       the same shard.</li>
 *   <li>Each record is a JSON object followed by a newline. Firehose writes records
 *       to S3 exactly as received, and Athena needs one JSON object per line.</li>
 *   <li>Batches are split into chunks of 500 records, the PutRecords limit per call.</li>
 *   <li>Records rejected inside a PutRecords call (typically throttling) are retried
 *       with exponential backoff and full jitter. Only the rejected records are resent,
 *       so accepted records are never duplicated. Retries can change the order of
 *       records for the same customer, which is acceptable for analytics.</li>
 * </ul>
 */
@Service
public class OrderEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(OrderEventPublisher.class);
    private static final int MAX_RECORDS_PER_PUT = 500;
    private static final Duration MAX_RETRY_DELAY = Duration.ofSeconds(5);

    private record ChunkOutcome(int failed, int retried) {
    }

    private final KinesisClient kinesisClient;
    private final JsonMapper jsonMapper;
    private final String streamName;
    private final int maxRetries;
    private final Duration retryBaseDelay;

    public OrderEventPublisher(KinesisClient kinesisClient, JsonMapper jsonMapper, KinesisProperties properties) {
        this.kinesisClient = kinesisClient;
        this.jsonMapper = jsonMapper;
        this.streamName = properties.streamName();
        this.maxRetries = properties.maxRetries();
        this.retryBaseDelay = properties.retryBaseDelay();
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
        int retried = 0;
        for (int start = 0; start < events.size(); start += MAX_RECORDS_PER_PUT) {
            int end = Math.min(start + MAX_RECORDS_PER_PUT, events.size());
            ChunkOutcome outcome = putChunkWithRetries(events.subList(start, end));
            failed += outcome.failed();
            retried += outcome.retried();
        }
        int succeeded = events.size() - failed;
        log.info("Batch published: {} requested, {} succeeded, {} failed, {} retried",
                events.size(), succeeded, failed, retried);
        return new BatchPublishResult(events.size(), succeeded, failed, retried);
    }

    private ChunkOutcome putChunkWithRetries(List<OrderEvent> chunk) {
        List<PutRecordsRequestEntry> pending = chunk.stream()
                .map(this::toRequestEntry)
                .toList();
        int retried = 0;

        for (int attempt = 0; ; attempt++) {
            PutRecordsResponse response = kinesisClient.putRecords(PutRecordsRequest.builder()
                    .streamName(streamName)
                    .records(pending)
                    .build());

            if (response.failedRecordCount() == 0) {
                return new ChunkOutcome(0, retried);
            }

            List<PutRecordsRequestEntry> rejected = rejectedEntries(pending, response.records());

            if (attempt >= maxRetries) {
                log.error("{} records still rejected after {} retries: {}",
                        rejected.size(), maxRetries, errorSummary(response.records()));
                return new ChunkOutcome(rejected.size(), retried);
            }

            Duration delay = backoffDelay(attempt);
            log.warn("{} of {} records rejected on attempt {}, retrying in {} ms: {}",
                    rejected.size(), pending.size(), attempt + 1, delay.toMillis(), errorSummary(response.records()));
            sleep(delay);

            retried += rejected.size();
            pending = rejected;
        }
    }

    /**
     * Results are returned in the same order as the request entries,
     * so a result with an error code at index i means entry i was rejected.
     */
    private List<PutRecordsRequestEntry> rejectedEntries(List<PutRecordsRequestEntry> sent,
                                                         List<PutRecordsResultEntry> results) {
        return IntStream.range(0, sent.size())
                .filter(i -> results.get(i).errorCode() != null)
                .mapToObj(sent::get)
                .toList();
    }

    /**
     * Exponential backoff with full jitter: a random delay between zero and
     * baseDelay * 2^attempt, capped at {@link #MAX_RETRY_DELAY}. The randomness
     * spreads out concurrent producers that were throttled at the same moment.
     */
    private Duration backoffDelay(int attempt) {
        long exponentialMillis = retryBaseDelay.toMillis() * (1L << attempt);
        long cappedMillis = Math.min(exponentialMillis, MAX_RETRY_DELAY.toMillis());
        return Duration.ofMillis(ThreadLocalRandom.current().nextLong(cappedMillis + 1));
    }

    private void sleep(Duration delay) {
        try {
            Thread.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting to retry Kinesis records", e);
        }
    }

    private Map<String, Long> errorSummary(List<PutRecordsResultEntry> results) {
        return results.stream()
                .map(PutRecordsResultEntry::errorCode)
                .filter(Objects::nonNull)
                .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
    }

    private PutRecordsRequestEntry toRequestEntry(OrderEvent event) {
        return PutRecordsRequestEntry.builder()
                .partitionKey(event.customerId())
                .data(toRecordData(event))
                .build();
    }

    private SdkBytes toRecordData(OrderEvent event) {
        String jsonLine = jsonMapper.writeValueAsString(event) + "\n";
        return SdkBytes.fromString(jsonLine, StandardCharsets.UTF_8);
    }
}