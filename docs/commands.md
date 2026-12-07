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