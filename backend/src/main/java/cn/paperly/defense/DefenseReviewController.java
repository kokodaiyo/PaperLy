package cn.paperly.defense;

import cn.paperly.identity.CurrentUser;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

import static cn.paperly.defense.DefenseDtos.*;

@RestController
class DefenseReviewController {
    private static final String ROUNDS = "/api/v1/defense-teacher/rounds/{roundId}";

    private final CurrentUser current;
    private final DefenseReviews reviews;

    DefenseReviewController(CurrentUser current, DefenseReviews reviews) {
        this.current = current;
        this.reviews = reviews;
    }

    @GetMapping(ROUNDS)
    public TeacherRound detail(@PathVariable UUID roundId) { return reviews.detail(teacher(), roundId); }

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
