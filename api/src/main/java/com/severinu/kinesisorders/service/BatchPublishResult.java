package com.severinu.kinesisorders.service;

/**
 * Outcome of publishing many records with PutRecords.
 *
 * <p>PutRecords is not all-or-nothing: some records can be rejected (for example
 * when the shard is throttled) while the rest succeed. Rejected records are retried,
 * so {@code failed} only counts records still rejected after the last attempt.
 *
 * @param requested number of records the caller asked to send
 * @param succeeded number of records Kinesis eventually accepted
 * @param failed    number of records rejected after all retries
 * @param retried   total number of record resends across all retry attempts
 */
public record BatchPublishResult(int requested, int succeeded, int failed, int retried) {
}