package br.com.lumilivre.api.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/** Indice que garante um unico emprestimo aberto por exemplar, em banco vazio, com dados e com duplicados. */
@Testcontainers(disabledWithoutDocker = true)
class OpenLoanIndexMigrationTest {

    private static final String PREVIOUS_VERSION = "9";
    private static final String INDEX = "uq_loan_open_book_copy";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("lumilivre_open_loan")
            .withUsername("test")
            .withPassword("test");

    @BeforeEach
    void databaseAtThePreviousVersion() {
        Flyway previous = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion(PREVIOUS_VERSION))
                .cleanDisabled(false)
                .load();
        previous.clean();
        previous.migrate();
    }

    @Test
    void createsTheIndexOnAnEmptyTable() throws Exception {
        assertThat(migrateCollectingWarnings()).isEmpty();
        assertThat(indexExists()).isTrue();
    }

    @Test
    void createsTheIndexWithDataAndThenRefusesASecondOpenLoan() throws Exception {
        insertCopy();
        insertLoan("COMPLETED");
        insertLoan("COMPLETED");
        insertLoan("OVERDUE");

        assertThat(migrateCollectingWarnings()).isEmpty();

        assertThat(indexExists()).isTrue();
        assertThatThrownBy(() -> insertLoan("ACTIVE"))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining(INDEX);
        insertLoan("COMPLETED");
        assertThat(query("SELECT id::text FROM loan")).hasSize(4);
    }

    @Test
    void keepsStartingAndTouchesNoDataWhenDuplicatesExist() throws Exception {
        insertCopy();
        insertLoan("ACTIVE");
        insertLoan("OVERDUE");
        String snapshot = "SELECT id || status || updated_at FROM loan ORDER BY id";
        List<String> before = query(snapshot);

        List<String> warnings = migrateCollectingWarnings();

        assertThat(indexExists()).isFalse();
        assertThat(query(snapshot)).isEqualTo(before);
        assertThat(warnings).hasSize(1);
        String warning = warnings.get(0);
        assertThat(warning).contains(INDEX + " was NOT created");

        // O que o log manda rodar tem de funcionar copiado e colado.
        assertThat(query(between(warning, "List them with: ", ";"))).hasSize(2);
        execute("UPDATE loan SET status = 'COMPLETED', returned_at = now() WHERE status = 'OVERDUE'");
        execute(between(warning, "extra loans, run: ", ";"));
        assertThat(indexExists()).isTrue();
    }

    private static List<String> migrateCollectingWarnings() {
        Logger logger = (Logger) LoggerFactory.getLogger("org.flywaydb");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertThat(Flyway.configure()
                    .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                    .locations("classpath:db/migration")
                    .load()
                    .migrate().success).isTrue();
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list.stream()
                .filter(event -> event.getLevel().isGreaterOrEqual(Level.WARN))
                .map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains(INDEX))
                .toList();
    }

    private static String between(String text, String start, String end) {
        int from = text.indexOf(start) + start.length();
        return text.substring(from, text.indexOf(end, from));
    }

    private static boolean indexExists() throws SQLException {
        return !query("SELECT indexname FROM pg_indexes WHERE indexname = '" + INDEX + "'").isEmpty();
    }

    private static void insertCopy() throws SQLException {
        execute("INSERT INTO reader (registration_number, full_name) VALUES ('R1', 'Leitor Teste')");
        execute("INSERT INTO book (title, publisher, age_rating) VALUES ('Livro Teste', 'Editora', 'LIVRE')");
        execute("INSERT INTO book_copy (copy_code, book_id, shelf_location) SELECT 'T1', id, 'A-01' FROM book");
    }

    private static void insertLoan(String status) throws SQLException {
        execute("INSERT INTO loan (borrowed_at, due_at, status, reader_id, book_copy_id) "
                + "SELECT now() - INTERVAL '20 days', now() - INTERVAL '6 days', '" + status + "', r.id, c.id "
                + "FROM reader r, book_copy c");
    }

    private static void execute(String sql) throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static List<String> query(String sql) throws SQLException {
        try (Connection connection = connect();
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            List<String> rows = new ArrayList<>();
            while (resultSet.next()) {
                rows.add(resultSet.getString(1));
            }
            return rows;
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
