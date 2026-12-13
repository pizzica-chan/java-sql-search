package sample.shop.service;

import org.springframework.stereotype.Service;
import sample.shop.repository.InventoryRepository;

@Service
public class InventoryService {

    private final InventoryRepository inventoryRepository;

    public InventoryService(InventoryRepository inventoryRepository) {
        this.inventoryRepository = inventoryRepository;
    }

    public void reserve(long productId, int qty) {
        if (!inventoryRepository.decrease(productId, qty)) {
            throw new IllegalStateException("在庫が足りません: " + productId);
        }
    }

    public int available(long productId) {
        return inventoryRepository.available(productId);
    }

    public void restock(long productId, int qty) {
        inventoryRepository.increase(productId, qty);
    }

    /** 在庫の行の無い商品に、在庫 0 の行を作る */
    public int initMissing() {
        return inventoryRepository.initMissing();
    }
}
