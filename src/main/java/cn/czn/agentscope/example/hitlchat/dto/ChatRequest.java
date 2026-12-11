package cn.czn.agentscope.example.hitlchat.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class ChatRequest {

    private String message;
    private String sessionId;
    private String modelType;
    private String userId;
}
