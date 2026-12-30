package com.planus.backend.domain.aifeedback.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class ConfidenceTest {

    @Nested
    @DisplayName("magnitude 기반 of(double)")
    class MagnitudeOnly {

        @Test
        void high_whenAboveThreshold() {
            assertThat(Confidence.of(4.0)).isEqualTo(Confidence.HIGH);
            assertThat(Confidence.of(5.5)).isEqualTo(Confidence.HIGH);
        }

        @Test
        void medium_whenAboveMiddleThreshold() {
            assertThat(Confidence.of(2.8)).isEqualTo(Confidence.MEDIUM);
            assertThat(Confidence.of(3.9)).isEqualTo(Confidence.MEDIUM);
        }

        @Test
        void low_whenBelowAllThresholds() {
            assertThat(Confidence.of(2.7)).isEqualTo(Confidence.LOW);
            assertThat(Confidence.of(0.0)).isEqualTo(Confidence.LOW);
        }
    }

    @Nested
    @DisplayName("magnitude + sampleSize 기반 of(double, int, int, int)")
    class WithSampleSize {

        @Test
        @DisplayName("표본 충분(n≥30)이면 magnitude대로 HIGH")
        void sufficientSamples_highAllowed() {
            assertThat(Confidence.of(4.5, 35, 30, 15)).isEqualTo(Confidence.HIGH);
        }

        @Test
        @DisplayName("표본 중간(15≤n<30)이면 magnitude가 HIGH여도 MEDIUM으로 제한")
        void mediumSamples_cappedToMedium() {
            assertThat(Confidence.of(4.5, 20, 30, 15)).isEqualTo(Confidence.MEDIUM);
        }

        @Test
        @DisplayName("표본 부족(n<15)이면 magnitude가 HIGH여도 LOW로 제한")
        void lowSamples_cappedToLow() {
            assertThat(Confidence.of(4.5, 10, 30, 15)).isEqualTo(Confidence.LOW);
        }

        @Test
        @DisplayName("magnitude가 LOW이면 표본 충분해도 LOW")
        void lowMagnitude_staysLow() {
            assertThat(Confidence.of(1.0, 50, 30, 15)).isEqualTo(Confidence.LOW);
        }

        @Test
        @DisplayName("magnitude MEDIUM + 표본 충분 → MEDIUM")
        void mediumMagnitude_sufficientSamples() {
            assertThat(Confidence.of(3.0, 35, 30, 15)).isEqualTo(Confidence.MEDIUM);
        }
    }

    @Nested
    @DisplayName("lower() — ordinal 기반 비교")
    class LowerTest {

        @Test
        @DisplayName("HIGH vs LOW → LOW")
        void highVsLow() {
            assertThat(Confidence.lower(Confidence.HIGH, Confidence.LOW)).isEqualTo(Confidence.LOW);
        }

        @Test
        @DisplayName("LOW vs HIGH → LOW")
        void lowVsHigh() {
            assertThat(Confidence.lower(Confidence.LOW, Confidence.HIGH)).isEqualTo(Confidence.LOW);
        }

        @Test
        @DisplayName("MEDIUM vs MEDIUM → MEDIUM")
        void sameLevel() {
            assertThat(Confidence.lower(Confidence.MEDIUM, Confidence.MEDIUM)).isEqualTo(Confidence.MEDIUM);
        }

        @Test
        @DisplayName("HIGH vs MEDIUM → MEDIUM")
        void highVsMedium() {
            assertThat(Confidence.lower(Confidence.HIGH, Confidence.MEDIUM)).isEqualTo(Confidence.MEDIUM);
        }

        @Test
        @DisplayName("교환법칙: lower(a, b) == lower(b, a)")
        void commutative() {
            for (Confidence a : Confidence.values()) {
                for (Confidence b : Confidence.values()) {
                    assertThat(Confidence.lower(a, b))
                            .as("lower(%s, %s) == lower(%s, %s)", a, b, b, a)
                            .isEqualTo(Confidence.lower(b, a));
                }
            }
        }

        @Test
        @DisplayName("ordinal 순서: HIGH(0) < MEDIUM(1) < LOW(2) — 역전 시 lower() 오동작")
        void ordinal_order_invariant() {
            assertThat(Confidence.HIGH.ordinal()).isLessThan(Confidence.MEDIUM.ordinal());
            assertThat(Confidence.MEDIUM.ordinal()).isLessThan(Confidence.LOW.ordinal());
        }
    }

    // ---------- #159 노출(HIGH)은 금액으로 ----------

    private static Confidence point(double mag, int n, long amount, long median) {
        return Confidence.ofAnomaly(false, mag, n, amount, amount - median, 30_000, 20_000, 30, 15);
    }

    private static Confidence trend(double mag, int n, long recent, long prior) {
        return Confidence.ofAnomaly(true, mag, n, recent, recent - prior, 30_000, 20_000, 30, 15);
    }

    @Test
    @DisplayName("#159 단발: 배수가 커도 금액이 작으면 노출하지 않는다 (라벨 X: 오락문화 15,100원, 평소의 7.5배)")
    void point_smallAmountHighRatio_notHigh() {
        assertThat(point(7.55, 10, 15_100, 2_000)).isNotEqualTo(Confidence.HIGH);
        // 기존 기준이면 HIGH였던 소액(8.9배, 표본 36)도 MEDIUM으로 내린다
        assertThat(point(8.9, 36, 17_800, 2_000)).isEqualTo(Confidence.MEDIUM);
    }

    @Test
    @DisplayName("#159 단발: 금액이 크면 표본이 30건 미만이어도 노출한다 (라벨 O: 식료품 65,000원, 표본 23)")
    void point_largeAmount_isHighRegardlessOfSampleCap() {
        assertThat(point(16.7, 23, 65_000, 3_900)).isEqualTo(Confidence.HIGH);
    }

    @Test
    @DisplayName("#159 단발: 과거 거래가 2건 미만이면 '평소'가 없어 금액만으로 올리지 않는다")
    void point_sparseHistory_notHigh() {
        assertThat(point(8.0, 1, 100_000, 0)).isNotEqualTo(Confidence.HIGH);
    }

    @Test
    @DisplayName("#159 추세: 4.9배여도 주당 증가가 1만 원대면 노출하지 않고, 1.3배라도 주당 2만 원 넘게 늘면 노출한다")
    void trend_increaseAmountDecides() {
        assertThat(trend(4.94, 14, 14_325, 2_900)).isNotEqualTo(Confidence.HIGH);
        assertThat(trend(1.32, 40, 118_365, 89_625)).isEqualTo(Confidence.HIGH);
    }

    @Test
    @DisplayName("#159 리뷰: 추세 판정은 반올림 전 증가액으로 — 주당 19,999.75원 증가는 HIGH가 아니다")
    void trend_usesUnroundedIncrease() {
        // 반올림하면 60,000 − 40,000 = 20,000원이 되어 기준을 넘는 경계 사례
        assertThat(Confidence.ofAnomaly(true, 1.5, 40, 60_000, 19_999.75, 30_000, 20_000, 30, 15))
                .isNotEqualTo(Confidence.HIGH);
        assertThat(Confidence.ofAnomaly(true, 1.5, 40, 60_000, 20_000.0, 30_000, 20_000, 30, 15))
                .isEqualTo(Confidence.HIGH);
    }
}
