package sample.shop.service;

import java.util.LinkedHashMap;
import java.util.Map;

/** レポートの親クラス。export() は子クラスの count() を呼ぶ */
public abstract class AbstractReportService {

    public Map<String, Object> export() {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("name", name());
        report.put("count", count());
        return report;
    }

    protected abstract String name();

    protected abstract int count();
}
