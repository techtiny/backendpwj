package com.pwj.tracker.controller;

import com.pwj.tracker.dto.ApiResponse;
import com.pwj.tracker.model.AppUser;
import com.pwj.tracker.model.ProjectBudgetLine;
import com.pwj.tracker.repository.ProjectBudgetLineRepository;
import com.pwj.tracker.repository.ProjectRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Operations → Budget for one project (planned vs actual Material / Labour / Sub-contract
 * rates per BOQ line). Budget figures are confidential, so unlike the other project
 * endpoints the caller is identified by their session token and must hold one of
 * {@link AppUser#BUDGET_ROLES}.
 * GET returns all rows; PUT saves the whole sheet: rows with a known id are updated,
 * rows without one are created, rows missing from the request are deleted.
 */
@RestController
@RequestMapping("/api/v1/projects/{projectId}/budget")
@RequiredArgsConstructor
public class ProjectBudgetController {

    private final ProjectRepository projectRepository;
    private final ProjectBudgetLineRepository lineRepository;
    private final BudgetAccess access;

    @GetMapping
    @Transactional(readOnly = true)
    public ApiResponse<List<ProjectBudgetLine>> get(@PathVariable Long projectId,
                                                    @RequestHeader(value = "X-Session-Token", required = false) String token) {
        access.require(token);
        requireProject(projectId);
        return ApiResponse.ok("Budget fetched", lineRepository.findByProjectIdOrderBySortOrderAscIdAsc(projectId));
    }

    @PutMapping
    @Transactional
    public ApiResponse<List<ProjectBudgetLine>> save(@PathVariable Long projectId,
                                                     @RequestHeader(value = "X-Session-Token", required = false) String token,
                                                     @RequestBody List<ProjectBudgetLine> incoming) {
        AppUser user = access.require(token);
        requireProject(projectId);
        String by = BudgetAccess.displayName(user);

        Map<Long, ProjectBudgetLine> existing = lineRepository.findByProjectIdOrderBySortOrderAscIdAsc(projectId)
                .stream().collect(Collectors.toMap(ProjectBudgetLine::getId, Function.identity()));

        List<ProjectBudgetLine> rows = incoming != null ? incoming : List.of();
        Set<Long> kept = new HashSet<>();
        List<ProjectBudgetLine> toSave = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            ProjectBudgetLine in = rows.get(i);
            // Only reuse an id that already belongs to this project — never overwrite another project's row.
            ProjectBudgetLine row = in.getId() != null ? existing.get(in.getId()) : null;
            if (row == null) row = new ProjectBudgetLine();
            else kept.add(row.getId());
            boolean changed = row.getId() == null || differs(row, in);
            row.setProjectId(projectId);
            row.setBoqNo(blankToNull(in.getBoqNo()));
            row.setDescription(blankToNull(in.getDescription()));
            row.setUnit(blankToNull(in.getUnit()));
            row.setQty(in.getQty());
            row.setPlannedMaterialRate(in.getPlannedMaterialRate());
            row.setPlannedLabourRate(in.getPlannedLabourRate());
            row.setPlannedSubconRate(in.getPlannedSubconRate());
            row.setActualMaterialRate(in.getActualMaterialRate());
            row.setActualLabourRate(in.getActualLabourRate());
            row.setActualSubconRate(in.getActualSubconRate());
            row.setSortOrder(i);
            if (changed) row.setUpdatedBy(by);
            toSave.add(row);
        }
        existing.keySet().stream().filter(id -> !kept.contains(id)).forEach(lineRepository::deleteById);
        lineRepository.saveAll(toSave);

        return ApiResponse.ok("Budget saved", lineRepository.findByProjectIdOrderBySortOrderAscIdAsc(projectId));
    }

    private void requireProject(Long projectId) {
        if (!projectRepository.existsById(projectId)) throw new RuntimeException("Project not found: " + projectId);
    }

    private static boolean differs(ProjectBudgetLine a, ProjectBudgetLine b) {
        return !Objects.equals(a.getBoqNo(), blankToNull(b.getBoqNo()))
                || !Objects.equals(a.getDescription(), blankToNull(b.getDescription()))
                || !Objects.equals(a.getUnit(), blankToNull(b.getUnit()))
                || numDiff(a.getQty(), b.getQty())
                || numDiff(a.getPlannedMaterialRate(), b.getPlannedMaterialRate())
                || numDiff(a.getPlannedLabourRate(), b.getPlannedLabourRate())
                || numDiff(a.getPlannedSubconRate(), b.getPlannedSubconRate())
                || numDiff(a.getActualMaterialRate(), b.getActualMaterialRate())
                || numDiff(a.getActualLabourRate(), b.getActualLabourRate())
                || numDiff(a.getActualSubconRate(), b.getActualSubconRate());
    }

    private static boolean numDiff(java.math.BigDecimal x, java.math.BigDecimal y) {
        if (x == null || y == null) return x != y;
        return x.compareTo(y) != 0;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
