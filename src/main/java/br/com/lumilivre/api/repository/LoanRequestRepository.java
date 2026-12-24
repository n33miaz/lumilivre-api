package br.com.lumilivre.api.repository;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import br.com.lumilivre.api.enums.LoanRequestStatus;
import br.com.lumilivre.api.model.LoanRequest;

@Repository
public interface LoanRequestRepository extends JpaRepository<LoanRequest, UUID> {

    List<LoanRequest> findByReader_RegistrationNumberAndStatus(String registrationNumber, LoanRequestStatus status);

    boolean existsByReader_RegistrationNumberAndStatusAndBookCopy_Book_Id(
            String registrationNumber, LoanRequestStatus status, UUID bookId);

    List<LoanRequest> findByStatus(LoanRequestStatus status);

    List<LoanRequest> findAllByOrderByRequestedAtDesc();

    List<LoanRequest> findByReader_RegistrationNumberOrderByRequestedAtDesc(String registrationNumber);

    long countByStatus(LoanRequestStatus status);
}
