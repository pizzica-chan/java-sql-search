package sample.shop.domain;

import java.time.LocalDateTime;
import java.util.List;

/** 注文 */
public class SalesOrder {
    private long id;
    private final long customerId;
    private String status = "PENDING";
    private final LocalDateTime orderedAt = LocalDateTime.now();
    private final List<OrderLine> lines;

    public SalesOrder(long customerId, List<OrderLine> lines) {
        this.customerId = customerId;
        this.lines = lines;
    }

    public long getId() {
        return id;
    }

    public long getCustomerId() {
        return customerId;
    }

    public String getStatus() {
        return status;
    }

    public LocalDateTime getOrderedAt() {
        return orderedAt;
    }

    public List<OrderLine> getLines() {
        return lines;
    }
}
