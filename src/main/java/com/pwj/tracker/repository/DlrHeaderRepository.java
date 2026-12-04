package com.pwj.tracker.repository;

import com.pwj.tracker.model.DlrHeader;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface DlrHeaderRepository extends JpaRepository<DlrHeader, Long> {

    Optional<DlrHeader> findByProjectId(Long projectId);
}
