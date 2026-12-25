package br.com.lumilivre.api.domain.policy;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

import br.com.lumilivre.api.enums.PenaltyCode;

public final class PenaltyPolicy {

    /** Fuso da biblioteca: o servidor roda em UTC e viraria o dia tres horas antes. */
    public static final ZoneId LIBRARY_ZONE = ZoneId.of("America/Sao_Paulo");

    public static final int WARNING_DAYS = 7;
    public static final int SUSPENSION_DAYS = 15;
    public static final int BLOCK_DAYS = 30;

    private PenaltyPolicy() {}

    /** Dia da biblioteca em que o instante cai. */
    public static LocalDate libraryDay(OffsetDateTime instant) {
        return instant.atZoneSameInstant(LIBRARY_ZONE).toLocalDate();
    }

    /** Primeiro instante do dia; o dia vai dele, inclusive, ate o inicio do seguinte, exclusive. */
    public static OffsetDateTime startOfLibraryDay(LocalDate day) {
        return day.atStartOfDay(LIBRARY_ZONE).toOffsetDateTime();
    }

    /** Dias de calendario entre o vencimento e a devolucao; devolver no dia nao e atraso. */
    public static long daysLate(OffsetDateTime dueAt, OffsetDateTime returnedAt) {
        return Math.max(0, ChronoUnit.DAYS.between(libraryDay(dueAt), libraryDay(returnedAt)));
    }

    /** O registro fica so no emprestimo; os demais codigos suspendem o leitor. */
    public static boolean suspendsReader(PenaltyCode code) {
        return code != PenaltyCode.RECORD;
    }

    /** A penalidade mais grave nao tem data de fim: so a equipe libera, limpando o codigo. */
    public static boolean blocksUntilRelease(PenaltyCode code) {
        return code == PenaltyCode.BAN;
    }

    public static boolean isActive(PenaltyCode code, OffsetDateTime expiresAt, OffsetDateTime now) {
        return blocksUntilRelease(code) || (expiresAt != null && expiresAt.isAfter(now));
    }

    public static PenaltyCode calculate(long daysLate) {
        if (daysLate < 0) {
            throw new IllegalArgumentException("Days late cannot be negative: " + daysLate);
        }
        return PenaltyCode.fromDaysLate(daysLate);
    }

    public static boolean isMoreSevere(PenaltyCode candidate, PenaltyCode current) {
        if (current == null) return true;
        return candidate.getSeverity() > current.getSeverity();
    }
}
