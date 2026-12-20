package javasqlsearch.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.prefs.Preferences;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 名前を変える前の保存先から、設定を引き継ぐ */
class SettingsTest {

    /** 利用者の設定を書き換えないように、テスト用のノードの下で試す */
    private Preferences root;

    @BeforeEach
    void setUp() throws Exception {
        root = Preferences.userRoot().node("javasqlsearch-settings-test");
        root.removeNode();
        root = Preferences.userRoot().node("javasqlsearch-settings-test");
    }

    @AfterEach
    void tearDown() throws Exception {
        root.removeNode();
    }

    @Test
    void copiesOldNodeWhenNewNodeIsMissing() {
        Preferences old = root.node("old");
        old.put("recentFolders", "C:\\work\\app");
        old.put("editorCommand", "code -g {file}:{line}");

        Preferences now = Settings.open(root, "new", "old");

        assertEquals("C:\\work\\app", now.get("recentFolders", null));
        assertEquals("code -g {file}:{line}", now.get("editorCommand", null));
    }

    @Test
    void keepsNewNodeWhenItExists() {
        root.node("old").put("recentFolders", "C:\\old");
        root.node("new").put("editorCommand", "notepad");

        Preferences now = Settings.open(root, "new", "old");

        assertNull(now.get("recentFolders", null));
        assertEquals("notepad", now.get("editorCommand", null));
    }
}
