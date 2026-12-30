package cn.paperly.assistant;

import cn.paperly.ai.StructuredJson;
import cn.paperly.common.ApiException;
import cn.paperly.identity.CurrentUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.List;
import java.util.regex.Pattern;
import java.util.UUID;
import java.util.concurrent.Semaphore;

import static cn.paperly.assistant.Conversation.Reply;

@RestController
@RequestMapping("/api/v1/assistant")
class AssistantController {
    private static final Logger log = LoggerFactory.getLogger(AssistantController.class);
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_.@+-]{6,}");
    private final AssistantModel model;
    private final AssistantStore store;
    private final CurrentUser current;
    private final AssistantTools tools;
    private final ObjectMapper json;
    private final StringRedisTemplate redis;
    private final Semaphore capacity = new Semaphore(8);
    private static final DefaultRedisScript<Long> LIMIT = new DefaultRedisScript<>("""
            local n = redis.call('INCR', KEYS[1])
            if n == 1 then redis.call('EXPIRE', KEYS[1], 60) end
            return n
            """, Long.class);

    AssistantController(AssistantModel model, AssistantStore store, CurrentUser current, AssistantTools tools,
                        ObjectMapper json, StringRedisTemplate redis) {
        this.model = model;
        this.store = store;
        this.current = current;
        this.tools = tools;
        this.json = json;
        this.redis = redis;
    }

    record Input(@NotNull UUID chatId, @NotNull UUID requestId, @NotBlank @Size(max = 500) String text) {}
    record Decision(@NotNull UUID chatId, @NotNull UUID actionId, @NotNull Boolean confirm) {}

    @PostMapping("/messages")
    Reply send(@Valid @RequestBody Input input) {
        var user = current.get();
        String path = switch (user.role()) {
            case "STUDENT" -> "#/defense";
            case "TEACHER" -> "#/advisor/tasks";
            default -> "#/admin/defense";
        };
        if (!model.ready()) return Reply.note("助手尚未启用或未配置密钥，请使用原业务页面。", path);
        try {
            Long count = redis.execute(LIMIT, List.of("paperly:assistant:" + user.id()));
            if (count == null || count > 20) return Reply.note("请求较多，请稍后再试。", path);
        } catch (DataAccessException e) {
            return Reply.note("助手暂时不可用，请使用原业务页面。", path);
        }
        if (!capacity.tryAcquire()) return Reply.note("助手正忙，请稍后再试。", path);
        try {
            var chat = store.start(input.chatId(), input.requestId(), input.text());
            return handle(input, chat, path);
        } finally { capacity.release(); }
    }

    private Reply handle(Input input, Conversation chat, String path) {
        long start = System.nanoTime();
        boolean completed = false;
        try {
            var question = input.text().strip();
            var identifiers = IDENTIFIER.matcher(question);
            String localId = identifiers.find() ? identifiers.group() : null;
            if (localId != null && identifiers.find())
                return Reply.note("请一次查询一个学生，并避免输入联系方式。", path);
            String safe = localId == null ? question : question.replace(localId, "学生代号A");
            var available = tools.forUser(chat, question, localId);
            // One explicit callback. Never send the business response or a confirmation token to the provider.
            String tool;
            Reply result;
            try {
                var choice = model.choose(chat, safe, available);
                store.checkPrincipal();
                tool = choice.name();
                result = StructuredJson.decode(json, choice.callback().call(choice.args()), Reply.class);
                log.info("assistant tool={} ms={} inputTokens={} outputTokens={}", tool,
                        (System.nanoTime() - start) / 1_000_000, choice.input(), choice.output());
            } catch (AssistantModel.Failure e) {
                log.warn("assistant model failure={}", e.getMessage());
                if ("NO_SINGLE_TOOL".equals(e.getMessage()))
                    return Reply.note("我没能确定要办的业务。请一次问一件事，或新建对话查看示例。", path);
                if ("INTERRUPTED".equals(e.getMessage()) || e.getMessage().startsWith("INVALID_"))
                    return Reply.note("未能安全识别请求，未执行操作。请重新描述或打开业务页面。", path);
                store.checkPrincipal();
                var fallback = tools.readOnlyFallback(question, available);
                if (fallback == null)
                    return Reply.note(e.notice() + "，未执行操作。请稍后再试或打开业务页面。", path);
                tool = fallback.tool();
                var local = fallback.reply();
                result = new Reply(e.notice() + "，已直接查询系统。\n" + local.text(), local.rows(), local.path(), null);
                log.info("assistant fallback tool={}", tool);
            }
            store.finish(input.chatId(), input.requestId(), chat.remember(safe, tool, result),
                    tool, result.action(), chat.preview);
            completed = true;
            return result;
        } catch (ApiException e) {
            throw e;
        } catch (RuntimeException | IOException e) {
            log.warn("assistant tool failure={}", e.getClass().getSimpleName());
            return Reply.note("查询未完成，请刷新业务页面查看最新状态。", path);
        } finally {
            if (!completed) store.fail(input.chatId(), input.requestId());
        }
    }

    @PostMapping("/decisions")
    Reply decide(@Valid @RequestBody Decision decision) {
        if (!model.ready()) throw new ApiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                "ASSISTANT_DISABLED", "助手已停用，请打开答辩管理查看当前安排");
        return store.decide(decision.chatId(), decision.actionId(), decision.confirm());
    }
}
