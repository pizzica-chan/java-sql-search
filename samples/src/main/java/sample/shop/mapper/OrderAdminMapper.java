package sample.shop.mapper;

import java.time.LocalDate;
import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 月末の締めと管理の操作の mapper */
@Mapper
public interface OrderAdminMapper {

    int restockCancelled();

    int deleteLinesOfCancelled(@Param("before") LocalDateTime before);

    int deleteCancelled(@Param("before") LocalDateTime before);

    int archiveOrders(@Param("before") LocalDateTime before);

    int downgradeInactive(@Param("since") LocalDate since);

    int repriceOverstock(@Param("over") int over);
}
