package com.pwj.tracker.model;

import jakarta.persistence.*;
import lombok.*;

/**
 * The DLR's own header fields for a project. Name, location, type, floor and the start /
 * handover dates come from the project and its Project Planning schedule; only what
 * neither of those holds is kept here.
 */
@Entity
@Table(name = "ops_dlr_header")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DlrHeader {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false, unique = true)
    private Long projectId;

    @Column(name = "architect_contact", length = 100)
    private String architectContact;

    @Column(name = "project_engineer", length = 150)
    private String projectEngineer;
}
