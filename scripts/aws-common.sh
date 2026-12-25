# shellcheck shell=bash
# Shared by the aws-*.sh scripts; source it, do not run it.
# The account may hold other projects: act only on resources tagged app=firstcert.

# Always this profile; credentials from the environment would take precedence over it.
unset AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN
export AWS_PROFILE=firstcert
export AWS_REGION=us-east-1 AWS_DEFAULT_REGION=us-east-1
export AWS_PAGER=""

STACK=firstcert

die() {
  echo "$*" >&2
  exit 1
}

require_login() {
  aws sts get-caller-identity >/dev/null 2>&1 ||
    die "No valid AWS session for profile firstcert. Run: aws login --profile firstcert"
}

# Prints the stack's status, or NONE. Any other error stops the script.
stack_status() {
  local out
  if out=$(aws cloudformation describe-stacks --stack-name "$STACK" \
    --query 'Stacks[0].StackStatus' --output text 2>&1); then
    echo "$out"
  elif [[ $out == *"does not exist"* ]]; then
    echo NONE
  else
    die "$out"
  fi
}

# Stops unless the stack of our name carries our tag.
require_own_stack() {
  local tag
  tag=$(aws cloudformation describe-stacks --stack-name "$STACK" \
    --query "Stacks[0].Tags[?Key=='app'].Value | [0]" --output text)
  [[ $tag == firstcert ]] || die "Stack $STACK is not tagged app=firstcert; not touching it."
}

stack_output() {
  aws cloudformation describe-stacks --stack-name "$STACK" \
    --query "Stacks[0].Outputs[?OutputKey=='$1'].OutputValue | [0]" --output text
}

instance_field() {
  aws ec2 describe-instances --instance-ids "$1" \
    --query "Reservations[0].Instances[0].$2" --output text
}

# run_on_instance <instance id> <timeout seconds> <shell command>
# Runs the command as root through SSM, prints its output, returns 1 if it failed.
# The command must not contain a secret: SSM keeps it in its history.
run_on_instance() {
  local instance=$1 limit=$2 command=$3 params id status
  params=$(jq -nc --arg c "$command" --arg t "$limit" '{commands: [$c], executionTimeout: [$t]}')
  id=$(aws ssm send-command --document-name AWS-RunShellScript --instance-ids "$instance" \
    --comment firstcert --parameters "$params" --query Command.CommandId --output text)
  while true; do
    sleep 5
    # Right after send-command the invocation may not exist yet.
    status=$(aws ssm get-command-invocation --command-id "$id" --instance-id "$instance" \
      --query Status --output text 2>/dev/null || echo Pending)
    case $status in
      Pending | InProgress | Delayed) ;;
      *) break ;;
    esac
  done
  aws ssm get-command-invocation --command-id "$id" --instance-id "$instance" \
    --query StandardOutputContent --output text
  aws ssm get-command-invocation --command-id "$id" --instance-id "$instance" \
    --query StandardErrorContent --output text >&2
  [[ $status == Success ]] || {
    echo "Command ended with status $status" >&2
    return 1
  }
}

wait_for_ssm() {
  for _ in {1..60}; do
    [[ $(aws ssm describe-instance-information \
      --filters "Key=InstanceIds,Values=$1" \
      --query 'InstanceInformationList[0].PingStatus' --output text) == Online ]] && return 0
    sleep 5
  done
  die "The instance did not register with SSM in 5 minutes."
}
