package com.pwj.tracker.repository;

import com.pwj.tracker.model.ProjectBudgetLine;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface ProjectBudgetLineRepository extends JpaRepository<ProjectBudgetLine, Long> {

    List<ProjectBudgetLine> findByProjectIdOrderBySortOrderAscIdAsc(Long projectId);
}
