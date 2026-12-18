package cn.paperly.identity;

import java.io.Serializable;
import java.security.Principal;
import java.util.UUID;

/** 会话中不保存密码或密码哈希。 */
public record UserPrincipal(UUID id, String loginName, String name, String role, long authVersion)
        implements Principal, Serializable {
    private static final long serialVersionUID = 1L;
    @Override public String getName() { return loginName; }
}
