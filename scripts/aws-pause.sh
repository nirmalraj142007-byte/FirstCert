#!/usr/bin/env bash
# Sets WorkerCount=0 and stops the control instance. The database stays on its disk.
set -euo pipefail
# shellcheck source=scripts/aws-common.sh
source "$(dirname "$0")/aws-common.sh"
cd "$(dirname "$0")/.."
require_login

[[ $(stack_status) != NONE ]] || die "There is no stack $STACK."
require_own_stack

workers=$(aws cloudformation describe-stacks --stack-name "$STACK" \
  --query "Stacks[0].Parameters[?ParameterKey=='WorkerCount'].ParameterValue | [0]" --output text)
if [[ $workers != 0 ]]; then
  # Parameters that are not named keep their deployed values.
  aws cloudformation deploy --stack-name "$STACK" --template-file infra/firstcert.yaml \
    --capabilities CAPABILITY_IAM --tags app=firstcert --no-fail-on-empty-changeset \
    --parameter-overrides WorkerCount=0
fi

instance=$(stack_output InstanceId)
aws ec2 stop-instances --instance-ids "$instance" >/dev/null
aws ec2 wait instance-stopped --instance-ids "$instance"
echo "The control instance is stopped."
