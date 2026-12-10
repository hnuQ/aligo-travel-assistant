package io.aligo.travel.web;

import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** 统一异常响应：详细异常仅写服务端日志，不向客户端暴露调用栈。 */
@RestControllerAdvice
public class DebugErrorAdvice {

    private static final Logger log = LoggerFactory.getLogger(DebugErrorAdvice.class);

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> onAny(Exception e) {
        log.error("请求处理失败", e);
        if (e instanceof org.springframework.web.server.ResponseStatusException responseStatusException) {
            return ResponseEntity.status(responseStatusException.getStatusCode())
                    .body(Map.of("error", responseStatusException.getReason()));
        }
        String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        return ResponseEntity.internalServerError().body(Map.of("error", message));
    }
}
