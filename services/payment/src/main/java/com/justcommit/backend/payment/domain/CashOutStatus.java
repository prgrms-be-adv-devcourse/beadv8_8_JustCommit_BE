package com.justcommit.backend.payment.domain;

// 인출 건 상태. PENDING에서만 다른 상태로 바뀐다 (저장소의 조건부 update)
public enum CashOutStatus {
    // 잔액 차감 후 지급 전, 또는 지급 결과 불명. 복구 스케줄러가 은행에 조회해 확정한다
    PENDING,
    // 은행 지급 완료
    COMPLETED,
    // 은행이 지급 안 됨으로 확정 (계좌 없음, 예금주 불일치). 잔액 복원함
    FAILED,
    // 자동 복구를 포기하고 사람이 확인 (요청 오류, 멱등 키 충돌, 요청과 다른 지급 기록, 복구 한도 도달). 잔액 복원 안 함
    REVIEW_REQUIRED
}
