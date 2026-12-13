package sample.shop.repository;

import java.util.List;
import java.util.Optional;
import sample.shop.domain.Product;

/** 商品の Repository。実装はキャッシュ（@Primary）と MyBatis の 2 つ */
public interface ProductRepository {

    Optional<Product> findById(long id);

    List<Product> findAll();

    void changePrice(long id, int price);
}
