package br.com.lumilivre.api.service;

import static br.com.lumilivre.api.config.CacheNames.DASHBOARD_LOAN_REQUESTS;
import static br.com.lumilivre.api.config.CacheNames.MOBILE_RECOMMENDATIONS;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

import br.com.lumilivre.api.domain.policy.PenaltyPolicy;
import br.com.lumilivre.api.dto.common.LocalizedEnum;
import br.com.lumilivre.api.dto.loan.LoanResponse;
import br.com.lumilivre.api.dto.loanrequest.LoanRequestResponse;
import br.com.lumilivre.api.dto.reader.ReaderResponse;
import br.com.lumilivre.api.dto.reservation.ReservationResponse;
import br.com.lumilivre.api.exception.custom.BusinessRuleException;
import br.com.lumilivre.api.exception.custom.ResourceNotFoundException;
import br.com.lumilivre.api.mapper.LoanMapper;
import br.com.lumilivre.api.mapper.LoanRequestMapper;
import br.com.lumilivre.api.mapper.ReaderMapper;
import br.com.lumilivre.api.mapper.ReservationMapper;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.repository.LoanRepository;
import br.com.lumilivre.api.repository.LoanRequestRepository;
import br.com.lumilivre.api.repository.ReaderRepository;
import br.com.lumilivre.api.repository.ReservationRepository;
import br.com.lumilivre.api.security.Auditable;
import br.com.lumilivre.api.service.infra.storage.StorageBucket;
import br.com.lumilivre.api.service.infra.storage.StorageProvider;

/**
 * Dados pessoais do leitor: entregar uma cópia, apagar mantendo os empréstimos
 * para as estatísticas, e limitar por quanto tempo as trilhas guardam registros.
 */
@Service
public class ReaderRecordsService {

    private static final Logger log = LoggerFactory.getLogger(ReaderRecordsService.class);

    /** Gravado no banco, então não depende do idioma de quem fez o pedido. */
    static final String ANONYMIZED_NAME = "Leitor anonimizado";

    private static final int LOG_BATCH_SIZE = 1000;

    private final ReaderRepository readerRepository;
    private final LoanRepository loanRepository;
    private final LoanRequestRepository loanRequestRepository;
    private final ReservationRepository reservationRepository;
    private final ReaderMapper readerMapper;
    private final LoanMapper loanMapper;
    private final LoanRequestMapper loanRequestMapper;
    private final ReservationMapper reservationMapper;
    private final ReservationService reservationService;
    private final StorageProvider storageProvider;
    private final JdbcTemplate jdbc;
    private final TransactionOperations transaction;
    private final Integer logRetentionDays;

    public ReaderRecordsService(ReaderRepository readerRepository, LoanRepository loanRepository,
            LoanRequestRepository loanRequestRepository, ReservationRepository reservationRepository,
            ReaderMapper readerMapper, LoanMapper loanMapper, LoanRequestMapper loanRequestMapper,
            ReservationMapper reservationMapper, ReservationService reservationService,
            StorageProvider storageProvider, JdbcTemplate jdbc, TransactionOperations transaction,
            @Value("${lumilivre.logs.retention-days:}") Integer logRetentionDays) {
        if (logRetentionDays != null && logRetentionDays < 1) {
            throw new IllegalArgumentException("lumilivre.logs.retention-days must be empty or at least 1");
        }
        this.readerRepository = readerRepository;
        this.loanRepository = loanRepository;
        this.loanRequestRepository = loanRequestRepository;
        this.reservationRepository = reservationRepository;
        this.readerMapper = readerMapper;
        this.loanMapper = loanMapper;
        this.loanRequestMapper = loanRequestMapper;
        this.reservationMapper = reservationMapper;
        this.reservationService = reservationService;
        this.storageProvider = storageProvider;
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.logRetentionDays = logRetentionDays;
    }

    public record ReaderExport(OffsetDateTime generatedAt, Registration registration, Contact contact,
            List<LoanResponse> loans, List<LoanRequestResponse> requests, List<ReservationResponse> reservations,
            Penalties penalties) {
    }

    public record Registration(String registrationNumber, String fullName, String cpf, LocalDate birthDate,
            String avatarUrl, String courseName, String studyShiftName, String academicModuleName,
            String readerCategory, OffsetDateTime createdAt) {
    }

    public record Contact(String email, String phoneNumber, String postalCode, String street, Integer streetNumber,
            String addressComplement, String district, String city, String stateCode) {
    }

    public record Penalties(LocalizedEnum current, OffsetDateTime expiresAt, List<LoanPenalty> fromLoans) {
    }

    public record LoanPenalty(UUID loanId, LocalizedEnum penalty, OffsetDateTime dueAt, OffsetDateTime returnedAt) {
    }

    /** O pedido de anonimização repete a matrícula, para não atingir o leitor errado. */
    public record AnonymizeConfirmation(String registrationNumber) {
    }

    @Transactional(readOnly = true)
    public ReaderExport export(String registrationNumber, Locale locale) {
        Reader reader = readerRepository.findByRegistrationNumber(registrationNumber)
                .orElseThrow(() -> ResourceNotFoundException.ofKey("reader.not-found"));
        ReaderResponse data = readerMapper.toResponse(reader, locale);
        List<LoanResponse> loans = loanRepository.findByReader_RegistrationNumber(registrationNumber).stream()
                .map(loan -> loanMapper.toResponse(loan, locale))
                .toList();

        return new ReaderExport(
                OffsetDateTime.now(),
                new Registration(data.getRegistrationNumber(), data.getFullName(), data.getCpf(),
                        data.getBirthDate(), data.getAvatarUrl(), data.getCourseName(), data.getStudyShiftName(),
                        data.getAcademicModuleName(), data.getReaderCategory(), data.getCreatedAt()),
                new Contact(data.getEmail(), data.getPhoneNumber(), data.getPostalCode(), data.getStreet(),
                        data.getStreetNumber(), data.getAddressComplement(), data.getDistrict(), data.getCity(),
                        data.getStateCode()),
                loans,
                loanRequestRepository.findByReader_RegistrationNumberOrderByRequestedAtDesc(registrationNumber)
                        .stream().map(request -> loanRequestMapper.toResponse(request, locale)).toList(),
                reservationRepository.findByReader_RegistrationNumberOrderByCreatedAtDesc(registrationNumber)
                        .stream().map(reservation -> reservationMapper.toResponse(reservation, locale)).toList(),
                new Penalties(data.getPenaltyCode(), data.getPenaltyExpiresAt(), loans.stream()
                        .filter(loan -> loan.getPenaltyCode() != null)
                        .map(loan -> new LoanPenalty(loan.getId(), loan.getPenaltyCode(), loan.getDueAt(),
                                loan.getReturnedAt()))
                        .toList()));
    }

    /**
     * Apaga os dados pessoais e a conta. A matrícula fica, porque é ela que liga os
     * empréstimos terminados às estatísticas. Repetir o pedido não muda nada.
     *
     * <p>Sem {@code @Transactional}: a remoção da foto pode levar segundos e não
     * deve segurar uma conexão. O endereço da foto só sai do banco depois que o
     * arquivo saiu do storage; se a remoção falhar, repetir o pedido termina o
     * trabalho.
     */
    @Auditable(action = "READER_ANONYMIZED", targetParam = "#registrationNumber")
    @CacheEvict(value = {DASHBOARD_LOAN_REQUESTS, MOBILE_RECOMMENDATIONS}, allEntries = true)
    public void anonymize(String registrationNumber, String confirmation) {
        if (!registrationNumber.equals(confirmation)) {
            throw BusinessRuleException.ofKey("reader.anonymize.confirmation-mismatch");
        }
        String photo = transaction.execute(status -> erase(registrationNumber));
        while (photo != null) {
            String removed = photo;
            try {
                storageProvider.delete(removed, StorageBucket.AVATARS);
            } catch (RuntimeException e) {
                log.error("Photo of an anonymized reader left in the storage", e);
                throw BusinessRuleException.ofKey("reader.anonymize.photo-not-removed");
            }
            photo = transaction.execute(status -> forgetPhoto(registrationNumber, removed));
        }
    }

    private record Identity(UUID id, String fullName, String cpf, String phone, String email, String accountEmail,
            String photo) {
    }

    /** @return o endereço da foto que ainda precisa sair do storage, ou {@code null} */
    private String erase(String registrationNumber) {
        Identity reader = lock(registrationNumber);
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM loan WHERE reader_id = ? AND status IN ('ACTIVE', 'OVERDUE'))",
                Boolean.class, reader.id()))) {
            throw BusinessRuleException.ofKey("reader.anonymize.open-loan");
        }

        cancelOpenRequests(reader.id());
        // Preferência não tem valor institucional e sai com a pessoa (ver V8).
        jdbc.update("DELETE FROM book_interest WHERE reader_id = ?", reader.id());
        // Sem a conta nenhum token emitido é aceito; o link de senha cai em cascata.
        jdbc.update("DELETE FROM app_user WHERE reader_id = ?", reader.id());
        eraseFromMessagesAndLogs(reader, registrationNumber);
        // Só escreve se houver o que apagar: o trigger da tabela marcaria uma alteração a cada repetição.
        jdbc.update("""
                UPDATE reader SET full_name = ?, cpf = NULL, email = NULL, phone_number = NULL, birth_date = NULL,
                       postal_code = NULL, street = NULL, street_number = NULL, address_complement = NULL,
                       district = NULL, city = NULL, state_code = NULL
                WHERE id = ? AND (full_name <> ? OR num_nonnulls(cpf, email, phone_number, birth_date, postal_code,
                       street, street_number, address_complement, district, city, state_code) > 0)
                """, ANONYMIZED_NAME, reader.id(), ANONYMIZED_NAME);
        return reader.photo();
    }

    /**
     * {@code FOR UPDATE} em SQL, e não a trava do JPA: só ele espera um empréstimo
     * que outro balcão ainda está gravando para este leitor.
     */
    private Identity lock(String registrationNumber) {
        List<UUID> locked = jdbc.queryForList(
                "SELECT id FROM reader WHERE registration_number = ? FOR UPDATE", UUID.class, registrationNumber);
        if (locked.isEmpty()) {
            throw ResourceNotFoundException.ofKey("reader.not-found");
        }
        return jdbc.queryForObject("""
                SELECT r.id, r.full_name, r.cpf, r.phone_number, r.email, u.email AS account_email, r.avatar_url
                FROM reader r LEFT JOIN app_user u ON u.reader_id = r.id WHERE r.id = ?
                """,
                (rs, row) -> new Identity(rs.getObject("id", UUID.class), rs.getString("full_name"),
                        rs.getString("cpf"), rs.getString("phone_number"), rs.getString("email"),
                        rs.getString("account_email"), rs.getString("avatar_url")),
                locked.get(0));
    }

    private void cancelOpenRequests(UUID readerId) {
        jdbc.update("UPDATE loan_request SET status = 'CANCELLED' WHERE reader_id = ? AND status = 'PENDING'",
                readerId);
        List<UUID> released = jdbc.queryForList(
                "SELECT book_id FROM reservation WHERE reader_id = ? AND status = 'READY'", UUID.class, readerId);
        jdbc.update("UPDATE reservation SET status = 'CANCELLED' WHERE reader_id = ? AND status IN ('WAITING', 'READY')",
                readerId);
        // O exemplar separado para este leitor passa a quem espera, como na reserva que expira.
        released.forEach(reservationService::notificarProximoDaFila);
    }

    /**
     * E-mails guardam o destinatário, e a trilha de acessos guarda o que foi
     * digitado no login: e-mail, CPF ou telefone, com ou sem pontuação. A linha da
     * trilha fica, com a matrícula no lugar.
     */
    private void eraseFromMessagesAndLogs(Identity reader, String registrationNumber) {
        Stream.of(reader.email(), reader.accountEmail()).filter(ReaderRecordsService::hasText).distinct()
                .forEach(email -> {
                    jdbc.update("DELETE FROM outbox_event WHERE lower(recipient_email) = lower(?)", email);
                    forgetInErrors(email);
                });
        if (hasText(reader.cpf())) {
            forgetInErrors(reader.cpf());
        }
        Stream.of(reader.fullName(), reader.email(), reader.accountEmail(), reader.cpf(), reader.phone())
                .filter(ReaderRecordsService::hasText)
                .filter(value -> !value.equals(ANONYMIZED_NAME) && !value.equalsIgnoreCase(registrationNumber))
                .distinct()
                .forEach(value -> replaceInLogs("lower(trim(%s)) = lower(trim(?))", value, registrationNumber));
        Stream.of(reader.cpf(), reader.phone()).filter(Objects::nonNull)
                .map(value -> value.replaceAll("\\D", ""))
                .filter(digits -> digits.length() >= 8)
                .distinct()
                .forEach(digits -> replaceInLogs(
                        "%1$s ~ '^[0-9 ().+/-]+$' AND regexp_replace(%1$s, '[^0-9]', '', 'g') = ?",
                        digits, registrationNumber));
    }

    private void replaceInLogs(String condition, String value, String replacement) {
        for (String table : List.of("access_log", "audit_log")) {
            for (String column : List.of("actor", "target_id")) {
                jdbc.update("UPDATE " + table + " SET " + column + " = ? WHERE " + condition.formatted(column),
                        replacement, value);
            }
        }
    }

    /** Linhas antigas podem trazer a mensagem do banco, que cita o valor recusado. */
    private void forgetInErrors(String value) {
        for (String table : List.of("access_log", "audit_log")) {
            jdbc.update("UPDATE " + table + " SET error_message = NULL WHERE strpos(lower(error_message), lower(?)) > 0",
                    value);
        }
    }

    /** @return uma foto enviada durante a remoção, que também precisa sair, ou {@code null} */
    private String forgetPhoto(String registrationNumber, String removed) {
        Identity reader = lock(registrationNumber);
        if (!removed.equals(reader.photo())) {
            return reader.photo();
        }
        jdbc.update("UPDATE reader SET avatar_url = NULL WHERE id = ?", reader.id());
        return null;
    }

    /**
     * Na subida e a cada intervalo, como os jobs do dia: o servidor dorme sem
     * tráfego. Fica fora do {@link DailyJobRunner} para cada lote ter o próprio
     * commit; rodar de novo no mesmo dia não encontra nada para apagar.
     */
    @Scheduled(fixedDelayString = "${app.jobs.interval:1h}")
    public void removeExpiredLogs() {
        removeExpiredLogs(OffsetDateTime.now());
    }

    /**
     * Remove das duas trilhas o que passou do prazo configurado; sem prazo, nada
     * sai. O dia do limite fica inteiro, no fuso da biblioteca, para o resultado
     * não depender da hora em que o job roda.
     *
     * @return quantas linhas saíram
     */
    public int removeExpiredLogs(OffsetDateTime now) {
        if (logRetentionDays == null) {
            return 0;
        }
        OffsetDateTime firstKept = now.atZoneSameInstant(PenaltyPolicy.LIBRARY_ZONE).toLocalDate()
                .minusDays(logRetentionDays).atStartOfDay(PenaltyPolicy.LIBRARY_ZONE).toOffsetDateTime();
        int removed = removeBefore("access_log", firstKept) + removeBefore("audit_log", firstKept);
        if (removed > 0) {
            log.info("Log retention: {} row(s) older than {} day(s) removed.", removed, logRetentionDays);
        }
        return removed;
    }

    /** Lotes pequenos: cada um termina logo e não segura a tabela em uso. */
    private int removeBefore(String table, OffsetDateTime firstKept) {
        int total = 0;
        int removed;
        do {
            removed = jdbc.update("DELETE FROM " + table + " WHERE id IN (SELECT id FROM " + table
                    + " WHERE occurred_at < ? ORDER BY occurred_at LIMIT " + LOG_BATCH_SIZE + ")", firstKept);
            total += removed;
        } while (removed == LOG_BATCH_SIZE);
        return total;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
