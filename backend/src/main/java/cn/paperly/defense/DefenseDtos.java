package cn.paperly.defense;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

public final class DefenseDtos {
    static final int CAPACITY = 9;
    static final ZoneId CAMPUS_ZONE = ZoneId.of("Asia/Shanghai");

    public enum Period {
        MORNING(LocalTime.of(9, 0), LocalTime.of(12, 0)),
        AFTERNOON(LocalTime.of(14, 0), LocalTime.of(17, 0));

        private final LocalTime start;
        private final LocalTime end;

        Period(LocalTime start, LocalTime end) {
            this.start = start;
            this.end = end;
        }

        Instant startsOn(LocalDate date) { return date.atTime(start).atZone(CAMPUS_ZONE).toInstant(); }
        Instant endsOn(LocalDate date) { return date.atTime(end).atZone(CAMPUS_ZONE).toInstant(); }
    }

    public record Teacher(UUID id, String name, String loginName, boolean leader, boolean enabled) {}
    public record Group(UUID id, String name, UUID leaderId, List<Teacher> members) {}
    public record GroupInput(@NotBlank @Size(max = 100) String name, @NotNull UUID leaderId,
                             @NotEmpty List<@NotNull UUID> memberIds, @Size(max = 1000) String reason) {}
    public record SessionInput(@NotNull UUID groupId, @NotNull LocalDate date, @NotNull Period period,
                               @NotBlank @Size(max = 200) String location,
                               @NotNull Instant bookingOpensAt, @NotNull Instant bookingClosesAt,
                               @Size(max = 1000) String reason) {}
    public record Session(UUID id, UUID groupId, String groupName, Instant startsAt, Instant endsAt, String location,
                          Instant bookingOpensAt, Instant bookingClosesAt, String state, int capacity, int assignedCount,
                          UUID movedToSessionId) {}
    public record SessionSummary(UUID id, String groupName, Instant startsAt, Instant endsAt, String location) {}
    public record Assignment(UUID id, UUID studentId, String studentName, String studentNumber, int roundNumber,
                             String state, String source, Instant createdAt, String reason, UUID replacesId,
                             Instant cancelledAt, String cancellationReason, SessionSummary session, String roundState) {}
    public record StudentAssignment(UUID id, String state, int roundNumber, SessionSummary session, boolean canCancel) {}
    public record Management(Instant serverTime, String eligibility, StudentAssignment assignment, List<Session> sessions) {}
    public record Round(UUID id, int number, String state, SessionSummary session, PublishedResult result,
                        String cancellationReason) {}
    public enum Outcome { PASS, PASS_WITH_REVISION, FAIL }
    public record TeacherOpinion(UUID teacherId, String teacherName, boolean leader, String comment) {}
    public record PublishedResult(UUID id, int revision, Outcome outcome, int finalScore, String groupOpinion,
                                  String groupName, Instant publishedAt, List<TeacherOpinion> teacherOpinions) {}
    public record Score(UUID id, UUID teacherId, String state, Integer score, String comment, String returnReason,
                        Instant submittedAt) {}
    public record ScoreInput(@DecimalMin("0") @DecimalMax("100") BigDecimal score, String comment) {}
    public record ReasonInput(@NotBlank @Size(max = 1000) String reason) {}
    public record PublishInput(@NotNull Outcome outcome, String groupOpinion) {}
    public record ReviewProgress(UUID teacherId, String teacherName, boolean leader, String state, Score score) {}
    public record TeacherRound(Round round, UUID studentId, String studentName, String studentNumber,
                               UUID reportVersionId, UUID pdfFileId, Score myScore, boolean leader,
                               List<ReviewProgress> reviewers, Integer finalScorePreview, boolean canPublish) {}
    public record CorrectionEvent(String actorName, String reason, Instant occurredAt) {}
    public record RoundAudit(UUID roundId, List<PublishedResult> previousPublications, List<CorrectionEvent> corrections) {}
    public record StudentProgress(String status, StudentAssignment assignment, List<Round> rounds) {}
    public record TeacherStudent(UUID studentId, String studentName, String studentNumber, int roundNumber,
                                 UUID reportVersionId, UUID pdfFileId, UUID roundId, String roundState, String myScoreState) {}
    public record TeacherSession(Session session, List<Teacher> teachers, List<TeacherStudent> students) {}
    public record BookingInput(@NotNull UUID sessionId) {}
    public record AssignmentInput(@NotNull UUID studentId, @NotNull UUID sessionId,
                                  @NotBlank @Size(max = 1000) String reason) {}
    public record ChangeInput(@NotNull UUID sessionId, @NotBlank @Size(max = 1000) String reason, Boolean notifyStudent) {}
    public record CancellationInput(@NotBlank @Size(max = 1000) String reason, Boolean notifyStudent) {}
    public record PostponeInput(UUID targetSessionId, @Valid SessionInput schedule, @NotBlank @Size(max = 1000) String reason) {}
}
