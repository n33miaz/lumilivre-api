package br.com.lumilivre.api.dto.reservation;

import java.util.UUID;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
public class ReservationRequest {

    @NotBlank
    private String readerRegistrationNumber;

    @NotNull
    private UUID bookId;
}
