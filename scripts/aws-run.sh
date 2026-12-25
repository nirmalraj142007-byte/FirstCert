#!/usr/bin/env bash
# aws-run.sh "<firstcert args>": runs one firstcert command in a one-off container on the control
# instance and prints its output. Of the log on stderr, the last lines are shown.
set -euo pipefail
# shellcheck source=scripts/aws-common.sh
source "$(dirname "$0")/aws-common.sh"
require_login

[[ $# -eq 1 && -n $1 ]] || die 'usage: aws-run.sh "<firstcert args>"'
# The arguments become part of a root shell command; allow nothing the shell reads as more.
[[ $1 =~ ^[A-Za-z0-9\ ._:/=,-]+$ ]] || die "Only letters, digits, spaces and ._:/=,- are allowed."

[[ $(stack_status) != NONE ]] || die "There is no stack $STACK."
require_own_stack
instance=$(stack_output InstanceId)
[[ $(instance_field "$instance" State.Name) == running ]] ||
  die "The control instance is not running; run make aws-up."
wait_for_ssm "$instance"

# SSM keeps only the first 8,000 characters of stderr, so send the end of the log.
run_on_instance "$instance" 14400 \
  "/usr/local/bin/firstcert-run $1 2>/run/firstcert-run.log; rc=\$?; tail -n 15 /run/firstcert-run.log | cut -c 1-500 >&2; exit \$rc"
