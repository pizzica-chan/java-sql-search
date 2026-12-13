package sample.member.mapper;

import org.apache.ibatis.jdbc.SQL;
import sample.member.domain.MemberCondition;

/** 引数の Entity の中身によって WHERE が変わる Provider */
public class MemberSqlProvider {

    public String searchByProvider(MemberCondition cond) {
        return new SQL() {{
            SELECT("id, name, email, status");
            FROM("members");
            if (cond.getName() != null) {
                WHERE("name = #{name}");
            }
            if (cond.getAddress() != null) {
                WHERE("city = #{address.city}");
            }
            ORDER_BY("id");
        }}.toString();
    }
}
