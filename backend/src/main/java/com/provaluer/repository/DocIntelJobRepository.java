package com.provaluer.repository;

import com.provaluer.model.DocIntelJob;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface DocIntelJobRepository extends JpaRepository<DocIntelJob, Long> {

    List<DocIntelJob> findByOrderIdOrderByCreatedAtDesc(Long orderId);

    Optional<DocIntelJob> findFirstByDocumentIdOrderByCreatedAtDesc(Long documentId);

    List<DocIntelJob> findByStatusAndStartedAtBefore(String status, LocalDateTime cutoff);

    boolean existsByOrderIdAndStatusIn(Long orderId, List<String> statuses);

    long countByOrderId(Long orderId);
}
