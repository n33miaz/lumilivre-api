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

import br.com.lumilivre.api.enums.ReservationStatus;
import br.com.lumilivre.api.model.Book;
import br.com.lumilivre.api.model.Reservation;
import jakarta.persistence.LockModeType;

@Repository
public interface ReservationRepository extends JpaRepository<Reservation, UUID> {

    Optional<Reservation> findFirstByBook_IdAndStatusOrderByQueuePositionAsc(UUID bookId, ReservationStatus status);

    @EntityGraph(attributePaths = "book")
    List<Reservation> findByReader_RegistrationNumberOrderByCreatedAtDesc(String registrationNumber);

    /**
     * Segura a linha do livro ate o fim da transacao: a fila e os exemplares livres
     * de um livro so mudam um de cada vez, tambem com dois servidores.
     * Ordem das travas: livro (varios, por id), depois reserva ou exemplar.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT b FROM Book b WHERE b.id = :bookId")
    Optional<Book> lockBook(@Param("bookId") UUID bookId);

    @Query("SELECT r.book.id FROM Reservation r WHERE r.id = :id")
    Optional<UUID> findBookIdById(@Param("id") UUID id);

    Optional<Reservation> findFirstByReader_RegistrationNumberAndBook_IdAndStatusIn(
            String registrationNumber, UUID bookId, List<ReservationStatus> statuses);

    boolean existsByReader_RegistrationNumberAndBook_IdAndStatusIn(
            String registrationNumber, UUID bookId, List<ReservationStatus> statuses);

    @Query("SELECT COALESCE(MAX(r.queuePosition), 0) FROM Reservation r WHERE r.book.id = :bookId AND r.status = 'WAITING'")
    int maxQueuePosition(@Param("bookId") UUID bookId);

    /** Em ordem fixa, para duas execucoes nao travarem os livros uma da outra. */
    @Query("SELECT DISTINCT r.book.id FROM Reservation r WHERE r.status = 'READY' AND r.expiresAt < :now ORDER BY r.book.id")
    List<UUID> findBookIdsWithExpiredPickup(@Param("now") OffsetDateTime now);

    List<Reservation> findByBook_IdAndStatusAndExpiresAtBefore(
            UUID bookId, ReservationStatus status, OffsetDateTime now);

    long countByBook_IdAndStatus(UUID bookId, ReservationStatus status);

    /** Devolve 1 se expirou; 0 se a reserva foi cancelada ou retirada depois da leitura do job. */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE Reservation r SET r.status = EXPIRED WHERE r.id = :id AND r.status = READY AND r.expiresAt < :now")
    int expireIfReady(@Param("id") UUID id, @Param("now") OffsetDateTime now);

    long countByStatus(ReservationStatus status);
}
