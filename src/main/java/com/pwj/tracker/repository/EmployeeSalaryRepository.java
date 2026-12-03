package com.pwj.tracker.repository;

import com.pwj.tracker.model.EmployeeSalary;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface EmployeeSalaryRepository extends JpaRepository<EmployeeSalary, Long> {

    List<EmployeeSalary> findByUserIdOrderByEffectiveFromDescIdDesc(Long userId);

    /** Current structure for a user as of the given date — the latest-created row wins when two share an effective date. */
    Optional<EmployeeSalary> findFirstByUserIdAndEffectiveFromLessThanEqualOrderByEffectiveFromDescIdDesc(Long userId, LocalDate date);

    boolean existsByUserId(Long userId);

    /** Revisions dated on/after a date — replaced when a new revision is saved from that date. */
    List<EmployeeSalary> findByUserIdAndEffectiveFromGreaterThanEqual(Long userId, LocalDate date);
}
