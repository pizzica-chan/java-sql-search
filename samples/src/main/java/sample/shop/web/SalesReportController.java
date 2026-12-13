package sample.shop.web;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import sample.shop.report.SalesReportService;
import sample.shop.report.SalesTables;

@RestController
@RequestMapping("/reports/sales")
public class SalesReportController {

    private final SalesReportService salesReportService;

    public SalesReportController(SalesReportService salesReportService) {
        this.salesReportService = salesReportService;
    }

    @GetMapping("/archive")
    public List<Map<String, Object>> archive(@RequestParam String sort) {
        return salesReportService.custom(SalesTables.ARCHIVE, LocalDate.now().minusYears(1), sort);
    }

    @GetMapping("/count")
    public long count() {
        return salesReportService.count(SalesTables.CURRENT);
    }
}
