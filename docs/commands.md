# Commands
 
AWS CLI commands used in this project, grouped by step.
All commands are run from the repository root. Region: `eu-west-2`.
 
## CloudFormation
 
### Validate the template
 
Checks syntax and structure only. Wrong property names are caught at deploy time.
 
```bash
aws cloudformation validate-template \
  --template-body file://infra/stack.yaml \
  --region eu-west-2
```
 
### Deploy the stack
 
Creates the stack if it does not exist, otherwise updates it via a change set.
 
```bash
aws cloudformation deploy \
  --stack-name kinesis-orders-pipeline \
  --template-file infra/stack.yaml \
  --region eu-west-2
```
 
### Show stack status and outputs
 
```bash
aws cloudformation describe-stacks \
  --stack-name kinesis-orders-pipeline \
  --region eu-west-2 \
  --query "Stacks[0].[StackStatus, Outputs]"
```
 
### Show stack events
 
Read from the bottom up. On failure, check `ResourceStatusReason`.
 
```bash
aws cloudformation describe-stack-events \
  --stack-name kinesis-orders-pipeline \
  --region eu-west-2 \
  --query "StackEvents[].[LogicalResourceId, ResourceStatus, ResourceStatusReason]" \
  --output table
```
 
### Delete the stack
 
Removes every resource created by the template.
 
```bash
aws cloudformation delete-stack \
  --stack-name kinesis-orders-pipeline \
  --region eu-west-2
```
 
## Kinesis Data Stream
 
### Check stream status
 
```bash
aws kinesis describe-stream-summary \
  --stream-name kinesis-orders-pipeline-stream \
  --region eu-west-2
```
 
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
check `FailedRecordCount` in the response. Each `Data` value is the record
payload as a string, so the inner JSON quotes are escaped.
 
```bash
aws kinesis put-records \
  --stream-name kinesis-orders-pipeline-stream \
  --records '[
    {"Data": "{\"orderId\":\"10\",\"customerId\":\"customer-004\",\"total\":12.50}", "PartitionKey": "customer-004"},
    {"Data": "{\"orderId\":\"11\",\"customerId\":\"customer-005\",\"total\":99.00}", "PartitionKey": "customer-005"}
  ]' \
  --cli-binary-format raw-in-base64-out \
  --region eu-west-2
```
 
### Read records from a shard
 
Reading is a two-step process: get a shard iterator (a cursor, valid for 5 minutes),
then call `get-records` with it. Each response contains `NextShardIterator` for the
next call. Reading does not remove records.
 
Iterator types:
- `TRIM_HORIZON` - from the oldest record still retained
- `LATEST` - only records arriving after the iterator was created
- `AT_SEQUENCE_NUMBER` / `AFTER_SEQUENCE_NUMBER` - from a specific record
 
```bash
ITERATOR=$(aws kinesis get-shard-iterator \
  --stream-name kinesis-orders-pipeline-stream \
  --shard-id shardId-000000000000 \
  --shard-iterator-type TRIM_HORIZON \
  --region eu-west-2 \
  --query 'ShardIterator' \
  --output text)
 
aws kinesis get-records \
  --shard-iterator $ITERATOR \
  --region eu-west-2
```
 
### Read and decode record payloads
 
`Data` is returned base64-encoded.
 
```bash
aws kinesis get-records \
  --shard-iterator $ITERATOR \
  --region eu-west-2 \
  --query 'Records[].Data' \
  --output text | tr '\t' '\n' | base64 -d
```
 
If you get `ExpiredIteratorException`, fetch a new iterator.
 