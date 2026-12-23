package cn.paperly.defense;

import cn.paperly.common.ApiException;
import cn.paperly.identity.CurrentUser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import static cn.paperly.defense.DefenseDtos.*;

@RestController
class DefenseController {
    private static final Pattern BOOKING_KEY = Pattern.compile("[A-Za-z0-9_-]{16,64}");
    private final CurrentUser current;
    private final DefenseQueries queries;
    private final DefenseSchedule schedule;
    private final BookingRateLimit limiter;
    private final ObjectMapper json;

    DefenseController(CurrentUser current, DefenseQueries queries, DefenseSchedule schedule, BookingRateLimit limiter,
                      ObjectMapper json) {
        this.current = current;
        this.queries = queries;
        this.schedule = schedule;
        this.limiter = limiter;
        this.json = json;
    }

    @GetMapping(value = "/api/v1/me/defense-management", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<byte[]> management() {
        var management = queries.management(current.requireRole("STUDENT").id());
        try {
            byte[] body = json.writeValueAsBytes(management);
            // Nginx uses Content-Length to skip compression for small responses.
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).contentLength(body.length).body(body);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Could not serialize defense management response", error);
        }
    }

    @GetMapping("/api/v1/me/defense-rounds")
    public List<Round> rounds() { return queries.rounds(current.requireRole("STUDENT").id()); }

    @PostMapping("/api/v1/me/defense-assignments")
    @ResponseStatus(HttpStatus.CREATED)
    public StudentAssignment book(@Valid @RequestBody BookingInput input,
                                  @RequestHeader(name = "Idempotency-Key", required = false) String requestKey) {
        var student = current.requireRole("STUDENT").id();
        if (requestKey != null && !BOOKING_KEY.matcher(requestKey).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "DEFENSE_INVALID_BOOKING_KEY", "预约请求编号格式有误");
        }
        limiter.check(student);
        return schedule.book(student, input.sessionId(), requestKey);
    }

    @DeleteMapping("/api/v1/me/defense-assignments/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancel(@PathVariable UUID id) { schedule.cancelBooking(current.requireRole("STUDENT").id(), id); }

    @GetMapping("/api/v1/defense-teacher/sessions")
    public List<Session> teacherSessions() { return queries.teacherSessions(current.requireRole("TEACHER").id()); }

    @GetMapping("/api/v1/defense-teacher/sessions/{id}")
    public TeacherSession teacherSession(@PathVariable UUID id) {
        return queries.teacherSession(current.requireRole("TEACHER").id(), id);
    }

    @GetMapping("/api/v1/admin/defense-groups")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Group> groups() { admin(); return queries.groups(); }

    @PostMapping("/api/v1/admin/defense-groups")
    @ResponseStatus(HttpStatus.CREATED)
    public Group createGroup(@Valid @RequestBody GroupInput input) { return schedule.saveGroup(admin(), null, input); }

    @PutMapping("/api/v1/admin/defense-groups/{id}")
    public Group updateGroup(@PathVariable UUID id, @Valid @RequestBody GroupInput input) {
        return schedule.saveGroup(admin(), id, input);
    }

    @GetMapping("/api/v1/admin/defense-sessions")
    public List<Session> sessions() { admin(); return queries.sessions(); }

    @PostMapping("/api/v1/admin/defense-sessions")
    @ResponseStatus(HttpStatus.CREATED)
    public Session createSession(@Valid @RequestBody SessionInput input) { return schedule.saveSession(admin(), null, input); }

    @PutMapping("/api/v1/admin/defense-sessions/{id}")
    public Session updateSession(@PathVariable UUID id, @Valid @RequestBody SessionInput input) {
        return schedule.saveSession(admin(), id, input);
    }

    @GetMapping("/api/v1/admin/defense-sessions/{id}/assignments")
    public List<Assignment> assignments(@PathVariable UUID id) {
        admin();
        queries.session(id);
        return queries.assignments(id, true);
    }

    @PostMapping("/api/v1/admin/defense-assignments")
    @ResponseStatus(HttpStatus.CREATED)
    public Assignment assign(@Valid @RequestBody AssignmentInput input) { return schedule.assign(admin(), input); }

    @PutMapping("/api/v1/admin/defense-assignments/{id}")
    public Assignment move(@PathVariable UUID id, @Valid @RequestBody ChangeInput input) {
        return schedule.move(admin(), id, input);
    }

    @DeleteMapping("/api/v1/admin/defense-assignments/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancelAssignment(@PathVariable UUID id, @Valid @RequestBody CancellationInput input) {
        schedule.cancelAssignment(admin(), id, input);
    }

    @PostMapping("/api/v1/admin/defense-sessions/{id}/postpone")
    public Session postpone(@PathVariable UUID id, @Valid @RequestBody PostponeInput input) {
        return schedule.postpone(admin(), id, input);
    }

    private UUID admin() { return current.requireRole("ADMIN").id(); }
}
