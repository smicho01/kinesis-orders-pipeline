#!/usr/bin/env bash
# Removes the project infrastructure, Terraform style: shows everything that will be
# deleted in a red alert and continues only after you type "yes".
#
# Default: empties the data bucket and deletes the main stack (stream, Lambda,
# Firehose, data bucket, roles, log group). The bootstrap stack is kept.
# --all: also empties and deletes the bootstrap stack with the artifacts bucket.
#
# Usage:
#   ./scripts/destroy.sh
#   ./scripts/destroy.sh --all
#   ./scripts/destroy.sh --auto-approve     # no questions, for CI
set -euo pipefail

source "$(dirname "$0")/lib/common.sh"

AUTO_APPROVE=false
DESTROY_ALL=false
for arg in "$@"; do
  case "$arg" in
    --all) DESTROY_ALL=true ;;
    --auto-approve) AUTO_APPROVE=true ;;
    *) error "Unknown argument: $arg"; exit 1 ;;
  esac
done

STACKS=("$MAIN_STACK")
[[ "$DESTROY_ALL" == "true" ]] && STACKS+=("$BOOTSTRAP_STACK")

EXISTING_STACKS=()
for stack in "${STACKS[@]}"; do
  if [[ "$(stack_status "$stack")" != "DOES_NOT_EXIST" ]]; then
    EXISTING_STACKS+=("$stack")
  else
    warn "Stack ${stack} does not exist, skipping."
  fi
done

if (( ${#EXISTING_STACKS[@]} == 0 )); then
  success "Nothing to destroy."
  exit 0
fi

bucket_object_count() {
  aws s3 ls "s3://$1" --recursive --summarize --region "$REGION" 2>/dev/null \
    | awk '/Total Objects:/ {print $3}'
}

bucket_output_key() {
  if [[ "$1" == "$MAIN_STACK" ]]; then echo "DataBucketName"; else echo "ArtifactsBucketName"; fi
}

echo
echo "${BOLD}The following resources will be PERMANENTLY DELETED:${RESET}"
for stack in "${EXISTING_STACKS[@]}"; do
  echo
  echo "${RED}Stack ${stack}:${RESET}"
  aws cloudformation list-stack-resources \
    --stack-name "$stack" \
    --region "$REGION" \
    --query "StackResourceSummaries[].[LogicalResourceId, ResourceType, PhysicalResourceId]" \
    --output text | while IFS=$'\t' read -r logical type physical; do
      echo "  ${RED}- ${logical} (${type}) ${physical}${RESET}"
    done
  bucket=$(stack_output "$stack" "$(bucket_output_key "$stack")")
  if [[ -n "$bucket" && "$bucket" != "None" ]]; then
    echo "  ${RED}- all $(bucket_object_count "$bucket") objects in s3://${bucket}${RESET}"
  fi
done

danger_banner \
  "DESTROY: ${#EXISTING_STACKS[@]} stack(s) and all their data will be deleted." \
  "Stream records, S3 objects and logs cannot be recovered." \
  "There is no undo."

if ! confirm "Do you really want to destroy these resources?"; then
  warn "Cancelled. Nothing was deleted."
  exit 1
fi

for stack in "${EXISTING_STACKS[@]}"; do
  bucket=$(stack_output "$stack" "$(bucket_output_key "$stack")")
  if [[ -n "$bucket" && "$bucket" != "None" ]]; then
    info "Emptying s3://${bucket}"
    aws s3 rm "s3://${bucket}" --recursive --region "$REGION" > /dev/null
  fi
  info "Deleting stack ${stack}"
  aws cloudformation delete-stack --stack-name "$stack" --region "$REGION"
  if ! aws cloudformation wait stack-delete-complete --stack-name "$stack" --region "$REGION"; then
    print_failed_events "$stack"
    exit 1
  fi
  success "Stack ${stack} deleted."
done

success "Destroy complete."