package com.pwj.tracker.account.repository;

import com.pwj.tracker.account.entity.CampaignImage;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface CampaignImageRepository extends JpaRepository<CampaignImage, Long> {
    Optional<CampaignImage> findByCampaignId(Long campaignId);
    void deleteByCampaignId(Long campaignId);
}
