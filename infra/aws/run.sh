#!/usr/bin/env bash
# U0 재측정 실행 (ADR 0015): driver에서 scripts/experiment-phase2.sh를 REMOTE=1로 nohup 실행한다.
# 운영자 PC와의 SSH가 끊겨도 실험은 계속된다. 한 번에 실험 하나만 돌린다 (같은 DB·같은 core를 쓴다).
#
# 사용법
#   infra/aws/run.sh start <mode> [VAR=값 ...]   예) run.sh start normal PROFILE=wide DURATION=2m
#   infra/aws/run.sh status                       진행 중인 실험과 마지막 로그 몇 줄
#   infra/aws/run.sh fetch                        driver의 build/experiments/phase2/를 로컬 build/experiments/phase2-aws/로 가져온다
. "$(dirname "$0")/common.sh"
load_state

cmd="${1:-status}"
case "$cmd" in
    start)
        mode="${2:?모드가 필요합니다 (normal|faults|isolation|kill-worker|modelb)}"
        shift 2
        rsh "$DRIVER_PUBLIC" "pgrep -f '[e]xperiment-phase2.sh' >/dev/null" && die "driver에서 이미 실험이 돌고 있습니다 (run.sh status)"
        env_args="REMOTE=1 CORE_HOST=$CORE_PRIVATE SIM_HOST=$SIM_PRIVATE DATA_HOST=$DATA_PRIVATE"
        env_args="$env_args MONGO_URI='mongodb://$DATA_PRIVATE:27017/staygate?directConnection=true'"
        env_args="$env_args SSH_KEY=/home/ec2-user/.ssh/staygate-exp.pem SKIP_BUILD=1 STAYGATE_JDK=/usr/lib/jvm/java-21-amazon-corretto"
        for kv in "$@"; do env_args="$env_args $kv"; done
        stamp="$(date +%Y%m%d-%H%M%S)"
        # 서브셸로 감싸야 SSH가 바로 돌아온다 (목록 전체를 &로 보내면 SSH 출력이 실험이 끝날 때까지 열려 있다)
        rsh "$DRIVER_PUBLIC" "cd $remote_root && mkdir -p build && (nohup env $env_args scripts/experiment-phase2.sh $mode > build/remote-$mode-$stamp.log 2>&1 < /dev/null &)"
        log "시작: $mode ($*) → driver:$remote_root/build/remote-$mode-$stamp.log"
        ;;
    status)
        if rsh "$DRIVER_PUBLIC" "pgrep -f '[e]xperiment-phase2.sh' >/dev/null"; then log "실행 중"; else log "실행 중인 실험 없음"; fi
        rsh "$DRIVER_PUBLIC" "cd $remote_root/build 2>/dev/null && f=\$(ls -t remote-*.log 2>/dev/null | head -1) && [ -n \"\$f\" ] && echo \"== \$f\" && tail -5 \"\$f\"" || true
        ;;
    fetch)
        mkdir -p "$aws_root/build/experiments/phase2-aws"
        rsync -az -e "ssh ${ssh_opts[*]}" "$ssh_user@$DRIVER_PUBLIC:$remote_root/build/experiments/phase2/" "$aws_root/build/experiments/phase2-aws/"
        rsync -az -e "ssh ${ssh_opts[*]}" --include='remote-*.log' --exclude='*' "$ssh_user@$DRIVER_PUBLIC:$remote_root/build/" "$aws_root/build/experiments/phase2-aws/"
        log "가져옴: build/experiments/phase2-aws/"
        ;;
    *) die "알 수 없는 명령: $cmd (start|status|fetch)" ;;
esac
