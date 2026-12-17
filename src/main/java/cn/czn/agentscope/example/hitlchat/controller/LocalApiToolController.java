package cn.czn.agentscope.example.hitlchat.controller;

import cn.czn.agentscope.example.hitlchat.dto.LocalApiToolConfig;
import cn.czn.agentscope.example.hitlchat.service.LocalApiToolService;
import cn.czn.agentscope.example.hitlchat.service.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Map;

/**
 * 本地 API 工具配置接口。
 */
@RestController
@RequestMapping("/api/local-tools")
@RequiredArgsConstructor
public class LocalApiToolController {

    private final LocalApiToolService localApiToolService;

    @GetMapping
    public List<LocalApiToolConfig> list() {
        return localApiToolService.list(UserContext.require());
    }

    @PostMapping
    public ResponseEntity<?> add(@RequestBody LocalApiToolConfig config) {
        try {
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(localApiToolService.add(config, UserContext.require()));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("error", errorMessage(e)));
        }
    }

    @PutMapping("/{id}")
    public ResponseEntity<?> update(@PathVariable("id") long id, @RequestBody LocalApiToolConfig config) {
        try {
            return ResponseEntity.ok(localApiToolService.update(id, config, UserContext.require()));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("error", errorMessage(e)));
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> delete(@PathVariable("id") long id) {
        try {
            localApiToolService.delete(id, UserContext.require());
            return ResponseEntity.ok(Map.of("deleted", id));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("error", errorMessage(e)));
        }
    }

    private String errorMessage(Throwable error) {
        StringBuilder message = new StringBuilder();
        Throwable current = error;
        while (current != null) {
            if (StringUtils.hasText(current.getMessage())) {
                message.append(current.getMessage());
            }
            current = current.getCause();
            if (current != null && message.length() > 0) {
                message.append(" <- ");
            }
        }
        return message.length() == 0 ? error.getClass().getSimpleName() : message.toString();
    }
}
