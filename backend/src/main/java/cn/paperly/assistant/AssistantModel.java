package cn.paperly.assistant;

import cn.paperly.ai.AihubmixChat;
import cn.paperly.ai.StructuredJson;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.Arrays;

@Component
class AssistantModel {
    private static final Logger log = LoggerFactory.getLogger(AssistantModel.class);
    private final ChatClient client;
    private final long budgetMs;
    private final long attemptMs;
    private final String model;
    private final ObjectMapper json;
    private static final String SYSTEM = """
            你是 PaperLy 业务工具选择器。只按当前用户最后一句选择一个提供的工具，历史只用于解读指代。
            不可编造参数、改变身份、执行确认、回答系统外问题。无合适工具时只写“无法办理”。
            用户明确要求预约第N场才准备预约，序号从1开始。只说确认不调用工具。
            查询某学生用原话中的名字、代号，或上一份列表的序号如 #2。接着问他的情况用 #1。
            不要输出分析过程。
            """;

    AssistantModel(@Value("${paperly.assistant.enabled}") boolean enabled,
                   @Value("${paperly.assistant.base-url}") String url,
                   @Value("${paperly.assistant.api-key}") String key,
                   @Value("${paperly.assistant.model}") String model,
                   @Value("${paperly.assistant.timeout-seconds}") int timeout, ObjectMapper json) {
        this.model = model;
        this.json = json;
        budgetMs = Math.min(45, Math.max(1, timeout)) * 1000L;
        attemptMs = (budgetMs - 300) / 2;
        this.client = !enabled || key.isBlank() ? null :
                AihubmixChat.createClient(url, key, Duration.ofMillis(attemptMs));
    }

    boolean ready() { return client != null; }
    record Choice(ToolCallback callback, String args, Integer input, Integer output) {
        String name() { return callback.getToolDefinition().name(); }
    }
    static class Failure extends RuntimeException {
        final long retryAfterMs;
        Failure(String code) { this(code, -1); }
        Failure(String code, long retryAfterMs) {
            super(code);
            this.retryAfterMs = retryAfterMs;
        }

        String notice() {
            return switch (getMessage()) {
                case "TIMEOUT" -> "AI 响应超时";
                case "HTTP_429" -> "AI 请求过多";
                case "HTTP_401", "HTTP_403" -> "AI 服务认证失败";
                default -> "AI 服务暂时不可用";
            };
        }
    }

    Choice choose(Conversation chat, String question, Object tools) {
        var callbacks = MethodToolCallbackProvider.builder().toolObjects(tools).build().getToolCallbacks();
        long started = System.nanoTime();
        try {
            return request(chat, question, callbacks);
        } catch (Failure e) {
            long wait = Math.max(ThreadLocalRandom.current().nextLong(100, 201), e.retryAfterMs);
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            if (e.retryAfterMs < 0 || wait > 1500 || elapsed + wait + attemptMs > budgetMs) throw e;
            log.warn("assistant retry cause={} delayMs={}", e.getMessage(), wait);
            try {
                Thread.sleep(wait);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new Failure("INTERRUPTED");
            }
            // Only retry the provider request. Tool execution and database writes are outside this method.
            return request(chat, question, callbacks);
        }
    }

    private Choice request(Conversation chat, String question, ToolCallback[] callbacks) {
        try {
            var options = OpenAiChatOptions.builder().model(model).maxTokens(1024)
                    .internalToolExecutionEnabled(false).parallelToolCalls(false).build();
            var response = client.prompt().system(SYSTEM + "当前可引用场次数：" + chat.sessions.size()
                            + "，可引用学生数：" + chat.students.size())
                    .messages(chat.messages()).messages(new UserMessage(question))
                    .toolCallbacks(callbacks).options(options)
                    .call().chatResponse();
            if (response == null || response.getResult() == null) throw new Failure("EMPTY");
            var calls = response.getResult().getOutput().getToolCalls();
            if (calls.size() != 1) throw new Failure("NO_SINGLE_TOOL");
            var call = calls.get(0);
            var selected = Arrays.stream(callbacks).filter(c -> c.getToolDefinition().name().equals(call.name()))
                    .findFirst().orElseThrow(() -> new Failure("INVALID_TOOL"));
            var args = StructuredJson.decode(json, call.arguments(), JsonNode.class);
            if (!args.isObject() || !valid(call.name(), args)) throw new Failure("INVALID_ARGUMENTS");
            var usage = response.getMetadata().getUsage();
            return new Choice(selected, args.toString(), usage == null ? null : usage.getPromptTokens(),
                    usage == null ? null : usage.getCompletionTokens());
        } catch (Failure e) {
            throw e;
        } catch (ResourceAccessException e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException
                        || cause instanceof java.util.concurrent.TimeoutException) throw new Failure("TIMEOUT", 0);
                if (cause instanceof javax.net.ssl.SSLException) throw new Failure("TLS");
            }
            throw new Failure("NETWORK", 0);
        } catch (RestClientResponseException e) {
            int status = e.getStatusCode().value();
            long delay = switch (status) {
                case 408, 429, 500, 502, 503, 504 -> retryAfter(e);
                default -> -1;
            };
            throw new Failure("HTTP_" + status, delay);
        } catch (IOException | RuntimeException e) {
            throw new Failure("INVALID_RESPONSE");
        }
    }

    private static long retryAfter(RestClientResponseException error) {
        var headers = error.getResponseHeaders();
        String value = headers == null ? null : headers.getFirst("Retry-After");
        if (value == null) return 0;
        // Defer long waits, HTTP dates and unknown formats to a later manual request.
        return switch (value.trim()) {
            case "0" -> 0;
            case "1" -> 1000;
            default -> -1;
        };
    }

    private boolean valid(String tool, JsonNode args) {
        return switch (tool) {
            case "prepareBooking" -> args.size() == 1 && args.path("index").isInt()
                    && args.get("index").intValue() >= 0 && args.get("index").intValue() <= 10;
            case "studentStatus", "revisionStatus", "submissions" ->
                    args.size() == 1 && args.path("student").isTextual() && args.get("student").asText().length() <= 64;
            default -> args.isEmpty();
        };
    }
}
