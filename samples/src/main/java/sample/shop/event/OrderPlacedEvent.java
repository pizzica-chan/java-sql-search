package sample.shop.event;

/** 注文を確定したときに発行するイベント */
public class OrderPlacedEvent {

    private final long orderId;

    public OrderPlacedEvent(long orderId) {
        this.orderId = orderId;
    }

    public long getOrderId() {
        return orderId;
    }
}
