package br.com.lumilivre.api.service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import br.com.lumilivre.api.domain.policy.PenaltyPolicy;
import br.com.lumilivre.api.model.JobRun;
import br.com.lumilivre.api.repository.JobRunRepository;
import lombok.RequiredArgsConstructor;

/**
 * Roda os jobs do dia na subida e de hora em hora, no máximo uma vez por dia no
 * fuso da biblioteca. O servidor dorme sem tráfego, então um horário fixo pode
 * passar sem ninguém acordado para atendê-lo.
 */
@Service
@RequiredArgsConstructor
public class DailyJobRunner {

    private static final Logger log = LoggerFactory.getLogger(DailyJobRunner.class);

    private final OverdueMarkerJob overdueMarkerJob;
    private final ReservationService reservationService;
    private final DueDateNotificationJob dueDateNotificationJob;
    private final ReaderRecordsService readerRecordsService;
    private final JobRunRepository jobRunRepository;
    private final TransactionOperations transaction;
    private final Clock clock;

    @Scheduled(fixedDelayString = "${app.jobs.interval:1h}")
    public void runDueJobs() {
        runOncePerDay("overdue-marker", overdueMarkerJob::marcarAtrasados);
        runOncePerDay("reservation-expiry", today -> reservationService.expirarReservasVencidas());
        runOncePerDay("due-date-reminder", dueDateNotificationJob::enviarLembretes);
        runOncePerDay("log-retention", today -> readerRecordsService.removeExpiredLogs(OffsetDateTime.now(clock)));
    }

    /**
     * O job e o registro do dia vão na mesma transação: se um falha, nenhum fica
     * gravado e a próxima hora tenta de novo.
     */
    private void runOncePerDay(String jobName, Consumer<LocalDate> job) {
        try {
            transaction.executeWithoutResult(status -> {
                jobRunRepository.insertIfMissing(jobName);
                Optional<JobRun> run = jobRunRepository.lockIfFree(jobName);
                OffsetDateTime now = OffsetDateTime.now(clock);
                LocalDate today = now.atZoneSameInstant(PenaltyPolicy.LIBRARY_ZONE).toLocalDate();
                if (run.isEmpty() || today.equals(run.get().getLastSuccessOn())) {
                    return;
                }
                job.accept(today);
                run.get().setLastSuccessOn(today);
                run.get().setLastSuccessAt(now);
                log.info("Daily job finished: {}", jobName);
            });
        } catch (RuntimeException e) {
            log.error("Daily job failed, next try in the next run: {}", jobName, e);
        }
    }
}
