package sample.shop.repository;

import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Repository;
import sample.shop.domain.Product;
import sample.shop.mapper.ProductMapper;

/** mapper を呼ぶ本体。CachingProductRepository が @Qualifier で名前を指定して受け取る */
@Repository("mybatisProductRepository")
public class MyBatisProductRepository implements ProductRepository {

    private final ProductMapper productMapper;

    public MyBatisProductRepository(ProductMapper productMapper) {
        this.productMapper = productMapper;
    }

    @Override
    public Optional<Product> findById(long id) {
        return Optional.ofNullable(productMapper.findById(id));
    }

    @Override
    public List<Product> findAll() {
        return productMapper.findAll();
    }

    @Override
    public void changePrice(long id, int price) {
        productMapper.updatePrice(id, price);
    }
}
