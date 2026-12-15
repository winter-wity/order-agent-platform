package com.fitllm.orderagent.mapper;

import com.fitllm.orderagent.domain.entity.OmsOrder;
import com.fitllm.orderagent.domain.vo.OrderReplay;
import com.fitllm.orderagent.domain.vo.ProductSnapshot;
import org.apache.ibatis.annotations.Param;

import java.math.BigDecimal;
import java.util.List;

/**
 * 订单写入与库存扣减 Mapper（支持事务、幂等防重、useGeneratedKeys 主键回填与原子条件扣库存防超卖）。
 */
public interface OrderWriteMapper {

    /** 按租户+幂等键查询已存在订单 */
    List<OrderReplay> selectByIdempotencyKey(@Param("merchantId") long merchantId,
                                             @Param("idempotencyKey") String idempotencyKey);

    /** 查询指定商户下的强类型商品快照（含单价、名称、类目、当前库存） */
    ProductSnapshot selectProductForOrder(@Param("merchantId") long merchantId,
                                          @Param("productId") long productId);

    /**
     * 原子条件扣减库存（数据库行锁 + stock >= quantity 防超卖，无需应用层先查后改导致并发超卖）。
     * @return 更新行数：1 表示扣减成功，0 表示库存不足或商品不属于当前商户
     */
    int deductStockAtomically(@Param("merchantId") long merchantId,
                              @Param("productId") long productId,
                              @Param("quantity") int quantity);

    /** 插入新订单并通过 JDBC useGeneratedKeys 直接回填 order.id，省去二次回查往返 */
    int insertOrder(OmsOrder order);

    /** 插入订单商品明细 */
    int insertOrderItem(@Param("orderId") long orderId,
                        @Param("merchantId") long merchantId,
                        @Param("productId") long productId,
                        @Param("productName") String productName,
                        @Param("productCategory") String productCategory,
                        @Param("productPrice") BigDecimal productPrice,
                        @Param("productQuantity") int productQuantity);
}
