package cn.paperly.identity;

import cn.paperly.common.ApiException;
import cn.paperly.notification.NotificationOutbox;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.util.UUID;
import static cn.paperly.identity.AccountDtos.*;
import static cn.paperly.identity.UserRepository.*;

@Service
public class AdminService {
    private final JdbcTemplate jdbc;
    private final CurrentUser current;
    private final PasswordEncoder passwords;
    private final UserRepository users;
    private final AccountService accounts;
    private final AccountInputValidator validator;
    private final NotificationOutbox notifications;
    public AdminService(JdbcTemplate jdbc, CurrentUser current, PasswordEncoder passwords, UserRepository users, AccountService accounts, AccountInputValidator validator, NotificationOutbox notifications) {
        this.jdbc = jdbc; this.current = current; this.passwords = passwords; this.users = users; this.accounts = accounts; this.validator = validator; this.notifications = notifications;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<User> list(String role, Boolean enabled, String query, String progress, int page, int size) {
        current.requireRole("ADMIN");
        String where = """
                 WHERE (CAST(? AS text) IS NULL OR u.role = ?) AND (CAST(? AS boolean) IS NULL OR u.enabled = ?)
                   AND position(lower(?) in lower(u.login_name || ' ' || u.name)) > 0
                   AND (CAST(? AS text) IS NULL OR EXISTS (
                       SELECT 1 FROM defense_student_progress p WHERE p.user_id = u.id AND p.status = ?))
                """;
        return page(where, page, size, role, role, enabled, enabled, query, progress, progress);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<User> advisorAssignments(String query, Boolean assigned, int page, int size) {
        current.requireRole("ADMIN");
        return page("""
                 WHERE u.role = 'STUDENT' AND position(lower(?) in lower(u.login_name || ' ' || u.name)) > 0
                   AND (CAST(? AS boolean) IS NULL OR ? = EXISTS (
                       SELECT 1 FROM student_profile p WHERE p.user_id = u.id AND p.advisor_id IS NOT NULL))
                """, page, size, query, assigned, assigned);
    }

    private Page<User> page(String where, int page, int size, Object... filters) {
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM app_user u" + where, Long.class, filters);
        var params = java.util.Arrays.copyOf(filters, filters.length + 2);
        params[filters.length] = size;
        params[filters.length + 1] = (long) page * size;
        var items = jdbc.query(SELECT_USERS + where + " ORDER BY u.created_at DESC, u.id LIMIT ? OFFSET ?", USER_MAPPER, params);
        return new Page<>(items, total, page, size);
    }

    @Transactional
    public User create(CreateUserRequest request) {
        var actor = current.requireRole("ADMIN");
        var errors = validator.errors(request);
        if (!errors.isEmpty()) throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "请检查账号资料", errors);
        UUID id = UUID.randomUUID();
        try {
            jdbc.update("INSERT INTO app_user(id, login_name, name, role, password_hash) VALUES (?, ?, ?, ?, ?)",
                    id, request.loginName().strip(), request.name().strip(), request.role(), passwords.encode("123456"));
        } catch (DuplicateKeyException e) {
            throw new ApiException(HttpStatus.CONFLICT, "LOGIN_NAME_EXISTS", "该学工号已存在");
        }
        if ("STUDENT".equals(request.role())) {
            jdbc.update("INSERT INTO student_profile(user_id, college, major, class_name) VALUES (?, ?, ?, ?)",
                    id, request.college().strip(), request.major().strip(), request.className().strip());
        }
        accounts.event(actor.id(), id, "USER_CREATED", null, null);
        return users.find(id).get(0);
    }

    @Transactional
    public User assign(UUID studentId, AdvisorRequest request) {
        var actor = current.requireRole("ADMIN");
        // 按固定顺序锁定目标账号，协调账号停用和分配操作。
        jdbc.queryForList("SELECT id FROM app_user WHERE id IN (?, ?) ORDER BY id FOR UPDATE", studentId, request.advisorId());
        var student = requireUser(studentId);
        var teacher = requireUser(request.advisorId());
        if (!"STUDENT".equals(student.role()) || !"TEACHER".equals(teacher.role())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_ADVISOR_ASSIGNMENT", "请选择学生和老师账号");
        }
        if (!teacher.enabled()) throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "TEACHER_DISABLED", "不能分配已停用的老师");
        jdbc.update("UPDATE student_profile SET advisor_id = ? WHERE user_id = ?", teacher.id(), studentId);
        accounts.event(actor.id(), studentId, "ADVISOR_ASSIGNED", student.advisorId(), teacher.id());
        notifications.reportPending(studentId);
        return users.find(studentId).get(0);
    }

    @Transactional
    public User status(UUID id, boolean enabled) {
        var actor = current.requireRole("ADMIN");
        User user = manageableUser(id);
        if (user.enabled() != enabled) {
            jdbc.update("UPDATE app_user SET enabled = ?, auth_version = auth_version + 1 WHERE id = ?", enabled, id);
            accounts.event(actor.id(), id, enabled ? "USER_ENABLED" : "USER_DISABLED", null, null);
        }
        return users.find(id).get(0);
    }

    @Transactional
    public void resetPassword(UUID id) {
        var actor = current.requireRole("ADMIN");
        manageableUser(id);
        jdbc.update("UPDATE app_user SET password_hash = ?, auth_version = auth_version + 1 WHERE id = ?", passwords.encode("123456"), id);
        accounts.event(actor.id(), id, "PASSWORD_RESET", null, null);
    }

    private User manageableUser(UUID id) {
        jdbc.queryForList("SELECT id FROM app_user WHERE id = ? FOR UPDATE", id);
        var user = requireUser(id);
        if ("ADMIN".equals(user.role())) throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "此处只能管理学生和老师账号");
        return user;
    }
    private User requireUser(UUID id) {
        var found = users.find(id);
        if (found.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "账号不存在");
        return found.get(0);
    }
}
