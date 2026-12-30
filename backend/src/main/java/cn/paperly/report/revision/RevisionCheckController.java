package cn.paperly.report.revision;

import cn.paperly.identity.CurrentUser;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/advisor/tasks/{taskId}/revision-check")
class RevisionCheckController {
    private final CurrentUser current;
    private final RevisionJobs jobs;
    RevisionCheckController(CurrentUser current, RevisionJobs jobs) { this.current=current; this.jobs=jobs; }
    @GetMapping RevisionJobs.View read(@PathVariable UUID taskId) {
        return jobs.access(taskId,current.requireRole("TEACHER").id(),false);
    }
    @PostMapping ResponseEntity<RevisionJobs.View> request(@PathVariable UUID taskId) {
        var view = jobs.access(taskId, current.requireRole("TEACHER").id(), true);
        return switch (view.status()) {
            case "QUEUED", "RUNNING" -> ResponseEntity.accepted().body(view);
            default -> ResponseEntity.ok(view);
        };
    }
}
