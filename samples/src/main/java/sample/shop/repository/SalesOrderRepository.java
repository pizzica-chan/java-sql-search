package sample.shop.repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Repository;
import sample.shop.domain.SalesOrder;
import sample.shop.mapper.SalesOrderMapper;

/** インターフェースを持たない Repository のクラス */
@Repository
public class SalesOrderRepository {

    private final SalesOrderMapper salesOrderMapper;

    public SalesOrderRepository(SalesOrderMapper salesOrderMapper) {
        this.salesOrderMapper = salesOrderMapper;
    }

    public void save(SalesOrder order) {
        salesOrderMapper.insertOrder(order);
        order.getLines().forEach(line -> salesOrderMapper.insertLine(order.getId(), line));
    }

    public List<Map<String, Object>> findByCustomer(long customerId) {
        return salesOrderMapper.findByCustomer(customerId);
    }

    public int cancelStaleBefore(LocalDateTime before) {
        return salesOrderMapper.cancelStale(before);
    }

    public List<Map<String, Object>> findDetail(long id) {
        return salesOrderMapper.findDetail(id);
    }

    public List<Map<String, Object>> findByStatuses(List<String> statuses) {
        return salesOrderMapper.findByStatuses(statuses);
    }
}
