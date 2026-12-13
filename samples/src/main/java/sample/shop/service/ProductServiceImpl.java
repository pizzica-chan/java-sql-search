package sample.shop.service;

import java.util.List;
import org.springframework.stereotype.Service;
import sample.shop.domain.Product;
import sample.shop.repository.ProductRepository;

@Service
public class ProductServiceImpl implements ProductService {

    private final ProductRepository productRepository;

    public ProductServiceImpl(ProductRepository productRepository) {
        this.productRepository = productRepository;
    }

    @Override
    public Product find(long id) {
        return productRepository.findById(id).orElseThrow();
    }

    @Override
    public List<Product> list() {
        return productRepository.findAll();
    }

    @Override
    public void changePrice(long id, int price) {
        if (price <= 0) {
            throw new IllegalArgumentException("price");
        }
        productRepository.changePrice(id, price);
    }
}
