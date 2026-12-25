package br.com.lumilivre.api.repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import br.com.lumilivre.api.dto.book.BookCopyCounts;
import br.com.lumilivre.api.dto.common.IdCount;
import br.com.lumilivre.api.enums.BookCopyStatus;
import br.com.lumilivre.api.model.BookCopy;
import jakarta.persistence.LockModeType;

@Repository
public interface BookCopyRepository extends JpaRepository<BookCopy, UUID> {

    @EntityGraph(attributePaths = "book")
    Optional<BookCopy> findByCopyCode(String copyCode);

    /** Mesma busca, segurando a linha ate o fim da transacao: editar e emprestar nao se cruzam. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT e FROM BookCopy e WHERE e.copyCode = :copyCode")
    Optional<BookCopy> findByCopyCodeForUpdate(@Param("copyCode") String copyCode);

    /** Serializa os pedidos de um mesmo livro; a ordem fixa evita deadlock entre eles. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT e FROM BookCopy e WHERE e.book.id = :bookId ORDER BY e.id")
    List<BookCopy> findAllByBookIdForUpdate(@Param("bookId") UUID bookId);

    /**
     * Toma o exemplar numa unica instrucao: de dois balcoes ao mesmo tempo, so um
     * recebe 1. A entidade ja carregada na sessao nao e atualizada.
     *
     * @return 1 quando o exemplar estava disponivel, 0 quando nao estava
     */
    @Modifying(flushAutomatically = true)
    @Query("""
            UPDATE BookCopy e
               SET e.status = br.com.lumilivre.api.enums.BookCopyStatus.BORROWED
             WHERE e.id = :id
               AND e.status = br.com.lumilivre.api.enums.BookCopyStatus.AVAILABLE
            """)
    int borrowIfAvailable(@Param("id") UUID id);

    boolean existsByCopyCode(String copyCode);

    List<BookCopy> findByBook_Id(UUID bookId);

    @Query("SELECT e FROM BookCopy e WHERE e.book.isbn = :isbn")
    List<BookCopy> findAllByBookIsbn(@Param("isbn") String isbn);

    @Query("SELECT e FROM BookCopy e JOIN FETCH e.book b LEFT JOIN FETCH b.genres WHERE b.id = :bookId")
    List<BookCopy> findAllByBookIdWithDetails(@Param("bookId") UUID bookId);

    long countByBook_Id(UUID bookId);

    void deleteAllByBook_Id(UUID bookId);

    List<BookCopy> findAllByBook_Id(UUID bookId);

    @Query("SELECT COUNT(e) FROM BookCopy e WHERE e.book.id = :bookId AND e.status = :status")
    long countByBookIdAndStatus(@Param("bookId") UUID bookId, @Param("status") BookCopyStatus status);

    /**
     * Total e disponiveis numa consulta so, para a ficha do livro poder mostrar
     * disponibilidade sem pagar duas idas ao banco.
     *
     * <p>Agregacao sobre conjunto vazio devolve uma linha com zeros, e nao
     * nenhuma linha: livro sem exemplar responde 0/0, que e uma resposta, e nao
     * ausencia de dado.
     */
    @Query("""
            SELECT new br.com.lumilivre.api.dto.book.BookCopyCounts(
                COUNT(e.id),
                COUNT(CASE WHEN e.status = :available THEN e.id END))
            FROM BookCopy e
            WHERE e.book.id = :bookId
            """)
    BookCopyCounts contarExemplares(@Param("bookId") UUID bookId,
            @Param("available") BookCopyStatus available);

    Optional<BookCopy> findFirstByBook_IdAndStatus(UUID bookId, BookCopyStatus status);

    /** Exemplares de cada livro; livro sem exemplar fica de fora. */
    @Query(value = """
            SELECT book_id AS id, COUNT(*) AS total
            FROM book_copy
            WHERE book_id = ANY(:bookIds)
            GROUP BY book_id
            """, nativeQuery = true)
    List<IdCount> countByBooks(@Param("bookIds") UUID[] bookIds);

    @Query("""
          SELECT ex FROM BookCopy ex
          JOIN FETCH ex.book l
          WHERE (:status IS NULL OR ex.status = :status)
            AND (:isbnOuTombo IS NULL
                 OR ex.copyCode ILIKE :isbnOuTombo
                 OR l.isbn ILIKE :isbnOuTombo
                 OR l.title ILIKE :isbnOuTombo)
            AND (cast(:inicio as timestamp) IS NULL OR ex.createdAt >= :inicio)
            AND (cast(:fim as timestamp) IS NULL OR ex.createdAt <= :fim)
          ORDER BY l.title, ex.copyCode
      """)
    List<BookCopy> findForReport(
            @Param("status") BookCopyStatus status,
            @Param("isbnOuTombo") String isbnOuTombo,
            @Param("inicio") OffsetDateTime inicio,
            @Param("fim") OffsetDateTime fim);

    default Optional<BookCopy> findFirstAvailable(UUID bookId) {
        return findFirstByBook_IdAndStatus(bookId, BookCopyStatus.AVAILABLE);
    }
}
