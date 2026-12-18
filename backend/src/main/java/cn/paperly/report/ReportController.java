package cn.paperly.report;

import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;
import static cn.paperly.report.ReportDtos.*;

@RestController
@RequestMapping("/api/v1/me")
public class ReportController {
    private final ReportService reports;
    public ReportController(ReportService reports) { this.reports = reports; }

    @PostMapping("/opening-report/draft") public Draft create() { return reports.create(); }
    @GetMapping("/opening-report/draft") public Draft get() { return reports.get(); }
    @PatchMapping("/opening-report/draft/basic-info")
    public Draft basicInfo(@Valid @RequestBody BasicInfoRequest request) { return reports.saveBasicInfo(request); }
    @PutMapping("/opening-report/draft/plan")
    public Draft plan(@Valid @RequestBody PlanRequest request) { return reports.savePlans(request); }
}
