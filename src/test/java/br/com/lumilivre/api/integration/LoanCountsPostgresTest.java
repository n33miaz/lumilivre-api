package br.com.lumilivre.api.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;

import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.parser.PdfTextExtractor;

import br.com.lumilivre.api.dto.book.BookCardResponse;
import br.com.lumilivre.api.enums.AgeRating;
import br.com.lumilivre.api.enums.BookCopyStatus;
import br.com.lumilivre.api.enums.LoanStatus;
import br.com.lumilivre.api.exception.custom.BusinessRuleException;
import br.com.lumilivre.api.model.Book;
import br.com.lumilivre.api.model.BookCopy;
import br.com.lumilivre.api.model.Genre;
import br.com.lumilivre.api.model.Loan;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.repository.BookCopyRepository;
import br.com.lumilivre.api.repository.BookRepository;
import br.com.lumilivre.api.repository.GenreRepository;
import br.com.lumilivre.api.repository.LoanRepository;
import br.com.lumilivre.api.repository.ReaderRepository;
import br.com.lumilivre.api.service.LoanRequestService;
import br.com.lumilivre.api.service.LoanService;
import br.com.lumilivre.api.service.RecommendationService;
import br.com.lumilivre.api.service.ReportService;
import jakarta.persistence.EntityManagerFactory;

/** Numeros que o banco responde: o valor e quanto custa obte-lo (instrucoes SQL e entidades carregadas). */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "app.scheduling.enabled=false",
        "lumilivre.storage.provider=local",
        "lumilivre.storage.local.base-dir=./build/storage-integration",
        "spring.flyway.locations=classpath:db/migration",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.properties.hibernate.generate_statistics=true"
})
class LoanCountsPostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("lumilivre_loan_counts")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void datasourceProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    private static final OffsetDateTime NOW = OffsetDateTime.now();

    @Autowired
    private LoanService loanService;

    @Autowired
    private LoanRequestService loanRequestService;

    @Autowired
    private RecommendationService recommendationService;

    @Autowired
    private ReportService reportService;

    @Autowired
    private LoanRepository loanRepository;

    @Autowired
    private BookRepository bookRepository;

    @Autowired
    private BookCopyRepository bookCopyRepository;

    @Autowired
    private GenreRepository genreRepository;

    @Autowired
    private ReaderRepository readerRepository;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private CacheManager cacheManager;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void emptyLibrary() {
        jdbc.execute("TRUNCATE loan, loan_request, book_copy, book_genre, book, reader CASCADE");
        cacheManager.getCacheNames().forEach(name -> cacheManager.getCache(name).clear());
    }

    @Test
    void averageReturnDaysIsZeroWithoutCompletedLoans() {
        assertThat(loanRepository.avgReturnDays()).isZero();

        openLoan(newReader(), LoanStatus.ACTIVE, NOW.plusDays(4));

        assertThat(loanRepository.avgReturnDays()).isZero();
    }

    @Test
    void averageReturnDaysGoesFromTheBorrowToTheReturn() throws Exception {
        Reader reader = newReader();
        completedLoan(reader, newBook(), Duration.ofDays(4));
        completedLoan(reader, newBook(), Duration.ofHours(17 * 24 + 12));
        openLoan(reader, LoanStatus.ACTIVE, NOW.plusDays(4));

        Cost<Double> average = measure(loanRepository::avgReturnDays);

        assertThat(average.value()).isCloseTo(10.75, within(0.0001));
        assertThat(average.statements()).isEqualTo(1);
        assertThat(average.entities()).isZero();
    }

    @Test
    void overdueCountAddsTheMarkedAndThePastDueLoans() {
        overdueScenario();

        assertThat(loanService.getContagemAtrasadosReal()).isEqualTo(4);
    }

    @Test
    void overdueCountLoadsNoLoan() throws Exception {
        overdueScenario();

        Cost<Long> overdue = measure(loanService::getContagemAtrasadosReal);

        assertThat(overdue.statements()).isEqualTo(1);
        assertThat(overdue.entities()).isZero();
    }

    @Test
    void readerReportCountsTheLoansOfEveryStatus() throws Exception {
        Reader several = newReader();
        openLoan(several, LoanStatus.ACTIVE, NOW.plusDays(4));
        openLoan(several, LoanStatus.OVERDUE, NOW.minusDays(4));
        completedLoan(several, newBook(), Duration.ofDays(3));
        Reader one = newReader();
        openLoan(one, LoanStatus.ACTIVE, NOW.plusDays(4));
        Reader none = newReader();

        String text = readerReport();

        assertThat(text).containsPattern(several.getRegistrationNumber() + " .*-3\\s")
                .containsPattern(one.getRegistrationNumber() + " .*-1\\s")
                .containsPattern(none.getRegistrationNumber() + " .*-0\\s");
    }

    @Test
    void readerReportCountsAllLoansInOneStatement() throws Exception {
        for (int i = 0; i < 10; i++) {
            openLoan(newReader(), LoanStatus.ACTIVE, NOW.plusDays(4));
        }

        Cost<String> report = measure(this::readerReport);

        // 1 lista, ja com as contas de usuario (lado inverso do OneToOne), + 1 contagem.
        assertThat(report.statements()).isEqualTo(2);
    }

    @Test
    void bookReportCountsAllCopiesInOneStatement() throws Exception {
        for (int i = 0; i < 10; i++) {
            Book book = newBook();
            for (int copies = 0; copies < i % 3; copies++) {
                newCopy(book);
            }
        }

        Cost<String> report = measure(() -> {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            reportService.gerarRelatorioLivrosFiltrados(
                    out, null, null, null, null, null, null, null, null, Locale.US);
            return textOf(out);
        });

        // Livros com 0, 1 e 2 exemplares: 9 ao todo, em 10 titulos.
        assertThat(report.value()).containsPattern("10\\s+TITLES\\s+9\\s+COPIES");
        assertThat(report.statements()).isEqualTo(2);
    }

    @Test
    void recommendationsLoadNoLoanOfTheReader() throws Exception {
        Reader reader = newReader();
        List<Genre> genres = genreRepository.findAll().subList(0, 3);
        for (int i = 0; i < 6; i++) {
            completedLoan(reader, newBook(genres.get(i % 2)), Duration.ofDays(3));
        }
        Book suggested = newBook(genres.get(0));
        newBook(genres.get(2));

        Cost<List<BookCardResponse>> cards = measure(
                () -> recommendationService.recommendForReader(reader.getRegistrationNumber()));

        assertThat(cards.value()).extracting(BookCardResponse::getId).containsExactly(suggested.getId());
        assertThat(cards.statements()).isEqualTo(3);
        assertThat(cards.entities()).isZero();
    }

    @Test
    void recommendationsFallBackToTheBestRatedWithoutGenres() {
        Reader reader = newReader();
        Book withoutGenre = newBook();
        completedLoan(reader, withoutGenre, Duration.ofDays(3));

        assertThat(recommendationService.recommendForReader(reader.getRegistrationNumber()))
                .extracting(BookCardResponse::getId).containsExactly(withoutGenre.getId());
    }

    @Test
    void requestByBookLoadsOnlyTheRowsItNeeds() throws Exception {
        Reader reader = newReader();
        for (int i = 0; i < 5; i++) {
            Book other = newBook();
            newCopy(other);
            request(reader, other);
        }
        Book book = newBook();
        for (int i = 0; i < 6; i++) {
            newCopy(book);
        }

        Cost<String> created = measure(() -> request(reader, book));

        assertThat(created.value()).isEqualTo("request.created");
        // Leitor, livro e os 6 exemplares que a trava segura; nenhum dos 5 pedidos anteriores.
        assertThat(created.entities()).isEqualTo(8);
        assertThatThrownBy(() -> request(reader, book)).isInstanceOf(BusinessRuleException.class)
                .hasMessageContaining("request.already-pending");
    }

    private String request(Reader reader, Book book) {
        return loanRequestService.solicitarEmprestimoPorLivro(reader.getRegistrationNumber(), book.getId());
    }

    private void overdueScenario() {
        Reader reader = newReader();
        openLoan(reader, LoanStatus.OVERDUE, NOW.minusDays(5));
        openLoan(reader, LoanStatus.ACTIVE, NOW.minusDays(1));
        openLoan(reader, LoanStatus.ACTIVE, NOW.minusDays(2));
        openLoan(reader, LoanStatus.ACTIVE, NOW.minusDays(3));
        openLoan(reader, LoanStatus.ACTIVE, NOW.plusDays(1));
        completedLoan(reader, newBook(), Duration.ofDays(30));
    }

    private String readerReport() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        reportService.gerarRelatorioLeitoresPorFiltros(out, null, null, null, null, null, null, Locale.US);
        return textOf(out);
    }

    private static String textOf(ByteArrayOutputStream pdf) throws Exception {
        try (PdfReader reader = new PdfReader(pdf.toByteArray())) {
            PdfTextExtractor extractor = new PdfTextExtractor(reader);
            List<String> pages = new ArrayList<>();
            for (int page = 1; page <= reader.getNumberOfPages(); page++) {
                pages.add(extractor.getTextFromPage(page));
            }
            return String.join("\n", pages);
        }
    }

    private <T> Cost<T> measure(Callable<T> action) throws Exception {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();
        T value = action.call();
        return new Cost<>(value, statistics.getPrepareStatementCount(), statistics.getEntityLoadCount());
    }

    private void completedLoan(Reader reader, Book book, Duration held) {
        OffsetDateTime borrowedAt = NOW.minusDays(40);
        loanRepository.save(Loan.builder().reader(reader).bookCopy(newCopy(book)).status(LoanStatus.COMPLETED)
                .borrowedAt(borrowedAt).dueAt(borrowedAt.plusDays(14)).returnedAt(borrowedAt.plus(held)).build());
    }

    private void openLoan(Reader reader, LoanStatus status, OffsetDateTime dueAt) {
        BookCopy copy = newCopy(newBook());
        copy.setStatus(BookCopyStatus.BORROWED);
        loanRepository.save(Loan.builder().reader(reader).bookCopy(bookCopyRepository.save(copy)).status(status)
                .borrowedAt(dueAt.minusDays(14)).dueAt(dueAt).build());
    }

    private Book newBook(Genre... genres) {
        return bookRepository.save(Book.builder()
                .title("Livro Teste")
                .publisher("Editora Teste")
                .ageRating(AgeRating.values()[0])
                .genres(Set.of(genres))
                .build());
    }

    private BookCopy newCopy(Book book) {
        return bookCopyRepository.save(BookCopy.builder()
                .copyCode("T-" + shortId())
                .book(book)
                .shelfLocation("A-01")
                .build());
    }

    private Reader newReader() {
        String id = shortId();
        Reader reader = new Reader();
        reader.setRegistrationNumber(id);
        reader.setFullName("Leitor Teste");
        reader.setEmail(id + "@lumilivre.test");
        return readerRepository.save(reader);
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private record Cost<T>(T value, long statements, long entities) {
    }
}
