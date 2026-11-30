package com.justcommit.backend.member.event;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.justcommit.backend.member.address.domain.Address;

import java.util.List;

/**
 * 암호화 전 주소 데이터 형식 (MemberAddressChanged.encryptedAddresses의 원문, market과의 약속, kafka-topics.md).
 * 바뀐 뒤 전체 목록이며 기본 배송지는 정확히 1개. 우편번호는 앞자리 0을 지키려고 문자열, address2는 없어도 칸을 둔다(null).
 * 배송지 이름(addressName)은 넣지 않는다 (택배 예약에 필요 없고, 복제하는 개인정보를 줄임)
 */
public record SellerAddressesPayload(Long memberId, List<SellerAddress> addresses) {

  // 배송지 하나. addressId는 market이 수락 때 고른 주소(senderAddressId)로 쓴다
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record SellerAddress(Long addressId, boolean isDefault, String recipientName, String recipientPhone,
                              String zipcode, String address1, String address2) {

    public static SellerAddress from(Address address) {
      return new SellerAddress(address.getId(), address.isDefault(), address.getRecipientName(),
          address.getRecipientPhone(), address.getZipcode(), address.getAddress1(), address.getAddress2());
    }
  }
}
