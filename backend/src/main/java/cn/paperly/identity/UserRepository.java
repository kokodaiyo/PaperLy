package cn.paperly.identity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.UUID;
import static cn.paperly.identity.AccountDtos.*;

@Repository
public class UserRepository {
    public static final String SELECT_USERS = """
            SELECT u.id, u.login_name, u.name, u.role, u.enabled, p.college, p.major, p.class_name,
                   p.advisor_id, a.name AS supervisor
            FROM app_user u LEFT JOIN student_profile p ON p.user_id = u.id
            LEFT JOIN app_user a ON a.id = p.advisor_id
            """;
    public static final RowMapper<User> USER_MAPPER = (rs, n) -> new User(rs.getObject("id", UUID.class),
            rs.getString("login_name"), rs.getString("name"), rs.getString("role"), rs.getBoolean("enabled"),
            rs.getString("college"), rs.getString("major"), rs.getString("class_name"),
            rs.getObject("advisor_id", UUID.class), rs.getString("supervisor"));
    private final JdbcTemplate jdbc;
    public UserRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    public List<User> find(UUID id) { return jdbc.query(SELECT_USERS + " WHERE u.id = ?", USER_MAPPER, id); }
}
