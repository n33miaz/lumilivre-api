package br.com.lumilivre.api.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import br.com.lumilivre.api.enums.LoanRequestStatus;
import br.com.lumilivre.api.model.LoanRequest;
import jakarta.persistence.LockModeType;

@Repository
public interface LoanRequestRepository extends JpaRepository<LoanRequest, UUID> {

    List<LoanRequest> findByReader_RegistrationNumberAndStatus(String registrationNumber, LoanRequestStatus status);

    boolean existsByReader_RegistrationNumberAndStatusAndBookCopy_Book_Id(
            String registrationNumber, LoanRequestStatus status, UUID bookId);

    /**
     * As listas trazem o leitor e o livro que a resposta mostra, e a conta do leitor, que
     * nunca e LAZY. Com os joins o banco escolheria a ordem: aqui ela e a de chegada.
     */
    @EntityGraph(attributePaths = {"reader.appUser", "bookCopy.book"})
    @Query("SELECT q FROM LoanRequest q WHERE q.status = :status ORDER BY q.createdAt")
    List<LoanRequest> findByStatus(@Param("status") LoanRequestStatus status);

    @EntityGraph(attributePaths = {"reader.appUser", "bookCopy.book"})
    List<LoanRequest> findAllByOrderByRequestedAtDesc();

    @EntityGraph(attributePaths = {"reader.appUser", "bookCopy.book"})
    List<LoanRequest> findByReader_RegistrationNumberOrderByRequestedAtDesc(String registrationNumber);

    long countByStatus(LoanRequestStatus status);

    /**
     * Segura o leitor do pedido, sem ler o pedido: espera uma anonimizacao em andamento
     * e segura a proxima ate o commit, com a mesma trava da chave estrangeira.
     * Ordem das travas: leitor, depois pedido.
     */
    @Query(value = """
            SELECT r.id FROM reader r JOIN loan_request q ON q.reader_id = r.id
            WHERE q.id = :id FOR KEY SHARE OF r
            """, nativeQuery = true)
    Optional<UUID> lockReaderOf(@Param("id") UUID id);

    /** Segura o pedido ate o fim da transacao: ele e respondido uma vez so. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT q FROM LoanRequest q WHERE q.id = :id")
    Optional<LoanRequest> findByIdForUpdate(@Param("id") UUID id);
}
