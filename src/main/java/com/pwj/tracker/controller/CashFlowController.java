package com.pwj.tracker.controller;

import com.pwj.tracker.dto.ApiResponse;
import com.pwj.tracker.model.AppUser;
import com.pwj.tracker.model.CashFlowEntry;
import com.pwj.tracker.model.ScheduleActivity;
import com.pwj.tracker.repository.CashFlowEntryRepository;
import com.pwj.tracker.repository.ProjectRepository;
import com.pwj.tracker.repository.ScheduleActivityRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Operations → Cash Flow for one project: planned weekly cash outflow (Material / Labour /
 * Sub-contract) per Project Planning activity. The weeks and activities come from the
 * project's schedule; only the amounts are stored here. Same access as the Budget.
 * PUT saves the whole sheet: an (activity, week) pair in the request is created or updated,
 * pairs missing from it — or sent with no amounts — are deleted.
 */
@RestController
@RequestMapping("/api/v1/projects/{projectId}/cashflow")
@RequiredArgsConstructor
public class CashFlowController {

    private final ProjectRepository projectRepository;
    private final CashFlowEntryRepository entryRepository;
    private final ScheduleActivityRepository activityRepository;
    private final BudgetAccess access;

    @GetMapping
    @Transactional(readOnly = true)
    public ApiResponse<List<CashFlowEntry>> get(@PathVariable Long projectId,
                                                @RequestHeader(value = "X-Session-Token", required = false) String token) {
        access.require(token);
        requireProject(projectId);
        return ApiResponse.ok("Cash flow fetched", entryRepository.findByProjectIdOrderByWeekStartAscIdAsc(projectId));
    }

    @PutMapping
    @Transactional
    public ApiResponse<List<CashFlowEntry>> save(@PathVariable Long projectId,
                                                 @RequestHeader(value = "X-Session-Token", required = false) String token,
                                                 @RequestBody List<CashFlowEntry> incoming) {
        AppUser user = access.require(token);
        requireProject(projectId);
        String by = BudgetAccess.displayName(user);

        // Only this project's activities can carry cash flow.
        Set<Long> activityIds = activityRepository.findByProjectIdOrderBySortOrderAscIdAsc(projectId)
                .stream().map(ScheduleActivity::getId).collect(Collectors.toSet());

        Map<String, CashFlowEntry> existing = new HashMap<>();
        for (CashFlowEntry e : entryRepository.findByProjectIdOrderByWeekStartAscIdAsc(projectId))
            existing.put(key(e.getActivityId(), e.getWeekStart()), e);

        // Last value wins if the same (activity, week) is sent twice.
        Map<String, CashFlowEntry> wanted = new LinkedHashMap<>();
        for (CashFlowEntry in : incoming != null ? incoming : List.<CashFlowEntry>of()) {
            if (in.getActivityId() == null || in.getWeekStart() == null) continue;
            if (!activityIds.contains(in.getActivityId()))
                throw new RuntimeException("Activity " + in.getActivityId() + " is not in this project's schedule — reload and try again");
            if (isEmpty(in.getMaterial()) && isEmpty(in.getLabour()) && isEmpty(in.getSubcon())) continue;
            LocalDate monday = in.getWeekStart().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            wanted.put(key(in.getActivityId(), monday), in);
        }

        List<CashFlowEntry> toSave = new ArrayList<>();
        for (Map.Entry<String, CashFlowEntry> w : wanted.entrySet()) {
            CashFlowEntry in = w.getValue();
            CashFlowEntry row = existing.remove(w.getKey());
            boolean changed = row == null || numDiff(row.getMaterial(), in.getMaterial())
                    || numDiff(row.getLabour(), in.getLabour()) || numDiff(row.getSubcon(), in.getSubcon());
            if (row == null) row = new CashFlowEntry();
            row.setProjectId(projectId);
            row.setActivityId(in.getActivityId());
            row.setWeekStart(in.getWeekStart().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)));
            row.setMaterial(in.getMaterial());
            row.setLabour(in.getLabour());
            row.setSubcon(in.getSubcon());
            if (changed) row.setUpdatedBy(by);
            toSave.add(row);
        }
        entryRepository.deleteAll(existing.values());
        entryRepository.flush();
        entryRepository.saveAll(toSave);

        return ApiResponse.ok("Cash flow saved", entryRepository.findByProjectIdOrderByWeekStartAscIdAsc(projectId));
    }

    private void requireProject(Long projectId) {
        if (!projectRepository.existsById(projectId)) throw new RuntimeException("Project not found: " + projectId);
    }

    private static String key(Long activityId, LocalDate week) { return activityId + "|" + week; }

    private static boolean isEmpty(BigDecimal n) { return n == null || n.signum() == 0; }

    private static boolean numDiff(BigDecimal x, BigDecimal y) {
        if (x == null || y == null) return x != y;
        return x.compareTo(y) != 0;
    }
}
