package sample.shop.domain;

/** 注文の明細 */
public class OrderLine {
    private long productId;
    private int qty;
    private int price;

    public long getProductId() {
        return productId;
    }

    public int getQty() {
        return qty;
    }

    public int getPrice() {
        return price;
    }
}
