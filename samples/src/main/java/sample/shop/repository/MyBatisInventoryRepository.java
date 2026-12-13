package sample.shop.repository;

import org.springframework.stereotype.Repository;
import sample.shop.mapper.InventoryMapper;

@Repository
public class MyBatisInventoryRepository implements InventoryRepository {

    private final InventoryMapper inventoryMapper;

    public MyBatisInventoryRepository(InventoryMapper inventoryMapper) {
        this.inventoryMapper = inventoryMapper;
    }

    @Override
    public int available(long productId) {
        Integer qty = inventoryMapper.findQty(productId);
        return qty == null ? 0 : qty;
    }

    @Override
    public boolean decrease(long productId, int qty) {
        return inventoryMapper.decrease(productId, qty) == 1;
    }

    @Override
    public void increase(long productId, int qty) {
        inventoryMapper.increase(productId, qty);
    }

    @Override
    public int initMissing() {
        return inventoryMapper.insertMissing();
    }
}
