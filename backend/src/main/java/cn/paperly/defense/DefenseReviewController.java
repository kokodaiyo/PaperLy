package cn.paperly.defense;

import cn.paperly.identity.CurrentUser;
import cn.paperly.summary.SummaryJobs;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

import static cn.paperly.defense.DefenseDtos.*;

@RestController
class DefenseReviewController {
    private static final String ROUNDS = "/api/v1/defense-teacher/rounds/{roundId}";

    private final CurrentUser current;
    private final DefenseReviews reviews;
    private final SummaryJobs summaries;

    DefenseReviewController(CurrentUser current, DefenseReviews reviews, SummaryJobs summaries) {
        this.current = current;
        this.reviews = reviews;
        this.summaries = summaries;
    }

    @GetMapping(ROUNDS)
    public TeacherRound detail(@PathVariable UUID roundId) { return reviews.detail(teacher(), roundId); }

    @GetMapping(ROUNDS + "/report-summary")
    public ResponseEntity<SummaryJobs.View> summary(@PathVariable UUID roundId) {
        UUID teacher = teacher();
        var view = summaries.read(reviews.summaryVersion(teacher, roundId), roundId, teacher);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(view);
    }

    @PostMapping(ROUNDS + "/report-summary")
    public ResponseEntity<SummaryJobs.View> generateSummary(@PathVariable UUID roundId) {
        UUID teacher = teacher();
        var view = summaries.request(reviews.summaryVersion(teacher, roundId), roundId, teacher);
        var response = switch (view.status()) {
            case "QUEUED", "RUNNING" -> ResponseEntity.accepted();
            default -> ResponseEntity.ok();
        };
        return response.cacheControl(CacheControl.noStore()).body(view);
    }

    @PutMapping(ROUNDS + "/my-score")
    public Score save(@PathVariable UUID roundId, @Valid @RequestBody ScoreInput input) {
        return reviews.score(teacher(), roundId, input, false);
    }

    @PostMapping(ROUNDS + "/my-score/submit")
    public Score submit(@PathVariable UUID roundId, @Valid @RequestBody ScoreInput input) {
        return reviews.score(teacher(), roundId, input, true);
    }

    @PostMapping(ROUNDS + "/scores/{scoreId}/return")
    public TeacherRound returnScore(@PathVariable UUID roundId, @PathVariable UUID scoreId,
                                   @Valid @RequestBody ReasonInput input) {
        return reviews.returnScore(teacher(), roundId, scoreId, input);
    }

    @PostMapping(ROUNDS + "/publish")
    public TeacherRound publish(@PathVariable UUID roundId, @Valid @RequestBody PublishInput input) {
        return reviews.publish(teacher(), roundId, input);
    }

    @PostMapping("/api/v1/admin/defense-rounds/{roundId}/correction")
    public Round correct(@PathVariable UUID roundId, @Valid @RequestBody ReasonInput input) {
        return reviews.correct(current.requireRole("ADMIN").id(), roundId, input);
    }

    private UUID teacher() { return current.requireRole("TEACHER").id(); }
}
