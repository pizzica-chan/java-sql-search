package javasqlsearch.javasrc;

import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ParserConfiguration.LanguageLevel;
import com.github.javaparser.Processor;
import com.github.javaparser.Provider;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.validator.postprocessors.Java10PostProcessor;

/**
 * JavaParser が構文木を作ったあとの、書き方の検査（修飾子の重複、予約語の使い方など）を省く。検査は構文木を何度もたどり、
 * 大きなプロジェクトでは読み込みの時間の約 3 割を占めていた。コンパイルの通るソースを読むので検査は要らず、
 * 検査に掛かったファイルを読めないものとして落とすこともなくなる。
 *
 * <p>検査するかは、構文木を作ったあとの言語レベルで決まる。構文は LEVEL で読み、検査の前に RAW へ変える
 */
final class WithoutValidation extends Processor {

    static final LanguageLevel LEVEL = LanguageLevel.BLEEDING_EDGE;

    private final ParserConfiguration config;

    private WithoutValidation(ParserConfiguration config) {
        this.config = config;
    }

    static ParserConfiguration configure(ParserConfiguration config) {
        // ほかの後処理より先に動くように、はじめに入れる
        config.getProcessors().add(0, () -> new WithoutValidation(config));
        return config.setLanguageLevel(LEVEL);
    }

    @Override
    public Provider preProcess(Provider innerProvider) {
        config.setLanguageLevel(LEVEL);
        return innerProvider;
    }

    @Override
    public void postProcess(ParseResult<? extends Node> result, ParserConfiguration configuration) {
        // var を型の名前ではなく VarType にする処理は、検査と一緒に省かれるので、ここで動かす
        new Java10PostProcessor().postProcess(result, configuration);
        config.setLanguageLevel(LanguageLevel.RAW);
    }
}
