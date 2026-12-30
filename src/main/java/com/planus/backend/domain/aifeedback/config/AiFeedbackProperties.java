package com.planus.backend.domain.aifeedback.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * AI 피드백 파이프라인 설정.
 * application-aifeedback.yml 의 planus.ai.* 로 덮어쓸 수 있다.
 */
@ConfigurationProperties(prefix = "planus.ai")
public class AiFeedbackProperties {

    // ── [3] 단발 이상치 ──
    private double pointZ = 3.5;
    private double pointFrac = 0.05;
    private long pointMin = 10_000;
    private double sparseFrac = 0.80;
    private long sparseMin = 80_000;
    private double lowSpreadMult = 4.0;
    /** 이중 분포(bimodal) 카테고리: baseline 계산 시 bimodalMin 미만 거래를 제외한다. 식대(7)가 기본값. */
    private int[] bimodalCategories = {7};
    /** bimodal 카테고리의 baseline 제외 하한 (원). 카페급 소액 거래를 baseline에서 걸러낸다. */
    private long bimodalMin = 6_000;

    // ── [3] 주간 추세(4+4 대칭 윈도우) — 고빈도 카테고리만 ──
    private double trendRatio = 1.40;
    private double trendFrac = 0.06;
    private int[] highFreqCategories = {1, 7, 4, 5};

    // ── 기준선 ──
    private int baselineWeeks = 8;
    private int minWeeks = 4;

    // ── [1.5] 활동성 가드 ──
    private double activityThreshold = 0.50;

    // ── [3] 이상치 신뢰도 표본 기준 ──
    private int confHighMinSamples = 30;
    private int confMediumMinSamples = 15;
    /**
     * 단발 이상치를 HIGH(사용자에게 노출)로 올리는 거래 금액 하한 (#159). 사람 라벨에서 '알려줄 만함'을 가른 것은 배수가 아니라 금액이었다:
     * 평소의 7배라도 1만 5천 원이면 잔소리, 2만 8천 원 이상이면 알려줄 만함.
     */
    private long pointHighMinWon = 30_000;
    /** 추세 이상치를 HIGH로 올리는 주당 증가액 하한(최근 2주 평균 − 그 앞 4주 평균) (#159). */
    private long trendHighMinIncreaseWon = 20_000;
    /**
     * 확정 요건(1.4배, 2주 연속)을 못 채워도 이 배수 이상이고 주당 증가액이 {@link #trendHighMinIncreaseWon} 이상이면 추세로 본다 (#159).
     * 식대처럼 금액이 큰 카테고리는 1.3배만 늘어도 주당 수만 원이다.
     */
    private double trendNotableRatio = 1.25;

    // ── [6] 절약 액션 ──
    private double reductionRatio = 0.50;
    /** 사용자의 거절 반응(줄이고 싶지 않아요 등)이 효력을 갖는 기간(개월). 지나면 다시 제안 대상이 된다 (#141). */
    private int rejectionExpiryMonths = 3;
    /**
     * 줄일 금액이 이 값 미만인 액션은 만들지 않는다 (#143 홀드아웃: "숙박여행에서 524원 줄이기" 같은 액션이 5개까지 생겨 문장에 다 담을 수 없음).
     */
    private long minActionWon = 5_000;
    /** 줄일 금액이 저축 갭의 이 비율 미만인 액션은 만들지 않는다 (#143). */
    private double minActionGapRatio = 0.05;

    // ── [3.5] 메모 질문 큐 ──
    private int weeklyQuestionCap = 3;
    /** 메모 질문 큐 적재 임계: 중앙값 대비 배수(mag) 기준. pointZ(z-score 임계)와 단위가 다름. */
    private double memoMinMagnitude = 4.0;

    // ── 월말 검증 배치 ──
    private String monthEndCron = "0 0 3 1 * *";

    // ── 카테고리 속성 (2단 레이어: 시스템 기본) ──
    private CategoryProperties category = new CategoryProperties();

    /**
     * 카테고리 속성 설정 (2단 레이어의 시스템 기본값).
     *
     * <ul>
     *   <li>{@code essential} — 필수 지출 카테고리 (의료, 교육 등). 절약 제안 대상에서 제외.
     *   <li>{@code semiEssential} — 준필수 지출 카테고리 (식료품, 교통 등). 제안 순위 하락.
     *   <li>{@code spikeProne} — 스파이크성 카테고리 (의료, 경조사 등). 단발 이상치 탐지에서 제외.
     * </ul>
     *
     * <p>사용자별 오버라이드는 {@code user_profile.sensitive_areas}(DB)로 관리한다.
     */
    public static class CategoryProperties {
        private List<Long> essential = List.of(3L, 6L);
        private List<Long> semiEssential = List.of(1L, 2L, 9L);
        private List<Long> spikeProne = List.of(8L);

        public List<Long> getEssential() {
            return essential;
        }

        public void setEssential(List<Long> v) {
            essential = v;
        }

        public List<Long> getSemiEssential() {
            return semiEssential;
        }

        public void setSemiEssential(List<Long> v) {
            semiEssential = v;
        }

        public List<Long> getSpikeProne() {
            return spikeProne;
        }

        public void setSpikeProne(List<Long> v) {
            spikeProne = v;
        }
    }

    // getters/setters
    public double getPointZ() {
        return pointZ;
    }

    public void setPointZ(double v) {
        pointZ = v;
    }

    public double getPointFrac() {
        return pointFrac;
    }

    public void setPointFrac(double v) {
        pointFrac = v;
    }

    public long getPointMin() {
        return pointMin;
    }

    public void setPointMin(long v) {
        pointMin = v;
    }

    public double getSparseFrac() {
        return sparseFrac;
    }

    public void setSparseFrac(double v) {
        sparseFrac = v;
    }

    public long getSparseMin() {
        return sparseMin;
    }

    public void setSparseMin(long v) {
        sparseMin = v;
    }

    public double getLowSpreadMult() {
        return lowSpreadMult;
    }

    public void setLowSpreadMult(double v) {
        lowSpreadMult = v;
    }

    public int[] getBimodalCategories() {
        return bimodalCategories;
    }

    public void setBimodalCategories(int[] v) {
        bimodalCategories = v;
    }

    public long getBimodalMin() {
        return bimodalMin;
    }

    public void setBimodalMin(long v) {
        bimodalMin = v;
    }

    /** 이중 분포 카테고리 여부: baseline 계산 시 bimodalMin 미만 거래를 제외해야 하면 true. */
    public boolean isBimodal(int categoryId) {
        for (int c : bimodalCategories) if (c == categoryId) return true;
        return false;
    }

    public double getTrendRatio() {
        return trendRatio;
    }

    public void setTrendRatio(double v) {
        trendRatio = v;
    }

    public double getTrendFrac() {
        return trendFrac;
    }

    public void setTrendFrac(double v) {
        trendFrac = v;
    }

    public int[] getHighFreqCategories() {
        return highFreqCategories;
    }

    public void setHighFreqCategories(int[] v) {
        highFreqCategories = v;
    }

    public int getBaselineWeeks() {
        return baselineWeeks;
    }

    /**
     * 과거 비교 기간(주). 조회 범위가 이 값으로 정해지므로 피드백의 '평소'(직전 4주 평균, #144)를 계산하려면 4주 이상이어야 한다.
     */
    public void setBaselineWeeks(int v) {
        if (v < 4) throw new IllegalArgumentException("baseline-weeks는 4 이상이어야 합니다 (직전 4주 평균 계산): " + v);
        baselineWeeks = v;
    }

    public int getMinWeeks() {
        return minWeeks;
    }

    public void setMinWeeks(int v) {
        minWeeks = v;
    }

    public double getActivityThreshold() {
        return activityThreshold;
    }

    public void setActivityThreshold(double v) {
        activityThreshold = v;
    }

    public int getConfHighMinSamples() {
        return confHighMinSamples;
    }

    public void setConfHighMinSamples(int v) {
        confHighMinSamples = v;
    }

    public int getConfMediumMinSamples() {
        return confMediumMinSamples;
    }

    public void setConfMediumMinSamples(int v) {
        confMediumMinSamples = v;
    }

    public long getPointHighMinWon() {
        return pointHighMinWon;
    }

    public void setPointHighMinWon(long v) {
        pointHighMinWon = v;
    }

    public long getTrendHighMinIncreaseWon() {
        return trendHighMinIncreaseWon;
    }

    public void setTrendHighMinIncreaseWon(long v) {
        trendHighMinIncreaseWon = v;
    }

    public double getTrendNotableRatio() {
        return trendNotableRatio;
    }

    public void setTrendNotableRatio(double v) {
        trendNotableRatio = v;
    }

    public double getReductionRatio() {
        return reductionRatio;
    }

    public void setReductionRatio(double v) {
        reductionRatio = v;
    }

    public int getRejectionExpiryMonths() {
        return rejectionExpiryMonths;
    }

    public void setRejectionExpiryMonths(int v) {
        if (v < 1) throw new IllegalArgumentException("rejection-expiry-months는 1 이상이어야 합니다: " + v);
        rejectionExpiryMonths = v;
    }

    public long getMinActionWon() {
        return minActionWon;
    }

    public void setMinActionWon(long v) {
        if (v < 0) throw new IllegalArgumentException("min-action-won은 0 이상이어야 합니다: " + v);
        minActionWon = v;
    }

    public double getMinActionGapRatio() {
        return minActionGapRatio;
    }

    public void setMinActionGapRatio(double v) {
        if (v < 0 || v >= 1) throw new IllegalArgumentException("min-action-gap-ratio는 0 이상 1 미만이어야 합니다: " + v);
        minActionGapRatio = v;
    }

    public int getWeeklyQuestionCap() {
        return weeklyQuestionCap;
    }

    public void setWeeklyQuestionCap(int v) {
        weeklyQuestionCap = v;
    }

    public double getMemoMinMagnitude() {
        return memoMinMagnitude;
    }

    public void setMemoMinMagnitude(double v) {
        memoMinMagnitude = v;
    }

    public String getMonthEndCron() {
        return monthEndCron;
    }

    public void setMonthEndCron(String v) {
        monthEndCron = v;
    }

    public CategoryProperties getCategory() {
        return category;
    }

    public void setCategory(CategoryProperties v) {
        category = v;
    }
}
