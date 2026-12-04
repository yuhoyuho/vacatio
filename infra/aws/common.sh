#!/usr/bin/env bash
# U0 다중 인스턴스 재측정 (ADR 0015) 공통 설정. provision·deploy·run·teardown이 source한다.
# 리소스는 모두 태그 Project=staygate-u0로 찾는다. 상태(인스턴스 ID·IP)는 build/aws/hosts.env에 둔다 (git 제외).
set -euo pipefail

aws_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
export AWS_REGION="${AWS_REGION:-ap-southeast-2}" # 계정 SCP가 시드니만 허용한다 (ADR 0015 맥락)
az="${AZ:-ap-southeast-2a}"
project_tag="staygate-u0"
key_name="staygate-exp"
key_file="$HOME/.ssh/staygate-exp.pem"
sg_name="staygate-u0"
state_dir="$aws_root/build/aws"
state_file="$state_dir/hosts.env"
ssh_user="ec2-user"
remote_root="/home/ec2-user/vacatio" # 모든 호스트에서 jar·스크립트가 같은 경로에 있어야 한다 (experiment-phase2.sh REMOTE=1)
roles=(data core sim driver)

instance_type() {
    case "$1" in
        data | core) echo "m7i-flex.large" ;;
        sim | driver) echo "c7i-flex.large" ;;
    esac
}

log() { echo "[$(date +%H:%M:%S)] $*"; }
die() { echo "[$(date +%H:%M:%S)] FAIL: $*" >&2; exit 1; }

ssh_opts=(-i "$key_file" -o StrictHostKeyChecking=accept-new -o BatchMode=yes -o ConnectTimeout=10 -o ServerAliveInterval=30)
rsh() { local host="$1"; shift; ssh "${ssh_opts[@]}" "$ssh_user@$host" "$@"; }

load_state() {
    [ -f "$state_file" ] || die "상태 파일이 없습니다 ($state_file). infra/aws/provision.sh를 먼저 실행하세요"
    # shellcheck disable=SC1090
    . "$state_file"
}
