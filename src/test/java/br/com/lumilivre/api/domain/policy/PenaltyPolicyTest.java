package br.com.lumilivre.api.domain.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.OffsetDateTime;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

import br.com.lumilivre.api.enums.PenaltyCode;

class PenaltyPolicyTest {

    @ParameterizedTest
    @CsvSource({
            "0, RECORD",
            "1, RECORD",
            "2, WARNING",
            "5, WARNING",
            "6, SUSPENSION",
            "7, SUSPENSION",
            "8, BLOCK",
            "90, BLOCK",
            "91, BAN"
    })
    void calculateReturnsExpectedPenaltyForIntervalBoundaries(long daysLate, PenaltyCode expected) {
        assertThat(PenaltyPolicy.calculate(daysLate)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({
            // vence ao meio-dia e volta uma hora depois, ou no fim do mesmo dia
            "2026-05-10T12:00-03:00, 2026-05-10T13:00-03:00, 0",
            "2026-05-10T12:00-03:00, 2026-05-10T23:59-03:00, 0",
            // 23:59 em Sao Paulo ja e o dia seguinte em UTC
            "2026-05-10T15:00Z, 2026-05-11T02:59Z, 0",
            "2026-05-10T15:00Z, 2026-05-11T03:00Z, 1",
            // conta a virada do dia, nao blocos de 24 horas
            "2026-05-10T23:00-03:00, 2026-05-12T01:00-03:00, 2",
            "2026-05-10T12:00-03:00, 2026-05-20T08:00-03:00, 10",
            "2026-05-10T12:00-03:00, 2026-08-18T12:00-03:00, 100",
            "2026-05-10T12:00-03:00, 2026-05-01T12:00-03:00, 0"
    })
    void daysLateCountsCalendarDaysInTheLibraryTimeZone(OffsetDateTime dueAt, OffsetDateTime returnedAt, long expected) {
        assertThat(PenaltyPolicy.daysLate(dueAt, returnedAt)).isEqualTo(expected);
    }

    @Test
    void onlyTheHeaviestPenaltyStaysActiveWithoutEndDate() {
        OffsetDateTime now = OffsetDateTime.now();

        assertThat(PenaltyPolicy.isActive(PenaltyCode.BAN, null, now)).isTrue();
        assertThat(PenaltyPolicy.isActive(PenaltyCode.BAN, now.minusDays(1), now)).isTrue();
        assertThat(PenaltyPolicy.isActive(PenaltyCode.BLOCK, null, now)).isFalse();
        assertThat(PenaltyPolicy.isActive(PenaltyCode.BLOCK, now.minusDays(1), now)).isFalse();
        assertThat(PenaltyPolicy.isActive(PenaltyCode.BLOCK, now.plusDays(1), now)).isTrue();
        assertThat(PenaltyPolicy.isActive(null, null, now)).isFalse();
    }

    /** O registro e uma anotacao: sem data de fim, nao suspende nem bloqueia o leitor. */
    @Test
    void aRecordWithoutEndDateIsANoteThatBlocksNothing() {
        assertThat(PenaltyPolicy.suspendsReader(PenaltyCode.RECORD)).isFalse();
        assertThat(PenaltyPolicy.blocksUntilRelease(PenaltyCode.RECORD)).isFalse();
        assertThat(PenaltyPolicy.isActive(PenaltyCode.RECORD, null, OffsetDateTime.now())).isFalse();
    }

    @Test
    void calculateRejectsNegativeDaysLate() {
        assertThatThrownBy(() -> PenaltyPolicy.calculate(-1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("negative");
    }

    @Test
    void isMoreSevereAcceptsAnyCandidateWhenCurrentIsNull() {
        assertThat(PenaltyPolicy.isMoreSevere(PenaltyCode.RECORD, null)).isTrue();
    }

    @Test
    void isMoreSevereReturnsTrueOnlyForHigherSeverity() {
        assertThat(PenaltyPolicy.isMoreSevere(PenaltyCode.BLOCK, PenaltyCode.SUSPENSION)).isTrue();
        assertThat(PenaltyPolicy.isMoreSevere(PenaltyCode.WARNING, PenaltyCode.BLOCK)).isFalse();
        assertThat(PenaltyPolicy.isMoreSevere(PenaltyCode.SUSPENSION, PenaltyCode.SUSPENSION)).isFalse();
    }
}
