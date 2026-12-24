package com.zkry.order.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.zkry.common.core.exception.BizException;
import com.zkry.common.redis.util.RedisUtils;
import com.zkry.order.domain.BookingOrderEntity;
import com.zkry.order.domain.BookingOrderItemEntity;
import com.zkry.order.dto.OrderDtos.BookingCreateItemInput;
import com.zkry.order.dto.OrderDtos.BookingCreateRequest;
import com.zkry.order.dto.OrderDtos.BookingOrderVO;
import com.zkry.order.dto.OrderDtos.BookingPreviewRequest;
import com.zkry.order.dto.OrderDtos.BookingPreviewVO;
import com.zkry.order.mapper.BookingOrderItemMapper;
import com.zkry.order.mapper.BookingOrderMapper;
import com.zkry.poi.domain.PoiSkuEntity;
import com.zkry.poi.dto.PoiDtos.PoiDetailVO;
import com.zkry.poi.service.PoiService;
import com.zkry.trip.dto.DayPlan;
import com.zkry.trip.dto.Hotel;
import com.zkry.trip.dto.Location;
import com.zkry.trip.dto.TripPlan;
import com.zkry.trip.service.TripPlanPersistenceService;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 验证订单高并发乐观锁防超卖与取消回补库存逻辑。
 */
class BookingOrderServiceTest {

    @Test
    void optimisticLockShouldPreventOversellingUnderConcurrency() throws InterruptedException {
        BookingOrderMapper orderMapper = mock(BookingOrderMapper.class);
        BookingOrderItemMapper itemMapper = mock(BookingOrderItemMapper.class);
        PoiService poiService = mock(PoiService.class);
        TripPlanPersistenceService tripService = mock(TripPlanPersistenceService.class);

        // 模拟数据库 SKU 初始库存 3、版本号 0，使用 synchronized 模拟 MySQL 行锁 + CAS 语义
        final int[] stock = {3};
        final int[] version = {0};

        when(poiService.requireSku(10012L)).thenAnswer(inv -> {
            synchronized (stock) {
                PoiSkuEntity sku = new PoiSkuEntity();
                sku.setId(10012L);
                sku.setPoiId(1001L);
                sku.setSkuName("故宫博物院+珍宝馆联票");
                sku.setSkuType("TICKET");
                sku.setPrice(BigDecimal.valueOf(70));
                sku.setTotalStock(50);
                sku.setAvailableStock(stock[0]);
                sku.setVersion(version[0]);
                sku.setStatus(1);
                return sku;
            }
        });
        when(poiService.deductStockOptimistic(anyLong(), anyInt(), anyInt())).thenAnswer(inv -> {
            int qty = inv.getArgument(1);
            int expectedVer = inv.getArgument(2);
            synchronized (stock) {
                if (version[0] == expectedVer && stock[0] >= qty) {
                    stock[0] -= qty;
                    version[0]++;
                    return true;
                }
                return false;
            }
        });
        PoiDetailVO poi = new PoiDetailVO();
        poi.setId(1001L);
        poi.setName("故宫博物院");
        when(poiService.getPoiDetail(1001L)).thenReturn(poi);
        when(orderMapper.insert(any(BookingOrderEntity.class))).thenAnswer(inv -> {
            BookingOrderEntity e = inv.getArgument(0);
            e.setId(System.nanoTime());
            return 1;
        });

        BookingOrderService service = new BookingOrderService(orderMapper, itemMapper, poiService, tripService, null);

        int threads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger successCount = new AtomicInteger();
        AtomicInteger failCount = new AtomicInteger();

        for (int i = 0; i < threads; i++) {
            final int idx = i;
            pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    BookingCreateItemInput item = new BookingCreateItemInput();
                    item.setSkuId(10012L);
                    item.setUseDate("2026-12-20");
                    item.setQuantity(1);
                    BookingCreateRequest req = new BookingCreateRequest();
                    req.setContactName("游客" + idx);
                    req.setContactPhone("1380013800" + idx);
                    req.setItems(List.of(item));
                    service.createOrder(1L, req);
                    successCount.incrementAndGet();
                } catch (BizException ex) {
                    failCount.incrementAndGet();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }

        ready.await();
        start.countDown();
        done.await();
        pool.shutdown();

        assertEquals(3, successCount.get(), "3张余票在10并发抢购下必须恰好成功3单");
        assertEquals(7, failCount.get(), "其余7单必须因库存不足或乐观锁冲突失败");
        assertEquals(0, stock[0], "最终库存必须精准归零，绝不能超卖为负");
    }

    @Test
    void cancelOrderShouldRestoreStockAndUpdateStatus() {
        BookingOrderMapper orderMapper = mock(BookingOrderMapper.class);
        BookingOrderItemMapper itemMapper = mock(BookingOrderItemMapper.class);
        PoiService poiService = mock(PoiService.class);
        TripPlanPersistenceService tripService = mock(TripPlanPersistenceService.class);

        BookingOrderEntity existing = new BookingOrderEntity();
        existing.setId(99L);
        existing.setOrderNo("TS202612130001");
        existing.setUserId(1L);
        existing.setStatus(BookingOrderService.STATUS_PAID);
        existing.setTotalAmount(BigDecimal.valueOf(480));

        BookingOrderItemEntity item = new BookingOrderItemEntity();
        item.setId(1L);
        item.setOrderId(99L);
        item.setSkuId(10081L);
        item.setQuantity(2);

        when(orderMapper.selectById(99L)).thenReturn(existing);
        when(orderMapper.transitionStatusWithReason(
            99L,
            BookingOrderService.STATUS_PAID,
            BookingOrderService.STATUS_REFUNDED,
            "行程变更"
        )).thenReturn(1);
        when(itemMapper.selectList(any())).thenReturn(List.of(item));

        BookingOrderService service = new BookingOrderService(orderMapper, itemMapper, poiService, tripService, null);
        BookingOrderVO refunded = service.cancelOrRefundOrder(1L, 99L, "行程变更", false);

        assertEquals(BookingOrderService.STATUS_REFUNDED, refunded.getStatus());
        verify(orderMapper).transitionStatusWithReason(
            99L, BookingOrderService.STATUS_PAID, BookingOrderService.STATUS_REFUNDED, "行程变更"
        );
        verify(orderMapper, never()).updateById(any(BookingOrderEntity.class));
        verify(poiService).restoreStock(10081L, 2);
    }

    @Test
    void payOrderShouldRejectWhenCasUpdateReturnsZero() {
        BookingOrderMapper orderMapper = mock(BookingOrderMapper.class);
        BookingOrderItemMapper itemMapper = mock(BookingOrderItemMapper.class);
        PoiService poiService = mock(PoiService.class);
        TripPlanPersistenceService tripService = mock(TripPlanPersistenceService.class);

        BookingOrderEntity existing = new BookingOrderEntity();
        existing.setId(101L);
        existing.setOrderNo("TS202612180001");
        existing.setUserId(1L);
        existing.setStatus(BookingOrderService.STATUS_PENDING_PAY);
        existing.setExpireTime(LocalDateTime.now().plusMinutes(10));

        when(orderMapper.selectById(101L)).thenReturn(existing);
        when(orderMapper.markPaidIfPending(
            eq(101L),
            eq(BookingOrderService.STATUS_PENDING_PAY),
            eq(BookingOrderService.STATUS_PAID),
            any(LocalDateTime.class),
            anyString()
        )).thenReturn(0);

        BookingOrderService service = new BookingOrderService(orderMapper, itemMapper, poiService, tripService, null);
        assertThrows(BizException.class, () -> service.payOrder(1L, 101L, false));
        verify(orderMapper, never()).updateById(any(BookingOrderEntity.class));
    }

    @Test
    void cancelOrderShouldNotRestoreStockWhenCasUpdateReturnsZero() {
        BookingOrderMapper orderMapper = mock(BookingOrderMapper.class);
        BookingOrderItemMapper itemMapper = mock(BookingOrderItemMapper.class);
        PoiService poiService = mock(PoiService.class);
        TripPlanPersistenceService tripService = mock(TripPlanPersistenceService.class);

        BookingOrderEntity existing = new BookingOrderEntity();
        existing.setId(102L);
        existing.setOrderNo("TS202612180002");
        existing.setUserId(1L);
        existing.setStatus(BookingOrderService.STATUS_PAID);

        when(orderMapper.selectById(102L)).thenReturn(existing);
        when(orderMapper.transitionStatusWithReason(
            eq(102L),
            eq(BookingOrderService.STATUS_PAID),
            eq(BookingOrderService.STATUS_REFUNDED),
            anyString()
        )).thenReturn(0);

        BookingOrderService service = new BookingOrderService(orderMapper, itemMapper, poiService, tripService, null);
        assertThrows(BizException.class, () -> service.cancelOrRefundOrder(1L, 102L, "并发重复退款", false));
        verify(poiService, never()).restoreStock(anyLong(), anyInt());
        verify(itemMapper, never()).selectList(any());
    }

    @Test
    void concurrentPayAndCancelShouldAllowOnlyOneWinner() throws InterruptedException {
        BookingOrderMapper orderMapper = mock(BookingOrderMapper.class);
        BookingOrderItemMapper itemMapper = mock(BookingOrderItemMapper.class);
        PoiService poiService = mock(PoiService.class);
        TripPlanPersistenceService tripService = mock(TripPlanPersistenceService.class);

        // 用 AtomicReference + 读屏障精确复现「支付与取消同时读到 PENDING_PAY 后并发 CAS 更新」的竞态
        AtomicReference<String> dbStatus = new AtomicReference<>(BookingOrderService.STATUS_PENDING_PAY);
        LocalDateTime expireAt = LocalDateTime.now().plusMinutes(10);
        CountDownLatch bothReadPending = new CountDownLatch(2);

        when(orderMapper.selectById(201L)).thenAnswer(inv -> {
            BookingOrderEntity snapshot = new BookingOrderEntity();
            snapshot.setId(201L);
            snapshot.setOrderNo("TS202612180201");
            snapshot.setUserId(1L);
            snapshot.setStatus(dbStatus.get());
            snapshot.setExpireTime(expireAt);
            bothReadPending.countDown();
            bothReadPending.await();
            return snapshot;
        });
        when(orderMapper.markPaidIfPending(
            eq(201L), anyString(), anyString(), any(LocalDateTime.class), anyString()
        )).thenAnswer(inv -> {
            String expected = inv.getArgument(1);
            String target = inv.getArgument(2);
            return dbStatus.compareAndSet(expected, target) ? 1 : 0;
        });
        when(orderMapper.transitionStatusWithReason(
            eq(201L), anyString(), anyString(), anyString()
        )).thenAnswer(inv -> {
            String expected = inv.getArgument(1);
            String target = inv.getArgument(2);
            return dbStatus.compareAndSet(expected, target) ? 1 : 0;
        });

        BookingOrderItemEntity item = new BookingOrderItemEntity();
        item.setId(1L);
        item.setOrderId(201L);
        item.setSkuId(10099L);
        item.setQuantity(2);
        when(itemMapper.selectList(any())).thenReturn(List.of(item));

        BookingOrderService service = new BookingOrderService(orderMapper, itemMapper, poiService, tripService, null);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(2);
        AtomicInteger paySuccess = new AtomicInteger();
        AtomicInteger cancelSuccess = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();

        pool.submit(() -> {
            ready.countDown();
            try {
                start.await();
                service.payOrder(1L, 201L, false);
                paySuccess.incrementAndGet();
            } catch (BizException ex) {
                rejected.incrementAndGet();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } finally {
                done.countDown();
            }
        });
        pool.submit(() -> {
            ready.countDown();
            try {
                start.await();
                service.cancelOrRefundOrder(1L, 201L, "并发取消", false);
                cancelSuccess.incrementAndGet();
            } catch (BizException ex) {
                rejected.incrementAndGet();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } finally {
                done.countDown();
            }
        });

        ready.await();
        start.countDown();
        done.await();
        pool.shutdown();

        assertEquals(1, paySuccess.get() + cancelSuccess.get(), "支付与取消并发时只允许一方成功");
        assertEquals(1, rejected.get(), "失败方必须被 CAS 拒绝");
        if (paySuccess.get() == 1) {
            assertEquals(BookingOrderService.STATUS_PAID, dbStatus.get());
            verify(poiService, never()).restoreStock(anyLong(), anyInt());
        } else {
            assertEquals(BookingOrderService.STATUS_CANCELLED, dbStatus.get());
            verify(poiService, times(1)).restoreStock(10099L, 2);
        }
    }

    @Test
    void concurrentCloseExpiredOrdersShouldRestoreStockOnlyOnce() throws InterruptedException {
        BookingOrderMapper orderMapper = mock(BookingOrderMapper.class);
        BookingOrderItemMapper itemMapper = mock(BookingOrderItemMapper.class);
        PoiService poiService = mock(PoiService.class);
        TripPlanPersistenceService tripService = mock(TripPlanPersistenceService.class);

        AtomicReference<String> dbStatus = new AtomicReference<>(BookingOrderService.STATUS_PENDING_PAY);

        when(orderMapper.selectList(any())).thenAnswer(inv -> {
            BookingOrderEntity expired = new BookingOrderEntity();
            expired.setId(301L);
            expired.setOrderNo("TS202612180301");
            expired.setUserId(1L);
            expired.setStatus(BookingOrderService.STATUS_PENDING_PAY);
            expired.setExpireTime(LocalDateTime.now().minusMinutes(5));
            return List.of(expired);
        });
        when(orderMapper.transitionStatusWithReason(
            eq(301L),
            eq(BookingOrderService.STATUS_PENDING_PAY),
            eq(BookingOrderService.STATUS_CLOSED),
            anyString()
        )).thenAnswer(inv -> dbStatus.compareAndSet(
            BookingOrderService.STATUS_PENDING_PAY, BookingOrderService.STATUS_CLOSED
        ) ? 1 : 0);

        BookingOrderItemEntity item = new BookingOrderItemEntity();
        item.setId(1L);
        item.setOrderId(301L);
        item.setSkuId(20001L);
        item.setQuantity(3);
        when(itemMapper.selectList(any())).thenReturn(List.of(item));

        BookingOrderService service = new BookingOrderService(orderMapper, itemMapper, poiService, tripService, null);

        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);

        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    service.closeExpiredOrders();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }

        ready.await();
        start.countDown();
        done.await();
        pool.shutdown();

        assertEquals(BookingOrderService.STATUS_CLOSED, dbStatus.get());
        verify(poiService, times(1)).restoreStock(20001L, 3);
    }

    @Test
    @SuppressWarnings("unchecked")
    void idempotencyLockShouldUseUuidTokenAndReleaseWithSameToken() {
        BookingOrderMapper orderMapper = mock(BookingOrderMapper.class);
        BookingOrderItemMapper itemMapper = mock(BookingOrderItemMapper.class);
        PoiService poiService = mock(PoiService.class);
        TripPlanPersistenceService tripService = mock(TripPlanPersistenceService.class);
        RedisUtils redisUtils = mock(RedisUtils.class);
        ObjectProvider<RedisUtils> redisProvider = mock(ObjectProvider.class);
        when(redisProvider.getIfAvailable()).thenReturn(redisUtils);

        when(orderMapper.selectOne(any())).thenReturn(null);
        when(redisUtils.tryLock(eq("tripstar:order:idem:idem-uuid-1"), anyString(), eq(Duration.ofSeconds(15))))
            .thenReturn(true);
        when(redisUtils.releaseLock(eq("tripstar:order:idem:idem-uuid-1"), anyString())).thenReturn(true);

        PoiSkuEntity sku = new PoiSkuEntity();
        sku.setId(5001L);
        sku.setPoiId(500L);
        sku.setSkuName("景区门票");
        sku.setSkuType("TICKET");
        sku.setPrice(BigDecimal.valueOf(80));
        sku.setAvailableStock(10);
        sku.setVersion(1);
        sku.setStatus(1);
        when(poiService.requireSku(5001L)).thenReturn(sku);
        when(poiService.deductStockOptimistic(5001L, 1, 1)).thenReturn(true);
        PoiDetailVO poi = new PoiDetailVO();
        poi.setId(500L);
        poi.setName("测试景区");
        when(poiService.getPoiDetail(500L)).thenReturn(poi);
        when(orderMapper.insert(any(BookingOrderEntity.class))).thenAnswer(inv -> {
            ((BookingOrderEntity) inv.getArgument(0)).setId(888L);
            return 1;
        });

        BookingOrderService service = new BookingOrderService(orderMapper, itemMapper, poiService, tripService, redisProvider);

        BookingCreateItemInput item = new BookingCreateItemInput();
        item.setSkuId(5001L);
        item.setQuantity(1);
        BookingCreateRequest req = new BookingCreateRequest();
        req.setIdempotencyKey("idem-uuid-1");
        req.setContactName("张三");
        req.setContactPhone("13800138000");
        req.setItems(List.of(item));

        service.createOrder(1L, req);

        ArgumentCaptor<String> acquiredTokenCaptor = ArgumentCaptor.forClass(String.class);
        verify(redisUtils).tryLock(eq("tripstar:order:idem:idem-uuid-1"), acquiredTokenCaptor.capture(), eq(Duration.ofSeconds(15)));
        String token = acquiredTokenCaptor.getValue();
        assertNotNull(UUID.fromString(token), "幂等锁 value 必须是合法 UUID");
        verify(redisUtils).releaseLock("tripstar:order:idem:idem-uuid-1", token);
        verify(redisUtils, never()).delete(anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void idempotencyLockShouldNotReleaseOthersLockWhenLockBusy() {
        BookingOrderMapper orderMapper = mock(BookingOrderMapper.class);
        BookingOrderItemMapper itemMapper = mock(BookingOrderItemMapper.class);
        PoiService poiService = mock(PoiService.class);
        TripPlanPersistenceService tripService = mock(TripPlanPersistenceService.class);
        RedisUtils redisUtils = mock(RedisUtils.class);
        ObjectProvider<RedisUtils> redisProvider = mock(ObjectProvider.class);
        when(redisProvider.getIfAvailable()).thenReturn(redisUtils);

        when(orderMapper.selectOne(any())).thenReturn(null);
        when(redisUtils.tryLock(eq("tripstar:order:idem:idem-busy"), anyString(), eq(Duration.ofSeconds(15))))
            .thenReturn(false);

        BookingOrderService service = new BookingOrderService(orderMapper, itemMapper, poiService, tripService, redisProvider);

        BookingCreateItemInput item = new BookingCreateItemInput();
        item.setSkuId(5001L);
        item.setQuantity(1);
        BookingCreateRequest req = new BookingCreateRequest();
        req.setIdempotencyKey("idem-busy");
        req.setContactName("李四");
        req.setContactPhone("13900139000");
        req.setItems(List.of(item));

        assertThrows(BizException.class, () -> service.createOrder(1L, req));
        verify(redisUtils, never()).releaseLock(anyString(), anyString());
        verify(redisUtils, never()).delete(anyString());
    }

    @Test
    void closeExpiredOrdersShouldCarryShedLockAnnotation() throws NoSuchMethodException {
        Method method = BookingOrderService.class.getMethod("closeExpiredOrders");
        SchedulerLock lock = method.getAnnotation(SchedulerLock.class);
        assertNotNull(lock, "定时关单方法必须标注 @SchedulerLock 以保证多实例互斥");
        assertEquals("BookingOrderService.closeExpiredOrders", lock.name());
        assertFalse(lock.lockAtMostFor().isBlank(), "必须配置 lockAtMostFor 防止宕机死锁");
        assertFalse(lock.lockAtLeastFor().isBlank(), "必须配置 lockAtLeastFor 防止时钟漂移重复执行");
        assertTrue(lock.lockAtMostFor().startsWith("PT") && lock.lockAtLeastFor().startsWith("PT"));
    }

    @Test
    void previewShouldSedimentHotelAndGenerateRoomItemPerNight() {
        BookingOrderMapper orderMapper = mock(BookingOrderMapper.class);
        BookingOrderItemMapper itemMapper = mock(BookingOrderItemMapper.class);
        PoiService poiService = mock(PoiService.class);
        TripPlanPersistenceService tripService = mock(TripPlanPersistenceService.class);

        String hotelName = "全季酒店(深圳CBD会展中心店)";
        PoiDetailVO created = new PoiDetailVO();
        created.setId(2001L);
        created.setName(hotelName);
        PoiSkuEntity room = new PoiSkuEntity();
        room.setId(3001L);
        room.setPoiId(2001L);
        room.setSkuName("标准大床房 · 1 间夜");
        room.setSkuType("ROOM");
        room.setPrice(BigDecimal.valueOf(410));
        room.setAvailableStock(20);
        room.setStatus(1);
        created.setSkus(List.of(room));

        when(poiService.findByCityAndName("深圳", hotelName))
            .thenReturn(Optional.empty(), Optional.of(created));
        when(poiService.createPoi(any())).thenReturn(created);

        BookingOrderService service = new BookingOrderService(orderMapper, itemMapper, poiService, tripService, null);
        BookingPreviewVO preview = service.previewFromPlan(1L, previewRequest(planWithHotel(hotelName, 410, 2)));

        assertEquals(2, preview.getItems().size(), "两晚住宿必须生成两条酒店预订项");
        assertEquals("ROOM", preview.getItems().get(0).getSkuType());
        assertEquals("2026-12-18", preview.getItems().get(0).getUseDate());
        assertEquals("2026-12-19", preview.getItems().get(1).getUseDate());
        assertEquals(0, BigDecimal.valueOf(410).compareTo(preview.getItems().get(0).getUnitPrice()));
        assertEquals(0, BigDecimal.valueOf(820).compareTo(preview.getTotalAmount()));
        assertEquals(List.of(), preview.getUnmatchedItems());
        verify(poiService).createPoi(any());
    }

    @Test
    void previewShouldCreateRoomSkuWhenHotelPoiHasNoRoom() {
        BookingOrderMapper orderMapper = mock(BookingOrderMapper.class);
        BookingOrderItemMapper itemMapper = mock(BookingOrderItemMapper.class);
        PoiService poiService = mock(PoiService.class);
        TripPlanPersistenceService tripService = mock(TripPlanPersistenceService.class);

        String hotelName = "深圳CBD福田地铁站亚朵酒店";
        PoiDetailVO existing = new PoiDetailVO();
        existing.setId(2002L);
        existing.setName(hotelName);
        existing.setSkus(List.of());
        when(poiService.findByCityAndName("深圳", hotelName)).thenReturn(Optional.of(existing));

        PoiSkuEntity room = new PoiSkuEntity();
        room.setId(3002L);
        room.setPoiId(2002L);
        room.setSkuName("标准大床房 · 1 间夜");
        room.setSkuType("ROOM");
        room.setPrice(BigDecimal.valueOf(380));
        room.setAvailableStock(20);
        room.setStatus(1);
        when(poiService.createSku(anyLong(), any())).thenReturn(room);

        BookingOrderService service = new BookingOrderService(orderMapper, itemMapper, poiService, tripService, null);
        BookingPreviewVO preview = service.previewFromPlan(1L, previewRequest(planWithHotel(hotelName, 380, 1)));

        assertEquals(1, preview.getItems().size());
        assertEquals("ROOM", preview.getItems().get(0).getSkuType());
        assertEquals(0, BigDecimal.valueOf(380).compareTo(preview.getItems().get(0).getUnitPrice()));
        verify(poiService).createSku(anyLong(), any());
        verify(poiService, never()).createPoi(any());
    }

    private BookingPreviewRequest previewRequest(TripPlan plan) {
        BookingPreviewRequest request = new BookingPreviewRequest();
        request.setPlan(plan);
        return request;
    }

    private TripPlan planWithHotel(String hotelName, int nightlyPrice, int days) {
        Hotel hotel = new Hotel(
            hotelName, "深圳市福田区", new Location(114.06, 22.54),
            "¥300-500", "4.6", "", "连锁酒店", nightlyPrice, ""
        );
        List<DayPlan> dayPlans = new java.util.ArrayList<>();
        for (int i = 0; i < days; i++) {
            dayPlans.add(new DayPlan(
                java.time.LocalDate.of(2026, 12, 18).plusDays(i).toString(), i, "深圳", false, "",
                "城市漫步", "公交", "舒适型酒店", hotel, List.of(), List.of(), List.of()
            ));
        }
        return new TripPlan(
            "深圳", List.of("深圳"), "2026-12-18", "2026-12-19",
            dayPlans, List.of(), "", null, "transit"
        );
    }

    @Test
    void closeExpiredOrdersShouldNotUseBatchTransactionalAndShouldIsolateFailures() throws NoSuchMethodException {
        Method method = BookingOrderService.class.getMethod("closeExpiredOrders");
        org.junit.jupiter.api.Assertions.assertNull(method.getAnnotation(org.springframework.transaction.annotation.Transactional.class),
            "定时关单外层批次方法不得标注 @Transactional，避免吞异常导致关单未补库存");

        BookingOrderMapper orderMapper = mock(BookingOrderMapper.class);
        BookingOrderItemMapper itemMapper = mock(BookingOrderItemMapper.class);
        PoiService poiService = mock(PoiService.class);
        TripPlanPersistenceService tripService = mock(TripPlanPersistenceService.class);

        BookingOrderEntity o1 = new BookingOrderEntity();
        o1.setId(1L);
        o1.setOrderNo("TS1");
        o1.setStatus(BookingOrderService.STATUS_PENDING_PAY);
        BookingOrderEntity o2 = new BookingOrderEntity();
        o2.setId(2L);
        o2.setOrderNo("TS2");
        o2.setStatus(BookingOrderService.STATUS_PENDING_PAY);

        when(orderMapper.selectList(any())).thenReturn(List.of(o1, o2));
        when(orderMapper.transitionStatusWithReason(eq(1L), anyString(), anyString(), anyString()))
            .thenThrow(new RuntimeException("simulated db error on order 1"));
        when(orderMapper.transitionStatusWithReason(eq(2L), anyString(), anyString(), anyString()))
            .thenReturn(1);
        BookingOrderItemEntity item2 = new BookingOrderItemEntity();
        item2.setOrderId(2L);
        item2.setSkuId(99L);
        item2.setQuantity(2);
        when(itemMapper.selectList(any())).thenReturn(List.of(item2));

        BookingOrderService service = new BookingOrderService(orderMapper, itemMapper, poiService, tripService, null);
        service.closeExpiredOrders();

        assertEquals(BookingOrderService.STATUS_CLOSED, o2.getStatus());
        verify(poiService, times(1)).restoreStock(99L, 2);
    }

    @Test
    @SuppressWarnings("unchecked")
    void createOrderShouldHandleDuplicateKeyGracefullyAndReturnExistingOrder() {
        BookingOrderMapper orderMapper = mock(BookingOrderMapper.class);
        BookingOrderItemMapper itemMapper = mock(BookingOrderItemMapper.class);
        PoiService poiService = mock(PoiService.class);
        TripPlanPersistenceService tripService = mock(TripPlanPersistenceService.class);

        BookingOrderEntity existing = new BookingOrderEntity();
        existing.setId(77L);
        existing.setOrderNo("TS-DUP");
        existing.setUserId(1L);
        existing.setStatus(BookingOrderService.STATUS_PENDING_PAY);
        when(orderMapper.selectOne(any())).thenReturn(null, existing);
        when(orderMapper.insert(any(BookingOrderEntity.class)))
            .thenThrow(new org.springframework.dao.DuplicateKeyException("uk_order_idempotency"));

        PoiSkuEntity sku = new PoiSkuEntity();
        sku.setId(5001L);
        sku.setPoiId(500L);
        sku.setSkuName("门票");
        sku.setSkuType("TICKET");
        sku.setPrice(BigDecimal.valueOf(50));
        sku.setAvailableStock(10);
        sku.setVersion(1);
        sku.setStatus(1);
        when(poiService.requireSku(5001L)).thenReturn(sku);
        when(poiService.deductStockOptimistic(5001L, 1, 1)).thenReturn(true);
        PoiDetailVO poi = new PoiDetailVO();
        poi.setId(500L);
        poi.setName("景区");
        when(poiService.getPoiDetail(500L)).thenReturn(poi);
        when(itemMapper.selectList(any())).thenReturn(List.of());

        BookingOrderService service = new BookingOrderService(orderMapper, itemMapper, poiService, tripService, null);
        BookingCreateItemInput item = new BookingCreateItemInput();
        item.setSkuId(5001L);
        item.setQuantity(1);
        BookingCreateRequest req = new BookingCreateRequest();
        req.setIdempotencyKey("dup-key");
        req.setContactName("王五");
        req.setContactPhone("13700137000");
        req.setItems(List.of(item));

        BookingOrderVO vo = service.createOrder(1L, req);
        assertEquals("TS-DUP", vo.getOrderNo());
    }
}
