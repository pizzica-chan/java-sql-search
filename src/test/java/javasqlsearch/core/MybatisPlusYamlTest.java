package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

/** YAML に読まない書き方で書いた MyBatis-Plus の設定を、テーブル名と列の名前の作り方が分からないことにする */
class MybatisPlusYamlTest {

    @Test
    void unreadUnderscoreSettingMakesColumnNamingUnknown() {
        // mybatis-plus.configuration: {map-underscore-to-camel-case: false} は値を読まないので、列の名前の作り方は分からない
        MybatisPlusConfig c = new MybatisPlusConfig();
        c.unreadYamlKey("mybatis-plus.configuration", "application.yml");
        assertNotNull(c.naming().columns().unknownReason());
        assertNull(c.naming().unknownReason());
    }

    @Test
    void mergeKeyAtTheTopMakesNamingUnknown() {
        // ファイルの一番上の <<: *base は、どの設定にもなりうる
        MybatisPlusConfig c = new MybatisPlusConfig();
        c.unreadYamlKey("<<", "application.yml");
        assertNotNull(c.naming().unknownReason());
        assertNotNull(c.naming().columns().unknownReason());
    }

    @Test
    void otherKeysDoNotChangeNaming() {
        MybatisPlusConfig c = new MybatisPlusConfig();
        c.unreadYamlKey("spring.datasource", "application.yml");
        assertNull(c.naming().unknownReason());
        assertNull(c.naming().columns().unknownReason());
    }
}
