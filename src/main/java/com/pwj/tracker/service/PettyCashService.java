package com.pwj.tracker.service;

import com.pwj.tracker.model.AppUser;
import com.pwj.tracker.model.PettyCash;
import com.pwj.tracker.repository.AppUserRepository;
import com.pwj.tracker.repository.PettyCashRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class PettyCashService {

    private final PettyCashRepository repo;
    private final AppUserRepository   userRepo;

    @Transactional
    public PettyCash create(String username, LocalDate expenseDate, String category,
                            String description, BigDecimal amount, String paymentMode,
                            String attachmentUrl, String attachmentUrlsJson, String projectName, String requestType) {
        AppUser user = userRepo.findByUsernameAndActiveTrue(username)
                .orElseThrow(() -> new RuntimeException("User not found: " + username));
        String type = requestType != null && !requestType.isBlank() ? requestType : "PETTY_CASH";

        // Petty cash: up to 2 untallied requests may stay open per project at once; a 3rd requires the
        // oldest of those to be tallied (PROOF_VERIFIED) first. Reimbursement has no such limit — any
        // number of claims, for any site.
        if (!"REIMBURSEMENT".equals(type) && projectName != null && !projectName.isBlank()
                && repo.countActiveRequestsForProject(username, projectName, type) >= 2) {
            throw new RuntimeException("ACTIVE_REQUEST_EXISTS:" + projectName);
        }

        return repo.save(PettyCash.builder()
                .username(username)
                .fullName(user.getFullName())
                .raisedByRole(user.getRole() != null ? user.getRole().name() : null)
                .requestType(type)
                .expenseDate(expenseDate != null ? expenseDate : LocalDate.now())
                .category(category)
                .description(description)
                .amount(amount)
                .paymentMode(paymentMode)
                .attachmentUrl(attachmentUrl)
                .attachmentUrls(attachmentUrlsJson)
                .projectName(projectName)
                .status("PENDING")
                .build());
    }

    public List<PettyCash> getMyEntries(String username, String requestType) {
        return repo.findByUsernameAndRequestTypeOrderByExpenseDateDescCreatedAtDesc(username, requestType);
    }

    public List<PettyCash> getPending(String requestType) {
        return repo.findByStatusAndRequestTypeOrderByCreatedAtDesc("PENDING", requestType);
    }

    public List<PettyCash> getAll(String requestType) {
        return repo.findByRequestTypeOrderByExpenseDateDescCreatedAtDesc(requestType);
    }

    @Transactional
    public PettyCash approve(Long id, String approvedBy, String approvedByRole, String comment) {
        PettyCash entry = repo.findById(id)
                .orElseThrow(() -> new RuntimeException("Entry not found"));
        if (!"PENDING".equals(entry.getStatus()))
            throw new RuntimeException("Entry is not pending");
        entry.setStatus("APPROVED");
        entry.setApprovedBy(approvedBy);
        entry.setApprovedByRole(approvedByRole);
        entry.setApprovalComment(comment);
        entry.setApprovedAt(LocalDateTime.now());
        return repo.save(entry);
    }

    @Transactional
    public PettyCash reject(Long id, String approvedBy, String approvedByRole, String comment) {
        PettyCash entry = repo.findById(id)
                .orElseThrow(() -> new RuntimeException("Entry not found"));
        if (!"PENDING".equals(entry.getStatus()))
            throw new RuntimeException("Entry is not pending");
        entry.setStatus("REJECTED");
        entry.setApprovedBy(approvedBy);
        entry.setApprovedByRole(approvedByRole);
        entry.setApprovalComment(comment);
        entry.setApprovedAt(LocalDateTime.now());
        return repo.save(entry);
    }

    @Transactional
    public PettyCash markTransferred(Long id) {
        PettyCash entry = repo.findById(id)
                .orElseThrow(() -> new RuntimeException("Entry not found"));
        if (!"APPROVED".equals(entry.getStatus()))
            throw new RuntimeException("Entry is not approved");
        entry.setStatus("CASH_TRANSFERRED");
        entry.setCashTransferredAt(LocalDateTime.now());
        return repo.save(entry);
    }

    @Transactional
    public PettyCash submitProof(Long id, String username, java.util.List<String> proofUrlList) {
        PettyCash entry = repo.findById(id)
                .orElseThrow(() -> new RuntimeException("Entry not found"));
        if (!entry.getUsername().equals(username))
            throw new RuntimeException("Unauthorized");
        // First proof after the transfer, or more proof while it's still waiting for Admin's tally
        // (added to what's already there — nothing submitted earlier is replaced).
        boolean adding = "PROOF_SUBMITTED".equals(entry.getStatus());
        if (!"CASH_TRANSFERRED".equals(entry.getStatus()) && !adding)
            throw new RuntimeException("PROOF_VERIFIED".equals(entry.getStatus())
                    ? "Proof is already tallied for this entry"
                    : "Cash not yet transferred for this entry");
        if (proofUrlList == null || proofUrlList.isEmpty())
            throw new RuntimeException("At least one proof document is required");
        com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
        java.util.LinkedHashSet<String> all = new java.util.LinkedHashSet<>();
        if (adding) {
            try {
                if (entry.getProofUrls() != null && !entry.getProofUrls().isBlank())
                    all.addAll(java.util.Arrays.asList(om.readValue(entry.getProofUrls(), String[].class)));
            } catch (Exception ignored) { }
            if (all.isEmpty() && entry.getProofUrl() != null) all.add(entry.getProofUrl());
        }
        proofUrlList.stream().filter(u -> u != null && !u.isBlank()).forEach(all::add);
        if (all.isEmpty()) throw new RuntimeException("At least one proof document is required");
        java.util.List<String> merged = new java.util.ArrayList<>(all);
        entry.setStatus("PROOF_SUBMITTED");
        entry.setProofUrl(merged.get(0));
        try {
            entry.setProofUrls(om.writeValueAsString(merged));
        } catch (Exception e) {
            entry.setProofUrls("[\"" + merged.get(0) + "\"]");
        }
        if (!adding || entry.getProofSubmittedAt() == null) entry.setProofSubmittedAt(LocalDateTime.now());
        return repo.save(entry);
    }

    /** Admin: tally the submitted proof and mark as PROOF_VERIFIED so engineer can raise next request. */
    @Transactional
    public PettyCash verifyProof(Long id, String verifiedBy, String tallyComment) {
        PettyCash entry = repo.findById(id)
                .orElseThrow(() -> new RuntimeException("Entry not found"));
        if (!"PROOF_SUBMITTED".equals(entry.getStatus()))
            throw new RuntimeException("Entry does not have submitted proof to verify");
        entry.setStatus("PROOF_VERIFIED");
        entry.setProofVerifiedAt(LocalDateTime.now());
        entry.setProofVerifiedBy(verifiedBy);
        if (tallyComment != null && !tallyComment.isBlank()) entry.setTallyComment(tallyComment);
        return repo.save(entry);
    }

    public List<PettyCash> getProofPendingReview(String requestType) {
        return repo.findProofSubmittedEntries(requestType);
    }

    @Transactional
    public void delete(Long id, String username) {
        PettyCash entry = repo.findById(id)
                .orElseThrow(() -> new RuntimeException("Entry not found"));
        if (!entry.getUsername().equals(username))
            throw new RuntimeException("Unauthorized");
        if (!"PENDING".equals(entry.getStatus()))
            throw new RuntimeException("Only pending entries can be deleted");
        repo.delete(entry);
    }

    public Map<String, Object> getSummary(String username, String requestType) {
        BigDecimal approved = repo.sumByUsernameAndStatus(username, "APPROVED", requestType);
        BigDecimal pending  = repo.sumByUsernameAndStatus(username, "PENDING", requestType);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("totalApproved",  approved);
        m.put("totalPending",   pending);
        m.put("countPending",   repo.countByUsernameAndStatus(username, "PENDING", requestType));
        m.put("countApproved",  repo.countByUsernameAndStatus(username, "APPROVED", requestType));
        m.put("countRejected",  repo.countByUsernameAndStatus(username, "REJECTED", requestType));
        return m;
    }
}
