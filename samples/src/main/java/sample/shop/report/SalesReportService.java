package sample.shop.report;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import sample.shop.mapper.SalesReportMapper;

@Service
public class SalesReportService {

    private static final String DEFAULT_SORT = "total";

    private final SalesReportMapper salesReportMapper;

    public SalesReportService(SalesReportMapper salesReportMapper) {
        this.salesReportMapper = salesReportMapper;
    }

    public List<Map<String, Object>> current(LocalDate from, boolean ascending) {
        return salesReportMapper.summary(SalesTables.CURRENT, from, DEFAULT_SORT, ascending ? "ASC" : "DESC");
    }

    public List<Map<String, Object>> archived(LocalDate from) {
        return salesReportMapper.summary(SalesTables.ARCHIVE, from, "product_id", "ASC");
    }

    /** 並べ替えの列は画面から受け取る */
    public List<Map<String, Object>> custom(String table, LocalDate from, String sortColumn) {
        return salesReportMapper.summary(table, from, sortColumn, "DESC");
    }

    public long count(String table) {
        return salesReportMapper.countRows(table);
    }

    private long oldCount() {
        return salesReportMapper.countRows(SalesTables.ARCHIVE);
    }
}
