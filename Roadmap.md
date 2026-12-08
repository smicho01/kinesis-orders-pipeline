# Roadmap

How Kinesis Orders Pipeline grows from a working streaming demo into a system that
handles failures, proves its behaviour with tests and is delivered automatically.
Phases are ordered so that each one makes the next safer to build.

## Where the project is today

Working end to end: API on EC2, Kinesis, Lambda alerts, Firehose to S3, Athena,
multiple environments, Terraform-style deploys. Known gaps:

- Orders exist only as events; there is no system of record (no database).
- Records that keep failing in the Lambda consumer are dropped after three retries.
- Kinesis delivers at least once; nothing deduplicates repeated orders.
- No automated tests and no CI/CD pipeline.
- No alarms; failures are noticed only by looking.
- The data lake stores uncompressed JSON.
- The API has no TLS and no authentication; access is limited by IP only.
- Code updates restart the single instance, with a few seconds of downtime.

## Phase 0: Tell the story (small)

Goal: anyone opening the repository understands the problem, the decisions and the trade-offs.

- Problem statement in the README: an online shop that must react to large orders within
  seconds and analyse sales cheaply, without running a database cluster for analytics.
- Architecture Decision Records in `docs/adr/`, one short file per decision:
  partition key, PutRecords retries and ordering, two consumers on one stream,
  Hive-style partitions with projection, bootstrap stack, EC2 without SSH.
- Draw.io architecture diagram in the README.

Why: colleagues judge the thinking behind a system before the code. ADRs show that
choices were deliberate and that their costs are known.

## Phase 1: Never lose or double-count an order (small to medium)

Goal: failures are visible and recoverable, duplicates are harmless.

- Lambda on-failure destination: an SQS dead-letter queue receives batches that still fail
  after retries, plus a script to inspect and replay them.
- Idempotent consumer: the Lambda records each processed `orderId` in DynamoDB with a
  conditional write, so a redelivered record does not raise a second alert.
- Athena view `orders_dedup` that keeps one row per `orderId`.
- Partial batch responses (`ReportBatchItemFailures`) so one bad record does not force
  the whole batch to be retried.

Why: at-least-once delivery and poison records are the first things experienced engineers
ask about in any streaming design.

## Phase 2: Tests (medium)

Goal: behaviour is proven, not assumed.

- Unit tests for `OrderEventPublisher`: chunking into 500, resending only rejected records,
  backoff limits, giving up after `maxRetries`. Mocked `KinesisClient`.
- Web layer tests for `OrderController`: 202 for valid orders, 400 for invalid ones.
- `pytest` tests for the Lambda handler, including invalid records and the threshold.
- Integration test with Testcontainers and LocalStack: the API publishes to a real
  (emulated) Kinesis stream and the test reads the record back.
- A JSON Schema for `OrderEvent`, used by both the Java and the Python tests, so producer
  and consumer cannot drift apart.

Why: retries, chunking and validation are exactly the code that breaks silently.

## Phase 3: CI/CD with GitHub Actions (medium)

Goal: every change is checked automatically; deployments need no laptop.

- On pull requests: build, unit and integration tests, `cfn-lint`, `shellcheck`.
- On merge to `main`: deploy `np` with `./scripts/deploy.sh np --auto-approve`.
- Deploy `pr` through a GitHub environment with required manual approval, mirroring the
  `protected` flag of the scripts.
- AWS access through GitHub OIDC: an IAM role trusted by GitHub, created in the bootstrap
  stack. No long-lived AWS keys in repository secrets.

Why: OIDC-based pipelines with gated production are standard practice and easy to discuss
in an interview.

## Phase 4: Observability (small to medium)

Goal: problems raise an alarm before someone notices missing data.

- CloudWatch alarms in the template: stream `IteratorAgeMilliseconds` (consumer falling
  behind), `WriteProvisionedThroughputExceeded`, Lambda errors, DLQ messages visible,
  Firehose data freshness. Notifications to an SNS topic with an email subscription.
- CloudWatch dashboard defined in CloudFormation.
- Structured JSON logs and Micrometer metrics in the API (published, retried, failed records).

Why: "how would you know it is broken?" is the operational question for any pipeline.

## Phase 5: A system of record (large)

Goal: an order is stored durably first and published reliably afterwards, without dual writes.

- Option A, AWS native: the API writes orders to a DynamoDB table and the table streams its
  changes into the existing Kinesis stream (Kinesis Data Streams for DynamoDB). The API no
  longer talks to Kinesis; consumers read change records, and Firehose gets a small
  transformation Lambda to flatten them for Athena.
- Option B, relational: PostgreSQL with a transactional outbox table, published to Kinesis
  by a relay. Closer to typical microservice stacks, but RDS adds cost.
- New endpoint `GET /api/orders/{id}` reading from the system of record.

Why: this answers the most likely question from colleagues, "what if the write to Kinesis
fails after the order is accepted?", and turns the demo into a realistic event-driven service.

## Phase 6: Make the consumers useful (medium)

Goal: the hot path produces something a business would use.

- Big order alerts published to SNS (email), not only to logs.
- Real-time sales aggregates per category and minute in DynamoDB, written idempotently by a
  Lambda, exposed through `GET /api/stats`.
- Optional: windowed aggregations and anomaly detection with Amazon Managed Service for
  Apache Flink, as a comparison with the Lambda approach.

## Phase 7: A grown-up data lake (medium)

Goal: cheaper and faster analytics.

- Firehose record format conversion to Parquet with the Glue table schema, compressed.
- Compare Athena "data scanned" for JSON versus Parquet and document the numbers.
- Optional: Apache Iceberg tables as the Firehose destination, enabling updates and
  deduplication in the lake itself.

## Phase 8: Production-grade API hosting and security (large)

Goal: no downtime on deploy, encrypted traffic, authenticated callers.

- Container image in ECR and the API on ECS Fargate behind an Application Load Balancer,
  with rolling deployments and health checks. Replaces the single EC2 instance.
- HTTPS with an ACM certificate on a subdomain, or API Gateway in front with authentication.
- KMS encryption for the stream, the buckets and the dead-letter queue.
- Least-privilege policy for the Lambda instead of the broad managed policy.
- Load test with k6 or Gatling and documented throughput per shard.

## Suggested order

| Order | Phase | Effort | Value for colleagues and interviews |
|---|---|---|---|
| 1 | 0 Tell the story | small | high |
| 2 | 1 Never lose or double-count | small to medium | high |
| 3 | 2 Tests | medium | high |
| 4 | 3 CI/CD | medium | high |
| 5 | 4 Observability | small to medium | medium to high |
| 6 | 5 System of record | large | very high |
| 7 | 6 Useful consumers | medium | medium |
| 8 | 7 Data lake | medium | medium |
| 9 | 8 Hosting and security | large | medium to high |

Tests and CI come before the large refactoring of phase 5 on purpose: they make it safe.