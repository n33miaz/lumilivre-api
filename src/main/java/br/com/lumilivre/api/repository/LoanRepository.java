package br.com.lumilivre.api.repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import br.com.lumilivre.api.dto.common.IdCount;
import br.com.lumilivre.api.dto.loan.LoanListItem;
import br.com.lumilivre.api.enums.LoanStatus;
import br.com.lumilivre.api.model.Loan;

@Repository
public interface LoanRepository extends JpaRepository<Loan, UUID> {

    /** O que a resposta de um emprestimo mostra: ela e montada fora da transacao. */
    @Override
    @EntityGraph(attributePaths = {"reader.course", "reader.appUser", "bookCopy.book"})
    Optional<Loan> findById(UUID id);

    /** A conta vem junto porque o lado inverso do OneToOne nunca e LAZY: sem o join, uma consulta por leitor. */
    @EntityGraph(attributePaths = {"reader.appUser", "bookCopy.book"})
    List<Loan> findByStatusIn(List<LoanStatus> statuses);

    long countByStatusIn(List<LoanStatus> statuses);

    long countByStatus(LoanStatus status);

    // Contagens usadas pelo resumo por status (status-summary). Reproduzem, como
    // COUNT, exatamente os ramos do filtro avançado, e recebem o início do dia da
    // biblioteca: ativo = ACTIVE que vence hoje ou depois; atrasado = OVERDUE ou
    // ACTIVE que venceu antes de hoje; vence hoje = dueAt dentro do dia. Assim o
    // número da aba bate com a lista filtrada.
    long countByStatusAndDueAtGreaterThanEqual(LoanStatus status, OffsetDateTime startOfDay);

    @Query("SELECT COUNT(e) FROM Loan e WHERE e.status = OVERDUE OR (e.status = ACTIVE AND e.dueAt < :startOfDay)")
    long countOverdue(@Param("startOfDay") OffsetDateTime startOfDay);

    long countByDueAtGreaterThanEqualAndDueAtBefore(OffsetDateTime startOfDay, OffsetDateTime startOfNextDay);

    /** Uma so instrucao: o emprestimo devolvido ao mesmo tempo ja nao esta ACTIVE e fica como esta. */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE Loan e SET e.status = OVERDUE WHERE e.status = ACTIVE AND e.dueAt < :limit")
    int markOverdueDueBefore(@Param("limit") OffsetDateTime limit);

    /** Na ordem de registro, como as duas listas abaixo: sem ORDER BY, os joins mudariam a ordem. */
    @EntityGraph(attributePaths = {"reader.course", "reader.appUser", "bookCopy.book"})
    @Query("SELECT e FROM Loan e WHERE e.reader.registrationNumber = :matricula ORDER BY e.createdAt")
    List<Loan> findByReader_RegistrationNumber(@Param("matricula") String matricula);

    List<Loan> findByBookCopy_CopyCode(String copyCode);

    boolean existsByBookCopy_CopyCodeAndStatusIn(String copyCode, List<LoanStatus> statuses);

    long countByReader_RegistrationNumberAndStatus(String registrationNumber, LoanStatus status);

    @Query("""
            SELECT new br.com.lumilivre.api.dto.loan.LoanListItem(
                e.id,
                e.status,
                l.title,
                ex.copyCode,
                a.fullName,
                a.registrationNumber,
                c.name,
                e.borrowedAt,
                e.dueAt,
                e.returnedAt
            )
            FROM Loan e
            JOIN e.reader a
            JOIN e.bookCopy ex
            JOIN ex.book l
            LEFT JOIN a.course c
            WHERE LOWER(a.fullName) LIKE LOWER(CONCAT('%', :texto, '%'))
               OR a.registrationNumber LIKE CONCAT('%', :texto, '%')
               OR LOWER(l.title) LIKE LOWER(CONCAT('%', :texto, '%'))
               OR ex.copyCode LIKE CONCAT('%', :texto, '%')
            """)
    Page<LoanListItem> searchListItems(@Param("texto") String texto, Pageable pageable);

    @Query("""
            SELECT new br.com.lumilivre.api.dto.loan.LoanListItem(
                e.id,
                e.status,
                l.title,
                ex.copyCode,
                a.fullName,
                a.registrationNumber,
                c.name,
                e.borrowedAt,
                e.dueAt,
                e.returnedAt
            )
            FROM Loan e
            JOIN e.reader a
            JOIN e.bookCopy ex
            JOIN ex.book l
            LEFT JOIN a.course c
            WHERE
            (
                (:statusEmprestimo IS NULL) OR
                (:statusEmprestimo = 'COMPLETED' AND e.status = br.com.lumilivre.api.enums.LoanStatus.COMPLETED) OR
                (:statusEmprestimo = 'OVERDUE' AND (e.status = br.com.lumilivre.api.enums.LoanStatus.OVERDUE OR (e.status = br.com.lumilivre.api.enums.LoanStatus.ACTIVE AND e.dueAt < :startOfDay))) OR
                (:statusEmprestimo = 'ACTIVE' AND (e.status = br.com.lumilivre.api.enums.LoanStatus.ACTIVE AND e.dueAt >= :startOfDay))
            )
            AND (:tombo IS NULL OR ex.copyCode ILIKE :tombo)
            AND (:livroNome IS NULL OR l.title ILIKE :livroNome)
            AND (:leitorNomeCompleto IS NULL OR a.fullName ILIKE :leitorNomeCompleto)
            AND (cast(:dataEmprestimoInicio as timestamp) IS NULL OR e.borrowedAt >= :dataEmprestimoInicio)
            AND (cast(:dataEmprestimoFim as timestamp) IS NULL OR e.borrowedAt < :dataEmprestimoFim)
            AND (cast(:dataDevolucaoInicio as timestamp) IS NULL OR e.dueAt >= :dataDevolucaoInicio)
            AND (cast(:dataDevolucaoFim as timestamp) IS NULL OR e.dueAt < :dataDevolucaoFim)
            """)
    Page<LoanListItem> searchAdvancedListItems(
            @Param("statusEmprestimo") String statusEmprestimo,
            @Param("tombo") String tombo,
            @Param("livroNome") String livroNome,
            @Param("leitorNomeCompleto") String leitorNomeCompleto,
            @Param("dataEmprestimoInicio") OffsetDateTime dataEmprestimoInicio,
            @Param("dataEmprestimoFim") OffsetDateTime dataEmprestimoFim,
            @Param("dataDevolucaoInicio") OffsetDateTime dataDevolucaoInicio,
            @Param("dataDevolucaoFim") OffsetDateTime dataDevolucaoFim,
            @Param("startOfDay") OffsetDateTime startOfDay,
            Pageable pageable);

    @Query("""
            SELECT e
            FROM Loan e
            JOIN FETCH e.bookCopy ex
            JOIN FETCH ex.book
            JOIN FETCH e.reader a
            LEFT JOIN FETCH a.course
            LEFT JOIN FETCH a.appUser
            WHERE a.registrationNumber = :matricula
              AND e.status = br.com.lumilivre.api.enums.LoanStatus.ACTIVE
            ORDER BY e.createdAt
            """)
    List<Loan> findActiveLoansForReader(@Param("matricula") String matricula);

    @Query("""
            SELECT e
            FROM Loan e
            JOIN FETCH e.bookCopy ex
            JOIN FETCH ex.book
            JOIN FETCH e.reader a
            LEFT JOIN FETCH a.course
            LEFT JOIN FETCH a.appUser
            WHERE a.registrationNumber = :matricula
              AND e.status = br.com.lumilivre.api.enums.LoanStatus.COMPLETED
            ORDER BY e.createdAt
            """)
    List<Loan> findLoanHistoryForReader(@Param("matricula") String matricula);

    @Query("""
            SELECT new br.com.lumilivre.api.dto.loan.LoanListItem(
                e.id,
                e.status,
                l.title,
                ex.copyCode,
                a.fullName,
                a.registrationNumber,
                c.name,
                e.borrowedAt,
                e.dueAt,
                e.returnedAt
            )
            FROM Loan e
            JOIN e.bookCopy ex
            JOIN ex.book l
            JOIN e.reader a
            LEFT JOIN a.course c
            """)
    Page<LoanListItem> findLoanListItems(Pageable pageable);

    @Query("""
            SELECT DISTINCT e FROM Loan e
            LEFT JOIN FETCH e.reader a
            LEFT JOIN FETCH a.course
            LEFT JOIN FETCH a.academicModule
            LEFT JOIN FETCH a.appUser
            LEFT JOIN FETCH e.bookCopy ex
            LEFT JOIN FETCH ex.book l
            WHERE (cast(:inicio as timestamp) IS NULL OR e.borrowedAt >= :inicio)
              AND (cast(:fim as timestamp) IS NULL OR e.borrowedAt <= :fim)
              AND (:status IS NULL OR e.status = :status)
              AND (:matriculaLeitor IS NULL OR a.registrationNumber ILIKE :matriculaLeitor OR a.fullName ILIKE :matriculaLeitor)
              AND (cast(:idCurso as integer) IS NULL OR a.course.id = :idCurso)
              AND (cast(:idModulo as integer) IS NULL OR a.academicModule.id = :idModulo)
              AND (
                    :isbnOuTombo IS NULL
                    OR ex.copyCode ILIKE :isbnOuTombo
                    OR l.isbn ILIKE :isbnOuTombo
                    OR l.title ILIKE :isbnOuTombo
              )
            ORDER BY e.borrowedAt DESC
            """)
    List<Loan> findForReport(
            @Param("inicio") OffsetDateTime inicio,
            @Param("fim") OffsetDateTime fim,
            @Param("status") LoanStatus status,
            @Param("matriculaLeitor") String matriculaLeitor,
            @Param("idCurso") Integer idCurso,
            @Param("isbnOuTombo") String isbnOuTombo,
            @Param("idModulo") Integer idModulo);

    @Query("""
            SELECT new br.com.lumilivre.api.dto.loan.LoanListItem(
                e.id,
                e.status,
                l.title,
                ex.copyCode,
                a.fullName,
                a.registrationNumber,
                c.name,
                e.borrowedAt,
                e.dueAt,
                e.returnedAt
            )
            FROM Loan e
            JOIN e.reader a
            LEFT JOIN a.course c
            JOIN e.bookCopy ex
            JOIN ex.book l
            WHERE e.status IN (br.com.lumilivre.api.enums.LoanStatus.ACTIVE, br.com.lumilivre.api.enums.LoanStatus.OVERDUE)
            ORDER BY e.dueAt ASC
            """)
    List<LoanListItem> findActiveAndOverdueItems();

    @Query("""
            SELECT new br.com.lumilivre.api.dto.loan.LoanListItem(
                e.id,
                e.status,
                l.title,
                ex.copyCode,
                a.fullName,
                a.registrationNumber,
                c.name,
                e.borrowedAt,
                e.dueAt,
                e.returnedAt
            )
            FROM Loan e
            JOIN e.reader a
            LEFT JOIN a.course c
            JOIN e.bookCopy ex
            JOIN ex.book l
            WHERE e.status = br.com.lumilivre.api.enums.LoanStatus.OVERDUE
               OR (e.status = br.com.lumilivre.api.enums.LoanStatus.ACTIVE AND e.dueAt < :startOfDay)
            ORDER BY e.dueAt ASC
            """)
    List<LoanListItem> findOverdueItems(@Param("startOfDay") OffsetDateTime startOfDay);

    /**
     * Dias entre o emprestimo e a devolucao, com decimais; zero sem devolucoes. A
     * mesma conta de mv_dashboard_stats.
     */
    @Query(value = """
            SELECT CAST(COALESCE(AVG(EXTRACT(EPOCH FROM (returned_at - borrowed_at)) / 86400.0), 0) AS double precision)
            FROM loan
            WHERE status = 'COMPLETED'
              AND borrowed_at IS NOT NULL
              AND returned_at IS NOT NULL
            """, nativeQuery = true)
    Double avgReturnDays();

    /** Emprestimos de cada leitor, em qualquer status; quem nao tem nenhum fica de fora. */
    @Query(value = """
            SELECT reader_id AS id, COUNT(*) AS total
            FROM loan
            WHERE reader_id = ANY(:readerIds)
            GROUP BY reader_id
            """, nativeQuery = true)
    List<IdCount> countByReaders(@Param("readerIds") UUID[] readerIds);

    @Query("""
            SELECT DISTINCT LOWER(g.name)
            FROM Loan e
            JOIN e.bookCopy.book.genres g
            WHERE e.reader.registrationNumber = :matricula
            """)
    List<String> findBorrowedGenreNames(@Param("matricula") String matricula);

    @Query("""
            SELECT DISTINCT e.bookCopy.book.id
            FROM Loan e
            WHERE e.reader.registrationNumber = :matricula
            """)
    List<UUID> findBorrowedBookIds(@Param("matricula") String matricula);
}
