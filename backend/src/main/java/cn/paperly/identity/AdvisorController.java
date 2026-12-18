package cn.paperly.identity;

import cn.paperly.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.validation.annotation.Validated;
import jakarta.validation.constraints.*;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;
import static cn.paperly.identity.AccountDtos.*;
import static cn.paperly.identity.UserRepository.*;

@RestController
@Validated
@RequestMapping("/api/v1/advisor/students")
public class AdvisorController {
    private final JdbcTemplate jdbc;
    private final CurrentUser current;
    public AdvisorController(JdbcTemplate jdbc, CurrentUser current) { this.jdbc = jdbc; this.current = current; }
    @GetMapping public Page<User> students(@RequestParam(defaultValue = "0") @Min(0) int page,
                                          @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        var teacher = current.requireRole("TEACHER");
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM student_profile WHERE advisor_id = ?", Long.class, teacher.id());
        var items = jdbc.query(SELECT_USERS + " WHERE p.advisor_id = ? ORDER BY u.login_name, u.id LIMIT ? OFFSET ?",
                USER_MAPPER, teacher.id(), size, (long) page * size);
        return new Page<>(items, total, page, size);
    }
    @GetMapping("/{studentId}") public User student(@PathVariable UUID studentId) {
        var teacher = current.requireRole("TEACHER");
        var found = jdbc.query(SELECT_USERS + " WHERE p.advisor_id = ? AND u.id = ?", USER_MAPPER, teacher.id(), studentId);
        if (found.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "STUDENT_NOT_FOUND", "学生不存在或当前无权访问");
        return found.get(0);
    }
}
