#!/usr/bin/env bash
# Deletes the stack, with the control instance and its database. The bucket is kept.
set -euo pipefail
# shellcheck source=scripts/aws-common.sh
source "$(dirname "$0")/aws-common.sh"
require_login

if [[ $(stack_status) == NONE ]]; then
  echo "There is no stack $STACK."
  exit 0
fi
require_own_stack
aws cloudformation delete-stack --stack-name "$STACK"
aws cloudformation wait stack-delete-complete --stack-name "$STACK"
echo "Stack deleted. The S3 bucket and the SSM secrets are kept."
