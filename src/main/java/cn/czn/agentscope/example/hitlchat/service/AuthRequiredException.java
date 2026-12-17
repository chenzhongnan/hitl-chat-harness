package cn.czn.agentscope.example.hitlchat.service;

/**
 * 未认证或 Token 过期/无效时抛出，统一返回 401。
 */
public class AuthRequiredException extends RuntimeException {

    public AuthRequiredException() {
        super("Token 未配置或已过期，请更新 Token");
    }
}
