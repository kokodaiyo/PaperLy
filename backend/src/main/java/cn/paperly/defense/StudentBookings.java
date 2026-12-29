package cn.paperly.defense;

import cn.paperly.identity.CurrentUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

import static cn.paperly.defense.DefenseDtos.*;
import static cn.paperly.defense.DefenseQueries.conflict;

@Service
public class StudentBookings {
    private final CurrentUser current;
    private final DefenseQueries queries;
    private final DefenseSchedule schedule;
    private final BookingRateLimit limiter;

    StudentBookings(CurrentUser current, DefenseQueries queries, DefenseSchedule schedule, BookingRateLimit limiter) {
        this.current = current;
        this.queries = queries;
        this.schedule = schedule;
        this.limiter = limiter;
    }

    private UUID bookingStudent() {
        var student = current.requireRole("STUDENT").id();
        limiter.check(student);
        return student;
    }

    StudentAssignment book(UUID session, String key) {
        return schedule.book(bookingStudent(), session, key);
    }

    void cancel(UUID assignment) {
        schedule.cancelBooking(current.requireRole("STUDENT").id(), assignment);
    }

    public record Preview(UUID session, String group, Instant start, Instant end, String location, UUID assignment) {}

    // Lock before comparing the details the student actually saw. Keep the lock through the write.
    @Transactional
    public void confirm(Preview preview, UUID action) {
        var student = preview.assignment() == null ? bookingStudent() : current.requireRole("STUDENT").id();
        schedule.lockSessions(preview.session());
        var s = queries.session(preview.session());
        var actual = new Preview(s.id(), s.groupName(), s.startsAt(), s.endsAt(), s.location(), preview.assignment());
        if (!actual.equals(preview)) {
            throw conflict("SESSION_CHANGED", "场次信息已变更，请重新查询并确认");
        }
        if (preview.assignment() == null) schedule.book(student, s.id(), action.toString());
        else schedule.cancelBooking(student, preview.assignment());
    }
}
