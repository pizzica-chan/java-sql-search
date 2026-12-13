package sample.shop.mapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import sample.shop.domain.OrderLine;
import sample.shop.domain.SalesOrder;

@Mapper
public interface SalesOrderMapper {

    int insertOrder(SalesOrder order);

    int insertLine(@Param("orderId") long orderId, @Param("line") OrderLine line);

    List<Map<String, Object>> findByCustomer(@Param("customerId") long customerId);

    int updateStatus(@Param("id") long id, @Param("status") String status);

    int cancelStale(@Param("before") LocalDateTime before);

    List<Map<String, Object>> findDetail(@Param("id") long id);

    List<Map<String, Object>> findByStatuses(@Param("statuses") List<String> statuses);

    int updateLineQty(@Param("orderId") long orderId, @Param("productId") long productId, @Param("qty") int qty);

    int deleteLines(@Param("orderId") long orderId);

    /** アノテーションで書いた文。レポートの子クラスから呼ぶ */
    @Select("SELECT COUNT(*) FROM sales_orders WHERE status = #{status}")
    int countByStatus(@Param("status") String status);

    /** アノテーションで書いた、2 つのテーブルを JOIN する文。AnalyticsService から呼ぶ */
    @Select("SELECT so.customer_id, SUM(ol.qty * ol.price) AS amount FROM sales_orders so "
            + "JOIN order_lines ol ON ol.order_id = so.id WHERE so.status = 'SHIPPED' GROUP BY so.customer_id")
    List<Map<String, Object>> sumByCustomer();
}
