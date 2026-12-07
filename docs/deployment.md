# Deployment

How to deploy, update and remove the AWS infrastructure of Kinesis Orders Pipeline.
Everything is created by CloudFormation stacks and two scripts; there are no manual steps.

## Contents

- [Prerequisites](#prerequisites)
- [Environments](#environments)
- [What gets deployed](#what-gets-deployed)
- [Deploy](#deploy)
- [Point the API at an environment](#point-the-api-at-an-environment)
- [API on EC2](#api-on-ec2)
- [Verify](#verify)
- [Update](#update)
- [Destroy](#destroy)
- [What the scripts do under the hood](#what-the-scripts-do-under-the-hood)
- [Troubleshooting](#troubleshooting)
- [Costs](#costs)

## Prerequisites

- AWS CLI v2 configured with credentials allowed to manage CloudFormation, IAM, Kinesis,
  Lambda, Firehose, S3, CloudWatch Logs, Glue, Athena, EC2 and SSM
- Java 21 (the script builds the API jar)
- Session Manager plugin for the AWS CLI, only to open a shell on the instance:
  `brew install --cask session-manager-plugin`
- `jq` (reads the environment map)
- Bash, including the bash 3.2 shipped with macOS
- Region: `eu-west-2` by default, override with `AWS_REGION`

Check which account you are about to deploy to:

```bash
aws sts get-caller-identity
```

## Environments

Environments are defined in one map, `infra/environments.json`:

```json
{
  "np": {
    "protected": false,
    "parameters": {
      "ShardCount": 1,
      "StreamRetentionHours": 24,
      "BigOrderThreshold": 500,
      "LogRetentionDays": 7,
      "DataRetentionDays": 30
    }
  },
  "pr": {
    "protected": true,
    "parameters": { "...": "..." }
  }
}
```

- The key (`np`, `pr`) is the environment code. It appears in every resource name,
  so environments can share one AWS account and region without name clashes.
- `parameters` are passed as-is to the CloudFormation template `infra/stack.yaml`.
  All environments are built from the same template and differ only in these values.
- `protected: true` marks production-like environments. For them the scripts show a red
  PRODUCTION banner, require typing the environment name instead of `yes`, and refuse
  `--auto-approve`.

### Add an environment

Add a key to the map, for example `"uat": { "protected": true, "parameters": { ... } }`,
and deploy it with `./scripts/deploy.sh uat`. No changes to the template or scripts are needed.
The code must be 2 to 4 lowercase letters (validated by the template).

### Naming

| Resource | Name |
|---|---|
| Stack | `kinesis-orders-pipeline-<env>` |
| Kinesis stream | `kinesis-orders-pipeline-<env>-stream` |
| Lambda function | `kinesis-orders-pipeline-<env>-consumer` |
| Lambda log group | `/aws/lambda/kinesis-orders-pipeline-<env>-consumer` |
| Firehose | `kinesis-orders-pipeline-<env>-firehose` |
| Data bucket | `kinesis-orders-pipeline-<env>-data-<account-id>` |
| Glue database | `kinesis_orders_<env>` (Glue allows no dashes) |
| Athena workgroup | `kinesis-orders-pipeline-<env>` |
| API instance (Name tag) | `kinesis-orders-pipeline-<env>-api` |
| API jar in the artifacts bucket | `api/<env>/kinesis-orders-api.jar` |

All resources are tagged with `Project=kinesis-orders-pipeline` and `Environment=<env>`,
so costs can be filtered per environment in AWS Cost Explorer.

## What gets deployed

| Stack | Template | Resources |
|---|---|---|
| `kinesis-orders-pipeline-bootstrap` | `infra/bootstrap.yaml` | S3 bucket `kinesis-orders-pipeline-artifacts-<account-id>-<region>` for deployment artifacts. Shared by all environments. |
| `kinesis-orders-pipeline-<env>` | `infra/stack.yaml` | Kinesis Data Stream, Lambda consumer with its role, log group and event source mapping, Firehose with its role, S3 data bucket, Glue database and table, Athena workgroup with saved queries, EC2 instance running the API with its role and security group |

The bootstrap stack exists because `cloudformation package` uploads the Lambda code
to S3 before an environment stack is created, so the bucket cannot be part of that stack.
This is the same idea as `cdk bootstrap` in AWS CDK.

## Deploy

```bash
./scripts/deploy.sh np
./scripts/deploy.sh pr      # protected: type "pr" to approve
```

For each stack, bootstrap first, the script:

1. Creates a CloudFormation **change set**, the equivalent of `terraform plan`.
2. Prints the plan with colour-coded actions:
   - green `+ create`: new resource
   - yellow `~ update`: resource changed in place
   - red `- DELETE`: resource removed
   - red `-/+ REPLACE`: resource deleted and created again, losing its data
3. Shows a **red alert** when the plan deletes or replaces anything, and a
   **PRODUCTION** banner for protected environments.
4. Asks for approval. Only the exact word `yes` (or the environment name for protected
   environments) applies the change set; any other answer cancels it and nothing is changed.
5. Waits until the stack is ready. On failure it prints the failed resources and the reason.

Stacks without changes are skipped without a question. Between the two stacks the script:

- packages `lambda/consumer` and uploads it to the artifacts bucket,
- builds the API jar (`./mvnw package`) and uploads it to `api/<env>/kinesis-orders-api.jar`,
- detects your public IP (`https://checkip.amazonaws.com`) and allows only that address
  to reach the API on port 8080. Override with `API_ALLOWED_CIDR=81.2.3.4/32`.
  The address is passed as a parameter and never stored in the repository.

After updating an existing environment, the script restarts the API through SSM Run Command
so the instance loads the new jar, and waits for its health check.

At the end it prints the outputs of the environment stack:

| Output | Meaning |
|---|---|
| `Environment` | Environment code |
| `StreamName`, `StreamArn` | Kinesis Data Stream |
| `ConsumerFunctionName` | Lambda consumer |
| `FirehoseName` | Firehose delivery stream |
| `DataBucketName` | S3 bucket with delivered orders and Athena results |
| `AthenaDatabase`, `AthenaWorkGroup` | Where to run SQL in Athena |
| `ApiUrl`, `ApiInstanceId` | API on EC2 and its instance |

### Non-interactive deploy

For CI pipelines, skips the approval question (the plan is still printed).
Not allowed for protected environments.

```bash
./scripts/deploy.sh np --auto-approve
```

### Change environment settings

Edit the environment in `infra/environments.json`, for example `BigOrderThreshold`,
and run `./scripts/deploy.sh <env>`. The plan shows which resources change.

## Point the API at an environment

The API takes the environment from the `APP_ENVIRONMENT` variable (default `np`)
and derives the stream name `kinesis-orders-pipeline-<env>-stream` from it,
using the same convention as the template. No Spring profiles, the same jar runs everywhere.

```bash
cd api
./mvnw spring-boot:run                      # np
APP_ENVIRONMENT=pr ./mvnw spring-boot:run   # pr
```

The startup log states the target:

```
Environment: np | Kinesis stream: kinesis-orders-pipeline-np-stream | region: eu-west-2
```

`KINESIS_STREAM_NAME` overrides the derived name if ever needed.

## API on EC2

Every environment runs the API on its own EC2 instance:

- **Image**: latest Amazon Linux 2023, resolved at deploy time from the public SSM parameter
  `/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64`. When AWS publishes
  a new image, the next plan shows `REPLACE ApiInstance`; the instance holds no data, so
  replacing it is safe.
- **Network**: default VPC with a public IP. The security group allows only TCP 8080 from
  the detected address. No port 22.
- **Access**: AWS Systems Manager. `aws ssm start-session` opens a shell through the AWS API,
  controlled by IAM and logged in CloudTrail. No SSH keys exist.
- **Role**: write to this environment's stream, read this environment's jar, SSM. The AWS SDK
  in the API uses these credentials automatically.
- **Startup**: user data runs once on first boot. It installs Java 21 (Amazon Corretto) and the
  systemd service `kinesis-orders-api`, which runs as the unprivileged user `kinesisapi` with
  `APP_ENVIRONMENT=<env>` and downloads the current jar from S3 before every start.
- **Readiness**: a `CreationPolicy` makes CloudFormation wait up to 10 minutes for `cfn-signal`
  from the instance, sent only after the API answers its health check. A successful deploy
  therefore means a working API; a failed start rolls the stack back.
- **Code updates**: user data does not run again, so `deploy.sh` restarts the service through
  SSM Run Command after uploading a new jar. The restart causes a few seconds of downtime;
  zero-downtime deployments would need several instances behind a load balancer.

Commands for calling the API, opening a shell and reading logs: [commands reference](commands.md#api-on-ec2).

## Verify

Send test orders to the API on EC2:

```bash
API_URL=$(aws cloudformation describe-stacks \
  --stack-name kinesis-orders-pipeline-np \
  --region eu-west-2 \
  --query "Stacks[0].Outputs[?OutputKey=='ApiUrl'].OutputValue" \
  --output text)

curl "$API_URL/actuator/health"
curl -s -X POST "$API_URL/api/orders/simulate?count=200"
```

Lambda alerts appear within seconds:

```bash
aws logs tail /aws/lambda/kinesis-orders-pipeline-np-consumer --since 5m --region eu-west-2
```

Files appear in S3 after about a minute (Firehose buffer):

```bash
DATA_BUCKET=$(aws cloudformation describe-stacks \
  --stack-name kinesis-orders-pipeline-np \
  --region eu-west-2 \
  --query "Stacks[0].Outputs[?OutputKey=='DataBucketName'].OutputValue" \
  --output text)

aws s3 ls "s3://${DATA_BUCKET}/orders/" --recursive --human-readable
```

More checks are in the [commands reference](commands.md).

## Update

Run the same script after changing a template, the environment map or the Lambda code:

```bash
./scripts/deploy.sh np
```

- **Template and environment changes** show up in the plan as create, update, delete or replace.
- **Lambda code changes**: `package` names the uploaded zip after a hash of its content,
  so a code change appears as `~ update ConsumerFunction`. Without code changes the
  function is left untouched.

Deploy to `np` first and promote the same change to `pr` once it works.
Read the plan carefully when a resource is marked `REPLACE`: replacing the stream or
the data bucket deletes the old one together with its data.

## Destroy

Remove one environment (stream, Lambda, Firehose, data bucket and its contents):

```bash
./scripts/destroy.sh np
./scripts/destroy.sh pr     # protected: type "pr" to approve
```

Remove the shared bootstrap stack and the artifacts bucket, when the project is finished:

```bash
./scripts/destroy.sh --bootstrap
```

`--bootstrap` refuses to run while any environment stack from the map still exists.

The script lists every resource that will be deleted and the number of objects in the
bucket, shows a red alert and continues only after approval. Buckets are emptied first,
because CloudFormation cannot delete a bucket that still contains objects.
A stack that does not exist is skipped, so running it twice is safe.

For CI pipelines: `./scripts/destroy.sh np --auto-approve` (not allowed for protected environments).

## What the scripts do under the hood

The scripts only wrap standard AWS CLI calls. Deploying an update of `np` by hand:

```bash
ENVIRONMENT=np
REGION=eu-west-2

ARTIFACTS_BUCKET=$(aws cloudformation describe-stacks \
  --stack-name kinesis-orders-pipeline-bootstrap \
  --region "$REGION" \
  --query "Stacks[0].Outputs[?OutputKey=='ArtifactsBucketName'].OutputValue" \
  --output text)

aws cloudformation package \
  --template-file infra/stack.yaml \
  --s3-bucket "$ARTIFACTS_BUCKET" \
  --output-template-file infra/packaged-stack.yaml \
  --region "$REGION"

aws cloudformation create-change-set \
  --stack-name "kinesis-orders-pipeline-${ENVIRONMENT}" \
  --change-set-name manual-deploy \
  --change-set-type UPDATE \
  --template-body file://infra/packaged-stack.yaml \
  --capabilities CAPABILITY_IAM \
  --tags "Key=Project,Value=kinesis-orders-pipeline" "Key=Environment,Value=${ENVIRONMENT}" \
  --parameters "ParameterKey=Environment,ParameterValue=${ENVIRONMENT}" \
  --region "$REGION"

aws cloudformation wait change-set-create-complete \
  --stack-name "kinesis-orders-pipeline-${ENVIRONMENT}" --change-set-name manual-deploy --region "$REGION"

aws cloudformation describe-change-set \
  --stack-name "kinesis-orders-pipeline-${ENVIRONMENT}" --change-set-name manual-deploy --region "$REGION" \
  --query "Changes[].ResourceChange.[Action, LogicalResourceId, ResourceType, Replacement]" \
  --output table

aws cloudformation execute-change-set \
  --stack-name "kinesis-orders-pipeline-${ENVIRONMENT}" --change-set-name manual-deploy --region "$REGION"

aws cloudformation wait stack-update-complete \
  --stack-name "kinesis-orders-pipeline-${ENVIRONMENT}" --region "$REGION"
```

- The script also passes every value from `parameters` in `infra/environments.json`;
  parameters left out here fall back to the template defaults.
- Use `--change-set-type CREATE` when the stack does not exist yet.
- `CAPABILITY_IAM` confirms that the template may create IAM roles.
- `infra/packaged-stack.yaml` is a build artifact and is ignored by git.

## Troubleshooting

| Symptom | Cause and fix |
|---|---|
| `Unknown or missing environment` | The environment is not a key in `infra/environments.json`. The message lists the available ones. |
| `--auto-approve is not allowed for protected environment` | Intended. Deploy protected environments interactively. |
| `Stack ... is in ROLLBACK_COMPLETE` | The first creation failed and was rolled back. Such a stack cannot be updated: run `./scripts/destroy.sh <env>`, fix the cause, deploy again. |
| `Stack ... is busy (..._IN_PROGRESS)` | Another operation is running. Wait for it to finish (CloudFormation console, Events tab). |
| Stack stuck in `REVIEW_IN_PROGRESS` | A change set for a new stack was created but never executed. `deploy.sh` reuses it; `destroy.sh` removes it. |
| Deploy fails, `CREATE_FAILED` on a resource | The script prints the failed events. Full history: see [Show stack events](commands.md#show-stack-events). |
| `DELETE_FAILED` on a bucket | The bucket was not empty, for example after deleting the stack outside the script. Empty the bucket and run `./scripts/destroy.sh` again. |
| `The bootstrap stack is shared` | `destroy.sh --bootstrap` found environment stacks. Destroy them first. |
| API returns 500 with `ResourceNotFoundException` | The stack for `APP_ENVIRONMENT` does not exist. Deploy it or point the API at another environment. |
| `ApiInstance` fails with a timeout waiting for the signal | The API did not become healthy within 10 minutes. The stack rolls back; deploy again and, while the instance is up, read `/var/log/cloud-init-output.log` and `journalctl -u kinesis-orders-api` through Session Manager. |
| `curl` to `ApiUrl` hangs | Your public IP changed. Run `./scripts/deploy.sh <env>` again; the plan shows `~ update ApiSecurityGroup`. |
| `start-session` fails with `SessionManagerPlugin is not found` | Install the plugin: `brew install --cask session-manager-plugin`. |
| `ExpiredToken` or `InvalidClientTokenId` | AWS credentials expired or are missing. Refresh them and check with `aws sts get-caller-identity`. |

## Costs

Each environment has its own Kinesis shard, Firehose and EC2 instance with a public
IPv4 address, all billed per hour even without traffic. Lambda, S3 and CloudWatch Logs cost close to nothing at this scale.
Run `./scripts/destroy.sh <env>` when an environment is not needed; the bootstrap stack
can stay, it only stores small zip files that expire after 30 days.