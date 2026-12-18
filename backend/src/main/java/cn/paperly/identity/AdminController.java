package cn.paperly.identity;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;
import static cn.paperly.identity.AccountDtos.*;

@RestController
@Validated
@RequestMapping("/api/v1/admin")
public class AdminController {
    private final AdminService admin;
    public AdminController(AdminService admin) { this.admin = admin; }
    @GetMapping("/users") public Page<User> users(
            @RequestParam(required = false) @Pattern(regexp = "STUDENT|TEACHER|ADMIN", message = "身份筛选无效") String role,
            @RequestParam(required = false) Boolean enabled,
            @RequestParam(required = false) @Pattern(regexp = "[A-Z_]{1,40}") String progress,
            @RequestParam(defaultValue = "") @Size(max = 100, message = "搜索内容最多 100 字") String q,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return admin.list(role, enabled, q, progress, page, size);
    }
    @GetMapping("/advisor-assignments")
    public Page<User> advisorAssignments(
            @RequestParam(defaultValue = "") @Size(max = 100) String q,
            @RequestParam(required = false) Boolean assigned,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return admin.advisorAssignments(q, assigned, page, size);
    }
    @PostMapping("/users") @ResponseStatus(HttpStatus.CREATED)
    public User create(@Valid @RequestBody CreateUserRequest request) { return admin.create(request); }
    @PutMapping("/students/{studentId}/advisor")
    public User assign(@PathVariable UUID studentId, @Valid @RequestBody AdvisorRequest request) { return admin.assign(studentId, request); }
    @PatchMapping("/users/{userId}/status")
    public User status(@PathVariable UUID userId, @Valid @RequestBody StatusRequest request) { return admin.status(userId, request.enabled()); }
    @PostMapping("/users/{userId}/password-reset") @ResponseStatus(HttpStatus.NO_CONTENT)
    public void reset(@PathVariable UUID userId) { admin.resetPassword(userId); }
}
