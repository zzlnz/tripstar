package com.zkry.api.order;

import cn.dev33.satoken.stp.StpUtil;
import com.zkry.common.core.domain.PageResult;
import com.zkry.common.core.domain.R;
import com.zkry.common.satoken.core.LoginHelper;
import com.zkry.order.dto.OrderDtos.BookingCreateRequest;
import com.zkry.order.dto.OrderDtos.BookingOrderVO;
import com.zkry.order.dto.OrderDtos.BookingPreviewRequest;
import com.zkry.order.dto.OrderDtos.BookingPreviewVO;
import com.zkry.order.dto.OrderDtos.CancelOrderRequest;
import com.zkry.order.service.BookingOrderService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 旅游订单预订接口（受 Sa-Token 登录鉴权保护）。
 */
@RestController
@RequestMapping("/api/orders")
public class BookingOrderController {

    private final BookingOrderService orderService;

    public BookingOrderController(BookingOrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping("/preview")
    public R<BookingPreviewVO> preview(@RequestBody BookingPreviewRequest request) {
        return R.ok(orderService.previewFromPlan(LoginHelper.getUserId(), request));
    }

    @PostMapping
    public R<BookingOrderVO> createOrder(@RequestBody BookingCreateRequest request) {
        return R.ok(orderService.createOrder(LoginHelper.getUserId(), request));
    }

    @GetMapping
    public R<PageResult<BookingOrderVO>> listOrders(
        @RequestParam(required = false) String status,
        @RequestParam(defaultValue = "1") int pageNum,
        @RequestParam(defaultValue = "10") int pageSize
    ) {
        boolean isAdmin = StpUtil.hasRole("ADMIN");
        return R.ok(orderService.listUserOrders(LoginHelper.getUserId(), status, pageNum, pageSize, isAdmin));
    }

    @GetMapping("/{id}")
    public R<BookingOrderVO> getOrderDetail(@PathVariable Long id) {
        boolean isAdmin = StpUtil.hasRole("ADMIN");
        return R.ok(orderService.getOrderDetail(LoginHelper.getUserId(), id, isAdmin));
    }

    @PostMapping("/{id}/pay")
    public R<BookingOrderVO> payOrder(@PathVariable Long id) {
        boolean isAdmin = StpUtil.hasRole("ADMIN");
        return R.ok(orderService.payOrder(LoginHelper.getUserId(), id, isAdmin));
    }

    @PostMapping("/{id}/cancel")
    public R<BookingOrderVO> cancelOrder(
        @PathVariable Long id,
        @RequestBody(required = false) CancelOrderRequest request
    ) {
        boolean isAdmin = StpUtil.hasRole("ADMIN");
        String reason = request == null ? null : request.getReason();
        return R.ok(orderService.cancelOrRefundOrder(LoginHelper.getUserId(), id, reason, isAdmin));
    }
}
