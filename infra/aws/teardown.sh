#!/usr/bin/env bash
# U0 재측정 인프라 정리 (ADR 0015-6): 태그 Project=staygate-u0 인스턴스 terminate → 보안 그룹·키 페어 삭제 → 남은 리소스 0 확인.
# 결과를 먼저 가져온다: infra/aws/run.sh fetch
# 사용법: infra/aws/teardown.sh
. "$(dirname "$0")/common.sh"

ids="$(aws ec2 describe-instances --filters "Name=tag:Project,Values=$project_tag" "Name=instance-state-name,Values=pending,running,stopping,stopped" \
    --query 'Reservations[].Instances[].InstanceId' --output text)"
if [ -n "$ids" ]; then
    log "terminate: $ids"
    aws ec2 terminate-instances --instance-ids $ids > /dev/null
    aws ec2 wait instance-terminated --instance-ids $ids
fi

# 보안 그룹은 인스턴스의 네트워크 인터페이스가 풀린 뒤에 지워진다
for sg in $(aws ec2 describe-security-groups --filters "Name=tag:Project,Values=$project_tag" --query 'SecurityGroups[].GroupId' --output text); do
    for _ in $(seq 1 30); do
        aws ec2 delete-security-group --group-id "$sg" 2>/dev/null && { log "보안 그룹 삭제 $sg"; break; }
        sleep 5
    done
done

if aws ec2 describe-key-pairs --key-names "$key_name" > /dev/null 2>&1; then
    aws ec2 delete-key-pair --key-name "$key_name" > /dev/null
    log "키 페어 삭제 $key_name"
fi
rm -f "$key_file" "$state_file"

# 남은 것 확인: 실행 중·중지 인스턴스, 볼륨, 보안 그룹, 키 페어, 탄력적 IP가 모두 0이어야 한다
left_instances="$(aws ec2 describe-instances --filters "Name=tag:Project,Values=$project_tag" "Name=instance-state-name,Values=pending,running,stopping,stopped" --query 'length(Reservations[].Instances[])' --output text)"
left_volumes="$(aws ec2 describe-volumes --filters "Name=tag:Project,Values=$project_tag" --query 'length(Volumes)' --output text)"
left_sgs="$(aws ec2 describe-security-groups --filters "Name=tag:Project,Values=$project_tag" --query 'length(SecurityGroups)' --output text)"
left_keys="$(aws ec2 describe-key-pairs --filters "Name=tag:Project,Values=$project_tag" --query 'length(KeyPairs)' --output text)"
left_eips="$(aws ec2 describe-addresses --query 'length(Addresses)' --output text)"
log "남은 리소스: 인스턴스 $left_instances, 볼륨 $left_volumes, 보안 그룹 $left_sgs, 키 페어 $left_keys, 탄력적 IP(계정 전체) $left_eips"
[ "$left_instances" = 0 ] && [ "$left_volumes" = 0 ] && [ "$left_sgs" = 0 ] && [ "$left_keys" = 0 ] && [ "$left_eips" = 0 ] \
    || die "남은 리소스가 있습니다. 콘솔에서 확인하세요"
log "정리 완료"
