package br.com.lumilivre.api.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import br.com.lumilivre.api.model.JobRun;

public interface JobRunRepository extends JpaRepository<JobRun, String> {

    @Modifying
    @Query(value = "INSERT INTO job_run (job_name) VALUES (:jobName) ON CONFLICT DO NOTHING", nativeQuery = true)
    void insertIfMissing(String jobName);

    /** Trava a linha do job até o fim da transação; vazio quando outra instância já a segura. */
    @Query(value = "SELECT * FROM job_run WHERE job_name = :jobName FOR UPDATE SKIP LOCKED", nativeQuery = true)
    Optional<JobRun> lockIfFree(String jobName);
}
