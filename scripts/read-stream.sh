#!/usr/bin/env bash
# Reads every record currently stored in one Kinesis shard and prints the decoded payloads.
#
# A single GetRecords call may return only part of the shard (or even nothing),
# so the script keeps following NextShardIterator until MillisBehindLatest is 0,
# which means it has caught up with the newest record.
#
# Usage: ./scripts/read-stream.sh <environment> [shard-id]
# Requires: aws CLI v2, jq
set -euo pipefail

# shellcheck source=lib/common.sh
source "$(dirname "$0")/lib/common.sh"

load_environment "${1:-}"
STREAM_NAME="${PROJECT_NAME}-${ENVIRONMENT}-stream"
SHARD_ID="${2:-shardId-000000000000}"

iterator=$(aws kinesis get-shard-iterator \
  --stream-name "$STREAM_NAME" \
  --shard-id "$SHARD_ID" \
  --shard-iterator-type TRIM_HORIZON \
  --region "$REGION" \
  --query 'ShardIterator' \
  --output text)

while true; do
  response=$(aws kinesis get-records --shard-iterator "$iterator" --region "$REGION" --output json)

  echo "$response" | jq -r '.Records[].Data' | while read -r record; do
    echo "$record" | base64 -d
    echo
  done

  millis_behind=$(echo "$response" | jq -r '.MillisBehindLatest')
  iterator=$(echo "$response" | jq -r '.NextShardIterator')

  if [[ "$millis_behind" == "0" || "$iterator" == "null" ]]; then
    break
  fi

  # A shard allows 5 GetRecords calls per second.
  sleep 0.2
done