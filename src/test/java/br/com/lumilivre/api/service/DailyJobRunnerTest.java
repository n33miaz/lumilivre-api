package br.com.lumilivre.api.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.support.TransactionOperations;

import br.com.lumilivre.api.config.SchedulingConfig;
import br.com.lumilivre.api.model.JobRun;
import br.com.lumilivre.api.repository.JobRunRepository;

@ExtendWith(MockitoExtension.class)
class DailyJobRunnerTest {

    @Mock
    private OverdueMarkerJob overdueMarker;

    @Mock
    private ReservationService reservations;

    @Mock
    private DueDateNotificationJob reminders;

    @Mock
    private ReaderRecordsService readerRecords;

    @Mock
    private JobRunRepository jobRuns;

    private final Map<String, JobRun> rows = new HashMap<>();

    @BeforeEach
    void rowsInMemory() {
        lenient().when(jobRuns.lockIfFree(anyString())).thenAnswer(invocation ->
                Optional.of(rows.computeIfAbsent(invocation.getArgument(0), JobRun::new)));
    }

    @Test
    void aLateStartRunsTheJobsOfTheDayOnceAndInOrder() {
        runAt("2026-05-10T21:00:00Z");
        // Outra subida no mesmo dia: 23:59 em Sao Paulo, ja dia 11 em UTC.
        runAt("2026-05-11T02:59:00Z");

        InOrder order = inOrder(overdueMarker, reservations, reminders, readerRecords);
        order.verify(overdueMarker).marcarAtrasados(LocalDate.of(2026, 5, 10));
        order.verify(reservations).expirarReservasVencidas();
        order.verify(reminders).enviarLembretes(OffsetDateTime.parse("2026-05-10T21:00:00Z"));
        order.verify(readerRecords).removeExpiredLogs(OffsetDateTime.parse("2026-05-10T21:00:00Z"));
        order.verifyNoMoreInteractions();
        assertThat(rows).hasSize(4);
        assertThat(rows.values()).allSatisfy(row -> {
            assertThat(row.getLastSuccessOn()).isEqualTo(LocalDate.of(2026, 5, 10));
            assertThat(row.getLastSuccessAt().toInstant()).isEqualTo(Instant.parse("2026-05-10T21:00:00Z"));
        });
    }

    @Test
    void midnightInSaoPauloOpensANewDay() {
        runAt("2026-05-11T02:59:59Z");
        runAt("2026-05-11T03:00:00Z");

        verify(overdueMarker).marcarAtrasados(LocalDate.of(2026, 5, 10));
        verify(overdueMarker).marcarAtrasados(LocalDate.of(2026, 5, 11));
        verify(reservations, times(2)).expirarReservasVencidas();
        verify(reminders).enviarLembretes(OffsetDateTime.parse("2026-05-11T02:59:59Z"));
        verify(reminders).enviarLembretes(OffsetDateTime.parse("2026-05-11T03:00:00Z"));
    }

    @Test
    void aFailedJobIsTriedAgainInTheNextHourAndDoesNotStopTheOthers() {
        doThrow(new IllegalStateException("banco indisponivel")).doNothing()
                .when(overdueMarker).marcarAtrasados(LocalDate.of(2026, 5, 10));

        runAt("2026-05-10T21:00:00Z");
        runAt("2026-05-10T22:00:00Z");
        runAt("2026-05-10T23:00:00Z");

        verify(overdueMarker, times(2)).marcarAtrasados(LocalDate.of(2026, 5, 10));
        verify(reservations).expirarReservasVencidas();
        verify(reminders).enviarLembretes(OffsetDateTime.parse("2026-05-10T21:00:00Z"));
    }

    @Test
    void aJobHeldByAnotherInstanceIsSkipped() {
        when(jobRuns.lockIfFree(anyString())).thenReturn(Optional.empty());

        runAt("2026-05-10T21:00:00Z");

        verify(jobRuns, times(4)).lockIfFree(anyString());
        verifyNoInteractions(overdueMarker, reservations, reminders, readerRecords);
    }

    @Test
    void theJobsRunWhenTheApplicationStarts() {
        context().run(context -> verify(overdueMarker, timeout(5_000)).marcarAtrasados(LocalDate.of(2026, 5, 10)));
    }

    @Test
    void theSwitchKeepsTurningEverythingOff() {
        context().withPropertyValues("app.scheduling.enabled=false", "app.jobs.interval=20ms")
                .run(context -> {
                    Thread.sleep(300);
                    verify(overdueMarker, never()).marcarAtrasados(any());
                });
    }

    private ApplicationContextRunner context() {
        return new ApplicationContextRunner()
                .withUserConfiguration(SchedulingConfig.class)
                .withBean(DailyJobRunner.class, () -> runner("2026-05-10T21:00:00Z"));
    }

    private void runAt(String instant) {
        runner(instant).runDueJobs();
    }

    private DailyJobRunner runner(String instant) {
        return new DailyJobRunner(overdueMarker, reservations, reminders, readerRecords, jobRuns,
                TransactionOperations.withoutTransaction(), Clock.fixed(Instant.parse(instant), ZoneOffset.UTC));
    }
}
