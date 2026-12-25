package com.pwj.tracker.model;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.UpdateTimestamp;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * HR overrides for one employee's salary in one month — Sunday/extra working days that
 * add pay back, a manual LOP or working-day figure for joiners / exits / special cases,
 * a remarks note, and a "finalized" lock. Absent row ⇒ the sheet is fully auto-computed.
 */
@Entity
@Table(name = "hr_salary_month_adjustment",
       uniqueConstraints = @UniqueConstraint(name = "uq_salary_adj", columnNames = {"user_id", "year", "month"}))
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SalaryMonthAdjustment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "year", nullable = false)
    private Integer year;

    @Column(name = "month", nullable = false)
    private Integer month;

    /** Days added back to working days — e.g. Sunday / holiday working. */
    @Column(name = "extra_working_days", precision = 6, scale = 2)
    private BigDecimal extraWorkingDays;

    /** Overrides the leave-derived loss-of-pay days when set. */
    @Column(name = "manual_lop_days", precision = 6, scale = 2)
    private BigDecimal manualLopDays;

    /** Full override of working days (joiners / mid-month exits / waivers) when set. */
    @Column(name = "manual_working_days", precision = 6, scale = 2)
    private BigDecimal manualWorkingDays;

    /** Any other amount to take off this month's pay (fine, recovery, damage, …) — deducted after proration. */
    @Column(name = "other_deduction", precision = 12, scale = 2)
    private BigDecimal otherDeduction;

    /** This month's deductions and additions, each with a comment — JSON
     *  [{id, type: DEDUCTION|ADDITION, amount, comment, by, at}]. Flat amounts, not prorated. */
    @Column(name = "adjustment_items", columnDefinition = "TEXT")
    private String adjustmentItems;

    /** What the other deduction is for — shown on the sheet and the payslip. */
    @Column(name = "other_deduction_note", length = 200)
    private String otherDeductionNote;

    /** Salary on hold for this month — VP / Admin / OH / CEO, any time. A held employee is kept out of the
     *  month's payment batch until released (see SalaryPayoutService#setHold). */
    @Column(name = "on_hold")
    private Boolean onHold;

    @Column(name = "hold_reason", length = 300)
    private String holdReason;

    @Column(name = "hold_by", length = 150)
    private String holdBy;

    @Column(name = "hold_at")
    private LocalDateTime holdAt;

    @Column(name = "hold_released_by", length = 150)
    private String holdReleasedBy;

    @Column(name = "hold_released_at")
    private LocalDateTime holdReleasedAt;

    /** Comment given when the salary was released. */
    @Column(name = "hold_release_remark", length = 300)
    private String holdReleaseRemark;

    /** Every hold / release for this month, oldest first — JSON [{action, by, role, at, comment}]. */
    @Column(name = "hold_log", columnDefinition = "TEXT")
    private String holdLog;

    @Column(name = "remarks", length = 500)
    private String remarks;

    @Column(name = "finalized", nullable = false)
    private Boolean finalized = false;

    @Column(name = "updated_by", length = 150)
    private String updatedBy;

    @UpdateTimestamp
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
