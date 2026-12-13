package sample.shop.mapper;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** XML の無い mapper。イベントを受け取るメソッドから呼ぶ */
@Mapper
public interface AuditLogMapper {

    @Insert("INSERT INTO audit_log (action, target_id, logged_at) VALUES (#{action}, #{targetId}, #{loggedAt})")
    int insert(@Param("action") String action, @Param("targetId") long targetId,
               @Param("loggedAt") LocalDateTime loggedAt);
}
