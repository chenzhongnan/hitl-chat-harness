package cn.czn.agentscope.example.hitlchat.dto;

import lombok.Data;

/**
 * 前端勾选/取消勾选危险工具的请求。
 */
@Data
public class ToolDangerousRequest {

    private String toolName;

    /**
     * true=标记为危险工具，false=取消危险标记
     */
    private boolean dangerous;
}
