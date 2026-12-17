package cn.czn.agentscope.example.hitlchat.controller;

import cn.czn.agentscope.example.hitlchat.dto.McpServer;
import cn.czn.agentscope.example.hitlchat.service.McpService;
import cn.czn.agentscope.example.hitlchat.service.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * MCP 服务管理接口：列表、添加、删除。
 */
@RestController
@RequestMapping("/api/mcp")
@RequiredArgsConstructor
public class McpController {

    private final McpService mcpService;

    /**
     * MCP 列表，数据来自 MySQL。
     */
    @GetMapping
    public ResponseEntity<List<McpServer>> list() {
        return ResponseEntity.ok(mcpService.list(UserContext.require()));
    }

    /**
     * 添加 MCP：写入数据库并注册工具。
     */
    @PostMapping
    public ResponseEntity<?> add(@RequestBody McpServer server) {
        try {
            return ResponseEntity.ok(mcpService.add(server, UserContext.require()));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("error", errorMessage(e)));
        }
    }

    /**
     * 更新 MCP：重建运行时客户端并写回数据库。
     */
    @PutMapping("/{id}")
    public ResponseEntity<?> update(@PathVariable("id") long id, @RequestBody McpServer server) {
        try {
            return ResponseEntity.ok(mcpService.update(id, server, UserContext.require()));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("error", errorMessage(e)));
        }
    }

    /**
     * 删除 MCP：移除工具、关闭客户端并删除数据库记录。
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<?> delete(@PathVariable("id") long id) {
        try {
            mcpService.delete(id, UserContext.require());
            return ResponseEntity.ok(Map.of("id", id, "deleted", true));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", errorMessage(e)));
        }
    }

    private String errorMessage(Throwable throwable) {
        return throwable.getMessage() == null ? throwable.getClass().getSimpleName() : throwable.getMessage();
    }
}
