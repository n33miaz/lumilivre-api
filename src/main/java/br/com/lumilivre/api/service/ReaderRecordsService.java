package br.com.lumilivre.api.service;

import static br.com.lumilivre.api.config.CacheNames.DASHBOARD_LOAN_REQUESTS;
import static br.com.lumilivre.api.config.CacheNames.MOBILE_RECOMMENDATIONS;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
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

    private static final String FAILED_SIGN_IN =
            "event = 'LOGIN_FAILED' AND COALESCE(actor_role, 'ANONYMOUS') = 'ANONYMOUS'";
    private static final String READER_SESSION = "actor_role = 'ROLE_READER'";
    private static final String ACTION_ON_A_PERSON = "starts_with(action, 'READER_') OR starts_with(action, 'USER_')"
            + " OR action IN ('LOAN_CREATED', 'REQUEST_CREATED', 'RESERVATION_CREATED')";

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
        String photo = eraseWhenFree(registrationNumber).photo();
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

    /**
     * Duas anonimizações não esperam uma pela outra: o próximo da fila só é avisado
     * com o livro travado, e quem está apagando esse leitor teria travado o mesmo
     * livro antes. Se outra alteração fechar um ciclo e o banco desfizer esta, nada
     * foi apagado, e a resposta é a de uma alteração simultânea (409), que pode ser
     * repetida.
     */
    private Erased eraseWhenFree(String registrationNumber) {
        try {
            Optional<Erased> erased;
            do {
                // Espera quem está usando o leitor sem segurar nenhum livro.
                transaction.executeWithoutResult(status -> lock(registrationNumber));
                erased = transaction.execute(status -> erase(registrationNumber));
            } while (erased.isEmpty());
            return erased.get();
        } catch (PessimisticLockingFailureException e) {
            throw new OptimisticLockingFailureException("reader changed during the erasure", e);
        }
    }

    /** Só a anonimização grava este nome, então ele é a marca de que ela aconteceu. */
    static boolean wasErased(String fullName) {
        return ANONYMIZED_NAME.equals(fullName);
    }

    /**
     * Recusa gravar algo novo para um leitor já anonimizado. A leitura espera uma
     * anonimização em andamento e, até o commit, segura a próxima; é a mesma trava
     * da chave estrangeira, então não disputa com empréstimos nem devoluções.
     */
    static void refuseErased(JdbcTemplate jdbc, UUID readerId) {
        if (jdbc.queryForList("SELECT full_name FROM reader WHERE id = ? FOR KEY SHARE", String.class, readerId)
                .stream().anyMatch(ReaderRecordsService::wasErased)) {
            throw alreadyErased();
        }
    }

    static BusinessRuleException alreadyErased() {
        return BusinessRuleException.ofKey("reader.anonymize.already-erased");
    }

    private record Identity(UUID id, String fullName, String cpf, String phone, String email, String photo) {
    }

    /** @param photo endereço da foto que ainda precisa sair do storage, ou {@code null} */
    private record Erased(String photo) {
    }

    /**
     * Trava primeiro os livros das reservas abertas e só depois o leitor, na ordem
     * da fila de reservas. Um empréstimo pode já segurar o leitor e esperar o livro,
     * então aqui o leitor nunca é esperado com um livro na mão.
     *
     * @return vazio, sem nada gravado, quando é preciso tentar de novo: o leitor está
     *         em uso ou ganhou uma reserva depois da leitura dos livros
     */
    private Optional<Erased> erase(String registrationNumber) {
        List<UUID> books = booksWithOpenReservations(registrationNumber);
        books.forEach(reservationRepository::lockBook);
        List<UUID> free = jdbc.queryForList(
                "SELECT id FROM reader WHERE registration_number = ? FOR UPDATE SKIP LOCKED", UUID.class,
                registrationNumber);
        if (free.isEmpty() || !books.containsAll(booksWithOpenReservations(registrationNumber))) {
            return Optional.empty();
        }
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
        // O endereço dela sai da própria remoção: a equipe pode tê-lo trocado até este instante.
        String accountEmail = jdbc.queryForList("DELETE FROM app_user WHERE reader_id = ? RETURNING email",
                String.class, reader.id()).stream().findFirst().orElse(null);
        eraseFromMessagesAndLogs(reader, accountEmail, registrationNumber);
        // Só escreve se houver o que apagar: o trigger da tabela marcaria uma alteração a cada repetição.
        jdbc.update("""
                UPDATE reader SET full_name = ?, cpf = NULL, email = NULL, phone_number = NULL, birth_date = NULL,
                       postal_code = NULL, street = NULL, street_number = NULL, address_complement = NULL,
                       district = NULL, city = NULL, state_code = NULL
                WHERE id = ? AND (full_name <> ? OR num_nonnulls(cpf, email, phone_number, birth_date, postal_code,
                       street, street_number, address_complement, district, city, state_code) > 0)
                """, ANONYMIZED_NAME, reader.id(), ANONYMIZED_NAME);
        return Optional.of(new Erased(reader.photo()));
    }

    private List<UUID> booksWithOpenReservations(String registrationNumber) {
        return jdbc.queryForList("""
                SELECT DISTINCT v.book_id FROM reservation v JOIN reader r ON r.id = v.reader_id
                WHERE r.registration_number = ? AND v.status IN ('WAITING', 'READY') ORDER BY v.book_id
                """, UUID.class, registrationNumber);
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
                SELECT id, full_name, cpf, phone_number, email, avatar_url FROM reader WHERE id = ?
                """,
                (rs, row) -> new Identity(rs.getObject("id", UUID.class), rs.getString("full_name"),
                        rs.getString("cpf"), rs.getString("phone_number"), rs.getString("email"),
                        rs.getString("avatar_url")),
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
        released.forEach(reservationService::chamarProximoDaFila);
    }

    /**
     * E-mails guardam o destinatário, e a trilha de acessos guarda o que foi
     * digitado no login: e-mail, CPF ou telefone, com ou sem pontuação. A linha da
     * trilha fica, com a matrícula no lugar. Um valor que também é de outra pessoa
     * fica como está: a linha pode ser dela.
     */
    private void eraseFromMessagesAndLogs(Identity reader, String accountEmail, String registrationNumber) {
        Set<String> emails = distinctTexts(reader.email(), accountEmail);
        int messagesKept = 0;
        for (String email : emails) {
            if (belongsToSomebodyElse(reader.id(), email, "")) {
                messagesKept += removeOwnMessages(reader, email, email.equalsIgnoreCase(accountEmail));
            } else {
                jdbc.update("DELETE FROM outbox_event WHERE lower(recipient_email) = lower(?)", email);
            }
        }

        Set<String> numbers = distinctTexts(reader.cpf(), reader.phone());
        Set<String> values = distinctTexts(reader.fullName(), reader.email(), accountEmail, reader.cpf(),
                reader.phone());
        values.remove(registrationNumber);
        values.removeIf(ReaderRecordsService::wasErased);
        int kept = 0;
        for (String value : values) {
            String digits = numbers.contains(value) || value.matches("[0-9 ().+/-]+")
                    ? value.replaceAll("\\D", "") : "";
            if (belongsToSomebodyElse(reader.id(), value, digits)) {
                kept++;
                continue;
            }
            boolean login = emails.contains(value);
            if (login || value.equals(reader.cpf())) {
                forgetInErrors(value);
            }
            replaceInLogs("lower(trim(%s)) = lower(trim(?))", value, login, registrationNumber);
            if (numbers.contains(value) && digits.length() >= 8) {
                replaceInLogs("%1$s ~ '^[0-9 ().+/-]+$' AND regexp_replace(%1$s, '[^0-9]', '', 'g') = ?",
                        digits, false, registrationNumber);
            }
        }
        if (kept + messagesKept > 0) {
            log.info("Reader erasure: {} value(s) left in the logs and {} message(s) left in the outbox"
                    + " because somebody else has them too.", kept, messagesKept);
        }
    }

    /**
     * O endereço também é de outra pessoa, então só sai a mensagem que se sabe ser
     * deste leitor. O link de senha é da conta que tem o endereço, e só uma o tem. Os
     * outros textos vão só para leitores: são deste quando a outra pessoa é da equipe.
     * Entre leitores, só os de empréstimo e devolução trazem o nome de quem recebe.
     *
     * @return quantas mensagens ficaram para esse endereço
     */
    private int removeOwnMessages(Identity reader, String email, boolean ownAccount) {
        jdbc.update("""
                WITH other AS (
                    SELECT lower(r.full_name) AS name FROM reader r LEFT JOIN app_user u ON u.reader_id = r.id
                    WHERE r.id <> ? AND lower(trim(?)) IN (lower(trim(r.email::text)), lower(trim(u.email::text))))
                DELETE FROM outbox_event e
                WHERE lower(e.recipient_email) = lower(?)
                  AND CASE WHEN e.event_type = 'PASSWORD_RESET' THEN ?
                           ELSE NOT EXISTS (SELECT 1 FROM other)
                                OR (e.event_type IN ('LOAN_CREATED', 'LOAN_RETURNED') AND e.body ~* ?
                                    AND NOT EXISTS (
                                        SELECT 1 FROM other WHERE strpos(lower(e.body), other.name) > 0
                                           AND (strpos(lower(?), other.name) = 0 OR lower(?) = other.name)))
                      END
                """, reader.id(), email, email, ownAccount, wholeValue(reader.fullName()), reader.fullName(),
                reader.fullName());
        return jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE lower(recipient_email) = lower(?)",
                Integer.class, email);
    }

    private boolean belongsToSomebodyElse(UUID readerId, String value, String digits) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM app_user
                               WHERE reader_id IS DISTINCT FROM ? AND lower(trim(email::text)) = lower(trim(?)))
                    OR EXISTS (SELECT 1 FROM reader
                               WHERE id <> ? AND (lower(trim(?)) IN (lower(trim(email::text)),
                                                                     lower(trim(registration_number)))
                                   OR NULLIF(?, '') IN (registration_number,
                                                        regexp_replace(cpf, '[^0-9]', '', 'g'),
                                                        regexp_replace(phone_number, '[^0-9]', '', 'g'))))
                """, Boolean.class, readerId, value, readerId, value, digits));
    }

    /**
     * Só as linhas que podem ser deste leitor. O ator é o texto digitado num login
     * recusado ou, com o e-mail, a sessão do próprio leitor; nunca a da equipe. O
     * alvo é trocado quando a ação é sobre uma pessoa: um código de exemplar, por
     * exemplo, pode ser igual a um telefone.
     */
    private void replaceInLogs(String condition, String value, boolean login, String replacement) {
        replaceInLog("access_log", "actor", FAILED_SIGN_IN, condition, value, replacement);
        replaceInLog("access_log", "target_id", "event = 'ACCESS_DENIED'", condition, value, replacement);
        replaceInLog("audit_log", "target_id", ACTION_ON_A_PERSON, condition, value, replacement);
        if (login) {
            replaceInLog("access_log", "actor", READER_SESSION, condition, value, replacement);
            replaceInLog("audit_log", "actor", READER_SESSION, condition, value, replacement);
        }
    }

    private void replaceInLog(String table, String column, String rows, String condition, String value,
            String replacement) {
        jdbc.update("UPDATE " + table + " SET " + column + " = ? WHERE (" + rows + ") AND "
                + condition.formatted(column), replacement, value);
    }

    /** Linhas antigas podem trazer a mensagem do banco, que cita o valor recusado. */
    private void forgetInErrors(String value) {
        for (String table : List.of("access_log", "audit_log")) {
            jdbc.update("UPDATE " + table + " SET error_message = NULL WHERE error_message ~* ?", wholeValue(value));
        }
    }

    /**
     * Expressão do PostgreSQL que encontra o valor inteiro, e não dentro de um
     * endereço, nome ou número maior. Um ponto final não conta como continuação.
     */
    private static String wholeValue(String value) {
        String part = "[[:alnum:]_%+~@-]";
        return "(?<!" + part + "|\\.)" + value.strip().replaceAll("[\\\\^$.|?*+()\\[\\]{}]", "\\\\$0")
                + "(?!\\.*" + part + ")";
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
     * Remove das duas trilhas o que passou do prazo configurado; sem prazo, nada
     * sai. O dia do limite fica inteiro, no fuso da biblioteca, para o resultado
     * não depender da hora em que o job roda.
     *
     * <p>Fora da transação de quem chama, para cada lote confirmar sozinho.
     *
     * @return quantas linhas saíram
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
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

    private static Set<String> distinctTexts(String... values) {
        return Stream.of(values).filter(value -> value != null && !value.isBlank())
                .collect(Collectors.toCollection(() -> new TreeSet<>(String.CASE_INSENSITIVE_ORDER)));
    }
}
