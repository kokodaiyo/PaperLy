package cn.paperly.common;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.NoHandlerFoundException;
import java.time.Instant;
import java.util.List;

@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(cn.paperly.documents.DocumentException.class)
    ResponseEntity<ApiError> document(cn.paperly.documents.DocumentException e, HttpServletRequest request) {
        return error(HttpStatus.UNPROCESSABLE_ENTITY, e.code(), e.getMessage(), List.of(), request);
    }

    @ExceptionHandler(java.io.IOException.class)
    ResponseEntity<ApiError> storage(java.io.IOException e, HttpServletRequest request) {
        log.error("File operation failed", e);
        return error(HttpStatus.SERVICE_UNAVAILABLE, "FILE_SERVICE_UNAVAILABLE", "文件暂时无法读取，请稍后重试", List.of(), request);
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ApiError> business(ApiException e, HttpServletRequest request) {
        log.warn("API rejected code={} status={}", e.code(), e.status().value());
        return error(e.status(), e.code(), e.getMessage(), e.details(), request);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ApiError> validation(MethodArgumentNotValidException e, HttpServletRequest request) {
        var details = e.getBindingResult().getFieldErrors().stream()
                .map(field -> new ApiError.Detail(field.getField(), field.getDefaultMessage())).toList();
        return error(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED", "请检查填写内容", details, request);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, ConstraintViolationException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    ResponseEntity<ApiError> badRequest(Exception e, HttpServletRequest request) {
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请求格式有误，请检查字段、日期和数据类型", List.of(), request);
    }

    @ExceptionHandler(NoHandlerFoundException.class)
    ResponseEntity<ApiError> notFound(Exception e, HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, "NOT_FOUND", "请求的资源不存在", List.of(), request);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<ApiError> method(Exception e, HttpServletRequest request) {
        return error(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", "请求方法不支持", List.of(), request);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<ApiError> media(Exception e, HttpServletRequest request) {
        return error(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE", "请求内容类型不支持，请按接口要求提交 JSON 或上传表格", List.of(), request);
    }

    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    ResponseEntity<ApiError> uploadLimit(Exception e, HttpServletRequest request) {
        return error(HttpStatus.PAYLOAD_TOO_LARGE, "FILE_TOO_LARGE", "上传文件超过大小限制，请分批上传", List.of(), request);
    }

    @ExceptionHandler({org.springframework.web.multipart.MultipartException.class,
            org.springframework.web.multipart.support.MissingServletRequestPartException.class,
            org.springframework.web.bind.MissingServletRequestParameterException.class})
    ResponseEntity<ApiError> missingUpload(Exception e, HttpServletRequest request) {
        return error(HttpStatus.BAD_REQUEST, "INVALID_UPLOAD", "请选择符合接口要求的文件后上传", List.of(), request);
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, CannotCreateTransactionException.class,
            TransientDataAccessException.class})
    ResponseEntity<ApiError> unavailable(Exception e, HttpServletRequest request) {
        log.error("Database temporarily unavailable", e);
        return error(HttpStatus.SERVICE_UNAVAILABLE, "DATABASE_UNAVAILABLE", "数据服务暂时不可用，请稍后重试", List.of(), request);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> unexpected(Exception e, HttpServletRequest request) {
        log.error("Unexpected API failure", e);
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "服务处理失败，请稍后重试", List.of(), request);
    }

    private ResponseEntity<ApiError> error(HttpStatus status, String code, String message,
                                         List<ApiError.Detail> details, HttpServletRequest request) {
        return ResponseEntity.status(status).body(new ApiError(code, message, details,
                (String) request.getAttribute("traceId"), Instant.now()));
    }
}
