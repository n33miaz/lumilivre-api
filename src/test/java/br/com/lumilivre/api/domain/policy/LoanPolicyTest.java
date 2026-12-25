package br.com.lumilivre.api.domain.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.time.OffsetDateTime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import br.com.lumilivre.api.domain.policy.LoanPolicy.LoanPolicyViolationException;
import br.com.lumilivre.api.enums.LoanStatus;

class LoanPolicyTest {

    @Test
    void validateNewLoanAllowsReaderWithoutActivePenaltyBelowLimit() {
        assertThatCode(() -> LoanPolicy.validateNewLoan(LoanPolicy.MAX_ACTIVE_LOANS - 1, null))
                .doesNotThrowAnyException();
    }

    @Test
    void validateNewLoanAllowsExpiredPenalty() {
        assertThatCode(() -> LoanPolicy.validateNewLoan(0, OffsetDateTime.now().minusMinutes(1)))
                .doesNotThrowAnyException();
    }

    @Test
    void validateNewLoanRejectsActivePenalty() {
        assertThatThrownBy(() -> LoanPolicy.validateNewLoan(0, OffsetDateTime.now().plusMinutes(1)))
                .isInstanceOf(LoanPolicyViolationException.class)
                .hasMessage("loan.policy-violation.active-penalty");
    }

    @Test
    void validateNewLoanRejectsLimitBoundary() {
        assertThatThrownBy(() -> LoanPolicy.validateNewLoan(LoanPolicy.MAX_ACTIVE_LOANS, null))
                .isInstanceOf(LoanPolicyViolationException.class)
                .hasMessage("loan.policy-violation.max-active-loans-reached");
    }

    @Test
    void validateNewLoanRejectsAboveLimit() {
        assertThatThrownBy(() -> LoanPolicy.validateNewLoan(LoanPolicy.MAX_ACTIVE_LOANS + 1, null))
                .isInstanceOf(LoanPolicyViolationException.class)
                .hasMessage("loan.policy-violation.max-active-loans-reached");
    }

    @Test
    void renewalPolicyMatchesPlannedLimits() {
        assertThat(LoanPolicy.MAX_RENEWALS).isEqualTo(2);
        assertThat(LoanPolicy.RENEWAL_DAYS).isEqualTo(14);
    }

    @ParameterizedTest
    @CsvSource({
            // vence as 09:00 e as 22:00 do dia 24 em Sao Paulo; a segunda ja e dia 25 em UTC
            "2026-03-24T12:00:00Z, 2026-03-23, ACTIVE",
            "2026-03-24T12:00:00Z, 2026-03-24, ACTIVE",
            "2026-03-24T12:00:00Z, 2026-03-25, OVERDUE",
            "2026-03-25T01:00:00Z, 2026-03-24, ACTIVE",
            "2026-03-25T01:00:00Z, 2026-03-25, OVERDUE"
    })
    void aLoanIsOverdueOnlyAfterItsLibraryDayEnds(OffsetDateTime dueAt, LocalDate today, LoanStatus expected) {
        assertThat(LoanPolicy.openStatus(dueAt, today)).isEqualTo(expected);
        assertThat(LoanPolicy.currentStatus(LoanStatus.ACTIVE, dueAt, today)).isEqualTo(expected);
        assertThat(LoanPolicy.currentStatus(LoanStatus.OVERDUE, dueAt, today)).isEqualTo(LoanStatus.OVERDUE);
        assertThat(LoanPolicy.currentStatus(LoanStatus.COMPLETED, dueAt, today)).isEqualTo(LoanStatus.COMPLETED);
        // As consultas comparam com o inicio do dia: tem de dar no mesmo.
        assertThat(dueAt.isBefore(PenaltyPolicy.startOfLibraryDay(today))).isEqualTo(expected == LoanStatus.OVERDUE);
    }

    @Test
    void validateNotOverdueRefusesTheMarkedAndThePastDueLoan() {
        OffsetDateTime dueAt = OffsetDateTime.parse("2026-03-24T12:00:00Z");
        LocalDate dueDay = LocalDate.of(2026, 3, 24);

        assertThatCode(() -> LoanPolicy.validateNotOverdue(LoanStatus.ACTIVE, dueAt, dueDay))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> LoanPolicy.validateNotOverdue(LoanStatus.ACTIVE, dueAt, dueDay.plusDays(1)))
                .hasMessage("loan.policy-violation.overdue-loans-pending");
        assertThatThrownBy(() -> LoanPolicy.validateNotOverdue(LoanStatus.OVERDUE, dueAt, dueDay))
                .hasMessage("loan.policy-violation.overdue-loans-pending");
    }

    @Test
    void validateRenewalAllowsUntilLimitBoundary() {
        assertThatCode(() -> LoanPolicy.validateRenewal(LoanPolicy.MAX_RENEWALS - 1, false, null))
                .doesNotThrowAnyException();
    }

    @Test
    void validateRenewalAllowsExpiredPenalty() {
        assertThatCode(() -> LoanPolicy.validateRenewal(0, false, OffsetDateTime.now().minusMinutes(1)))
                .doesNotThrowAnyException();
    }

    @Test
    void validateRenewalRejectsActivePenalty() {
        OffsetDateTime penaltyExpiry = OffsetDateTime.now().plusDays(2);

        assertThatThrownBy(() -> LoanPolicy.validateRenewal(0, false, penaltyExpiry))
                .isInstanceOf(LoanPolicyViolationException.class)
                .hasMessage("loan.renewal.active-penalty")
                .satisfies(error -> {
                    LoanPolicyViolationException violation = (LoanPolicyViolationException) error;
                    assertThat(violation.hasI18nKey()).isTrue();
                    assertThat(violation.getMessageKey()).isEqualTo("loan.renewal.active-penalty");
                    assertThat(violation.getMessageArgs()).containsExactly(penaltyExpiry.toLocalDate());
                });
    }

    @Test
    void validateRenewalRejectsUsedLimit() {
        assertThatThrownBy(() -> LoanPolicy.validateRenewal(LoanPolicy.MAX_RENEWALS, false, null))
                .isInstanceOf(LoanPolicyViolationException.class)
                .hasMessage("loan.renewal.limit-reached");
    }

    @Test
    void validateRenewalRejectsQueuedReservationFromOtherReader() {
        assertThatThrownBy(() -> LoanPolicy.validateRenewal(0, true, null))
                .isInstanceOf(LoanPolicyViolationException.class)
                .hasMessage("loan.renewal.queued-reservation");
    }
}
