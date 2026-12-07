# Kinesis Orders Pipeline

A learning project that streams order events from a Spring Boot API through
Amazon Kinesis Data Streams, processes them with AWS Lambda, delivers them to S3
via Amazon Data Firehose and analyses them with Athena.

All AWS infrastructure is defined in a single CloudFormation template, so the whole
environment can be created and removed with one command each.

## Architecture

```
  curl / IntelliJ HTTP client / Postman
                 │
                 │  POST /api/orders, POST /api/orders/simulate
                 ▼
     ┌───────────────────────┐   PutRecord / PutRecords    ┌──────────────────────────┐
     │   Spring Boot API     │ ──────────────────────────▶ │   Kinesis Data Stream    │
     │   (local, later EC2)  │   retry with backoff+jitter │   1 shard, key=customerId│
     └───────────────────────┘                             └────────────┬─────────────┘
                                                                        │
                                            ┌───────────────────────────┴───────────────────────┐
                                            ▼                                                   ▼
                              ┌───────────────────────────┐                      ┌───────────────────────────┐
                              │  Lambda consumer          │                      │  Firehose                 │
                              │  logs BIG_ORDER alerts    │                      │  delivers to S3           │
                              └─────────────┬─────────────┘                      └─────────────┬─────────────┘
                                            ▼                                                  ▼
                                    CloudWatch Logs                                  S3  →  Athena (planned)
```

## Tech stack

- Java 21, Spring Boot 4, AWS SDK for Java v2, virtual threads
- Python 3.13 (Lambda)
- Amazon Kinesis Data Streams
- AWS Lambda with a Kinesis event source mapping
- Amazon Data Firehose with date-partitioned delivery to Amazon S3
- Amazon CloudWatch Logs and Logs Insights
- AWS CloudFormation (all infrastructure as code)
- Planned: Amazon Athena, Amazon EC2

## Repository structure

| Path | Contents |
|---|---|
| `api/` | Spring Boot API publishing order events to Kinesis |
| `api/http/` | Requests for the IntelliJ HTTP client, with response tests |
| `api/postman/` | Postman collection with the same requests and tests |
| `lambda/consumer/` | Lambda function consuming the stream and flagging big orders |
| `infra/` | CloudFormation template for all AWS resources |
| `scripts/` | Helper scripts, e.g. reading every record in a shard |
| `docs/` | Project documentation and command reference |

## API

| Endpoint | Description |
|---|---|
| `POST /api/orders` | Validates one order and publishes it with `PutRecord`. Returns 202 with shard id and sequence number. |
| `POST /api/orders/simulate?count=N` | Generates N random orders (1 to 5000) and publishes them in batches of 500 with `PutRecords`. |
| `GET /actuator/health` | Health check. |

## Design decisions

- **Customer id as partition key.** All orders of one customer land on the same shard,
  so they are processed in order by a single consumer invocation at a time.
- **Separate request and event models.** `OrderRequest` is the contract with HTTP clients,
  `OrderEvent` is the contract with stream consumers. The server assigns `orderId`,
  `createdAt` (UTC) and `totalAmount`, so API changes do not break consumers.
- **Newline-delimited JSON records.** Every record ends with `\n`. Firehose writes records
  to S3 exactly as received, and Athena expects one JSON object per line.
- **Partial failures of `PutRecords` are handled explicitly.** A `PutRecords` call can succeed
  while some records inside it are rejected (throttling). Only the rejected records are
  resent, using exponential backoff with full jitter, so accepted records are never duplicated.
  Retries can change the order of records for the same customer, which is acceptable for analytics.
- **Retry absorbs bursts, not sustained overload.** Load tests showed retries removing losses
  during short peaks, while sustained traffic above shard capacity needs more shards.
- **Virtual threads.** Retries sleep on the request thread; with virtual threads waiting
  does not block Tomcat's worker pool.
- **Poison pill protection in the consumer.** Unparseable records are logged and skipped
  instead of failing the batch, which would otherwise block the shard. The event source
  mapping additionally limits retries and bisects failing batches.
- **Structured JSON logs.** Lambda logs one JSON object per line, so CloudWatch Logs Insights
  can filter and aggregate by fields such as `alert` or `totalAmount`.
- **Two independent consumers on one stream.** Lambda and Firehose each keep their own
  position in the shard, so reading does not remove records for the other. They share
  the shard's read limit (2 MB/s, 5 reads/s); more consumers would need Enhanced Fan-Out.
- **Date-partitioned, newline-delimited JSON in S3.** Firehose buffers for up to 60 seconds
  or 1 MB and writes to `orders/year=/month=/day=/` (UTC), so Athena can skip partitions
  that a query does not need.
- **Least privilege for Firehose.** Its role can read only this stream and write only to
  this bucket. The data bucket blocks public access and expires objects after 30 days.
- **No credentials in code.** The AWS SDK default credentials chain uses the local profile
  during development and the instance role on EC2.

## Getting started

Prerequisites: Java 21, AWS CLI v2 with credentials, Python 3, `jq`. Region: `eu-west-2`.

1. Create the artifacts bucket and deploy the stack: see
   [Lambda consumer](docs/commands.md#lambda-consumer) in the commands reference.
2. Run the API: `cd api && ./mvnw spring-boot:run`
3. Send orders: `curl -X POST "http://localhost:8080/api/orders/simulate?count=200"`
4. Watch the consumer: `aws logs tail /aws/lambda/kinesis-orders-pipeline-consumer --follow --region eu-west-2`
5. After about a minute, list delivered files:
   `aws s3 ls s3://kinesis-orders-pipeline-data-<account-id>/orders/ --recursive`

The Kinesis shard is billed per hour even when idle. Remove everything when done:
see [Cleanup](docs/commands.md#cleanup).

## Progress

- [x] Kinesis Data Stream defined in CloudFormation
- [x] `POST /api/orders` publishing validated orders to Kinesis
- [x] Batch endpoint generating simulated orders
- [x] Retry of throttled records with exponential backoff and jitter
- [x] Lambda consumer flagging big orders
- [x] Firehose delivery to S3
- [ ] Athena table and analytics queries
- [ ] API deployed on EC2

## Documentation

- [Commands reference](docs/commands.md)
- [HTTP requests for IntelliJ](api/http/orders.http)
- [Postman collection](api/postman/kinesis-orders-api.postman_collection.json)

## Status

Work in progress.