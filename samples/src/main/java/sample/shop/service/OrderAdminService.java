package sample.shop.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import org.springframework.stereotype.Service;
import sample.shop.mapper.OrderAdminMapper;

/** 月末の締めと管理の操作。締めでは 1 つのメソッドから、5 つのテーブルを書き換える文を順に呼ぶ */
@Service
public class OrderAdminService {

    private final OrderAdminMapper orderAdminMapper;
    private final CustomerService customerService;

    public OrderAdminService(OrderAdminMapper orderAdminMapper, CustomerService customerService) {
        this.orderAdminMapper = orderAdminMapper;
        this.customerService = customerService;
    }

    public void closeMonth(LocalDate monthEnd) {
        LocalDateTime before = monthEnd.atStartOfDay();
        orderAdminMapper.restockCancelled();
        orderAdminMapper.deleteLinesOfCancelled(before);
        orderAdminMapper.deleteCancelled(before);
        orderAdminMapper.archiveOrders(before.minusYears(1));
        orderAdminMapper.downgradeInactive(monthEnd.minusMonths(6));
        customerService.purgeInactive();
    }

    public int repriceOverstock(int over) {
        return orderAdminMapper.repriceOverstock(over);
    }
}
