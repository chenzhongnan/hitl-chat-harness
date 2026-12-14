# 企业知识与数据字典

本文件是 Harness 工作区知识库入口，回答业务口径、字段含义、系统能力问题时优先参考。

## 1. 车辆台账（宽表）

### 1.1 查询入口

| 工具 | 适用场景 |
| --- | --- |
| `query_truck_by_cjh`（本地 API） | 单台车任意信息（完整信息/档案/详情/时间节点/生命周期/状态轨迹）：8 位内部车架号或 17 位 VIN，优先使用 |
| `truck_wide_get` | 订单号 / 销售单号 / 车辆ID；按台账条件筛选；本地 API 空结果时复核 |
| `truck_wide_search` | 明细清单、分页、排序、按多条件筛选 |
| `truck_wide_stats` | 数量、金额汇总、分布、排名、趋势等统计 |

> 用户提供 8 位内部车架号（如 `SP839759`）或 17 位 VIN（如 `LZZ1BAGB5SP839759`）：无论问完整信息、时间节点、生命周期还是状态，都优先调 `query_truck_by_cjh`，原文传给 `cjh`。
> 用户提供订单号、销售单号、车辆ID，或要求按台账条件筛选：调 `truck_wide_get`。
> 只有本地 API 返回空列表或用户明确要求交叉核实时，才再调 `truck_wide_get`；不要因为出现“时间节点”改走 `truck_wide_get`，也不要默认同时调用两个工具。

> `query_truck_by_cjh` 返回结构中，车辆对象自身的 `price` 才是本车价格；`orders.price`、`orders.chassisPrice`、`orders.selectPrice` 等属于订单级金额（一个订单可能含多台车，如 4 台合计 606880）。展示本车价格时只能取 `price`，不得把订单合计当成本车价格；用户明确问订单金额时才展示订单级金额并注明“订单合计”。

> 模型侧参数统一使用工具 schema 的驼峰命名（如 `groupBy`、`dateStart`、`dateEnd`、`pageSize`）；`group_by` 等下划线名称是上游请求体字段，调用工具时不要使用。

### 1.2 时间轴字段 `dateField`

- `book_date`：订车时间
- `cancel_book_date`：取消订车时间
- `book`：订车标记（仅表示是否订车，不是时间字段）
- `order_create`：订单提报 / 下单操作
- `order_create_date`：订单提报时间 / 下单时间
- `order_approve`：审批时间
- `jinan_out`：济南出库时间
- `dealer_in`：经销商入库时间
- `real_sale`：实销时间
- `invoice`：开票时间
- `buyout`：买断
- `settlement`：结算

规则：订车与订单提报是不同操作——订车时间用 `book_date`，订单提报/下单时间用 `order_create_date`，`order_create` 是订单提报/下单口径，`book` 只是订车标记；两者严禁混用。用户未指定时间轴时服务端默认用 `order_create`（订单提报/下单）查最近一年，问订车时间需显式传 `book_date`；问到开票 / 实销 / 出库 / 入库时，必须显式传对应 `dateField`；单次查询时间跨度最长 3 年。

### 1.3 常用筛选维度

- 车辆类别 `vehicleCategory`：柴油重卡、纯电动重卡等，可逗号分隔多值
- 品系 `strain`：豪沃、悍将、统帅等
- 能源类型 `energyType`：柴油、纯电、燃气等
- 排放标准 `emissionStandard`：国五、国六等
- 驱动形式 `driveForm`：4X2、6X4 等
- 车辆状态 `truckStatusName`：办事处审核、销管审批、已排产、已上线、济南入库、济南出库、经销商库入库、经销商买断、经销商实销、退车、撤销订单等
- 销售状态 `salesStatusName`：未买断、实销、买断、共享
- 办事处 `bscName`、经销商网络 `dealerBranchName`：精确匹配，传用户原始名称；以 `groupBy=bsc_name` / `groupBy=dealer_branch_name` 的返回值为准（如“长春办事处”）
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

企业内部标识规则固定，可按位数与内容判断：

| 类型 | 规则 | 示例 | 传参 |
| --- | --- | --- | --- |
| 车架号（企业内部） | 8 位字母 + 数字 | `SP839759` | `cjh` |
| VIN | 17 位字母 + 数字 | `LZZ1BAGB5SP839759` | `vin` |
| 订单号 | 12 位字母 + 数字 | `QZZQ25010180` | `orderCode` |
| 销售单号 | 以实际单据为准，长短不固定 | — | `salesBillCode` |
| 车辆 ID | 纯数字 | `123456` | `truckId` |

判断顺序：

1. 纯数字 → `truckId`；
2. 8 位字母数字 → 车架号 `cjh`；
3. 17 位字母数字 → VIN `vin`；
4. 12 位字母数字 → 订单号 `orderCode`；
5. 位数或内容不符合以上规则、或用户明确说是“销售单号” → `salesBillCode`；
6. 仍不确定时向用户确认类型，不要猜成订单号。

车架号、VIN、订单号直接传原文，服务端会自动去空格并转大写；订单号可能对应多台车，需要时再按返回结果补 `orderSequence`。

## 3. 系统能力

- MCP 工具：在“MCP 管理”中配置，持久化到 MySQL `hitl_chat` 库，启动或保存后注册到 Agent
- 知识库问答：走 `/api/kbChat/stream`，由上游知识库服务直接回答，不经过本地大模型
- 模型切换：前端可选 `LOCAL`（Ollama）、`DASHSCOPE`（百炼）、`OPENAI`（兼容模式），对应 `.env` 中的配置
- Token：登录认证按类别（`一线通` / `其它`）配置；MCP 按其 `category` 使用对应类别，未配置或过期时工具返回鉴权失败提示，更新后按类别自动重连
- 危险工具：在“工具”面板勾选后，调用前需用户确认；清单保存在 `workspace/dangerous-tools.json`

## 4. 回答口径

- 统计类问题先报总量，再在工具上限内完整列出分组；超过 100 组时说明并建议收窄条件
- 明细类问题报总数并摘 3~5 条关键信息；工具最多向模型展示 10 行，需要更多时翻页
- 历史节点按时间先后用时间轴呈现，只写工具返回中真实存在的节点
- 单办事处查询为 0 台、工具返回候选办事处列表时，用其中的完整名称复核，不得直接下“0 台”结论
- 数据缺失或工具失败时如实说明，禁止编造
