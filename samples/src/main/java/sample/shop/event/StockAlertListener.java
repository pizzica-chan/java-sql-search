package sample.shop.event;

import java.util.List;
import java.util.Map;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import sample.shop.service.AnalyticsService;

/** 注文を確定したときのイベントを受け取り、在庫の少ない商品を調べる。AuditListener と同じイベントを受け取る */
@Component
public class StockAlertListener {

    private final AnalyticsService analyticsService;

    public StockAlertListener(AnalyticsService analyticsService) {
        this.analyticsService = analyticsService;
    }

    @EventListener
    public void onOrderPlaced(OrderPlacedEvent event) {
        List<Map<String, Object>> low = analyticsService.lowStock();
        if (!low.isEmpty()) {
            System.out.println("在庫の少ない商品: " + low);
        }
    }
}
