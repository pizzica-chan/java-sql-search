package sample.shop.web;

import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import sample.shop.domain.Customer;
import sample.shop.service.CustomerService;

/** Controller → Service → DAO（SqlSession に文の id を文字列で渡す）→ mapper XML */
@RestController
@RequestMapping("/customers")
public class CustomerController {

    private final CustomerService customerService;

    public CustomerController(CustomerService customerService) {
        this.customerService = customerService;
    }

    @GetMapping("/{id}")
    public Customer get(@PathVariable long id) {
        return customerService.get(id);
    }

    @PostMapping("/{id}/promote")
    public void promote(@PathVariable long id) {
        customerService.promote(id);
    }

    @GetMapping
    public List<Customer> listByGrade(@RequestParam String grade) {
        return customerService.listByGrade(grade);
    }

    @GetMapping("/summary")
    public List<Map<String, Object>> summary() {
        return customerService.summary();
    }
}
