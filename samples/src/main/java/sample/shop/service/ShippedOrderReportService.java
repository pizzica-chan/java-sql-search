package sample.shop.service;

import org.springframework.stereotype.Service;
import sample.shop.mapper.SalesOrderMapper;

/** PendingOrderReportService と同じ親クラスの、もう 1 つの子クラス。同じ文を別の値で呼ぶ */
@Service
public class ShippedOrderReportService extends AbstractReportService {

    private final SalesOrderMapper salesOrderMapper;

    public ShippedOrderReportService(SalesOrderMapper salesOrderMapper) {
        this.salesOrderMapper = salesOrderMapper;
    }

    @Override
    protected String name() {
        return "shipped-orders";
    }

    @Override
    protected int count() {
        return salesOrderMapper.countByStatus("SHIPPED");
    }
}
