package com.pwj.tracker.account.entity;

import jakarta.persistence.*;
import lombok.Data;

/** The image a user attached to a campaign (kept in the database so it survives redeploys). One per campaign. */
@Entity
@Table(name = "campaign_images", uniqueConstraints = @UniqueConstraint(name = "uq_campaign_image_campaign", columnNames = "campaign_id"))
@Data
public class CampaignImage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "campaign_id", nullable = false)
    private Long campaignId;

    @Column(nullable = false, length = 40)
    private String contentType;

    @Lob
    @Column(nullable = false, columnDefinition = "LONGBLOB")
    private byte[] data;
}
