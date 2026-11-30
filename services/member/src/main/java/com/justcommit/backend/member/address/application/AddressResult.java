package com.justcommit.backend.member.address.application;

import com.justcommit.backend.member.address.domain.Address;

// 배송지 조회·등록 결과 (서비스 → 컨트롤러)
public record AddressResult(
        Long addressId,
        String addressName,
        String recipientName,
        String recipientPhone,
        String zipcode,
        String address1,
        String address2,
        boolean isDefault
) {

  public static AddressResult from(Address address) {
    return new AddressResult(
            address.getId(),
            address.getAddressName(),
            address.getRecipientName(),
            address.getRecipientPhone(),
            address.getZipcode(),
            address.getAddress1(),
            address.getAddress2(),
            address.isDefault()
    );
  }
}
