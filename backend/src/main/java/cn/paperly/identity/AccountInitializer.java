package cn.paperly.identity;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.util.UUID;

@Component
public class AccountInitializer implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwords;
    public AccountInitializer(JdbcTemplate jdbc, PasswordEncoder passwords) { this.jdbc = jdbc; this.passwords = passwords; }

    @Override @Transactional public void run(ApplicationArguments args) {
        // 只初始化缺失的账号或密码，重启不覆盖管理员已修改的密码。
        jdbc.update("""
                INSERT INTO app_user(id, login_name, name, role, password_hash)
                VALUES (?, 'admin', '总管理员', 'ADMIN', ?) ON CONFLICT (login_name) DO NOTHING
                """, UUID.randomUUID(), passwords.encode("123"));
        if (!"ADMIN".equals(jdbc.queryForObject("SELECT role FROM app_user WHERE login_name = 'admin'", String.class))) {
            throw new IllegalStateException("admin 登录名已被非管理员占用，请先修正数据库账号");
        }
        jdbc.update("UPDATE app_user SET password_hash = ? WHERE password_hash IS NULL AND role IN ('STUDENT', 'TEACHER')",
                passwords.encode("123456"));
        jdbc.update("UPDATE app_user SET password_hash = ? WHERE login_name = 'admin' AND password_hash IS NULL", passwords.encode("123"));
    }
}
