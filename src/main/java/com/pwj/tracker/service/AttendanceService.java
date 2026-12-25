package com.pwj.tracker.service;

import com.pwj.tracker.model.AppUser;
import com.pwj.tracker.model.Attendance;
import com.pwj.tracker.model.Holiday;
import com.pwj.tracker.model.LeaveRequest;
import com.pwj.tracker.repository.AppUserRepository;
import com.pwj.tracker.repository.AttendanceRepository;
import com.pwj.tracker.repository.HolidayRepository;
import com.pwj.tracker.repository.LeaveRequestRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AttendanceService {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private final AttendanceRepository attendanceRepository;
    private final AppUserRepository userRepository;
    private final HolidayRepository holidayRepository;
    private final LeaveRequestRepository leaveRequestRepository;

    @Transactional
    public Attendance checkIn(String username, Double lat, Double lng, String address) {
        AppUser user = userRepository.findByUsernameAndActiveTrue(username)
                .orElseThrow(() -> new RuntimeException("User not found: " + username));

        LocalDate today = LocalDate.now(IST);
        Optional<Attendance> existing = attendanceRepository.findByUsernameAndWorkDate(username, today);
        if (existing.isPresent() && existing.get().getCheckInTime() != null) {
            throw new RuntimeException("Already checked in today");
        }

        // A past day checked in but never checked out must be checked out first (see checkOutPreviousDays).
        // Not applied to VP / CEO / OH.
        if (AppUser.CHECKIN_ROLES.contains(user.getRole())) {
            pendingPreviousCheckouts(username).stream().findFirst().ifPresent(x -> {
                throw new RuntimeException("PREVIOUS_CHECKOUT_PENDING:" + x.getWorkDate()); });
        }

        Attendance att = existing.orElse(Attendance.builder()
                .username(username)
                .fullName(user.getFullName())
                .workDate(today)
                .status("PRESENT")
                .build());

        att.setCheckInTime(LocalDateTime.now(IST));
        att.setCheckInLat(lat);
        att.setCheckInLng(lng);
        att.setCheckInAddress(address);
        att.setStatus("PRESENT");
        return attendanceRepository.save(att);
    }

    /** Past days this person checked in but never checked out, oldest first. */
    public List<Attendance> pendingPreviousCheckouts(String username) {
        return attendanceRepository.findIncompleteBeforeDate(LocalDate.now(IST)).stream()
                .filter(x -> username.equalsIgnoreCase(x.getUsername()) && x.getCheckInTime() != null)
                .sorted(java.util.Comparator.comparing(Attendance::getWorkDate))
                .toList();
    }

    /** Same as pendingPreviousCheckouts, but empty for roles that don't check in (VP / CEO / OH). */
    public List<Attendance> pendingForGate(String username) {
        return userRepository.findByUsernameAndActiveTrue(username)
                .filter(u -> AppUser.CHECKIN_ROLES.contains(u.getRole()))
                .map(u -> pendingPreviousCheckouts(username))
                .orElse(List.of());
    }

    /** The employee checks out for the earlier day(s) they left open: recorded at 23:59 of that day (the day's cut-off). */
    @Transactional
    public List<Attendance> checkOutPreviousDays(String username) {
        List<Attendance> pending = pendingPreviousCheckouts(username);
        for (Attendance x : pending) {
            LocalDateTime end = x.getWorkDate().atTime(23, 59);
            if (end.isBefore(x.getCheckInTime())) end = x.getCheckInTime();
            x.setCheckOutTime(end);
            long minutes = java.time.Duration.between(x.getCheckInTime(), end).toMinutes();
            x.setTotalMinutes((int) minutes);
            x.setStatus(minutes >= 240 ? "PRESENT" : "HALF_DAY");
            String note = "Checked out the next day (no check-out by 23:59)";
            x.setNotes(x.getNotes() == null || x.getNotes().isBlank() ? note : x.getNotes() + " · " + note);
            attendanceRepository.save(x);
        }
        return pending;
    }

    @Transactional
    public Attendance checkOut(String username, Double lat, Double lng, String address) {
        LocalDate today = LocalDate.now(IST);
        Attendance att = attendanceRepository.findByUsernameAndWorkDate(username, today)
                .orElseThrow(() -> new RuntimeException("No check-in found for today"));

        if (att.getCheckInTime() == null) throw new RuntimeException("Must check in first");
        if (att.getCheckOutTime() != null) throw new RuntimeException("Already checked out today");

        LocalDateTime now = LocalDateTime.now(IST); // IST — Railway server runs UTC
        att.setCheckOutTime(now);
        att.setCheckOutLat(lat);
        att.setCheckOutLng(lng);
        att.setCheckOutAddress(address);

        long minutes = java.time.Duration.between(att.getCheckInTime(), now).toMinutes();
        att.setTotalMinutes((int) minutes);
        att.setStatus(minutes >= 240 ? "PRESENT" : "HALF_DAY");
        return attendanceRepository.save(att);
    }

    public Optional<Attendance> getTodayRecord(String username) {
        return attendanceRepository.findByUsernameAndWorkDate(username, LocalDate.now(IST));
    }

    public List<Attendance> getUserHistory(String username) {
        List<Attendance> real = attendanceRepository.findByUsernameOrderByWorkDateDesc(username);
        return fillLeaveGaps(real, null, Set.of(username));   // only this person's leave days — not everyone's

    }

    public List<Attendance> getTodayAll() {
        List<Attendance> real = attendanceRepository.findByWorkDateOrderByFullNameAsc(LocalDate.now(IST));
        return fillLeaveGaps(real, LocalDate.now(IST));
    }

    public List<Attendance> getAll() {
        List<Attendance> real = attendanceRepository.findAllByOrderByWorkDateDescCheckInTimeDesc();
        return fillLeaveGaps(real, null);
    }

    public List<Attendance> getFieldStaffAttendance() {
        java.util.Set<AppUser.Role> roles = java.util.EnumSet.copyOf(AppUser.CHECKIN_ROLES);
        roles.addAll(AppUser.MANUAL_ATTENDANCE_ROLES);   // manually-marked staff show in the records too
        List<AppUser.Role> fieldRoles = List.copyOf(roles);
        List<String> usernames = userRepository.findByRoleInAndActiveTrue(fieldRoles)
                .stream().map(AppUser::getUsername).toList();
        if (usernames.isEmpty()) return List.of();
        List<Attendance> real = attendanceRepository.findByUsernameInOrderByWorkDateDescCheckInTimeDesc(usernames);
        return fillLeaveGaps(real, null, new java.util.HashSet<>(usernames));
    }

    /**
     * An employee on approved leave with no check-in that day previously showed
     * up as a silent gap — nothing in the list at all. This fills in a synthetic
     * (never persisted) ABSENT row for every approved-leave date that has no
     * real Attendance row, so leave days are visible instead of invisible.
     * Sundays/holidays and PERMISSION/HALF_DAY leave (the employee still
     * attends most of the day) are excluded — only a genuinely missing row on
     * an otherwise-working day gets a synthetic placeholder. Pass `onlyDate`
     * to scope this to a single day (e.g. "today"); null fills every date in
     * range for every approved leave found.
     */
    private List<Attendance> fillLeaveGaps(List<Attendance> real, LocalDate onlyDate) {
        return fillLeaveGaps(real, onlyDate, null);
    }

    /** `onlyUsernames` (case-insensitive) limits the placeholders to those people's leave — without it a single
     *  person's history picked up every other employee's leave days as extra "—" rows. */
    private List<Attendance> fillLeaveGaps(List<Attendance> real, LocalDate onlyDate, Set<String> onlyUsernames) {
        Set<String> only = onlyUsernames == null ? null
                : onlyUsernames.stream().filter(u -> u != null).map(u -> u.trim().toLowerCase()).collect(Collectors.toSet());
        Set<String> covered = real.stream()
                .map(a -> a.getUsername().trim().toLowerCase() + "|" + a.getWorkDate())
                .collect(Collectors.toSet());

        List<LeaveRequest> approved = leaveRequestRepository.findByStatusOrderByCreatedAtDesc("APPROVED");

        List<Attendance> merged = new ArrayList<>(real);
        long syntheticId = -1;
        for (LeaveRequest lr : approved) {
            if ("PERMISSION".equals(lr.getLeaveType()) || "HALF_DAY".equals(lr.getLeaveType())) continue;
            if (only != null && (lr.getUsername() == null || !only.contains(lr.getUsername().trim().toLowerCase()))) continue;
            for (LocalDate d = lr.getFromDate(); !d.isAfter(lr.getToDate()); d = d.plusDays(1)) {
                if (onlyDate != null && !d.equals(onlyDate)) continue;
                if (d.getDayOfWeek() == DayOfWeek.SUNDAY) continue;
                String key = lr.getUsername().trim().toLowerCase() + "|" + d;
                if (!covered.add(key)) continue; // real row, or already-added synthetic for an overlapping leave
                if (holidayRepository.existsByDate(d)) continue;
                boolean adjusted = SalaryService.REGULARIZED_COMMENT.equals(lr.getApprovalComment());
                merged.add(Attendance.builder()
                        .id(syntheticId--)
                        .username(lr.getUsername())
                        .fullName(lr.getFullName())
                        .workDate(d)
                        .status(adjusted ? "ADJUSTED" : "ABSENT")
                        .notes(adjusted
                                ? "Adjusted — " + lr.getLeaveType().toLowerCase() + " leave recorded by " + lr.getApprovedBy()
                                : "On approved " + lr.getLeaveType() + " leave")
                        .build());
            }
        }
        syntheticId = addMissingDayRows(real, merged, covered, approved, only, onlyDate, syntheticId);
        merged.sort(Comparator.comparing(Attendance::getWorkDate).reversed());
        return merged;
    }

    /**
     * A working day with no check-in, no check-out and no approved leave used to leave no row at all, so the
     * absence was invisible in All Records (while Salary counted it as an unauthorized absence). This adds a
     * synthetic (never persisted) ABSENT row for each such day — Team Attendance roles only, Mon-Sat, not a
     * declared holiday, from the employee's first recorded attendance up to yesterday. Skipped for the
     * single-day "today" view: today is still in progress.
     */
    private long addMissingDayRows(List<Attendance> real, List<Attendance> merged, Set<String> covered,
                                   List<LeaveRequest> approved, Set<String> only, LocalDate onlyDate, long syntheticId) {
        if (onlyDate != null || real.isEmpty()) return syntheticId;

        Map<String, LocalDate> firstSeen = new HashMap<>();
        for (Attendance a : real) {
            String u = a.getUsername().trim().toLowerCase();
            firstSeen.merge(u, a.getWorkDate(), (x, y) -> x.isBefore(y) ? x : y);
        }
        LocalDate yesterday = LocalDate.now(IST).minusDays(1);
        LocalDate earliest = firstSeen.values().stream().min(Comparator.naturalOrder()).orElse(yesterday);
        if (earliest.isAfter(yesterday)) return syntheticId;
        Set<LocalDate> holidays = holidayRepository.findByDateBetweenOrderByDateAsc(earliest, yesterday)
                .stream().map(Holiday::getDate).collect(Collectors.toSet());

        // Dates covered by any approved leave (half-day included, permission excluded) — same rule Salary uses.
        Map<String, Set<LocalDate>> leaveDates = new HashMap<>();
        for (LeaveRequest lr : approved) {
            if ("PERMISSION".equals(lr.getLeaveType()) || lr.getUsername() == null) continue;
            Set<LocalDate> set = leaveDates.computeIfAbsent(lr.getUsername().trim().toLowerCase(), k -> new HashSet<>());
            for (LocalDate d = lr.getFromDate(); !d.isAfter(lr.getToDate()); d = d.plusDays(1)) set.add(d);
        }

        for (AppUser u : userRepository.findByRoleInAndActiveTrue(List.copyOf(AppUser.CHECKIN_ROLES))) {
            String key = u.getUsername().trim().toLowerCase();
            if (only != null && !only.contains(key)) continue;
            LocalDate from = firstSeen.get(key);
            if (from == null) continue;
            Set<LocalDate> onLeave = leaveDates.getOrDefault(key, Set.of());
            for (LocalDate d = from; !d.isAfter(yesterday); d = d.plusDays(1)) {
                if (d.getDayOfWeek() == DayOfWeek.SUNDAY || holidays.contains(d) || onLeave.contains(d)) continue;
                if (!covered.add(key + "|" + d)) continue; // a real row exists for that day
                merged.add(Attendance.builder()
                        .id(syntheticId--)
                        .username(u.getUsername())
                        .fullName(u.getFullName())
                        .workDate(d)
                        .status("ABSENT")
                        .notes("No check-in · no leave applied")
                        .build());
            }
        }
        return syntheticId;
    }

    /** Mark past-day records with no check-out as ABSENT, then return them for review. */
    @Transactional
    public List<Attendance> getIncompleteRecords() {
        LocalDate today = LocalDate.now(IST);
        List<Attendance> incomplete = attendanceRepository.findIncompleteBeforeDate(today);
        for (Attendance a : incomplete) {
            if (a.getCheckInTime() == null) continue;   // a manual mark, not a missed check-out — leave it as HR set it
            if (!"ABSENT".equals(a.getStatus())) {
                a.setStatus("ABSENT");
                attendanceRepository.save(a);
            }
        }
        return incomplete;
    }

    /** Admin correction: update checkIn/checkOut times and recalculate duration/status. */
    @Transactional
    public Attendance updateAttendance(Long id, LocalDateTime checkInTime, LocalDateTime checkOutTime, String notes) {
        Attendance att = attendanceRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Attendance record not found: " + id));
        if (checkInTime  != null) att.setCheckInTime(checkInTime);
        if (checkOutTime != null) att.setCheckOutTime(checkOutTime);
        if (notes        != null) att.setNotes(notes);
        if (att.getCheckInTime() != null && att.getCheckOutTime() != null) {
            long minutes = java.time.Duration.between(att.getCheckInTime(), att.getCheckOutTime()).toMinutes();
            att.setTotalMinutes((int) minutes);
            att.setStatus(minutes >= 240 ? "PRESENT" : "HALF_DAY");
        }
        return attendanceRepository.save(att);
    }

    // ── Manual attendance (roles that never check in, e.g. Office Staff) ──

    private static final Set<String> MANUAL_STATUSES = Set.of("PRESENT", "HALF_DAY", "ABSENT");
    private static final Set<AppUser.Role> MARKERS = java.util.EnumSet.of(AppUser.Role.ADMIN, AppUser.Role.VP, AppUser.Role.OH, AppUser.Role.CEO);

    /** Active staff whose attendance is marked by hand. */
    public List<AppUser> manualStaff() {
        return userRepository.findByRoleInAndActiveTrue(List.copyOf(AppUser.MANUAL_ATTENDANCE_ROLES)).stream()
                .sorted(Comparator.comparing(u -> u.getFullName() == null ? "" : u.getFullName())).toList();
    }

    /** Manual staff and their records for one month (YYYY-MM). */
    public Map<String, Object> manualMonth(String month) {
        java.time.YearMonth ym = month == null || month.isBlank() ? java.time.YearMonth.now(IST) : java.time.YearMonth.parse(month);
        List<AppUser> staff = manualStaff();
        List<String> names = staff.stream().map(AppUser::getUsername).toList();
        List<Attendance> recs = names.isEmpty() ? List.of()
                : attendanceRepository.findByUsernameInOrderByWorkDateDescCheckInTimeDesc(names).stream()
                    .filter(a -> !a.getWorkDate().isBefore(ym.atDay(1)) && !a.getWorkDate().isAfter(ym.atEndOfMonth())).toList();
        List<Map<String, Object>> people = staff.stream().map(u -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("username", u.getUsername());
            m.put("fullName", u.getFullName());
            m.put("employeeNumber", u.getEmployeeNumber());
            return m;
        }).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("month", ym.toString());
        out.put("staff", people);
        out.put("records", recs);
        return out;
    }

    /** HR marks a day for a manual-attendance employee. status = PRESENT / HALF_DAY / ABSENT, or CLEAR to remove the mark. */
    @Transactional
    public Attendance markManual(String username, LocalDate date, String status, String markedBy) {
        AppUser marker = userRepository.findByUsernameAndActiveTrue(markedBy == null ? "" : markedBy)
                .orElseThrow(() -> new RuntimeException("Unknown user"));
        if (!MARKERS.contains(marker.getRole())) throw new RuntimeException("Only Admin / VP / OH / CEO can mark attendance");
        AppUser u = userRepository.findByUsernameAndActiveTrue(username)
                .orElseThrow(() -> new RuntimeException("User not found: " + username));
        if (!AppUser.MANUAL_ATTENDANCE_ROLES.contains(u.getRole()))
            throw new RuntimeException(u.getFullName() + " checks in themselves — attendance can't be marked manually");
        if (date == null) date = LocalDate.now(IST);
        if (date.isAfter(LocalDate.now(IST))) throw new RuntimeException("Can't mark a future date");
        String st = status == null ? "" : status.trim().toUpperCase();
        Optional<Attendance> existing = attendanceRepository.findByUsernameAndWorkDate(u.getUsername(), date);
        if ("CLEAR".equals(st)) {
            existing.ifPresent(attendanceRepository::delete);
            return null;
        }
        if (!MANUAL_STATUSES.contains(st)) throw new RuntimeException("Status must be PRESENT, HALF_DAY or ABSENT");
        Attendance att = existing.orElse(Attendance.builder().username(u.getUsername()).fullName(u.getFullName()).workDate(date).build());
        att.setStatus(st);
        att.setNotes("Marked manually by " + (marker.getFullName() != null ? marker.getFullName() : marker.getUsername()));
        return attendanceRepository.save(att);
    }

    public Map<String, Object> getSummary(String username) {
        LocalDate today = LocalDate.now(IST);
        LocalDate monthStart = today.withDayOfMonth(1);
        long presentDays = attendanceRepository.countByUsernameAndStatusSince(username, "PRESENT", monthStart);
        long halfDays    = attendanceRepository.countByUsernameAndStatusSince(username, "HALF_DAY", monthStart);
        long totalDays   = attendanceRepository.countByUsernameSince(username, monthStart);
        long holidayDays = holidayRepository.findByDateBetweenOrderByDateAsc(monthStart, today).size();

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("presentDays", presentDays);
        m.put("halfDays", halfDays);
        m.put("totalDays", totalDays);
        m.put("holidayDays", holidayDays);
        // Declared holidays don't require a check-in, so they're excluded from the absent count.
        m.put("absentDays", Math.max(0, today.getDayOfMonth() - totalDays - holidayDays));
        return m;
    }
}
