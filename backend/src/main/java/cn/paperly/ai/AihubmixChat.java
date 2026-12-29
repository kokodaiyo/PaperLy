package cn.paperly.ai;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.TimeoutException;

public class AihubmixChat {

    public record Response(String content, Integer promptTokens, Integer completionTokens, String finishReason,
                    String responseId, Integer reasoningTokens, int maxTokens, int contentChars, Integer cachedPromptTokens) {
        public Response(String content, Integer promptTokens, Integer completionTokens, String finishReason,
                 String responseId, Integer reasoningTokens, int maxTokens, int contentChars) {
            this(content, promptTokens, completionTokens, finishReason, responseId, reasoningTokens, maxTokens, contentChars, null);
        }
        public Response(String content, Integer promptTokens, Integer completionTokens) {
            this(content, promptTokens, completionTokens, null, null, null, 0, content == null ? 0 : content.length());
        }

        public String outputFailure() {
            boolean empty = content == null || content.isBlank();
            if ("length".equalsIgnoreCase(finishReason)
                    || (empty && (finishReason == null || finishReason.isBlank()) && maxTokens > 0
                        && completionTokens != null && completionTokens >= maxTokens))
                return "MODEL_OUTPUT_LIMIT";
            if ("content_filter".equalsIgnoreCase(finishReason)) return "MODEL_RESPONSE_FILTERED";
            return empty ? "MODEL_EMPTY_CONTENT" : null;
        }
    }
    public static final class Failure extends IOException {
        private final String code;
        public Failure(String code) {
            super(code);
            this.code = code;
        }
        public String code() { return code; }
    }

    private final ChatClient client;
    public AihubmixChat(String baseUrl, String apiKey, Duration timeout) {
        client = apiKey.isBlank() ? null : createClient(baseUrl, apiKey, timeout);
    }

    public static ChatClient createClient(String baseUrl, String apiKey, Duration timeout) {
        var uri = URI.create(baseUrl.replaceFirst("/+$", "") + "/chat/completions");
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || (!"https".equals(uri.getScheme()) && !isLoopback(uri)))
            throw new IllegalArgumentException("The model endpoint must use HTTPS or a local test endpoint");
        // Spring AI handles requests and response mapping. The transport only configures network limits.
        var transport = HttpClient.newBuilder().connectTimeout(timeout.compareTo(Duration.ofSeconds(5)) < 0 ? timeout : Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var requestFactory = new JdkClientHttpRequestFactory(transport);
        requestFactory.setReadTimeout(timeout);
        var api = OpenAiApi.builder().baseUrl(uri.getScheme() + "://" + uri.getRawAuthority())
                .completionsPath(uri.getRawPath()).apiKey(apiKey)
                .restClientBuilder(RestClient.builder().requestFactory(requestFactory))
                .responseErrorHandler(new DefaultResponseErrorHandler()).build();
        // The caller owns retries. Never multiply retries in the SDK.
        return ChatClient.create(OpenAiChatModel.builder().openAiApi(api)
                .retryTemplate(RetryTemplate.builder().maxAttempts(1).build()).build());
    }

    public Response call(String model, String instructions, String payload, int maxTokens) throws IOException {
        if (client == null) throw new Failure("MODEL_NOT_CONFIGURED");
        try {
            var result = client.prompt().system(instructions).user(payload)
                    .options(OpenAiChatOptions.builder().model(model).maxTokens(maxTokens).build())
                    .call().chatResponse();
            if (result == null || result.getResult() == null || result.getResult().getOutput() == null)
                throw new Failure("MODEL_INVALID_RESPONSE");
            var usage = result.getMetadata().getUsage();
            Integer reasoningTokens = null;
            Integer cachedPromptTokens = null;
            if (usage != null && usage.getNativeUsage() instanceof OpenAiApi.Usage nativeUsage
                    && nativeUsage.promptTokensDetails() != null)
                cachedPromptTokens = validTokens(nativeUsage.promptTokensDetails().cachedTokens());
            if (usage != null && usage.getNativeUsage() instanceof OpenAiApi.Usage nativeUsage
                    && nativeUsage.completionTokenDetails() != null) {
                reasoningTokens = validTokens(nativeUsage.completionTokenDetails().reasoningTokens());
            }
            var generation = result.getResult();
            String content = generation.getOutput().getText();
            return new Response(content, usage == null ? null : validTokens(usage.getPromptTokens()),
                    usage == null ? null : validTokens(usage.getCompletionTokens()),
                    generation.getMetadata().getFinishReason(), result.getMetadata().getId(),
                    reasoningTokens, maxTokens, content == null ? 0 : content.length(), cachedPromptTokens);
        } catch (RestClientResponseException error) {
            throw new Failure(switch (error.getStatusCode().value()) {
                case 401, 403 -> "MODEL_ACCESS_DENIED";
                case 429 -> "MODEL_RATE_LIMIT";
                case 408, 504 -> "MODEL_TIMEOUT";
                case 500, 502, 503 -> "MODEL_UNAVAILABLE";
                default -> "MODEL_REQUEST_REJECTED";
            });
        } catch (ResourceAccessException error) {
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause instanceof HttpTimeoutException || cause instanceof TimeoutException
                        || cause instanceof java.net.SocketTimeoutException) throw new Failure("MODEL_TIMEOUT");
            }
            throw new Failure("MODEL_UNAVAILABLE");
        } catch (RuntimeException error) {
            // Provider exceptions can embed the model response. Only a stable code leaves this boundary.
            throw new Failure("MODEL_INVALID_RESPONSE");
        }
    }

    private static boolean isLoopback(URI uri) {
        return "http".equals(uri.getScheme())
                && ("127.0.0.1".equals(uri.getHost()) || "localhost".equals(uri.getHost()) || "[::1]".equals(uri.getHost()));
    }

    private static Integer validTokens(Integer value) { return value != null && value >= 0 ? value : null; }
}
