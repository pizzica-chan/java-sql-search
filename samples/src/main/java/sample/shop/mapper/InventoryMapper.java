package sample.shop.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface InventoryMapper {

    Integer findQty(@Param("productId") long productId);

    int decrease(@Param("productId") long productId, @Param("qty") int qty);

    int increase(@Param("productId") long productId, @Param("qty") int qty);

    int insertMissing();
}
