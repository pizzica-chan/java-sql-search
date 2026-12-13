package sample.shop.service;

import java.time.Duration;
import java.time.LocalDateTime;
import org.springframework.stereotype.Service;
import sample.shop.mapper.SalesOrderMapper;
import sample.shop.repository.SalesOrderRepository;

/** 定期実行から呼ぶサービス。Repository を通す処理と、mapper を直接呼ぶ処理がある */
@Service
public class OrderMaintenanceService {

    private final SalesOrderRepository salesOrderRepository;
    private final SalesOrderMapper salesOrderMapper;

    public OrderMaintenanceService(SalesOrderRepository salesOrderRepository, SalesOrderMapper salesOrderMapper) {
        this.salesOrderRepository = salesOrderRepository;
        this.salesOrderMapper = salesOrderMapper;
    }

    public int cancelStale(Duration age) {
        return salesOrderRepository.cancelStaleBefore(LocalDateTime.now().minus(age));
    }

    public void ship(long orderId) {
        salesOrderMapper.updateStatus(orderId, "SHIPPED");
    }

    public void changeQty(long orderId, long productId, int qty) {
        salesOrderMapper.updateLineQty(orderId, productId, qty);
    }

    /** 注文を取り消し、明細を消す。同じメソッドから 2 つの文を呼ぶ */
    public void cancel(long orderId) {
        salesOrderMapper.updateStatus(orderId, "CANCELLED");
        salesOrderMapper.deleteLines(orderId);
    }
}
