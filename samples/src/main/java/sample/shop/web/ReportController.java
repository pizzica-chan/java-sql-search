package sample.shop.web;

import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import sample.shop.service.AnalyticsService;
import sample.shop.service.PendingOrderReportService;
import sample.shop.service.ShippedOrderReportService;

/** 子クラスの型の変数から、親クラスで宣言したメソッド（export）を呼ぶ */
@RestController
public class ReportController {

    private final PendingOrderReportService pendingOrderReportService;
    private final ShippedOrderReportService shippedOrderReportService;
    private final AnalyticsService analyticsService;

    public ReportController(PendingOrderReportService pendingOrderReportService,
                            ShippedOrderReportService shippedOrderReportService, AnalyticsService analyticsService) {
        this.pendingOrderReportService = pendingOrderReportService;
        this.shippedOrderReportService = shippedOrderReportService;
        this.analyticsService = analyticsService;
    }

    @GetMapping("/reports/pending-orders")
    public Map<String, Object> pendingOrders() {
        return pendingOrderReportService.export();
    }

    @GetMapping("/reports/shipped-orders")
    public Map<String, Object> shippedOrders() {
        return shippedOrderReportService.export();
    }

    @GetMapping("/reports/sales-by-grade")
    public List<Map<String, Object>> salesByGrade() {
        return analyticsService.salesByGrade();
    }
}
