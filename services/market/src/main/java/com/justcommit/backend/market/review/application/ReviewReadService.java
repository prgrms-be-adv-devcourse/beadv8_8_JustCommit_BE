package com.justcommit.backend.market.review.application;

import com.justcommit.backend.common.response.PagingResponse;
import com.justcommit.backend.common.exception.BusinessException;
import com.justcommit.backend.market.OrderQuery;
import com.justcommit.backend.market.OrderReviewTarget;
import com.justcommit.backend.market.ReviewableSellerOrder;
import com.justcommit.backend.market.client.member.MemberQuery;
import com.justcommit.backend.market.review.domain.Review;
import com.justcommit.backend.market.review.domain.ReviewErrorCode;
import com.justcommit.backend.market.review.domain.ReviewTag;
import com.justcommit.backend.market.review.infrastructure.ReviewRepository;
import com.justcommit.backend.market.review.infrastructure.ReviewRepository.RatingCountRow;
import com.justcommit.backend.market.review.infrastructure.ReviewRepository.ReviewTagRow;
import com.justcommit.backend.market.review.infrastructure.ReviewRepository.TagCountRow;
import com.justcommit.backend.market.review.presentation.MyReviewResponse;
import com.justcommit.backend.market.review.presentation.OrderReviewStatusResponse;
import com.justcommit.backend.market.review.presentation.OrderReviewStatusResponse.NextWritable;
import com.justcommit.backend.market.review.presentation.OrderReviewStatusResponse.SellerOrderReview;
import com.justcommit.backend.market.review.presentation.OrderReviewStatusResponse.Summary;
import com.justcommit.backend.market.review.presentation.OrderReviewStatusResponse.WrittenReview;
import com.justcommit.backend.market.review.presentation.ReviewSummaryResponse;
import com.justcommit.backend.market.review.presentation.ReviewSummaryResponse.RatingCount;
import com.justcommit.backend.market.review.presentation.ReviewSummaryResponse.TagCount;
import com.justcommit.backend.market.review.presentation.SellerOrderReviewStatus;
import com.justcommit.backend.market.review.presentation.SellerReviewResponse;
import com.justcommit.backend.market.review.presentation.WritableReviewResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ReviewReadService {

  private final ReviewRepository reviewRepository;
  private final OrderQuery orderQuery;
  private final MemberQuery memberQuery;

  // 판매자 리뷰 목록 (#583). 페이지에 든 리뷰의 태그 · 구매 상품명 · 작성자 닉네임을 각각 한 번에 묶어서 읽는다
  public PagingResponse<SellerReviewResponse> sellerReviews(Long sellerId, Pageable pageable) {
    Page<Review> page = reviewRepository.findBySellerIdAndDeletedAtIsNull(sellerId, pageable);
    List<Review> reviews = page.getContent();
    if (reviews.isEmpty()) {
      return PagingResponse.from(page.map(review -> toResponse(review, Map.of(), Map.of(), Map.of())));
    }
    Map<Long, List<ReviewTag>> tags = tagsByReview(reviews.stream().map(Review::getId).toList());
    Map<Long, List<String>> productNames = orderQuery.getConfirmedProductNames(
      reviews.stream().map(Review::getSellerOrderId).distinct().toList());
    Map<Long, String> nicknames = memberQuery.getNicknames(
      reviews.stream().map(Review::getBuyerId).distinct().toList());
    return PagingResponse.from(page.map(review -> toResponse(review, tags, productNames, nicknames)));
  }

  // 내 리뷰 목록 (#584). 페이지에 든 리뷰의 태그 · 구매 상품명 · 주문일 · 판매자 닉네임을 각각 한 번에 묶어서 읽는다.
  // 삭제 기한이 지난 리뷰도 목록에는 남는다 (화면이 deletableUntil로 삭제 버튼을 정한다)
  public PagingResponse<MyReviewResponse> myReviews(Long buyerId, Pageable pageable) {
    Page<Review> page = reviewRepository.findByBuyerIdAndDeletedAtIsNull(buyerId, pageable);
    List<Review> reviews = page.getContent();
    if (reviews.isEmpty()) {
      return PagingResponse.from(page.map(review ->
        toMyResponse(review, Map.of(), Map.of(), Map.of(), Map.of(), Set.of())));
    }
    Map<Long, List<ReviewTag>> tags = tagsByReview(reviews.stream().map(Review::getId).toList());
    Map<Long, List<String>> productNames = orderQuery.getConfirmedProductNames(
      reviews.stream().map(Review::getSellerOrderId).distinct().toList());
    Map<Long, LocalDateTime> orderedAts = orderQuery.getOrderedAts(
      reviews.stream().map(Review::getOrderId).distinct().toList());
    List<Long> sellerIds = reviews.stream().map(Review::getSellerId).distinct().toList();
    Map<Long, String> nicknames = memberQuery.getNicknames(sellerIds);
    Set<Long> withdrawnSellerIds = memberQuery.getWithdrawnIds(sellerIds);
    return PagingResponse.from(page.map(review ->
      toMyResponse(review, tags, productNames, orderedAts, nicknames, withdrawnSellerIds)));
  }

  // 작성 가능한 주문 목록 (#585). 작성 마감이 가까운 순, 마감이 같으면 판매자 주문 id 순
  public List<WritableReviewResponse> writableSellerOrders(Long buyerId) {
    return writableSellerOrders(buyerId, LocalDateTime.now());
  }

  // 테스트가 기준 시각을 고정할 수 있게 now를 받는다. 작성 API(ReviewService.create)와 같은 규칙:
  // 구매자 본인 · 구매 확정 시각 있음 · 구매 확정 주문상품 있음 · 작성 기간 안(Review.isWithinWritePeriod) · 리뷰 없음(삭제한 리뷰 포함)
  List<WritableReviewResponse> writableSellerOrders(Long buyerId, LocalDateTime now) {
    // 조회는 작성 기간으로 후보를 넓게 줄이고(경계 포함), 기간 판단은 작성 API와 같은 Review.isWithinWritePeriod로 한다.
    // 기준값은 DB에 마이크로초로 반올림돼 전달돼, 쿼리에서 경계를 자르면 마이크로초보다 짧게 남은 주문이 빠진다
    List<ReviewableSellerOrder> candidates = orderQuery.findReviewableSellerOrders(buyerId,
        now.minus(Review.WRITE_PERIOD)).stream()
      .filter(candidate -> Review.isWithinWritePeriod(candidate.confirmedAt(), now))
      .toList();
    if (candidates.isEmpty()) {
      return List.of();
    }
    Set<Long> reviewed = new HashSet<>(reviewRepository.findSellerOrderIdsIn(
      candidates.stream().map(ReviewableSellerOrder::sellerOrderId).toList()));
    List<ReviewableSellerOrder> writable = candidates.stream()
      .filter(candidate -> !reviewed.contains(candidate.sellerOrderId()))
      .sorted(Comparator.comparing((ReviewableSellerOrder candidate) -> Review.writableUntil(candidate.confirmedAt()))
        .thenComparing(ReviewableSellerOrder::sellerOrderId))
      .toList();
    if (writable.isEmpty()) {
      return List.of();
    }
    Map<Long, List<String>> productNames = orderQuery.getConfirmedProductNames(
      writable.stream().map(ReviewableSellerOrder::sellerOrderId).toList());
    List<Long> sellerIds = writable.stream().map(ReviewableSellerOrder::sellerId).distinct().toList();
    Map<Long, String> nicknames = memberQuery.getNicknames(sellerIds);
    Set<Long> withdrawnSellerIds = memberQuery.getWithdrawnIds(sellerIds);
    return writable.stream()
      .map(candidate -> new WritableReviewResponse(candidate.sellerOrderId(), candidate.orderId(), candidate.sellerId(),
        nicknames.get(candidate.sellerId()), withdrawnSellerIds.contains(candidate.sellerId()),
        candidate.orderedAt(), candidate.confirmedAt(),
        Review.writableUntil(candidate.confirmedAt()), productNames.getOrDefault(candidate.sellerOrderId(), List.of())))
      .toList();
  }

  // 주문 상세의 판매자별 리뷰 상태 (#644). 주문 상세 · 작성 화면의 판매자 선택 · 등록 후 다음 판매자에 쓴다
  public OrderReviewStatusResponse orderReviewStatus(Long buyerId, Long orderId) {
    return orderReviewStatus(buyerId, orderId, LocalDateTime.now());
  }

  // 테스트가 기준 시각을 고정할 수 있게 now를 받는다. 작성 가능 판정은 작성 API(#582) · 작성 가능 목록(#585)과 같은 규칙
  OrderReviewStatusResponse orderReviewStatus(Long buyerId, Long orderId, LocalDateTime now) {
    // 구매자 본인의 주문만 조회한다. 없는 주문과 남의 주문은 같은 404
    List<OrderReviewTarget> targets = orderQuery.findOrderReviewTargets(buyerId, orderId);
    if (targets.isEmpty()) {
      throw new BusinessException(ReviewErrorCode.REVIEW_ORDER_NOT_FOUND);
    }
    List<Long> sellerOrderIds = targets.stream().map(OrderReviewTarget::sellerOrderId).toList();
    Map<Long, Review> reviews = reviewRepository.findBySellerOrderIdIn(sellerOrderIds).stream()
      .collect(Collectors.toMap(Review::getSellerOrderId, Function.identity()));
    // 삭제한 리뷰의 태그는 읽지도 않는다 (내용을 내보내지 않음)
    List<Long> visibleReviewIds = reviews.values().stream()
      .filter(review -> review.getDeletedAt() == null).map(Review::getId).toList();
    Map<Long, List<ReviewTag>> tags = visibleReviewIds.isEmpty() ? Map.of() : tagsByReview(visibleReviewIds);
    Map<Long, List<String>> productNames = orderQuery.getConfirmedProductNames(sellerOrderIds);
    List<Long> sellerIds = targets.stream().map(OrderReviewTarget::sellerId).distinct().toList();
    Map<Long, String> nicknames = memberQuery.getNicknames(sellerIds);
    Set<Long> withdrawnSellerIds = memberQuery.getWithdrawnIds(sellerIds);

    List<SellerOrderReview> sellerOrders = targets.stream().map(target -> {
      Review review = reviews.get(target.sellerOrderId());
      SellerOrderReviewStatus status = reviewStatus(target, review, now);
      WrittenReview written = status == SellerOrderReviewStatus.WRITTEN
        ? new WrittenReview(review.getId(), review.getRating(), review.getContent(),
          tags.getOrDefault(review.getId(), List.of()), review.getCreatedAt())
        : null;
      return new SellerOrderReview(target.sellerOrderId(), target.sellerId(), nicknames.get(target.sellerId()),
        withdrawnSellerIds.contains(target.sellerId()),
        productNames.getOrDefault(target.sellerOrderId(), List.of()), target.confirmedAt(),
        target.confirmedAt() == null ? null : Review.writableUntil(target.confirmedAt()), status, written);
    }).toList();
    return new OrderReviewStatusResponse(orderId, summary(sellerOrders), sellerOrders);
  }

  // 위에서부터 처음 맞는 상태. 리뷰가 있으면(삭제 포함) 주문 상태 · 기한보다 먼저 본다
  static SellerOrderReviewStatus reviewStatus(OrderReviewTarget target, Review review, LocalDateTime now) {
    if (review != null) {
      return review.getDeletedAt() != null ? SellerOrderReviewStatus.DELETED : SellerOrderReviewStatus.WRITTEN;
    }
    if (target.confirmedAt() == null) {
      // 전부 취소 완료면 구매 확정 시각이 채워지지 않는다. 취소 · 환불이 처리 중이면 아직 확정 전으로 본다
      return target.allItemsCancelled() ? SellerOrderReviewStatus.NO_CONFIRMED_ITEM : SellerOrderReviewStatus.NOT_CONFIRMED;
    }
    if (!target.hasConfirmedItem()) {
      return SellerOrderReviewStatus.NO_CONFIRMED_ITEM;
    }
    if (!Review.isWithinWritePeriod(target.confirmedAt(), now)) {
      return SellerOrderReviewStatus.EXPIRED;
    }
    return SellerOrderReviewStatus.WRITABLE;
  }

  private static Summary summary(List<SellerOrderReview> sellerOrders) {
    int target = 0;
    int written = 0;
    int writable = 0;
    for (SellerOrderReview sellerOrder : sellerOrders) {
      switch (sellerOrder.reviewStatus()) {
        case WRITTEN, DELETED -> {
          target++;
          written++;
        }
        case WRITABLE -> {
          target++;
          writable++;
        }
        case EXPIRED -> target++;
        case NOT_CONFIRMED, NO_CONFIRMED_ITEM -> {
        }
      }
    }
    NextWritable next = sellerOrders.stream()
      .filter(sellerOrder -> sellerOrder.reviewStatus() == SellerOrderReviewStatus.WRITABLE)
      .min(Comparator.comparing(SellerOrderReview::writableUntil).thenComparing(SellerOrderReview::sellerOrderId))
      .map(sellerOrder -> new NextWritable(sellerOrder.sellerOrderId(), sellerOrder.sellerId(),
        sellerOrder.sellerNickname(), sellerOrder.sellerWithdrawn(), sellerOrder.writableUntil()))
      .orElse(null);
    return new Summary(target, written, writable, next);
  }

  // 판매자 리뷰 집계 (#583). 평균 · 전체 수 · 별점별 개수는 태그와 조인하지 않은 별점별 집계 하나에서 계산해
  // 태그가 여러 개인 리뷰도 한 번만 들어간다. 태그별 개수는 따로 센다
  // 두 집계를 다른 쿼리로 읽으므로 REPEATABLE_READ로 같은 시점의 데이터를 본다 (#722, 읽기 전용이라 직렬화 실패 없음)
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ReviewSummaryResponse summary(Long sellerId) {
    Map<BigDecimal, Long> countsByRating = new TreeMap<>(); // BigDecimal compareTo로 비교 (5.0과 5.00을 같게)
    long reviewCount = 0;
    BigDecimal ratingSum = BigDecimal.ZERO;
    for (RatingCountRow row : reviewRepository.countByRating(sellerId)) {
      countsByRating.merge(row.getRating(), row.getCount(), Long::sum);
      reviewCount += row.getCount();
      ratingSum = ratingSum.add(row.getRating().multiply(BigDecimal.valueOf(row.getCount())));
    }
    List<RatingCount> ratingCounts = Review.RATINGS.stream()
      .map(rating -> new RatingCount(rating, countsByRating.getOrDefault(rating, 0L)))
      .toList();
    // 별점은 Review가 0.5 ~ 5.0 · 0.5 단위로만 저장한다. 구간 밖 값을 평균 · 전체 수에만 넣는 예외 계약은 두지 않고,
    // 그런 값이 있으면 정상 응답을 만들지 않는다 (처리 방식은 발견되면 정한다)
    long bucketed = ratingCounts.stream().mapToLong(RatingCount::count).sum();
    if (bucketed != reviewCount) {
      throw new IllegalStateException("별점 구간에 맞지 않는 리뷰가 있음: sellerId=" + sellerId
        + ", ratings=" + countsByRating.keySet());
    }
    BigDecimal averageRating = reviewCount == 0
      ? null
      : ratingSum.divide(BigDecimal.valueOf(reviewCount), 1, RoundingMode.HALF_UP);

    Map<ReviewTag, Long> countsByTag = new EnumMap<>(ReviewTag.class);
    for (TagCountRow row : reviewRepository.countByTag(sellerId)) {
      countsByTag.put(row.getTag(), row.getCount());
    }
    List<TagCount> tagCounts = Arrays.stream(ReviewTag.values())
      .map(tag -> new TagCount(tag, countsByTag.getOrDefault(tag, 0L)))
      .toList();
    return new ReviewSummaryResponse(averageRating, reviewCount, ratingCounts, tagCounts);
  }

  // 리뷰 id → 태그 (enum 순서)
  private Map<Long, List<ReviewTag>> tagsByReview(List<Long> reviewIds) {
    Map<Long, Set<ReviewTag>> tags = new HashMap<>();
    for (ReviewTagRow row : reviewRepository.findTagsByReviewIds(reviewIds)) {
      tags.computeIfAbsent(row.getReviewId(), ignored -> EnumSet.noneOf(ReviewTag.class)).add(row.getTag());
    }
    Map<Long, List<ReviewTag>> result = new HashMap<>();
    tags.forEach((reviewId, set) -> result.put(reviewId, List.copyOf(set)));
    return result;
  }

  private static MyReviewResponse toMyResponse(Review review, Map<Long, List<ReviewTag>> tags,
    Map<Long, List<String>> productNames, Map<Long, LocalDateTime> orderedAts, Map<Long, String> nicknames,
    Set<Long> withdrawnSellerIds) {
    return new MyReviewResponse(review.getId(), review.getSellerId(), nicknames.get(review.getSellerId()),
      withdrawnSellerIds.contains(review.getSellerId()),
      review.getOrderId(), orderedAts.get(review.getOrderId()), review.getRating(), review.getContent(),
      tags.getOrDefault(review.getId(), List.of()), productNames.getOrDefault(review.getSellerOrderId(), List.of()),
      review.getCreatedAt(), review.deletableUntil());
  }

  private static SellerReviewResponse toResponse(Review review, Map<Long, List<ReviewTag>> tags,
    Map<Long, List<String>> productNames, Map<Long, String> nicknames) {
    return new SellerReviewResponse(review.getId(), review.getRating(), review.getContent(),
      tags.getOrDefault(review.getId(), List.of()), review.getCreatedAt(), nicknames.get(review.getBuyerId()),
      productNames.getOrDefault(review.getSellerOrderId(), List.of()));
  }
}
