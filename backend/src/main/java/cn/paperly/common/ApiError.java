package cn.paperly.common;

import java.time.Instant;
import java.util.List;

public record ApiError(String code, String message, List<Detail> details, String traceId, Instant timestamp) {
    public record Detail(String field, String message) {}
}
