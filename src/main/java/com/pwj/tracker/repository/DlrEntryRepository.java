package com.pwj.tracker.repository;

import com.pwj.tracker.model.DlrEntry;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface DlrEntryRepository extends JpaRepository<DlrEntry, Long> {

    List<DlrEntry> findByProjectIdOrderByWorkDateAscIdAsc(Long projectId);
}
