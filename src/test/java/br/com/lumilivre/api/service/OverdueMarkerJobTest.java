package br.com.lumilivre.api.service;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.time.LocalDate;
import java.time.OffsetDateTime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import br.com.lumilivre.api.repository.LoanRepository;

@ExtendWith(MockitoExtension.class)
class OverdueMarkerJobTest {

    @Mock
    private LoanRepository loanRepository;

    @InjectMocks
    private OverdueMarkerJob job;

    @Test
    void onlyLoansDueBeforeTodayInSaoPauloAreMarkedInOneStatement() {
        job.marcarAtrasados(LocalDate.of(2026, 5, 10));

        verify(loanRepository).markOverdueDueBefore(OffsetDateTime.parse("2026-05-10T00:00:00-03:00"));
        verifyNoMoreInteractions(loanRepository);
    }
}
