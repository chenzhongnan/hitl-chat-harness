package cn.czn.agentscope.example.hitlchat.config;

import cn.czn.agentscope.example.hitlchat.service.AuthTokenService;
import cn.czn.agentscope.example.hitlchat.tool.BuiltinTools;
import cn.czn.agentscope.example.hitlchat.tool.LocalSystemTools;
import cn.czn.agentscope.example.hitlchat.tool.TruckWideClient;
import cn.czn.agentscope.example.hitlchat.tool.TruckWideTools;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import io.agentscope.extensions.model.dashscope.EndpointType;
import io.agentscope.extensions.model.dashscope.formatter.DashScopeChatFormatter;
import io.agentscope.extensions.model.ollama.OllamaChatModel;
import io.agentscope.extensions.model.ollama.formatter.OllamaChatFormatter;
import io.agentscope.extensions.model.ollama.options.OllamaOptions;
import io.agentscope.extensions.model.ollama.options.ThinkOption;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.extensions.model.openai.formatter.OpenAIChatFormatter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

import java.util.Map;

@Configuration
public class AIConfig {

    @Bean
    public OllamaChatModel ollamaChatModel() {
        return OllamaChatModel.builder()
                .modelName(System.getProperty("LOCAL_MODEL_NAME"))
//                .modelName(System.getProperty("LOCAL_MULTI_MODEL_NAME"))
                .baseUrl(System.getProperty("LOCAL_BASE_URL"))
                .defaultOptions(OllamaOptions.builder()
                        .thinkOption(ThinkOption.ThinkBoolean.DISABLED)
                        .build())
                .formatter(new OllamaChatFormatter())
                .build();
    }

    @Bean
    public DashScopeChatModel dashScopeChatModel() {
        return DashScopeChatModel.builder()
                .apiKey(System.getProperty("API_KEY"))
                .modelName(System.getProperty("DASHSCOPE_MODEL_NAME"))
                .baseUrl(System.getProperty("DASHSCOPE_BASE_URL"))
                .endpointType(resolveDashScopeEndpointType())
                .enableThinking(Boolean.parseBoolean(System.getProperty("DASHSCOPE_ENABLE_THINKING")))
                .stream(Boolean.parseBoolean(System.getProperty("DASHSCOPE_ENABLE_STREAM")))
                .formatter(new DashScopeChatFormatter())
                .build();
    }

    /**
     * DashScope 原生接口分文本（/text-generation）和多模态（/multimodal-generation）两个端点。
     * 新模型（如 qwen4-max）只支持多模态端点，走文本端点会返回 400“url error”，
     * 可通过 DASHSCOPE_ENDPOINT_TYPE=TEXT|MULTIMODAL 指定，默认 AUTO 由 SDK 按模型名推断。
     */
    private EndpointType resolveDashScopeEndpointType() {
        String configured = System.getProperty("DASHSCOPE_ENDPOINT_TYPE", "AUTO").trim().toUpperCase();
        for (EndpointType type : EndpointType.values()) {
            if (type.name().equals(configured)) {
                return type;
            }
        }
        return EndpointType.AUTO;
    }

    @Bean
    public OpenAIChatModel  openAIChatModel() {
        return OpenAIChatModel.builder()
                // 工作区专属端点需使用工作区 Key，未单独配置时回退到通用 API_KEY
                .apiKey(System.getProperty("OPENAI_API_KEY", System.getProperty("API_KEY")))
                .modelName(System.getProperty("OPENAI_MODEL_NAME"))
                .baseUrl(System.getProperty("OPENAI_BASE_URL"))
                .generateOptions(GenerateOptions.builder()
                        .temperature(0.7)
                        .additionalBodyParams(Map.of("enable_thinking",
                                Boolean.parseBoolean(System.getProperty("OPENAI_ENABLE_THINKING"))))
                        .stream(Boolean.parseBoolean(System.getProperty("OPENAI_ENABLE_STREAM")))
                        .build())
                .formatter(new OpenAIChatFormatter())
                .build();
    }
    /**
     * 代码内置的本地系统工具，接口地址由 local-system.base-url 配置。
     */
   @Bean
    public LocalSystemTools localSystemTools(@Value("${local-system.base-url:http://127.0.0.1:9090}") String baseUrl) {
        return new LocalSystemTools(RestClient.builder(), baseUrl);
    }

    /**
     * 车辆宽表问数工具（get/search/stats），接口地址由 truck-wide.base-url 配置，
     * 鉴权使用 auth_config 表中“一线通”类别的 token。
     */
    @Bean
    public TruckWideTools truckWideTools(@Value("${truck-wide.base-url:}") String baseUrl,
                                         @Value("${truck-wide.max-list-rows:10}") int maxListRows,
                                         @Value("${truck-wide.max-group-rows:100}") int maxGroupRows,
                                         AuthTokenService authTokenService) {
        return new TruckWideTools(
                new TruckWideClient(RestClient.builder(), baseUrl, authTokenService),
                maxListRows, maxGroupRows);
    }

    @Bean
    public Toolkit getToolkit(LocalSystemTools localSystemTools, TruckWideTools truckWideTools) {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new BuiltinTools());
        // toolkit.registerTool(localSystemTools);
        toolkit.registerTool(truckWideTools);
        return toolkit;
    }
}
