package sample.shop.mapper;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 集計の mapper。どの文もショップの複数のテーブルを組み合わせて読む */
@Mapper
public interface SalesAnalyticsMapper {

    List<Map<String, Object>> topProducts(@Param("from") LocalDate from, @Param("minQty") int minQty);

    List<Map<String, Object>> customerRanking(@Param("orderBy") String orderBy);

    List<Map<String, Object>> lowStock(@Param("threshold") int threshold);

    List<Map<String, Object>> neverOrdered();

    List<Map<String, Object>> salesByGrade();

    List<Map<String, Object>> searchOrders(@Param("status") String status, @Param("grade") String grade,
                                           @Param("productName") String productName);

    /** アノテーションで書いた文 */
    @Select("SELECT COUNT(DISTINCT so.customer_id) FROM sales_orders so WHERE so.ordered_at >= #{since}")
    int activeCustomers(@Param("since") LocalDate since);
}
