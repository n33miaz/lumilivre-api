package br.com.lumilivre.api.model;

import java.time.LocalDate;
import java.time.OffsetDateTime;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** Último sucesso de um job diário; o dia é o do fuso da biblioteca. */
@Entity
@Table(name = "job_run")
@Getter
@Setter
@NoArgsConstructor
public class JobRun {

    @Id
    private String jobName;

    private LocalDate lastSuccessOn;
    private OffsetDateTime lastSuccessAt;

    public JobRun(String jobName) {
        this.jobName = jobName;
    }
}
