package cn.czn.agentscope.example.hitlchat.tool;

import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Random;

public class BuiltinTools {

    private static final Random random = new Random();
    /**
     * 获取当前时间：调用 LocalDateTime.now() 获取系统当前日期和时间
     * 创建格式化器：使用 DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss") 定义输出格式
     * 格式化时间字符串：调用 now.format(formatter) 将时间对象转换为可读字符串
     * 封装返回结果：使用 ToolResultBlock.text() 包装成工具响应格式
     * 返回给 AI：AI 接收到格式化的时间信息并展示给用户
     */
    @Tool(name = "get_current_time",description = "获取当前时间")
    public ToolResultBlock getCurrentTime() {
        return ToolResultBlock.text("当前时间是：" + LocalDateTime.now()
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
    }

    /*
    * 执行步骤：
    1. 参数验证：检查 min > max 是否成立
    2. 错误处理：如果参数无效，返回错误信息 ToolResultBlock.error ()
    3. 生成随机数：调用 random.nextInt (max - min + 1) 生成范围内的随机整数
    4. 偏移计算：加上 min 确保结果在 [min, max] 区间内
    5. 格式化输出：构建包含范围和结果的描述性文本
    6. 返回结果：使用 ToolResultBlock.text () 封装后返回*/
    @Tool(name = "get_random_number",description = "获取一个范围内的随机数")
    public ToolResultBlock getRandomNumber(@ToolParam(name = "min", description = "最小值(包含最小值)") Integer min,
                                           @ToolParam(name = "max", description = "最大值(包含最大值)") Integer max) {
        if (min == null || max == null) {
            return ToolResultBlock.error("参数错误：最小值和最大值不能为空！");
        }
        if(min > max){
            return ToolResultBlock.error("参数错误：最小值不能大于最大值！");
        }

        int randomNumber = min + random.nextInt(max - min + 1);
        return ToolResultBlock.text("在 [" + min + "," + max + "]范围内，生成的随机数是" + randomNumber);
    }
}
