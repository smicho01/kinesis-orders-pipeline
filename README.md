# Kinesis Orders Pipeline

A learning project that streams order events from a Spring Boot API through
Amazon Kinesis Data Streams, processes them with AWS Lambda, delivers them to S3
via Amazon Data Firehose and analyses them with Athena.

## Tech stack

- Java 21, Spring Boot 4, AWS SDK for Java v2
- Amazon Kinesis Data Streams
- AWS CloudFormation (all infrastructure as code)
- Planned: AWS Lambda, Amazon Data Firehose, Amazon S3, Amazon Athena, Amazon EC2

## Repository structure

| Path | Contents |
|---|---|
| `api/` | Spring Boot API publishing order events to Kinesis |
| `infra/` | CloudFormation template for all AWS resources |
| `scripts/` | Helper scripts, e.g. reading the stream |
| `docs/` | Project documentation |

## Progress

- [x] Kinesis Data Stream defined in CloudFormation
- [x] `POST /api/orders` publishing validated orders to Kinesis
- [ ] Batch endpoint generating simulated orders
- [ ] Lambda consumer flagging big orders
- [ ] Firehose delivery to S3
- [ ] Athena table and analytics queries
- [ ] API deployed on EC2

## Documentation

- [Commands reference](docs/commands.md)
- [HTTP requests for IntelliJ](api/http/orders.http)
- [Postman collection](api/postman/kinesis-orders-api.postman_collection.json)

## Status

Work in progress.