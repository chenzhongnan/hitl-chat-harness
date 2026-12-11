package cn.czn.agentscope.example.hitlchat.dto;

import lombok.Data;

/**
 * 知识库问答透传请求：仅用于转发至远程知识库 Agent，不进入本地模型链路。
 */
@Data
public class KbChatRequest {

    /** 用户问题原文 */
    private String prompt;

    /** 知识库会话 ID；同一值 = 同一对话，调用方需自己保存并复用 */
    private String conversationId;

    /** 知识库空间 ID；为空表示跨全部空间检索 */
    private Integer spaceId;
}
