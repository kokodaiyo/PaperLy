package cn.paperly.identity;

import java.util.UUID;

/** 后续认证模块实现此接口，从已验证的登录会话取得学生编号。 */
public interface CurrentStudent {
    UUID id();
}
