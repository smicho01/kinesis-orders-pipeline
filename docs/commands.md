## Kinesis Data Stream

### Send a single record

`--partition-key` decides which shard receives the record (MD5 hash of the key).
The same key always goes to the same shard, which keeps ordering per key.
`--cli-binary-format raw-in-base64-out` lets you pass plain text; without it
AWS CLI v2 expects `--data` to be base64-encoded already.

```bash
aws kinesis put-record \
  --stream-name kinesis-orders-pipeline-stream \
  --partition-key customer-001 \
  --data '{"orderId":"1","customerId":"customer-001","product":"Chef Knife","total":59.90}' \
  --cli-binary-format raw-in-base64-out \
  --region eu-west-2
```

Response fields:
- `ShardId` - shard that stored the record
- `SequenceNumber` - position of the record in that shard, increasing over time

### Send a record from a JSON file

Handy for bigger payloads. The file content is sent as the record data.

```bash
aws kinesis put-record \
  --stream-name kinesis-orders-pipeline-stream \
  --partition-key customer-003 \
  --data fileb://sample-order.json \
  --region eu-west-2
```

`fileb://` reads the file as raw bytes, so no base64 flag is needed.

### Send several records in one call

`put-records` accepts up to 500 records per call. It is not all-or-nothing:
check `FailedRecordCount` in the response.

```bash
aws kinesis put-records \
  --stream-name kinesis-orders-pipeline-stream \
  --records \
    'Data={"orderId":"10","customerId":"customer-004","total":12.50},PartitionKey=customer-004' \
    'Data={"orderId":"11","customerId":"customer-005","total":99.00},PartitionKey=customer-005' \
  --cli-binary-format raw-in-base64-out \
  --region eu-west-2
```

### Check stream status

```bash
aws kinesis describe-stream-summary \
  --stream-name kinesis-orders-pipeline-stream \
  --region eu-west-2
```