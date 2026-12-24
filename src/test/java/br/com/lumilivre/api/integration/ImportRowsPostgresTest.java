package br.com.lumilivre.api.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayOutputStream;
import java.time.LocalDate;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import br.com.lumilivre.api.dto.book.BookCardResponse;
import br.com.lumilivre.api.dto.book.BookRequest;
import br.com.lumilivre.api.enums.AgeRating;
import br.com.lumilivre.api.enums.CoverType;
import br.com.lumilivre.api.enums.LibraryType;
import br.com.lumilivre.api.model.Book;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.repository.BookRepository;
import br.com.lumilivre.api.repository.ReaderRepository;
import br.com.lumilivre.api.service.BookService;
import br.com.lumilivre.api.service.ImportService;
import br.com.lumilivre.api.service.SettingsService;
import br.com.lumilivre.api.service.infra.EmailService;
import br.com.lumilivre.api.service.infra.bookmetadata.BookMetadataChain;
import br.com.lumilivre.api.service.infra.postalcode.PostalCodeRouter;

/** A linha recusada sai com o seu motivo e não atrapalha nenhuma outra. */
@Testcontainers(disabledWithoutDocker = true)
@AutoConfigureMockMvc
@WithMockUser(roles = "ADMIN")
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
class ImportRowsPostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("lumilivre_import_rows")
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
    private static final String[] READER_HEADER = {"matricula", "nome_completo", "cpf", "celular", "email",
            "data_nascimento", "cep", "logradouro", "bairro", "localidade", "uf", "numero_casa", "complemento",
            "curso_id", "turno_id", "modulo_id"};
    private static final String[] BOOK_HEADER = {"isbn", "nome", "autor", "editora", "data_lancamento",
            "numero_paginas", "edicao", "volume", "sinopse", "imagem", "classificacao_etaria", "tipo_capa",
            "cdd_codigo"};
    private static final String[] COPY_HEADER = {"tombo", "livro_id", "localizacao_fisica", "status_livro"};

    @Autowired private ImportService importService;
    @Autowired private BookService bookService;
    @Autowired private ReaderRepository readerRepository;
    @Autowired private BookRepository bookRepository;
    @Autowired private CacheManager cacheManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mockMvc;
    @MockBean private SettingsService settingsService;
    @MockBean private PostalCodeRouter postalCodeRouter;
    @MockBean private BookMetadataChain bookMetadataChain;
    @MockBean private EmailService emailService;

    @BeforeEach
    void cleanData() {
        jdbc.execute("TRUNCATE reader, app_user, book, book_copy, outbox_event CASCADE");
        cacheManager.getCacheNames().forEach(name -> Objects.requireNonNull(cacheManager.getCache(name)).clear());
        when(settingsService.getLibraryType()).thenReturn(LibraryType.STANDARD);
        when(postalCodeRouter.lookup(any(), any())).thenReturn(Optional.empty());
        when(bookMetadataChain.findByIsbn(any())).thenReturn(Optional.empty());
    }

    // ---- chaves da planilha -------------------------------------------------------

    @Test
    void aCorrectedReaderRowIsSavedAfterTheRefusedOne() throws Exception {
        String summary = readers(
                reader("10001", "uf", "Somewhere"),
                reader("10001", "uf", "SP"));

        assertThat(readerRepository.findAllMatriculas()).containsExactly("10001");
        assertThat(summary).contains("Row 2: ").doesNotContain("Row 3: ");
    }

    @Test
    void aCorrectedBookRowIsSavedAfterTheRefusedOne() throws Exception {
        String summary = books(
                book("Refused", "isbn", "9780000000001", "cdd_codigo", "no-such-code"),
                book("Corrected", "isbn", "9780000000001"));

        assertThat(bookRepository.findAll()).extracting(Book::getTitle).containsExactly("Corrected");
        assertThat(summary).contains("Row 2: ").doesNotContain("Row 3: ");
    }

    @Test
    void aCorrectedCopyRowIsSavedAfterTheRefusedOne() throws Exception {
        String book = storedBook("First").toString();

        String summary = copies(
                new String[] {"C1", "not-an-id", "A-01", ""},
                new String[] {"C1", book, "A-01", ""});

        assertThat(copyStatus("C1")).containsExactly("AVAILABLE");
        assertThat(summary).contains("Row 2: ").doesNotContain("Row 3: ");
    }

    @Test
    void aRepeatedKeyOfAnAcceptedRowIsRefused() throws Exception {
        String book = storedBook("Stored").toString();

        assertThat(readers(reader("10001"), reader("10001")))
                .contains("Row 3: Duplicate registration number in spreadsheet: 10001");
        assertThat(books(book("First", "isbn", "9780000000001"), book("Second", "isbn", "9780000000001")))
                .contains("Row 3: Duplicate ISBN in spreadsheet: 9780000000001");
        assertThat(copies(new String[] {"C1", book, "A-01", ""}, new String[] {"C1", book, "B-02", ""}))
                .contains("Row 3: ").contains("C1");

        assertThat(readerRepository.findAllMatriculas()).containsExactly("10001");
        assertThat(bookRepository.findAll()).extracting(Book::getTitle).containsExactlyInAnyOrder("Stored", "First");
        assertThat(copyStatus("C1")).hasSize(1);
    }

    // ---- formatos da planilha de leitores --------------------------------------------

    /** O que o formulário recusa, a planilha recusa com a mesma mensagem. */
    @ParameterizedTest
    @CsvSource({
            "email, not-an-address, Invalid e-mail address.",
            "cpf, 123, CPF must contain exactly 11 digits.",
            "cep, 0100100, Invalid postal code. Use exactly 8 digits."})
    void aBadFormatIsAnErrorOfItsRowOnly(String column, String value, String reason) throws Exception {
        String summary = readers(reader("10001"), reader("10002", column, value), reader("10003"));

        assertThat(readerRepository.findAllMatriculas()).containsExactlyInAnyOrder("10001", "10003");
        assertThat(summary).contains("Row 3: " + reason).doesNotContain("Row 2: ").doesNotContain("Row 4: ");
    }

    @ParameterizedTest
    @CsvSource({
            "pt-BR, Linha 2: E-mail inválido.",
            "en-US, Row 2: Invalid e-mail address.",
            "es, Fila 2: Correo electrónico inválido.",
            "hi, ईमेल पता अमान्य।",
            "zh, 第 2 行：电子邮箱地址无效。"})
    void theReasonFollowsTheLanguage(String language, String reason) throws Exception {
        String summary = importService.importar("leitor",
                sheet(READER_HEADER, reader("10001", "email", "not-an-address")), Locale.forLanguageTag(language));

        assertThat(summary).contains(reason);
    }

    @Test
    void theFormNamesTheStateThatIsNotValid() throws Exception {
        mockMvc.perform(post("/api/readers").header("Accept-Language", "en-US")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"registrationNumber": "10001", "fullName": "Ada Lovelace", "stateCode": "Somewhere"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("state code")))
                .andExpect(jsonPath("$.message").value(containsString("Somewhere")));
    }

    // ---- valores que não podem sumir nem mudar em silêncio ------------------------------

    @ParameterizedTest
    @CsvSource({
            "cpf, no number",
            "celular, 11 99999-0000 or 11 98888-0000",
            "data_nascimento, 2001-01-05",
            "data_nascimento, 31/02/2001",
            "data_nascimento, #2001",
            "numero_casa, 12A",
            "numero_casa, #12.5",
            "curso_id, 999999",
            "turno_id, 999999",
            "modulo_id, 999999"})
    void aReaderValueThatCannotBeReadRefusesItsRow(String column, String value) throws Exception {
        String summary = readers(reader("10001", column, value), reader("10002"));

        assertThat(readerRepository.findAllMatriculas()).containsExactly("10002");
        assertThat(summary).contains("Row 2: ").doesNotContain("Row 3: ");
    }

    @ParameterizedTest
    @CsvSource({
            "data_lancamento, soon",
            "numero_paginas, many",
            "volume, 99999999999",
            "classificacao_etaria, unknown",
            "tipo_capa, unknown"})
    void aBookValueThatCannotBeReadRefusesItsRow(String column, String value) throws Exception {
        String summary = books(book("Refused", column, value), book("Accepted"));

        assertThat(bookRepository.findAll()).extracting(Book::getTitle).containsExactly("Accepted");
        assertThat(summary).contains("Row 2: ").contains(column).contains(value).doesNotContain("Row 3: ");
    }

    @Test
    void aCopyStatusThatDoesNotExistRefusesItsRow() throws Exception {
        String book = storedBook("First").toString();

        String summary = copies(
                new String[] {"C1", book, "A-01", "lost"},
                new String[] {"C2", book, "A-01", "Em manutenção"},
                new String[] {"C3", book, "A-01", "EM_MANUTENCAO"},
                new String[] {"C4", book, "A-01", "maintenance"},
                new String[] {"C5", book, "A-01", ""});

        assertThat(copyStatus("C1")).isEmpty();
        assertThat(List.of(copyStatus("C2"), copyStatus("C3"), copyStatus("C4")))
                .containsOnly(List.of("MAINTENANCE"));
        assertThat(copyStatus("C5")).containsExactly("AVAILABLE");
        assertThat(summary).contains("Row 2: ").contains("lost").doesNotContain("Row 3: ");
    }

    @Test
    void readableValuesAreStoredAsTyped() throws Exception {
        readers(reader("10001", "data_nascimento", "05/01/2001", "numero_casa", "#12", "cpf", "111.111.111-11"));
        books(book("Typed", "classificacao_etaria", "INFANTO_JUVENIL", "tipo_capa", "Capa dura",
                "numero_paginas", "120"));

        Reader reader = readerRepository.findByRegistrationNumber("10001").orElseThrow();
        assertThat(reader.getBirthDate()).isEqualTo(LocalDate.of(2001, 1, 5));
        assertThat(reader.getStreetNumber()).isEqualTo(12);
        assertThat(reader.getCpf()).isEqualTo("11111111111");
        assertThat(bookRepository.findAll())
                .extracting(Book::getAgeRating, Book::getCoverType, Book::getPageCount)
                .containsExactly(tuple(AgeRating.MIDDLE_GRADE, CoverType.HARDCOVER, 120));
    }

    /** O número de uma fórmula não vira notação científica, nem ganha casa decimal. */
    @Test
    void aNumberCalculatedByAFormulaKeepsItsDigits() throws Exception {
        books(book("Calculated", "isbn", "=#9780000000001", "volume", "=#3"));

        assertThat(bookRepository.findAll()).extracting(Book::getIsbn, Book::getVolume)
                .containsExactly(tuple("9780000000001", 3));
    }

    // ---- caches ----------------------------------------------------------------------------

    @Test
    void anImportOfBooksRefreshesTheCatalogueAndTheCount() throws Exception {
        storedBookWithGenre("Before");
        assertThat(catalogue()).containsExactly("Before");
        assertThat(bookService.getContagemLivros()).isEqualTo(1);
        storedBookWithGenre("After");

        books(book("Imported"));

        assertThat(catalogue()).containsExactlyInAnyOrder("Before", "After");
        assertThat(bookService.getContagemLivros()).isEqualTo(3);
    }

    @Test
    void anImportOfCopiesRefreshesTheCatalogue() throws Exception {
        String book = storedBookWithGenre("Before").toString();
        assertThat(catalogue()).containsExactly("Before");
        storedBookWithGenre("After");

        copies(new String[] {"C1", book, "A-01", ""});

        assertThat(catalogue()).containsExactlyInAnyOrder("Before", "After");
    }

    @Test
    void anImportThatSavesNothingClearsNothing() throws Exception {
        storedBookWithGenre("Before");
        assertThat(catalogue()).containsExactly("Before");
        storedBookWithGenre("After");

        books(book("Refused", "cdd_codigo", "no-such-code"));
        copies(new String[] {"C1", "not-an-id", "A-01", ""});

        assertThat(catalogue()).containsExactly("Before");
    }

    // ---- cadastro de livro --------------------------------------------------------------------

    @Test
    void twoBooksWithAnEmptyIsbnAreRegistered() {
        bookService.cadastrar(form("First", ""), null);
        bookService.cadastrar(form("Second", " "), null);

        assertThat(bookRepository.findAll())
                .extracting(Book::getTitle, Book::getIsbn, Book::getEdition, Book::getSynopsis)
                .containsExactlyInAnyOrder(tuple("First", null, null, null), tuple("Second", null, null, null));
    }

    // ---- apoio --------------------------------------------------------------------------------

    private static BookRequest form(String title, String isbn) {
        return BookRequest.builder().title(title).isbn(isbn).author("Ada Lovelace").publisher("Publisher")
                .ageRating("GENERAL").edition("").synopsis(" ").build();
    }

    private String readers(String[]... rows) throws Exception {
        return importRows("leitor", READER_HEADER, rows);
    }

    private String books(String[]... rows) throws Exception {
        return importRows("livro", BOOK_HEADER, rows);
    }

    private String copies(String[]... rows) throws Exception {
        return importRows("exemplar", COPY_HEADER, rows);
    }

    private String importRows(String type, String[] header, String[]... rows) throws Exception {
        String[][] all = new String[rows.length + 1][];
        all[0] = header;
        System.arraycopy(rows, 0, all, 1, rows.length);
        return importService.importar(type, sheet(all), Locale.US);
    }

    private static String[] reader(String number, String... columnsAndValues) {
        return filled(filled(blank(READER_HEADER), READER_HEADER,
                "matricula", number, "nome_completo", "Ada Lovelace"), READER_HEADER, columnsAndValues);
    }

    private String[] book(String title, String... columnsAndValues) {
        String dewey = jdbc.queryForObject("SELECT code FROM dewey_classification LIMIT 1", String.class);
        return filled(filled(blank(BOOK_HEADER), BOOK_HEADER,
                "nome", title, "editora", "Publisher", "cdd_codigo", dewey), BOOK_HEADER, columnsAndValues);
    }

    private static String[] blank(String[] header) {
        return Collections.nCopies(header.length, "").toArray(String[]::new);
    }

    private static String[] filled(String[] row, String[] header, String... columnsAndValues) {
        for (int i = 0; i < columnsAndValues.length; i += 2) {
            row[List.of(header).indexOf(columnsAndValues[i])] = columnsAndValues[i + 1];
        }
        return row;
    }

    private UUID storedBook(String title) {
        return jdbc.queryForObject("INSERT INTO book (title, publisher, age_rating) "
                + "VALUES (?, 'Publisher', 'GENERAL') RETURNING id", UUID.class, title);
    }

    private UUID storedBookWithGenre(String title) {
        UUID id = storedBook(title);
        jdbc.update("INSERT INTO book_genre (book_id, genre_id) SELECT ?, min(id) FROM genre", id);
        return id;
    }

    private List<String> copyStatus(String code) {
        return jdbc.queryForList("SELECT status FROM book_copy WHERE copy_code = ?", String.class, code);
    }

    private List<String> catalogue() {
        return bookService.buscarCatalogoParaMobile().stream()
                .flatMap(genre -> genre.getBooks().stream()).map(BookCardResponse::getTitle).toList();
    }

    /** {@code #} escreve um número, e {@code =} o resultado, já calculado, de uma fórmula. */
    private static MockMultipartFile sheet(String[]... rows) throws Exception {
        try (Workbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet();
            for (int i = 0; i < rows.length; i++) {
                Row row = sheet.createRow(i);
                for (int j = 0; j < rows[i].length; j++) {
                    Cell cell = row.createCell(j);
                    String value = rows[i][j];
                    if (value.startsWith("=")) {
                        cell.setCellFormula("A1");
                        value = value.substring(1);
                    }
                    if (value.startsWith("#")) {
                        cell.setCellValue(Double.parseDouble(value.substring(1)));
                    } else {
                        cell.setCellValue(value);
                    }
                }
            }
            workbook.write(out);
            return new MockMultipartFile("file", "data.xlsx", XLSX, out.toByteArray());
        }
    }
}
