package cn.czn.agentscope.example.hitlchat.controller;

import cn.czn.agentscope.example.hitlchat.dto.KbChatRequest;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 知识库问答透传接口。
 *
 * <p>完全绕过本地 Agent 与模型：把远程知识库 Agent 的 SSE 响应按原始字节转发给浏览器，
 * 不解析、不重组、不改写，保证前端看到的答案与远程返回完全一致。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/kb")
public class KbChatController {

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${kb.base-url:http://10.10.1.35:8090}")
    private String baseUrl;

    @Value("${kb.request-timeout:10m}")
    private Duration requestTimeout;

    /**
     * 流式透传远程知识库 SSE。
     *
     * <p>直接持有 Servlet 响应流逐块写入并 flush，保证浏览器实时收到增量；
     * 该请求会占用一个容器线程直到远程流结束。</p>
     */
    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public void stream(@RequestBody(required = false) KbChatRequest request,
                       HttpServletResponse response) throws IOException {
        if (request == null || !StringUtils.hasText(request.getPrompt())) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, "prompt 不能为空");
            return;
        }
        if (!StringUtils.hasText(request.getConversationId())) {
            request.setConversationId("kb-" + UUID.randomUUID());
        }
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache");
        // 避免前置 Nginx 等反向代理缓冲 SSE
        response.setHeader("X-Accel-Buffering", "no");
        try (OutputStream output = response.getOutputStream()) {
            proxy(trimTrailingSlash(baseUrl) + "/kb/chat/stream", request, output);
        }
    }

    /**
     * 供前端拼接来源图片地址，避免在前端硬编码内网地址。
     */
    @GetMapping("/config")
    public Map<String, String> config() {
        return Map.of("imageBaseUrl", trimTrailingSlash(baseUrl));
    }

    private void proxy(String upstreamUrl, KbChatRequest request, OutputStream output) throws IOException {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("prompt", request.getPrompt());
        payload.put("conversationId", request.getConversationId());
        if (request.getSpaceId() != null) {
            payload.put("spaceId", request.getSpaceId());
        }

        HttpRequest httpRequest = HttpRequest.newBuilder(URI.create(upstreamUrl))
                .timeout(requestTimeout)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(
                        objectMapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                .build();

        HttpResponse<InputStream> response;
        try {
            response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            writeError(output, "知识库请求被中断");
            return;
        } catch (IOException e) {
            log.warn("[KbChat] 连接知识库失败: {}", e.toString());
            writeError(output, "连接知识库失败：" + reason(e));
            return;
        }

        try (InputStream in = response.body()) {
            if (response.statusCode() != 200) {
                String message = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                log.warn("[KbChat] 上游返回 HTTP {}: {}", response.statusCode(), message);
                writeError(output, "知识库返回 HTTP " + response.statusCode() + "：" + message);
                return;
            }
            byte[] buffer = new byte[8192];
            int read;
            // 逐行解析转发的 SSE，仅用于把 delta 实时写入服务端日志，不影响原始字节透传
            ByteArrayOutputStream lineBuffer = new ByteArrayOutputStream();
            String[] eventName = {null};
            // 汇总所有增量，流结束后一次性打印完整回答
            StringBuilder answer = new StringBuilder();
            while ((read = in.read(buffer)) != -1) {
                output.write(buffer, 0, read);
                // 每块立即下发，保证浏览器实时渲染
                output.flush();
                logDeltas(buffer, read, lineBuffer, eventName, answer, request.getConversationId());
            }
            if (!answer.isEmpty()) {
                log.info("[KbChat] 完整回答 conversationId={} 长度={}\n{}",
                        request.getConversationId(), answer.length(), answer);
            }
            log.info("[KbChat] 上游流结束 conversationId={}", request.getConversationId());
        } catch (IOException e) {
            // 浏览器停止或上游断开：退出循环后 try-with-resources 会关闭上游连接
            log.info("[KbChat] 透传提前结束 conversationId={}, 客户端可能已停止或上游断开: {}",
                    request.getConversationId(), e.toString());
            writeError(output, "知识库连接中断：" + reason(e));
        }
    }

    /**
     * 按行切分已转发的字节并识别 SSE 事件；只把 delta 内容打印到服务端日志。
     * 解析失败不影响透传，异常仅在 delta 事件下回退打印原始数据。
     */
    private void logDeltas(byte[] buffer, int length, ByteArrayOutputStream lineBuffer,
                           String[] eventName, StringBuilder answer, String conversationId) {
        for (int i = 0; i < length; i++) {
            byte b = buffer[i];
            if (b != '\n') {
                lineBuffer.write(b);
                if (lineBuffer.size() > 64 * 1024) {
                    lineBuffer.reset();
                }
                continue;
            }
            String line = lineBuffer.toString(StandardCharsets.UTF_8);
            lineBuffer.reset();
            if (line.endsWith("\r")) {
                line = line.substring(0, line.length() - 1);
            }
            if (line.isEmpty()) {
                eventName[0] = null;
            } else if (line.startsWith("event:")) {
                eventName[0] = line.substring(6).trim();
            } else if (line.startsWith("data:")) {
                logDelta(line.substring(5).trim(), eventName[0], answer, conversationId);
            }
        }
    }

    private void logDelta(String data, String event, StringBuilder answer, String conversationId) {
        if (data.isEmpty()) {
            return;
        }
        try {
            JsonNode node = objectMapper.readTree(data);
            String type = event;
            if (type == null || type.isEmpty() || "message".equals(type)) {
                type = node.path("type").asText("");
            }
            if (!"delta".equals(type)) {
                return;
            }
            // 不同上游的增量字段名不一：delta / text / content
            String text = "";
            for (String key : new String[]{"delta", "text", "content"}) {
                if (node.hasNonNull(key)) {
                    text = node.get(key).asText();
                    break;
                }
            }
            if (!text.isEmpty()) {
                answer.append(text);
                log.info("[KbChat] delta conversationId={} text={}", conversationId, text);
            }
        } catch (JsonProcessingException e) {
            if ("delta".equals(event)) {
                log.info("[KbChat] delta conversationId={} raw={}", conversationId, data);
            }
        }
    }

    private void writeError(OutputStream output, String message) {
        try {
            String frame = "event: error\ndata: "
                    + objectMapper.writeValueAsString(message) + "\n\n";
            output.write(frame.getBytes(StandardCharsets.UTF_8));
            output.flush();
        } catch (IOException ignored) {
            // 客户端已断开，无需再告知
        }
    }

    private static String reason(IOException e) {
        String message = e.getMessage();
        return message != null && !message.isBlank() ? message : e.getClass().getSimpleName();
    }

    private static String trimTrailingSlash(String value) {
        return value != null && value.endsWith("/")
                ? value.substring(0, value.length() - 1)
                : value;
    }
}
