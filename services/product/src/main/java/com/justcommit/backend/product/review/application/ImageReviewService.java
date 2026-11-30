package com.justcommit.backend.product.review.application;

import com.justcommit.backend.product.product.application.ProductEventPublisher;
import com.justcommit.backend.common.exception.BusinessException;
import com.justcommit.backend.common.messaging.outbox.OutboxPublisher;
import com.justcommit.backend.product.ProductStatus;
import com.justcommit.backend.product.banned.application.BannedListService;
import com.justcommit.backend.product.banned.domain.BannedTextMatcher;
import com.justcommit.backend.product.exception.ProductErrorCode;
import com.justcommit.backend.product.image.application.ImageData;
import com.justcommit.backend.product.image.application.ImageReader;
import com.justcommit.backend.product.product.application.ReviewRequester;
import com.justcommit.backend.product.product.domain.Product;
import com.justcommit.backend.product.product.domain.ProductImage;
import com.justcommit.backend.product.product.domain.ReviewScope;
import com.justcommit.backend.product.product.event.ProductReviewRequested;
import com.justcommit.backend.product.product.infrastructure.ProductRepository;
import com.justcommit.backend.product.review.domain.ImageReview;
import com.justcommit.backend.product.review.domain.ModerationResult;
import com.justcommit.backend.product.review.domain.PlantIdentification;
import com.justcommit.backend.product.review.domain.ReviewVerdict;
import com.justcommit.backend.product.review.domain.SecondOpinionCandidate;
import com.justcommit.backend.product.review.domain.SellerSpecies;
import com.justcommit.backend.product.review.domain.enums.ManualReason;
import com.justcommit.backend.product.review.domain.enums.RejectReason;
import com.justcommit.backend.product.review.domain.enums.ReviewDecision;
import com.justcommit.backend.product.review.domain.enums.ReviewStatus;
import com.justcommit.backend.product.review.infrastructure.ImageReviewRepository;
import com.justcommit.backend.product.species.domain.Species;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

// 사진 검수 (docs/flows/image-review.md)
// 1) 요청: 등록 · 수정 트랜잭션 안에서 검수 기록(REQUESTED)과 검수 요청 이벤트(Outbox → product.review.v1)를 함께 저장
// 2) 실행: 검수 리스너가 부름. 짧은 트랜잭션으로 읽고 → 트랜잭션 밖에서 외부 API → 짧은 트랜잭션으로 조건부 반영
//    외부 API를 기다리는 동안 DB 커넥션 · 행 잠금을 잡지 않으려고 트랜잭션을 나눔
// 3) 엔진 오류 재처리: 외부 API가 재시도 후에도 실패하면 상품은 그대로 두고 ENGINE_ERROR,
//    재처리 스케줄러가 5분 뒤 같은 검수 버전으로 다시 검수 (최대 3회, 그래도 실패하면 관리자 확인 ENGINE_ERROR)
//    외부 API가 4xx(408 · 429 제외)로 답하면 다시 해도 같으므로 재처리 없이 바로 관리자 확인 ENGINE_ERROR (#594)
// 4) 멈춘 검수 요청: 30분이 지나도 REQUESTED면(DB 오류로 DLT · 이벤트 유실) 재처리 스케줄러가 엔진 오류 재처리처럼 맡음
@Slf4j
@Service
@RequiredArgsConstructor
public class ImageReviewService implements ReviewRequester {

    static final int DAILY_REVIEW_LIMIT = 30;          // 판매자당 하루 사진 검수 (한국 시간 자정 기준)
    static final int RECENT_REJECTION_LIMIT = 5;       // 최근 7일 반려가 이만큼이면 자동 검수 없이 관리자 확인
    static final int RECENT_REJECTION_DAYS = 7;
    static final int MAX_ENGINE_RETRIES = 3;           // 엔진 오류 재처리 최대 횟수
    static final Duration ENGINE_RETRY_DELAY = Duration.ofMinutes(5);
    static final Duration RETRY_LEASE = Duration.ofMinutes(10);   // 재처리 중인 건을 다른 파드가 다시 집지 않게 미루는 시간
    static final int MAX_RETRIES_PER_RUN = 20;         // 스케줄러 한 번에 처리할 최대 건수
    // 검수 요청이 이만큼 지나도 REQUESTED면 멈춘 것으로 봄. 리스너 한 건 최대 약 3.5분 × 공통 재시도 4번(약 14분)보다 넉넉히
    static final Duration STALE_REQUEST_AFTER = Duration.ofMinutes(30);
    // 한 건 검수에 새 외부 호출을 시작할 수 있는 시간. 이미 시작한 호출(Moderation 최악 약 80초 · Haiku 약 90초)이 더해져도
    // Kafka max.poll.interval.ms(5분) 안에 끝나게 (리스너는 max.poll.records=1)
    static final Duration REVIEW_TIME_BUDGET = Duration.ofMinutes(2);

    private final ImageReviewRepository imageReviewRepository;
    private final ProductRepository productRepository;
    private final ImageReader imageReader;
    private final ModerationClient moderationClient;
    private final PlantIdentifier plantIdentifier;
    // 품종 불일치 2차 확인 (#704). 빈이 없거나 키가 없으면 건너뜀 (테스트 설정 · 키 없는 환경)
    private final ObjectProvider<SecondOpinionIdentifier> secondOpinionIdentifier;
    private final BannedListService bannedListService;
    private final ReviewJudgeProvider judgeProvider;
    private final OutboxPublisher outboxPublisher;
    private final ProductEventPublisher productEventPublisher;
    private final ReviewResultPublisher reviewResultPublisher;
    private final TransactionTemplate transactionTemplate;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    // ── 요청 ───────────────────────────────

    // 등록 · 수정 트랜잭션 안에서만 부름 (상품 저장과 검수 요청이 함께 커밋 · 롤백)
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void request(Product product, ReviewScope scope) {
        // 사진 검수만 셈. 동시에 요청하면 확인과 저장 사이에 끼어 1~2회 넘을 수 있다 (비용 보호용이라 허용, 등록 제한과 같음)
        // 기한 초과(REVIEW_EXPIRED) 바로 다음 검수는 판매자 잘못이 아니라 확인도 하지 않고 세지도 않음
        if (scope == ReviewScope.FULL && !isAfterExpiry(product)) {
            if (countTodayPhotoReviews(product.getSellerId()) >= DAILY_REVIEW_LIMIT) {
                throw new BusinessException(ProductErrorCode.DAILY_REVIEW_LIMIT_EXCEEDED);
            }
        }
        imageReviewRepository.save(ImageReview.requested(product.getId(), product.getReviewVersion(), product.getSellerId(), scope));
        outboxPublisher.publish(new ProductReviewRequested(product.getId(), product.getReviewVersion()));
    }

    // 오늘(한국 시간 자정부터) 사진 검수 횟수. 한도 확인과 판매자 화면(GET products/me/counts)이 같은 기준을 쓴다
    public long countTodayPhotoReviews(Long sellerId) {
        LocalDateTime startOfToday = LocalDate.now(clock).atStartOfDay();
        return imageReviewRepository.countDailyPhotoReviews(sellerId, startOfToday);
    }

    // 수정 전(검수 버전이 바뀌기 전) 지금 검수가 반려(기한 초과 제외)거나 이의 신청 중이면 재검수
    @Override
    public boolean isResubmit(Product product) {
        return imageReviewRepository.findByProductIdAndReviewVersion(product.getId(), product.getReviewVersion())
                .map(ImageReview::countsAsResubmit)
                .orElse(false);
    }

    // 바로 앞 검수 버전이 기한 초과로 반려됐는지 (검수 버전은 이미 +1 된 뒤)
    private boolean isAfterExpiry(Product product) {
        return imageReviewRepository.findByProductIdAndReviewVersion(product.getId(), product.getReviewVersion() - 1)
                .map(review -> review.getRejectReason() == RejectReason.REVIEW_EXPIRED)
                .orElse(false);
    }

    // ── 실행 ───────────────────────────────

    // 검수 리스너: REQUESTED인 검수 기록만 (같은 이벤트가 두 번 와도, 엔진 오류로 재처리 대기 중이어도 다시 하지 않음)
    public void review(Long productId, int reviewVersion) {
        process(productId, reviewVersion, ReviewStatus.REQUESTED);
    }

    // 재처리 스케줄러: 다음 시각이 지난 엔진 오류와 멈춘 검수 요청(30분 넘은 REQUESTED)을 한 건씩 맡아 다시 검수. 처리한 건수를 돌려줌
    // 하루 사진 검수 30회는 검수 기록을 새로 만들 때만 세므로 재처리는 세지 않음
    public int retryEngineErrors() {
        int processed = 0;
        while (processed < MAX_RETRIES_PER_RUN) {
            Claimed claimed = transactionTemplate.execute(status -> claimNextEngineError());
            if (claimed == null) {
                break;
            }
            process(claimed.productId(), claimed.reviewVersion(), ReviewStatus.ENGINE_ERROR);
            processed++;
        }
        return processed;
    }

    // 외부 API 키가 둘 다 있어야 재처리할 의미가 있음 (스케줄러가 헛돌지 않게)
    public boolean isEngineConfigured() {
        return moderationClient.isConfigured() && plantIdentifier.isConfigured();
    }

    private Claimed claimNextEngineError() {
        LocalDateTime now = LocalDateTime.now(clock);
        return imageReviewRepository.lockNextRetryTarget(now, now.minus(STALE_REQUEST_AFTER))
                .flatMap(imageReviewRepository::findById)
                .map(review -> {
                    if (review.isRequested()) {
                        log.warn("멈춘 검수 요청을 재처리로 맡음 ({} 넘게 REQUESTED): productId={}, reviewVersion={}",
                                STALE_REQUEST_AFTER, review.getProductId(), review.getReviewVersion());
                    }
                    review.startRetry(now.plus(RETRY_LEASE));
                    log.info("엔진 오류 재처리 {}회차: productId={}, reviewVersion={}",
                            review.getRetryCount(), review.getProductId(), review.getReviewVersion());
                    return new Claimed(review.getProductId(), review.getReviewVersion());
                })
                .orElse(null);
    }

    private void process(Long productId, int reviewVersion, ReviewStatus expected) {
        Target target = transactionTemplate.execute(status -> load(productId, reviewVersion, expected));
        if (target == null) {
            return;
        }
        Outcome outcome = target.scope() == ReviewScope.FULL ? reviewFull(target) : reviewText(target);
        transactionTemplate.executeWithoutResult(status -> apply(target, outcome, expected));
    }

    // 검수할 상품을 읽음. 검수 기록이 기대한 상태가 아니거나(이미 처리) 그사이 상품이 바뀌었으면 null
    private Target load(Long productId, int reviewVersion, ReviewStatus expected) {
        ImageReview review = imageReviewRepository.findByProductIdAndReviewVersion(productId, reviewVersion).orElse(null);
        if (review == null || review.getStatus() != expected) {
            log.info("검수 건너뜀(없거나 이미 처리): productId={}, reviewVersion={}", productId, reviewVersion);
            return null;
        }
        Product product = productRepository.findWithDetailById(productId).orElse(null);
        if (product == null || product.getReviewVersion() != reviewVersion || product.getStatus() != expectedStatus(review.getScope())) {
            review.markStale();
            log.info("검수 건너뜀(상품이 바뀜): productId={}, reviewVersion={}", productId, reviewVersion);
            return null;
        }
        boolean repeatedRejections = review.getScope() == ReviewScope.FULL && recentRejections(product.getSellerId()) >= RECENT_REJECTION_LIMIT;
        return new Target(productId, reviewVersion, review.getScope(), product.getTitle(), product.getDescription(),
                product.getImages().stream().map(ProductImage::getS3Url).toList(),
                sellerSpecies(product.getSpecies()), repeatedRejections);
    }

    // 「기타」 품종이면 학명 없이 관리자 확인 (「결과별 처리」 8줄)
    private static SellerSpecies sellerSpecies(Species species) {
        return species.isOther() ? SellerSpecies.otherSpecies() : SellerSpecies.of(species.getScientificName());
    }

    private long recentRejections(Long sellerId) {
        LocalDateTime from = LocalDateTime.now(clock).minusDays(RECENT_REJECTION_DAYS);
        return imageReviewRepository.countBySellerIdAndDecisionAndRejectReasonNotAndReviewedAtGreaterThanEqual(
                sellerId, ReviewDecision.REJECTED, RejectReason.REVIEW_EXPIRED, from);
    }

    // 사진 검수: 유해 검사 → (유해가 아니면) 식물 식별 → 판정
    private Outcome reviewFull(Target target) {
        if (target.repeatedRejections()) {
            return new Outcome(ReviewVerdict.manual(ManualReason.REPEATED_REJECTIONS, null), null, null);
        }
        Instant deadline = clock.instant().plus(REVIEW_TIME_BUDGET);
        EngineErrors errors = new EngineErrors();
        List<ImageData> images = null;
        try {
            images = target.imageUrls().stream().map(imageReader::read).toList();
        } catch (RuntimeException e) {
            errors.add("사진 읽기 실패", e);
            log.warn("검수 사진 읽기 실패: productId={}", target.productId(), e);
        }

        ModerationResult moderation = null;
        if (images != null) {
            try {
                boolean imageFlagged = false;
                for (ImageData image : images) {
                    checkTimeBudget(deadline);
                    if (moderationClient.isImageFlagged(image)) {
                        imageFlagged = true;
                        break;   // 한 장이라도 유해면 반려라 나머지는 보지 않음
                    }
                }
                checkTimeBudget(deadline);
                moderation = new ModerationResult(imageFlagged, moderationClient.isTextFlagged(text(target)));
            } catch (RuntimeException e) {
                errors.add("Moderation", e);
                log.warn("Moderation 실패: productId={}", target.productId(), e);
            }
        }

        // 유해로 반려될 상품에는 식물 식별 비용을 쓰지 않음
        PlantIdentification plant = null;
        boolean harmful = moderation != null && (moderation.imageFlagged() || moderation.textFlagged());
        if (images != null && !harmful) {
            try {
                checkTimeBudget(deadline);
                plant = plantIdentifier.identify(images, bannedListService.promptNames());
            } catch (RuntimeException e) {
                errors.add("Haiku", e);
                log.warn("식물 식별 실패: productId={}", target.productId(), e);
            }
        }

        BannedTextMatcher.Match text = bannedListService.matchText(target.title(), target.description());
        ReviewVerdict verdict = judgeProvider.get().judge(moderation, plant, text, target.sellerSpecies());

        // 품종 불일치면 Pl@ntNet으로 한 번 더 확인 (#704). 판매자 품종을 지지할 때만 통과, 아니면 관리자 확인 그대로
        List<SecondOpinionCandidate> secondOpinion = null;
        if (isSpeciesMismatch(verdict)) {
            secondOpinion = secondOpinion(images, deadline, target.productId());
            if (secondOpinion != null && judgeProvider.secondOpinion().confirmsSeller(secondOpinion, target.sellerSpecies())) {
                verdict = ReviewVerdict.approve();
            }
        }
        return new Outcome(verdict, engineJson(new EngineResult(moderation, plant, secondOpinion)), errors.message(), errors.retryable());
    }

    // 판매 중 상품의 글만 수정: 글 유해 검사 · 금지어 대조만
    private Outcome reviewText(Target target) {
        Boolean textFlagged = null;
        EngineErrors errors = new EngineErrors();
        try {
            textFlagged = moderationClient.isTextFlagged(text(target));
        } catch (RuntimeException e) {
            errors.add("Moderation", e);
            log.warn("Moderation 실패(글): productId={}", target.productId(), e);
        }
        BannedTextMatcher.Match text = bannedListService.matchText(target.title(), target.description());
        ReviewVerdict verdict = judgeProvider.get().judgeText(textFlagged, text);
        ModerationResult moderation = textFlagged == null ? null : ModerationResult.textOnly(textFlagged);
        return new Outcome(verdict, engineJson(new EngineResult(moderation, null, null)), errors.message(), errors.retryable());
    }

    // 판정을 상품에 반영. 검수 버전이 같고 기대한 상태일 때만 (그사이 수정 · 삭제 · 예약됐으면 반영하지 않음)
    private void apply(Target target, Outcome outcome, ReviewStatus expected) {
        ImageReview review = imageReviewRepository.findByProductIdAndReviewVersion(target.productId(), target.reviewVersion())
                .orElse(null);
        if (review == null || review.getStatus() != expected) {
            return;   // 같은 요청이 동시에 두 번 처리됨. 먼저 끝난 쪽만 반영
        }
        ProductStatus from = expectedStatus(target.scope());
        if (isEngineError(outcome.verdict()) && outcome.retryable() && canRetry(review)) {
            // 상품 상태는 그대로. 같은 조건으로 UPDATE해 그사이 버전이 바뀌지 않았는지만 확인
            if (productRepository.applyReviewResult(target.productId(), target.reviewVersion(), from, from) == 0) {
                review.markStale();
                return;
            }
            review.markEngineError(outcome.engineResult(), outcome.errorMessage(), LocalDateTime.now(clock).plus(ENGINE_RETRY_DELAY));
            log.warn("검수 엔진 오류, {} 뒤 재처리 (재처리 {}/{}회): productId={}, reviewVersion={}, error={}",
                    ENGINE_RETRY_DELAY, review.getRetryCount(), MAX_ENGINE_RETRIES,
                    target.productId(), target.reviewVersion(), outcome.errorMessage());
            return;
        }
        ProductStatus to = switch (outcome.verdict().decision()) {
            case APPROVED -> ProductStatus.ACTIVE;
            case REJECTED -> ProductStatus.REJECTED;
            case MANUAL -> ProductStatus.REVIEW_PENDING;   // 판매 중 상품도 관리자가 볼 때까지 판매를 멈춤
        };
        // 상태가 그대로인 경우(사진 검수 관리자 확인 · 글 검사 통과)도 같은 조건으로 UPDATE해 버전이 그대로인지 확인
        if (productRepository.applyReviewResult(target.productId(), target.reviewVersion(), from, to) == 0) {
            review.markStale();
            log.info("검수 결과 반영 안 함(상품이 바뀜): productId={}, reviewVersion={}", target.productId(), target.reviewVersion());
            return;
        }
        review.complete(outcome.verdict(), outcome.engineResult(), outcome.errorMessage(), LocalDateTime.now(clock));
        if (isEngineError(outcome.verdict()) && !outcome.retryable()) {
            // 4xx는 API 키 · 권한 오류처럼 모든 상품에 걸릴 수 있어 ERROR로 남겨 알아채게 함 (#597 리뷰)
            log.error("검수 엔진 오류, 재처리 없이 관리자 확인 ({}): productId={}, reviewVersion={}, error={}",
                    noRetryReason(review, outcome), target.productId(), target.reviewVersion(), outcome.errorMessage());
        } else if (isEngineError(outcome.verdict())) {
            log.warn("검수 엔진 오류, 재처리 없이 관리자 확인 ({}): productId={}, reviewVersion={}, error={}",
                    noRetryReason(review, outcome), target.productId(), target.reviewVersion(), outcome.errorMessage());
        }
        publishResult(target, review, outcome.verdict(), from, to);
        log.info("검수 완료: productId={}, reviewVersion={}, decision={}, rejectReason={}, manualReason={}",
                target.productId(), target.reviewVersion(), outcome.verdict().decision(),
                outcome.verdict().rejectReason(), outcome.verdict().manualReason());
    }

    // 상태가 바뀔 때만 이벤트. 통과 · 반려는 결과 알림까지, 관리자 확인(판매 중 → 검수 중)은 상태 변경만
    // 판매 중 상품의 글 검사 통과는 상태가 그대로라 아무것도 보내지 않음 (판매자에게 알릴 일이 없음)
    private void publishResult(Target target, ImageReview review, ReviewVerdict verdict, ProductStatus from, ProductStatus to) {
        if (from == to) {
            return;
        }
        switch (verdict.decision()) {
            case APPROVED -> reviewResultPublisher.approved(
                    target.productId(), review.getSellerId(), target.reviewVersion(), target.title());
            case REJECTED -> reviewResultPublisher.rejected(
                    target.productId(), review.getSellerId(), target.reviewVersion(), target.title(), verdict.rejectReason(), null);
            case MANUAL -> productEventPublisher.statusChanged(target.productId());
        }
    }

    private static boolean isEngineError(ReviewVerdict verdict) {
        return verdict.decision() == ReviewDecision.MANUAL && verdict.manualReason() == ManualReason.ENGINE_ERROR;
    }

    // 재처리 횟수가 남았고 API 키가 있을 때만 (키가 없으면 다시 해도 실패하므로 바로 관리자 확인)
    private boolean canRetry(ImageReview review) {
        return review.getRetryCount() < MAX_ENGINE_RETRIES && isEngineConfigured();
    }

    // 엔진 오류를 재처리하지 않은 이유 (로그로 원인을 나눔)
    private String noRetryReason(ImageReview review, Outcome outcome) {
        if (!outcome.retryable()) {
            return "외부 API 4xx: 요청이 거부돼 다시 해도 같음";
        }
        if (!isEngineConfigured()) {
            return "API 키 없음";
        }
        return "재처리 " + review.getRetryCount() + "/" + MAX_ENGINE_RETRIES + "회 소진";
    }

    private static boolean isSpeciesMismatch(ReviewVerdict verdict) {
        return verdict.decision() == ReviewDecision.MANUAL && verdict.manualReason() == ManualReason.SPECIES_MISMATCH;
    }

    // 2차 확인 실패(키 없음 · 시간 상한 · 오류 · 한도 초과)는 null → 관리자 확인 그대로. 엔진 오류로 보지 않아 재처리하지 않음
    private List<SecondOpinionCandidate> secondOpinion(List<ImageData> images, Instant deadline, Long productId) {
        SecondOpinionIdentifier identifier = secondOpinionIdentifier.getIfAvailable();
        if (identifier == null || !identifier.isConfigured() || images == null || clock.instant().isAfter(deadline)) {
            return null;
        }
        try {
            List<SecondOpinionCandidate> candidates = identifier.identify(images);
            // 상한 직전에 시작한 호출이 상한을 넘겨 돌아오면 결과를 쓰지 않음 (늦은 결과로 자동 통과시키지 않음)
            if (clock.instant().isAfter(deadline)) {
                log.warn("품종 불일치 2차 확인이 검수 시간 상한 뒤에 끝나 관리자 확인 그대로: productId={}", productId);
                return null;
            }
            return candidates;
        } catch (RuntimeException e) {
            log.warn("품종 불일치 2차 확인 실패, 관리자 확인 그대로: productId={}, error={}", productId, e.getMessage());
            return null;
        }
    }

    private void checkTimeBudget(Instant deadline) {
        if (clock.instant().isAfter(deadline)) {
            throw new ReviewEngineException("검수 시간 상한(" + REVIEW_TIME_BUDGET + ") 초과");
        }
    }

    // 사진 검수는 검수 중 상품, 글 검사는 판매 중 상품 (Product.update)
    private static ProductStatus expectedStatus(ReviewScope scope) {
        return scope == ReviewScope.FULL ? ProductStatus.REVIEW_PENDING : ProductStatus.ACTIVE;
    }

    private static String text(Target target) {
        return target.description() == null ? target.title() : target.title() + "\n" + target.description();
    }

    private String engineJson(EngineResult result) {
        try {
            return jsonMapper.writeValueAsString(result);
        } catch (RuntimeException e) {
            log.warn("엔진 결과 JSON 변환 실패", e);
            return null;
        }
    }

    // 검수에 필요한 상품 값 (트랜잭션 밖에서 씀)
    private record Target(Long productId, int reviewVersion, ReviewScope scope, String title, String description,
                          List<String> imageUrls, SellerSpecies sellerSpecies, boolean repeatedRejections) {
    }

    private record Claimed(Long productId, int reviewVersion) {
    }

    // retryable=false: 외부 API 4xx(408 · 429 제외)가 하나라도 있으면 엔진 오류 재처리하지 않음
    private record Outcome(ReviewVerdict verdict, String engineResult, String errorMessage, boolean retryable) {

        Outcome(ReviewVerdict verdict, String engineResult, String errorMessage) {
            this(verdict, engineResult, errorMessage, true);
        }
    }

    // 단계별 외부 API 실패를 모아 image_review.error_message로 남김
    private static final class EngineErrors {

        private final List<String> messages = new ArrayList<>();
        private boolean retryable = true;

        void add(String step, RuntimeException e) {
            messages.add(step + ": " + e.getMessage());
            if (e instanceof ReviewEngineException engine && !engine.isRetryable()) {
                retryable = false;
            }
        }

        String message() {
            return messages.isEmpty() ? null : String.join(" / ", messages);
        }

        boolean retryable() {
            return retryable;
        }
    }

    // image_review.engine_result에 남길 엔진 결과 (관리자 화면 · 기준값 확인용, 실패한 단계는 null)
    // secondOpinion: 품종 불일치 2차 확인(Pl@ntNet) 후보, 부르지 않았거나 실패하면 null (#704)
    record EngineResult(ModerationResult moderation, PlantIdentification plant, List<SecondOpinionCandidate> secondOpinion) {
    }
}
