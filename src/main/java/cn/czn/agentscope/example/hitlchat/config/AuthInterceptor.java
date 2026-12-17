package cn.czn.agentscope.example.hitlchat.config;

import cn.czn.agentscope.example.hitlchat.service.AuthTokenService;
import cn.czn.agentscope.example.hitlchat.service.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.util.Optional;

/**
 * 入站身份校验：从已配置的 token 解析当前用户，未认证时返回 401。
 *
 * <p>「管理token」接口不做强制认证，保证 token 过期后仍能更新；
 * 但只要存在有效 token，仍会写入当前用户，按创建人过滤数据。</p>
 */
@Component
@RequiredArgsConstructor
public class AuthInterceptor implements HandlerInterceptor {

    private static final String AUTH_CONFIG_PATH = "/api/auth-config";

    private final AuthTokenService authTokenService;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        Optional<String> user = authTokenService.activeUserName();
        if (user.isPresent()) {
            UserContext.set(user.get());
            return true;
        }
        if (isAuthConfigRequest(request)) {
            return true;
        }
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(
                "{\"error\":\"AUTH_REQUIRED\",\"message\":\"Token 未配置或已过期，请更新 Token\"}");
        return false;
    }

    private boolean isAuthConfigRequest(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        String path = uri.startsWith(contextPath) ? uri.substring(contextPath.length()) : uri;
        return path.equals(AUTH_CONFIG_PATH) || path.startsWith(AUTH_CONFIG_PATH + "/");
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler,
                                Exception ex) {
        UserContext.clear();
    }
}
