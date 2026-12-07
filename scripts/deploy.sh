#!/usr/bin/env bash
# Deploys one environment of the project, Terraform style: plan, approve, apply.
#
# Environments and their settings live in infra/environments.json. For each stack
# (the shared bootstrap stack first, then the environment stack) the script creates a
# CloudFormation change set, shows every planned change, highlights deletions and
# replacements in red, and executes the change set only after approval.
# Stacks without changes are skipped.
#
# Usage:
#   ./scripts/deploy.sh np
#   ./scripts/deploy.sh pr                  # protected: type "pr" to approve
#   ./scripts/deploy.sh np --auto-approve   # no questions, for CI (not allowed for protected)
set -euo pipefail

# shellcheck source=lib/common.sh
source "$(dirname "$0")/lib/common.sh"

usage() {
  echo "Usage: $0 <environment> [--auto-approve]"
  echo "Environments: $(environment_names | paste -sd ' ' -)"
}

AUTO_APPROVE=false
ENVIRONMENT_ARG=""
for arg in "$@"; do
  case "$arg" in
    --auto-approve) AUTO_APPROVE=true ;;
    -h|--help) usage; exit 0 ;;
    -*) error "Unknown option: $arg"; usage; exit 1 ;;
    *) ENVIRONMENT_ARG="$arg" ;;
  esac
done

load_environment "$ENVIRONMENT_ARG"
guard_auto_approve

cd "$(dirname "$0")/.."

# Prints the change set as a colour-coded plan. Returns 0 when the plan deletes
# or replaces at least one resource, so the caller can show a red alert.
show_plan() {
  local stack="$1" change_set="$2" destructive=1
  local action resource type replacement

  echo
  echo "${BOLD}Planned changes for stack ${stack}:${RESET}"
  echo
  while IFS=$'\t' read -r action resource type replacement; do
    case "$action" in
      Add)
        echo "  ${GREEN}+ create   ${resource} (${type})${RESET}" ;;
      Remove)
        echo "  ${RED}- DELETE   ${resource} (${type})${RESET}"
        destructive=0 ;;
      Modify)
        if [[ "$replacement" == "True" ]]; then
          echo "  ${RED}-/+ REPLACE ${resource} (${type}) - the existing resource will be deleted${RESET}"
          destructive=0
        elif [[ "$replacement" == "Conditional" ]]; then
          echo "  ${YELLOW}~ update   ${resource} (${type}) - may require replacement${RESET}"
        else
          echo "  ${YELLOW}~ update   ${resource} (${type})${RESET}"
        fi ;;
      *)
        echo "  ${action} ${resource} (${type})" ;;
    esac
  done < <(aws cloudformation describe-change-set \
    --stack-name "$stack" \
    --change-set-name "$change_set" \
    --region "$REGION" \
    --query "Changes[].ResourceChange.[Action, LogicalResourceId, ResourceType, Replacement]" \
    --output text)
  echo
  return "$destructive"
}

# Plans and, after approval, applies one stack.
# Arguments: stack name, template file, "protected" flag, environment tag value,
# then optional "Key=Value" parameters.
deploy_stack() {
  local stack="$1" template="$2" protected="$3" environment_tag="$4"
  shift 4
  local parameters=()
  for pair in "$@"; do
    parameters+=("ParameterKey=${pair%%=*},ParameterValue=${pair#*=}")
  done

  local status change_set_type
  status=$(stack_status "$stack")
  case "$status" in
    DOES_NOT_EXIST|REVIEW_IN_PROGRESS) change_set_type="CREATE" ;;
    ROLLBACK_COMPLETE)
      error "Stack ${stack} is in ROLLBACK_COMPLETE after a failed creation and cannot be updated."
      error "Delete it with ./scripts/destroy.sh, then deploy again."
      exit 1 ;;
    *_IN_PROGRESS)
      error "Stack ${stack} is busy (${status}). Wait until it finishes and try again."
      exit 1 ;;
    *) change_set_type="UPDATE" ;;
  esac

  local change_set
  change_set="deploy-$(date +%Y%m%d-%H%M%S)"
  info "Planning ${stack} (${change_set_type})"

  local create_args=(
    --stack-name "$stack"
    --change-set-name "$change_set"
    --change-set-type "$change_set_type"
    --template-body "file://${template}"
    --capabilities CAPABILITY_IAM
    --tags "Key=Project,Value=${PROJECT_NAME}" "Key=Environment,Value=${environment_tag}"
    --region "$REGION"
  )
  if (( ${#parameters[@]} > 0 )); then
    create_args+=(--parameters "${parameters[@]}")
  fi
  aws cloudformation create-change-set "${create_args[@]}" > /dev/null

  if ! aws cloudformation wait change-set-create-complete \
      --stack-name "$stack" --change-set-name "$change_set" --region "$REGION" 2>/dev/null; then
    local reason
    reason=$(aws cloudformation describe-change-set \
      --stack-name "$stack" --change-set-name "$change_set" --region "$REGION" \
      --query "StatusReason" --output text)
    aws cloudformation delete-change-set \
      --stack-name "$stack" --change-set-name "$change_set" --region "$REGION"
    if [[ "$reason" == *"didn't contain changes"* || "$reason" == *"No updates are to be performed"* ]]; then
      success "No changes. Stack ${stack} is up to date."
      return 0
    fi
    error "Planning ${stack} failed: ${reason}"
    exit 1
  fi

  if show_plan "$stack" "$change_set"; then
    danger_banner \
      "WARNING: this plan DELETES or REPLACES resources in stack ${stack}." \
      "Data held by those resources (stream records, S3 objects, logs) may be lost." \
      "Review the red lines above before approving."
  fi

  local expected="yes"
  if [[ "$protected" == "true" ]]; then
    production_banner
    expected="$ENVIRONMENT"
  fi

  if ! confirm "Apply these changes to stack ${stack}?" "$expected"; then
    aws cloudformation delete-change-set \
      --stack-name "$stack" --change-set-name "$change_set" --region "$REGION"
    if [[ "$change_set_type" == "CREATE" ]]; then
      # A declined CREATE leaves an empty stack in REVIEW_IN_PROGRESS; remove it.
      aws cloudformation delete-stack --stack-name "$stack" --region "$REGION"
    fi
    warn "Cancelled. Nothing was changed in ${stack}."
    exit 1
  fi

  info "Applying ${stack}"
  aws cloudformation execute-change-set \
    --stack-name "$stack" --change-set-name "$change_set" --region "$REGION"

  local waiter="stack-update-complete"
  [[ "$change_set_type" == "CREATE" ]] && waiter="stack-create-complete"
  if ! aws cloudformation wait "$waiter" --stack-name "$stack" --region "$REGION"; then
    print_failed_events "$stack"
    exit 1
  fi
  success "Stack ${stack} is ready."
}

info "Environment: ${ENVIRONMENT} (protected: ${PROTECTED})"

deploy_stack "$BOOTSTRAP_STACK" infra/bootstrap.yaml false shared

ARTIFACTS_BUCKET=$(stack_output "$BOOTSTRAP_STACK" ArtifactsBucketName)
info "Packaging Lambda code into ${ARTIFACTS_BUCKET}"
aws cloudformation package \
  --template-file infra/stack.yaml \
  --s3-bucket "$ARTIFACTS_BUCKET" \
  --output-template-file infra/packaged-stack.yaml \
  --region "$REGION" > /dev/null

info "Building the API jar"
(cd api && ./mvnw -q -DskipTests package)
API_JAR=$(find api/target -maxdepth 1 -name '*.jar' ! -name '*-plain.jar' | head -n 1)
if [[ -z "$API_JAR" ]]; then
  error "No jar found in api/target after the build."
  exit 1
fi

API_JAR_KEY="api/${ENVIRONMENT}/kinesis-orders-api.jar"
info "Uploading ${API_JAR} to s3://${ARTIFACTS_BUCKET}/${API_JAR_KEY}"
aws s3 cp "$API_JAR" "s3://${ARTIFACTS_BUCKET}/${API_JAR_KEY}" --region "$REGION" --only-show-errors

# The API is reachable only from one address. API_ALLOWED_CIDR overrides the
# detected public IP, so the address never has to be stored in the repository.
if [[ -n "${API_ALLOWED_CIDR:-}" ]]; then
  ALLOWED_CIDR="$API_ALLOWED_CIDR"
else
  ALLOWED_CIDR="$(curl -sf https://checkip.amazonaws.com | tr -d '[:space:]')/32"
fi
info "API access allowed from ${ALLOWED_CIDR}"

# while-read instead of mapfile: macOS ships bash 3.2, which has no mapfile.
MAIN_PARAMETERS=()
while IFS= read -r parameter; do
  MAIN_PARAMETERS+=("$parameter")
done < <(environment_parameters)
MAIN_PARAMETERS+=("ArtifactsBucketName=${ARTIFACTS_BUCKET}" "ApiAllowedCidr=${ALLOWED_CIDR}")

MAIN_STACK_EXISTED=false
[[ "$(stack_status "$MAIN_STACK")" =~ _COMPLETE$ ]] && MAIN_STACK_EXISTED=true

deploy_stack "$MAIN_STACK" infra/packaged-stack.yaml "$PROTECTED" "$ENVIRONMENT" "${MAIN_PARAMETERS[@]}"

# User data runs only on the first boot, so an existing instance does not pick up the
# new jar by itself. SSM Run Command restarts the service (which downloads the jar
# before every start) and waits for the health check. No SSH, no open port 22.
# A freshly created instance already runs the uploaded jar, so it is skipped.
if [[ "$MAIN_STACK_EXISTED" == "true" ]]; then
  INSTANCE_ID=$(stack_output "$MAIN_STACK" ApiInstanceId)
  info "Restarting the API on ${INSTANCE_ID} to load the new jar"
  # shellcheck disable=SC2016  # $(seq ...) must run on the instance, not locally
  COMMAND_ID=$(aws ssm send-command \
    --instance-ids "$INSTANCE_ID" \
    --document-name AWS-RunShellScript \
    --comment "Restart kinesis-orders-api with the new jar" \
    --parameters 'commands=["systemctl restart kinesis-orders-api","for attempt in $(seq 1 18); do curl -sf http://localhost:8080/actuator/health && exit 0; sleep 5; done; exit 1"]' \
    --region "$REGION" \
    --query "Command.CommandId" \
    --output text)

  if aws ssm wait command-executed --command-id "$COMMAND_ID" --instance-id "$INSTANCE_ID" --region "$REGION"; then
    success "API restarted and healthy."
  else
    error "API restart failed. Output of the command on the instance:"
    aws ssm get-command-invocation \
      --command-id "$COMMAND_ID" --instance-id "$INSTANCE_ID" --region "$REGION" \
      --query "[StandardOutputContent, StandardErrorContent]" --output text >&2 || true
    exit 1
  fi
fi

aws cloudformation describe-stacks \
  --stack-name "$MAIN_STACK" \
  --region "$REGION" \
  --query "Stacks[0].Outputs" \
  --output table