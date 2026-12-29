package cn.paperly.assistant;

import cn.paperly.common.ApiException;
import cn.paperly.defense.StudentBookings;
import cn.paperly.identity.CurrentUser;
import cn.paperly.identity.UserPrincipal;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

import static cn.paperly.assistant.Conversation.*;

@Service
class AssistantStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final CurrentUser current;
    private final StudentBookings bookings;

    AssistantStore(JdbcTemplate jdbc, ObjectMapper json, CurrentUser current, StudentBookings bookings) {
        this.jdbc = jdbc;
        this.json = json;
        this.current = current;
        this.bookings = bookings;
    }

    private record Chat(String context, UUID running, boolean stale) {}

    private Chat lock(UUID id, UserPrincipal user) {
        return jdbc.query("""
                SELECT context, running, touched < clock_timestamp() - interval '90 seconds'
                FROM assistant_chat WHERE id=? AND owner_id=? AND auth_version=? AND role=? FOR UPDATE
                """, (rs, n) -> new Chat(rs.getString(1), rs.getObject(2, UUID.class), rs.getBoolean(3)),
                id, user.id(), user.authVersion(), user.role()).stream().findFirst().orElseThrow(AssistantStore::missing);
    }

    @Transactional
    public Conversation start(UUID chat, UUID request, String text) {
        var user = current.get();
        jdbc.update("""
                INSERT INTO assistant_chat(id,owner_id,auth_version,role) VALUES (?,?,?,?)
                ON CONFLICT DO NOTHING
                """, chat, user.id(), user.authVersion(), user.role());
        var row = lock(chat, user);
        if (row.running() != null && !row.stale()) throw conflict("CHAT_BUSY", "上一条消息仍在处理中");
        if (row.running() != null) fail(chat, row.running());
        String fingerprint = fingerprint(text);
        int added = jdbc.update("""
                INSERT INTO assistant_turn(chat_id,request_id,fingerprint,state) VALUES (?,?,?,'RUNNING')
                ON CONFLICT DO NOTHING
                """, chat, request, fingerprint);
        if (added == 0) {
            var old = jdbc.queryForObject("SELECT fingerprint FROM assistant_turn WHERE chat_id=? AND request_id=?",
                    String.class, chat, request);
            if (!fingerprint.equals(old)) throw conflict("REQUEST_REUSED", "请求编号已用于其他消息");
            throw conflict("MESSAGE_DUPLICATE", "此消息已受理，不会重复操作。请重新查询当前状态");
        }
        jdbc.update("UPDATE assistant_chat SET running=?,touched=clock_timestamp() WHERE id=?", request, chat);
        return new Conversation(chat, read(row.context(), Context.class));
    }

    // A model call may take seconds. Do not trust a principal revoked while waiting for it.
    void checkPrincipal() {
        var user = current.get();
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM app_user WHERE id=? AND role=? AND auth_version=? AND enabled)
                """, Boolean.class, user.id(), user.role(), user.authVersion())))
            throw new ApiException(HttpStatus.UNAUTHORIZED, "SESSION_EXPIRED", "登录已失效，请重新登录");
    }

    @Transactional
    public void finish(UUID chat, UUID request, Context context, String tool, Action action, StudentBookings.Preview preview) {
        if (!request.equals(lock(chat, current.get()).running())) throw conflict("CHAT_STALE", "消息已过期，请重试");
        jdbc.update("UPDATE assistant_turn SET state='DISMISSED' WHERE chat_id=? AND state='PENDING'", chat);
        jdbc.update("""
                UPDATE assistant_turn SET tool=?,state=?,action_id=?,preview=?::jsonb,
                  expires_at=clock_timestamp()+interval '5 minutes' WHERE chat_id=? AND request_id=?
                """, tool, action == null ? "ANSWERED" : "PENDING", action == null ? null : action.id(),
                preview == null ? null : write(preview), chat, request);
        jdbc.update("UPDATE assistant_chat SET running=NULL,context=?::jsonb,touched=clock_timestamp() WHERE id=?",
                write(context), chat);
    }

    @Transactional
    public void fail(UUID chat, UUID request) {
        jdbc.update("UPDATE assistant_chat SET running=NULL WHERE id=? AND running=?", chat, request);
        jdbc.update("UPDATE assistant_turn SET state='FAILED' WHERE chat_id=? AND request_id=? AND state='RUNNING'", chat, request);
    }

    @Transactional
    public Reply decide(UUID chat, UUID action, boolean confirm) {
        var row = lock(chat, current.requireRole("STUDENT"));
        record Pending(String state, String preview, boolean valid) {}
        var pending = jdbc.query("""
                SELECT state,preview,expires_at>clock_timestamp() FROM assistant_turn
                WHERE chat_id=? AND action_id=? FOR UPDATE
                """, (rs, n) -> new Pending(rs.getString(1), rs.getString(2), rs.getBoolean(3)), chat, action)
                .stream().findFirst().orElseThrow(AssistantStore::missing);
        if ("DONE".equals(pending.state())) return Reply.note("该操作已办理过，请查看当前答辩安排。", "#/defense");
        if (!"PENDING".equals(pending.state()) || !pending.valid() || row.running() != null)
            throw conflict("ACTION_STALE", "确认已失效，请重新查询");
        var preview = read(pending.preview(), StudentBookings.Preview.class);
        if (confirm) bookings.confirm(preview, action);
        jdbc.update("UPDATE assistant_turn SET state=? WHERE action_id=?", confirm ? "DONE" : "DISMISSED", action);
        return Reply.note(!confirm ? "已放弃本次操作。" :
                preview.assignment() == null ? "预约成功。" : "预约已取消，名额已释放。", "#/defense");
    }

    @Scheduled(fixedDelay = 3600000, initialDelay = 60000)
    void clean() {
        jdbc.update("DELETE FROM assistant_chat WHERE touched < clock_timestamp() - interval '24 hours'");
    }

    private static ApiException missing() {
        return new ApiException(HttpStatus.NOT_FOUND, "CHAT_NOT_FOUND", "会话或操作不存在，请新建对话");
    }

    private static ApiException conflict(String code, String message) {
        return new ApiException(HttpStatus.CONFLICT, code, message);
    }

    private static String fingerprint(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private String write(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException("无法保存会话"); }
    }

    private <T> T read(String value, Class<T> type) {
        try { return json.readValue(value, type); }
        catch (JsonProcessingException e) { throw new IllegalStateException("无法读取会话"); }
    }
}
