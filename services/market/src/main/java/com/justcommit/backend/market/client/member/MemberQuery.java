package com.justcommit.backend.market.client.member;

import java.util.Collection;
import java.util.Map;
import java.util.Set;

public interface MemberQuery {

    MemberAddress getDefaultAddress(Long memberId);

    Map<Long, String> getNicknames(Collection<Long> memberIds);

    // 복제본에 탈퇴 표시가 있는지 (복제본이 아직 없으면 false)
    boolean isWithdrawn(Long memberId);

    // 복제본에 탈퇴 표시가 있는 회원 id만 (복제본이 아직 없으면 탈퇴로 보지 않음). 여러 판매자를 한 번에 볼 때
    Set<Long> getWithdrawnIds(Collection<Long> memberIds);
}
