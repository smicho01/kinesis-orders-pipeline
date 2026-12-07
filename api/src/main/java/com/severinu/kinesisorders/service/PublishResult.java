package com.severinu.kinesisorders.service;

/**
 * Outcome of publishing a single record to Kinesis.
 *
 * @param orderId        id of the published order
 * @param shardId        shard that stored the record, chosen from the partition key hash
 * @param sequenceNumber position of the record within that shard
 */
public record PublishResult(String orderId, String shardId, String sequenceNumber) {
}