package cn.czn.agentscope.example.hitlchat.config;

import cn.czn.agentscope.example.hitlchat.service.AuthRequiredException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

/**
 * 统一处理未认证异常，返回 401 与前端可识别的错误码。
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(AuthRequiredException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public Map<String, String> handleAuthRequired(AuthRequiredException e) {
        return Map.of("error", "AUTH_REQUIRED", "message", e.getMessage());
    }
}
