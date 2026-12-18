package cn.paperly.report;

import cn.paperly.files.ReportFiles;
import cn.paperly.jobs.DocumentJobs;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import java.util.UUID;
import static cn.paperly.report.ReportDtos.*;

@RestController
public class PreparationController {
    private static final String BASE="/api/v1/me/opening-report";
    private final ReportPreparation reports;
    private final DocumentJobs jobs;
    private final TemplateService templates;
    public PreparationController(ReportPreparation reports,DocumentJobs jobs,TemplateService templates){this.reports=reports;this.jobs=jobs;this.templates=templates;}
    @GetMapping(BASE+"/overview") public ReportPreparation.Overview overview(){return reports.overview();}
    @GetMapping(BASE+"/versions") public ReportVersions.Page<ReportVersions.Version> versions(@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size){return reports.versions(page,size);}
    @GetMapping(BASE+"/versions/{id}") public ReportVersions.Version version(@PathVariable UUID id){return reports.version(id);}
    @PostMapping(BASE+"/draft/courses/preview") public ReportPreparation.CoursePreview preview(@RequestParam MultipartFile file)throws Exception{return reports.preview(file);}
    @PostMapping(BASE+"/draft/courses/confirm") public Draft confirm(@Valid @RequestBody ConfirmCourses request){return reports.confirm(request);}
    @PutMapping(BASE+"/draft/sections/{section}") public Draft section(@PathVariable String section,@RequestParam long expectedRevision,@RequestParam MultipartFile file)throws Exception{return reports.section(section,expectedRevision,file);}
    @PostMapping(BASE+"/draft/document-jobs") public DocumentJobs.Job generate(@Valid @RequestBody RevisionRequest request){return jobs.create(request.expectedRevision());}
    @GetMapping("/api/v1/document-jobs/{id}") public DocumentJobs.Job job(@PathVariable UUID id){return jobs.get(id);}
    @PostMapping(BASE+"/draft/submit") public ReportVersions.Version submit(@Valid @RequestBody SubmitRequest request){return reports.submit(request);}
    @PostMapping(BASE+"/versions/{id}/withdraw") public ReportVersions.Version withdraw(@PathVariable UUID id){return reports.withdraw(id);}
    @GetMapping("/api/v1/admin/report-template") public ReportFiles.FileInfo template(){return templates.get();}
    @PutMapping("/api/v1/admin/report-template") public ReportFiles.FileInfo template(@RequestParam MultipartFile file)throws Exception{return templates.replace(file);}
}
