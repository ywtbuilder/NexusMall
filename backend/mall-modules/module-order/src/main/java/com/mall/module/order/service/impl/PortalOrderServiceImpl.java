package com.mall.module.order.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.mall.module.order.dto.OmsOrderDetail;
import com.mall.module.order.entity.OmsOrder;
import com.mall.module.order.entity.OmsOrderItem;
import com.mall.module.order.entity.OmsOrderOperateHistory;
import com.mall.module.order.entity.OmsOrderSetting;
import com.mall.module.order.mapper.OmsOrderItemMapper;
import com.mall.module.order.mapper.OmsOrderMapper;
import com.mall.module.order.mapper.OmsOrderOperateHistoryMapper;
import com.mall.module.order.mapper.OmsOrderSettingMapper;
import com.mall.module.order.service.CheckoutService;
import com.mall.module.order.service.PortalOrderService;

import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@Service
public class PortalOrderServiceImpl implements PortalOrderService {

    private final CheckoutService checkout;
    private final OmsOrderMapper orderMapper;
    private final OmsOrderItemMapper orderItemMapper;
    private final OmsOrderOperateHistoryMapper operateHistoryMapper;
    private final OmsOrderSettingMapper orderSettingMapper;
    private final TransactionTemplate expiryTransaction;
    private static final int EXPIRY_BATCH_SIZE = 100;
    private volatile long expiryCursor;

    public PortalOrderServiceImpl(
            OmsOrderMapper orderMapper,
            OmsOrderItemMapper orderItemMapper,
            OmsOrderOperateHistoryMapper operateHistoryMapper,
            OmsOrderSettingMapper orderSettingMapper,
            CheckoutService checkout,
            PlatformTransactionManager transactionManager) {
        this.checkout = checkout;
        this.orderMapper = orderMapper;
        this.orderItemMapper = orderItemMapper;
        this.operateHistoryMapper = operateHistoryMapper;
        this.orderSettingMapper = orderSettingMapper;
        this.expiryTransaction = new TransactionTemplate(transactionManager);
        this.expiryTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public OmsOrder lockOrder(Long orderId) {
        return orderMapper.selectOne(
                new LambdaQueryWrapper<OmsOrder>().eq(OmsOrder::getId, orderId).last("FOR UPDATE"));
    }

    @Override
    @Transactional
    public int paySuccess(Long orderId, Integer payType) {
        var order = lockOrder(orderId);
        if (order == null || order.getStatus() != 0) return 0;
        checkout.finish(order, true);
        var change = new OmsOrder();
        change.setId(orderId);
        change.setStatus(1);
        change.setPaymentTime(LocalDateTime.now());
        change.setPayType(payType);
        orderMapper.updateById(change);
        insertOperateHistory(orderId, 1, "支付成功", "系统");
        return 1;
    }

    private record Timeouts(int normal, int flash) {
        LocalDateTime deadline(OmsOrder order) {
            if (order.getCreateTime() == null) return LocalDateTime.MAX;
            int minutes = Integer.valueOf(1).equals(order.getOrderType()) ? flash : normal;
            return order.getCreateTime().plusMinutes(minutes);
        }
    }

    private Timeouts timeouts() {
        OmsOrderSetting setting = orderSettingMapper.selectById(1L);
        int normal = setting != null && setting.getNormalOrderOvertime() != null
                ? setting.getNormalOrderOvertime() : 60;
        int flash = setting != null && setting.getFlashOrderOvertime() != null
                ? setting.getFlashOrderOvertime() : normal;
        return new Timeouts(normal, flash);
    }

    @Override
    public LocalDateTime paymentDeadline(OmsOrder order) {
        return timeouts().deadline(order);
    }

    @Override
    public int cancelTimeOutOrder() {
        return cancelExpiredOrders(null);
    }

    @Override
    public int cancelMemberTimeOutOrder(long memberId) {
        return cancelExpiredOrders(memberId);
    }

    private int cancelExpiredOrders(Long memberId) {
        var limits = timeouts();
        var now = LocalDateTime.now();
        List<OmsOrder> timeoutOrders =
                orderMapper.selectList(
                        new LambdaQueryWrapper<OmsOrder>()
                                .select(OmsOrder::getId)
                                .eq(memberId != null, OmsOrder::getMemberId, memberId)
                                .gt(memberId == null, OmsOrder::getId, expiryCursor)
                                .eq(OmsOrder::getStatus, 0)
                                .isNull(OmsOrder::getPaymentId)
                                .and(due -> due
                                        .eq(OmsOrder::getOrderType, 1)
                                        .le(OmsOrder::getCreateTime, now.minusMinutes(limits.flash()))
                                        .or(normal -> normal
                                                .and(type -> type.ne(OmsOrder::getOrderType, 1)
                                                        .or().isNull(OmsOrder::getOrderType))
                                                .le(OmsOrder::getCreateTime, now.minusMinutes(limits.normal()))))
                                .orderByAsc(OmsOrder::getId)
                                .last("LIMIT " + EXPIRY_BATCH_SIZE));

        // 每单单独提交，预留异常的订单保留原状，修复后可由下一轮重试。
        int count = 0;
        for (var order : timeoutOrders) {
            try {
                count += expiryTransaction.execute(
                        status -> cancelIfExpired(order.getId(), memberId, limits, now));
            } catch (RuntimeException e) {
                log.warn("订单 {} 超时关闭失败，已回滚", order.getId(), e);
            }
        }
        // 若整批预留异常，下一轮全站扫描仍可继续处理后续订单。
        if (memberId == null) {
            expiryCursor = timeoutOrders.size() == EXPIRY_BATCH_SIZE && count == 0
                    ? timeoutOrders.get(timeoutOrders.size() - 1).getId() : 0;
        }
        return count;
    }

    @Override
    @Transactional
    public int cancelIfExpired(Long orderId) {
        return cancelIfExpired(orderId, null, timeouts(), LocalDateTime.now());
    }

    private int cancelIfExpired(Long orderId, Long memberId, Timeouts limits, LocalDateTime now) {
        var order = lockOrder(orderId);
        if (order == null || now.isBefore(limits.deadline(order))) return 0;
        return cancelLocked(order, memberId);
    }

    @Override
    @Transactional
    public int cancelOrder(Long orderId) {
        return cancelOrder(orderId, null);
    }

    @Override
    @Transactional
    public int cancelOrder(Long orderId, Long memberId) {
        return cancelLocked(lockOrder(orderId), memberId);
    }

    private int cancelLocked(OmsOrder order, Long memberId) {
        if (order == null
                || order.getStatus() != 0
                || memberId != null && !memberId.equals(order.getMemberId())) return 0;
        // 已交给支付渠道的订单，由支付对账确认关闭后再释放预留。
        if (order.getPaymentId() != null && !order.getPaymentId().isBlank()) return 0;
        Long orderId = order.getId();
        checkout.finish(order, false);
        var change = new OmsOrder();
        change.setId(orderId);
        change.setStatus(4);
        orderMapper.updateById(change);
        insertOperateHistory(orderId, 4, "取消订单", memberId == null ? "系统" : "用户");
        return 1;
    }

    @Override
    public Page<OmsOrderDetail> list(Long memberId, Integer status, Integer pageNum, Integer pageSize) {
        Page<OmsOrder> page = new Page<>(pageNum, pageSize);
        LambdaQueryWrapper<OmsOrder> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(OmsOrder::getMemberId, memberId);
        wrapper.eq(OmsOrder::getDeleteStatus, 0);
        if (status != null) {
            wrapper.eq(OmsOrder::getStatus, status);
        }
        wrapper.orderByDesc(OmsOrder::getCreateTime, OmsOrder::getId);
        Page<OmsOrder> orderPage = orderMapper.selectPage(page, wrapper);

        // 批量查订单项，避免 N+1
        List<OmsOrder> orders = orderPage.getRecords();
        List<OmsOrderDetail> detailList = new ArrayList<>();
        if (!orders.isEmpty()) {
            List<Long> orderIds = orders.stream().map(OmsOrder::getId).collect(Collectors.toList());
            List<OmsOrderItem> allItems = orderItemMapper.selectList(
                    new LambdaQueryWrapper<OmsOrderItem>().in(OmsOrderItem::getOrderId, orderIds));
            Map<Long, List<OmsOrderItem>> itemMap = allItems.stream()
                    .collect(Collectors.groupingBy(OmsOrderItem::getOrderId));
            for (OmsOrder order : orders) {
                OmsOrderDetail detail = new OmsOrderDetail();
                BeanUtils.copyProperties(order, detail);
                detail.setOrderItemList(itemMap.getOrDefault(order.getId(), List.of()));
                detailList.add(detail);
            }
        }

        Page<OmsOrderDetail> detailPage = new Page<>(orderPage.getCurrent(), orderPage.getSize(), orderPage.getTotal());
        detailPage.setRecords(detailList);
        return detailPage;
    }

    @Override
    public OmsOrderDetail detail(Long orderId, Long memberId) {
        OmsOrder order = orderMapper.selectById(orderId);
        if (order == null || !order.getMemberId().equals(memberId)) {
            return null; // 订单不存在或不属于当前用户
        }
        OmsOrderDetail detail = new OmsOrderDetail();
        BeanUtils.copyProperties(order, detail);
        List<OmsOrderItem> items = orderItemMapper.selectList(
                new LambdaQueryWrapper<OmsOrderItem>().eq(OmsOrderItem::getOrderId, orderId));
        detail.setOrderItemList(items);
        return detail;
    }

    @Override
    @Transactional
    public int confirmReceiveOrder(Long orderId, Long memberId) {
        OmsOrder order = lockOrder(orderId);
        if (order == null || !order.getMemberId().equals(memberId)) {
            return 0; // 订单不存在或不属于当前用户
        }
        if (order.getStatus() != 2) {
            return 0; // 只有已发货订单可以确认收货
        }
        order.setStatus(3); // 已完成
        order.setConfirmStatus(1);
        order.setReceiveTime(LocalDateTime.now());
        orderMapper.updateById(order);
        insertOperateHistory(orderId, 3, "用户确认收货", "用户");
        return 1;
    }

    @Override
    @Transactional
    public int deleteOrder(Long orderId, Long memberId) {
        OmsOrder order = orderMapper.selectById(orderId);
        if (order == null || !order.getMemberId().equals(memberId)) {
            return 0; // 订单不存在或不属于当前用户
        }
        if (order.getStatus() != 3 && order.getStatus() != 4) return 0;
        return orderMapper.update(
                null,
                new LambdaUpdateWrapper<OmsOrder>()
                        .eq(OmsOrder::getId, orderId)
                        .eq(OmsOrder::getMemberId, memberId)
                        .in(OmsOrder::getStatus, 3, 4)
                        .set(OmsOrder::getDeleteStatus, 1));
    }

    private void insertOperateHistory(Long orderId, Integer orderStatus, String note, String operateMan) {
        OmsOrderOperateHistory history = new OmsOrderOperateHistory();
        history.setOrderId(orderId);
        history.setOrderStatus(orderStatus);
        history.setNote(note);
        history.setOperateMan(operateMan);
        history.setCreateTime(LocalDateTime.now());
        operateHistoryMapper.insert(history);
    }
}
