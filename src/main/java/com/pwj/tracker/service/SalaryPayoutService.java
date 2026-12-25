package com.pwj.tracker.service;

import com.pwj.tracker.account.service.FundMovementService;
import com.pwj.tracker.dto.SalaryDto;
import com.pwj.tracker.model.AppUser;
import com.pwj.tracker.model.Employee;
import com.pwj.tracker.model.SalaryApproval;
import com.pwj.tracker.model.SalaryMonthAdjustment;
import com.pwj.tracker.repository.SalaryMonthAdjustmentRepository;
import com.pwj.tracker.model.SalaryPayoutLine;
import com.pwj.tracker.repository.AppUserRepository;
import com.pwj.tracker.repository.EmployeeRepository;
import com.pwj.tracker.repository.SalaryApprovalRepository;
import com.pwj.tracker.repository.SalaryPayoutLineRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Salary payment for a released month. When the CEO releases the month, {@link #createLines} freezes every employee's
 * net pay; the batch then waits in Accounts → Send for Payment for the VP, and the bank Excel can be downloaded only
 * once the VP approves. Beneficiary details (account number, IFSC) are read from the Employee Master.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SalaryPayoutService {

    private static final List<AppUser.Role> VIEWERS = List.of(AppUser.Role.ADMIN, AppUser.Role.VP, AppUser.Role.OH, AppUser.Role.CEO);
    /** Who may put an employee's salary on hold, or release it — any time. */
    private static final List<AppUser.Role> HOLDERS = VIEWERS;

    private final SalaryPayoutLineRepository lineRepo;
    private final SalaryApprovalRepository approvalRepo;
    private final SalaryService salaryService;
    private final AppUserRepository userRepo;
    private final EmployeeRepository employeeRepo;
    private final FundMovementService fundMovementService;
    private final SalaryMonthAdjustmentRepository adjustmentRepo;

    /** Freezes the net pay of every employee on the released month's sheet and opens the batch for VP approval.
     *  Runs inside the CEO's release transaction, so a failure here rolls the release back instead of leaving a
     *  released month with nothing to pay. Idempotent. Employees with nothing to pay (net pay ≤ 0) are left out. */
    @Transactional
    public void createLines(int year, int month) {
        SalaryApproval a = approvalRepo.findByYearAndMonth(year, month)
                .orElseThrow(() -> new RuntimeException("Salary approval not found for " + month + "/" + year));
        if (lineRepo.existsByYearAndMonth(year, month)) return;
        for (SalaryDto.SheetRow r : salaryService.sheet(year, month)) {
            if (r.getTakeHome() == null || r.getTakeHome().signum() <= 0) continue;
            lineRepo.save(SalaryPayoutLine.builder()
                    .year(year).month(month).userId(r.getUserId())
                    .fullName(r.getName()).personCode(r.getEmployeeNumber())
                    .netPay(r.getTakeHome())
                    .held(Boolean.TRUE.equals(r.getOnHold()))   // held employees stay out of the batch until released
                    .build());
        }
        a.setPayoutStatus("PENDING");
        approvalRepo.save(a);
    }

    /** Takes a month's payment batch off Accounts — used when the VP reopens (revises) the month. The lines are frozen
     *  net pay, so they are deleted and rebuilt from the corrected sheet at the next release. If the payment had
     *  already been approved, its Fund Management outflow is removed too (re-created when it is approved again).
     *  Returns the outflow amount that was removed, or null if there was none. */
    @Transactional
    public BigDecimal withdraw(int year, int month) {
        List<SalaryPayoutLine> old = lineRepo.findByYearAndMonthOrderByFullNameAsc(year, month);
        for (SalaryPayoutLine l : old)
            if (Boolean.TRUE.equals(l.getLateRelease())) fundMovementService.removeLateSalaryOutflow(year, month, l.getUserId());
        lineRepo.deleteAll(old);
        approvalRepo.findByYearAndMonth(year, month).ifPresent(a -> {
            a.setPayoutStatus(null); a.setPayoutBy(null); a.setPayoutAt(null); a.setPayoutRemark(null);
            approvalRepo.save(a);
        });
        return fundMovementService.removeSalaryOutflow(year, month);
    }

    /** Every released month's payment batch, newest first, with each employee's bank details from the Employee Master. */
    public List<Map<String, Object>> list(String username) {
        requireViewer(username);
        List<SalaryApproval> batches = new ArrayList<>(approvalRepo.findByPayoutStatusIsNotNull());
        batches.sort(Comparator.comparing(SalaryApproval::getYear).thenComparing(SalaryApproval::getMonth).reversed());
        List<Map<String, Object>> out = new ArrayList<>();
        for (SalaryApproval a : batches) out.add(toView(a));
        return out;
    }

    /** VP approves the batch — this is what unlocks the Excel download. A rejected batch can still be approved later. */
    @Transactional
    public Map<String, Object> approve(int year, int month, String username) {
        AppUser actor = vp(username);
        SalaryApproval a = batch(year, month);
        if ("APPROVED".equals(a.getPayoutStatus())) throw new RuntimeException("This salary payment is already approved");
        a.setPayoutStatus("APPROVED");
        a.setPayoutBy(actor.getFullName()); a.setPayoutAt(LocalDateTime.now()); a.setPayoutRemark(null);
        Map<String, Object> view = toView(approvalRepo.save(a));
        // Fund Management: the approved salary goes out as an Actual Outflow (same transaction — fails together).
        int missing = (int) view.get("missingCount");
        BigDecimal total = (BigDecimal) view.get("total");
        BigDecimal outsideBankFile = total.subtract((BigDecimal) view.get("payable"));
        String note = "Salary for " + java.time.Month.of(month).getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH) + " " + year
                + " — " + view.get("count") + " employees, approved by " + actor.getFullName() + " (VP)"
                + (missing > 0 ? ". Includes ₹" + outsideBankFile.toPlainString() + " for " + missing + " employee"
                        + (missing == 1 ? "" : "s") + " with no bank details, paid outside the bank file" : "");
        fundMovementService.recordSalaryOutflow(year, month, total, note);
        return view;
    }

    @Transactional
    public Map<String, Object> reject(int year, int month, String username, String remark) {
        AppUser actor = vp(username);
        if (remark == null || remark.isBlank()) throw new RuntimeException("Enter a reason for rejecting");
        SalaryApproval a = batch(year, month);
        if (!"PENDING".equals(a.getPayoutStatus())) throw new RuntimeException("Only a payment waiting for approval can be rejected");
        a.setPayoutStatus("REJECTED");
        a.setPayoutBy(actor.getFullName()); a.setPayoutAt(LocalDateTime.now()); a.setPayoutRemark(remark.trim());
        return toView(approvalRepo.save(a));
    }

    // ── Hold / Release ───────────────────────────────────────────────────

    /**
     * Put one employee's salary for a month on hold, or release it — VP / Admin / OH / CEO, at any time. Doesn't change
     * the sheet's figures, so it never restarts the approval chain.
     * <ul>
     *   <li>Before the CEO releases the month: only flagged — the employee is left out of the batch when it's created.</li>
     *   <li>Batch waiting for (or rejected by) the VP: held ⇒ taken out of the batch; released ⇒ back in it, paid with
     *       everyone else.</li>
     *   <li>Batch already approved: released ⇒ a separate late payment for the VP to approve, then paid on its own.
     *       An employee already paid in the approved batch can't be put on hold.</li>
     * </ul>
     */
    @Transactional
    public SalaryDto.SheetRow setHold(Long userId, int year, int month, boolean hold, String reason, String username) {
        AppUser actor = userRepo.findByUsernameAndActiveTrue(username == null ? "" : username)
                .orElseThrow(() -> new RuntimeException("Not signed in"));
        if (!HOLDERS.contains(actor.getRole())) throw new RuntimeException("Only VP, Admin, OH or CEO can hold or release a salary");
        if (reason == null || reason.isBlank())
            throw new RuntimeException(hold ? "Enter a reason for holding the salary" : "Enter a comment for releasing the salary");
        String comment = reason.trim().length() > 300 ? reason.trim().substring(0, 300) : reason.trim();
        LocalDateTime now = LocalDateTime.now();

        SalaryPayoutLine line = lineRepo.findByYearAndMonthAndUserId(year, month, userId).orElse(null);
        SalaryApproval batch = approvalRepo.findByYearAndMonth(year, month).orElse(null);
        boolean batchApproved = batch != null && "APPROVED".equals(batch.getPayoutStatus());

        if (line != null) {
            boolean late = Boolean.TRUE.equals(line.getLateRelease());
            if (hold) {
                if (!Boolean.TRUE.equals(line.getHeld())) {
                    if (batchApproved && !late)
                        throw new RuntimeException("Already paid in the approved salary payment for this month — it can't be put on hold now");
                    if (late && "APPROVED".equals(line.getLateStatus()))
                        throw new RuntimeException("This late payment is already approved — it can't be put on hold now");
                    line.setHeld(true);
                    line.setLateRelease(false); line.setLateStatus(null); line.setLateBy(null); line.setLateAt(null); line.setLateRemark(null);
                }
            } else if (Boolean.TRUE.equals(line.getHeld())) {
                line.setHeld(false);
                line.setReleasedFromHoldAt(now);
                if (batchApproved) {          // the month's payment has gone — pay this one separately
                    line.setLateRelease(true); line.setLateStatus("PENDING");
                    line.setLateBy(null); line.setLateAt(null); line.setLateRemark(null);
                }
            }
            lineRepo.save(line);
        }

        SalaryMonthAdjustment a = adjustmentRepo.findByUserIdAndYearAndMonth(userId, year, month)
                .orElseGet(() -> SalaryMonthAdjustment.builder().userId(userId).year(year).month(month).finalized(false).build());
        if (hold) {
            a.setOnHold(true); a.setHoldReason(comment);
            a.setHoldBy(actor.getFullName()); a.setHoldAt(now);
            a.setHoldReleasedBy(null); a.setHoldReleasedAt(null); a.setHoldReleaseRemark(null);
        } else {
            if (!Boolean.TRUE.equals(a.getOnHold())) throw new RuntimeException("This salary isn't on hold");
            a.setOnHold(false);
            a.setHoldReleasedBy(actor.getFullName()); a.setHoldReleasedAt(now); a.setHoldReleaseRemark(comment);
        }
        // Keep every hold / release with its comment — the history stays even after later changes.
        List<Map<String, Object>> log = new ArrayList<>(SalaryService.holdLogOf(a));
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("action", hold ? "HOLD" : "RELEASE");
        e.put("by", actor.getFullName()); e.put("role", actor.getRole().name());
        e.put("at", now.toString()); e.put("comment", comment);
        if (!hold && batchApproved && line != null) e.put("note", "Sent to Accounts as a separate payment");
        log.add(e);
        try { a.setHoldLog(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(log)); }
        catch (Exception ex) { throw new RuntimeException("Could not save the hold history"); }
        adjustmentRepo.save(a);

        return salaryService.sheet(year, month).stream().filter(r -> userId.equals(r.getUserId())).findFirst()
                .orElseThrow(() -> new RuntimeException("Employee is not on this month's salary sheet"));
    }

    /** VP approves a salary released from hold after the month was paid — records its own Actual Outflow. */
    @Transactional
    public Map<String, Object> approveLate(int year, int month, Long userId, String username) {
        AppUser actor = vp(username);
        SalaryPayoutLine l = lateLine(year, month, userId);
        if ("APPROVED".equals(l.getLateStatus())) throw new RuntimeException("Already approved");
        l.setLateStatus("APPROVED"); l.setLateBy(actor.getFullName()); l.setLateAt(LocalDateTime.now()); l.setLateRemark(null);
        lineRepo.save(l);
        fundMovementService.recordLateSalaryOutflow(year, month, l.getUserId(), l.getFullName(), l.getNetPay(),
                "Salary released from hold, approved by " + actor.getFullName() + " (VP)");
        return toView(batch(year, month));
    }

    @Transactional
    public Map<String, Object> rejectLate(int year, int month, Long userId, String username, String remark) {
        AppUser actor = vp(username);
        if (remark == null || remark.isBlank()) throw new RuntimeException("Enter a reason for rejecting");
        SalaryPayoutLine l = lateLine(year, month, userId);
        if (!"PENDING".equals(l.getLateStatus())) throw new RuntimeException("Only a payment waiting for approval can be rejected");
        l.setLateStatus("REJECTED"); l.setLateBy(actor.getFullName()); l.setLateAt(LocalDateTime.now()); l.setLateRemark(remark.trim());
        lineRepo.save(l);
        return toView(batch(year, month));
    }

    /** Late releases waiting for the VP — for the Home notification. */
    public long latePendingCount() { return lineRepo.countByLateStatus("PENDING"); }

    private SalaryPayoutLine lateLine(int year, int month, Long userId) {
        SalaryPayoutLine l = lineRepo.findByYearAndMonthAndUserId(year, month, userId)
                .orElseThrow(() -> new RuntimeException("No salary payment for that employee and month"));
        if (!Boolean.TRUE.equals(l.getLateRelease()) || Boolean.TRUE.equals(l.getHeld()))
            throw new RuntimeException("This salary isn't a payment released from hold");
        return l;
    }

    // ── helpers ──────────────────────────────────────────────────────────

    private Map<String, Object> toView(SalaryApproval a) {
        List<Map<String, Object>> lines = new ArrayList<>(), heldLines = new ArrayList<>(), lateLines = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO, payable = BigDecimal.ZERO, heldTotal = BigDecimal.ZERO;
        int missing = 0;
        Map<Long, SalaryMonthAdjustment> adj = new HashMap<>();
        for (SalaryMonthAdjustment x : adjustmentRepo.findByYearAndMonth(a.getYear(), a.getMonth())) adj.put(x.getUserId(), x);
        for (SalaryPayoutLine l : lineRepo.findByYearAndMonthOrderByFullNameAsc(a.getYear(), a.getMonth())) {
            AppUser u = userRepo.findById(l.getUserId()).orElse(null);
            Employee e = u == null ? null : employeeRepo.findByLinkedUsername(u.getUsername()).orElse(null);
            String acct = e == null ? null : blankToNull(e.getBankAccountNumber());
            String ifsc = e == null ? null : blankToNull(e.getIfscCode());
            boolean bankMissing = acct == null || ifsc == null;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("userId", l.getUserId());
            m.put("fullName", e != null && e.getFullName() != null ? e.getFullName() : l.getFullName());
            m.put("personCode", e != null && e.getPersonCode() != null ? e.getPersonCode() : l.getPersonCode());
            m.put("netPay", l.getNetPay());
            m.put("bankName", e == null ? null : blankToNull(e.getBankName()));
            m.put("accountNumber", acct);
            m.put("ifsc", ifsc);
            m.put("bankMissing", bankMissing);
            SalaryMonthAdjustment h = adj.get(l.getUserId());
            if (Boolean.TRUE.equals(l.getHeld())) {
                m.put("holdReason", h == null ? null : h.getHoldReason());
                m.put("holdBy", h == null ? null : h.getHoldBy());
                m.put("holdAt", h == null ? null : h.getHoldAt());
                heldLines.add(m);
                heldTotal = heldTotal.add(l.getNetPay());
                continue;
            }
            if (Boolean.TRUE.equals(l.getLateRelease())) {     // released from hold after the batch was paid
                m.put("lateStatus", l.getLateStatus());
                m.put("lateBy", l.getLateBy()); m.put("lateAt", l.getLateAt()); m.put("lateRemark", l.getLateRemark());
                m.put("releasedAt", l.getReleasedFromHoldAt());
                m.put("releasedBy", h == null ? null : h.getHoldReleasedBy());
                m.put("releaseRemark", h == null ? null : h.getHoldReleaseRemark());
                m.put("holdReason", h == null ? null : h.getHoldReason());
                lateLines.add(m);
                continue;
            }
            lines.add(m);
            total = total.add(l.getNetPay());
            if (bankMissing) missing++; else payable = payable.add(l.getNetPay());
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("year", a.getYear()); m.put("month", a.getMonth());
        m.put("status", a.getPayoutStatus());
        m.put("releasedAt", a.getReleasedAt());
        m.put("decidedBy", a.getPayoutBy()); m.put("decidedAt", a.getPayoutAt()); m.put("remark", a.getPayoutRemark());
        m.put("count", lines.size()); m.put("missingCount", missing);
        m.put("total", total); m.put("payable", payable);
        m.put("lines", lines);
        m.put("heldLines", heldLines); m.put("heldCount", heldLines.size()); m.put("heldTotal", heldTotal);
        m.put("lateLines", lateLines);
        return m;
    }

    private SalaryApproval batch(int year, int month) {
        SalaryApproval a = approvalRepo.findByYearAndMonth(year, month)
                .orElseThrow(() -> new RuntimeException("No salary payment for that month"));
        if (a.getPayoutStatus() == null) throw new RuntimeException("No salary payment for that month");
        return a;
    }

    private void requireViewer(String username) {
        AppUser u = username == null ? null : userRepo.findByUsername(username).orElse(null);
        if (u == null || !VIEWERS.contains(u.getRole())) throw new RuntimeException("You can't view salary payments");
    }

    private AppUser vp(String username) {
        AppUser u = userRepo.findByUsernameAndActiveTrue(username == null ? "" : username)
                .orElseThrow(() -> new RuntimeException("Not signed in"));
        if (u.getRole() != AppUser.Role.VP) throw new RuntimeException("Only the VP can approve a salary payment");
        return u;
    }

    private static String blankToNull(String v) { return v == null || v.isBlank() ? null : v.trim(); }
}
