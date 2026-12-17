package com.jar.flowcapture.web;

import com.jar.flowcapture.autonomous.AutonomousRunner;
import com.jar.flowcapture.codegen.TargetArea;
import com.jar.flowcapture.plan.FigmaClient;
import com.jar.flowcapture.plan.PrdDocument;
import com.jar.flowcapture.plan.PrdReader;
import com.jar.flowcapture.plan.ScreenshotReader;
import com.jar.flowcapture.plan.TestPlan;
import com.jar.flowcapture.plan.TestPlanService;
import lombok.Data;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Test plans: PRD and Figma in, reviewed cases out, and the button that automates them.
 */
@RestController
@RequestMapping("/api/plans")
public class TestPlanController {

    private final TestPlanService plans;
    private final PrdReader prdReader;
    private final ScreenshotReader screenshotReader;
    private final FigmaClient figma;

    public TestPlanController(TestPlanService plans, PrdReader prdReader, ScreenshotReader screenshotReader, FigmaClient figma) {
        this.plans = plans;
        this.prdReader = prdReader;
        this.screenshotReader = screenshotReader;
        this.figma = figma;
    }

    /** What the form needs to know before anything is submitted. */
    @GetMapping("/setup")
    public Map<String, Object> setup() {
        return Map.of("figmaConfigured", figma.isConfigured(), "modelConfigured", plans.canDraft());
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return plans.all().stream().map(p -> Map.<String, Object>of(
                "id", p.getId(),
                "title", p.getTitle() == null ? "" : p.getTitle(),
                "status", p.getStatus().name(),
                "statusMessage", p.getStatusMessage() == null ? "" : p.getStatusMessage(),
                "createdAt", p.getCreatedAt(),
                "cases", p.getCases().size(),
                "requirements", p.getRequirements().size(),
                "results", p.getCases().stream().collect(java.util.stream.Collectors.groupingBy(
                        c -> c.getStatus().name(), java.util.stream.Collectors.counting())))).toList();
    }

    @PostMapping(consumes = "multipart/form-data")
    public TestPlan create(@RequestParam(value = "prdFile", required = false) MultipartFile prdFile,
                           @RequestParam(value = "prdText", required = false) String prdText,
                           @RequestParam(value = "techFiles", required = false) List<MultipartFile> techFiles,
                           @RequestParam(value = "techText", required = false) String techText,
                           @RequestParam(value = "figmaUrl", required = false) String figmaUrl,
                           @RequestParam(value = "screenshots", required = false) List<MultipartFile> screenshots,
                           @RequestParam(value = "title", required = false) String title,
                           @RequestParam(value = "entryPath", required = false) String entryPath) throws IOException {
        PrdDocument prd;
        if (prdFile != null && !prdFile.isEmpty()) {
            String name = prdFile.getOriginalFilename() == null ? "PRD.pdf" : prdFile.getOriginalFilename();
            if (!name.toLowerCase().endsWith(".pdf")) {
                throw new IllegalArgumentException("Upload the PRD as a PDF. From Confluence: ••• > Export > PDF; "
                        + "from Google Docs: File > Download > PDF.");
            }
            prd = prdReader.readPdf(name, prdFile.getBytes());
        } else if (prdText != null && !prdText.isBlank()) {
            prd = prdReader.readText("Pasted PRD", prdText);
        } else {
            throw new IllegalArgumentException("Upload the PRD as a PDF, or paste its text.");
        }
        List<PrdDocument> techDocs = new ArrayList<>();
        for (MultipartFile file : given(techFiles)) techDocs.add(readTechDoc(file));
        if (techText != null && !techText.isBlank()) techDocs.add(prdReader.readText("Pasted tech notes", techText));
        List<ScreenshotReader.Upload> pictures = new ArrayList<>();
        for (MultipartFile file : given(screenshots)) {
            pictures.add(new ScreenshotReader.Upload(nameOf(file, "Screenshot"), file.getBytes()));
        }
        return plans.create(title, entryPath, prd, techDocs, figmaUrl, screenshotReader.read(pictures));
    }

    private PrdDocument readTechDoc(MultipartFile file) throws IOException {
        String name = nameOf(file, "Tech doc");
        String lower = name.toLowerCase();
        if (lower.endsWith(".pdf")) return prdReader.readPdf(name, file.getBytes());
        if (lower.endsWith(".md") || lower.endsWith(".txt")) {
            return prdReader.readText(name, new String(file.getBytes(), java.nio.charset.StandardCharsets.UTF_8));
        }
        throw new IllegalArgumentException(name + ": upload technical documentation as PDF, .md or .txt. From Confluence: "
                + "••• > Export > PDF; from Google Docs: File > Download > PDF.");
    }

    /** A file box left empty still arrives, as one empty file. */
    private static List<MultipartFile> given(List<MultipartFile> files) {
        return files == null ? List.of() : files.stream().filter(f -> !f.isEmpty()).toList();
    }

    private static String nameOf(MultipartFile file, String otherwise) {
        String name = file.getOriginalFilename();
        return name == null || name.isBlank() ? otherwise : name;
    }

    @GetMapping("/{id}")
    public TestPlan get(@PathVariable String id) {
        return plans.get(id);
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        return Map.of("deleted", plans.delete(id));
    }

    /** Adds a case when it has no id, replaces the one with its id otherwise. */
    @PutMapping("/{id}/cases")
    public TestPlan.PlanCase saveCase(@PathVariable String id, @RequestBody TestPlan.PlanCase planCase) {
        return plans.saveCase(id, planCase);
    }

    /** QA sets a case's result by hand: {"status": "PASS" | "SOFT_FAIL" | "FAIL" | "BLOCKED" | "SKIPPED" | null, "note": "..."}. */
    @PutMapping("/{id}/cases/{caseId}/result")
    public TestPlan.PlanCase setResult(@PathVariable String id, @PathVariable String caseId,
                                       @RequestBody ResultRequest request) {
        return plans.setResult(id, caseId, request.getStatus(), request.getNote());
    }

    /** {"instruction": "The Buy Gold button is now called Save Instantly", "caseIds": [] = all} */
    @PostMapping("/{id}/revise")
    public TestPlan revise(@PathVariable String id, @RequestBody ReviseRequest request) {
        return plans.revise(id, request.getInstruction(), request.getCaseIds());
    }

    /** {"caseIds": [] = every proposed change} */
    @PostMapping("/{id}/revise/apply")
    public TestPlan applyRevision(@PathVariable String id, @RequestBody(required = false) ReviseRequest request) {
        return plans.applyRevision(id, request == null ? null : request.getCaseIds());
    }

    @DeleteMapping("/{id}/revise")
    public TestPlan discardRevision(@PathVariable String id) {
        return plans.discardRevision(id);
    }

    /** {"caseIds": ["C1"], "flags": [{"name": "...", "enabled": true, "variant": null, "payload": null}]} */
    @PostMapping("/{id}/flags")
    public TestPlan setFlags(@PathVariable String id, @RequestBody FlagsRequest request) {
        return plans.setFlags(id, request.getCaseIds(), request.getFlags());
    }

    /** The experiments this plan's cases may touch: [{"name", "purpose", "context", "changeable": ["path"]}] */
    @PutMapping("/{id}/experiments")
    public TestPlan setExperiments(@PathVariable String id, @RequestBody List<TestPlan.Experiment> experiments) {
        return plans.setExperiments(id, experiments);
    }

    /** Proposes flags for the automated cases; applied like any other proposed change. */
    @PostMapping("/{id}/flags/suggest")
    public TestPlan suggestFlags(@PathVariable String id) {
        return plans.suggestFlags(id);
    }

    @Data
    public static class FlagsRequest {
        private List<String> caseIds;
        private List<com.jar.flowcapture.unleash.FlagSetting> flags;
    }

    @Data
    public static class ReviseRequest {
        private String instruction;
        private List<String> caseIds;
    }

    @Data
    public static class ResultRequest {
        private TestPlan.CaseStatus status;
        private String note;
    }

    @DeleteMapping("/{id}/cases/{caseId}")
    public Map<String, Object> deleteCase(@PathVariable String id, @PathVariable String caseId) {
        plans.deleteCase(id, caseId);
        return Map.of("deleted", true);
    }

    /** Automates the named cases, or every AUTOMATE case when the list is empty. */
    @PostMapping("/{id}/automate")
    public Map<String, Object> automate(@PathVariable String id, @RequestBody(required = false) AutomateRequest request) {
        AutomateRequest r = request == null ? new AutomateRequest() : request;
        AutonomousRunner.Settings settings = new AutonomousRunner.Settings();
        if (r.getStepBudget() != null && r.getStepBudget() > 0) settings.setStepBudget(r.getStepBudget());
        settings.setStopOnLowConfidence(Boolean.TRUE.equals(r.getStopOnLowConfidence()));
        settings.setCheaperFirst(Boolean.TRUE.equals(r.getCheaperFirst()));
        List<String> started = plans.automate(id, r.getCaseIds(), r.getTargetArea(), settings);
        return Map.of("started", true, "caseIds", started);
    }

    @Data
    public static class AutomateRequest {
        private List<String> caseIds;
        private TargetArea targetArea;
        private Integer stepBudget;
        private Boolean stopOnLowConfidence;
        private Boolean cheaperFirst;
    }
}
