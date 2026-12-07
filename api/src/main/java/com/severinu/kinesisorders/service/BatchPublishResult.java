package com.severinu.kinesisorders.service;

/**
 * Outcome of publishing many records with PutRecords.
 *
 * <p>PutRecords is not all-or-nothing: some records can be rejected (for example
 * when the shard is throttled) while the rest succeed, so both counts are reported.
 *
 * @param requested number of records the caller asked to send
 * @param succeeded number of records Kinesis accepted
 * @param failed    number of records Kinesis rejected
 */
public record BatchPublishResult(int requested, int succeeded, int failed) {
}