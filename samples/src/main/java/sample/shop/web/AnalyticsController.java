package sample.shop.web;

import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import sample.shop.service.AnalyticsService;

/** 集計の API。どれも AnalyticsService から SalesAnalyticsMapper を呼ぶ */
@RestController
@RequestMapping("/analytics")
public class AnalyticsController {

    private final AnalyticsService analyticsService;

    public AnalyticsController(AnalyticsService analyticsService) {
        this.analyticsService = analyticsService;
    }

    @GetMapping("/top-products")
    public List<Map<String, Object>> topProducts(@RequestParam(defaultValue = "30") int days) {
        return analyticsService.topProducts(days);
    }

    @GetMapping("/customers")
    public List<Map<String, Object>> ranking(@RequestParam(defaultValue = "amount") String sort) {
        return "name".equals(sort) ? analyticsService.rankingByName() : analyticsService.rankingByAmount();
    }

    @GetMapping("/low-stock")
    public List<Map<String, Object>> lowStock() {
        return analyticsService.lowStock();
    }

    @GetMapping("/never-ordered")
    public List<Map<String, Object>> neverOrdered() {
        return analyticsService.neverOrdered();
    }

    @GetMapping("/orders")
    public List<Map<String, Object>> searchOrders(@RequestParam(required = false) String status,
                                                  @RequestParam(required = false) String grade,
                                                  @RequestParam(required = false) String product) {
        return analyticsService.searchOrders(status, grade, product);
    }

    @GetMapping("/dashboard")
    public Map<String, Object> dashboard() {
        return analyticsService.dashboard();
    }
}
