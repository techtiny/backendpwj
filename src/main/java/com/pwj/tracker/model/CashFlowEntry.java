package com.pwj.tracker.model;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.UpdateTimestamp;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * One cell group of a project's Operations → Cash Flow sheet ("Cash flow planning.xlsx"):
 * the planned cash outflow (Material / Labour / Sub-contract) for one Project Planning
 * activity in one week. An activity that runs across several weeks has one entry per week.
 * Weeks are keyed by their Monday ({@code weekStart}), so the week an amount belongs to
 * stays put even if the project's start date moves.
 */
@Entity
@Table(name = "ops_cashflow_entry",
        indexes = @Index(name = "idx_ops_cashflow_project", columnList = "project_id"),
        uniqueConstraints = @UniqueConstraint(name = "uq_ops_cashflow_activity_week", columnNames = {"activity_id", "week_start"}))
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CashFlowEntry {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    /** {@link ScheduleActivity#getId()} of the activity this spend belongs to. */
    @Column(name = "activity_id", nullable = false)
    private Long activityId;

    /** Monday of the week. */
    @Column(name = "week_start", nullable = false)
    private LocalDate weekStart;

    @Column(name = "material", precision = 18, scale = 2)
    private BigDecimal material;

    @Column(name = "labour", precision = 18, scale = 2)
    private BigDecimal labour;

    @Column(name = "subcon", precision = 18, scale = 2)
    private BigDecimal subcon;

    @Column(name = "updated_by", length = 100)
    private String updatedBy;

    @UpdateTimestamp
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
