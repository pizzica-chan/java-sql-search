package sample;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** DerivedMapper.xml と同じ namespace の mapper。 */
@Mapper
public interface DerivedMapper {

    List<Map<String, Object>> userTotals();

    List<Map<String, Object>> withQuery(@Param("name") String name);
}
