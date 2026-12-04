package com.pwj.tracker.model;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * One row of a project's Daily Labour Report (Operations → DLR, "IPL_DLR" sheet format):
 * the date, the activity worked on, and the headcount of each labour category that day.
 */
@Entity
@Table(name = "ops_dlr_entry", indexes = @Index(name = "idx_ops_dlr_project_date", columnList = "project_id, work_date"))
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DlrEntry {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "work_date", nullable = false)
    private LocalDate workDate;

    @Column(name = "activity", length = 500)
    private String activity;

    // Gypsum
    @Column(name = "gypsum_fitter")       private Integer gypsumFitter;
    @Column(name = "gypsum_helper")       private Integer gypsumHelper;
    // Carpenter
    @Column(name = "carpenter")           private Integer carpenter;
    @Column(name = "carpenter_helper")    private Integer carpenterHelper;
    // Electrician
    @Column(name = "electrician_skilled")   private Integer electricianSkilled;
    @Column(name = "electrician_unskilled") private Integer electricianUnskilled;
    @Column(name = "painter")             private Integer painter;
    @Column(name = "others")              private Integer others;
    // Helper
    @Column(name = "helper_mc")           private Integer helperMc;
    @Column(name = "helper_fc")           private Integer helperFc;

    @Column(name = "created_by", length = 100)
    private String createdBy;

    @Column(name = "updated_by", length = 100)
    private String updatedBy;

    @UpdateTimestamp
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
