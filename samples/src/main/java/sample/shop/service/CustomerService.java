package sample.shop.service;

import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import sample.shop.dao.CustomerDao;
import sample.shop.domain.Customer;

@Service
public class CustomerService {

    private final CustomerDao customerDao;

    public CustomerService(CustomerDao customerDao) {
        this.customerDao = customerDao;
    }

    public Customer get(long id) {
        Customer customer = customerDao.findById(id);
        if (customer == null) {
            throw new IllegalArgumentException("顧客がいません: " + id);
        }
        return customer;
    }

    public void promote(long id) {
        customerDao.updateGrade(id, "GOLD");
    }

    public List<Customer> listByGrade(String grade) {
        return customerDao.findByGrade(grade);
    }

    public List<Map<String, Object>> summary() {
        return customerDao.findWithOrderCount();
    }

    public int purgeInactive() {
        return customerDao.deleteWithoutOrders();
    }
}
