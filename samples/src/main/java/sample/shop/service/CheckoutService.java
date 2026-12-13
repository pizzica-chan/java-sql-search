package sample.shop.service;

import java.util.List;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import sample.shop.domain.OrderLine;
import sample.shop.domain.SalesOrder;
import sample.shop.event.OrderPlacedEvent;
import sample.shop.repository.SalesOrderRepository;

/** 注文を確定するドメインのサービス。在庫を減らし、注文を保存し、イベントを発行する */
@Service
public class CheckoutService {

    private final InventoryService inventoryService;
    private final SalesOrderRepository salesOrderRepository;
    private final CatalogService catalogService;
    private final ApplicationEventPublisher events;

    public CheckoutService(InventoryService inventoryService, SalesOrderRepository salesOrderRepository,
                           CatalogService catalogService, ApplicationEventPublisher events) {
        this.inventoryService = inventoryService;
        this.salesOrderRepository = salesOrderRepository;
        this.catalogService = catalogService;
        this.events = events;
    }

    public SalesOrder placeOrder(long customerId, List<OrderLine> lines) {
        // 注文する商品がすべてあるかを、先に商品の表で確かめる
        catalogService.requireAll(lines.stream().map(OrderLine::getProductId).toList());
        lines.forEach(line -> inventoryService.reserve(line.getProductId(), line.getQty()));
        SalesOrder order = new SalesOrder(customerId, lines);
        salesOrderRepository.save(order);
        events.publishEvent(new OrderPlacedEvent(order.getId()));
        return order;
    }
}
