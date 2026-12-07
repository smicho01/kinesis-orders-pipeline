# Kinesis Orders Pipeline

A learning project that streams order events from a Spring Boot API through
Amazon Kinesis Data Streams, processes them with AWS Lambda, delivers them to S3
via Amazon Data Firehose and analyses them with Athena.

All AWS infrastructure is defined in CloudFormation. One template builds any number of
environments (`np` non-prod, `pr` prod), each created and removed with one command.

## Architecture

```
  curl / IntelliJ HTTP client / Postman
                 │
                 │  POST /api/orders, POST /api/orders/simulate
                 ▼
     ┌───────────────────────┐   PutRecord / PutRecords    ┌──────────────────────────┐
     │   Spring Boot API     │ ──────────────────────────▶ │   Kinesis Data Stream    │
     │   (EC2 or local)      │   retry with backoff+jitter │   1 shard, key=customerId│
     └───────────────────────┘                             └────────────┬─────────────┘
                                                                        │
                                            ┌───────────────────────────┴───────────────────────┐
                                            ▼                                                   ▼
                              ┌───────────────────────────┐                      ┌───────────────────────────┐
                              │  Lambda consumer          │                      │  Firehose                 │
                              │  logs BIG_ORDER alerts    │                      │  delivers to S3           │
                              └─────────────┬─────────────┘                      └─────────────┬─────────────┘
                                            ▼                                                  ▼
                                    CloudWatch Logs                                  S3  →  Athena
```

## Tech stack

- Java 21, Spring Boot 4, AWS SDK for Java v2, virtual threads
- Python 3.13 (Lambda)
- Amazon Kinesis Data Streams
- AWS Lambda with a Kinesis event source mapping
- Amazon Data Firehose with date-partitioned delivery to Amazon S3
- Amazon Athena with AWS Glue Data Catalog and partition projection
- Amazon CloudWatch Logs and Logs Insights
- AWS CloudFormation (all infrastructure as code)
- Amazon EC2 (Amazon Linux 2023, systemd) with AWS Systems Manager instead of SSH

## Repository structure

| Path | Contents |
|---|---|
| `api/` | Spring Boot API publishing order events to Kinesis |
| `api/http/` | Requests for the IntelliJ HTTP client, with response tests |
| `api/postman/` | Postman collection with the same requests and tests |
| `lambda/consumer/` | Lambda function consuming the stream and flagging big orders |
| `infra/` | CloudFormation templates `bootstrap.yaml` (shared artifacts bucket) and `stack.yaml` (one stack per environment), environment map `environments.json` |
| `scripts/` | `deploy.sh` and `destroy.sh` with plan and confirmation, `read-stream.sh` helper |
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
  can filter and aggregate by fields such as `alert` or `totalAmount` without any parsing,
  e.g. revenue from big orders per product or cold start statistics from `REPORT` lines.
- **Two independent consumers on one stream.** Lambda and Firehose each keep their own
  position in the shard, so reading does not remove records for the other. They share
  the shard's read limit (2 MB/s, 5 reads/s); more consumers would need Enhanced Fan-Out.
- **Date-partitioned, newline-delimited JSON in S3.** Firehose buffers for up to 60 seconds
  or 1 MB and writes to `orders/year=/month=/day=/` (UTC), so Athena can skip partitions
  that a query does not need.
- **Least privilege for Firehose.** Its role can read only this stream and write only to
  this bucket. The data bucket blocks public access and expires objects after 30 days.
- **One-command, Terraform-style deployment.** `deploy.sh` creates a CloudFormation change set
  for each stack, prints the plan with deletions and replacements highlighted in red, and
  applies it only after the user types `yes`. `destroy.sh` lists everything it will delete
  behind the same confirmation. A bootstrap stack owns the artifacts bucket that
  `cloudformation package` needs before the main stack exists (the same idea as `cdk bootstrap`).
- **Environments from one template and one map.** Every environment is a stack built from
  the same `stack.yaml`; differences live in `infra/environments.json`. Resource names carry
  the environment code, resources are tagged with `Environment`, and protected environments
  require typing their name to approve changes. Adding an environment means adding a key to the map.
- **Configuration through environment variables, not profiles.** The API reads `APP_ENVIRONMENT`
  and derives the stream name with the same naming convention as the template, so one jar runs
  in every environment and logs its target on startup.
- **Athena with partition projection.** The Glue table derives partitions from the
  `year=/month=/day=` path instead of storing them, so new days are queryable at once and
  date filters scan only the matching folders. Athena counts of big orders match the
  BIG_ORDER alerts logged by Lambda, which confirms both consumers receive the same data.
  Analytics queries are versioned in the template as saved queries.
- **EC2 without SSH or stored keys.** The instance has no port 22 and no key pair: shell
  access and restarts go through AWS Systems Manager. Port 8080 is open only to the
  deployer's detected IP, which is passed at deploy time and never committed. The API runs
  as an unprivileged systemd service, and a `CreationPolicy` with `cfn-signal` makes a
  deploy succeed only once the API passes its health check.
- **No credentials in code.** The AWS SDK default credentials chain uses the local profile
  during development and the instance role on EC2.

## Getting started

Prerequisites: Java 21, AWS CLI v2 with credentials, Python 3, `jq`. Region: `eu-west-2`.

1. Deploy the non-prod environment: `./scripts/deploy.sh np` (review the plan, type `yes`)
2. The API runs on EC2; the deploy prints its address as `ApiUrl`. Locally instead:
   `cd api && APP_ENVIRONMENT=np ./mvnw spring-boot:run`
3. Send orders: `curl -X POST "<ApiUrl>/api/orders/simulate?count=200"`
4. Watch the consumer: `aws logs tail /aws/lambda/kinesis-orders-pipeline-np-consumer --follow --region eu-west-2`

Each environment's Kinesis shard and Firehose are billed per hour even when idle. Remove an
environment with `./scripts/destroy.sh np`. Environments, updates and troubleshooting:
[docs/deployment.md](docs/deployment.md).

## Progress

- [x] Kinesis Data Stream defined in CloudFormation
- [x] `POST /api/orders` publishing validated orders to Kinesis
- [x] Batch endpoint generating simulated orders
- [x] Retry of throttled records with exponential backoff and jitter
- [x] Lambda consumer flagging big orders
- [x] Firehose delivery to S3
- [x] One-command deploy and destroy with plan and confirmation
- [x] Multiple environments (np, pr) from one template
- [x] Athena table and analytics queries
- [x] API deployed on EC2

## Documentation

- [Deployment guide](docs/deployment.md)
- [Commands reference](docs/commands.md)
- [HTTP requests for IntelliJ](api/http/orders.http)
- [Postman collection](api/postman/kinesis-orders-api.postman_collection.json)

## Status

Work in progress.