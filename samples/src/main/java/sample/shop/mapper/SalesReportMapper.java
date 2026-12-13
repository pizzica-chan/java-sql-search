package sample.shop.mapper;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface SalesReportMapper {
    List<Map<String, Object>> summary(@Param("table") String table, @Param("from") LocalDate from,
                                      @Param("sortColumn") String sortColumn, @Param("sortDir") String sortDir);

    long countRows(String table);
}
