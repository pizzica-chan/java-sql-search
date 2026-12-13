package sample.shop.web;

import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import sample.shop.domain.SalesOrder;
import sample.shop.service.OrderMaintenanceService;
import sample.shop.service.OrderQueryService;
import sample.shop.usecase.PlaceOrderUseCase;

/**
 * 注文の API。
 * POST は UseCase → ドメインのサービス → Service と Repository → mapper（とイベント）、
 * GET は参照のサービス → Repository → mapper、出荷は Service から mapper を直接呼ぶ
 */
@RestController
@RequestMapping("/orders")
public class OrderController {

    private final PlaceOrderUseCase placeOrderUseCase;
    private final OrderQueryService orderQueryService;
    private final OrderMaintenanceService orderMaintenanceService;

    public OrderController(PlaceOrderUseCase placeOrderUseCase, OrderQueryService orderQueryService,
                           OrderMaintenanceService orderMaintenanceService) {
        this.placeOrderUseCase = placeOrderUseCase;
        this.orderQueryService = orderQueryService;
        this.orderMaintenanceService = orderMaintenanceService;
    }

    @PostMapping
    public SalesOrder place(@RequestBody OrderRequest request) {
        return placeOrderUseCase.execute(request);
    }

    @GetMapping
    public List<Map<String, Object>> history(@RequestParam long customerId) {
        return orderQueryService.history(customerId);
    }

    @PostMapping("/{id}/ship")
    public void ship(@PathVariable long id) {
        orderMaintenanceService.ship(id);
    }

    @GetMapping("/{id}")
    public List<Map<String, Object>> detail(@PathVariable long id) {
        return orderQueryService.detail(id);
    }

    @GetMapping("/status")
    public List<Map<String, Object>> byStatuses(@RequestParam List<String> statuses) {
        return orderQueryService.byStatuses(statuses);
    }

    @PutMapping("/{id}/lines/{productId}")
    public void changeQty(@PathVariable long id, @PathVariable long productId, @RequestParam int qty) {
        orderMaintenanceService.changeQty(id, productId, qty);
    }

    @PostMapping("/{id}/cancel")
    public void cancel(@PathVariable long id) {
        orderMaintenanceService.cancel(id);
    }
}
