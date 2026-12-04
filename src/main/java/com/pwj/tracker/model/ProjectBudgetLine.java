package com.pwj.tracker.model;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.UpdateTimestamp;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * One row of a project's Operations → Budget sheet ("Budget sheet format.xlsx"):
 * BOQ No / Description / Unit / Qty, then a Planned and an Actual rate for each of
 * Material, Labour and Sub-contract. Amounts are not stored — they are always
 * Qty × Rate, so they can never drift from the rate.
 */
@Entity
@Table(name = "ops_budget_line", indexes = @Index(name = "idx_ops_budget_project", columnList = "project_id"))
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ProjectBudgetLine {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "boq_no", length = 100)
    private String boqNo;

    @Column(name = "description", columnDefinition = "TEXT")
    private String description;

    @Column(name = "unit", length = 50)
    private String unit;

    @Column(name = "qty", precision = 18, scale = 3)
    private BigDecimal qty;

    @Column(name = "planned_material_rate", precision = 18, scale = 2)
    private BigDecimal plannedMaterialRate;

    @Column(name = "planned_labour_rate", precision = 18, scale = 2)
    private BigDecimal plannedLabourRate;

    @Column(name = "planned_subcon_rate", precision = 18, scale = 2)
    private BigDecimal plannedSubconRate;

    @Column(name = "actual_material_rate", precision = 18, scale = 2)
    private BigDecimal actualMaterialRate;

    @Column(name = "actual_labour_rate", precision = 18, scale = 2)
    private BigDecimal actualLabourRate;

    @Column(name = "actual_subcon_rate", precision = 18, scale = 2)
    private BigDecimal actualSubconRate;

    @Column(name = "sort_order")
    private Integer sortOrder;

    @Column(name = "updated_by", length = 100)
    private String updatedBy;

    @UpdateTimestamp
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
