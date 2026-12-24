package br.com.lumilivre.api.dto.reader;

import java.time.LocalDate;

import br.com.lumilivre.api.utils.TextUtils;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReaderRequest {

    @Pattern(regexp = "\\s*|\\d{5}", message = "{reader.registration-number.pattern}")
    private String registrationNumber;

    @NotBlank(message = "{reader.form.error.full-name.required}")
    @Size(min = 3, max = 110)
    private String fullName;

    @Pattern(regexp = "\\s*|\\s*\\d{11}\\s*", message = "{reader.form.error.cpf.invalid}")
    private String cpf;
    private LocalDate birthDate;

    @Size(max = 20)
    private String phoneNumber;

    @jakarta.validation.constraints.Email(message = "{reader.form.error.email.invalid}")
    private String email;

    private Integer courseId;

    private Integer studyShiftId;

    private Integer academicModuleId;

    @Size(max = 80)
    private String readerCategory;

    @Pattern(regexp = "\\s*|\\d{8}", message = "{metadata.postal-code.invalid}")
    private String postalCode;

    @Size(max = 255)
    private String street;

    @Size(max = 55)
    private String addressComplement;

    @Size(max = 55)
    private String city;

    @Size(max = 55)
    private String district;

    private String stateCode;
    private Integer streetNumber;
    private String penaltyCode;

    /** Sem os espaços das pontas antes da conferência do formato; só espaços é não informado. */
    public void setEmail(String email) {
        this.email = TextUtils.blankToNull(email);
    }
}
