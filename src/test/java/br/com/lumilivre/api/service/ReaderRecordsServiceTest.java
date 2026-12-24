package br.com.lumilivre.api.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.OffsetDateTime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

class ReaderRecordsServiceTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);

    @Test
    void withoutAPeriodNoLogIsRemoved() {
        assertThat(serviceKeepingLogsFor(null).removeExpiredLogs(OffsetDateTime.now())).isZero();

        verifyNoInteractions(jdbc);
    }

    /** Zero ou negativo apagaria a trilha inteira: a aplicação não sobe com esse valor. */
    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void aPeriodBelowOneDayIsRefused(int days) {
        assertThatThrownBy(() -> serviceKeepingLogsFor(days))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("retention-days");
    }

    private ReaderRecordsService serviceKeepingLogsFor(Integer days) {
        return new ReaderRecordsService(null, null, null, null, null, null, null, null, null, null, jdbc, null, days);
    }
}
