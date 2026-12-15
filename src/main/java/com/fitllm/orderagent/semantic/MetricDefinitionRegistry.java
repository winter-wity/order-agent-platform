package com.fitllm.orderagent.semantic;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 指标语义注册中心（SuperSonic 风格口径管理）。
 */
@Component
public class MetricDefinitionRegistry {

    private final List<MetricDefinition> definitions;
    private final Map<String, MetricDefinition> index;

    public MetricDefinitionRegistry() {
        this.definitions = List.of(
                new MetricDefinition(
                        "ORDER_COUNT_GMV",
                        "订单量与应付/实付金额汇总",
                        "oms_order",
                        "COUNT(*) 与 COALESCE(SUM(pay_amount), 0)，均单金额 = SUM(pay_amount) / 订单量",
                        "时间口径：按 create_time（下单时间）左闭右开统计；默认 delete_status = 0；强制按服务端授权 merchant_id 隔离；注：待付款(0)/已关闭(4)仅在显式筛选或查全部状态时计入，且当前原型未接入独立退款冲减流水",
                        "统计指定下单时间与状态范围内的订单笔数、pay_amount 汇总及均单金额"
                ),
                new MetricDefinition(
                        "DAILY_ORDER_TREND",
                        "每日订单与金额趋势",
                        "oms_order",
                        "按 CAST(create_time AS DATE) 分组，统计每日订单笔数与 SUM(pay_amount)",
                        "时间口径：按 create_time（下单时间）分组；默认 delete_status = 0；强制按服务端授权 merchant_id 隔离；不含独立退款冲减",
                        "用于折线图展示订单量与 pay_amount 的逐日波动趋势"
                ),
                new MetricDefinition(
                        "TOP_PRODUCTS",
                        "热销商品 TOP N 排行",
                        "oms_order JOIN oms_order_item",
                        "SUM(i.product_quantity) 与 SUM(i.product_price * i.product_quantity)",
                        "按 o.create_time 统计；仅统计当前授权商户未删除订单（o.delete_status = 0），排除已关闭/无效订单（status NOT IN (4, 5)）",
                        "按商品 ID 汇总，使用下单单价估算销售额，名称和品类取区间内最近的订单快照"
                ),
                new MetricDefinition(
                        "CATEGORY_SALES",
                        "按品类统计销量与销售额",
                        "oms_order JOIN oms_order_item",
                        "按 i.product_category 分组，统计 COUNT(DISTINCT o.id)、SUM(i.product_quantity) 与 SUM(i.product_price * i.product_quantity)",
                        "时间口径：按 o.create_time（下单时间）左闭右开过滤；强制按服务端授权 merchant_id 隔离；默认 o.delete_status = 0；排除已关闭(4)/无效(5)订单；销售额为明细估算金额（下单单价×件数，不含优惠券分摊与退款冲减）",
                        "按商品品类维度统计指定月份或日期范围内的订单数、销售件数与估算销售额"
                ),
                new MetricDefinition(
                        "FREE_NL2SQL",
                        "自由受控问数（NL2SQL 兜底）",
                        "白名单表：oms_order, oms_order_item, pms_product",
                        "候选 SELECT SQL 经 JSqlParser 递归 AST 校验与权限改写后，交由独立只读账号（nl2sql_reader）执行",
                        "仅允许单条 SELECT；AST 递归注入 merchant_id 与 oms_order.delete_status = 0；强制 LIMIT <= 100；数据库层最小权限只读账号兜底；3 秒超时熔断",
                        "覆盖预置统计工具未覆盖的长尾探索性查询"
                )
        );
        this.index = this.definitions.stream()
                .collect(Collectors.toMap(MetricDefinition::getCode, Function.identity()));
    }

    public List<MetricDefinition> getAll() {
        return definitions;
    }

    public MetricDefinition getByCode(String code) {
        return index.get(code);
    }

    /** 生成可喂给大模型的语义层 Schema + 指标规则文本 */
    public String buildPromptContext() {
        StringBuilder sb = new StringBuilder();
        sb.append("【数据库白名单表结构】\n");
        sb.append("1. oms_order(id, merchant_id, order_sn, member_username, total_amount, pay_amount, status, delete_status, create_time)\n");
        sb.append("   - status: 0=待付款, 1=待发货, 2=已发货, 3=已完成, 4=已关闭, 5=无效订单\n");
        sb.append("   - delete_status: 0=未删除, 1=已删除\n");
        sb.append("2. oms_order_item(id, order_id, merchant_id, product_id, product_name, product_category, product_price, product_quantity)\n");
        sb.append("3. pms_product(id, merchant_id, name, category_name, price, stock)\n\n");
        sb.append("【统一指标口径】\n");
        for (MetricDefinition def : definitions) {
            sb.append("- ").append(def.getName()).append("（").append(def.getCode()).append("）：")
                    .append(def.getFormula()).append("；规则：").append(def.getDefaultFilters()).append("\n");
        }
        return sb.toString();
    }
}
