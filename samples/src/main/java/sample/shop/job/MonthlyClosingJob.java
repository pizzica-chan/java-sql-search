package sample.shop.job;

import java.time.LocalDate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import sample.shop.service.OrderAdminService;

/** 定期実行の入口。毎月 1 日に前の月を締める */
@Component
public class MonthlyClosingJob {

    private final OrderAdminService orderAdminService;

    public MonthlyClosingJob(OrderAdminService orderAdminService) {
        this.orderAdminService = orderAdminService;
    }

    @Scheduled(cron = "0 0 4 1 * *")
    public void closePreviousMonth() {
        orderAdminService.closeMonth(LocalDate.now().withDayOfMonth(1).minusDays(1));
    }
}
