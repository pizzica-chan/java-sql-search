package javasqlsearch.model;

import java.util.Map;

/**
 * Spring の XML の設定ファイルで登録した Bean。
 *
 * @param name         Bean の名前（id か name の最初の名前。どちらも無ければ「クラスの名前#0」）
 * @param className    class 属性に書いたクラス（パッケージ付きの名前）
 * @param propertyRefs property 要素の名前から、ref で入れる Bean の名前
 * @param propertyValues property 要素の名前から、value で入れる文字列
 * @param constructorValues constructor-arg 要素の name か、「#位置」（0 から）か、「String#0」（type に書いた型の引数の
 *                          何番目か）から、value で入れる文字列
 */
public record XmlBean(String name, String className, Map<String, String> propertyRefs,
                      Map<String, String> propertyValues, Map<String, String> constructorValues) {
}
