package cn.paperly.identity;

import org.springframework.stereotype.Component;
import java.util.UUID;

@Component
class AuthenticatedStudent implements CurrentStudent {
    private final CurrentUser currentUser;
    AuthenticatedStudent(CurrentUser currentUser) { this.currentUser = currentUser; }
    @Override public UUID id() { return currentUser.requireRole("STUDENT").id(); }
}
