package cn.czn.agentscope.example.hitlchat.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 供 LLM 调用的车辆宽表问数工具（get/search/stats 三合一入口）。
 * 防幻觉核心：车辆数据只来自 query-statistics 查询结果，LLM 仅负责抽参数与话术；
 * 所有列名/维度/排序均为服务端白名单校验，非法参数报错信息会回显可用值，模型据此自纠重试。
 */
@Slf4j
public class TruckWideTools {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    /** 宽表返回的 ISO 时间，如 2025-10-28T14:38:30.000+0000 */
    private static final Pattern ISO_TIME = Pattern.compile(
            "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?([+-]\\d{4}|Z)");

    private static final DateTimeFormatter ISO_TIME_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSZ");

    private static final DateTimeFormatter ISO_TIME_FORMATTER_NO_MILLIS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ");

    /** 送模型前统一转换为北京时间，避免模型转述成原始 ISO 串 */
    private static final DateTimeFormatter DISPLAY_TIME_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Shanghai"));

    private final TruckWideClient client;
    /** 明细清单送入模型的最大行数 */
    private final int maxListRows;
    /** 统计分组送入模型的最大行数 */
    private final int maxGroupRows;
    /** 办事处全量名称缓存：按办事处分组时用于补齐 0 台办事处 */
    private volatile List<String> bscNameCache = List.of();
    private volatile long bscNameCacheAt;

    public TruckWideTools(TruckWideClient client, int maxListRows, int maxGroupRows) {
        this.client = client;
        this.maxListRows = maxListRows;
        this.maxGroupRows = maxGroupRows;
    }

    // ==================== 工具一：单车详情 ====================

    @Tool(name = "truck_wide_get",
            description = "查询单台车的宽表台账记录。用户提供车辆ID、销售单号或订单号时调用；"
                    + "单台车完整信息、车辆档案、时间节点、生命周期等需求，优先调用 query_truck_by_cjh，不要用本工具。"
                    + "本工具仅在 query_truck_by_cjh 返回空结果/失败后复核，或用户明确要求宽表台账字段时使用。"
                    + "标识判断：纯数字→truckId；8 位字母数字→车架号 cjh（如 SP839759）；17 位字母数字→VIN vin（如 LZZ1BAGB5SP839759）；"
                    + "12 位字母数字→订单号 orderCode（如 QZZQ25010180）；销售单号→salesBillCode；仍不确定时向用户确认类型，不要猜。"
                    + "车架号、VIN 传原话即可（服务端自动去空格转大写）。"
                    + "查不到时返回 404，如实告知用户即可，不要编造车辆信息。")
    public String truckWideGet(
            @ToolParam(name = "truckId", required = false, description = "车辆ID") Long truckId,
            @ToolParam(name = "vin", required = false, description = "VIN 码") String vin,
            @ToolParam(name = "cjh", required = false, description = "8 位内部车架号（如 SP839759）或 17 位 VIN") String cjh,
            @ToolParam(name = "salesBillCode", required = false, description = "销售单号") String salesBillCode,
            @ToolParam(name = "orderCode", required = false, description = "订单号") String orderCode,
            @ToolParam(name = "orderSequence", required = false, description = "订单序号（orderCode 定位一台车时必传）") Long orderSequence) {
        Map<String, Object> ident = new LinkedHashMap<>();
        putIfNotNull(ident, "truck_id", truckId);
        putIfNotBlank(ident, "vin", vin);
        putIfNotBlank(ident, "cjh", cjh);
        putIfNotBlank(ident, "sales_bill_code", salesBillCode);
        putIfNotBlank(ident, "order_code", orderCode);
        putIfNotNull(ident, "order_sequence", orderSequence);
        if (ident.isEmpty()) {
            return "定位参数缺失：请向用户索要 车辆ID/VIN/车架号/销售单号/订单号 中的至少一个。";
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "detail");
        body.put("ident", ident);
        Map<String, Object> resp = client.query(body);
        if (code(resp) != 0) {
            return failText(resp);
        }
        Object data = resp.get("data");
        if (data instanceof List) {
            List<Map<String, Object>> rows = castRows(data);
            if (rows.isEmpty()) {
                return "未找到对应车辆。如实告知用户，并建议核对车架号/单号是否有误。";
            }
            StringBuilder sb = new StringBuilder("该销售单号对应 ").append(rows.size()).append(" 台车：\n");
            for (Map<String, Object> row : rows) {
                sb.append(profile(row)).append('\n');
            }
            return sb.toString();
        }
        if (data instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> row = (Map<String, Object>) data;
            return "【车辆档案】\n" + profile(row);
        }
        return "未找到对应车辆。";
    }

    // ==================== 工具二：明细清单 ====================

    @Tool(name = "truck_wide_search",
            description = "分页查询车辆明细清单。用户要车辆列表、翻页看明细、列出台账时调用；"
                    + "数量/汇总/分布/排名类问题不要用本工具（改用 truck_wide_stats）。"
                    + "车辆类别、状态等筛选值传用户原话即可（服务端做同义词扩展）；办事处/经销商网络必须传完整名称（精确匹配）。"
                    + "返回总数与车辆摘要行。")
    public String truckWideSearch(
            @ToolParam(name = "vehicleCategory", required = false, description = "车辆类别，多个用英文逗号分隔，如 柴油重卡,纯电动重卡") String vehicleCategory,
            @ToolParam(name = "strain", required = false, description = "品系，如 豪沃/悍将/统帅") String strain,
            @ToolParam(name = "energyType", required = false, description = "能源类型，如 柴油/纯电/燃气") String energyType,
            @ToolParam(name = "emissionStandard", required = false, description = "排放标准，如 国六") String emissionStandard,
            @ToolParam(name = "driveForm", required = false, description = "驱动形式，如 4X2/6X4") String driveForm,
            @ToolParam(name = "truckStatusName", required = false,
                    description = "车辆状态中文名，多个逗号分隔（办事处审核/销管审批/已排产/已上线/济南入库/济南出库/经销商库入库/经销商买断/经销商实销/退车/撤销订单等）") String truckStatusName,
            @ToolParam(name = "salesStatusName", required = false,
                    description = "销售状态中文名，多个逗号分隔（未买断/实销/买断/共享）") String salesStatusName,
            @ToolParam(name = "bscName", required = false, description = "办事处全称（精确匹配，如“长春办事处”，不要只传“长春”）") String bscName,
            @ToolParam(name = "dealerBranchName", required = false, description = "经销商网络全称（精确匹配）") String dealerBranchName,
            @ToolParam(name = "flagRealSale", required = false, description = "已实销标记 1=是 0=否") Integer flagRealSale,
            @ToolParam(name = "flagInvoice", required = false, description = "已开票标记 1=是 0=否") Integer flagInvoice,
            @ToolParam(name = "flagNewEnergy", required = false, description = "新能源标记 1=是 0=否") Integer flagNewEnergy,
            @ToolParam(name = "flagOrderCancel", required = false, description = "订单已取消标记 1=是 0=否") Integer flagOrderCancel,
            @ToolParam(name = "flagReturnTruck", required = false, description = "退车标记 1=是 0=否") Integer flagReturnTruck,
            @ToolParam(name = "isBook", required = false, description = "打订车标记 1=是 0=否") Integer isBook,
            @ToolParam(name = "priceMin", required = false, description = "最低价格（元）") Double priceMin,
            @ToolParam(name = "priceMax", required = false, description = "最高价格（元）") Double priceMax,
            @ToolParam(name = "dateField", required = false,
                    description = "时间轴字段：book_date 订车时间/book 订车标记/cancel_book_date 取消订车时间/order_create 订单提报下单/order_create_date 订单提报时间/order_approve 审批/jinan_out 济南出库/dealer_in 经销商入库/real_sale 实销/invoice 开票/buyout 买断/settlement 结算") String dateField,
            @ToolParam(name = "dateStart", required = false, description = "开始日期，如 2026-01-01 / 2026年1月") String dateStart,
            @ToolParam(name = "dateEnd", required = false, description = "结束日期") String dateEnd,
            @ToolParam(name = "fields", required = false,
                    description = "返回字段分组，逗号分隔：basic 默认/status 状态与标记/order 订单/config 配置/lifecycle 全部日期/real_sale 实销信息") String fields,
            @ToolParam(name = "page", required = false, description = "页码，默认 1") Integer page,
            @ToolParam(name = "pageSize", required = false, description = "每页条数，上限 200，默认 20") Integer pageSize,
            @ToolParam(name = "orderBy", required = false,
                    description = "排序字段（order_create_date/jinan_out_date/dealer_in_date/real_sale_date/invoice_date/truck_price/cjh/order_code 等），默认 order_create_date 倒序") String orderBy,
            @ToolParam(name = "orderDir", required = false, description = "ASC/DESC，默认 DESC") String orderDir,
            @ToolParam(name = "extraFiltersJson", required = false,
                    description = "其余筛选条件的 JSON 对象，如 {\"business_mode\":[\"买断\"],\"vin\":[\"LZZ...\"],\"order_status_name\":[\"销管部审核通过\"]}；仅在上述参数覆盖不到时使用") String extraFiltersJson) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "list");
        Map<String, Object> filters = buildFilters(vehicleCategory, strain, energyType, emissionStandard, driveForm,
                truckStatusName, salesStatusName, bscName, dealerBranchName,
                flagRealSale, flagInvoice, flagNewEnergy, flagOrderCancel, flagReturnTruck, isBook,
                extraFiltersJson);
        if (!filters.isEmpty()) {
            body.put("filters", filters);
        }
        putIfNotNull(body, "price_min", priceMin);
        putIfNotNull(body, "price_max", priceMax);
        Map<String, Object> range = buildRange(dateField, dateStart, dateEnd);
        if (range != null) {
            body.put("date_range", range);
        }
        List<String> fieldList = split(fields);
        if (!fieldList.isEmpty()) {
            body.put("fields", fieldList);
        }
        putIfNotNull(body, "page", page);
        putIfNotNull(body, "page_size", pageSize);
        putIfNotBlank(body, "order_by", orderBy);
        putIfNotBlank(body, "order_dir", orderDir);
        return execList(body, bscName);
    }

    // ==================== 工具三：分组统计 ====================

    @Tool(name = "truck_wide_stats",
            description = "分组统计：数量、金额汇总、分布、排名、按月趋势等聚合问题的首选工具。"
                    + "筛选条件结构与 truck_wide_search 一致；groupBy 传 1~3 个分组维度（逗号分隔）；"
                    + "不传 groupBy 时返回总台数。只按办事处（bsc_name）分组且未限定办事处时，"
                    + "会自动补齐台账中出现过但没有数据的办事处（0 台），需完整列出。"
                    + "做趋势/按月统计时 groupBy 用月份维度（如 real_sale_month），"
                    + "dateField 必须选同一业务轴（如实销趋势用 real_sale）。")
    public String truckWideStats(
            @ToolParam(name = "groupBy", required = false,
                    description = "分组维度，逗号分隔最多 3 个，可选：bsc_name 办事处/dealer_branch_name 经销商网络/vehicle_category 类别/strain 品系/brand 品牌/energy_type 能源/emission_standard 排放/drive_form 驱动/veh_type 车型/plan_refit_classify 改装分类/business_mode 业务模式/share_type 共享类型/truck_status_name 车辆状态/sales_status_name 销售状态/order_status_name 订单状态/sales_bill_status_name 销售单状态/refit_factory_name 改装厂/gearbox_category 变速箱/cab_form 驾驶室/tank_category_value 上装/approve_month 审批月/jinan_out_month 济南出库月/real_sale_month 实销月/invoice_month 开票月/approve_year/jinan_out_year/real_sale_year/invoice_year") String groupBy,
            @ToolParam(name = "metrics", required = false,
                    description = "金额指标，逗号分隔可选：sum_truck_price 车价合计/avg_truck_price 均价/sum_invoice_price 开票金额合计/sum_pay_amount 回款合计") String metrics,
            @ToolParam(name = "vehicleCategory", required = false, description = "车辆类别，多个用英文逗号分隔") String vehicleCategory,
            @ToolParam(name = "strain", required = false, description = "品系") String strain,
            @ToolParam(name = "energyType", required = false, description = "能源类型") String energyType,
            @ToolParam(name = "emissionStandard", required = false, description = "排放标准") String emissionStandard,
            @ToolParam(name = "driveForm", required = false, description = "驱动形式") String driveForm,
            @ToolParam(name = "truckStatusName", required = false, description = "车辆状态中文名，多个逗号分隔") String truckStatusName,
            @ToolParam(name = "salesStatusName", required = false, description = "销售状态中文名，多个逗号分隔") String salesStatusName,
            @ToolParam(name = "bscName", required = false, description = "办事处全称（精确匹配，如“长春办事处”，不要只传“长春”）") String bscName,
            @ToolParam(name = "dealerBranchName", required = false, description = "经销商网络全称（精确匹配）") String dealerBranchName,
            @ToolParam(name = "flagRealSale", required = false, description = "已实销标记 1=是 0=否") Integer flagRealSale,
            @ToolParam(name = "flagInvoice", required = false, description = "已开票标记 1=是 0=否") Integer flagInvoice,
            @ToolParam(name = "flagNewEnergy", required = false, description = "新能源标记 1=是 0=否") Integer flagNewEnergy,
            @ToolParam(name = "flagOrderCancel", required = false, description = "订单已取消标记 1=是 0=否") Integer flagOrderCancel,
            @ToolParam(name = "flagReturnTruck", required = false, description = "退车标记 1=是 0=否") Integer flagReturnTruck,
            @ToolParam(name = "isBook", required = false, description = "打订车标记 1=是 0=否") Integer isBook,
            @ToolParam(name = "priceMin", required = false, description = "最低价格（元）") Double priceMin,
            @ToolParam(name = "priceMax", required = false, description = "最高价格（元）") Double priceMax,
            @ToolParam(name = "dateField", required = false,
                    description = "时间轴字段：book_date 订车时间/book 订车标记/cancel_book_date 取消订车时间/order_create 订单提报下单/order_create_date 订单提报时间/order_approve 审批/jinan_out 济南出库/dealer_in 经销商入库/real_sale 实销/invoice 开票/buyout 买断/settlement 结算") String dateField,
            @ToolParam(name = "dateStart", required = false, description = "开始日期") String dateStart,
            @ToolParam(name = "dateEnd", required = false, description = "结束日期") String dateEnd,
            @ToolParam(name = "extraFiltersJson", required = false,
                    description = "其余筛选条件的 JSON 对象；仅在上述参数覆盖不到时使用") String extraFiltersJson) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "stats");
        Map<String, Object> filters = buildFilters(vehicleCategory, strain, energyType, emissionStandard, driveForm,
                truckStatusName, salesStatusName, bscName, dealerBranchName,
                flagRealSale, flagInvoice, flagNewEnergy, flagOrderCancel, flagReturnTruck, isBook,
                extraFiltersJson);
        if (!filters.isEmpty()) {
            body.put("filters", filters);
        }
        putIfNotNull(body, "price_min", priceMin);
        putIfNotNull(body, "price_max", priceMax);
        Map<String, Object> range = buildRange(dateField, dateStart, dateEnd);
        if (range != null) {
            body.put("date_range", range);
        }
        List<String> groupByList = split(groupBy);
        if (!groupByList.isEmpty()) {
            body.put("group_by", groupByList);
        }
        List<String> metricList = split(metrics);
        if (!metricList.isEmpty()) {
            Map<String, Boolean> metricMap = new LinkedHashMap<>();
            for (String m : metricList) {
                metricMap.put(m, true);
            }
            body.put("metrics", metricMap);
        }
        return execStats(body, bscName);
    }

    // ==================== 执行与结果组装 ====================

    private String execList(Map<String, Object> body, String bscName) {
        Map<String, Object> resp = client.query(body);
        if (code(resp) != 0) {
            return failText(resp);
        }
        if (dataTotal(resp, "total") == 0 && bscName != null && !bscName.isBlank()) {
            List<String> all = queryBscNames(body);
            List<String> hits = matchBscNames(all, bscName);
            if (!hits.isEmpty()) {
                resp = client.query(withBscName(body, hits));
                if (code(resp) != 0) {
                    return failText(resp);
                }
            } else if (!all.isEmpty()) {
                return bscMissText(bscName, all);
            }
        }
        Object data = resp.get("data");
        if (!(data instanceof Map)) {
            return "查询成功但未返回数据。";
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> dataMap = (Map<String, Object>) data;
        long total = dataMap.get("total") instanceof Number n ? n.longValue() : 0;
        if (total == 0) {
            return "查询成功：共 0 台。如实告知用户没查到，并建议放宽条件（时间轴/状态/类别）。";
        }
        List<Map<String, Object>> rows = castRows(dataMap.get("rows"));
        StringBuilder sb = new StringBuilder("【查询结果】共 ").append(total).append(" 台")
                .append("（第 ").append(dataMap.get("page")).append(" 页 / 每页 ")
                .append(dataMap.get("page_size")).append("）。");
        if (total > rows.size()) {
            sb.append("以下为最近更新的 ").append(Math.min(rows.size(), maxListRows)).append(" 台：\n");
        } else {
            sb.append('\n');
        }
        int shown = 0;
        for (Map<String, Object> row : rows) {
            if (shown >= maxListRows) {
                sb.append("…其余 ").append(rows.size() - maxListRows).append(" 台未列出，需要时请翻页。\n");
                break;
            }
            sb.append(profile(row)).append('\n');
            shown++;
        }
        return sb.toString();
    }

    private String execStats(Map<String, Object> body, String bscName) {
        Map<String, Object> resp = client.query(body);
        if (code(resp) != 0) {
            return failText(resp);
        }
        if (dataTotal(resp, "total_rows") == 0 && bscName != null && !bscName.isBlank()) {
            List<String> all = queryBscNames(body);
            List<String> hits = matchBscNames(all, bscName);
            if (!hits.isEmpty()) {
                resp = client.query(withBscName(body, hits));
                if (code(resp) != 0) {
                    return failText(resp);
                }
            } else if (!all.isEmpty()) {
                return bscMissText(bscName, all);
            }
        }
        Object data = resp.get("data");
        if (!(data instanceof Map)) {
            return "查询成功但未返回数据。";
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> dataMap = (Map<String, Object>) data;
        long total = dataMap.get("total_rows") instanceof Number n ? n.longValue() : 0;
        List<Map<String, Object>> groups = castRows(dataMap.get("groups"));
        if (isBscOnlyGrouping(body)) {
            groups = fillMissingBsc(groups);
        }
        StringBuilder sb = new StringBuilder("【统计结果】符合条件的共 ").append(total).append(" 台，分组 ").append(groups.size()).append(" 组：\n");
        int shown = 0;
        for (Map<String, Object> g : groups) {
            if (shown >= maxGroupRows) {
                sb.append("…其余 ").append(groups.size() - maxGroupRows).append(" 组未列出，建议收窄条件或减少分组维度。\n");
                break;
            }
            sb.append(groupLine(g)).append('\n');
            shown++;
        }
        if (Boolean.TRUE.equals(dataMap.get("truncated"))) {
            sb.append("注意：分组已达服务端 1000 行上限，结果不完整。\n");
        }
        return sb.toString();
    }

    /** 仅按办事处分组且未限定办事处时，才需要补齐无数据的办事处 */
    private static boolean isBscOnlyGrouping(Map<String, Object> body) {
        if (!List.of("bsc_name").equals(body.get("group_by"))) {
            return false;
        }
        Object filters = body.get("filters");
        return !(filters instanceof Map<?, ?> map && map.containsKey("bsc_name"));
    }

    /** 把台账中出现过但本次结果没有的办事处补为 0 台，排在有数据的办事处之后 */
    private List<Map<String, Object>> fillMissingBsc(List<Map<String, Object>> groups) {
        List<String> all = allBscNames();
        if (all.isEmpty()) {
            return groups;
        }
        Set<String> present = new HashSet<>();
        for (Map<String, Object> group : groups) {
            Object value = group.get("bsc_name");
            if (value != null) {
                present.add(String.valueOf(value));
            }
        }
        List<Map<String, Object>> merged = new ArrayList<>(groups);
        all.stream()
                .filter(name -> !present.contains(name))
                .sorted()
                .forEach(name -> {
                    Map<String, Object> zero = new LinkedHashMap<>();
                    zero.put("bsc_name", name);
                    zero.put("count", 0);
                    merged.add(zero);
                });
        return merged;
    }

    /** 台账近 3 年出现过的办事处名称，10 分钟内复用缓存 */
    private List<String> allBscNames() {
        long now = System.currentTimeMillis();
        if (now - bscNameCacheAt < 10 * 60 * 1000L) {
            return bscNameCache;
        }
        synchronized (this) {
            now = System.currentTimeMillis();
            if (now - bscNameCacheAt < 10 * 60 * 1000L) {
                return bscNameCache;
            }
            List<String> names = fetchAllBscNames();
            if (!names.isEmpty()) {
                bscNameCache = names;
                bscNameCacheAt = now;
            }
            return names;
        }
    }

    private List<String> fetchAllBscNames() {
        Map<String, Object> probe = new LinkedHashMap<>();
        probe.put("type", "stats");
        Map<String, Object> range = new LinkedHashMap<>();
        range.put("field", "order_create");
        range.put("start", LocalDate.now().minusYears(3).plusDays(1).toString());
        range.put("end", LocalDate.now().toString());
        probe.put("date_range", range);
        probe.put("group_by", List.of("bsc_name"));
        Map<String, Object> resp = client.query(probe);
        if (code(resp) != 0) {
            log.warn("[TruckWide] 查询办事处清单失败: {}", resp.get("msg"));
            return List.of();
        }
        Object data = resp.get("data");
        if (!(data instanceof Map)) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (Map<String, Object> group : castRows(((Map<?, ?>) data).get("groups"))) {
            Object value = group.get("bsc_name");
            if (value != null && !String.valueOf(value).isBlank()) {
                names.add(String.valueOf(value));
            }
        }
        return names;
    }

    // ==================== 请求构建 ====================

    private Map<String, Object> buildFilters(String vehicleCategory, String strain, String energyType,
                                             String emissionStandard, String driveForm,
                                             String truckStatusName, String salesStatusName,
                                             String bscName, String dealerBranchName,
                                             Integer flagRealSale, Integer flagInvoice, Integer flagNewEnergy,
                                             Integer flagOrderCancel, Integer flagReturnTruck, Integer isBook,
                                             String extraFiltersJson) {
        Map<String, Object> filters = new LinkedHashMap<>();
        putMulti(filters, "vehicle_category", vehicleCategory);
        putMulti(filters, "strain", strain);
        putMulti(filters, "energy_type", energyType);
        putMulti(filters, "emission_standard", emissionStandard);
        putMulti(filters, "drive_form", driveForm);
        putMulti(filters, "truck_status_name", truckStatusName);
        putMulti(filters, "sales_status_name", salesStatusName);
        putBscFilter(filters, bscName);
        putMulti(filters, "dealer_branch_name", dealerBranchName);
        putFlag(filters, "flag_real_sale", flagRealSale);
        putFlag(filters, "flag_invoice", flagInvoice);
        putFlag(filters, "flag_new_energy", flagNewEnergy);
        putFlag(filters, "flag_order_cancel", flagOrderCancel);
        putFlag(filters, "flag_return_truck", flagReturnTruck);
        putFlag(filters, "is_book", isBook);
        if (extraFiltersJson != null && !extraFiltersJson.isBlank()) {
            try {
                Map<String, Object> extra = OBJECT_MAPPER.readValue(extraFiltersJson,
                        new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
                        });
                for (Map.Entry<String, Object> e : extra.entrySet()) {
                    Object v = e.getValue();
                    if (v == null || "".equals(v)) {
                        continue;
                    }
                    // JSON 里的逗号分隔串同样拆为数组，与显式参数口径一致
                    if (v instanceof String s && s.contains(",") && !isFlagKey(e.getKey())) {
                        filters.put(e.getKey(), split(s));
                    } else {
                        filters.put(e.getKey(), v);
                    }
                }
            } catch (Exception e) {
                log.warn("[TruckWide] extraFiltersJson 解析失败: {}", e.getMessage());
            }
        }
        return filters;
    }

    private Map<String, Object> buildRange(String dateField, String dateStart, String dateEnd) {
        boolean hasStart = dateStart != null && !dateStart.isBlank();
        boolean hasEnd = dateEnd != null && !dateEnd.isBlank();
        if (!hasStart && !hasEnd) {
            return null;
        }
        Map<String, Object> range = new LinkedHashMap<>();
        if (dateField != null && !dateField.isBlank()) {
            range.put("field", dateField.trim());
        }
        if (hasStart) {
            range.put("start", dateStart.trim());
        }
        if (hasEnd) {
            range.put("end", dateEnd.trim());
        }
        return range;
    }

    // ==================== 结果渲染 ====================

    /** 车辆行摘要：仅取关键列，按稳定顺序拼 k=v 行 */
    private String profile(Map<String, Object> row) {
        String[] keys = {
                "truck_id", "order_code", "sales_bill_code", "cjh", "vin",
                "bsc_name", "dealer_branch_name", "vehicle_category", "strain", "energy_type",
                "emission_standard", "drive_form", "truck_status_name", "sales_status_name",
                "truck_price", "invoice_price", "pay_amount",
                "order_create_date", "jinan_out_date", "dealer_in_date", "real_sale_date", "invoice_date",
                "is_book", "flag_real_sale"};
        StringBuilder sb = new StringBuilder();
        for (String k : keys) {
            Object v = row.get(k);
            if (v == null || "".equals(v)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append("，");
            }
            sb.append(k).append('=').append(displayValue(v));
        }
        return sb.length() == 0 ? "(无摘要字段)" : sb.toString();
    }

    /**
     * 宽表返回的时间（如 2025-10-28T14:38:30.000+0000）统一转为北京时间，
     * 其它值原样输出，避免模型把原始 ISO 串直接转述给用户。
     */
    private String displayValue(Object value) {
        if (value == null) {
            return "";
        }
        String text = String.valueOf(value);
        if (!ISO_TIME.matcher(text).matches()) {
            return text;
        }
        for (DateTimeFormatter formatter : List.of(ISO_TIME_FORMATTER, ISO_TIME_FORMATTER_NO_MILLIS)) {
            try {
                return DISPLAY_TIME_FORMATTER.format(OffsetDateTime.parse(text, formatter));
            } catch (Exception ignored) {
                // 尝试下一种格式
            }
        }
        log.debug("[TruckWide] 时间格式化失败，保留原始值: {}", text);
        return text;
    }

    /** 统计组行：维度值 + count + 金额指标 */
    private String groupLine(Map<String, Object> g) {
        StringBuilder sb = new StringBuilder();
        List<String> metricKeys = Arrays.asList("sum_truck_price", "avg_truck_price", "sum_invoice_price", "sum_pay_amount");
        for (Map.Entry<String, Object> e : g.entrySet()) {
            String k = e.getKey();
            Object v = e.getValue();
            if (v == null || "count".equals(k)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(" / ");
            }
            sb.append(v);
        }
        if (sb.length() == 0) {
            sb.append("合计");
        }
        sb.append("：").append(g.get("count") == null ? 0 : g.get("count")).append(" 台");
        for (String mk : metricKeys) {
            Object v = g.get(mk);
            if (v != null) {
                sb.append("，").append(mk).append('=').append(v);
            }
        }
        return sb.toString();
    }

    private String failText(Map<String, Object> resp) {
        Object msg = resp.get("msg");
        return "查询失败：" + (msg == null ? "未知错误" : msg)
                + "\n（参数报错时 msg 会回显可用值，请按提示修正后重试一次；重试仍失败再告知用户）";
    }

    /** 办事处过滤：服务端为精确匹配；模型只传简称时补充“办事处”全称一起按 IN 查询 */
    private static void putBscFilter(Map<String, Object> filters, String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        List<String> values = new ArrayList<>(split(value));
        for (String v : new ArrayList<>(values)) {
            if (!v.endsWith("办事处")) {
                String full = v + "办事处";
                if (!values.contains(full)) {
                    values.add(full);
                }
            }
        }
        filters.put("bsc_name", values.size() == 1 ? values.get(0) : values);
    }

    /** 0 结果时用同一时间/其他条件反查 bsc_name 的真实枚举值 */
    private List<String> queryBscNames(Map<String, Object> body) {
        Map<String, Object> probe = new LinkedHashMap<>();
        probe.put("type", "stats");
        Object sourceFilters = body.get("filters");
        if (sourceFilters instanceof Map) {
            Map<String, Object> filters = new LinkedHashMap<>();
            ((Map<?, ?>) sourceFilters).forEach((k, v) -> {
                if (!"bsc_name".equals(String.valueOf(k))) {
                    filters.put(String.valueOf(k), v);
                }
            });
            if (!filters.isEmpty()) {
                probe.put("filters", filters);
            }
        }
        copyIfPresent(body, probe, "date_range");
        copyIfPresent(body, probe, "price_min");
        copyIfPresent(body, probe, "price_max");
        probe.put("group_by", List.of("bsc_name"));
        Map<String, Object> resp = client.query(probe);
        if (code(resp) != 0) {
            return List.of();
        }
        Object data = resp.get("data");
        if (!(data instanceof Map)) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (Map<String, Object> group : castRows(((Map<?, ?>) data).get("groups"))) {
            Object value = group.get("bsc_name");
            if (value != null && !String.valueOf(value).isBlank()) {
                names.add(String.valueOf(value));
            }
        }
        return names;
    }

    /** 按去除“办事处”后的名称做包含匹配，兼容模型只传简称的情况 */
    private static List<String> matchBscNames(List<String> all, String input) {
        String needle = normalizeBsc(input);
        List<String> hits = new ArrayList<>();
        if (needle.isEmpty()) {
            return hits;
        }
        for (String name : all) {
            String normalized = normalizeBsc(name);
            if (normalized.contains(needle) || needle.contains(normalized)) {
                hits.add(name);
            }
        }
        return hits;
    }

    private static String normalizeBsc(String value) {
        return value == null ? "" : value.replace("办事处", "").replaceAll("\\s+", "");
    }

    /** 办事处名无法匹配时回显可选名称，避免模型直接下“0 台”结论 */
    private static String bscMissText(String input, List<String> all) {
        List<String> shown = all.size() > 50 ? all.subList(0, 50) : all;
        return "未找到名称匹配“" + input + "”的办事处，共 0 台。当前条件下的办事处有："
                + String.join("、", shown) + "。请确认办事处全称后重试。";
    }

    private static Map<String, Object> withBscName(Map<String, Object> body, List<String> names) {
        Map<String, Object> retry = new LinkedHashMap<>(body);
        Map<String, Object> filters = new LinkedHashMap<>();
        Object sourceFilters = body.get("filters");
        if (sourceFilters instanceof Map) {
            ((Map<?, ?>) sourceFilters).forEach((k, v) -> filters.put(String.valueOf(k), v));
        }
        filters.put("bsc_name", names.size() == 1 ? names.get(0) : names);
        retry.put("filters", filters);
        return retry;
    }

    private static long dataTotal(Map<String, Object> resp, String key) {
        Object data = resp.get("data");
        if (data instanceof Map) {
            Object value = ((Map<?, ?>) data).get(key);
            if (value instanceof Number n) {
                return n.longValue();
            }
        }
        return -1;
    }

    private static void copyIfPresent(Map<String, Object> from, Map<String, Object> to, String key) {
        Object value = from.get(key);
        if (value != null) {
            to.put(key, value);
        }
    }

    // ==================== 工具方法 ====================

    private static int code(Map<String, Object> resp) {
        return resp.get("code") instanceof Number n ? n.intValue() : -1;
    }

    private static List<Map<String, Object>> castRows(Object data) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (data instanceof List) {
            for (Object o : (List<?>) data) {
                if (o instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> row = (Map<String, Object>) o;
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    private static List<String> split(String value) {
        List<String> out = new ArrayList<>();
        if (value == null || value.isBlank()) {
            return out;
        }
        for (String s : value.split("[,，]")) {
            if (!s.trim().isEmpty()) {
                out.add(s.trim());
            }
        }
        return out;
    }

    private static void putIfNotNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private static void putIfNotBlank(Map<String, Object> map, String key, String value) {
        if (value != null && !value.isBlank()) {
            map.put(key, value.trim());
        }
    }

    /** 多值筛选：逗号分隔拆为数组（服务端数组=IN），单值直接传标量 */
    private static void putMulti(Map<String, Object> filters, String key, String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        List<String> values = split(value);
        if (values.size() == 1) {
            filters.put(key, values.get(0));
        } else if (!values.isEmpty()) {
            filters.put(key, values);
        }
    }

    private static void putFlag(Map<String, Object> filters, String key, Integer value) {
        if (value != null) {
            filters.put(key, value);
        }
    }

    private static boolean isFlagKey(String key) {
        return key.startsWith("flag_") || "is_book".equals(key) || "is_accident".equals(key)
                || "special_flag".equals(key);
    }
}
