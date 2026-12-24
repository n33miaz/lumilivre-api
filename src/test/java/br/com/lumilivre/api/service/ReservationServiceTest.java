package br.com.lumilivre.api.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import br.com.lumilivre.api.config.MessageResolver;
import br.com.lumilivre.api.enums.BookCopyStatus;
import br.com.lumilivre.api.enums.ReservationStatus;
import br.com.lumilivre.api.exception.custom.ResourceNotFoundException;
import br.com.lumilivre.api.exception.custom.BusinessRuleException;
import br.com.lumilivre.api.model.Book;
import br.com.lumilivre.api.model.OutboxEvent.EventType;
import br.com.lumilivre.api.model.Reservation;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.repository.BookCopyRepository;
import br.com.lumilivre.api.repository.ReservationRepository;
import br.com.lumilivre.api.repository.ReaderRepository;

@ExtendWith(MockitoExtension.class)
class ReservationServiceTest {

    private static final UUID BOOK_ID = UUID.fromString("00000000-0000-0000-0000-000000000010");
    private static final UUID RESERVATION_ID = UUID.fromString("00000000-0000-0000-0000-000000000007");

    @Mock
    private ReservationRepository reservationRepository;

    @Mock
    private ReaderRepository readerRepository;

    @Mock
    private BookCopyRepository bookCopyRepository;

    @Mock
    private OutboxPublisherService outboxPublisher;

    @Mock
    private MessageResolver messages;

    @Mock
    private JdbcTemplate jdbc;

    @InjectMocks
    private ReservationService service;

    @BeforeEach
    void stubMessageResolver() {
        lenient().when(messages.resolve(anyString(), any(Locale.class)))
                .thenAnswer(this::resolveMessage);
        lenient().when(messages.resolve(anyString(), any(Locale.class), any()))
                .thenAnswer(this::resolveMessage);
        lenient().when(messages.resolve(anyString(), any(Locale.class), any(), any()))
                .thenAnswer(this::resolveMessage);
    }

    private String resolveMessage(InvocationOnMock invocation) {
        String key = invocation.getArgument(0);
        Object[] args = invocation.getArguments();
        String first = args.length >= 3 && args[2] != null ? String.valueOf(args[2]) : "";
        String second = args.length >= 4 && args[3] != null ? String.valueOf(args[3]) : "";
        return switch (key) {
            case "email.reservation-registered.subject" -> "Reserva registrada";
            case "email.reservation-registered.body" ->
                "Sua reserva do livro '" + first + "' foi registrada (posição " + second + " na fila).";
            case "email.reservation-ready.subject" -> "Livro disponível para retirada";
            case "email.reservation-ready.body" ->
                "O livro '" + first + "' está disponível. Retire até " + second + ".";
            default -> key;
        };
    }

    @Test
    void criarReservaSavesNextQueuePositionAndPublishesOutbox() {
        when(readerRepository.findByRegistrationNumber("12345")).thenReturn(Optional.of(reader("12345")));
        when(reservationRepository.lockBook(BOOK_ID)).thenReturn(Optional.of(book()));
        when(reservationRepository.findByReader_RegistrationNumberOrderByCreatedAtDesc("12345")).thenReturn(List.of());
        when(reservationRepository.existsByReader_RegistrationNumberAndBook_IdAndStatusIn(eq("12345"), eq(BOOK_ID), any()))
                .thenReturn(false);
        when(reservationRepository.maxQueuePosition(BOOK_ID)).thenReturn(2);
        when(reservationRepository.save(any(Reservation.class))).thenAnswer(invocation -> invocation.getArgument(0));

        Reservation reservation = service.criarReserva("12345", BOOK_ID);

        assertThat(reservation.getReader().getRegistrationNumber()).isEqualTo("12345");
        assertThat(reservation.getBook().getId()).isEqualTo(BOOK_ID);
        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.WAITING);
        assertThat(reservation.getQueuePosition()).isEqualTo(3);
        verify(outboxPublisher).publishToReader(
                eq(EventType.REQUEST_ACCEPTED),
                argThat(to -> "leitor@lumilivre.test".equals(to.getEmail())),
                eq("Reserva registrada"),
                org.mockito.ArgumentMatchers.contains("3"),
                any());
    }

    @Test
    void criarReservaRejectsDuplicateActiveReservation() {
        when(readerRepository.findByRegistrationNumber("12345")).thenReturn(Optional.of(reader("12345")));
        when(reservationRepository.lockBook(BOOK_ID)).thenReturn(Optional.of(book()));
        when(reservationRepository.findByReader_RegistrationNumberOrderByCreatedAtDesc("12345")).thenReturn(List.of());
        when(reservationRepository.existsByReader_RegistrationNumberAndBook_IdAndStatusIn(eq("12345"), eq(BOOK_ID), any()))
                .thenReturn(true);

        assertThatThrownBy(() -> service.criarReserva("12345", BOOK_ID))
                .isInstanceOf(BusinessRuleException.class)
                .hasMessage("reservation.policy.already-active");

        verify(reservationRepository, never()).save(any());
        verify(outboxPublisher, never()).publishToReader(any(), any(), any(), any(), any());
    }

    @Test
    void cancelarReservaRequiresOwningReader() {
        Reservation reservation = reservation("12345", ReservationStatus.WAITING);
        when(reservationRepository.findBookIdById(RESERVATION_ID)).thenReturn(Optional.of(BOOK_ID));
        when(reservationRepository.findById(RESERVATION_ID)).thenReturn(Optional.of(reservation));

        assertThatThrownBy(() -> service.cancelarReserva(RESERVATION_ID, "99999"))
                .isInstanceOf(ResourceNotFoundException.class);

        verify(reservationRepository, never()).save(any());
    }

    @Test
    void cancelarReservaMarksCancelledForOwner() {
        Reservation reservation = reservation("12345", ReservationStatus.WAITING);
        when(reservationRepository.findBookIdById(RESERVATION_ID)).thenReturn(Optional.of(BOOK_ID));
        when(reservationRepository.findById(RESERVATION_ID)).thenReturn(Optional.of(reservation));

        service.cancelarReserva(RESERVATION_ID, "12345");

        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.CANCELLED);
        verify(reservationRepository).save(reservation);
    }

    @Test
    void chamarProximoDaFilaMarksReadyAndPublishesOutbox() {
        Reservation reservation = reservation("12345", ReservationStatus.WAITING);
        when(bookCopyRepository.countByBookIdAndStatus(BOOK_ID, BookCopyStatus.AVAILABLE)).thenReturn(1L);
        when(reservationRepository.findFirstByBook_IdAndStatusOrderByQueuePositionAsc(BOOK_ID, ReservationStatus.WAITING))
                .thenReturn(Optional.of(reservation));

        service.chamarProximoDaFila(BOOK_ID);

        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.READY);
        assertThat(reservation.getNotifiedAt()).isNotNull();
        assertThat(reservation.getExpiresAt()).isAfter(reservation.getNotifiedAt());
        verify(reservationRepository).save(reservation);
        verify(outboxPublisher).publishToReader(
                eq(EventType.REQUEST_ACCEPTED),
                argThat(to -> "leitor@lumilivre.test".equals(to.getEmail())),
                org.mockito.ArgumentMatchers.contains("dispon"),
                org.mockito.ArgumentMatchers.contains("Livro Teste"),
                any());
    }

    @Test
    void expirarReservasVencidasMarksExpiredAndNotifiesNext() {
        Reservation expired = reservation("12345", ReservationStatus.READY);
        expired.setExpiresAt(OffsetDateTime.now().minusDays(1));

        when(reservationRepository.findBookIdsWithExpiredPickup(any())).thenReturn(List.of(BOOK_ID));
        when(reservationRepository.findByBook_IdAndStatusAndExpiresAtBefore(
                eq(BOOK_ID), eq(ReservationStatus.READY), any())).thenReturn(List.of(expired));
        when(bookCopyRepository.countByBookIdAndStatus(BOOK_ID, BookCopyStatus.AVAILABLE)).thenReturn(1L);
        when(reservationRepository.expireIfReady(eq(RESERVATION_ID), any())).thenReturn(1);
        Reservation next = reservation("67890", ReservationStatus.WAITING);
        when(reservationRepository.findFirstByBook_IdAndStatusOrderByQueuePositionAsc(BOOK_ID, ReservationStatus.WAITING))
                .thenReturn(Optional.of(next));

        service.expirarReservasVencidas();

        assertThat(next.getStatus()).isEqualTo(ReservationStatus.READY);
        verify(reservationRepository, never()).save(expired);
    }

    @Test
    void aReservationThatIsNoLongerReadyIsLeftAloneAndCallsNobody() {
        Reservation cancelled = reservation("12345", ReservationStatus.READY);
        when(reservationRepository.findBookIdsWithExpiredPickup(any())).thenReturn(List.of(BOOK_ID));
        when(reservationRepository.findByBook_IdAndStatusAndExpiresAtBefore(
                eq(BOOK_ID), eq(ReservationStatus.READY), any())).thenReturn(List.of(cancelled));
        lenient().when(reservationRepository.expireIfReady(eq(RESERVATION_ID), any())).thenReturn(0);

        service.expirarReservasVencidas();

        verify(reservationRepository, never()).save(any());
        verify(reservationRepository, never()).findFirstByBook_IdAndStatusOrderByQueuePositionAsc(any(), any());
    }

    private static Reservation reservation(String registrationNumber, ReservationStatus status) {
        Reservation reservation = new Reservation();
        reservation.setId(RESERVATION_ID);
        reservation.setReader(reader(registrationNumber));
        reservation.setBook(book());
        reservation.setStatus(status);
        reservation.setQueuePosition(1);
        return reservation;
    }

    private static Reader reader(String registrationNumber) {
        Reader reader = new Reader();
        reader.setRegistrationNumber(registrationNumber);
        reader.setFullName("Leitor Teste");
        reader.setEmail("leitor@lumilivre.test");
        return reader;
    }

    private static Book book() {
        Book book = new Book();
        book.setId(BOOK_ID);
        book.setTitle("Livro Teste");
        return book;
    }
}
