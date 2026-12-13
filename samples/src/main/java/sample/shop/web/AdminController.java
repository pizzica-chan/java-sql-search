package sample.shop.web;

import java.time.LocalDate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import sample.shop.service.InventoryService;
import sample.shop.service.OrderAdminService;

/** 管理の API。月末の締めは MonthlyClosingJob からも呼ぶ */
@RestController
@RequestMapping("/admin")
public class AdminController {

    private final OrderAdminService orderAdminService;
    private final InventoryService inventoryService;

    public AdminController(OrderAdminService orderAdminService, InventoryService inventoryService) {
        this.orderAdminService = orderAdminService;
        this.inventoryService = inventoryService;
    }

    @PostMapping("/close-month")
    public void closeMonth(@RequestParam String monthEnd) {
        orderAdminService.closeMonth(LocalDate.parse(monthEnd));
    }

    @PostMapping("/products/reprice")
    public int reprice(@RequestParam int over) {
        return orderAdminService.repriceOverstock(over);
    }

    @PostMapping("/inventory/{productId}/restock")
    public void restock(@PathVariable long productId, @RequestParam int qty) {
        inventoryService.restock(productId, qty);
    }

    @PostMapping("/inventory/init")
    public int initInventory() {
        return inventoryService.initMissing();
    }
}
