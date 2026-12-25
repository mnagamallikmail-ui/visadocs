package com.provaluer.repository;

import com.provaluer.model.DocIntelAuditLog;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface DocIntelAuditLogRepository extends JpaRepository<DocIntelAuditLog, Long> {

    List<DocIntelAuditLog> findByOrderIdOrderByCreatedAtDesc(Long orderId);
}

