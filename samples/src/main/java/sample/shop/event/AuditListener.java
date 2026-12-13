package sample.shop.event;

import java.time.LocalDateTime;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import sample.shop.mapper.AuditLogMapper;

/** イベントを受け取って監査ログを書く。CheckoutService の publishEvent から呼ばれる */
@Component
public class AuditListener {

    private final AuditLogMapper auditLogMapper;

    public AuditListener(AuditLogMapper auditLogMapper) {
        this.auditLogMapper = auditLogMapper;
    }

    @EventListener
    public void onOrderPlaced(OrderPlacedEvent event) {
        auditLogMapper.insert("ORDER_PLACED", event.getOrderId(), LocalDateTime.now());
    }
}
