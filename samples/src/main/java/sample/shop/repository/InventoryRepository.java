package sample.shop.repository;

/** 在庫の Repository。実装が 1 つだけなので、その実装が入る */
public interface InventoryRepository {

    int available(long productId);

    boolean decrease(long productId, int qty);

    void increase(long productId, int qty);

    int initMissing();
}
