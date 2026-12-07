# Commands

Day-to-day commands for working with the project: inspecting the stacks, talking to
Kinesis, running the API, checking the Lambda consumer and the data in S3.
Deploying and removing the infrastructure is described in [deployment.md](deployment.md).

All commands are run from the repository root unless stated otherwise. Region: `eu-west-2`.

## Choose the environment first

Every resource name contains the environment code (`np`, `pr`, see `infra/environments.json`).
Set it once per terminal session; the commands below and the API both read it:

```bash
export APP_ENVIRONMENT=np
```

## Contents

- [Choose the environment first](#choose-the-environment-first)
- [CloudFormation](#cloudformation)
- [Kinesis Data Stream](#kinesis-data-stream)
  - [Write records](#write-records)
  - [Read records](#read-records)
- [Spring Boot API](#spring-boot-api)
- [Lambda consumer](#lambda-consumer)
  - [CloudWatch Logs Insights](#cloudwatch-logs-insights)
- [Firehose and S3](#firehose-and-s3)
- [Athena](#athena)
- [API on EC2](#api-on-ec2)

## CloudFormation

Deploying and removing stacks: see [deployment.md](deployment.md).

### Validate a template

Checks syntax and structure only. Wrong property names are caught when the change set is created.

```bash
aws cloudformation validate-template --template-body file://infra/stack.yaml --region eu-west-2
aws cloudformation validate-template --template-body file://infra/bootstrap.yaml --region eu-west-2
```

### Show stack status and outputs

```bash
aws cloudformation describe-stacks \
  --stack-name "kinesis-orders-pipeline-${APP_ENVIRONMENT}" \
  --region eu-west-2 \
  --query "Stacks[0].[StackStatus, Outputs]"
```

### Show stack events

Read from the bottom up. On failure, check `ResourceStatusReason`.

```bash
aws cloudformation describe-stack-events \
  --stack-name "kinesis-orders-pipeline-${APP_ENVIRONMENT}" \
  --region eu-west-2 \
  --query "StackEvents[].[LogicalResourceId, ResourceStatus, ResourceStatusReason]" \
  --output table
```

### List resources in a stack

```bash
aws cloudformation list-stack-resources \
  --stack-name "kinesis-orders-pipeline-${APP_ENVIRONMENT}" \
  --region eu-west-2 \
  --query "StackResourceSummaries[].[LogicalResourceId, ResourceType, ResourceStatus]" \
  --output table
```

## Kinesis Data Stream

### Check stream status

```bash
aws kinesis describe-stream-summary \
  --stream-name "kinesis-orders-pipeline-${APP_ENVIRONMENT}-stream" \
  --region eu-west-2
```

### Write records

#### Send a single record

`--partition-key` decides which shard receives the record (MD5 hash of the key).
The same key always goes to the same shard, which keeps ordering per key.
`--cli-binary-format raw-in-base64-out` lets you pass plain text; without it
AWS CLI v2 expects `--data` to be base64-encoded already.

```bash
aws kinesis put-record \
  --stream-name "kinesis-orders-pipeline-${APP_ENVIRONMENT}-stream" \
  --partition-key customer-001 \
  --data '{"orderId":"1","customerId":"customer-001","product":"Chef Knife","total":59.90}' \
  --cli-binary-format raw-in-base64-out \
  --region eu-west-2
```

Response fields:
- `ShardId` - shard that stored the record
- `SequenceNumber` - position of the record in that shard, increasing over time

#### Send a record from a JSON file

`fileb://` reads the file as raw bytes, so no base64 flag is needed.

```bash
aws kinesis put-record \
  --stream-name "kinesis-orders-pipeline-${APP_ENVIRONMENT}-stream" \
  --partition-key customer-003 \
  --data fileb://sample-order.json \
  --region eu-west-2
```

#### Send several records in one call

`put-records` accepts up to 500 records per call. It is not all-or-nothing:
check `FailedRecordCount` in the response. Each `Data` value is the record
payload as a string, so the inner JSON quotes are escaped.

```bash
aws kinesis put-records \
  --stream-name "kinesis-orders-pipeline-${APP_ENVIRONMENT}-stream" \
  --records '[
    {"Data": "{\"orderId\":\"10\",\"customerId\":\"customer-004\",\"total\":12.50}", "PartitionKey": "customer-004"},
    {"Data": "{\"orderId\":\"11\",\"customerId\":\"customer-005\",\"total\":99.00}", "PartitionKey": "customer-005"}
  ]' \
  --cli-binary-format raw-in-base64-out \
  --region eu-west-2
```

### Read records

Reading is a two-step process: get a shard iterator (a cursor, valid for 5 minutes),
then call `get-records` with it. Each response contains `NextShardIterator` for the
next call. Reading does not remove records.

Iterator types:
- `TRIM_HORIZON` - from the oldest record still retained
- `LATEST` - only records arriving after the iterator was created
- `AT_SEQUENCE_NUMBER` / `AFTER_SEQUENCE_NUMBER` - from a specific record

#### Read the whole shard

The easiest way. Follows `NextShardIterator` until `MillisBehindLatest` is `0`.
Requires `jq`. A shard allows 5 reads per second, so many records take a while.

```bash
./scripts/read-stream.sh "$APP_ENVIRONMENT"
```

#### Get a shard iterator and read one batch

A single `get-records` call may return only part of the shard.

```bash
ITERATOR=$(aws kinesis get-shard-iterator \
  --stream-name "kinesis-orders-pipeline-${APP_ENVIRONMENT}-stream" \
  --shard-id shardId-000000000000 \
  --shard-iterator-type TRIM_HORIZON \
  --region eu-west-2 \
  --query 'ShardIterator' \
  --output text)

aws kinesis get-records --shard-iterator "$ITERATOR" --region eu-west-2
```

If you get `ExpiredIteratorException`, fetch a new iterator.

#### Decode record payloads

`Data` is returned base64-encoded. Each record must be decoded separately:
base64 padding (`=`) at the end of one record would make a single `base64 -d`
call stop and silently drop the remaining records.

```bash
aws kinesis get-records \
  --shard-iterator "$ITERATOR" \
  --region eu-west-2 \
  --query 'Records[].Data' \
  --output text | tr '\t' '\n' | while read -r record; do echo "$record" | base64 -d; echo; done
```

#### Read a specific record by sequence number

`AT_SEQUENCE_NUMBER` positions the iterator exactly on a known record.
Consumers use `AFTER_SEQUENCE_NUMBER` with their last checkpoint to resume after a restart.

```bash
ITERATOR=$(aws kinesis get-shard-iterator \
  --stream-name "kinesis-orders-pipeline-${APP_ENVIRONMENT}-stream" \
  --shard-id shardId-000000000000 \
  --shard-iterator-type AT_SEQUENCE_NUMBER \
  --starting-sequence-number <sequence-number> \
  --region eu-west-2 \
  --query 'ShardIterator' \
  --output text)

aws kinesis get-records \
  --shard-iterator "$ITERATOR" \
  --limit 1 \
  --region eu-west-2 \
  --query 'Records[].Data' \
  --output text | base64 -d
```

## Spring Boot API

The same requests are available for the IntelliJ HTTP client in `api/http/orders.http`
and as a Postman collection in `api/postman/`.

### Run locally

Uses the local AWS profile for credentials. The target environment comes from
`APP_ENVIRONMENT` (default `np`); the stream name is derived from it as
`kinesis-orders-pipeline-<env>-stream`. The startup log states the target:
`Environment: np | Kinesis stream: kinesis-orders-pipeline-np-stream | region: eu-west-2`.

```bash
cd api
./mvnw spring-boot:run
```

Another environment:

```bash
cd api
APP_ENVIRONMENT=pr ./mvnw spring-boot:run
```

### Override configuration with environment variables

Any property from `application.yml` can be overridden without rebuilding.
Spring maps `app.kinesis.max-retries` to `APP_KINESIS_MAX_RETRIES`
(upper case, dots and dashes replaced with underscores).

| Variable | Default | Purpose |
|---|---|---|
| `APP_ENVIRONMENT` | `np` | Target environment, used to derive the stream name |
| `KINESIS_STREAM_NAME` | `kinesis-orders-pipeline-<env>-stream` | Overrides the derived stream name |
| `AWS_REGION` | `eu-west-2` | Region of the stream |
| `APP_KINESIS_MAX_RETRIES` | `8` | Retries for records rejected by `PutRecords` |
| `APP_KINESIS_RETRY_BASE_DELAY` | `200ms` | Base delay of the exponential backoff |

```bash
cd api
APP_KINESIS_MAX_RETRIES=8 APP_KINESIS_RETRY_BASE_DELAY=200ms ./mvnw spring-boot:run
```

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

Afterwards check the stream metrics: Kinesis console, stream, Monitoring tab,
"Write throughput exceeded".

### Generate the project skeleton (one-off, already done)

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

### Check the event source mapping

Shows whether Lambda is polling the stream and how the last batch ended.

```bash
aws lambda list-event-source-mappings \
  --function-name "kinesis-orders-pipeline-${APP_ENVIRONMENT}-consumer" \
  --region eu-west-2 \
  --query "EventSourceMappings[].[State, StateTransitionReason, LastProcessingResult]"
```

### Follow Lambda logs

In the output, `Init Duration` on a `REPORT` line marks a cold start.

```bash
aws logs tail "/aws/lambda/kinesis-orders-pipeline-${APP_ENVIRONMENT}-consumer" --follow --region eu-west-2
```

### CloudWatch Logs Insights

Console: CloudWatch, Logs Insights, log group `/aws/lambda/kinesis-orders-pipeline-<env>-consumer`.
JSON log lines are parsed automatically, so fields such as `alert`, `product` and
`totalAmount` can be used directly. Lambda `REPORT` lines expose `@duration`,
`@billedDuration`, `@initDuration` and `@maxMemoryUsed` (bytes).

Biggest orders:

```
filter alert = "BIG_ORDER"
| fields @timestamp, customerId, product, totalAmount
| sort totalAmount desc
| limit 10
```

Big orders and revenue per product:

```
filter alert = "BIG_ORDER"
| stats count() as bigOrders, sum(totalAmount) as revenue, avg(totalAmount) as avgOrder by product
| sort revenue desc
```

Batch processing summary:

```
filter ispresent(processed)
| stats count() as invocations, sum(processed) as records, sum(bigOrders) as alerts, sum(invalid) as invalidRecords
```

Big orders per minute (use the Visualization tab):

```
filter alert = "BIG_ORDER"
| stats count() as bigOrders by bin(1m)
```

Lambda performance and cold starts:

```
filter @type = "REPORT"
| stats count() as invocations,
        avg(@duration) as avgMs,
        max(@duration) as maxMs,
        count(@initDuration) as coldStarts,
        avg(@initDuration) as avgInitMs,
        max(@maxMemoryUsed / 1000 / 1000) as maxMemoryMB
```

Invalid records:

```
filter error = "INVALID_RECORD"
| fields @timestamp, sequenceNumber, reason
```

#### Run a Logs Insights query from the CLI

Queries run asynchronously: start the query, then fetch its results.
`date -v-2H` is macOS syntax; on Linux use `date -d '2 hours ago' +%s`.

```bash
QUERY_ID=$(aws logs start-query \
  --log-group-name "/aws/lambda/kinesis-orders-pipeline-${APP_ENVIRONMENT}-consumer" \
  --start-time $(date -v-2H +%s) \
  --end-time $(date +%s) \
  --query-string 'filter alert = "BIG_ORDER" | stats count() as bigOrders, sum(totalAmount) as revenue by product | sort revenue desc' \
  --region eu-west-2 \
  --query 'queryId' \
  --output text)

sleep 3

aws logs get-query-results --query-id "$QUERY_ID" --region eu-west-2
```

## Firehose and S3

Firehose reads the stream independently of the Lambda consumer and writes files
to S3 when 60 seconds pass or 1 MB is buffered, whichever comes first. Files are
partitioned by arrival date in UTC: `orders/year=YYYY/month=MM/day=DD/`.
Each file is newline-delimited JSON (one order per line).

The commands below take the bucket name from the outputs of the environment stack:

```bash
DATA_BUCKET=$(aws cloudformation describe-stacks \
  --stack-name "kinesis-orders-pipeline-${APP_ENVIRONMENT}" \
  --region eu-west-2 \
  --query "Stacks[0].Outputs[?OutputKey=='DataBucketName'].OutputValue" \
  --output text)
```

### List delivered files

```bash
aws s3 ls "s3://${DATA_BUCKET}/" --recursive --human-readable
```

### Preview a file

`-` as the destination prints the object to stdout. `2>/dev/null` hides a harmless
`BrokenPipeError` raised when `head` closes the pipe early.

```bash
aws s3 cp "s3://${DATA_BUCKET}/<object-key>" - 2>/dev/null | head -5
```

### Count all delivered records

`aws s3 cp --recursive` cannot write to stdout, so each file is streamed separately.

```bash
for key in $(aws s3 ls "s3://${DATA_BUCKET}/orders/" --recursive | awk '{print $4}'); do
  aws s3 cp "s3://${DATA_BUCKET}/$key" - 2>/dev/null
done | wc -l
```

### Check the delivery stream status

```bash
aws firehose describe-delivery-stream \
  --delivery-stream-name "kinesis-orders-pipeline-${APP_ENVIRONMENT}-firehose" \
  --region eu-west-2 \
  --query "DeliveryStreamDescription.[DeliveryStreamStatus, Source.KinesisStreamSourceDescription.KinesisStreamARN]"
```

## Athena

Each environment has a Glue database `kinesis_orders_<env>` with the table `orders`
and an Athena workgroup `kinesis-orders-pipeline-<env>` that writes query results to
`athena-results/` in the data bucket. Partition projection makes new days queryable
immediately; no `MSCK REPAIR TABLE` is needed.

Console: Athena, Query editor, select the workgroup `kinesis-orders-pipeline-<env>`
(top right; the default `primary` has no result location), then the database
`kinesis_orders_<env>`. Ready-made queries are under **Saved queries**:

| Saved query | What it shows |
|---|---|
| `revenue-by-category` | Orders, items sold, revenue and average order value per category |
| `top-products` | Ten products with the highest revenue |
| `revenue-share-by-country` | Revenue per country and its share of the total (window function) |
| `orders-per-minute` | Orders per minute of creation time, UTC |
| `big-orders` | Orders at or above the big order threshold; matches the Lambda BIG_ORDER count |
| `orders-today` | Count for the current UTC day, scanning only that day's partition |

`createdat` is stored as a string; convert it with `from_iso8601_timestamp(createdat)`.
Check **Query stats, Data scanned** to see partition pruning: a filter on
`year`, `month` and `day` reads only the matching folders.

### Run a query from the CLI

Queries run asynchronously: start the query, then fetch its results.

```bash
QUERY_ID=$(aws athena start-query-execution \
  --work-group "kinesis-orders-pipeline-${APP_ENVIRONMENT}" \
  --query-execution-context "Database=kinesis_orders_${APP_ENVIRONMENT}" \
  --query-string "SELECT count(*) AS orders FROM orders" \
  --region eu-west-2 \
  --query 'QueryExecutionId' --output text)

sleep 3

aws athena get-query-results --query-execution-id "$QUERY_ID" --region eu-west-2 \
  --query 'ResultSet.Rows[].Data[].VarCharValue' --output text
```

### Data scanned by a query

```bash
aws athena get-query-execution --query-execution-id "$QUERY_ID" --region eu-west-2 \
  --query 'QueryExecution.Statistics.DataScannedInBytes'
```

### List saved queries

```bash
aws athena list-named-queries \
  --work-group "kinesis-orders-pipeline-${APP_ENVIRONMENT}" \
  --region eu-west-2
```

## API on EC2

Each environment runs the API on an EC2 instance (Amazon Linux 2023, Java 21) as the
systemd service `kinesis-orders-api`, under the unprivileged user `kinesisapi`.
Port 8080 is open only to the address detected by `deploy.sh`. There is no SSH:
shell access and commands go through AWS Systems Manager (SSM).

### Call the API on EC2

```bash
API_URL=$(aws cloudformation describe-stacks \
  --stack-name "kinesis-orders-pipeline-${APP_ENVIRONMENT}" \
  --region eu-west-2 \
  --query "Stacks[0].Outputs[?OutputKey=='ApiUrl'].OutputValue" \
  --output text)

curl "$API_URL/actuator/health"
curl -s -X POST "$API_URL/api/orders/simulate?count=200"
```

### Open a shell on the instance (Session Manager)

Requires the Session Manager plugin for the AWS CLI, once:
`brew install --cask session-manager-plugin`. Alternatively: EC2 console,
the instance, Connect, Session Manager.

```bash
INSTANCE_ID=$(aws cloudformation describe-stacks \
  --stack-name "kinesis-orders-pipeline-${APP_ENVIRONMENT}" \
  --region eu-west-2 \
  --query "Stacks[0].Outputs[?OutputKey=='ApiInstanceId'].OutputValue" \
  --output text)

aws ssm start-session --target "$INSTANCE_ID" --region eu-west-2
```

### On the instance

Service status:

```bash
sudo systemctl status kinesis-orders-api
```

Application logs (`-o cat` prints the log lines without the journal prefix, `-f` follows):

```bash
sudo journalctl -u kinesis-orders-api -o cat --no-pager | grep "Environment:"
sudo journalctl -u kinesis-orders-api -o cat -f
```

First-boot log of the user data script (installation, health check, `cfn-signal`):

```bash
sudo tail -50 /var/log/cloud-init-output.log
```

User running the JVM (should be `kinesisapi`, not root):

```bash
ps -o user,pid,cmd -C java
```

Restart the service; it downloads the current jar from S3 before starting:

```bash
sudo systemctl restart kinesis-orders-api
```

### Run a command without opening a shell (SSM Run Command)

The same mechanism `deploy.sh` uses to restart the API after uploading a new jar.

```bash
COMMAND_ID=$(aws ssm send-command \
  --instance-ids "$INSTANCE_ID" \
  --document-name AWS-RunShellScript \
  --parameters 'commands=["systemctl is-active kinesis-orders-api"]' \
  --region eu-west-2 \
  --query "Command.CommandId" --output text)

aws ssm wait command-executed --command-id "$COMMAND_ID" --instance-id "$INSTANCE_ID" --region eu-west-2

aws ssm get-command-invocation --command-id "$COMMAND_ID" --instance-id "$INSTANCE_ID" \
  --region eu-west-2 --query "StandardOutputContent" --output text
```