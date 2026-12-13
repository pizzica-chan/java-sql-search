package sample.shop.service;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import sample.shop.mapper.SalesOrderMapper;

/** 親クラスの export() から呼ばれる count() で mapper を呼ぶ。mapper はフィールドに @Autowired で受け取る */
@Service
public class PendingOrderReportService extends AbstractReportService {

    @Autowired
    private SalesOrderMapper salesOrderMapper;

    @Override
    protected String name() {
        return "pending-orders";
    }

    @Override
    protected int count() {
        return salesOrderMapper.countByStatus("PENDING");
    }
}
