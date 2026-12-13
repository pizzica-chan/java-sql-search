package sample.member.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.SelectProvider;
import org.apache.ibatis.annotations.Update;
import sample.member.domain.Member;
import sample.member.domain.MemberCondition;

/**
 * Entity や Map を引数にする mapper。countBy、updateStatus、findDormant、purgeWithdrawn はメソッドを書かず、
 * MemberDao と MemberArchiveDao が SqlSession に文の id を文字列で渡して呼ぶ
 */
@Mapper
public interface MemberMapper {

    Member findById(long id);

    /** Entity を 1 つ渡す。XML では #{name} や #{address.city} のようにプロパティの名前で読む */
    int insert(Member member);

    int update(Member member);

    /** 検索の条件の Entity。${sortColumn} も Entity のプロパティ */
    List<Member> search(MemberCondition cond);

    /** Map を渡す。XML では #{name} や ${orderBy} のように Map のキーで読む */
    List<Member> searchByMap(Map<String, Object> params);

    /** @Param を付けた Entity。XML では #{cond.name} のように @Param の名前から読む */
    List<Member> searchPage(@Param("cond") MemberCondition cond, @Param("limit") int limit);

    /** Entity の List。@Param が無いので、XML では collection="list" で読む */
    int insertAll(List<Member> members);

    int insertTags(Member member);

    /** アノテーションの SQL でも、Entity のプロパティを #{...} で読む。呼び出し元: MemberService.changeContact */
    @Update("UPDATE members SET email = #{email}, status = #{status} WHERE id = #{id}")
    int updateContact(Member member);

    /** Provider が Entity の中身を見て SQL を組み立てる。呼び出し元: MemberQueryService.searchByCity */
    @SelectProvider(type = MemberSqlProvider.class, method = "searchByProvider")
    List<Member> searchByProvider(MemberCondition cond);
}
