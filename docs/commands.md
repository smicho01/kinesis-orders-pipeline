# Commands

AWS CLI and API commands used in this project, grouped by area.
All commands are run from the repository root unless stated otherwise. Region: `eu-west-2`.

## CloudFormation

### Validate the template

Checks syntax and structure only. Wrong property names are caught at deploy time.

```bash
aws cloudformation validate-template \
  --template-body file://infra/stack.yaml \
  --region eu-west-2
```

### Deploy the stack

The stack contains a Lambda function whose code is a local folder, so the template
must be packaged first. Use the package and deploy commands from the
[Lambda consumer](#lambda-consumer) section.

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

A single `get-records` call may return only part of the shard. Keep calling with
`NextShardIterator` until `MillisBehindLatest` is `0` (see the script below).

### Read and decode record payloads (single call)

`Data` is returned base64-encoded. Each record must be decoded separately:
base64 padding (`=`) at the end of one record would make a single `base64 -d`
call stop and silently drop the remaining records.

```bash
aws kinesis get-records \
  --shard-iterator $ITERATOR \
  --region eu-west-2 \
  --query 'Records[].Data' \
  --output text | tr '\t' '\n' | while read -r record; do echo "$record" | base64 -d; echo; done
```

If you get `ExpiredIteratorException`, fetch a new iterator.

### Read the whole shard

Follows `NextShardIterator` until it catches up with the newest record. Requires `jq`.
With many records in the stream this can take a while; a shard allows 5 reads per second.

```bash
./scripts/read-stream.sh
```

### Read a specific record by sequence number

`AT_SEQUENCE_NUMBER` positions the iterator exactly on a known record.
Consumers use `AFTER_SEQUENCE_NUMBER` with their last checkpoint to resume after a restart.

```bash
ITERATOR=$(aws kinesis get-shard-iterator \
  --stream-name kinesis-orders-pipeline-stream \
  --shard-id shardId-000000000000 \
  --shard-iterator-type AT_SEQUENCE_NUMBER \
  --starting-sequence-number <sequence-number> \
  --region eu-west-2 \
  --query 'ShardIterator' \
  --output text)

aws kinesis get-records \
  --shard-iterator $ITERATOR \
  --limit 1 \
  --region eu-west-2 \
  --query 'Records[].Data' \
  --output text | base64 -d
```

## Spring Boot API

### Generate the project skeleton (one-off)

```bash
curl https://start.spring.io/starter.zip \
  -d type=maven-project \
  -d language=java \
  -d javaVersion=21 \
  -d groupId=com.severinu \
  -d artifactId=kinesis-orders-api \
  -d name=kinesis-orders-api \
  -d packageName=com.severinu.kinesisorders \
  -d dependencies=web,validation,actuator \
  -d baseDir=api \
  -o api.zip
```

### Run locally

Uses the local AWS profile for credentials.

```bash
cd api
./mvnw spring-boot:run
```

### Override configuration with environment variables

Any property from `application.yml` can be overridden without rebuilding.
Spring maps `app.kinesis.max-retries` to `APP_KINESIS_MAX_RETRIES`
(upper case, dots and dashes replaced with underscores).

```bash
cd api
APP_KINESIS_MAX_RETRIES=8 APP_KINESIS_RETRY_BASE_DELAY=200ms ./mvnw spring-boot:run
```

Stream name and region also have dedicated variables: `KINESIS_STREAM_NAME`, `AWS_REGION`.

### Health check

```bash
curl http://localhost:8080/actuator/health
```

### Send an order

Returns 202 Accepted with the shard id and sequence number of the Kinesis record.

```bash
curl -i -X POST http://localhost:8080/api/orders \
  -H "Content-Type: application/json" \
  -d '{"customerId":"customer-001","product":"Chef Knife","category":"kitchen","quantity":2,"unitPrice":59.90,"country":"gb"}'
```

### Send an invalid order

Expect 400 Bad Request; nothing is sent to Kinesis.

```bash
curl -i -X POST http://localhost:8080/api/orders \
  -H "Content-Type: application/json" \
  -d '{"customerId":"","product":"X","category":"y","quantity":0,"unitPrice":1,"country":"GB"}'
```

### Simulate orders

Generates random orders and publishes them in batches of 500 with `PutRecords`.
`count` must be between 1 and 5000 (default 100).

```bash
curl -i -X POST "http://localhost:8080/api/orders/simulate?count=200"
```

### Force throttling with parallel batches

Four concurrent batches exceed the shard limit. Rejected records are retried
with exponential backoff and full jitter, so responses should show `failed: 0`
and `retried > 0`. Retry settings: `app.kinesis.max-retries` and
`app.kinesis.retry-base-delay` in `application.yml`.

```bash
for i in 1 2 3 4; do
  curl -s -X POST "http://localhost:8080/api/orders/simulate?count=5000" &
done
wait
```

Check the stream metrics afterwards: Kinesis console, stream, Monitoring tab,
"Write throughput exceeded".

## Lambda consumer

### Run the handler locally with a sample event

Invokes the handler the same way Lambda does, using a sample Kinesis event
with a regular order, a big order and an invalid record.

```bash
cd lambda/consumer
python3 -c "import json, handler; handler.handler(json.load(open('events/sample-kinesis-event.json')), None)"
```

Override the threshold:

```bash
BIG_ORDER_THRESHOLD=100 python3 -c "import json, handler; handler.handler(json.load(open('events/sample-kinesis-event.json')), None)"
```

### Create the artifacts bucket (one-off)

`aws cloudformation package` uploads Lambda code to S3 before the stack exists,
so this bucket lives outside the stack. Bucket names are global, hence the account id.

```bash
ACCOUNT_ID=$(aws sts get-caller-identity --query Account --output text)
aws s3 mb s3://kinesis-orders-pipeline-artifacts-$ACCOUNT_ID --region eu-west-2
```

### Package and deploy the stack

`package` zips `lambda/consumer`, uploads it to S3 and writes a copy of the template
with the S3 location. `CAPABILITY_IAM` is required because the stack creates IAM roles.
`infra/packaged-stack.yaml` is a build artifact and is not committed.

```bash
ACCOUNT_ID=$(aws sts get-caller-identity --query Account --output text)

aws cloudformation package \
  --template-file infra/stack.yaml \
  --s3-bucket kinesis-orders-pipeline-artifacts-$ACCOUNT_ID \
  --output-template-file infra/packaged-stack.yaml \
  --region eu-west-2

aws cloudformation deploy \
  --stack-name kinesis-orders-pipeline \
  --template-file infra/packaged-stack.yaml \
  --capabilities CAPABILITY_IAM \
  --region eu-west-2
```

Change the big order threshold without touching code:

```bash
aws cloudformation deploy \
  --stack-name kinesis-orders-pipeline \
  --template-file infra/packaged-stack.yaml \
  --capabilities CAPABILITY_IAM \
  --parameter-overrides BigOrderThreshold=300 \
  --region eu-west-2
```

### Check the event source mapping

Shows whether Lambda is polling the stream and how the last batch ended.

```bash
aws lambda list-event-source-mappings \
  --function-name kinesis-orders-pipeline-consumer \
  --region eu-west-2 \
  --query "EventSourceMappings[].[State, StateTransitionReason, LastProcessingResult]"
```

### Follow Lambda logs

```bash
aws logs tail /aws/lambda/kinesis-orders-pipeline-consumer --follow --region eu-west-2
```

In the output, `Init Duration` on a `REPORT` line marks a cold start.

### Query big orders in CloudWatch Logs Insights

Log group: `/aws/lambda/kinesis-orders-pipeline-consumer`

```
filter alert = "BIG_ORDER"
| stats count() as bigOrders, sum(totalAmount) as revenue by product
| sort revenue desc
```

## Firehose and S3

Firehose reads the stream independently of the Lambda consumer and writes files
to S3 when 60 seconds pass or 1 MB is buffered, whichever comes first. Files are
partitioned by arrival date in UTC: `orders/year=YYYY/month=MM/day=DD/`.
Each file is newline-delimited JSON (one order per line).

### List delivered files

```bash
ACCOUNT_ID=$(aws sts get-caller-identity --query Account --output text)
aws s3 ls s3://kinesis-orders-pipeline-data-$ACCOUNT_ID/ --recursive --human-readable
```

### Preview a file

`-` as the destination prints the object to stdout. `2>/dev/null` hides a harmless
`BrokenPipeError` raised when `head` closes the pipe early.

```bash
aws s3 cp s3://kinesis-orders-pipeline-data-$ACCOUNT_ID/<object-key> - 2>/dev/null | head -5
```

### Count all delivered records

`aws s3 cp --recursive` cannot write to stdout, so each file is streamed separately.

```bash
for key in $(aws s3 ls s3://kinesis-orders-pipeline-data-$ACCOUNT_ID/orders/ --recursive | awk '{print $4}'); do
  aws s3 cp "s3://kinesis-orders-pipeline-data-$ACCOUNT_ID/$key" - 2>/dev/null
done | wc -l
```

### Check the delivery stream status

```bash
aws firehose describe-delivery-stream \
  --delivery-stream-name kinesis-orders-pipeline-firehose \
  --region eu-west-2 \
  --query "DeliveryStreamDescription.[DeliveryStreamStatus, Source.KinesisStreamSourceDescription.KinesisStreamARN]"
```

## Cleanup

The Kinesis shard is billed per hour even without traffic.

### Empty the data bucket

CloudFormation cannot delete a bucket that still contains objects, so empty it first.
Otherwise the stack deletion ends in `DELETE_FAILED`.

```bash
ACCOUNT_ID=$(aws sts get-caller-identity --query Account --output text)
aws s3 rm s3://kinesis-orders-pipeline-data-$ACCOUNT_ID --recursive --region eu-west-2
```

### Delete the stack

Removes the stream, the Lambda function, Firehose, the data bucket, roles and log group.

```bash
aws cloudformation delete-stack \
  --stack-name kinesis-orders-pipeline \
  --region eu-west-2

aws cloudformation wait stack-delete-complete \
  --stack-name kinesis-orders-pipeline \
  --region eu-west-2
```

### Delete the artifacts bucket

Only when the project is finished. `--force` empties the bucket before removing it.

```bash
ACCOUNT_ID=$(aws sts get-caller-identity --query Account --output text)
aws s3 rb s3://kinesis-orders-pipeline-artifacts-$ACCOUNT_ID --force --region eu-west-2
```