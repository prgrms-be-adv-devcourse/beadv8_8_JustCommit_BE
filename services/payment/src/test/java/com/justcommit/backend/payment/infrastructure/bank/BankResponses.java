package com.justcommit.backend.payment.infrastructure.bank;

// 테스트용 모의 은행 응답 JSON
public final class BankResponses {

    private BankResponses() {
    }

    // 은행 응답 봉투. null 칸은 은행처럼 생략한다
    public static String envelope(int status, String code, String data) {
        StringBuilder json = new StringBuilder("{\"status\":").append(status);
        if (code != null) {
            json.append(",\"code\":\"").append(code).append('"');
        }
        json.append(",\"message\":\"msg\"");
        if (data != null) {
            json.append(",\"data\":").append(data);
        }
        return json.append('}').toString();
    }

    public static String record(String transferId, String key, String status, String failureCode, Long amount) {
        StringBuilder json = new StringBuilder("{\"accountLast4\":\"4444\"");
        appendString(json, "transferId", transferId);
        appendString(json, "idempotencyKey", key);
        appendString(json, "status", status);
        appendString(json, "failureCode", failureCode);
        if (amount != null) {
            json.append(",\"amount\":").append(amount);
        }
        return json.append('}').toString();
    }

    private static void appendString(StringBuilder json, String name, String value) {
        if (value != null) {
            json.append(",\"").append(name).append("\":\"").append(value).append('"');
        }
    }
}
