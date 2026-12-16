package cn.czn.agentscope.example.hitlchat.job;

/**
 * 动态定时任务处理器。
 *
 * <p>在数据库中登记任务时，执行目标填写实现本接口的 Spring Bean 名称，
 * 调度器按名称解析后执行，避免反射调用任意方法。</p>
 */
public interface ScheduledTaskHandler {

    /**
     * 执行任务。
     *
     * @param paramsJson 任务参数 JSON 文本，可能为空
     * @return 执行结果摘要，写入执行日志并推送到指定会话
     * @throws Exception 执行失败时抛出，由调度器记录为 FAILED
     */
    String execute(String paramsJson) throws Exception;

    /**
     * 处理器说明，用于前端选择执行目标时展示。
     */
    default String description() {
        return "内置定时任务处理器";
    }
}
