package com.pwj.tracker.service;

import com.pwj.tracker.dto.SalaryDto;
import com.pwj.tracker.model.AppUser;
import com.pwj.tracker.model.Attendance;
import com.pwj.tracker.model.EmployeeSalary;
import com.pwj.tracker.model.Holiday;
import com.pwj.tracker.model.LeaveRequest;
import com.pwj.tracker.model.SalaryMonthAdjustment;
import com.pwj.tracker.repository.AppUserRepository;
import com.pwj.tracker.repository.AttendanceRepository;
import com.pwj.tracker.repository.EmployeeSalaryRepository;
import com.pwj.tracker.repository.LeaveRequestRepository;
import com.pwj.tracker.repository.SalaryMonthAdjustmentRepository;
import com.pwj.tracker.repository.HolidayRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SalaryService {

    // Payroll cycle: 26th of the previous month through the 25th of the selected month —
    // not a calendar month (e.g. month=September means the Aug 26 – Sep 25 cycle). The day
    // count varies by cycle (28-31 days depending on the months it spans) and is computed
    // per-cycle in cycleBounds(). One casual leave is free.
    private static final int FREE_CL_PER_MONTH = 1;
    /** Marks a leave request HR recorded on an employee's behalf — Attendance shows those days as "Adjusted". */
    public static final String REGULARIZED_COMMENT = "Regularized by HR: leave taken but not applied in the portal";
    // Each unauthorized no-show/incomplete-checkout day costs 1.5 LOP days, not 1 — a stricter
    // penalty than leave that was actually applied for.
    private static final BigDecimal UNAUTHORIZED_LOP_MULTIPLIER = new BigDecimal("1.5");
    // Roles Team Attendance requires a daily check-in from — only these are eligible for the
    // Sunday/holiday auto Extra Working Day credit below, and subject to the unauthorized-
    // absence LOP rule.
    private static final Set<AppUser.Role> CHECKIN_ROLES = AppUser.CHECKIN_ROLES;
    // Default PF is 12% of Basic (Basic = 50% of gross); default PT is a flat 208. Either can be
    // overridden per structure when defining / revising a salary.
    private static final BigDecimal PF_PCT_OF_BASIC = new BigDecimal("0.12");
    private static final BigDecimal PT_AMOUNT = new BigDecimal("208");
    private static final BigDecimal BASIC_PCT = new BigDecimal("0.50");
    private static final BigDecimal HRA_PCT   = new BigDecimal("0.125");
    private static final BigDecimal OTHER_PCT = new BigDecimal("0.375");

    private final AppUserRepository userRepo;
    private final EmployeeSalaryRepository salaryRepo;
    private final SalaryMonthAdjustmentRepository adjustmentRepo;
    private final LeaveRequestRepository leaveRepo;
    private final HolidayRepository holidayRepo;
    private final AttendanceRepository attendanceRepo;
    private final SalaryApprovalService approvalService;
    private final SalaryAdvanceService advanceService;
    private final com.pwj.tracker.repository.SalaryPayoutLineRepository payoutLineRepo;

    // ── Salary structures ────────────────────────────────────────────────

    /** Every active employee, with their current structure or a flag that none is set. */
    public List<SalaryDto.StructureView> listStructures() {
        LocalDate today = LocalDate.now();
        return userRepo.findAllByActiveTrue().stream()
                .filter(u -> u.getRole() != AppUser.Role.CEO)
                .sorted(Comparator.comparing(u -> Optional.ofNullable(u.getEmployeeNumber()).orElse("")))
                .map(u -> {
                    EmployeeSalary s = salaryRepo
                            .findFirstByUserIdAndEffectiveFromLessThanEqualOrderByEffectiveFromDescIdDesc(u.getId(), today)
                            .orElse(null);
                    SalaryDto.StructureView.StructureViewBuilder b = SalaryDto.StructureView.builder()
                            .userId(u.getId())
                            .employeeNumber(u.getEmployeeNumber())
                            .name(u.getFullName())
                            .designation(u.getDesignation() != null ? u.getDesignation() : String.valueOf(u.getRole()))
                            .role(String.valueOf(u.getRole()))
                            .hasSalary(s != null);
                    if (s != null) {
                        BigDecimal g = s.getMonthlyGross();
                        b.monthlyGross(g)
                         .basic(pct(g, BASIC_PCT)).hra(pct(g, HRA_PCT)).otherAllowance(pct(g, OTHER_PCT))
                         .pfApplicable(s.getPfApplicable()).ptApplicable(s.getPtApplicable())
                         .pfAmount(pfOf(s)).ptAmount(ptOf(s))
                         .effectiveFrom(s.getEffectiveFrom()).note(s.getNote());
                    }
                    return b.build();
                })
                .collect(Collectors.toList());
    }

    public List<EmployeeSalary> structureHistory(Long userId) {
        return salaryRepo.findByUserIdOrderByEffectiveFromDescIdDesc(userId);
    }

    /** Define a first structure, or add a revision (appraisal) — always a new effective-dated row. */
    @Transactional
    public EmployeeSalary saveStructure(SalaryDto.StructureRequest req) {
        AppUser user = userRepo.findById(req.getUserId())
                .orElseThrow(() -> new RuntimeException("User not found"));
        if (req.getMonthlyGross() == null || req.getMonthlyGross().signum() <= 0) {
            throw new RuntimeException("Monthly gross must be greater than zero");
        }
        LocalDate effective = req.getEffectiveFrom() != null ? req.getEffectiveFrom() : LocalDate.now().withDayOfMonth(1);
        // A released month is locked: a revision effective inside it would silently change its figures.
        var locked = approvalService.releasedMonthsAffectedBy(effective);
        if (!locked.isEmpty()) {
            var l = locked.get(0);
            throw new RuntimeException("Salary for " + java.time.Month.of(l.getMonth()).getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH)
                    + " " + l.getYear() + " is already released — set the effective date after its payroll cycle (26th of that month onwards)");
        }
        approvalService.resetAllInProgress(); // the sheets change — approvals restart at Admin
        // The new revision replaces any revision dated on/after its effective date (a correction or a re-dated appraisal):
        // otherwise an older row with a later date keeps winning and the new one never shows. Safe for payroll — the
        // released-month check above means none of those rows can touch a released month.
        salaryRepo.deleteAll(salaryRepo.findByUserIdAndEffectiveFromGreaterThanEqual(user.getId(), effective));
        EmployeeSalary s = EmployeeSalary.builder()
                .userId(user.getId())
                .employeeNumber(user.getEmployeeNumber())
                .monthlyGross(req.getMonthlyGross().setScale(2, RoundingMode.HALF_UP))
                .pfApplicable(req.getPfApplicable() == null || req.getPfApplicable())
                .ptApplicable(req.getPtApplicable() == null || req.getPtApplicable())
                .pfAmount(req.getPfAmount() != null ? money(req.getPfAmount().max(BigDecimal.ZERO)) : null)
                .ptAmount(req.getPtAmount() != null ? money(req.getPtAmount().max(BigDecimal.ZERO)) : null)
                .effectiveFrom(effective)
                .note(req.getNote())
                .createdBy(req.getActionBy())
                .build();
        return salaryRepo.save(s);
    }

    /** Only Admin edits the sheet, and only while it isn't in review or released: once Admin approves it, it is locked
     *  until OH / VP / CEO rejects it (back to Admin) or the CEO releases it. */
    /** This month's Deduction / Addition entries. An older single "other deduction" shows as the first entry. */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> adjustmentItemsOf(SalaryMonthAdjustment a) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (a == null) return out;
        if (a.getOtherDeduction() != null && a.getOtherDeduction().signum() > 0) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", "legacy"); m.put("type", "DEDUCTION"); m.put("amount", a.getOtherDeduction());
            m.put("comment", a.getOtherDeductionNote() != null ? a.getOtherDeductionNote() : "Other deduction");
            m.put("by", a.getUpdatedBy()); m.put("at", a.getUpdatedAt() != null ? a.getUpdatedAt().toString() : null);
            out.add(m);
        }
        if (a.getAdjustmentItems() != null && !a.getAdjustmentItems().isBlank()) {
            try { out.addAll(new com.fasterxml.jackson.databind.ObjectMapper().readValue(a.getAdjustmentItems(), List.class)); }
            catch (Exception ignored) { }
        }
        return out;
    }

    /** Admin adds a deduction or an addition (amount + comment) to one employee's month. */
    @Transactional
    public Map<String, Object> addAdjustmentItem(Long userId, int year, int month, SalaryDto.AdjustmentItemRequest req) {
        requireSheetEditor(req.getUsername(), year, month);
        String type = req.getType() == null ? "" : req.getType().trim().toUpperCase();
        if (!type.equals("DEDUCTION") && !type.equals("ADDITION")) throw new RuntimeException("Choose Deduction or Addition");
        if (req.getAmount() == null || req.getAmount().signum() <= 0) throw new RuntimeException("Enter an amount greater than 0");
        String comment = req.getComment() == null ? "" : req.getComment().trim();
        if (comment.isEmpty()) throw new RuntimeException("Enter a comment for the " + type.toLowerCase());
        if (comment.length() > 300) comment = comment.substring(0, 300);
        SalaryMonthAdjustment a = adjustmentRepo.findByUserIdAndYearAndMonth(userId, year, month)
                .orElseGet(() -> SalaryMonthAdjustment.builder().userId(userId).year(year).month(month).finalized(false).build());
        List<Map<String, Object>> list = storedItems(a);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", java.util.UUID.randomUUID().toString());
        m.put("type", type); m.put("amount", money(req.getAmount())); m.put("comment", comment);
        m.put("by", req.getActionBy()); m.put("at", java.time.LocalDateTime.now().toString());
        list.add(m);
        a.setAdjustmentItems(writeItems(list));
        a.setUpdatedBy(req.getActionBy());
        adjustmentRepo.save(a);
        return itemsView(userId, year, month, a, req.getUsername());
    }

    /** Admin removes one entry ("legacy" = the older single other deduction). */
    @Transactional
    public Map<String, Object> removeAdjustmentItem(Long userId, int year, int month, String itemId, String username, String actionBy) {
        requireSheetEditor(username, year, month);
        SalaryMonthAdjustment a = adjustmentRepo.findByUserIdAndYearAndMonth(userId, year, month)
                .orElseThrow(() -> new RuntimeException("Nothing to remove"));
        if ("legacy".equals(itemId)) {
            a.setOtherDeduction(null); a.setOtherDeductionNote(null);
        } else {
            List<Map<String, Object>> list = storedItems(a);
            if (!list.removeIf(m -> itemId != null && itemId.equals(m.get("id")))) throw new RuntimeException("Entry not found");
            a.setAdjustmentItems(writeItems(list));
        }
        a.setUpdatedBy(actionBy);
        adjustmentRepo.save(a);
        return itemsView(userId, year, month, a, username);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> storedItems(SalaryMonthAdjustment a) {
        if (a.getAdjustmentItems() == null || a.getAdjustmentItems().isBlank()) return new ArrayList<>();
        try { return new ArrayList<>(new com.fasterxml.jackson.databind.ObjectMapper().readValue(a.getAdjustmentItems(), List.class)); }
        catch (Exception e) { return new ArrayList<>(); }
    }

    private String writeItems(List<Map<String, Object>> list) {
        try { return list.isEmpty() ? null : new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(list); }
        catch (Exception e) { throw new RuntimeException("Could not save the entry"); }
    }

    /** Employee Master profile: one person's Deduction / Addition entries for a month, by their login. Reviewers only. */
    public Map<String, Object> adjustmentItemsFor(String linkedUsername, int year, int month, String viewer) {
        AppUser v = userRepo.findByUsernameAndActiveTrue(viewer == null ? "" : viewer).orElseThrow(() -> new RuntimeException("Not signed in"));
        if (!java.util.EnumSet.of(AppUser.Role.ADMIN, AppUser.Role.VP, AppUser.Role.OH, AppUser.Role.CEO).contains(v.getRole()))
            throw new RuntimeException("Not allowed");
        AppUser u = userRepo.findByUsername(linkedUsername == null ? "" : linkedUsername)
                .orElseThrow(() -> new RuntimeException("This employee has no app login linked"));
        return itemsView(u.getId(), year, month, adjustmentRepo.findByUserIdAndYearAndMonth(u.getId(), year, month).orElse(null), viewer);
    }

    private Map<String, Object> itemsView(Long userId, int year, int month, SalaryMonthAdjustment a, String viewer) {
        List<Map<String, Object>> items = adjustmentItemsOf(a);
        BigDecimal ded = BigDecimal.ZERO, add = BigDecimal.ZERO;
        for (Map<String, Object> it : items) {
            BigDecimal amt = new BigDecimal(String.valueOf(it.get("amount")));
            if ("ADDITION".equals(it.get("type"))) add = add.add(amt); else ded = ded.add(amt);
        }
        String lockedWhy = null;
        AppUser v = userRepo.findByUsernameAndActiveTrue(viewer == null ? "" : viewer).orElse(null);
        if (v == null || v.getRole() != AppUser.Role.ADMIN) lockedWhy = "Only Admin can add or remove entries.";
        else if (approvalService.isReleased(year, month)) lockedWhy = "This month's salary is released — entries are locked.";
        else if (approvalService.isLockedForReview(year, month)) lockedWhy = "The salary sheet is in review — entries open again only if OH, VP or the CEO rejects it.";
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("userId", userId); out.put("year", year); out.put("month", month);
        out.put("items", items);
        out.put("deductionTotal", money(ded)); out.put("additionTotal", money(add)); out.put("netAdjustment", money(add.subtract(ded)));
        out.put("editable", lockedWhy == null); out.put("lockedWhy", lockedWhy);
        return out;
    }

    @SuppressWarnings("unchecked")
    static java.util.List<java.util.Map<String, Object>> holdLogOf(SalaryMonthAdjustment a) {
        if (a == null || a.getHoldLog() == null || a.getHoldLog().isBlank()) return java.util.List.of();
        try { return new com.fasterxml.jackson.databind.ObjectMapper().readValue(a.getHoldLog(), java.util.List.class); }
        catch (Exception e) { return java.util.List.of(); }
    }

    static String payoutStateOf(com.pwj.tracker.model.SalaryPayoutLine l) {
        if (Boolean.TRUE.equals(l.getHeld())) return "HELD";
        if (Boolean.TRUE.equals(l.getLateRelease())) return "LATE_" + (l.getLateStatus() == null ? "PENDING" : l.getLateStatus());
        return "IN_BATCH";
    }

    private void requireSheetEditor(String username, int year, int month) {
        AppUser u = userRepo.findByUsernameAndActiveTrue(username == null ? "" : username)
                .orElseThrow(() -> new RuntimeException("Not signed in"));
        if (u.getRole() != AppUser.Role.ADMIN) throw new RuntimeException("Only Admin can edit the salary sheet");
        if (approvalService.isReleased(year, month)) throw new RuntimeException("This month's salary is released and locked");
        if (approvalService.isLockedForReview(year, month))
            throw new RuntimeException("The sheet is locked while it is in review — it opens for editing again only if OH, VP or the CEO rejects it");
    }

    // ── Monthly salary sheet ─────────────────────────────────────────────

    /** The payroll cycle for (year, month): the 26th of the previous month through the 25th of this one. */
    private LocalDate[] cycleBounds(int year, int month) {
        LocalDate end = LocalDate.of(year, month, 25);
        LocalDate start = end.minusMonths(1).withDayOfMonth(26);
        return new LocalDate[]{start, end};
    }

    public List<SalaryDto.SheetRow> sheet(int year, int month) {
        LocalDate[] bounds = cycleBounds(year, month);
        LocalDate monthStart = bounds[0], monthEnd = bounds[1];

        Map<Long, SalaryMonthAdjustment> adj = adjustmentRepo.findByYearAndMonth(year, month).stream()
                .collect(Collectors.toMap(SalaryMonthAdjustment::getUserId, a -> a));

        List<SalaryDto.SheetRow> rows = new ArrayList<>();
        // Everyone active, plus anyone marked exited whose last working day falls in (or after) this cycle — they are
        // still owed the days they worked. Exiting blocks the login, so they are no longer "active".
        Map<Long, AppUser> people = new LinkedHashMap<>();
        for (AppUser u : userRepo.findAllByActiveTrue()) people.put(u.getId(), u);
        for (AppUser u : userRepo.findByExitedTrueOrderByExitDateDesc())
            if (u.getExitDate() != null && !u.getExitDate().isBefore(monthStart)) people.putIfAbsent(u.getId(), u);
        for (AppUser u : people.values()) {
            if (u.getRole() == AppUser.Role.CEO) continue;
            EmployeeSalary s = salaryRepo
                    .findFirstByUserIdAndEffectiveFromLessThanEqualOrderByEffectiveFromDescIdDesc(u.getId(), monthEnd)
                    .orElse(null);
            if (s == null) continue; // no structure yet — nothing to pay
            rows.add(compute(u, s, year, month, monthStart, monthEnd, adj.get(u.getId())));
        }
        rows.sort(Comparator.comparing(r -> Optional.ofNullable(r.getEmployeeNumber()).orElse("")));
        return rows;
    }

    @Transactional
    public SalaryDto.SheetRow saveAdjustment(Long userId, int year, int month, SalaryDto.AdjustmentRequest req) {
        requireSheetEditor(req.getUsername(), year, month);
        AppUser user = userRepo.findById(userId).orElseThrow(() -> new RuntimeException("User not found"));
        SalaryMonthAdjustment a = adjustmentRepo.findByUserIdAndYearAndMonth(userId, year, month)
                .orElseGet(() -> SalaryMonthAdjustment.builder().userId(userId).year(year).month(month).finalized(false).build());
        a.setExtraWorkingDays(req.getExtraWorkingDays());
        a.setManualLopDays(req.getManualLopDays());
        a.setManualWorkingDays(req.getManualWorkingDays());
        // Deductions / additions are entered as Deduction / Addition entries (addAdjustmentItem), not here.
        a.setRemarks(req.getRemarks());
        if (req.getFinalized() != null) a.setFinalized(req.getFinalized());
        a.setUpdatedBy(req.getActionBy());
        adjustmentRepo.save(a);

        LocalDate[] bounds = cycleBounds(year, month);
        LocalDate monthStart = bounds[0], monthEnd = bounds[1];
        EmployeeSalary s = salaryRepo
                .findFirstByUserIdAndEffectiveFromLessThanEqualOrderByEffectiveFromDescIdDesc(userId, monthEnd)
                .orElseThrow(() -> new RuntimeException("Define a salary structure for this employee first"));
        return compute(user, s, year, month, monthStart, monthEnd, a);
    }

    /** The day was flagged as an unauthorized absence only because the employee never applied for leave in the
     *  portal. HR (Admin / VP) records it as an approved leave on their behalf — it then counts as ordinary leave
     *  (the free CL, then LOP at 1x) instead of an unauthorized absence at 1.5x with no free CL. */
    @Transactional
    public SalaryDto.SheetRow regularizeAbsence(Long userId, int year, int month, SalaryDto.RegularizeRequest req) {
        requireSheetEditor(req.getUsername(), year, month);
        AppUser actor = userRepo.findByUsernameAndActiveTrue(req.getUsername()).orElseThrow(() -> new RuntimeException("Not signed in"));
        AppUser user = userRepo.findById(userId).orElseThrow(() -> new RuntimeException("User not found"));
        if (req.getDate() == null) throw new RuntimeException("Pick the date");
        String type = req.getLeaveType() == null || req.getLeaveType().isBlank() ? "CASUAL" : req.getLeaveType().trim().toUpperCase();
        if (!List.of("CASUAL", "SICK", "EARNED", "OTHER").contains(type)) throw new RuntimeException("Leave type must be Casual, Sick, Earned or Other");

        LocalDate[] bounds = cycleBounds(year, month);
        Set<LocalDate> holidays = holidayRepo.findByDateBetweenOrderByDateAsc(bounds[0], bounds[1])
                .stream().map(Holiday::getDate).collect(Collectors.toSet());
        if (!unauthorizedAbsenceDates(user, bounds[0], bounds[1], holidays).contains(req.getDate()))
            throw new RuntimeException("That day isn't an unauthorized absence in this month's cycle");

        leaveRepo.save(LeaveRequest.builder()
                .username(user.getUsername()).fullName(user.getFullName())
                .leaveType(type).fromDate(req.getDate()).toDate(req.getDate())
                .totalDays(BigDecimal.ONE)
                .reason((req.getReason() == null || req.getReason().isBlank() ? "Leave not applied in the portal" : req.getReason().trim())
                        + " — recorded by " + actor.getFullName())
                .status("APPROVED").approvedBy(actor.getFullName())
                .approvalComment(REGULARIZED_COMMENT)
                .approvedAt(java.time.LocalDateTime.now())
                .build());
        approvalService.resetIfInProgress(year, month);

        EmployeeSalary s = salaryRepo
                .findFirstByUserIdAndEffectiveFromLessThanEqualOrderByEffectiveFromDescIdDesc(userId, bounds[1])
                .orElseThrow(() -> new RuntimeException("Define a salary structure for this employee first"));
        SalaryMonthAdjustment a = adjustmentRepo.findByUserIdAndYearAndMonth(userId, year, month).orElse(null);
        return compute(user, s, year, month, bounds[0], bounds[1], a);
    }

    // ── Core computation ─────────────────────────────────────────────────

    private SalaryDto.SheetRow compute(AppUser u, EmployeeSalary s, int year, int month,
                                       LocalDate monthStart, LocalDate monthEnd, SalaryMonthAdjustment a) {
        int daysInMonth = (int) (java.time.temporal.ChronoUnit.DAYS.between(monthStart, monthEnd) + 1);
        // Exited inside this cycle ⇒ paid up to the last working day only; nothing after it counts (no LOP for the
        // days after leaving, no leave, no extra days).
        boolean exitedInCycle = Boolean.TRUE.equals(u.getExited()) && u.getExitDate() != null
                && !u.getExitDate().isBefore(monthStart) && u.getExitDate().isBefore(monthEnd);
        LocalDate payEnd = exitedInCycle ? u.getExitDate() : monthEnd;
        int payDays = (int) (java.time.temporal.ChronoUnit.DAYS.between(monthStart, payEnd) + 1);

        Set<LocalDate> holidays = holidayRepo.findByDateBetweenOrderByDateAsc(monthStart, payEnd)
                .stream().map(Holiday::getDate).collect(Collectors.toSet());
        BigDecimal leaveDays = approvedLeaveDaysInMonth(u.getUsername(), monthStart, payEnd, holidays);
        List<LocalDate> unauthorizedDates = unauthorizedAbsenceDates(u, monthStart, payEnd, holidays);
        BigDecimal unauthorizedDays = BigDecimal.valueOf(unauthorizedDates.size());
        // Unauthorized no-shows skip the free-CL grace entirely, and cost 1.5 LOP days each —
        // stricter than leave that was actually applied for.
        BigDecimal manualLop = manualMarkedLop(u, monthStart, payEnd, holidays);
        BigDecimal computedLop = leaveDays.subtract(BigDecimal.valueOf(FREE_CL_PER_MONTH)).max(BigDecimal.ZERO)
                .add(unauthorizedDays.multiply(UNAUTHORIZED_LOP_MULTIPLIER))
                .add(manualLop);

        BigDecimal autoExtra = autoExtraWorkingDays(u, monthStart, payEnd, holidays);
        BigDecimal extra = a != null && a.getExtraWorkingDays() != null ? a.getExtraWorkingDays() : autoExtra;
        BigDecimal lop = a != null && a.getManualLopDays() != null ? a.getManualLopDays() : computedLop;

        BigDecimal workingDays;
        if (a != null && a.getManualWorkingDays() != null) {
            workingDays = a.getManualWorkingDays();
        } else {
            workingDays = BigDecimal.valueOf(payDays).subtract(lop).add(extra);
        }
        workingDays = workingDays.max(BigDecimal.ZERO).min(BigDecimal.valueOf(daysInMonth));

        BigDecimal factor = workingDays.divide(BigDecimal.valueOf(daysInMonth), 10, RoundingMode.HALF_UP);

        BigDecimal fGross = s.getMonthlyGross();
        BigDecimal fPf = pfOf(s);
        BigDecimal fPt = ptOf(s);
        BigDecimal fTotalDed = fPf.add(fPt);
        BigDecimal fEmployer = fPf;

        BigDecimal aGross = money(fGross.multiply(factor));
        BigDecimal aPf = money(fPf.multiply(factor));      // PF prorates with attendance
        BigDecimal aPt = fPt;                              // PT is a flat monthly figure
        BigDecimal aAdvance = money(advanceService.deductionFor(u.getUsername(), year, month)); // flat monthly instalment — not prorated
        // Deduction / Addition entries for the month (plus any older single "other deduction") — flat, not prorated.
        List<Map<String, Object>> items = adjustmentItemsOf(a);
        BigDecimal aOther = BigDecimal.ZERO, aAddition = BigDecimal.ZERO;
        for (Map<String, Object> it : items) {
            BigDecimal amt = new BigDecimal(String.valueOf(it.get("amount")));
            if ("ADDITION".equals(it.get("type"))) aAddition = aAddition.add(amt); else aOther = aOther.add(amt);
        }
        aOther = money(aOther); aAddition = money(aAddition);
        BigDecimal aTotalDed = aPf.add(aPt).add(aAdvance).add(aOther);
        String adjSummary = items.stream()
                .map(it -> ("ADDITION".equals(it.get("type")) ? "+" : "−") + strip(new BigDecimal(String.valueOf(it.get("amount")))).toPlainString()
                        + " " + it.get("comment"))
                .collect(Collectors.joining("; "));
        BigDecimal aEmployer = aPf;

        String remarks = a != null && a.getRemarks() != null && !a.getRemarks().isBlank()
                ? a.getRemarks() : manualLop.signum() > 0 && leaveDays.signum() == 0 && unauthorizedDays.signum() == 0
                    ? strip(lop).toPlainString() + " LOP — absent / half days marked by HR"
                    : autoRemark(leaveDays, lop, unauthorizedDays) + (manualLop.signum() > 0 ? " + " + strip(manualLop).toPlainString() + " LOP marked by HR" : "");
        if (exitedInCycle && (a == null || a.getRemarks() == null || a.getRemarks().isBlank()))
            remarks = "Exited — last working day " + payEnd.format(java.time.format.DateTimeFormatter.ofPattern("dd MMM yyyy"))
                    + ", paid " + payDays + " of " + daysInMonth + " days" + (remarks == null || remarks.isBlank() ? "" : " · " + remarks);

        return SalaryDto.SheetRow.builder()
                .userId(u.getId()).employeeNumber(u.getEmployeeNumber()).name(u.getFullName())
                .designation(u.getDesignation() != null ? u.getDesignation() : String.valueOf(u.getRole()))
                .cycleStart(monthStart).cycleEnd(monthEnd)
                .daysInMonth(daysInMonth).leaveDays(strip(leaveDays)).freeCasualLeave(FREE_CL_PER_MONTH)
                .unauthorizedDays(strip(unauthorizedDays)).unauthorizedDates(unauthorizedDates)
                .lopDays(strip(lop)).extraWorkingDays(strip(extra)).workingDays(strip(workingDays))
                .fixedGross(money(fGross)).fixedBasic(pct(fGross, BASIC_PCT)).fixedHra(pct(fGross, HRA_PCT))
                .fixedOther(pct(fGross, OTHER_PCT)).fixedTotalGross(money(fGross))
                .fixedPf(money(fPf)).fixedPt(money(fPt)).fixedTotalDed(money(fTotalDed))
                .fixedTakeHome(money(fGross.subtract(fTotalDed))).fixedEmployer(money(fEmployer))
                .fixedCtc(money(fGross.add(fEmployer)))
                .gross(aGross).basic(pct(aGross, BASIC_PCT)).hra(pct(aGross, HRA_PCT))
                .otherAllowance(pct(aGross, OTHER_PCT)).totalGross(aGross)
                .pf(aPf).pt(aPt).advanceDeduction(aAdvance)
                .otherDeduction(aOther).otherDeductionNote(a != null ? a.getOtherDeductionNote() : null)
                .additionTotal(aAddition).netAdjustment(money(aAddition.subtract(aOther)))
                .adjustmentItems(items).adjustmentSummary(adjSummary)
                .onHold(a != null && Boolean.TRUE.equals(a.getOnHold()))
                .holdReason(a != null ? a.getHoldReason() : null).holdBy(a != null ? a.getHoldBy() : null).holdAt(a != null ? a.getHoldAt() : null)
                .holdReleasedBy(a != null ? a.getHoldReleasedBy() : null).holdReleasedAt(a != null ? a.getHoldReleasedAt() : null)
                .holdReleaseRemark(a != null ? a.getHoldReleaseRemark() : null)
                .holdLog(holdLogOf(a))
                .payoutState(payoutLineRepo.findByYearAndMonthAndUserId(year, month, u.getId()).map(SalaryService::payoutStateOf).orElse(null))
                .totalDed(aTotalDed).takeHome(money(aGross.subtract(aTotalDed).add(aAddition)))
                .employer(aEmployer).ctc(money(aGross.add(aEmployer)))
                .remarks(remarks)
                .finalized(a != null && Boolean.TRUE.equals(a.getFinalized()))
                .build();
    }

    /** Approved leave days that fall inside the month; PERMISSION is excluded from LOP entirely,
     *  and any day that's a declared company holiday doesn't count either — the office was
     *  already closed, so it shouldn't burn the employee's leave/CL or push them into LOP. */
    private BigDecimal approvedLeaveDaysInMonth(String username, LocalDate monthStart, LocalDate monthEnd, Set<LocalDate> holidays) {
        BigDecimal total = BigDecimal.ZERO;
        for (LeaveRequest lr : leaveRepo.findByUsernameOrderByCreatedAtDesc(username)) {
            if (!"APPROVED".equalsIgnoreCase(lr.getStatus())) continue;
            if ("COMP_OFF".equalsIgnoreCase(lr.getLeaveType())) continue; // earned by extra work — no LOP
            if ("PERMISSION".equalsIgnoreCase(lr.getLeaveType())) continue; // hours-based, doesn't count toward LOP
            if ("HALF_DAY".equalsIgnoreCase(lr.getLeaveType())) {
                if (lr.getFromDate() == null || lr.getFromDate().isBefore(monthStart) || lr.getFromDate().isAfter(monthEnd)) continue;
                if (holidays.contains(lr.getFromDate())) continue;
                total = total.add(new BigDecimal("0.5"));
                continue;
            }
            LocalDate from = lr.getFromDate(), to = lr.getToDate() != null ? lr.getToDate() : lr.getFromDate();
            if (from == null) continue;
            LocalDate s = from.isBefore(monthStart) ? monthStart : from;
            LocalDate e = to.isAfter(monthEnd) ? monthEnd : to;
            if (e.isBefore(s)) continue;
            long days = java.time.temporal.ChronoUnit.DAYS.between(s, e) + 1;
            long holidayDays = holidays.stream().filter(h -> !h.isBefore(s) && !h.isAfter(e)).count();
            total = total.add(BigDecimal.valueOf(Math.max(0, days - holidayDays)));
        }
        return total;
    }

    /** Mon-Sat, no *complete* attendance (missing check-in, or checked in but never checked
     *  out — same "Missing Check-Out" days Attendance's Needs Review tab flags as ABSENT), no
     *  approved leave, not a declared holiday, and only up to yesterday (never today — it's
     *  still in progress). Team Attendance roles only. Each such day costs 1.5 LOP days
     *  (UNAUTHORIZED_LOP_MULTIPLIER) — the raw day count returned here is what's shown on the
     *  sheet, the multiplier is applied where it feeds into computedLop. */
    private List<LocalDate> unauthorizedAbsenceDates(AppUser u, LocalDate monthStart, LocalDate monthEnd, Set<LocalDate> holidays) {
        if (!CHECKIN_ROLES.contains(u.getRole())) return List.of();

        LocalDate cutoff = LocalDate.now().minusDays(1); // never judge today or the future
        LocalDate effectiveEnd = monthEnd.isAfter(cutoff) ? cutoff : monthEnd;
        if (effectiveEnd.isBefore(monthStart)) return List.of();

        Set<LocalDate> leaveCovered = leaveCoveredDates(u.getUsername(), monthStart, effectiveEnd);
        Set<LocalDate> completeAttendance = attendanceRepo.findByUsernameAndWorkDateBetween(u.getUsername(), monthStart, effectiveEnd)
                .stream().filter(att -> att.getCheckOutTime() != null)
                .map(Attendance::getWorkDate).collect(Collectors.toSet());

        List<LocalDate> days = new ArrayList<>();
        for (LocalDate d = monthStart; !d.isAfter(effectiveEnd); d = d.plusDays(1)) {
            if (d.getDayOfWeek() == DayOfWeek.SUNDAY) continue;
            if (holidays.contains(d)) continue;
            if (leaveCovered.contains(d)) continue;
            if (completeAttendance.contains(d)) continue;
            days.add(d);
        }
        return days;
    }

    /** Staff with manual attendance (Office Staff): each day HR marked ABSENT costs 1 LOP day, HALF_DAY ½ —
     *  on working days not already covered by approved leave. Unmarked days count as present. */
    private BigDecimal manualMarkedLop(AppUser u, LocalDate monthStart, LocalDate monthEnd, Set<LocalDate> holidays) {
        if (!AppUser.MANUAL_ATTENDANCE_ROLES.contains(u.getRole())) return BigDecimal.ZERO;
        Set<LocalDate> leaveCovered = leaveCoveredDates(u.getUsername(), monthStart, monthEnd);
        BigDecimal total = BigDecimal.ZERO;
        for (Attendance att : attendanceRepo.findByUsernameAndWorkDateBetween(u.getUsername(), monthStart, monthEnd)) {
            LocalDate d = att.getWorkDate();
            if (d.getDayOfWeek() == DayOfWeek.SUNDAY || holidays.contains(d) || leaveCovered.contains(d)) continue;
            if ("ABSENT".equals(att.getStatus())) total = total.add(BigDecimal.ONE);
            else if ("HALF_DAY".equals(att.getStatus())) total = total.add(new BigDecimal("0.5"));
        }
        return total;
    }

    /** Sunday or a declared holiday, with a completed check-in + check-out that day — an
     *  employee working a day they weren't required to earns it back as an Extra Working Day,
     *  unless HR has entered a manual figure for the month (which always wins). */
    private BigDecimal autoExtraWorkingDays(AppUser u, LocalDate monthStart, LocalDate monthEnd, Set<LocalDate> holidays) {
        if (!CHECKIN_ROLES.contains(u.getRole())) return BigDecimal.ZERO;

        Map<LocalDate, Attendance> byDate = attendanceRepo.findByUsernameAndWorkDateBetween(u.getUsername(), monthStart, monthEnd)
                .stream().collect(Collectors.toMap(Attendance::getWorkDate, x -> x, (x, y) -> x));

        int count = 0;
        for (LocalDate d = monthStart; !d.isAfter(monthEnd); d = d.plusDays(1)) {
            boolean nonWorkingDay = d.getDayOfWeek() == DayOfWeek.SUNDAY || holidays.contains(d);
            if (!nonWorkingDay) continue;
            Attendance att = byDate.get(d);
            if (att != null && att.getCheckInTime() != null && att.getCheckOutTime() != null) count++;
        }
        return BigDecimal.valueOf(count);
    }

    /** Every date covered by an approved leave request (any full/half-day type — PERMISSION
     *  excluded, it's hours-based and doesn't explain a whole day with no check-in). */
    private Set<LocalDate> leaveCoveredDates(String username, LocalDate monthStart, LocalDate monthEnd) {
        Set<LocalDate> covered = new HashSet<>();
        for (LeaveRequest lr : leaveRepo.findByUsernameOrderByCreatedAtDesc(username)) {
            if (!"APPROVED".equalsIgnoreCase(lr.getStatus())) continue;
            if ("PERMISSION".equalsIgnoreCase(lr.getLeaveType())) continue;
            if ("HALF_DAY".equalsIgnoreCase(lr.getLeaveType())) {
                if (lr.getFromDate() != null) covered.add(lr.getFromDate());
                continue;
            }
            LocalDate from = lr.getFromDate(), to = lr.getToDate() != null ? lr.getToDate() : lr.getFromDate();
            if (from == null) continue;
            LocalDate s = from.isBefore(monthStart) ? monthStart : from;
            LocalDate e = to.isAfter(monthEnd) ? monthEnd : to;
            for (LocalDate d = s; !d.isAfter(e); d = d.plusDays(1)) covered.add(d);
        }
        return covered;
    }

    private String autoRemark(BigDecimal leaveDays, BigDecimal lop, BigDecimal unauthorizedDays) {
        String suffix = unauthorizedDays.signum() > 0
                ? " (incl. " + strip(unauthorizedDays).toPlainString() + " unauthorized absence × 1.5, no free CL)" : "";
        if (leaveDays.signum() == 0 && unauthorizedDays.signum() == 0) return "No leave";
        if (leaveDays.signum() == 0) return strip(lop).toPlainString() + " LOP" + suffix;
        String ld = strip(leaveDays).toPlainString();
        if (lop.signum() == 0) return ld + " day leave — within 1 CL";
        return ld + " day leave — 1 CL free, " + strip(lop).toPlainString() + " LOP" + suffix;
    }

    /** Monthly PF for a structure: 0 if not applicable, else the stored amount, else 12% of Basic. */
    private BigDecimal pfOf(EmployeeSalary s) {
        if (!Boolean.TRUE.equals(s.getPfApplicable())) return BigDecimal.ZERO;
        if (s.getPfAmount() != null) return money(s.getPfAmount());
        return money(pct(s.getMonthlyGross(), BASIC_PCT).multiply(PF_PCT_OF_BASIC));
    }

    /** Monthly PT for a structure: 0 if not applicable, else the stored amount, else 208. */
    private BigDecimal ptOf(EmployeeSalary s) {
        if (!Boolean.TRUE.equals(s.getPtApplicable())) return BigDecimal.ZERO;
        return s.getPtAmount() != null ? money(s.getPtAmount()) : PT_AMOUNT;
    }

    private BigDecimal pct(BigDecimal base, BigDecimal p) { return money(base.multiply(p)); }
    private BigDecimal money(BigDecimal v) { return v.setScale(2, RoundingMode.HALF_UP); }
    private BigDecimal strip(BigDecimal v) { return v.stripTrailingZeros().scale() < 0 ? v.setScale(0) : v.stripTrailingZeros(); }
}
