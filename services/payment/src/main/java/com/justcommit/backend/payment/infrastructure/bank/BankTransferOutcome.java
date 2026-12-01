package com.justcommit.backend.payment.infrastructure.bank;

// 은행 지급, 지급 조회 결과. 응답별 분류는 RestBankTransferClient, 지급 기록 검증은 BankResponseValidator
// reason에는 HTTP 상태, 응답 코드, 검증 실패 칸 이름만 넣는다 (계좌 정보 없음)
public sealed interface BankTransferOutcome {

    // 지급 완료
    record Completed(String transferId) implements BankTransferOutcome {
    }

    // 지급 안 됨이 확실한 실패 (은행이 FAILED로 기록함)
    record Failed(String transferId, String failureCode) implements BankTransferOutcome {
    }

    // 결과 불명: 은행이 처리했는지 모른다. 같은 멱등 키로 조회해 확인한다
    record Unknown(String reason) implements BankTransferOutcome {
    }

    // 자동으로 판단하면 안 되는 응답 (요청 오류, 멱등 키 충돌, 요청과 다른 지급 기록)
    record ReviewRequired(String reason) implements BankTransferOutcome {
    }

    // 은행 401: API 키 설정 문제. 은행은 인증부터 보므로 이 요청은 처리되지 않았다. 키를 고치면 같은 키로 다시 확인한다
    record Unauthorized(String reason) implements BankTransferOutcome {
    }

    // 지급 조회에서만: 조회 시점까지 이 키로 처리한 적 없음 (404 TRANSFER_NOT_FOUND)
    record NotFound() implements BankTransferOutcome {
    }
}
