package cn.czn.agentscope.example.hitlchat.job;

import cn.czn.agentscope.example.hitlchat.dto.ScheduledTask;
import org.springframework.util.StringUtils;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 定时任务执行频率与 cron 表达式的互转。
 *
 * <p>前端分别选择「执行周期」（每日 / 每周 / 每月 / 自定义）与「重复间隔」
 * （不重复 / 每隔 N 分钟 / 每隔 N 小时）。选择间隔时从所选时间起重复到当天结束，
 * 例如「每日 08:00 + 每隔 1 小时」= 每天 08:00、09:00 … 23:00。
 * 分钟间隔按整点对齐（每小时 00 分起每 N 分钟一次），保证间隔连续而不是每小时前 N 分钟空档。</p>
 */
public final class TaskSchedule {

    public static final String DAILY = "DAILY";

    public static final String WEEKLY = "WEEKLY";

    public static final String MONTHLY = "MONTHLY";

    public static final String CUSTOM = "CUSTOM";

    public static final String INTERVAL_NONE = "NONE";

    public static final String INTERVAL_MINUTES = "MINUTES";

    public static final String INTERVAL_HOURS = "HOURS";

    private static final String[] WEEKDAY_NAMES =
            {"", "周一", "周二", "周三", "周四", "周五", "周六", "周日"};

    private static final Pattern DAILY_PATTERN =
            Pattern.compile("0 (\\d{1,2}) (\\d{1,2}) \\* \\* \\*");

    private static final Pattern WEEKLY_PATTERN =
            Pattern.compile("0 (\\d{1,2}) (\\d{1,2}) \\* \\* (\\d)");

    private static final Pattern MONTHLY_PATTERN =
            Pattern.compile("0 (\\d{1,2}) (\\d{1,2}) (\\d{1,2}) \\* \\*");

    /**
     * 旧版「每隔 N 分钟 / 小时」全天不间断，读取时还原为每日 00:00 起按间隔重复
     */
    private static final Pattern ALL_DAY_MINUTES_PATTERN =
            Pattern.compile("0 \\*/(\\d{1,2}) \\* \\* \\* \\*");

    private static final Pattern ALL_DAY_HOURS_PATTERN =
            Pattern.compile("0 0 \\*/(\\d{1,2}) \\* \\* \\*");

    private static final Pattern DAILY_INTERVAL_MINUTES_PATTERN =
            Pattern.compile("0 (\\*|\\d{1,2})/(\\d{1,2}) (\\d{1,2})-23 \\* \\* \\*");

    private static final Pattern DAILY_INTERVAL_HOURS_PATTERN =
            Pattern.compile("0 (\\d{1,2}) (\\d{1,2})-23/(\\d{1,2}) \\* \\* \\*");

    private static final Pattern WEEKLY_INTERVAL_MINUTES_PATTERN =
            Pattern.compile("0 (\\*|\\d{1,2})/(\\d{1,2}) (\\d{1,2})-23 \\* \\* (\\d)");

    private static final Pattern WEEKLY_INTERVAL_HOURS_PATTERN =
            Pattern.compile("0 (\\d{1,2}) (\\d{1,2})-23/(\\d{1,2}) \\* \\* (\\d)");

    private static final Pattern MONTHLY_INTERVAL_MINUTES_PATTERN =
            Pattern.compile("0 (\\*|\\d{1,2})/(\\d{1,2}) (\\d{1,2})-23 (\\d{1,2}) \\* \\*");

    private static final Pattern MONTHLY_INTERVAL_HOURS_PATTERN =
            Pattern.compile("0 (\\d{1,2}) (\\d{1,2})-23/(\\d{1,2}) (\\d{1,2}) \\* \\*");

    private TaskSchedule() {
    }

    /**
     * 按执行周期与重复间隔生成 cron；CUSTOM 直接使用手工填写的 cron。
     */
    public static String resolveCron(ScheduledTask task) {
        String frequency = trimToNull(task.getFrequency());
        if (frequency == null) {
            String cron = trimToNull(task.getCron());
            if (cron == null) {
                throw new IllegalArgumentException("请选择执行周期");
            }
            return cron;
        }
        frequency = frequency.toUpperCase();
        if (CUSTOM.equals(frequency)) {
            String cron = trimToNull(task.getCron());
            if (cron == null) {
                throw new IllegalArgumentException("请填写 cron 表达式");
            }
            return cron;
        }
        int minute = requireRange(task.getMinute(), "分钟", 0, 59);
        int hour = requireRange(task.getHour(), "小时", 0, 23);
        String minuteField = String.valueOf(minute);
        String hourField = String.valueOf(hour);
        String intervalUnit = normalizeIntervalUnit(task.getIntervalUnit());
        if (INTERVAL_MINUTES.equals(intervalUnit)) {
            int step = requireRange(task.getInterval(), "间隔分钟数", 1, 59);
            // 分钟字段用 */N：每小时 00 分起每 N 分钟执行，避免 m/N 造成每小时前 N 分钟空档
            minuteField = "*/" + step;
            hourField = hour + "-23";
        } else if (INTERVAL_HOURS.equals(intervalUnit)) {
            int step = requireRange(task.getInterval(), "间隔小时数", 1, 23);
            hourField = hour + "-23/" + step;
        }
        return switch (frequency) {
            case DAILY -> String.format("0 %s %s * * *", minuteField, hourField);
            case WEEKLY -> String.format("0 %s %s * * %d", minuteField, hourField,
                    requireRange(task.getWeekday(), "星期", 1, 7));
            case MONTHLY -> String.format("0 %s %s %d * *", minuteField, hourField,
                    requireRange(task.getDayOfMonth(), "日期", 1, 31));
            default -> throw new IllegalArgumentException("不支持的执行周期：" + frequency);
        };
    }

    /**
     * 根据 cron 还原频率字段并生成中文描述，供前端展示与回填。
     */
    public static void fillFromCron(ScheduledTask task) {
        String cron = trimToNull(task.getCron());
        task.setFrequency(null);
        task.setIntervalUnit(null);
        task.setHour(null);
        task.setMinute(null);
        task.setWeekday(null);
        task.setDayOfMonth(null);
        task.setInterval(null);
        if (cron == null) {
            task.setFrequency(CUSTOM);
            task.setScheduleText("未设置");
            return;
        }
        Matcher matcher;
        if ((matcher = ALL_DAY_MINUTES_PATTERN.matcher(cron)).matches()) {
            applyInterval(task, DAILY, 0, 0, INTERVAL_MINUTES,
                    Integer.parseInt(matcher.group(1)));
        } else if ((matcher = ALL_DAY_HOURS_PATTERN.matcher(cron)).matches()) {
            applyInterval(task, DAILY, 0, 0, INTERVAL_HOURS,
                    Integer.parseInt(matcher.group(1)));
        } else if ((matcher = DAILY_INTERVAL_MINUTES_PATTERN.matcher(cron)).matches()) {
            // 分钟间隔统一按整点对齐，起始分钟记 0，兼容旧的 m/N 写法
            applyInterval(task, DAILY,
                    Integer.parseInt(matcher.group(3)), 0,
                    INTERVAL_MINUTES, Integer.parseInt(matcher.group(2)));
        } else if ((matcher = DAILY_INTERVAL_HOURS_PATTERN.matcher(cron)).matches()) {
            applyInterval(task, DAILY,
                    Integer.parseInt(matcher.group(2)), Integer.parseInt(matcher.group(1)),
                    INTERVAL_HOURS, Integer.parseInt(matcher.group(3)));
        } else if ((matcher = WEEKLY_INTERVAL_MINUTES_PATTERN.matcher(cron)).matches()) {
            applyInterval(task, WEEKLY,
                    Integer.parseInt(matcher.group(3)), 0,
                    INTERVAL_MINUTES, Integer.parseInt(matcher.group(2)));
            task.setWeekday(parseWeekday(matcher.group(4)));
        } else if ((matcher = WEEKLY_INTERVAL_HOURS_PATTERN.matcher(cron)).matches()) {
            applyInterval(task, WEEKLY,
                    Integer.parseInt(matcher.group(2)), Integer.parseInt(matcher.group(1)),
                    INTERVAL_HOURS, Integer.parseInt(matcher.group(3)));
            task.setWeekday(parseWeekday(matcher.group(4)));
        } else if ((matcher = MONTHLY_INTERVAL_MINUTES_PATTERN.matcher(cron)).matches()) {
            applyInterval(task, MONTHLY,
                    Integer.parseInt(matcher.group(3)), 0,
                    INTERVAL_MINUTES, Integer.parseInt(matcher.group(2)));
            task.setDayOfMonth(Integer.parseInt(matcher.group(4)));
        } else if ((matcher = MONTHLY_INTERVAL_HOURS_PATTERN.matcher(cron)).matches()) {
            applyInterval(task, MONTHLY,
                    Integer.parseInt(matcher.group(2)), Integer.parseInt(matcher.group(1)),
                    INTERVAL_HOURS, Integer.parseInt(matcher.group(3)));
            task.setDayOfMonth(Integer.parseInt(matcher.group(4)));
        } else if ((matcher = DAILY_PATTERN.matcher(cron)).matches()) {
            task.setFrequency(DAILY);
            task.setMinute(Integer.parseInt(matcher.group(1)));
            task.setHour(Integer.parseInt(matcher.group(2)));
        } else if ((matcher = WEEKLY_PATTERN.matcher(cron)).matches()) {
            task.setFrequency(WEEKLY);
            task.setMinute(Integer.parseInt(matcher.group(1)));
            task.setHour(Integer.parseInt(matcher.group(2)));
            task.setWeekday(parseWeekday(matcher.group(3)));
        } else if ((matcher = MONTHLY_PATTERN.matcher(cron)).matches()) {
            task.setFrequency(MONTHLY);
            task.setMinute(Integer.parseInt(matcher.group(1)));
            task.setHour(Integer.parseInt(matcher.group(2)));
            task.setDayOfMonth(Integer.parseInt(matcher.group(3)));
        } else {
            task.setFrequency(CUSTOM);
        }
        task.setScheduleText(describe(task));
    }

    /**
     * 频率的中文描述。
     */
    public static String describe(ScheduledTask task) {
        String frequency = trimToNull(task.getFrequency());
        String base;
        if (DAILY.equals(frequency)) {
            base = String.format("每日 %02d:%02d", task.getHour(), task.getMinute());
        } else if (WEEKLY.equals(frequency)) {
            int weekday = task.getWeekday() == null ? 0 : task.getWeekday();
            String name = weekday >= 1 && weekday <= 7 ? WEEKDAY_NAMES[weekday] : "星期" + weekday;
            base = String.format("每%s %02d:%02d", name, task.getHour(), task.getMinute());
        } else if (MONTHLY.equals(frequency)) {
            base = String.format("每月 %d 日 %02d:%02d",
                    task.getDayOfMonth(), task.getHour(), task.getMinute());
        } else {
            return "自定义 cron：" + task.getCron();
        }
        String intervalUnit = trimToNull(task.getIntervalUnit());
        if (intervalUnit == null || task.getInterval() == null) {
            return base;
        }
        String repeat = INTERVAL_MINUTES.equals(intervalUnit)
                ? "每隔 " + task.getInterval() + " 分钟"
                : "每隔 " + task.getInterval() + " 小时";
        return base + " 起" + repeat + "（至 23:59）";
    }

    private static void applyInterval(ScheduledTask task, String frequency, int hour, int minute,
                                      String intervalUnit, int interval) {
        task.setFrequency(frequency);
        task.setHour(hour);
        task.setMinute(minute);
        task.setIntervalUnit(intervalUnit);
        task.setInterval(interval);
    }

    private static int parseWeekday(String value) {
        int weekday = Integer.parseInt(value);
        return weekday == 0 ? 7 : weekday;
    }

    private static String normalizeIntervalUnit(String value) {
        String unit = trimToNull(value);
        if (unit == null || INTERVAL_NONE.equalsIgnoreCase(unit)) {
            return null;
        }
        unit = unit.toUpperCase();
        if (!INTERVAL_MINUTES.equals(unit) && !INTERVAL_HOURS.equals(unit)) {
            throw new IllegalArgumentException("不支持的重复间隔：" + value);
        }
        return unit;
    }

    private static int requireRange(Integer value, String label, int min, int max) {
        if (value == null) {
            throw new IllegalArgumentException("请填写" + label);
        }
        if (value < min || value > max) {
            throw new IllegalArgumentException(label + "需在 " + min + "-" + max + " 之间");
        }
        return value;
    }

    private static String trimToNull(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }
}
