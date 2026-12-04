package com.pwj.tracker.controller;

import com.pwj.tracker.dto.ApiResponse;
import com.pwj.tracker.model.DlrEntry;
import com.pwj.tracker.model.DlrHeader;
import com.pwj.tracker.repository.DlrEntryRepository;
import com.pwj.tracker.repository.DlrHeaderRepository;
import com.pwj.tracker.repository.ProjectRepository;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Operations → DLR (Daily Labour Report) for one project.
 * GET returns the header and every entry. PUT applies a batch — the changed / new entries
 * and the ids to delete — rather than replacing the whole report, so engineers updating
 * the same project at the same time don't wipe out each other's rows.
 */
@RestController
@RequestMapping("/api/v1/projects/{projectId}/dlr")
@RequiredArgsConstructor
public class DlrController {

    private final ProjectRepository projectRepository;
    private final DlrEntryRepository entryRepository;
    private final DlrHeaderRepository headerRepository;

    @Data
    public static class DlrDto {
        private DlrHeader header;
        private List<DlrEntry> entries;
    }

    @Data
    public static class DlrBatch {
        private DlrHeader header;
        private List<DlrEntry> upserts;
        private List<Long> deletes;
    }

    @GetMapping
    @Transactional(readOnly = true)
    public ApiResponse<DlrDto> get(@PathVariable Long projectId) {
        requireProject(projectId);
        return ApiResponse.ok("DLR fetched", load(projectId));
    }

    @PutMapping
    @Transactional
    public ApiResponse<DlrDto> save(@PathVariable Long projectId,
                                    @RequestHeader(value = "X-User-Name", required = false) String userName,
                                    @RequestBody DlrBatch batch) {
        requireProject(projectId);
        String by = userName == null || userName.isBlank() ? null : userName.trim();

        if (batch.getHeader() != null) {
            DlrHeader h = headerRepository.findByProjectId(projectId)
                    .orElseGet(() -> DlrHeader.builder().projectId(projectId).build());
            h.setArchitectContact(blankToNull(batch.getHeader().getArchitectContact()));
            h.setProjectEngineer(blankToNull(batch.getHeader().getProjectEngineer()));
            headerRepository.save(h);
        }

        Map<Long, DlrEntry> existing = entryRepository.findByProjectIdOrderByWorkDateAscIdAsc(projectId)
                .stream().collect(Collectors.toMap(DlrEntry::getId, Function.identity()));

        // Only ids that belong to this project can be deleted or updated.
        if (batch.getDeletes() != null)
            batch.getDeletes().stream().filter(existing::containsKey).forEach(entryRepository::deleteById);

        List<DlrEntry> toSave = new ArrayList<>();
        for (DlrEntry in : batch.getUpserts() != null ? batch.getUpserts() : List.<DlrEntry>of()) {
            if (in.getWorkDate() == null) throw new RuntimeException("Every DLR row needs a date");
            DlrEntry row;
            if (in.getId() != null) {
                row = existing.get(in.getId());
                if (row == null) continue; // deleted meanwhile by someone else, or not this project's row
            } else {
                row = new DlrEntry();
                row.setProjectId(projectId);
                row.setCreatedBy(by);
            }
            row.setWorkDate(in.getWorkDate());
            row.setActivity(blankToNull(in.getActivity()));
            row.setGypsumFitter(count(in.getGypsumFitter()));
            row.setGypsumHelper(count(in.getGypsumHelper()));
            row.setCarpenter(count(in.getCarpenter()));
            row.setCarpenterHelper(count(in.getCarpenterHelper()));
            row.setElectricianSkilled(count(in.getElectricianSkilled()));
            row.setElectricianUnskilled(count(in.getElectricianUnskilled()));
            row.setPainter(count(in.getPainter()));
            row.setOthers(count(in.getOthers()));
            row.setHelperMc(count(in.getHelperMc()));
            row.setHelperFc(count(in.getHelperFc()));
            row.setUpdatedBy(by);
            toSave.add(row);
        }
        entryRepository.saveAll(toSave);

        return ApiResponse.ok("DLR saved", load(projectId));
    }

    private DlrDto load(Long projectId) {
        DlrDto dto = new DlrDto();
        dto.setHeader(headerRepository.findByProjectId(projectId).orElse(null));
        dto.setEntries(entryRepository.findByProjectIdOrderByWorkDateAscIdAsc(projectId));
        return dto;
    }

    private void requireProject(Long projectId) {
        if (!projectRepository.existsById(projectId)) throw new RuntimeException("Project not found: " + projectId);
    }

    private static Integer count(Integer n) {
        if (n == null) return null;
        if (n < 0) throw new RuntimeException("Labour counts can't be negative");
        return n;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
