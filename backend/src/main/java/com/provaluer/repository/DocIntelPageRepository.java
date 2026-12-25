package com.provaluer.repository;

import com.provaluer.model.DocIntelPage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface DocIntelPageRepository extends JpaRepository<DocIntelPage, Long> {

    List<DocIntelPage> findByDocumentIdOrderByPageNumberAsc(Long documentId);

    Optional<DocIntelPage> findByDocumentIdAndPageNumber(Long documentId, Integer pageNumber);
}

