#!/usr/bin/env bash
# U0 재측정 인프라 생성 (ADR 0015): 키 페어 → 보안 그룹 → EC2 4대(data·core·sim·driver, 같은 가용 영역) → 상태 파일.
# 비용이 생기는 작업이다. 끝나면 반드시 infra/aws/teardown.sh로 지운다 (stop이 아니라 terminate).
# 사용법: infra/aws/provision.sh   (AWS CLI 자격 증명과 기본 리전이 설정돼 있어야 한다)
. "$(dirname "$0")/common.sh"

mkdir -p "$state_dir"
[ ! -f "$state_file" ] || die "이미 상태 파일이 있습니다 ($state_file). 기존 인프라를 teardown.sh로 지운 뒤 다시 실행하세요"
[ -z "$(aws ec2 describe-instances --filters "Name=tag:Project,Values=$project_tag" "Name=instance-state-name,Values=pending,running,stopping,stopped" --query 'Reservations[].Instances[].InstanceId' --output text)" ] \
    || die "태그 Project=$project_tag 인스턴스가 이미 있습니다. teardown.sh로 지운 뒤 다시 실행하세요"

my_ip="$(curl -fsS https://checkip.amazonaws.com | tr -d '[:space:]')"
log "운영자 공인 IP $my_ip (SSH 허용 대상), 리전 $AWS_REGION, 가용 영역 $az"

# 1. 키 페어 (개인 키는 로컬 ~/.ssh에만, 저장소에 두지 않는다)
if [ ! -f "$key_file" ]; then
    mkdir -p "$(dirname "$key_file")" && chmod 700 "$(dirname "$key_file")"
    aws ec2 create-key-pair --key-name "$key_name" --key-type ed25519 \
        --tag-specifications "ResourceType=key-pair,Tags=[{Key=Project,Value=$project_tag}]" \
        --query KeyMaterial --output text > "$key_file"
    chmod 600 "$key_file"
    log "키 페어 $key_name → $key_file"
fi

# 2. 보안 그룹: SSH는 운영자 IP만, 그 밖은 같은 그룹 안에서만 (Mongo·Redis·앱은 인증 없는 실험 구성)
vpc_id="$(aws ec2 describe-vpcs --filters Name=is-default,Values=true --query 'Vpcs[0].VpcId' --output text)"
subnet_id="$(aws ec2 describe-subnets --filters "Name=vpc-id,Values=$vpc_id" "Name=availability-zone,Values=$az" "Name=default-for-az,Values=true" --query 'Subnets[0].SubnetId' --output text)"
[ "$subnet_id" != "None" ] || die "$az 기본 서브넷이 없습니다"
sg_id="$(aws ec2 create-security-group --group-name "$sg_name" --description "StayGate U0 remeasure (ADR 0015)" --vpc-id "$vpc_id" \
    --tag-specifications "ResourceType=security-group,Tags=[{Key=Project,Value=$project_tag}]" --query GroupId --output text)"
aws ec2 authorize-security-group-ingress --group-id "$sg_id" --protocol tcp --port 22 --cidr "$my_ip/32" > /dev/null
aws ec2 authorize-security-group-ingress --group-id "$sg_id" --ip-permissions "IpProtocol=-1,UserIdGroupPairs=[{GroupId=$sg_id}]" > /dev/null
log "보안 그룹 $sg_id (VPC $vpc_id, 서브넷 $subnet_id)"

# 3. AMI: Amazon Linux 2023 최신 (x86_64)
ami_id="$(aws ec2 describe-images --owners amazon --filters 'Name=name,Values=al2023-ami-2023.*-kernel-6.1-x86_64' 'Name=state,Values=available' \
    --query 'sort_by(Images, &CreationDate)[-1].ImageId' --output text)"
log "AMI $ami_id"

# 4. 역할별 user-data: Docker·JDK 21 공통, data는 Mongo(rs0, 사설 IP advertise)·Redis
user_data() {
    cat <<'EOF'
#!/bin/bash
set -euxo pipefail
dnf install -y docker java-21-amazon-corretto-headless rsync
systemctl enable --now docker
usermod -aG docker ec2-user
EOF
    if [ "$1" = data ]; then
        cat <<'EOF'
token=$(curl -sX PUT http://169.254.169.254/latest/api/token -H 'X-aws-ec2-metadata-token-ttl-seconds: 300')
ip=$(curl -s -H "X-aws-ec2-metadata-token: $token" http://169.254.169.254/latest/meta-data/local-ipv4)
# 로컬 compose와 같은 이미지·옵션. 멤버 주소는 사설 IP (localhost면 다른 호스트가 replica set 탐색 뒤 접속하지 못한다, ADR 0015-2)
docker run -d --name mongo --restart unless-stopped -p 27017:27017 mongo:7.0.45 --replSet rs0 --bind_ip_all --port 27017
until docker exec mongo mongosh --quiet --eval 'db.runCommand({ping: 1})' >/dev/null 2>&1; do sleep 2; done
docker exec mongo mongosh --quiet --eval "rs.initiate({_id: 'rs0', members: [{_id: 0, host: '$ip:27017'}]})"
until docker exec mongo mongosh --quiet --eval 'quit(db.hello().isWritablePrimary ? 0 : 1)'; do sleep 2; done
docker run -d --name redis --restart unless-stopped -p 6379:6379 redis:8.8.4
EOF
    fi
    if [ "$1" = driver ]; then
        cat <<'EOF'
docker pull grafana/k6:0.54.0
docker pull mongo:7.0.45
EOF
    fi
    echo 'touch /var/tmp/staygate-ready'
}

: > "$state_file"
for role in "${roles[@]}"; do
    id="$(aws ec2 run-instances --image-id "$ami_id" --instance-type "$(instance_type "$role")" --key-name "$key_name" \
        --subnet-id "$subnet_id" --security-group-ids "$sg_id" --count 1 \
        --metadata-options HttpTokens=required,HttpEndpoint=enabled \
        --block-device-mappings 'DeviceName=/dev/xvda,Ebs={VolumeSize=20,VolumeType=gp3,DeleteOnTermination=true}' \
        --tag-specifications "ResourceType=instance,Tags=[{Key=Project,Value=$project_tag},{Key=Name,Value=staygate-$role},{Key=Role,Value=$role}]" \
            "ResourceType=volume,Tags=[{Key=Project,Value=$project_tag}]" \
        --user-data "$(user_data "$role")" --query 'Instances[0].InstanceId' --output text)"
    log "$role: $id ($(instance_type "$role"))"
    echo "$(echo "$role" | tr a-z A-Z)_ID=$id" >> "$state_file"
done
echo "SG_ID=$sg_id" >> "$state_file"

load_state
aws ec2 wait instance-running --instance-ids "$DATA_ID" "$CORE_ID" "$SIM_ID" "$DRIVER_ID"
for role in "${roles[@]}"; do
    var="$(echo "$role" | tr a-z A-Z)_ID"
    read -r pub priv <<< "$(aws ec2 describe-instances --instance-ids "${!var}" --query 'Reservations[0].Instances[0].[PublicIpAddress,PrivateIpAddress]' --output text)"
    up="$(echo "$role" | tr a-z A-Z)"
    echo "${up}_PUBLIC=$pub" >> "$state_file"
    echo "${up}_PRIVATE=$priv" >> "$state_file"
    log "$role: 공인 $pub / 사설 $priv"
done
log "생성 완료. 다음: infra/aws/deploy.sh (user-data 설치가 끝날 때까지 기다린 뒤 jar·스크립트 배포)"
