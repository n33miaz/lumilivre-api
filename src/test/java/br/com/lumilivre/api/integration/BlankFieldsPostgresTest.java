package br.com.lumilivre.api.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatRuntimeException;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailSendException;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionOperations;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import br.com.lumilivre.api.dto.book.BookListItemProjection;
import br.com.lumilivre.api.dto.book.BookRequest;
import br.com.lumilivre.api.dto.reader.ReaderRequest;
import br.com.lumilivre.api.dto.user.UserRequest;
import br.com.lumilivre.api.enums.LibraryType;
import br.com.lumilivre.api.enums.Role;
import br.com.lumilivre.api.exception.custom.BusinessRuleException;
import br.com.lumilivre.api.model.Book;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.repository.BookRepository;
import br.com.lumilivre.api.repository.ReaderRepository;
import br.com.lumilivre.api.service.AppUserService;
import br.com.lumilivre.api.service.BookService;
import br.com.lumilivre.api.service.DueDateNotificationJob;
import br.com.lumilivre.api.service.ImportService;
import br.com.lumilivre.api.service.LoanService;
import br.com.lumilivre.api.service.ReaderService;
import br.com.lumilivre.api.service.SettingsService;
import br.com.lumilivre.api.service.infra.EmailService;
import br.com.lumilivre.api.service.infra.bookmetadata.BookMetadataChain;
import br.com.lumilivre.api.service.infra.postalcode.PostalAddress;
import br.com.lumilivre.api.service.infra.postalcode.PostalCodeRouter;

/** Campo vazio é campo ausente, com os índices e as restrições do Postgres de verdade. */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "app.scheduling.enabled=false",
        "jwt.secret=integration-test-secret-with-enough-length-for-hmac-signature-aaaaa",
        "supabase.url=http://localhost:9999",
        "supabase.key=test",
        "supabase.service-role.key=test",
        "app.cors.allowed-origins=http://localhost:5173",
        "spring.mail.host=localhost",
        "spring.mail.port=1025",
        "spring.flyway.enabled=true",
        "spring.flyway.locations=classpath:db/migration",
        "spring.jpa.hibernate.ddl-auto=validate"
})
class BlankFieldsPostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("lumilivre_blank_fields")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void datasourceProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final String CEP = "01001000";
    private static final String[] READER_HEADER = {"matricula", "nome_completo", "cpf", "celular", "email",
            "data_nascimento", "cep", "logradouro", "bairro", "localidade", "uf", "numero_casa", "complemento",
            "curso_id", "turno_id", "modulo_id"};
    private static final String[] BOOK_HEADER = {"isbn", "nome", "autor", "editora", "data_lancamento",
            "numero_paginas", "edicao", "volume", "sinopse", "imagem", "classificacao_etaria", "tipo_capa",
            "cdd_codigo"};
    private static final String[] COPY_HEADER = {"tombo", "livro_id", "localizacao_fisica", "status_livro"};

    @Autowired private ReaderService readerService;
    @Autowired private AppUserService appUserService;
    @Autowired private TransactionOperations transaction;
    @Autowired private ImportService importService;
    @Autowired private BookService bookService;
    @Autowired private LoanService loanService;
    @Autowired private DueDateNotificationJob reminders;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private ReaderRepository readerRepository;
    @Autowired private BookRepository bookRepository;
    @Autowired private JdbcTemplate jdbc;
    @MockBean private SettingsService settingsService;
    @MockBean private PostalCodeRouter postalCodeRouter;
    @MockBean private BookMetadataChain bookMetadataChain;
    @MockBean private EmailService emailService;

    @BeforeEach
    void cleanData() {
        jdbc.execute("TRUNCATE reader, app_user, book, book_copy, outbox_event CASCADE");
        when(settingsService.getLibraryType()).thenReturn(LibraryType.STANDARD);
        when(postalCodeRouter.lookup(any(), any())).thenReturn(Optional.empty());
        when(bookMetadataChain.findByIsbn(any())).thenReturn(Optional.empty());
        when(bookMetadataChain.findByTitleAndAuthor(any(), any())).thenReturn(Optional.empty());
    }

    // ---- leitores ---------------------------------------------------------------

    @Test
    void twoReadersWithoutEmailAreRegistered() {
        readerService.cadastrar(reader("10001").email("").build());
        readerService.cadastrar(reader("10002").email("").build());

        assertThat(stored("10001").getEmail()).isNull();
        assertThat(stored("10002").getEmail()).isNull();
    }

    @Test
    void anEditWithAnEmptyCpfClearsIt() {
        readerService.cadastrar(reader("10001").cpf("11111111111").build());

        readerService.atualizar("10001", reader("10001").cpf("").build());

        assertThat(stored("10001").getCpf()).isNull();
    }

    /** A conta exige e-mail: esvaziar o do cadastro não mexe no endereço de acesso. */
    @Test
    void anEditWithAnEmptyEmailKeepsTheAccountAddress() {
        readerService.cadastrar(reader("10001").email("ada@example.test").build());

        readerService.atualizar("10001", reader("10001").email("").build());

        assertThat(stored("10001").getEmail()).isNull();
        assertThat(jdbc.queryForList("SELECT email::text FROM app_user", String.class))
                .containsExactly("ada@example.test");
    }

    @Test
    void theTypedAddressIsStoredWhenTheLookupDoesNotAnswer() {
        readerService.cadastrar(typedAddress("10001").build());

        Reader reader = stored("10001");
        assertThat(reader.getPostalCode()).isEqualTo(CEP);
        assertThat(reader.getStreet()).isEqualTo("Typed Street");
        assertThat(reader.getDistrict()).isEqualTo("Typed District");
        assertThat(reader.getCity()).isEqualTo("Typed City");
        assertThat(reader.getStateCode()).isEqualTo("SP");
    }

    @Test
    void theLookupFillsOnlyWhatTheRequestLeftEmpty() {
        when(postalCodeRouter.lookup(CEP, "BR")).thenReturn(Optional.of(new PostalAddress(
                CEP, "BR", "Found Street", null, "Found District", "Found City", "RJ", "RJ")));

        readerService.cadastrar(typedAddress("10001").district(" ").city(null).build());

        Reader reader = stored("10001");
        assertThat(reader.getStreet()).isEqualTo("Typed Street");
        assertThat(reader.getDistrict()).isEqualTo("Found District");
        assertThat(reader.getCity()).isEqualTo("Found City");
        assertThat(reader.getStateCode()).isEqualTo("SP");
    }

    /** A regra de negócio sai como 400; a restrição do banco sairia como 500. */
    @Test
    void aStateThatIsNotATwoLetterCodeIsRefused() {
        assertThatExceptionOfType(BusinessRuleException.class)
                .isThrownBy(() -> readerService.cadastrar(typedAddress("10001").stateCode("Somewhere").build()))
                .satisfies(error -> assertThat(error.getMessageKey())
                        .isEqualTo("reader.form.error.state-code.invalid"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " "})
    void aBlankRegistrationNumberIsRequiredOnlyToRegister(String blank) {
        assertThatExceptionOfType(BusinessRuleException.class)
                .isThrownBy(() -> readerService.cadastrar(reader(blank).build()))
                .satisfies(error -> assertThat(error.getMessageKey())
                        .isEqualTo("reader.form.error.registration-number.required"));

        readerService.cadastrar(reader("10001").build());
        readerService.atualizar("10001", reader(blank).phoneNumber("11999990000").build());

        assertThat(stored("10001").getPhoneNumber()).isEqualTo("11999990000");
    }

    // ---- conta de acesso ----------------------------------------------------------

    @Test
    void theFirstEmailCreatesTheAccount() {
        readerService.cadastrar(reader("10001").build());

        readerService.atualizar("10001", reader("10001").email("ada@example.test").build());

        var account = jdbc.queryForMap("SELECT a.email::text, a.role, a.must_change_password, a.password_hash "
                + "FROM app_user a JOIN reader r ON r.id = a.reader_id WHERE r.registration_number = '10001'");
        assertThat(account).containsEntry("email", "ada@example.test")
                .containsEntry("role", "READER")
                .containsEntry("must_change_password", true);
        assertThat(passwordEncoder.matches("10001", (String) account.get("password_hash"))).isTrue();
        verify(emailService).enviarSenhaInicial(eq("ada@example.test"), eq("Ada Lovelace"), eq("10001"), any());
        readerService.resetarSenha("10001");
    }

    /** A conta que ficou sem o e-mail do cadastro é a mesma quando ele volta. */
    @Test
    void anEmailTypedAgainKeepsTheAccount() {
        readerService.cadastrar(reader("10001").email("ada@example.test").build());
        UUID account = jdbc.queryForObject("SELECT id FROM app_user", UUID.class);
        readerService.atualizar("10001", reader("10001").email("").build());

        readerService.atualizar("10001", reader("10001").email("ada@example.test").build());
        readerService.atualizar("10001", reader("10001").email("Ada@example.test").build());
        readerService.atualizar("10001", reader("10001").email("new@example.test").build());

        assertThat(jdbc.queryForList("SELECT id FROM app_user WHERE email = 'new@example.test'", UUID.class))
                .containsExactly(account);
        verify(emailService, never()).enviarSenhaInicial(eq("new@example.test"), any(), any(), any());
    }

    /** O banco não distingue maiúsculas no e-mail, e a conferência também não. */
    @ParameterizedTest
    @ValueSource(strings = {"reader@example.test", "cleared@example.test", "staff@example.test", "Staff@Example.test"})
    void anEmailInUseIsRefused(String email) {
        jdbc.update("INSERT INTO reader (registration_number, full_name, email) "
                + "VALUES ('10001', 'Grace Hopper', 'reader@example.test')");
        readerService.cadastrar(reader("10002").email("cleared@example.test").build());
        readerService.atualizar("10002", reader("10002").email("").build());
        jdbc.update("INSERT INTO app_user (email, role) VALUES ('staff@example.test', 'LIBRARIAN')");
        readerService.cadastrar(reader("10003").build());
        readerService.cadastrar(reader("10004").email("ada@example.test").build());

        for (String number : List.of("10003", "10004")) {
            assertEmailInUse(() -> readerService.atualizar(number, reader(number).email(email).build()));
        }
        assertEmailInUse(() -> readerService.cadastrar(reader("10005").email(email).build()));
    }

    /** O CPF incompleto só é recusado pelo banco no commit, depois que o serviço terminou. */
    @Test
    void anEditWhoseCommitFailsSendsNoMessage() {
        readerService.cadastrar(reader("10001").build());

        assertThatExceptionOfType(DataIntegrityViolationException.class).isThrownBy(() -> readerService
                .atualizar("10001", reader("10001").email("ada@example.test").cpf("123").build()));

        assertThat(accounts()).isEmpty();
        verifyNoInteractions(emailService);
    }

    @Test
    void aRegistrationWhoseCommitFailsSendsNoMessage() {
        assertThatRuntimeException().isThrownBy(() -> readerService
                .cadastrar(reader("10001").email("ada@example.test").cpf("123").build()));

        assertThat(accounts()).isEmpty();
        verifyNoInteractions(emailService);
    }

    @Test
    void aStaffAccountThatIsRolledBackSendsNoMessage() {
        transaction.executeWithoutResult(status -> {
            appUserService.createAdmin(staff("ada@example.test"));
            status.setRollbackOnly();
        });

        assertThat(accounts()).isEmpty();
        verifyNoInteractions(emailService);
    }

    @Test
    void aFailedSendingKeepsTheAccount() {
        doThrow(new MailSendException("down")).when(emailService).enviarSenhaInicial(any(), any(), any(), any());
        doThrow(new MailSendException("down")).when(emailService)
                .enviarSenhaInicialAdmin(any(), any(), any(), any());

        readerService.cadastrar(reader("10001").email("ada@example.test").build());
        appUserService.createAdmin(staff("grace@example.test"));

        assertThat(accounts()).containsExactlyInAnyOrder("ada@example.test", "grace@example.test");
        verify(emailService).enviarSenhaInicial(eq("ada@example.test"), any(), any(), any());
        verify(emailService).enviarSenhaInicialAdmin(eq("grace@example.test"), any(), any(), any());
    }

    // ---- contas da equipe -----------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"Staff@Example.test", "Reader@Example.test", "reader@example.test"})
    void aStaffAddressInUseIsRefused(String email) {
        jdbc.update("INSERT INTO reader (registration_number, full_name, email) "
                + "VALUES ('10001', 'Grace Hopper', 'reader@example.test')");
        jdbc.update("INSERT INTO app_user (email, role) VALUES ('staff@example.test', 'LIBRARIAN')");
        UUID other = jdbc.queryForObject("INSERT INTO app_user (email, role) "
                + "VALUES ('other@example.test', 'LIBRARIAN') RETURNING id", UUID.class);

        for (ThrowingCallable action : List.<ThrowingCallable>of(
                () -> appUserService.createAdmin(staff(email)),
                () -> appUserService.updateUser(other, staff(email)))) {
            assertThatExceptionOfType(BusinessRuleException.class).isThrownBy(action)
                    .satisfies(error -> assertThat(error.getMessageKey()).isEqualTo("user.email.in-use"));
        }
        assertThat(accounts()).containsExactlyInAnyOrder("staff@example.test", "other@example.test");
        verifyNoInteractions(emailService);
    }

    /** O endereço do próprio cadastro também é da pessoa, mesmo quando a conta usa outro. */
    @Test
    void theOwnAddressIsAcceptedInAnotherCase() {
        UUID staff = appUserService.createAdmin(staff("staff@example.test")).getId();
        readerService.cadastrar(reader("10001").email("ada@example.test").build());
        UUID account = jdbc.queryForObject("SELECT id FROM app_user WHERE role = 'READER'", UUID.class);
        jdbc.update("UPDATE reader SET email = 'new@example.test'");

        appUserService.updateUser(staff, staff("Staff@Example.test"));
        appUserService.updateUser(account, staff("New@Example.test"));

        assertThat(accounts()).containsExactlyInAnyOrder("Staff@Example.test", "New@Example.test");
    }

    // ---- empréstimos de quem não tem e-mail -----------------------------------------

    @Test
    void aReaderWhoseEmailWasClearedReturnsALoan() {
        UUID loan = loan(readerWithClearedEmail("10001"), book("First", null, null, "C1"), 5);

        loanService.concluirEmprestimo(loan);

        assertThat(loanStatus(loan)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT status FROM book_copy", String.class)).isEqualTo("AVAILABLE");
        assertThat(recipients()).isEmpty();
    }

    @Test
    void aReaderWhoseEmailWasClearedRenewsALoan() {
        UUID loan = loan(readerWithClearedEmail("10001"), book("First", null, null, "C1"), 5);

        loanService.renovar(loan);

        assertThat(jdbc.queryForObject("SELECT renewal_count FROM loan", Integer.class)).isEqualTo(1);
        assertThat(recipients()).isEmpty();
    }

    @Test
    void theRemindersSkipOnlyTheReaderWithoutEmail() {
        loan(readerWithClearedEmail("10001"), book("First", null, null, "C1"), -10);
        readerService.cadastrar(reader("10002").email("grace@example.test").build());
        loan("10002", book("Second", null, null, "C2"), -5);

        reminders.enviarLembretes(LocalDate.now());

        assertThat(recipients()).containsExactly("grace@example.test");
    }

    @Test
    void theNextReaderOfTheQueueMayHaveNoEmail() {
        readerService.cadastrar(reader("10001").email("grace@example.test").build());
        UUID book = book("First", null, null, "C1");
        UUID loan = loan("10001", book, 5);
        readerWithClearedEmail("10002");
        jdbc.update("INSERT INTO reservation (reader_id, book_id, queue_position) "
                + "SELECT id, ?, 1 FROM reader WHERE registration_number = '10002'", book);

        loanService.concluirEmprestimo(loan);

        assertThat(loanStatus(loan)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT status FROM reservation", String.class)).isEqualTo("READY");
        assertThat(recipients()).containsExactly("grace@example.test");
    }

    // ---- planilhas --------------------------------------------------------------

    @Test
    void aReaderSheetWithEmptyCellsIsImported() throws Exception {
        importService.importar("leitor", sheet(
                new String[] {"matricula", "nome_completo", "cpf", "celular", "email", "data_nascimento", "cep",
                        "logradouro", "bairro", "localidade", "uf", "numero_casa", "complemento",
                        "curso_id", "turno_id", "modulo_id"},
                new String[] {"10001", "Ada Lovelace", "11111111111", "", "ada@example.test"},
                new String[] {"10002", "Grace Hopper", "", "", "grace@example.test", "", "", "", "", "", ""},
                new String[] {"10003", "Mary Jackson", "22222222222", "", ""},
                new String[] {"10004", "Dorothy Vaughan", "33333333333", "", ""}));

        assertThat(readerRepository.findAllMatriculas())
                .containsExactlyInAnyOrder("10001", "10002", "10003", "10004");
        assertThat(stored("10002").getCpf()).isNull();
        assertThat(stored("10002").getStateCode()).isNull();
        assertThat(stored("10003").getEmail()).isNull();
        // Como no cadastro manual: sem e-mail não há conta de acesso.
        assertThat(jdbc.queryForList("SELECT email::text FROM app_user", String.class))
                .containsExactlyInAnyOrder("ada@example.test", "grace@example.test");
    }

    @Test
    void anInvalidStateIsAnErrorOfItsRowOnly() throws Exception {
        String summary = importService.importar("leitor", sheet(
                new String[] {"matricula", "nome_completo", "cpf", "celular", "email", "data_nascimento", "cep",
                        "logradouro", "bairro", "localidade", "uf", "numero_casa", "complemento",
                        "curso_id", "turno_id", "modulo_id"},
                new String[] {"10001", "Ada Lovelace", "", "", "", "", "", "", "", "", "sp"},
                new String[] {"10002", "Grace Hopper", "", "", "", "", "", "", "", "", "Somewhere"},
                new String[] {"10003", "Mary Jackson", "", "", "", "", "", "", "", "", "SP"}), Locale.US);

        assertThat(readerRepository.findAllMatriculas()).containsExactlyInAnyOrder("10001", "10003");
        assertThat(stored("10001").getStateCode()).isEqualTo("SP");
        assertThat(summary).contains("Row 3: ").contains("Somewhere");
    }

    /** Como no cadastro manual: contas e leitores sem conta, sem distinguir maiúsculas. */
    @Test
    void anEmailInUseIsAnErrorOfItsRowOnly() throws Exception {
        jdbc.update("INSERT INTO app_user (email, role) VALUES ('staff@example.test', 'LIBRARIAN')");
        jdbc.update("INSERT INTO reader (registration_number, full_name, email) "
                + "VALUES ('10000', 'Katherine Johnson', 'reader@example.test')");

        String summary = importService.importar("leitor", sheet(READER_HEADER,
                readerRow("10001", "", "Staff@Example.test"),
                readerRow("10002", "", "Reader@Example.test"),
                readerRow("10003", "", "mary@example.test")), Locale.US);

        assertThat(readerRepository.findAllMatriculas()).containsExactlyInAnyOrder("10000", "10003");
        assertThat(summary).contains("Row 2: ").contains("Row 3: ").doesNotContain("Row 4: ");
    }

    @Test
    void aRepeatedEmailIsAnErrorOfItsRowOnly() throws Exception {
        String summary = importService.importar("leitor", sheet(READER_HEADER,
                readerRow("10001", "", "ada@example.test"),
                readerRow("10002", "", "Ada@Example.test"),
                readerRow("10003", "", "mary@example.test")), Locale.US);

        assertThat(readerRepository.findAllMatriculas()).containsExactlyInAnyOrder("10001", "10003");
        assertThat(summary).contains("Row 3: Duplicate e-mail in spreadsheet: Ada@Example.test");
    }

    @Test
    void aRepeatedCpfIsAnErrorOfItsRowOnly() throws Exception {
        String summary = importService.importar("leitor", sheet(READER_HEADER,
                readerRow("10001", "111.111.111-11", ""),
                readerRow("10002", "11111111111", ""),
                readerRow("10003", "22222222222", "")), Locale.US);

        assertThat(readerRepository.findAllMatriculas()).containsExactlyInAnyOrder("10001", "10003");
        assertThat(summary).contains("Row 3: Duplicate CPF in spreadsheet: 11111111111");
    }

    @Test
    void aRefusedRowDoesNotReserveItsEmailOrCpf() throws Exception {
        jdbc.update("INSERT INTO reader (registration_number, full_name, cpf, email) "
                + "VALUES ('10000', 'Katherine Johnson', '99999999999', 'reader@example.test')");

        importService.importar("leitor", sheet(READER_HEADER,
                readerRow("10001", "99999999999", "ada@example.test"),
                readerRow("10002", "11111111111", "reader@example.test"),
                readerRow("10003", "11111111111", "ada@example.test"),
                readerRow("10004", "11111111111", "mary@example.test"),
                readerRow("10005", "22222222222", "mary@example.test")));

        assertThat(readerRepository.findAllMatriculas()).containsExactlyInAnyOrder("10000", "10003", "10005");
    }

    /** O que só o banco recusa também não derruba o lote, e o texto dele não chega à resposta. */
    @Test
    void aReaderRefusedByTheDatabaseIsAnErrorOfItsRowOnly() throws Exception {
        String summary = importService.importar("leitor", sheet(READER_HEADER,
                readerRow("10001", "", "ada@example.test"),
                new String[] {"10002", "Grace Hopper", "", "", "grace@example.test", "", "", "", "x".repeat(56)},
                readerRow("10003", "", "mary@example.test")), Locale.US);

        assertThat(readerRepository.findAllMatriculas()).containsExactlyInAnyOrder("10001", "10003");
        assertThat(accounts()).containsExactlyInAnyOrder("ada@example.test", "mary@example.test");
        assertPlainRowError(summary);
    }

    @Test
    void aBookRefusedByTheDatabaseIsAnErrorOfItsRowOnly() throws Exception {
        String summary = importService.importar("livro", sheet(BOOK_HEADER,
                bookRow("9780000000001", "First"),
                bookRow("9780000000002-longer-than-the-column", "Second"),
                bookRow("9780000000003", "Third")), Locale.US);

        assertThat(bookRepository.findAll()).extracting(Book::getTitle).containsExactlyInAnyOrder("First", "Third");
        assertPlainRowError(summary);
    }

    @Test
    void aCopyRefusedByTheDatabaseIsAnErrorOfItsRowOnly() throws Exception {
        String book = book("First", null, null, "C1").toString();

        String summary = importService.importar("exemplar", sheet(COPY_HEADER,
                new String[] {"C2", book, "A-01"},
                new String[] {"C3-longer-than-the-column", book, "A-01"},
                new String[] {"C4", book, "A-01"}), Locale.US);

        assertThat(copyCodes()).containsExactly("C1", "C2", "C4");
        assertPlainRowError(summary);
    }

    @Test
    void aRepeatedCopyCodeIsAnErrorOfItsRowOnly() throws Exception {
        String book = book("First", null, null, "C1").toString();

        String summary = importService.importar("exemplar", sheet(COPY_HEADER,
                new String[] {"C2", book, "A-01"},
                new String[] {"C2", book, "A-01"},
                new String[] {"C1", book, "A-01"},
                new String[] {"C3", book, "A-01"}), Locale.US);

        assertThat(copyCodes()).containsExactly("C1", "C2", "C3");
        assertThat(summary).contains("Row 3: ").contains("Row 4: ");
    }

    /** O texto calculado por uma fórmula chega com os espaços que ela produziu. */
    @Test
    void theSameIsbnWithASpaceIsADuplicate() throws Exception {
        String[] header = {"isbn", "nome", "autor", "editora", "data_lancamento", "numero_paginas", "edicao",
                "volume", "sinopse", "imagem", "classificacao_etaria", "tipo_capa", "cdd_codigo"};
        book("Stored", null, "9780000000002", "C1");

        String summary = importService.importar("livro", sheet(header,
                bookRow("9780000000001", "First"),
                bookRow("=9780000000001 ", "Repeated"),
                bookRow("=9780000000002 ", "Already stored"),
                bookRow("=9780000000003 ", "Third")), Locale.US);

        assertThat(bookRepository.findAll()).extracting(Book::getTitle, Book::getIsbn)
                .containsExactlyInAnyOrder(
                        tuple("Stored", "9780000000002"),
                        tuple("First", "9780000000001"),
                        tuple("Third", "9780000000003"));
        assertThat(summary).contains("Row 3: ").contains("Row 4: ");
    }

    @Test
    void aBookSheetWithTwoEmptyIsbnsIsImported() throws Exception {
        importService.importar("livro", sheet(
                new String[] {"isbn", "nome", "autor", "editora", "data_lancamento", "numero_paginas", "edicao",
                        "volume", "sinopse", "imagem", "classificacao_etaria", "tipo_capa", "cdd_codigo"},
                bookRow("", "First"), bookRow("", "Second"), bookRow("9780000000001", "Third")));

        assertThat(bookRepository.findAll()).extracting(Book::getTitle, Book::getIsbn)
                .containsExactlyInAnyOrder(
                        tuple("First", null),
                        tuple("Second", null),
                        tuple("Third", "9780000000001"));
    }

    // ---- busca de livros ----------------------------------------------------------

    @Test
    void theTextFiltersByTitleAuthorAndIsbn() {
        threeBooks();

        assertThat(titles("BLUE")).containsExactly("Blue Garden");
        assertThat(titles("hopper")).containsExactly("Red River");
        assertThat(titles("0000003")).containsExactly("100% Green");
        assertThat(titles("0% g")).containsExactly("100% Green");
        assertThat(titles("nothing like this")).isEmpty();
        assertThat(titles("_")).isEmpty();
        assertThat(titles(" ")).hasSize(3);
    }

    @Test
    void theSecondPageOfASearchContinuesTheFirst() {
        for (int i = 1; i <= 5; i++) {
            book("Same Title", "Ada Lovelace", null, "C" + i);
        }
        book("Other", "Grace Hopper", null, "C6");

        var first = bookService.buscarPorTexto("same", PageRequest.of(0, 3));
        var second = bookService.buscarPorTexto("same", PageRequest.of(1, 3));

        assertThat(first.getTotalElements()).isEqualTo(5);
        assertThat(second.getTotalElements()).isEqualTo(5);
        assertThat(first).extracting(BookListItemProjection::getCopyCode).containsExactly("C1", "C2", "C3");
        assertThat(second).extracting(BookListItemProjection::getCopyCode).containsExactly("C4", "C5");
    }

    // ---- ficha em cache -------------------------------------------------------------

    @Test
    void theDetailShowsAnEditAndADeletionAtOnce() {
        UUID id = book("Before", "Ada Lovelace", null, "C1");
        assertThat(bookService.findById(id)).get().extracting(Book::getTitle).isEqualTo("Before");

        BookRequest edit = new BookRequest();
        edit.setTitle("After");
        edit.setAuthor("Ada Lovelace");
        edit.setPublisher("Publisher");
        bookService.atualizar(id, edit, null);
        assertThat(bookService.findById(id)).get().extracting(Book::getTitle).isEqualTo("After");

        bookService.excluirLivroComExemplares(id);
        assertThat(bookService.findById(id)).isEmpty();
    }

    @Test
    void theBookCountFollowsADeletion() {
        UUID id = book("First", null, null, "C1");
        book("Second", null, null, "C2");
        long before = bookService.getContagemLivros();

        bookService.excluirLivroComExemplares(id);

        assertThat(bookService.getContagemLivros()).isEqualTo(before - 1);
    }

    // ---- apoio ------------------------------------------------------------------------

    private static ReaderRequest.ReaderRequestBuilder reader(String number) {
        return ReaderRequest.builder().registrationNumber(number).fullName("Ada Lovelace");
    }

    private static ReaderRequest.ReaderRequestBuilder typedAddress(String number) {
        return reader(number).postalCode(CEP).street(" Typed Street ").district("Typed District")
                .city("Typed City").stateCode("sp");
    }

    private Reader stored(String number) {
        return readerRepository.findByRegistrationNumber(number).orElseThrow();
    }

    private static void assertEmailInUse(ThrowingCallable action) {
        assertThatExceptionOfType(BusinessRuleException.class).isThrownBy(action)
                .satisfies(error -> assertThat(error.getMessageKey()).isEqualTo("reader.email.already-in-use"));
    }

    private static void assertPlainRowError(String summary) {
        assertThat(summary).contains("Row 3: The row was not saved.")
                .doesNotContain("Row 2: ").doesNotContain("Row 4: ")
                .doesNotContainIgnoringCase("sql").doesNotContain("constraint").doesNotContain("value too long");
    }

    private static UserRequest staff(String email) {
        return UserRequest.builder().email(email).password("chuva-de-papel-77").role(Role.LIBRARIAN).build();
    }

    private static String[] readerRow(String number, String cpf, String email) {
        return new String[] {number, "Ada Lovelace", cpf, "", email};
    }

    private List<String> accounts() {
        return jdbc.queryForList("SELECT email::text FROM app_user", String.class);
    }

    private List<String> copyCodes() {
        return jdbc.queryForList("SELECT copy_code FROM book_copy ORDER BY copy_code", String.class);
    }

    private String readerWithClearedEmail(String number) {
        readerService.cadastrar(reader(number).email("ada@example.test").build());
        readerService.atualizar(number, reader(number).email("").build());
        return number;
    }

    private UUID loan(String readerNumber, UUID book, int daysLeft) {
        jdbc.update("UPDATE book_copy SET status = 'BORROWED' WHERE book_id = ?", book);
        OffsetDateTime due = OffsetDateTime.now().plusDays(daysLeft);
        return jdbc.queryForObject("INSERT INTO loan (reader_id, book_copy_id, borrowed_at, due_at, status) "
                + "SELECT r.id, c.id, ?, ?, 'ACTIVE' FROM reader r, book_copy c "
                + "WHERE r.registration_number = ? AND c.book_id = ? RETURNING id",
                UUID.class, due.minusDays(14), due, readerNumber, book);
    }

    private String loanStatus(UUID id) {
        return jdbc.queryForObject("SELECT status FROM loan WHERE id = ?", String.class, id);
    }

    private List<String> recipients() {
        return jdbc.queryForList("SELECT recipient_email FROM outbox_event ORDER BY id", String.class);
    }

    private void threeBooks() {
        book("Blue Garden", "Ada Lovelace", "9780000000001", "C1");
        book("Red River", "Grace Hopper", "9780000000002", "C2");
        book("100% Green", null, "9780000000003", "C3");
    }

    private List<String> titles(String text) {
        var page = bookService.buscarPorTexto(text, PageRequest.of(0, 20));
        assertThat(page.getTotalElements()).isEqualTo(page.getNumberOfElements());
        return page.map(BookListItemProjection::getTitle).getContent();
    }

    private UUID book(String title, String author, String isbn, String copyCode) {
        UUID id = jdbc.queryForObject("INSERT INTO book (title, author, isbn, publisher, age_rating) "
                + "VALUES (?, ?, ?, 'Publisher', 'GENERAL') RETURNING id", UUID.class, title, author, isbn);
        jdbc.update("INSERT INTO book_copy (copy_code, book_id, shelf_location) VALUES (?, ?, 'A-01')", copyCode, id);
        return id;
    }

    private String[] bookRow(String isbn, String title) {
        String dewey = jdbc.queryForObject("SELECT code FROM dewey_classification LIMIT 1", String.class);
        return new String[] {isbn, title, "Ada Lovelace", "Publisher", "", "", "", "", "", "", "", "", dewey};
    }

    /** Um valor que começa com {@code =} vira o resultado, já calculado, de uma fórmula. */
    private static MockMultipartFile sheet(String[]... rows) throws Exception {
        try (Workbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet();
            for (int i = 0; i < rows.length; i++) {
                Row row = sheet.createRow(i);
                for (int j = 0; j < rows[i].length; j++) {
                    Cell cell = row.createCell(j);
                    boolean formula = rows[i][j].startsWith("=");
                    if (formula) {
                        cell.setCellFormula("A1");
                    }
                    cell.setCellValue(formula ? rows[i][j].substring(1) : rows[i][j]);
                }
            }
            workbook.write(out);
            return new MockMultipartFile("file", "data.xlsx", XLSX, out.toByteArray());
        }
    }
}
