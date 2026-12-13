package sample.shop.service;

import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import sample.shop.repository.SalesOrderRepository;

/** 参照だけのサービス */
@Service
public class OrderQueryService {

    private final SalesOrderRepository salesOrderRepository;

    public OrderQueryService(SalesOrderRepository salesOrderRepository) {
        this.salesOrderRepository = salesOrderRepository;
    }

    public List<Map<String, Object>> history(long customerId) {
        return salesOrderRepository.findByCustomer(customerId);
    }

    public List<Map<String, Object>> detail(long orderId) {
        return salesOrderRepository.findDetail(orderId);
    }

    public List<Map<String, Object>> byStatuses(List<String> statuses) {
        return salesOrderRepository.findByStatuses(statuses);
    }
}
