#!/usr/bin/env bash
# Creates or updates the stack, starts the control instance and waits until the API is ready.
# AUTO_SHUTDOWN_MINUTES sets how long after a boot the instance stops itself (default 180).
set -euo pipefail
# shellcheck source=scripts/aws-common.sh
source "$(dirname "$0")/aws-common.sh"
cd "$(dirname "$0")/.."
require_login

# A guard for the database on the instance's disk: no update may replace or delete it.
stack_policy='{
  "Statement": [
    {"Effect": "Allow", "Principal": "*", "Action": "Update:*", "Resource": "*"},
    {"Effect": "Deny", "Principal": "*", "Action": ["Update:Replace", "Update:Delete"],
     "Resource": "LogicalResourceId/ControlInstance"}
  ]}'

image=ghcr.io/nirmalraj142007-byte/firstcert
digest=$(docker buildx imagetools inspect "$image:main" --format '{{.Manifest.Digest}}')
[[ $digest == sha256:* ]] || die "Cannot resolve the digest of $image:main"

# Both this address and the instance's change, so both are looked up every time.
ip=$(curl -fsS --max-time 10 https://checkip.amazonaws.com | tr -d '[:space:]')
[[ $ip =~ ^([0-9]{1,3}\.){3}[0-9]{1,3}$ ]] || die "Cannot find this machine's public IPv4 address"

for name in /firstcert/db_password /firstcert/admin_token; do
  aws ssm get-parameter --name "$name" --query Parameter.Type --output text >/dev/null ||
    die "$name is missing; run make aws-secrets"
done

status=$(stack_status)
params=("ImageDigest=$digest" "AllowedCidr=$ip/32")
if [[ -n ${AUTO_SHUTDOWN_MINUTES:-} ]]; then
  params+=("AutoShutdownMinutes=$AUTO_SHUTDOWN_MINUTES")
fi
was_running=no

case $status in
  NONE)
    subnet=$(aws ec2 describe-subnets \
      --filters Name=default-for-az,Values=true Name=availability-zone,Values=us-east-1a \
      --query 'Subnets[0].SubnetId' --output text)
    [[ $subnet == subnet-* ]] || die "No default subnet in us-east-1a"
    # Resolved once: later updates keep the deployed value and never replace the instance.
    ami=$(aws ssm get-parameter \
      --name /aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-arm64 \
      --query Parameter.Value --output text)
    account=$(aws sts get-caller-identity --query Account --output text)
    bucket="firstcert-$account-us-east-1"
    create_bucket=yes
    if aws s3api head-bucket --bucket "$bucket" --expected-bucket-owner "$account" 2>/dev/null; then
      tag=$(aws s3api get-bucket-tagging --bucket "$bucket" \
        --query "TagSet[?Key=='app'].Value | [0]" --output text)
      [[ $tag == firstcert ]] || die "The bucket exists and is not tagged app=firstcert"
      create_bucket=no
      echo "Using the bucket kept from an earlier stack."
    fi
    params+=("SubnetId=$subnet" "AmiId=$ami" "CreateBucket=$create_bucket")
    ;;
  ROLLBACK_COMPLETE | REVIEW_IN_PROGRESS)
    die "The stack's creation failed ($status). Run make aws-down, then make aws-up."
    ;;
  *_IN_PROGRESS)
    die "The stack is busy ($status); try again later."
    ;;
  *)
    require_own_stack
    aws cloudformation set-stack-policy --stack-name "$STACK" --stack-policy-body "$stack_policy"
    instance=$(stack_output InstanceId)
    state=$(instance_field "$instance" State.Name)
    [[ $state == running ]] && was_running=yes
    if [[ $state == stopping ]]; then
      aws ec2 wait instance-stopped --instance-ids "$instance"
    fi
    ;;
esac

echo "Deploying stack $STACK (image $digest)"
if [[ $status == NONE ]]; then
  # create-stack, unlike deploy, attaches the policy in the same call as the creation.
  create_params=()
  for p in "${params[@]}"; do
    create_params+=("ParameterKey=${p%%=*},ParameterValue=${p#*=}")
  done
  aws cloudformation create-stack --stack-name "$STACK" \
    --template-body file://infra/firstcert.yaml --capabilities CAPABILITY_IAM \
    --tags Key=app,Value=firstcert --stack-policy-body "$stack_policy" \
    --parameters "${create_params[@]}" >/dev/null
  aws cloudformation wait stack-create-complete --stack-name "$STACK" ||
    die "Creating the stack failed; see its events in CloudFormation."
else
  aws cloudformation deploy --stack-name "$STACK" --template-file infra/firstcert.yaml \
    --capabilities CAPABILITY_IAM --tags app=firstcert --no-fail-on-empty-changeset \
    --parameter-overrides "${params[@]}"
fi

instance=$(stack_output InstanceId)
state=$(instance_field "$instance" State.Name)
case $state in
  stopped)
    echo "Starting the control instance"
    aws ec2 start-instances --instance-ids "$instance" >/dev/null
    ;;
  stopping)
    aws ec2 wait instance-stopped --instance-ids "$instance"
    aws ec2 start-instances --instance-ids "$instance" >/dev/null
    ;;
esac
aws ec2 wait instance-running --instance-ids "$instance"

# A boot picks up the image by itself; an instance that was already up is told to.
if [[ $was_running == yes ]]; then
  echo "Restarting the containers on the running instance"
  wait_for_ssm "$instance"
  run_on_instance "$instance" 900 /var/lib/cloud/scripts/per-boot/firstcert.sh
fi

public_ip=$(instance_field "$instance" PublicIpAddress)
echo "Waiting for http://$public_ip:8080/healthz (a first boot takes a few minutes)"
for _ in {1..120}; do
  if curl -fsS --max-time 5 "http://$public_ip:8080/healthz" >/dev/null 2>&1; then
    echo "Up: http://$public_ip:8080/alerts"
    exit 0
  fi
  sleep 5
done
die "No answer after 10 minutes. Look at /var/log/cloud-init-output.log on the instance (SSM Session Manager)."
