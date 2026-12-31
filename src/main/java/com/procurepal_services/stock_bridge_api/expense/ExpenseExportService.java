package com.procurepal_services.stock_bridge_api.expense;

import com.procurepal_services.stock_bridge_api.currency.CompanyCurrency;
import com.procurepal_services.stock_bridge_api.currency.Currencies;
import com.procurepal_services.stock_bridge_api.imports.io.WorkbookBuilder;
import java.math.BigDecimal;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;
import org.springframework.stereotype.Service;

/** The Expenses page as a spreadsheet: the same rows and the same working, so the file and the page never disagree. */
@Service
@RequiredArgsConstructor
public class ExpenseExportService {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy");

    private final CompanyCurrency companyCurrency;

    public byte[] export(UUID clientId, ExpenseReport report) {
        String currency = companyCurrency.of(clientId);
        List<String> headers = List.of("Paid on", "What for", "Note", "Branch", "Added by",
                Currencies.heading("Paid", currency), Currencies.heading("Counted in these days", currency));
        Map<String, Integer> widths = new LinkedHashMap<>();
        headers.forEach(header -> widths.put(header, header.equals("Note") ? 40 : 20));
        try (WorkbookBuilder builder = new WorkbookBuilder("Expenses")) {
            builder.writeHeaderRow(headers, widths, Map.of());
            CellStyle money = builder.moneyStyle();
            int at = 1;
            for (ExpenseReport.Item item : report.items()) {
                Row row = builder.sheet().createRow(at++);
                row.createCell(0).setCellValue(DAY.format(item.paidOn()));
                row.createCell(1).setCellValue(item.label());
                row.createCell(2).setCellValue(item.note() == null ? "" : item.note());
                row.createCell(3).setCellValue(item.branchName() == null ? "Whole company" : item.branchName());
                row.createCell(4).setCellValue(item.addedBy() == null ? "" : item.addedBy());
                amount(row, 5, item.amount(), money);
                amount(row, 6, item.counted(), money);
            }
            line(builder, at++, "Expenses", report.total(), money);
            ExpenseReport.Profit profit = report.profit();
            if (profit != null) {
                at++;
                line(builder, at++, "Sales", profit.sales(), money);
                line(builder, at++, "What those goods cost you", profit.cost().negate(), money);
                line(builder, at++, "Stock used or written off", profit.stockUsed().negate(), money);
                line(builder, at++, "Expenses", profit.expenses().negate(), money);
                line(builder, at++, "Profit", profit.profit(), money);
                if (profit.unpricedSales() + profit.noCostSales() > 0) {
                    builder.sheet().createRow(at++).createCell(0).setCellValue(
                            "Leaves out %d sale line(s): %d with no price and %d with no cost."
                                    .formatted(profit.unpricedSales() + profit.noCostSales(), profit.unpricedSales(), profit.noCostSales()));
                }
            }
            if (report.truncated()) {
                builder.sheet().createRow(at).createCell(0).setCellValue(
                        "Only the latest %d expenses are listed; the total covers them all.".formatted(report.items().size()));
            }
            return builder.toBytes();
        }
    }

    private static void line(WorkbookBuilder builder, int at, String label, BigDecimal value, CellStyle money) {
        Row row = builder.sheet().createRow(at);
        row.createCell(0).setCellValue(label);
        amount(row, 6, value, money);
    }

    private static void amount(Row row, int column, BigDecimal value, CellStyle money) {
        var cell = row.createCell(column);
        cell.setCellValue(value.doubleValue());
        cell.setCellStyle(money);
    }
}
