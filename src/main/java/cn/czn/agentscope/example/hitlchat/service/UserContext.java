package cn.czn.agentscope.example.hitlchat.service;

import org.springframework.util.StringUtils;

/**
 * 当前请求的用户身份。
 *
 * <p>由 {@code AuthInterceptor} 在请求进入时写入、请求结束时清理；
 * 异步线程（如定时任务）不依赖该上下文，需显式传入创建人。</p>
 */
public final class UserContext {

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private UserContext() {
    }

    public static void set(String userName) {
        CURRENT.set(userName);
    }

    public static void clear() {
        CURRENT.remove();
    }

    /**
     * 当前用户；未认证时返回 null。
     */
    public static String get() {
        return CURRENT.get();
    }

    /**
     * 当前用户；未认证时抛出 {@link AuthRequiredException}。
     */
    public static String require() {
        String userName = CURRENT.get();
        if (!StringUtils.hasText(userName)) {
            throw new AuthRequiredException();
        }
        return userName;
    }
}
