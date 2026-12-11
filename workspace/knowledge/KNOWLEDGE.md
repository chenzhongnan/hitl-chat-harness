# 企业知识与数据字典

本文件是 Harness 工作区知识库入口，回答业务口径、字段含义、系统能力问题时优先参考。

## 1. 车辆台账（宽表）

### 1.1 查询入口

| 工具 | 适用场景 |
| --- | --- |
| `truck_wide_get` | 单车档案：车辆ID / VIN / 车架号 / 销售单号 / 订单号 |
| `truck_wide_search` | 明细清单、分页、排序、按多条件筛选 |
| `truck_wide_stats` | 数量、金额汇总、分布、排名、趋势等统计 |

### 1.2 时间轴字段 `dateField`

- `order_create`：订车时间（默认时间轴）
- `order_approve`：审批时间
- `jinan_out`：济南出库时间
- `dealer_in`：经销商入库时间
- `real_sale`：实销时间
- `invoice`：开票时间
- `book`：订车标记
- `buyout`：买断
- `settlement`：结算

规则：用户未指定时间轴时默认按订车时间查最近一年；问到开票 / 实销 / 出库 / 入库时，必须显式传对应 `dateField`；单次查询时间跨度最长 3 年。

### 1.3 常用筛选维度

- 车辆类别 `vehicleCategory`：柴油重卡、纯电动重卡等，可逗号分隔多值
- 品系 `strain`：豪沃、悍将、统帅等
- 能源类型 `energyType`：柴油、纯电、燃气等
- 排放标准 `emissionStandard`：国五、国六等
- 驱动形式 `driveForm`：4X2、6X4 等
- 车辆状态 `truckStatusName`：办事处审核、销管审批、已排产、已上线、济南入库、济南出库、经销商库入库、经销商买断、经销商实销、退车、撤销订单等
- 销售状态 `salesStatusName`：未买断、实销、买断、共享
- 办事处 `bscName`、经销商网络 `dealerBranchName`：精确匹配，必须传完整名称（以 `group_by=bsc_name` 返回值为准，如“长春办事处”）
- 标记位：`flagRealSale` 已实销、`flagInvoice` 已开票、`flagNewEnergy` 新能源、`flagOrderCancel` 订单取消、`flagReturnTruck` 退车、`isBook` 打订车
- 价格区间：`priceMin` / `priceMax`（元）

车辆类别、状态等筛选值直接传用户原话，服务端会做同义词与模糊匹配；办事处 / 经销商网络必须传完整名称，不要去掉“办事处”等后缀。

### 1.4 返回字段分组 `fields`

- `basic`：默认基础字段
- `status`：状态与标记
- `order`：订单信息
- `config`：车辆配置
- `lifecycle`：全部生命周期日期
- `real_sale`：实销信息

### 1.5 排序

常用排序字段：`order_create_date`、`jinan_out_date`、`dealer_in_date`、`real_sale_date`、`invoice_date`、`truck_price`、`cjh`、`order_code`；默认按 `order_create_date` 倒序。

## 2. 标识判断

- 订单号通常以 `Q` 开头，如 `QXGQ`、`QZZQ`
- 车架号 / VIN 通常包含 `SP`、`LZZ` 等字母数字串
- 无法判断类型时优先按车架号 `cjh` 传，不要猜成订单号
- 车架号、VIN 直接传原文，服务端自动去空格并转大写

## 3. 系统能力

- MCP 工具：在“MCP 管理”中配置，持久化到 MySQL `hitl_chat` 库，启动或保存后注册到 Agent
- 知识库问答：走 `/api/kbChat/stream`，由上游知识库服务直接回答，不经过本地大模型
- 模型切换：前端可选 `LOCAL`（Ollama）、`DASHSCOPE`（百炼）、`OPENAI`（兼容模式），对应 `.env` 中的配置
- Token：车辆台账与本地系统接口使用独立 Token，未配置或过期时工具会返回鉴权失败提示
- 危险工具：在“工具”面板勾选后，调用前需用户确认；清单保存在 `workspace/dangerous-tools.json`

## 4. 回答口径

- 统计类问题先报总量，再完整列出分组，不要只取前几名
- 明细类问题报总数并摘 3~5 条关键信息
- 历史节点按时间先后用时间轴呈现，只写工具返回中真实存在的节点
- 查询办事处 / 分公司时必须完整列出所有分组，不得自行截断
- 单办事处查询为 0 台、但同口径分组中存在该办事处时，先用全称复核，不得直接下“0 台”结论
- 数据缺失或工具失败时如实说明，禁止编造
