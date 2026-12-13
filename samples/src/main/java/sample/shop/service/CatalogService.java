package sample.shop.service;

import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import sample.shop.domain.Product;
import sample.shop.mapper.ProductMapper;

/** 商品の検索。ProductService と違い、Repository を通さずに mapper を呼ぶ */
@Service
public class CatalogService {

    private final ProductMapper productMapper;

    public CatalogService(ProductMapper productMapper) {
        this.productMapper = productMapper;
    }

    public List<Product> search(String keyword) {
        return productMapper.searchByName("%" + keyword + "%");
    }

    public Map<String, Object> withStock(long id) {
        return productMapper.findWithStock(id);
    }

    public void requireAll(List<Long> ids) {
        List<Product> found = productMapper.findByIds(ids);
        if (found.size() != ids.size()) {
            throw new IllegalArgumentException("ない商品があります: " + ids);
        }
    }
}
