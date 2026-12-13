package sample.shop.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import sample.shop.domain.Product;

@Mapper
public interface ProductMapper {

    Product findById(@Param("id") long id);

    List<Product> findAll();

    int updatePrice(@Param("id") long id, @Param("price") int price);

    List<Product> searchByName(@Param("keyword") String keyword);

    Map<String, Object> findWithStock(@Param("id") long id);

    List<Product> findByIds(@Param("ids") List<Long> ids);
}
