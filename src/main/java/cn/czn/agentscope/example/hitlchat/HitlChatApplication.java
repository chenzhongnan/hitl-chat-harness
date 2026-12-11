package cn.czn.agentscope.example.hitlchat;

import io.github.cdimascio.dotenv.Dotenv;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class HitlChatApplication {

    public static void main(String[] args) {
        Dotenv load = Dotenv.configure().ignoreIfMissing().load();
        load.entries().forEach((entry) -> System.setProperty(entry.getKey(), entry.getValue()));
        SpringApplication.run(HitlChatApplication.class, args);
        printStartupInfo();
    }

    public static void printStartupInfo() {
        System.out.println("\n=== HITL CHAT (HARNESS) APPLICATION STARTED ===");
        System.out.println("Open: http://localhost:8082");
        System.out.println("\nFeatures:");
        System.out.println(" - HarnessAgent runtime");
        System.out.println(" - Dynamic MCP tool configuration");
        System.out.println(" - Agent interruption support");
        System.out.println(" - Dangerous tool confirmation");
        System.out.println(" - Workspace AGENTS.md / knowledge / MEMORY.md");
        System.out.println(" - Session compaction, skills and subagents");
        System.out.println(" - Built-in tools: get_current_time, get_random_number");
        System.out.println("\nPress Ctrl+C to stop");
    }
}
