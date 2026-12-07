# Deployment

How to deploy, update and remove the AWS infrastructure of Kinesis Orders Pipeline.
Everything is created by two CloudFormation stacks and two scripts; there are no manual steps.

## Contents

- [Prerequisites](#prerequisites)
- [What gets deployed](#what-gets-deployed)
- [Deploy](#deploy)
- [Verify](#verify)
- [Update](#update)
- [Destroy](#destroy)
- [What the scripts do under the hood](#what-the-scripts-do-under-the-hood)
- [Troubleshooting](#troubleshooting)
- [Costs](#costs)

## Prerequisites

- AWS CLI v2 configured with credentials allowed to manage CloudFormation, IAM, Kinesis,
  Lambda, Firehose, S3 and CloudWatch Logs
- Bash (macOS or Linux)
- Region: `eu-west-2` by default, override with `AWS_REGION`

Check which account you are about to deploy to:

```bash
aws sts get-caller-identity
```

## What gets deployed

| Stack | Template | Resources |
|---|---|---|
| `kinesis-orders-pipeline-bootstrap` | `infra/bootstrap.yaml` | S3 bucket for deployment artifacts (packaged Lambda code) |
| `kinesis-orders-pipeline` | `infra/stack.yaml` | Kinesis Data Stream, Lambda consumer with its role, log group and event source mapping, Firehose with its role, S3 data bucket |

The bootstrap stack exists because `cloudformation package` uploads the Lambda code
to S3 before the main stack is created, so the bucket cannot be part of the main stack.
This is the same idea as `cdk bootstrap` in AWS CDK.

## Deploy

```bash
./scripts/deploy.sh
```

For each stack, bootstrap first, the script:

1. Creates a CloudFormation **change set**, the equivalent of `terraform plan`.
2. Prints the plan with colour-coded actions:
   - green `+ create`: new resource
   - yellow `~ update`: resource changed in place
   - red `- DELETE`: resource removed
   - red `-/+ REPLACE`: resource deleted and created again, losing its data
3. Shows a **red alert** when the plan deletes or replaces anything.
4. Asks for approval. Only the exact word `yes` applies the change set;
   any other answer cancels it and nothing is changed.
5. Waits until the stack is ready. On failure it prints the failed resources and the reason.

Stacks without changes are skipped without a question. Between the two stacks the
script packages `lambda/consumer` and uploads it to the artifacts bucket.

At the end it prints the outputs of the main stack:

| Output | Meaning |
|---|---|
| `StreamName`, `StreamArn` | Kinesis Data Stream |
| `ConsumerFunctionName` | Lambda consumer |
| `FirehoseName` | Firehose delivery stream |
| `DataBucketName` | S3 bucket with delivered orders |

### Non-interactive deploy

For CI pipelines, skips the approval question (the plan is still printed):

```bash
./scripts/deploy.sh --auto-approve
```

### Big order threshold

The Lambda consumer flags orders with a total at or above `BigOrderThreshold` (default 500):

```bash
BIG_ORDER_THRESHOLD=300 ./scripts/deploy.sh
```

## Verify

Run the API and send test orders:

```bash
cd api
./mvnw spring-boot:run
```

```bash
curl -s -X POST "http://localhost:8080/api/orders/simulate?count=200"
```

Lambda alerts appear within seconds:

```bash
aws logs tail /aws/lambda/kinesis-orders-pipeline-consumer --follow --region eu-west-2
```

Files appear in S3 after about a minute (Firehose buffer):

```bash
DATA_BUCKET=$(aws cloudformation describe-stacks \
  --stack-name kinesis-orders-pipeline \
  --region eu-west-2 \
  --query "Stacks[0].Outputs[?OutputKey=='DataBucketName'].OutputValue" \
  --output text)

aws s3 ls "s3://${DATA_BUCKET}/orders/" --recursive --human-readable
```

More checks are in the [commands reference](commands.md).

## Update

Run the same script after changing a template or the Lambda code:

```bash
./scripts/deploy.sh
```

- **Template changes** show up in the plan as create, update, delete or replace.
- **Lambda code changes**: `package` names the uploaded zip after a hash of its content,
  so a code change appears as `~ update ConsumerFunction`. Without code changes the
  function is left untouched.

Read the plan carefully when a resource is marked `REPLACE`. Replacing the stream or
the data bucket deletes the old one together with its data.

## Destroy

Remove the application stack (stream, Lambda, Firehose, data bucket and its contents):

```bash
./scripts/destroy.sh
```

Remove everything, including the bootstrap stack and the artifacts bucket:

```bash
./scripts/destroy.sh --all
```

The script lists every resource that will be deleted and the number of objects in each
bucket, shows a red alert and continues only after you type `yes`. Buckets are emptied
first, because CloudFormation cannot delete a bucket that still contains objects.
Stacks that do not exist are skipped, so running it twice is safe.

For CI pipelines: `./scripts/destroy.sh --auto-approve` (combine with `--all` if needed).

## What the scripts do under the hood

The scripts only wrap standard AWS CLI calls. Doing the same by hand:

```bash
STACK=kinesis-orders-pipeline
REGION=eu-west-2

ARTIFACTS_BUCKET=$(aws cloudformation describe-stacks \
  --stack-name "${STACK}-bootstrap" \
  --region "$REGION" \
  --query "Stacks[0].Outputs[?OutputKey=='ArtifactsBucketName'].OutputValue" \
  --output text)

aws cloudformation package \
  --template-file infra/stack.yaml \
  --s3-bucket "$ARTIFACTS_BUCKET" \
  --output-template-file infra/packaged-stack.yaml \
  --region "$REGION"

aws cloudformation create-change-set \
  --stack-name "$STACK" \
  --change-set-name manual-deploy \
  --change-set-type UPDATE \
  --template-body file://infra/packaged-stack.yaml \
  --capabilities CAPABILITY_IAM \
  --region "$REGION"

aws cloudformation wait change-set-create-complete \
  --stack-name "$STACK" --change-set-name manual-deploy --region "$REGION"

aws cloudformation describe-change-set \
  --stack-name "$STACK" --change-set-name manual-deploy --region "$REGION" \
  --query "Changes[].ResourceChange.[Action, LogicalResourceId, ResourceType, Replacement]" \
  --output table

aws cloudformation execute-change-set \
  --stack-name "$STACK" --change-set-name manual-deploy --region "$REGION"

aws cloudformation wait stack-update-complete --stack-name "$STACK" --region "$REGION"
```

- Use `--change-set-type CREATE` when the stack does not exist yet.
- `CAPABILITY_IAM` confirms that the template may create IAM roles.
- `infra/packaged-stack.yaml` is a build artifact and is ignored by git.

## Troubleshooting

| Symptom | Cause and fix |
|---|---|
| `Stack ... is in ROLLBACK_COMPLETE` | The first creation failed and was rolled back. Such a stack cannot be updated: run `./scripts/destroy.sh`, fix the cause, deploy again. |
| `Stack ... is busy (..._IN_PROGRESS)` | Another operation is running. Wait for it to finish (CloudFormation console, Events tab). |
| Stack stuck in `REVIEW_IN_PROGRESS` | A change set for a new stack was created but never executed. `deploy.sh` reuses it; `destroy.sh` removes it. |
| Deploy fails, `CREATE_FAILED` on a resource | The script prints the failed events. Full history: see [Show stack events](commands.md#show-stack-events). |
| `DELETE_FAILED` on a bucket | The bucket was not empty, for example after deleting the stack outside the script. Empty the bucket and run `./scripts/destroy.sh` again. |
| `ExpiredToken` or `InvalidClientTokenId` | AWS credentials expired or are missing. Refresh them and check with `aws sts get-caller-identity`. |

## Costs

The Kinesis shard and Firehose are billed per hour even without traffic. Lambda,
S3 and CloudWatch Logs cost close to nothing at this scale. Run `./scripts/destroy.sh`
when you stop working; the bootstrap stack can stay, it only stores small zip files
that expire after 30 days.