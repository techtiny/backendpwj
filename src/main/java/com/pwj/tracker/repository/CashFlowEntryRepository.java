package com.pwj.tracker.repository;

import com.pwj.tracker.model.CashFlowEntry;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface CashFlowEntryRepository extends JpaRepository<CashFlowEntry, Long> {

    List<CashFlowEntry> findByProjectIdOrderByWeekStartAscIdAsc(Long projectId);
}
