-- payment 서비스 V7: 결과 불명 인출(PENDING) 복구 스케줄러 (#390)
-- status에 FAILED, REVIEW_REQUIRED가 추가되지만 enum 칸에는 CHECK를 두지 않는다 (V4와 같은 규칙)
-- attempt_count: 복구 스케줄러가 확보한 횟수, next_attempt_at: 다음 확보 가능 시각(PENDING이 아니면 null)

-- V7 이전에 만든 PENDING 인출은 next_attempt_at이 null이다. 결과를 아직 반영하지 못한 지급이므로 복구 대상으로 본다:
-- 신청 시각으로 채워 다음 실행에서 바로 은행에 조회한다 (은행은 같은 키로 처리한 기록이 있으면 그 결과를 돌려준다)
update cash_out set next_attempt_at = requested_at where status = 'PENDING' and next_attempt_at is null;

-- 복구 스케줄러: PENDING 인출만 본다
create index idx_cash_out_recovery_due on cash_out (next_attempt_at) where status = 'PENDING';
