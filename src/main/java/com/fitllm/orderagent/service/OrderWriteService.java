package com.fitllm.orderagent.service;

import com.fitllm.orderagent.cache.StatsCacheService;
import com.fitllm.orderagent.common.ConflictException;
import com.fitllm.orderagent.domain.entity.OmsOrder;
import com.fitllm.orderagent.domain.vo.OrderReplay;
import com.fitllm.orderagent.domain.vo.ProductSnapshot;
import com.fitllm.orderagent.mapper.OrderWriteMapper;
import com.fitllm.orderagent.security.MerchantContextHolder;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;

/**
 * 订单写入服务（完整后端写链路：声明式事务 + 原子条件扣库存防超卖 + 幂等防重 + 事务提交后精准失效缓存）。
 */
@Service
public class OrderWriteService {

    private static final DateTimeFormatter SN_FMT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final OrderWriteMapper orderWriteMapper;
    private final StatsCacheService statsCacheService;

    public OrderWriteService(OrderWriteMapper orderWriteMapper,
                             StatsCacheService statsCacheService) {
        this.orderWriteMapper = orderWriteMapper;
        this.statsCacheService = statsCacheService;
    }

    public record CreateOrderCommand(
            String idempotencyKey,
            Long productId,
            Integer quantity,
            String memberUsername,
            LocalDateTime createTime
    ) {}

    public record CreateOrderResult(
            long orderId,
            String orderSn,
            long merchantId,
            BigDecimal payAmount,
            boolean idempotentReplay
    ) {}

    /**
     * 创建待发货订单（status = 1）：
     * 1. 强校验参数（含用户名长度上限 64）与服务端授权 merchantId；
     * 2. 先查幂等键（配合数据库 uk_order_merchant_idempotency 唯一索引双保险防重，并发冲突返回 409 Conflict）；
     * 3. 插入订单占用幂等键，取回生成的主键；
     * 4. 条件扣减库存并写入明细，任一步失败都会回滚整个事务；
     * 5. 注册 afterCommit 回调：仅在数据库事务真正提交后才精准失效当前商户统计缓存！
     */
    @Transactional(rollbackFor = Exception.class)
    public CreateOrderResult createOrder(CreateOrderCommand cmd) {
        long merchantId = MerchantContextHolder.getMerchantId();
        validateCommand(cmd);

        String idemKey = cmd.idempotencyKey().trim();
        List<OrderReplay> rows = orderWriteMapper.selectByIdempotencyKey(merchantId, idemKey);
        if (!rows.isEmpty()) {
            OrderReplay existing = rows.get(0);
            // 未传时间时复用首单时间，显式时间按数据库的秒精度比较。
            if (rows.size() != 1 || !cmd.productId().equals(existing.productId())
                    || !cmd.quantity().equals(existing.quantity())
                    || !cmd.memberUsername().trim().equals(existing.memberUsername())
                    || (cmd.createTime() != null && !cmd.createTime().withNano(0).equals(existing.createTime()))) {
                throw new ConflictException("该幂等键已用于其他下单参数，请核对原请求");
            }
            return new CreateOrderResult(
                    existing.orderId(), existing.orderSn(), merchantId, existing.payAmount(), true);
        }

        ProductSnapshot product = orderWriteMapper.selectProductForOrder(merchantId, cmd.productId());
        if (product == null) {
            throw new IllegalArgumentException("商品不存在或不属于当前商户：productId=" + cmd.productId());
        }


        BigDecimal unitPrice = product.getPrice();
        String productName = product.getName();
        String categoryName = product.getCategoryName();
        BigDecimal totalAmount = unitPrice.multiply(BigDecimal.valueOf(cmd.quantity()));
        LocalDateTime orderTime = (cmd.createTime() != null ? cmd.createTime() : LocalDateTime.now()).withNano(0);
        String orderSn = "ORD" + orderTime.format(SN_FMT) + UUID.randomUUID().toString().replace("-", "");

        OmsOrder newOrder = new OmsOrder();
        newOrder.setMerchantId(merchantId);
        newOrder.setIdempotencyKey(idemKey);
        newOrder.setOrderSn(orderSn);
        newOrder.setMemberUsername(cmd.memberUsername().trim());
        newOrder.setTotalAmount(totalAmount);
        newOrder.setPayAmount(totalAmount);
        newOrder.setStatus(1);
        newOrder.setDeleteStatus(0);
        newOrder.setCreateTime(orderTime);

        // 在扣库存前争取幂等键，库存不足或明细失败时由同一事务回滚占位订单。
        try {
            if (orderWriteMapper.insertOrder(newOrder) != 1) throw new IllegalStateException("订单写入失败");
        } catch (DuplicateKeyException dupEx) {
            String detail = String.valueOf(dupEx.getMostSpecificCause().getMessage()).toLowerCase(java.util.Locale.ROOT);
            String reason = detail.contains("uk_order_merchant_idempotency") ? "幂等键冲突"
                    : detail.contains("uk_order_sn") ? "订单编号冲突" : "订单唯一约束冲突";
            throw new ConflictException(reason + "，请使用原幂等键重试", dupEx);
        }

        if (newOrder.getId() == null) {
            throw new IllegalStateException("订单写入后未返回生成主键");
        }

        if (orderWriteMapper.deductStockAtomically(merchantId, cmd.productId(), cmd.quantity()) != 1) {
            throw new IllegalArgumentException("商品库存不足，无法下单：productId=" + cmd.productId());
        }
        if (orderWriteMapper.insertOrderItem(
                newOrder.getId(), merchantId, cmd.productId(),
                productName, categoryName, unitPrice, cmd.quantity()) != 1) {
            throw new IllegalStateException("订单明细写入失败");
        }

        // 缓存一致性关键细节：在事务真正提交之后（afterCommit）才精准失效当前商户缓存！
        // 与订单同事务登记，防止提交后进程退出导致失效通知丢失。
        statsCacheService.recordOrderChange(merchantId);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    statsCacheService.evictByMerchant(merchantId);
                }
            });
        } else {
            statsCacheService.evictByMerchant(merchantId);
        }

        return new CreateOrderResult(newOrder.getId(), newOrder.getOrderSn(), merchantId, totalAmount, false);
    }

    public int getProductStock(long productId) {
        long merchantId = MerchantContextHolder.getMerchantId();
        ProductSnapshot product = orderWriteMapper.selectProductForOrder(merchantId, productId);
        if (product == null) {
            throw new IllegalArgumentException("商品不存在或不属于当前商户：productId=" + productId);
        }
        return product.getStock();
    }

    private void validateCommand(CreateOrderCommand cmd) {
        if (cmd == null) {
            throw new IllegalArgumentException("下单参数不能为空");
        }
        if (cmd.idempotencyKey() == null || cmd.idempotencyKey().isBlank() || cmd.idempotencyKey().trim().length() > 64) {
            throw new IllegalArgumentException("必须提供 1~64 字符的幂等键 idempotencyKey");
        }
        if (cmd.productId() == null || cmd.productId() <= 0) {
            throw new IllegalArgumentException("商品 ID 必须为正整数");
        }
        if (cmd.quantity() == null || cmd.quantity() < 1 || cmd.quantity() > 99) {
            throw new IllegalArgumentException("购买数量必须在 1~99 之间");
        }
        if (cmd.memberUsername() == null || cmd.memberUsername().isBlank() || cmd.memberUsername().trim().length() > 64) {
            throw new IllegalArgumentException("下单会员用户名长度必须在 1~64 字符之间");
        }
    }
}
