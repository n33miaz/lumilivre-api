package br.com.lumilivre.api.service;

import java.time.LocalDate;
import java.time.OffsetDateTime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import br.com.lumilivre.api.domain.policy.PenaltyPolicy;
import br.com.lumilivre.api.repository.LoanRepository;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class OverdueMarkerJob {

    private static final Logger log = LoggerFactory.getLogger(OverdueMarkerJob.class);

    private final LoanRepository loanRepository;

    /** O que vence hoje, no fuso da biblioteca, so atrasa quando o dia acaba. */
    @Transactional
    public void marcarAtrasados(LocalDate today) {
        OffsetDateTime startOfToday = today.atStartOfDay(PenaltyPolicy.LIBRARY_ZONE).toOffsetDateTime();

        int marked = loanRepository.markOverdueDueBefore(startOfToday);

        if (marked == 0) {
            log.info("OverdueMarkerJob: no loans to mark as overdue.");
            return;
        }

        log.info("OverdueMarkerJob: {} loan(s) marked as OVERDUE.", marked);
    }
}
