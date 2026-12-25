package br.com.lumilivre.api.dto.studyshift;

import jakarta.validation.constraints.NotBlank;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class StudyShiftRequest {

    @NotBlank
    private String name;
}
