package sample.shop.usecase;

import org.springframework.stereotype.Service;
import sample.shop.domain.Customer;
import sample.shop.domain.SalesOrder;
import sample.shop.service.CheckoutService;
import sample.shop.service.CustomerService;
import sample.shop.web.OrderRequest;

/** アプリケーション層。顧客を確かめてから、ドメインのサービスに注文の確定を任せる */
@Service
public class PlaceOrderUseCase {

    private final CustomerService customerService;
    private final CheckoutService checkoutService;

    public PlaceOrderUseCase(CustomerService customerService, CheckoutService checkoutService) {
        this.customerService = customerService;
        this.checkoutService = checkoutService;
    }

    public SalesOrder execute(OrderRequest request) {
        Customer customer = customerService.get(request.customerId());
        return checkoutService.placeOrder(customer.getId(), request.lines());
    }
}
