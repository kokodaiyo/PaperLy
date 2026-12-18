package cn.paperly.identity;

import cn.paperly.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

@Component
public class CurrentUser {
    public UserPrincipal get() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof UserPrincipal user)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "请先登录");
        }
        return user;
    }

    public UserPrincipal requireRole(String role) {
        var user = get();
        if (!role.equals(user.role())) throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "没有此操作权限");
        return user;
    }
}
