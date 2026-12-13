package sample.shop.repository;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Repository;
import sample.shop.domain.Product;

/**
 * キャッシュを挟む Repository。@Primary なので、ProductRepository の変数にはこちらが入る。
 * 本体（MyBatisProductRepository）は @Qualifier で名前を指定して受け取る
 */
@Primary
@Repository
public class CachingProductRepository implements ProductRepository {

    private final ProductRepository delegate;
    private final Map<Long, Optional<Product>> cache = new ConcurrentHashMap<>();

    public CachingProductRepository(@Qualifier("mybatisProductRepository") ProductRepository delegate) {
        this.delegate = delegate;
    }

    @Override
    public Optional<Product> findById(long id) {
        // ラムダの中の呼び出しは、findById からの呼び出しになる
        return cache.computeIfAbsent(id, key -> delegate.findById(key));
    }

    @Override
    public List<Product> findAll() {
        return delegate.findAll();
    }

    @Override
    public void changePrice(long id, int price) {
        cache.remove(id);
        delegate.changePrice(id, price);
    }
}
