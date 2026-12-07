#!/usr/bin/env bash
# Shared helpers for deploy.sh, destroy.sh and read-stream.sh: environment map,
# colours, Terraform-style confirmation and small CloudFormation queries.
# Sourced, never executed directly.

# shellcheck disable=SC2034  # constants used by the scripts that source this file
PROJECT_NAME="kinesis-orders-pipeline"
REGION="${AWS_REGION:-eu-west-2}"
# shellcheck disable=SC2034
BOOTSTRAP_STACK="${PROJECT_NAME}-bootstrap"
ENVIRONMENTS_FILE="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)/infra/environments.json"

# Colours only when writing to a terminal, so logs and CI output stay clean.
if [[ -t 1 ]]; then
  RED=$'\033[1;31m'
  GREEN=$'\033[1;32m'
  YELLOW=$'\033[1;33m'
  BLUE=$'\033[1;34m'
  BOLD=$'\033[1m'
  RESET=$'\033[0m'
else
  RED="" GREEN="" YELLOW="" BLUE="" BOLD="" RESET=""
fi

info()    { echo "${BLUE}==>${RESET} ${BOLD}$*${RESET}"; }
success() { echo "${GREEN}$*${RESET}"; }
warn()    { echo "${YELLOW}$*${RESET}"; }
error()   { echo "${RED}$*${RESET}" >&2; }

danger_banner() {
  local line="!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!"
  echo
  echo "${RED}${line}${RESET}"
  for message in "$@"; do
    echo "${RED}!!  ${message}${RESET}"
  done
  echo "${RED}${line}${RESET}"
  echo
}

# Environment names defined in infra/environments.json, one per line.
environment_names() {
  jq -r 'keys[]' "$ENVIRONMENTS_FILE"
}

# Validates the environment and sets ENVIRONMENT, MAIN_STACK and PROTECTED.
# Protected environments (production) require typing their name to approve
# and cannot be changed with --auto-approve.
load_environment() {
  local name="${1:-}"
  if [[ -z "$name" ]] || ! jq -e --arg env "$name" 'has($env)' "$ENVIRONMENTS_FILE" > /dev/null; then
    error "Unknown or missing environment: '${name}'."
    error "Available environments: $(environment_names | paste -sd ',' - | sed 's/,/, /g')"
    exit 1
  fi
  ENVIRONMENT="$name"
  MAIN_STACK="${PROJECT_NAME}-${ENVIRONMENT}"
  PROTECTED=$(jq -r --arg env "$ENVIRONMENT" '.[$env].protected // false' "$ENVIRONMENTS_FILE")
}

# CloudFormation parameters of the environment as Key=Value lines, plus Environment itself.
environment_parameters() {
  echo "Environment=${ENVIRONMENT}"
  jq -r --arg env "$ENVIRONMENT" '.[$env].parameters // {} | to_entries[] | "\(.key)=\(.value)"' "$ENVIRONMENTS_FILE"
}

production_banner() {
  danger_banner \
    "PRODUCTION: environment '${ENVIRONMENT}' is protected." \
    "Changes affect live resources and data." \
    "To approve, type the environment name '${ENVIRONMENT}' instead of 'yes'."
}

# Refuses --auto-approve for protected environments.
guard_auto_approve() {
  if [[ "${AUTO_APPROVE:-false}" == "true" && "${PROTECTED:-false}" == "true" ]]; then
    error "--auto-approve is not allowed for protected environment '${ENVIRONMENT}'."
    exit 1
  fi
}

# Asks for explicit approval like `terraform apply`. The expected answer is "yes",
# or the environment name for protected environments. AUTO_APPROVE=true skips the question.
confirm() {
  local question="$1" expected="${2:-yes}"
  if [[ "${AUTO_APPROVE:-false}" == "true" ]]; then
    warn "Auto-approved (--auto-approve)."
    return 0
  fi
  echo "${BOLD}${question}${RESET}"
  echo "  Only '${expected}' will be accepted to approve."
  echo
  local answer
  read -r -p "  Enter a value: " answer
  echo
  [[ "$answer" == "$expected" ]]
}

stack_status() {
  aws cloudformation describe-stacks \
    --stack-name "$1" \
    --region "$REGION" \
    --query "Stacks[0].StackStatus" \
    --output text 2>/dev/null || echo "DOES_NOT_EXIST"
}

stack_output() {
  aws cloudformation describe-stacks \
    --stack-name "$1" \
    --region "$REGION" \
    --query "Stacks[0].Outputs[?OutputKey=='$2'].OutputValue" \
    --output text 2>/dev/null || true
}

print_failed_events() {
  error "Recent failures for stack $1:"
  aws cloudformation describe-stack-events \
    --stack-name "$1" \
    --region "$REGION" \
    --query "StackEvents[?contains(ResourceStatus, 'FAILED')].[LogicalResourceId, ResourceStatus, ResourceStatusReason]" \
    --output table >&2 || true
}