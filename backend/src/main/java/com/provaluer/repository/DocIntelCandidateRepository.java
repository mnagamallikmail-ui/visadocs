package com.provaluer.repository;

import com.provaluer.model.DocIntelCandidate;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface DocIntelCandidateRepository extends JpaRepository<DocIntelCandidate, Long> {

    List<DocIntelCandidate> findByOrderIdOrderByFieldKeyAscCreatedAtAsc(Long orderId);

    List<DocIntelCandidate> findByOrderIdAndStatus(Long orderId, String status);

    Optional<DocIntelCandidate> findByIdAndOrderId(Long id, Long orderId);

    List<DocIntelCandidate> findByOrderIdAndFieldKeyOrderByCreatedAtAsc(Long orderId, String fieldKey);

    boolean existsByOrderIdAndStatusIn(Long orderId, List<String> statuses);

    long countByOrderId(Long orderId);

    long countByDocumentIdAndJobId(Long documentId, Long jobId);
}
