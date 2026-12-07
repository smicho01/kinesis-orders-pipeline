#!/usr/bin/env bash
# Shared helpers for deploy.sh and destroy.sh: colours, Terraform-style confirmation
# and small CloudFormation queries. Sourced, never executed directly.

# shellcheck disable=SC2034  # constants used by the scripts that source this file
PROJECT_NAME="kinesis-orders-pipeline"
REGION="${AWS_REGION:-eu-west-2}"
# shellcheck disable=SC2034
BOOTSTRAP_STACK="${PROJECT_NAME}-bootstrap"
# shellcheck disable=SC2034
MAIN_STACK="${PROJECT_NAME}"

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

# Asks for explicit approval like `terraform apply`: only the exact word "yes" continues.
# AUTO_APPROVE=true (set by --auto-approve) skips the question, for CI use.
confirm() {
  local question="$1"
  if [[ "${AUTO_APPROVE:-false}" == "true" ]]; then
    warn "Auto-approved (--auto-approve)."
    return 0
  fi
  echo "${BOLD}${question}${RESET}"
  echo "  Only 'yes' will be accepted to approve."
  echo
  local answer
  read -r -p "  Enter a value: " answer
  echo
  [[ "$answer" == "yes" ]]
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