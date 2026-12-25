#!/usr/bin/env bash
# Creates the two secrets in SSM Parameter Store if they are absent. Never prints a value.
set -euo pipefail
# shellcheck source=scripts/aws-common.sh
source "$(dirname "$0")/aws-common.sh"
require_login

for name in /firstcert/db_password /firstcert/admin_token; do
  # Without --with-decryption the value stays encrypted, and it is discarded anyway.
  if out=$(aws ssm get-parameter --name "$name" --query Parameter.Type --output text 2>&1); then
    echo "$name: exists ($out)"
  elif [[ $out == *ParameterNotFound* ]]; then
    # The value goes through a pipe only: no variable, no argument list, no file.
    openssl rand -hex 32 | tr -d '\n' |
      aws ssm put-parameter --name "$name" --type SecureString --tags Key=app,Value=firstcert \
        --value file:///dev/stdin >/dev/null
    echo "$name: created"
  else
    die "$out"
  fi
done
