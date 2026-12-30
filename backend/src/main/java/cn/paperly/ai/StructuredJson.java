package cn.paperly.ai;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
public final class StructuredJson {
    public static <T> T decode(ObjectMapper json, String supplied, Class<T> type) throws IOException {
        if (supplied == null || supplied.length() > 32_000) throw new IOException("Invalid model result");
        String content = supplied.strip();
        if (content.startsWith("```json") && content.endsWith("```"))
            content = content.substring(7, content.length() - 3).strip();
        try (var parser = json.createParser(content)) {
            parser.enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION.mappedFeature());
            T result = json.readerFor(type)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                    .readValue(parser);
            if (result == null) throw new IOException("Invalid model result");
            return result;
        }
    }

}
