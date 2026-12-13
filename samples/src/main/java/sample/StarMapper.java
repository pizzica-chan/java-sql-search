package sample;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** StarMapper.xml と同じ namespace の mapper。アノテーションの SELECT * も確認する。 */
@Mapper
public interface StarMapper {

    Map<String, Object> findAll(@Param("id") long id);

    List<Map<String, Object>> findNamed();

    int copyUsers();

    /** アノテーションに書いた SELECT * も users.* (SELECT) になる */
    @Select("SELECT * FROM users WHERE email = #{email}")
    Map<String, Object> findByEmail(@Param("email") String email);
}
