package com.provaluer.repository;

import com.provaluer.model.DocIntelDocument;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface DocIntelDocumentRepository extends JpaRepository<DocIntelDocument, Long> {

    List<DocIntelDocument> findByOrderIdOrderByCreatedAtDesc(Long orderId);

    Optional<DocIntelDocument> findByIdAndOrderId(Long id, Long orderId);

    Optional<DocIntelDocument> findByOrderIdAndSha256Hex(Long orderId, String sha256Hex);

    long countByOrderId(Long orderId);

    @Query("SELECT COALESCE(SUM(d.sizeBytes), 0) FROM DocIntelDocument d WHERE d.orderId = :orderId")
    long sumSizeBytesByOrderId(@Param("orderId") Long orderId);
}

