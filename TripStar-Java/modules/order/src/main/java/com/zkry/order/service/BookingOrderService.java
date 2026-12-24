package com.zkry.order.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zkry.common.core.domain.PageResult;
import com.zkry.common.core.exception.BizException;
import com.zkry.common.core.exception.CommonErrorCode;
import com.zkry.common.json.utils.JsonUtils;
import com.zkry.common.redis.util.RedisUtils;
import com.zkry.order.domain.BookingOrderEntity;
import com.zkry.order.domain.BookingOrderItemEntity;
import com.zkry.order.dto.OrderDtos.BookingCreateItemInput;
import com.zkry.order.dto.OrderDtos.BookingCreateRequest;
import com.zkry.order.dto.OrderDtos.BookingOrderVO;
import com.zkry.order.dto.OrderDtos.BookingPreviewItemVO;
import com.zkry.order.dto.OrderDtos.BookingPreviewRequest;
import com.zkry.order.dto.OrderDtos.BookingPreviewVO;
import com.zkry.order.mapper.BookingOrderItemMapper;
import com.zkry.order.mapper.BookingOrderMapper;
import com.zkry.poi.domain.PoiSkuEntity;
import com.zkry.poi.dto.PoiDtos.PoiDetailVO;
import com.zkry.poi.dto.PoiDtos.PoiSaveRequest;
import com.zkry.poi.dto.PoiDtos.PoiSkuSaveRequest;
import com.zkry.poi.service.PoiService;
import com.zkry.trip.domain.TripPlanEntity;
import com.zkry.trip.dto.Attraction;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.Hotel;
import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.service.TripPlanPersistenceService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 旅游订单预订核心服务（SSM 事务、幂等性、乐观锁防超卖与状态机）。
 */
@Service
public class BookingOrderService {

    private static final Logger log = LoggerFactory.getLogger(BookingOrderService.class);

    public static final String STATUS_PENDING_PAY = "PENDING_PAY";
    public static final String STATUS_PAID = "PAID";
    public static final String STATUS_CANCELLED = "CANCELLED";
    public static final String STATUS_REFUNDED = "REFUNDED";
    public static final String STATUS_CLOSED = "CLOSED";

    private static final int OPTIMISTIC_LOCK_RETRIES = 3;
    private static final int ORDER_EXPIRE_MINUTES = 15;
    private static final String ROOM_SKU_NAME = "标准大床房 · 1 间夜";
    private static final int DEFAULT_ROOM_STOCK = 20;
    private static final int FALLBACK_ROOM_PRICE = 300;
    private static final DateTimeFormatter ORDER_NO_FMT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final String IDEMPOTENCY_LOCK_PREFIX = "tripstar:order:idem:";

    private final BookingOrderMapper orderMapper;
    private final BookingOrderItemMapper orderItemMapper;
    private final PoiService poiService;
    private final TripPlanPersistenceService tripPlanPersistenceService;
    private final RedisUtils redisUtils;
    private final TransactionTemplate transactionTemplate;

    public BookingOrderService(
        BookingOrderMapper orderMapper,
        BookingOrderItemMapper orderItemMapper,
        PoiService poiService,
        TripPlanPersistenceService tripPlanPersistenceService,
        ObjectProvider<RedisUtils> redisUtilsProvider
    ) {
        this(orderMapper, orderItemMapper, poiService, tripPlanPersistenceService, redisUtilsProvider, null);
    }

    @Autowired
    public BookingOrderService(
        BookingOrderMapper orderMapper,
        BookingOrderItemMapper orderItemMapper,
        PoiService poiService,
        TripPlanPersistenceService tripPlanPersistenceService,
        ObjectProvider<RedisUtils> redisUtilsProvider,
        ObjectProvider<TransactionTemplate> transactionTemplateProvider
    ) {
        this.orderMapper = orderMapper;
        this.orderItemMapper = orderItemMapper;
        this.poiService = poiService;
        this.tripPlanPersistenceService = tripPlanPersistenceService;
        this.redisUtils = redisUtilsProvider == null ? null : redisUtilsProvider.getIfAvailable();
        this.transactionTemplate = transactionTemplateProvider == null ? null : transactionTemplateProvider.getIfAvailable();
    }

    /**
     * 行程一键转预订预演：提取行程中所有景点与酒店，匹配本地 MySQL POI 的在售门票/房型 SKU。
     */
    public BookingPreviewVO previewFromPlan(Long userId, BookingPreviewRequest request) {
        if (request == null) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "缺少预订预演参数");
        }
        TripPlan plan = request.getPlan();
        Long tripPlanId = request.getTripPlanId();
        BigDecimal targetBudget = request.getTargetBudget();
        String tripTitle = "";

        if (plan == null && tripPlanId != null) {
            TripPlanEntity entity = tripPlanPersistenceService.findByIdOrUid(String.valueOf(tripPlanId))
                .orElseThrow(() -> new BizException(CommonErrorCode.NOT_FOUND, "关联行程不存在"));
            if (!entity.getUserId().equals(userId)) {
                throw new BizException(CommonErrorCode.FORBIDDEN, "无权访问该行程");
            }
            plan = JsonUtils.parseObject(entity.getPlanJson(), TripPlan.class);
            tripTitle = entity.getTitle();
            if (targetBudget == null) {
                targetBudget = entity.getTargetBudget();
            }
        }
        if (plan == null || plan.days() == null || plan.days().isEmpty()) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "当前行程暂无可预订的日程内容");
        }
        if (tripTitle.isBlank()) {
            tripTitle = !isBlank(plan.title()) ? plan.title() : (plan.city() + " " + plan.days().size() + " 日行程");
        }

        List<BookingPreviewItemVO> items = new ArrayList<>();
        Set<String> unmatched = new LinkedHashSet<>();
        BigDecimal total = BigDecimal.ZERO;

        for (int i = 0; i < plan.days().size(); i++) {
            DayPlan day = plan.days().get(i);
            if (day == null) {
                continue;
            }
            String dayCity = isBlank(day.city()) ? plan.city() : day.city();
            String useDate = isBlank(day.date()) ? LocalDate.now().plusDays(i + 1L).toString() : day.date();

            if (day.attractions() != null) {
                for (Attraction attr : day.attractions()) {
                    if (attr == null || isBlank(attr.name())) {
                        continue;
                    }
                    Optional<PoiDetailVO> matchedPoi = poiService.findByCityAndName(dayCity, attr.name());
                    Optional<PoiSkuEntity> skuOpt = matchedPoi.flatMap(p -> pickPreferredSku(p, PoiService.SKU_TICKET));
                    if (matchedPoi.isPresent() && skuOpt.isPresent()) {
                        BookingPreviewItemVO vo = buildPreviewItem(i, useDate, matchedPoi.get(), skuOpt.get());
                        items.add(vo);
                        total = total.add(vo.getUnitPrice());
                    } else {
                        unmatched.add(attr.name());
                    }
                }
            }

            if (day.hotel() != null && !isBlank(day.hotel().name())) {
                PoiDetailVO hotelPoi = poiService.findByCityAndName(dayCity, day.hotel().name()).orElse(null);
                PoiSkuEntity roomSku = hotelPoi == null
                    ? null
                    : pickPreferredSku(hotelPoi, PoiService.SKU_ROOM).orElse(null);
                if (hotelPoi == null || roomSku == null) {
                    // Read-Through 沉淀：行程酒店未建档或缺在售房型时，按行程酒店信息自动建档并生成房型 SKU，
                    // 保证「每天住酒店」必然产生酒店预订项；后续下单/锁库存/退款复用同一条 SKU 链路。
                    try {
                        if (hotelPoi == null) {
                            hotelPoi = sedimentHotelPoi(dayCity, day.hotel());
                            roomSku = pickPreferredSku(hotelPoi, PoiService.SKU_ROOM).orElse(null);
                        }
                        if (roomSku == null) {
                            roomSku = createRoomSku(hotelPoi.getId(), day.hotel());
                        }
                    } catch (Exception ex) {
                        log.warn("[Order] 酒店房型沉淀失败，跳过该项 hotel={} reason={}", day.hotel().name(), ex.getMessage());
                        unmatched.add(day.hotel().name());
                        continue;
                    }
                }
                BookingPreviewItemVO vo = buildPreviewItem(i, useDate, hotelPoi, roomSku);
                items.add(vo);
                total = total.add(vo.getUnitPrice());
            }
        }

        BookingPreviewVO preview = new BookingPreviewVO();
        preview.setTripPlanId(tripPlanId);
        preview.setTripTitle(tripTitle);
        preview.setTotalAmount(total.setScale(2, RoundingMode.HALF_UP));
        preview.setTargetBudget(targetBudget);
        preview.setItems(items);
        preview.setUnmatchedItems(new ArrayList<>(unmatched));
        return preview;
    }

    /**
     * 提交预订订单：幂等防重 + MyBatis 乐观锁 CAS 扣减库存 + 事务一致性。
     */
    @Transactional(rollbackFor = Exception.class)
    public BookingOrderVO createOrder(Long userId, BookingCreateRequest request) {
        if (request == null || request.getItems() == null || request.getItems().isEmpty()) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "请至少选择一项门票或酒店房型");
        }
        if (isBlank(request.getContactName()) || isBlank(request.getContactPhone())) {
            throw new BizException(CommonErrorCode.BAD_REQUEST, "请填写联系人姓名和手机号");
        }

        String idemKey = isBlank(request.getIdempotencyKey()) ? null : request.getIdempotencyKey().trim();
        String idemLockToken = null;
        if (idemKey != null) {
            BookingOrderEntity existing = orderMapper.selectOne(new LambdaQueryWrapper<BookingOrderEntity>()
                .eq(BookingOrderEntity::getIdempotencyKey, idemKey)
                .last("LIMIT 1"));
            if (existing != null) {
                if (!existing.getUserId().equals(userId)) {
                    throw new BizException(CommonErrorCode.BUSINESS_ERROR, "重复的幂等提交令牌");
                }
                log.info("[Order] 命中幂等令牌，返回已有订单 orderNo={} idemKey={}", existing.getOrderNo(), idemKey);
                return toOrderVO(existing, listItemsByOrderId(existing.getId()));
            }
            idemLockToken = acquireIdempotencyLock(idemKey);
        }

        boolean deferredRelease = registerDeferredLockReleaseIfTxActive(idemKey, idemLockToken);
        try {
            List<BookingOrderItemEntity> orderItems = new ArrayList<>();
            BigDecimal totalAmount = BigDecimal.ZERO;

            for (BookingCreateItemInput input : request.getItems()) {
                if (input == null || input.getSkuId() == null) {
                    throw new BizException(CommonErrorCode.BAD_REQUEST, "预订项缺少 SKU ID");
                }
                int qty = input.getQuantity() == null ? 0 : input.getQuantity();
                if (qty <= 0 || qty > 20) {
                    throw new BizException(CommonErrorCode.BAD_REQUEST, "单项预订数量需在 1~20 之间");
                }

                PoiSkuEntity deductedSku = deductStockWithOptimisticRetry(input.getSkuId(), qty);
                PoiDetailVO poi = poiService.getPoiDetail(deductedSku.getPoiId());

                BigDecimal unitPrice = deductedSku.getPrice() == null
                    ? BigDecimal.ZERO
                    : deductedSku.getPrice().setScale(2, RoundingMode.HALF_UP);
                BigDecimal subtotal = unitPrice.multiply(BigDecimal.valueOf(qty)).setScale(2, RoundingMode.HALF_UP);
                totalAmount = totalAmount.add(subtotal);

                BookingOrderItemEntity itemEntity = new BookingOrderItemEntity();
                itemEntity.setPoiId(deductedSku.getPoiId());
                itemEntity.setSkuId(deductedSku.getId());
                itemEntity.setPoiNameSnapshot(poi.getName());
                itemEntity.setSkuNameSnapshot(deductedSku.getSkuName());
                itemEntity.setSkuType(deductedSku.getSkuType());
                itemEntity.setUseDate(parseDateOrTomorrow(input.getUseDate()));
                itemEntity.setUnitPrice(unitPrice);
                itemEntity.setQuantity(qty);
                itemEntity.setSubtotalAmount(subtotal);
                orderItems.add(itemEntity);
            }

            LocalDateTime now = LocalDateTime.now();
            BookingOrderEntity order = new BookingOrderEntity();
            order.setOrderNo(generateOrderNo(now));
            order.setUserId(userId);
            order.setTripPlanId(request.getTripPlanId());
            order.setTripTitleSnapshot(isBlank(request.getTripTitle()) ? "旅游定制预订" : request.getTripTitle().trim());
            order.setIdempotencyKey(idemKey);
            order.setContactName(request.getContactName().trim());
            order.setContactPhone(request.getContactPhone().trim());
            order.setTotalAmount(totalAmount.setScale(2, RoundingMode.HALF_UP));
            order.setStatus(STATUS_PENDING_PAY);
            order.setExpireTime(now.plusMinutes(ORDER_EXPIRE_MINUTES));
            try {
                orderMapper.insert(order);
            } catch (DuplicateKeyException ex) {
                if (idemKey != null) {
                    BookingOrderEntity existing = orderMapper.selectOne(new LambdaQueryWrapper<BookingOrderEntity>()
                        .eq(BookingOrderEntity::getIdempotencyKey, idemKey)
                        .last("LIMIT 1"));
                    if (existing != null && userId.equals(existing.getUserId())) {
                        log.info("[Order] 捕获唯一索引冲突并返回已有幂等订单 orderNo={} idemKey={}", existing.getOrderNo(), idemKey);
                        return toOrderVO(existing, listItemsByOrderId(existing.getId()));
                    }
                    throw new BizException(CommonErrorCode.BUSINESS_ERROR, "请勿重复提交订单");
                }
                throw ex;
            }

            for (BookingOrderItemEntity item : orderItems) {
                item.setOrderId(order.getId());
                orderItemMapper.insert(item);
            }

            log.info("[Order] 下单成功 orderNo={} userId={} items={} totalAmount={}",
                order.getOrderNo(), userId, orderItems.size(), order.getTotalAmount());
            return toOrderVO(order, orderItems);
        } finally {
            if (!deferredRelease) {
                releaseIdempotencyLock(idemKey, idemLockToken);
            }
        }
    }

    /**
     * 模拟支付：校验状态与超时时间，通过数据库 CAS 条件更新原子流转至 PAID。
     */
    @Transactional(rollbackFor = Exception.class)
    public BookingOrderVO payOrder(Long userId, Long orderId, boolean isAdmin) {
        BookingOrderEntity order = requireAccessibleOrder(userId, orderId, isAdmin);
        if (!STATUS_PENDING_PAY.equals(order.getStatus())) {
            throw new BizException(CommonErrorCode.BUSINESS_ERROR, "当前订单状态不可支付：" + order.getStatus());
        }
        LocalDateTime now = LocalDateTime.now();
        if (order.getExpireTime() != null && now.isAfter(order.getExpireTime())) {
            throw new BizException(CommonErrorCode.BUSINESS_ERROR, "订单已超时，无法支付，请重新下单");
        }
        String tradeNo = "MOCKPAY" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
        int updated = orderMapper.markPaidIfPending(
            order.getId(), STATUS_PENDING_PAY, STATUS_PAID, now, tradeNo
        );
        if (updated != 1) {
            throw new BizException(CommonErrorCode.BUSINESS_ERROR, "订单状态已变更或已超时，支付失败，请刷新后重试");
        }
        order.setStatus(STATUS_PAID);
        order.setPayTime(now);
        order.setPayTradeNo(tradeNo);
        log.info("[Order] 模拟支付成功 orderNo={} tradeNo={}", order.getOrderNo(), tradeNo);
        return toOrderVO(order, listItemsByOrderId(order.getId()));
    }

    /**
     * 取消待支付订单或对已支付订单申请退款：先通过 CAS 条件更新抢占状态流转，成功后再在同一事务内回补 SKU 库存。
     */
    @Transactional(rollbackFor = Exception.class)
    public BookingOrderVO cancelOrRefundOrder(Long userId, Long orderId, String reason, boolean isAdmin) {
        BookingOrderEntity order = requireAccessibleOrder(userId, orderId, isAdmin);
        String expectedStatus = order.getStatus();
        String nextStatus;
        if (STATUS_PENDING_PAY.equals(expectedStatus)) {
            nextStatus = STATUS_CANCELLED;
        } else if (STATUS_PAID.equals(expectedStatus)) {
            nextStatus = STATUS_REFUNDED;
        } else {
            throw new BizException(CommonErrorCode.BUSINESS_ERROR, "当前订单状态不可取消或退款：" + expectedStatus);
        }

        String finalReason = isBlank(reason) ? "用户主动取消" : reason.trim();
        int updated = orderMapper.transitionStatusWithReason(
            order.getId(), expectedStatus, nextStatus, finalReason
        );
        if (updated != 1) {
            throw new BizException(CommonErrorCode.BUSINESS_ERROR, "订单状态已变更，请刷新后重试");
        }

        List<BookingOrderItemEntity> items = listItemsByOrderId(order.getId());
        for (BookingOrderItemEntity item : items) {
            poiService.restoreStock(item.getSkuId(), item.getQuantity());
        }
        order.setStatus(nextStatus);
        order.setCancelReason(finalReason);
        log.info("[Order] 订单状态变更 orderNo={} from={} to={} restoredItems={}",
            order.getOrderNo(), expectedStatus, nextStatus, items.size());
        return toOrderVO(order, items);
    }

    public PageResult<BookingOrderVO> listUserOrders(Long userId, String status, int pageNum, int pageSize, boolean isAdmin) {
        int safePage = Math.max(1, pageNum);
        int safeSize = Math.min(Math.max(1, pageSize), 50);
        LambdaQueryWrapper<BookingOrderEntity> wrapper = new LambdaQueryWrapper<BookingOrderEntity>()
            .orderByDesc(BookingOrderEntity::getCreateTime)
            .orderByDesc(BookingOrderEntity::getId);
        if (!isAdmin) {
            wrapper.eq(BookingOrderEntity::getUserId, userId);
        }
        if (!isBlank(status)) {
            wrapper.eq(BookingOrderEntity::getStatus, status.trim().toUpperCase());
        }
        Page<BookingOrderEntity> page = orderMapper.selectPage(new Page<>(safePage, safeSize), wrapper);
        List<BookingOrderEntity> orders = page.getRecords();
        if (orders.isEmpty()) {
            return PageResult.of(List.of(), page.getTotal(), safePage, safeSize);
        }
        List<Long> orderIds = orders.stream().map(BookingOrderEntity::getId).toList();
        List<BookingOrderItemEntity> allItems = orderItemMapper.selectList(new LambdaQueryWrapper<BookingOrderItemEntity>()
            .in(BookingOrderItemEntity::getOrderId, orderIds)
            .orderByAsc(BookingOrderItemEntity::getId));
        Map<Long, List<BookingOrderItemEntity>> grouped = new LinkedHashMap<>();
        for (BookingOrderItemEntity item : allItems) {
            grouped.computeIfAbsent(item.getOrderId(), k -> new ArrayList<>()).add(item);
        }
        List<BookingOrderVO> vos = orders.stream()
            .map(o -> toOrderVO(o, grouped.getOrDefault(o.getId(), Collections.emptyList())))
            .toList();
        return PageResult.of(vos, page.getTotal(), safePage, safeSize);
    }

    public BookingOrderVO getOrderDetail(Long userId, Long orderId, boolean isAdmin) {
        BookingOrderEntity order = requireAccessibleOrder(userId, orderId, isAdmin);
        return toOrderVO(order, listItemsByOrderId(order.getId()));
    }

    /**
     * 定时任务：每分钟扫描超时未支付订单，自动关闭并回补库存。
     *
     * <p>双保险设计：
     * 1. 通过 ShedLock（Redis）保证多实例部署时同一周期仅一个实例执行扫描；
     * 2. 单笔关单通过数据库 CAS 条件更新（{@code WHERE id = ? AND status = 'PENDING_PAY'}）保证极端情况下的幂等性。
     */
    @Scheduled(fixedDelay = 60_000L, initialDelay = 30_000L)
    @SchedulerLock(
        name = "BookingOrderService.closeExpiredOrders",
        lockAtMostFor = "PT50S",
        lockAtLeastFor = "PT10S"
    )
    public void closeExpiredOrders() {
        List<BookingOrderEntity> expired;
        try {
            expired = orderMapper.selectList(new LambdaQueryWrapper<BookingOrderEntity>()
                .eq(BookingOrderEntity::getStatus, STATUS_PENDING_PAY)
                .lt(BookingOrderEntity::getExpireTime, LocalDateTime.now())
                .last("LIMIT 50"));
        } catch (Exception ex) {
            log.warn("[Order-Scheduler] 扫描超时订单异常 reason={}", ex.getMessage());
            return;
        }
        int closedCount = 0;
        String reason = "超过 15 分钟未支付，系统自动关闭并释放库存";
        for (BookingOrderEntity order : expired) {
            try {
                boolean closed = closeSingleExpiredOrderInTx(order, reason);
                if (closed) {
                    closedCount++;
                }
            } catch (Exception ex) {
                // 单笔事务已独立回滚，不影响其他超时订单继续关单。
                log.warn("[Order-Scheduler] 单笔超时关单失败已回滚 orderNo={} reason={}",
                    order.getOrderNo(), ex.getMessage());
            }
        }
        if (closedCount > 0) {
            log.info("[Order-Scheduler] 本轮超时关单完成 scanned={} closed={}", expired.size(), closedCount);
        }
    }

    private boolean closeSingleExpiredOrderInTx(BookingOrderEntity order, String reason) {
        if (transactionTemplate == null) {
            return closeSingleExpiredOrder(order, reason);
        }
        Boolean result = transactionTemplate.execute(status -> closeSingleExpiredOrder(order, reason));
        return Boolean.TRUE.equals(result);
    }

    boolean closeSingleExpiredOrder(BookingOrderEntity order, String reason) {
        int updated = orderMapper.transitionStatusWithReason(
            order.getId(), STATUS_PENDING_PAY, STATUS_CLOSED, reason
        );
        if (updated != 1) {
            log.info("[Order-Scheduler] 跳过超时关单（状态已并发变更）orderNo={}", order.getOrderNo());
            return false;
        }
        List<BookingOrderItemEntity> items = listItemsByOrderId(order.getId());
        for (BookingOrderItemEntity item : items) {
            poiService.restoreStock(item.getSkuId(), item.getQuantity());
        }
        order.setStatus(STATUS_CLOSED);
        order.setCancelReason(reason);
        log.info("[Order-Scheduler] 已超时关单并回补库存 orderNo={} items={}", order.getOrderNo(), items.size());
        return true;
    }

    /**
     * 乐观锁 CAS 扣减库存（最多重试 3 次），确保高并发场景下绝不超卖。
     */
    private PoiSkuEntity deductStockWithOptimisticRetry(Long skuId, int quantity) {
        for (int attempt = 1; attempt <= OPTIMISTIC_LOCK_RETRIES; attempt++) {
            PoiSkuEntity sku = poiService.requireSku(skuId);
            if (sku.getStatus() == null || sku.getStatus() != 1) {
                throw new BizException(CommonErrorCode.BUSINESS_ERROR, "「" + sku.getSkuName() + "」当前已停售");
            }
            if (sku.getAvailableStock() == null || sku.getAvailableStock() < quantity) {
                throw new BizException(CommonErrorCode.BUSINESS_ERROR,
                    "「" + sku.getSkuName() + "」库存不足（当前剩余 " + sku.getAvailableStock() + "）");
            }
            int expectedVersion = sku.getVersion() == null ? 0 : sku.getVersion();
            if (poiService.deductStockOptimistic(skuId, quantity, expectedVersion)) {
                return sku;
            }
            log.debug("[Order] SKU 乐观锁并发冲突，准备重试 skuId={} attempt={}", skuId, attempt);
        }
        throw new BizException(CommonErrorCode.BUSINESS_ERROR, "抢购人数较多发生并发冲突，库存锁定失败，请稍后重试");
    }

    private BookingOrderEntity requireAccessibleOrder(Long userId, Long orderId, boolean isAdmin) {
        BookingOrderEntity order = orderMapper.selectById(orderId);
        if (order == null) {
            throw new BizException(CommonErrorCode.NOT_FOUND, "订单不存在");
        }
        if (!isAdmin && !order.getUserId().equals(userId)) {
            throw new BizException(CommonErrorCode.FORBIDDEN, "无权操作他人订单");
        }
        return order;
    }

    private List<BookingOrderItemEntity> listItemsByOrderId(Long orderId) {
        return orderItemMapper.selectList(new LambdaQueryWrapper<BookingOrderItemEntity>()
            .eq(BookingOrderItemEntity::getOrderId, orderId)
            .orderByAsc(BookingOrderItemEntity::getId));
    }

    private Optional<PoiSkuEntity> pickPreferredSku(PoiDetailVO poi, String preferredType) {
        if (poi.getSkus() == null || poi.getSkus().isEmpty()) {
            return Optional.empty();
        }
        return poi.getSkus().stream()
            .filter(s -> s.getStatus() != null && s.getStatus() == 1)
            .sorted(Comparator
                .comparing((PoiSkuEntity s) -> !preferredType.equalsIgnoreCase(s.getSkuType()))
                .thenComparing(s -> s.getAvailableStock() == null || s.getAvailableStock() <= 0)
                .thenComparing(s -> s.getPrice() == null ? BigDecimal.ZERO : s.getPrice()))
            .findFirst();
    }

    private BookingPreviewItemVO buildPreviewItem(int dayIndex, String useDate, PoiDetailVO poi, PoiSkuEntity sku) {
        BookingPreviewItemVO vo = new BookingPreviewItemVO();
        vo.setDayIndex(dayIndex);
        vo.setUseDate(useDate);
        vo.setPoiId(poi.getId());
        vo.setPoiName(poi.getName());
        vo.setSkuId(sku.getId());
        vo.setSkuName(sku.getSkuName());
        vo.setSkuType(sku.getSkuType());
        vo.setUnitPrice(sku.getPrice() == null ? BigDecimal.ZERO : sku.getPrice().setScale(2, RoundingMode.HALF_UP));
        vo.setAvailableStock(sku.getAvailableStock() == null ? 0 : sku.getAvailableStock());
        vo.setSuggestedQuantity(1);
        vo.setSelected(vo.getAvailableStock() > 0);
        return vo;
    }

    /**
     * 行程酒店读穿沉淀：本地 POI 库缺该酒店时，按行程携带的真实名称/地址/坐标/评分建档，
     * 并同时创建一间夜默认房型 SKU（价格取行程每晚估价），使预订链路立即可用。
     */
    private PoiDetailVO sedimentHotelPoi(String city, Hotel hotel) {
        PoiSaveRequest req = new PoiSaveRequest();
        req.setCity(city);
        req.setName(hotel.name().trim());
        req.setCategory(PoiService.CAT_HOTEL);
        req.setAddress(hotel.address());
        if (hotel.location() != null && hotel.location().longitude() != null && hotel.location().latitude() != null) {
            req.setLongitude(BigDecimal.valueOf(hotel.location().longitude()));
            req.setLatitude(BigDecimal.valueOf(hotel.location().latitude()));
        }
        req.setRating(parseHotelRating(hotel.rating()));
        req.setRefPrice(BigDecimal.valueOf(nightlyPrice(hotel)));
        req.setImageUrl(hotel.image_url());
        req.setDescription("行程酒店自动沉淀：" + (isBlank(hotel.hotel_tier()) ? "连锁/舒适型" : hotel.hotel_tier()));
        req.setDefaultSkuName(ROOM_SKU_NAME);
        req.setDefaultSkuPrice(BigDecimal.valueOf(nightlyPrice(hotel)));
        req.setDefaultSkuStock(DEFAULT_ROOM_STOCK);
        PoiDetailVO created = poiService.createPoi(req);
        log.info("[Order] 酒店读穿沉淀建档 hotel={} city={} poiId={}", hotel.name(), city, created.getId());
        return created;
    }

    /** 酒店已建档但缺在售房型时补建房型 SKU，价格与行程每晚估价保持一致。 */
    private PoiSkuEntity createRoomSku(Long poiId, Hotel hotel) {
        PoiSkuSaveRequest req = new PoiSkuSaveRequest();
        req.setSkuName(ROOM_SKU_NAME);
        req.setSkuType(PoiService.SKU_ROOM);
        req.setPrice(BigDecimal.valueOf(nightlyPrice(hotel)));
        req.setTotalStock(DEFAULT_ROOM_STOCK);
        req.setStatus(1);
        PoiSkuEntity created = poiService.createSku(poiId, req);
        log.info("[Order] 酒店房型补建 hotel={} skuId={} price={}", hotel.name(), created.getId(), created.getPrice());
        return created;
    }

    /** 每晚价格：优先行程估价，缺失时按舒适型参考价兜底，避免产生 0 元酒店订单。 */
    private int nightlyPrice(Hotel hotel) {
        return hotel.estimated_cost() != null && hotel.estimated_cost() > 0
            ? hotel.estimated_cost()
            : FALLBACK_ROOM_PRICE;
    }

    private BigDecimal parseHotelRating(String rating) {
        if (isBlank(rating)) {
            return null;
        }
        try {
            return new BigDecimal(rating.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private BookingOrderVO toOrderVO(BookingOrderEntity order, List<BookingOrderItemEntity> items) {
        BookingOrderVO vo = new BookingOrderVO();
        vo.setId(order.getId());
        vo.setOrderNo(order.getOrderNo());
        vo.setUserId(order.getUserId());
        vo.setTripPlanId(order.getTripPlanId());
        vo.setTripTitleSnapshot(order.getTripTitleSnapshot());
        vo.setContactName(order.getContactName());
        vo.setContactPhone(order.getContactPhone());
        vo.setTotalAmount(order.getTotalAmount());
        vo.setStatus(order.getStatus());
        vo.setExpireTime(order.getExpireTime());
        vo.setPayTime(order.getPayTime());
        vo.setPayTradeNo(order.getPayTradeNo());
        vo.setCancelReason(order.getCancelReason());
        vo.setCreateTime(order.getCreateTime());
        vo.setItems(items == null ? List.of() : items);
        return vo;
    }

    /**
     * 获取下单幂等分布式锁：value 写入唯一 UUID 令牌。
     *
     * @return 加锁成功返回本次持有的 UUID 令牌；Redis 不可用时降级返回 null（交由数据库唯一索引兜底）；锁被占用时直接抛业务异常
     */
    private String acquireIdempotencyLock(String idemKey) {
        if (redisUtils == null || idemKey == null) {
            return null;
        }
        String lockToken = UUID.randomUUID().toString();
        boolean acquired;
        try {
            acquired = redisUtils.tryLock(IDEMPOTENCY_LOCK_PREFIX + idemKey, lockToken, Duration.ofSeconds(15));
        } catch (Exception ex) {
            log.warn("[Order] Redis 幂等锁不可用，降级依赖数据库唯一索引 reason={}", ex.getMessage());
            return null;
        }
        if (!acquired) {
            throw new BizException(CommonErrorCode.BUSINESS_ERROR, "订单正在处理中，请勿重复点击提交");
        }
        return lockToken;
    }

    /**
     * 若当前存在活跃 Spring 事务，将 Redis 幂等锁释放延迟到事务提交/回滚完成后执行，
     * 消除“锁已释放但 DB 事务尚未提交”的微小并发竞态窗口。
     */
    private boolean registerDeferredLockReleaseIfTxActive(String idemKey, String lockToken) {
        if (redisUtils == null || idemKey == null || lockToken == null) {
            return false;
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()
            || !TransactionSynchronizationManager.isSynchronizationActive()) {
            return false;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                releaseIdempotencyLock(idemKey, lockToken);
            }
        });
        return true;
    }

    /**
     * 释放下单幂等分布式锁：通过 Lua 脚本比对 UUID 令牌后再删除，避免锁超时后误删他人持有的锁。
     */
    private void releaseIdempotencyLock(String idemKey, String lockToken) {
        if (redisUtils == null || idemKey == null || lockToken == null) {
            return;
        }
        try {
            boolean released = redisUtils.releaseLock(IDEMPOTENCY_LOCK_PREFIX + idemKey, lockToken);
            if (!released) {
                log.warn("[Order] 幂等锁释放跳过（锁已过期或已被其他请求持有）idemKey={}", idemKey);
            }
        } catch (Exception ex) {
            log.warn("[Order] 幂等锁释放异常 idemKey={} reason={}", idemKey, ex.getMessage());
        }
    }

    private String generateOrderNo(LocalDateTime now) {
        int rand = ThreadLocalRandom.current().nextInt(1000, 10000);
        return "TS" + now.format(ORDER_NO_FMT) + rand;
    }

    private LocalDate parseDateOrTomorrow(String value) {
        if (isBlank(value)) {
            return LocalDate.now().plusDays(1);
        }
        try {
            return LocalDate.parse(value.trim());
        } catch (DateTimeParseException ex) {
            return LocalDate.now().plusDays(1);
        }
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
