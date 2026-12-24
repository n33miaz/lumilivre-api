package br.com.lumilivre.api.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import br.com.lumilivre.api.dto.book.BookListItemProjection;
import br.com.lumilivre.api.dto.book.BookRequest;
import br.com.lumilivre.api.dto.reader.ReaderRequest;
import br.com.lumilivre.api.enums.LibraryType;
import br.com.lumilivre.api.model.Book;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.repository.BookRepository;
import br.com.lumilivre.api.repository.ReaderRepository;
import br.com.lumilivre.api.service.BookService;
import br.com.lumilivre.api.service.ImportService;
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

    @Autowired private ReaderService readerService;
    @Autowired private ImportService importService;
    @Autowired private BookService bookService;
    @Autowired private ReaderRepository readerRepository;
    @Autowired private BookRepository bookRepository;
    @Autowired private JdbcTemplate jdbc;
    @MockBean private SettingsService settingsService;
    @MockBean private PostalCodeRouter postalCodeRouter;
    @MockBean private BookMetadataChain bookMetadataChain;
    @MockBean private EmailService emailService;

    @BeforeEach
    void cleanData() {
        jdbc.execute("TRUNCATE reader, app_user, book, book_copy CASCADE");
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

    /** IllegalArgumentException sai como 400; a restrição do banco sairia como 500. */
    @Test
    void aStateThatIsNotATwoLetterCodeIsRefused() {
        assertThatIllegalArgumentException().isThrownBy(
                () -> readerService.cadastrar(typedAddress("10001").stateCode("Somewhere").build()));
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

    private static MockMultipartFile sheet(String[]... rows) throws Exception {
        try (Workbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet();
            for (int i = 0; i < rows.length; i++) {
                Row row = sheet.createRow(i);
                for (int j = 0; j < rows[i].length; j++) {
                    row.createCell(j).setCellValue(rows[i][j]);
                }
            }
            workbook.write(out);
            return new MockMultipartFile("file", "data.xlsx", XLSX, out.toByteArray());
        }
    }
}
