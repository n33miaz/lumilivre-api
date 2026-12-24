package br.com.lumilivre.api.service;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import br.com.lumilivre.api.config.MessageResolver;
import br.com.lumilivre.api.domain.policy.ReservationPolicy;
import br.com.lumilivre.api.enums.BookCopyStatus;
import br.com.lumilivre.api.enums.ReservationStatus;
import br.com.lumilivre.api.exception.custom.ResourceNotFoundException;
import br.com.lumilivre.api.model.Book;
import br.com.lumilivre.api.model.OutboxEvent.EventType;
import br.com.lumilivre.api.model.Reservation;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.repository.BookCopyRepository;
import br.com.lumilivre.api.repository.ReservationRepository;
import br.com.lumilivre.api.repository.ReaderRepository;
import br.com.lumilivre.api.security.Auditable;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class ReservationService {

    private final ReservationRepository reservationRepository;
    private final ReaderRepository readerRepository;
    private final BookCopyRepository bookCopyRepository;
    private final OutboxPublisherService outboxPublisher;
    private final MessageResolver messages;
    private final JdbcTemplate jdbc;

    @Auditable(action = "RESERVATION_CREATED", targetParam = "#matricula")
    @Transactional
    public Reservation criarReserva(String matricula, UUID bookId) {
        Reader reader = readerRepository.findByRegistrationNumber(matricula)
                .orElseThrow(() -> ResourceNotFoundException.ofKey("reader.not-found"));

        Book book = reservationRepository.lockBook(bookId)
                .orElseThrow(() -> ResourceNotFoundException.ofKey("book.not-found"));

        long activeReservations = reservationRepository
                .findByReader_RegistrationNumberOrderByCreatedAtDesc(matricula)
                .stream()
                .filter(r -> ReservationPolicy.activeStatuses().contains(r.getStatus()))
                .count();

        boolean alreadyReserved = reservationRepository
                .existsByReader_RegistrationNumberAndBook_IdAndStatusIn(
                        matricula, bookId, ReservationPolicy.activeStatuses());

        ReservationPolicy.validateNewReservation(
                reader.getPenaltyExpiresAt(), activeReservations, alreadyReserved);

        ReaderRecordsService.refuseErased(jdbc, reader.getId());
        int nextPosition = reservationRepository.maxQueuePosition(bookId) + 1;

        Reservation reservation = Reservation.builder()
                .reader(reader)
                .book(book)
                .queuePosition(nextPosition)
                .build();

        Reservation saved = reservationRepository.save(reservation);

        Locale locale = localeFor(reader);
        outboxPublisher.publish(EventType.REQUEST_ACCEPTED, reader.getEmail(),
                messages.resolve("email.reservation-registered.subject", locale),
                messages.resolve("email.reservation-registered.body", locale,
                        book.getTitle(), nextPosition),
                locale);

        return saved;
    }

    @Auditable(action = "RESERVATION_CANCELLED", targetParam = "#reservaId")
    @Transactional
    public void cancelarReserva(UUID reservaId, String matriculaCaller) {
        UUID bookId = reservationRepository.findBookIdById(reservaId)
                .orElseThrow(() -> ResourceNotFoundException.ofKey("reservation.not-found"));
        reservationRepository.lockBook(bookId);
        Reservation reservation = reservationRepository.findById(reservaId)
                .filter(r -> r.getReader().getRegistrationNumber().equals(matriculaCaller))
                .orElseThrow(() -> ResourceNotFoundException.ofKey("reservation.not-found"));
        ReservationPolicy.validateCancellable(reservation.getStatus());

        reservation.setStatus(ReservationStatus.CANCELLED);
        reservationRepository.save(reservation);
        chamarProximoDaFila(bookId);
    }

    /**
     * Um exemplar do livro ficou livre: chama o proximo leitor, se houver exemplar
     * que nenhuma reserva pronta esteja segurando. Quem chama ja travou o livro.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void chamarProximoDaFila(UUID bookId) {
        if (exemplaresLivres(bookId) <= reservasProntas(bookId)) return;

        reservationRepository.findFirstByBook_IdAndStatusOrderByQueuePositionAsc(
                bookId, ReservationStatus.WAITING)
                .ifPresent(next -> {
                    OffsetDateTime now = OffsetDateTime.now();
                    next.setStatus(ReservationStatus.READY);
                    next.setNotifiedAt(now);
                    next.setExpiresAt(ReservationPolicy.calculatePickupDeadline(now));
                    reservationRepository.save(next);

                    Locale locale = localeFor(next.getReader());
                    outboxPublisher.publish(EventType.REQUEST_ACCEPTED,
                            next.getReader().getEmail(),
                            messages.resolve("email.reservation-ready.subject", locale),
                            messages.resolve("email.reservation-ready.body", locale,
                                    next.getBook().getTitle(),
                                    next.getExpiresAt().toLocalDate()),
                            locale);
                });
    }

    /**
     * O leitor esta levando um exemplar, ja marcado como emprestado: recusa se os
     * que sobraram nao cobrem as reservas prontas dos outros, e encerra a reserva
     * dele. Quem chama ja travou o livro.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void atenderReserva(String matricula, UUID bookId) {
        Optional<Reservation> own = reservationRepository
                .findFirstByReader_RegistrationNumberAndBook_IdAndStatusIn(
                        matricula, bookId, ReservationPolicy.activeStatuses());

        if (own.map(Reservation::getStatus).orElse(null) != ReservationStatus.READY) {
            ReservationPolicy.validateCopyNotHeld(exemplaresLivres(bookId), reservasProntas(bookId));
        }
        own.ifPresent(reservation -> {
            reservation.setStatus(ReservationStatus.FULFILLED);
            reservationRepository.save(reservation);
        });
    }

    @Transactional
    public void expirarReservasVencidas() {
        OffsetDateTime now = OffsetDateTime.now();
        int expired = 0;

        for (UUID bookId : reservationRepository.findBookIdsWithExpiredPickup(now)) {
            reservationRepository.lockBook(bookId);
            for (Reservation r : reservationRepository.findByBook_IdAndStatusAndExpiresAtBefore(
                    bookId, ReservationStatus.READY, now)) {
                if (reservationRepository.expireIfReady(r.getId(), now) == 1) {
                    chamarProximoDaFila(bookId);
                    expired++;
                }
            }
        }

        if (expired > 0) {
            log.info("ReservationService: {} reservation(s) expired.", expired);
        }
    }

    private long exemplaresLivres(UUID bookId) {
        return bookCopyRepository.countByBookIdAndStatus(bookId, BookCopyStatus.AVAILABLE);
    }

    private long reservasProntas(UUID bookId) {
        return reservationRepository.countByBook_IdAndStatus(bookId, ReservationStatus.READY);
    }

    private Locale localeFor(Reader reader) {
        if (reader != null && reader.getAppUser() != null
                && reader.getAppUser().getPreferredLocale() != null
                && !reader.getAppUser().getPreferredLocale().isBlank()) {
            return Locale.forLanguageTag(reader.getAppUser().getPreferredLocale());
        }
        return Locale.forLanguageTag("pt-BR");
    }
}
