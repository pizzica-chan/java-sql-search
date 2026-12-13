package sample.shop.service;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import sample.shop.mapper.SalesAnalyticsMapper;
import sample.shop.mapper.SalesOrderMapper;

/** 集計のサービス。SalesAnalyticsMapper と、SalesOrderMapper のアノテーションの文を呼ぶ */
@Service
public class AnalyticsService {

    private final SalesAnalyticsMapper analyticsMapper;
    private final SalesOrderMapper salesOrderMapper;

    public AnalyticsService(SalesAnalyticsMapper analyticsMapper, SalesOrderMapper salesOrderMapper) {
        this.analyticsMapper = analyticsMapper;
        this.salesOrderMapper = salesOrderMapper;
    }

    public List<Map<String, Object>> topProducts(int days) {
        return analyticsMapper.topProducts(LocalDate.now().minusDays(days), 10);
    }

    public List<Map<String, Object>> rankingByAmount() {
        return analyticsMapper.customerRanking("amount DESC");
    }

    public List<Map<String, Object>> rankingByName() {
        return analyticsMapper.customerRanking("c.name");
    }

    public List<Map<String, Object>> lowStock() {
        return analyticsMapper.lowStock(5);
    }

    public List<Map<String, Object>> neverOrdered() {
        return analyticsMapper.neverOrdered();
    }

    public List<Map<String, Object>> salesByGrade() {
        return analyticsMapper.salesByGrade();
    }

    public List<Map<String, Object>> searchOrders(String status, String grade, String productName) {
        return analyticsMapper.searchOrders(status, grade, productName == null ? null : "%" + productName + "%");
    }

    public Map<String, Object> dashboard() {
        return Map.of(
                "activeCustomers", analyticsMapper.activeCustomers(LocalDate.now().minusDays(30)),
                "amountByCustomer", salesOrderMapper.sumByCustomer());
    }
}
