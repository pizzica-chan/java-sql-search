package sample.shop.job;

import java.time.Duration;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import sample.shop.service.OrderMaintenanceService;

/** 定期実行の入口。1 日たっても確定しない注文を取り消す */
@Component
public class OrderCleanupJob {

    private final OrderMaintenanceService orderMaintenanceService;

    public OrderCleanupJob(OrderMaintenanceService orderMaintenanceService) {
        this.orderMaintenanceService = orderMaintenanceService;
    }

    @Scheduled(cron = "0 0 3 * * *")
    public void cancelStaleOrders() {
        orderMaintenanceService.cancelStale(Duration.ofDays(1));
    }
}
