package com.zkry.order.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.zkry.common.core.exception.BizException;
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
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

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
        when(itemMapper.selectList(any())).thenReturn(List.of(item));

        BookingOrderService service = new BookingOrderService(orderMapper, itemMapper, poiService, tripService, null);
        BookingOrderVO refunded = service.cancelOrRefundOrder(1L, 99L, "行程变更", false);

        assertEquals(BookingOrderService.STATUS_REFUNDED, refunded.getStatus());
        verify(poiService).restoreStock(10081L, 2);
        verify(orderMapper).updateById(existing);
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
}
