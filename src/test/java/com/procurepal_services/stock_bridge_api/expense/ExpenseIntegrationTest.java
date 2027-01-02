package com.procurepal_services.stock_bridge_api.expense;

import static org.assertj.core.api.Assertions.assertThat;

import com.procurepal_services.stock_bridge_api.settlement.PayoutCadence;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

/** Expenses and the profit after them (V126), against figures worked by hand. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("local")
@SuppressWarnings({"unchecked", "rawtypes"})
class ExpenseIntegrationTest {

    private static final String PASSWORD = "correct-horse-battery-staple";
    private static final LocalDate TODAY = LocalDate.now(PayoutCadence.ZONE);

    @Autowired
    private TestRestTemplate rest;

    private record Person(String token, String slug) {}

    @Test
    void profitIsSalesLessTheirCostLessStockUsedLessExpenses() {
        Person owner = shop(true);
        UUID rice = product(owner, "Rice", "200");
        stockIn(owner, rice, 20, "100");
        stockOut(owner, rice, 5, "SALE", "200");
        stockOut(owner, rice, 1, "USED", null);
        stockOut(owner, rice, 2, "RETURNED_TO_SUPPLIER", null);
        add(owner, "150", "TRANSPORT", "ONCE", TODAY, null);

        Map profit = (Map) report(owner, TODAY, TODAY).get("profit");
        assertMoney(profit.get("sales"), "1000");
        assertMoney(profit.get("cost"), "500");
        // One used at 100; the two sent back to the supplier aren't a cost.
        assertMoney(profit.get("stockUsed"), "100");
        assertMoney(profit.get("expenses"), "150");
        assertMoney(profit.get("profit"), "250");
        assertMoney(profit.get("margin"), "0.25");
        assertThat(profit.get("roughCost")).isEqualTo(false);
    }

    @Test
    void aCountThatFindsMoreIsNotProfitButMakesUpForOneThatFoundLess() {
        Person owner = shop(true);
        UUID rice = product(owner, "Rice", "200");
        stockIn(owner, rice, 10, "100");
        count(owner, rice, 14);
        assertMoney(((Map) report(owner, TODAY, TODAY).get("profit")).get("stockUsed"), "0");
        count(owner, rice, 7);
        // Up four, then down seven: three short in all.
        assertMoney(((Map) report(owner, TODAY, TODAY).get("profit")).get("stockUsed"), "300");
    }

    @Test
    void aYearsRentIsSharedAndACostFromTheTillIsAlreadyAnExpense() {
        Person owner = shop(true);
        LocalDate first = TODAY.withDayOfMonth(1);
        LocalDate last = first.plusMonths(1).minusDays(1);
        add(owner, "1200000", "RENT", "YEAR", TODAY, null);
        String branch = branchOf(owner);
        put(owner, "/api/company/selling/counts-cash", Map.of("on", true));
        Map drawer = call(owner, HttpMethod.POST, "/api/cash-days", Map.of("branchId", branch, "floatAmount", 5000), Map.class).getBody();
        for (Map out : List.of(Map.of("amount", 800, "kind", "COST", "note", "Diesel"), Map.of("amount", 900, "kind", "BANK"))) {
            assertThat(call(owner, HttpMethod.POST, "/api/cash-days/" + drawer.get("id") + "/money-out", out, String.class)
                    .getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        Map report = report(owner, first, last);
        // Money to the bank isn't spent.
        assertMoney(report.get("total"), "100800");
        Map till = items(report).stream().filter(item -> Boolean.TRUE.equals(item.get("fromTill"))).findFirst().orElseThrow();
        assertThat(till).containsEntry("kind", "OTHER").containsEntry("note", "Diesel");
        put(owner, "/api/expenses/till/" + till.get("id"), Map.of("kind", "POWER"));
        assertThat(items(report(owner, first, last))).anyMatch(item -> "POWER".equals(item.get("kind")));
        // The next eleven months carry the rent too, with nothing typed.
        assertMoney(report(owner, first.plusMonths(3), first.plusMonths(4).minusDays(1)).get("total"), "100000");
    }

    @Test
    void aMonthlyExpenseIsAskedForAgainAndAddedOnce() {
        Person owner = shop(true);
        add(owner, "5000", "INTERNET", "MONTHLY", TODAY.withDayOfMonth(1).minusDays(3), "Router");
        List<Map> due = (List<Map>) report(owner, TODAY, TODAY).get("due");
        assertThat(due).hasSize(1);
        String id = (String) due.get(0).get("id");
        for (int tap = 0; tap < 2; tap++) {
            assertThat(call(owner, HttpMethod.POST, "/api/expenses/" + id + "/again", null, String.class).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
        }
        Map report = report(owner, TODAY, TODAY);
        assertMoney(report.get("total"), "5000");
        assertThat((List) report.get("due")).isEmpty();
    }

    @Test
    void oneNoLongerPaidIsNotAskedForAndOneTakenOffCountsNowhere() {
        Person owner = shop(true);
        LocalDate lastMonth = TODAY.withDayOfMonth(1).minusDays(3);
        add(owner, "5000", "INTERNET", "MONTHLY", lastMonth, null);
        String id = (String) ((List<Map>) report(owner, TODAY, TODAY).get("due")).get(0).get("id");
        call(owner, HttpMethod.POST, "/api/expenses/" + id + "/stop", null, String.class);
        assertThat((List) report(owner, TODAY, TODAY).get("due")).isEmpty();
        assertMoney(report(owner, lastMonth, lastMonth).get("total"), "5000");
        call(owner, HttpMethod.DELETE, "/api/expenses/" + id, null, String.class);
        assertMoney(report(owner, lastMonth, lastMonth).get("total"), "0");
    }

    @Test
    void aSaveSentTwiceIsOneExpenseAndNonsenseIsRefused() {
        Person owner = shop(true);
        Map<String, Object> entry = entry("700", "REPAIRS", "ONCE", TODAY, null);
        entry.put("id", UUID.randomUUID().toString());
        call(owner, HttpMethod.POST, "/api/expenses", entry, String.class);
        call(owner, HttpMethod.POST, "/api/expenses", entry, String.class);
        assertMoney(report(owner, TODAY, TODAY).get("total"), "700");

        assertThat(call(owner, HttpMethod.POST, "/api/expenses", entry("0", "REPAIRS", "ONCE", TODAY, null), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(call(owner, HttpMethod.POST, "/api/expenses", entry("5", "OTHER", "ONCE", TODAY, null), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(call(owner, HttpMethod.POST, "/api/expenses", entry("5", "RENT", "ONCE", TODAY.plusDays(5), null), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void someoneWithoutProfitSeesOnlyWhatTheyAddedAndAnotherCompanySeesNothing() {
        Person owner = shop(true);
        add(owner, "620000", "SALARIES", "ONCE", TODAY, null);
        Person clerk = staff(owner, "RECORD_EXPENSES", "VIEW_PRODUCTS");
        add(clerk, "300", "TRANSPORT", "ONCE", TODAY, null);

        Map theirs = report(clerk, TODAY, TODAY);
        assertThat(theirs).doesNotContainKey("profit");
        assertMoney(theirs.get("total"), "300");
        String salaries = (String) items(report(owner, TODAY, TODAY)).stream()
                .filter(item -> "SALARIES".equals(item.get("kind"))).findFirst().orElseThrow().get("id");
        for (Person stranger : List.of(clerk, shop(true))) {
            assertThat(call(stranger, HttpMethod.DELETE, "/api/expenses/" + salaries, null, String.class).getStatusCode())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        }
        assertMoney(report(owner, TODAY, TODAY).get("total"), "620300");

        Person cashier = staff(owner, "STOCK_OUT", "VIEW_PRODUCTS");
        assertThat(call(cashier, HttpMethod.GET, path(TODAY, TODAY), null, String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void atOneBranchTheWholeCompanysAreSaidApart() {
        Person owner = shop(true);
        String main = branchOf(owner);
        ResponseEntity<String> added = call(owner, HttpMethod.POST, "/api/branches", Map.of("name", "Yaba"), String.class);
        assertThat(added.getStatusCode().is2xxSuccessful()).as(added.getBody()).isTrue();
        Map<String, Object> atMain = entry("400", "REPAIRS", "ONCE", TODAY, null);
        atMain.put("branchId", main);
        Map<String, Object> whole = entry("9000", "SALARIES", "ONCE", TODAY, null);
        whole.put("wholeCompany", true);
        for (Map body : List.of(atMain, whole)) {
            ResponseEntity<String> saved = call(owner, HttpMethod.POST, "/api/expenses", body, String.class);
            assertThat(saved.getStatusCode()).as(saved.getBody()).isEqualTo(HttpStatus.OK);
        }
        assertMoney(report(owner, TODAY, TODAY).get("total"), "9400");
        Map here = call(owner, HttpMethod.GET, path(TODAY, TODAY) + "&branchId=" + main, null, Map.class).getBody();
        assertMoney(here.get("total"), "400");
        assertMoney(here.get("wholeCompanyLeftOut"), "9000");
    }

    @Test
    void aCompanyThatRecordsNoSalesHasExpensesAndNoProfitAndTheFileOpens() throws Exception {
        Person owner = shop(false);
        add(owner, "2500", "POWER", "ONCE", TODAY, "Diesel");
        Map report = report(owner, TODAY, TODAY);
        assertThat(report).doesNotContainKey("profit");
        assertMoney(report.get("total"), "2500");
        byte[] file = call(owner, HttpMethod.GET, path(TODAY, TODAY).replace("/expenses?", "/expenses/export?"), null, byte[].class).getBody();
        try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(file))) {
            assertThat(book.getSheet("Expenses").getRow(1).getCell(5).getNumericCellValue()).isEqualTo(2500.0);
        }
    }

    @Test
    void theLastSixMonthsAddUpTheSameWayAndThisMonthsIsThisMonthsTotal() {
        Person owner = shop(true);
        LocalDate first = TODAY.withDayOfMonth(1);
        add(owner, "1200000", "RENT", "YEAR", first.minusMonths(2), null);
        add(owner, "5000", "POWER", "ONCE", first.minusDays(1), null);
        add(owner, "700", "TRANSPORT", "ONCE", TODAY, null);
        Person clerk = staff(owner, "RECORD_EXPENSES", "VIEW_PRODUCTS");
        add(clerk, "300", "TRANSPORT", "ONCE", TODAY, null);

        Map report = report(owner, first, TODAY);
        List<Map> months = (List<Map>) report.get("months");
        assertThat(months).hasSize(6);
        assertThat(months.get(5).get("month")).isEqualTo(java.time.YearMonth.from(TODAY).toString());
        assertMoney(months.get(5).get("amount"), String.valueOf(report.get("total")));
        assertMoney(months.get(4).get("amount"), "105000");
        assertMoney(months.get(3).get("amount"), "100000");
        assertMoney(months.get(2).get("amount"), "0");
        // Someone who doesn't see profit: only the ones they added, here too.
        List<Map> theirs = (List<Map>) report(clerk, first, TODAY).get("months");
        assertMoney(theirs.get(5).get("amount"), "300");
        assertMoney(theirs.get(4).get("amount"), "0");
    }

    @Test
    void aCompanyThatRecordsNoSalesSeesWhatCameInAndWhatWasUsedAtCost() {
        Person owner = shop(false);
        UUID gloves = product(owner, "Gloves", "0");
        UUID soap = product(owner, "Soap", "0");
        stockIn(owner, gloves, 20, "100");
        stockIn(owner, soap, 10, "50");
        stockOut(owner, gloves, 6, "USED", null);
        stockOut(owner, soap, 2, "DAMAGED", null);
        stockOut(owner, soap, 3, "RETURNED_TO_SUPPLIER", null);

        String path = path(TODAY, TODAY).replace("/api/expenses", "/api/analytics/stock-use");
        Map report = call(owner, HttpMethod.GET, path, null, Map.class).getBody();
        assertMoney(report.get("cameIn"), "2500");
        assertMoney(report.get("used"), "700");
        List<Map> most = (List<Map>) report.get("mostUsed");
        assertThat(most).extracting(row -> row.get("name")).containsExactly("Gloves", "Soap");
        assertMoney(most.get(0).get("cost"), "600");
        assertThat((List) report.get("days")).hasSize(1);

        // Money is only for those who see the company's figures.
        Person storekeeper = staff(owner, "STOCK_IN", "STOCK_OUT", "VIEW_PRODUCTS", "MANAGE_INVENTORY", "RECORD_EXPENSES");
        assertThat(call(storekeeper, HttpMethod.GET, path, null, String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(call(storekeeper, HttpMethod.GET, "/api/analytics/sales?groupBy=hour", null, String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        Map stranger = call(shop(false), HttpMethod.GET, path, null, Map.class).getBody();
        assertMoney(stranger.get("used"), "0");
    }

    @Test
    void salesByTheHourAddUpToTheDay() {
        Person owner = shop(true);
        UUID rice = product(owner, "Rice", "200");
        stockIn(owner, rice, 20, "100");
        stockOut(owner, rice, 5, "SALE", "200");
        Map hours = call(owner, HttpMethod.GET, "/api/analytics/sales?groupBy=hour", null, Map.class).getBody();
        List<Map> rows = (List<Map>) hours.get("rows");
        assertThat(rows).hasSize(1);
        assertThat((String) rows.get(0).get("key")).matches(TODAY + "T\\d{2}");
        assertMoney(((Map) rows.get(0).get("totals")).get("salesAmount"), "1000");
    }

    @Test
    void theOwnerChoosesTheReceiptPaper() {
        Person owner = shop(true);
        assertThat(call(owner, HttpMethod.GET, "/api/company/selling", null, Map.class).getBody()).containsEntry("receiptSize", "ROLL_80");
        put(owner, "/api/company/selling/receipt-size", Map.of("size", "ROLL_58"));
        assertThat(call(owner, HttpMethod.GET, "/api/company/selling", null, Map.class).getBody()).containsEntry("receiptSize", "ROLL_58");
        assertThat(call(owner, HttpMethod.PUT, "/api/company/selling/receipt-size", Map.of("size", "A3"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        Person cashier = staff(owner, "STOCK_OUT", "VIEW_PRODUCTS");
        assertThat(call(cashier, HttpMethod.PUT, "/api/company/selling/receipt-size", Map.of("size", "A4"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ---------------------------------------------------------------- helpers

    private Person shop(boolean sells) {
        String unique = UUID.randomUUID().toString().substring(0, 8);
        Map body = rest.postForObject("/api/clients/signup", Map.of("name", "Expense Shop " + unique, "adminEmail",
                "owner-" + unique + "@example.com", "password", PASSWORD, "confirmPassword", PASSWORD), Map.class);
        Person owner = person(body);
        if (sells) {
            put(owner, "/api/company/selling", Map.of("sellsStock", true));
        }
        return owner;
    }

    private Person person(Map login) {
        return new Person((String) ((Map) login.get("tokens")).get("accessToken"), (String) ((Map) login.get("user")).get("clientIdentifier"));
    }

    private Person staff(Person owner, String... permissions) {
        String unique = UUID.randomUUID().toString().substring(0, 8);
        Map role = call(owner, HttpMethod.POST, "/api/roles", Map.of("name", "Role " + unique, "permissionCodes", List.of(permissions)), Map.class).getBody();
        ok(call(owner, HttpMethod.POST, "/api/users", Map.of("username", "staff-" + unique, "password", PASSWORD, "roleId", role.get("id")),
                String.class));
        return person(rest.postForObject("/api/auth/login", Map.of("clientIdentifier", owner.slug(), "username", "staff-" + unique,
                "password", PASSWORD), Map.class));
    }

    private UUID product(Person who, String name, String price) {
        HttpHeaders json = new HttpHeaders();
        json.setContentType(MediaType.APPLICATION_JSON);
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("product", new HttpEntity<>(Map.of("name", name, "sku", name + "-" + UUID.randomUUID().toString().substring(0, 8),
                "unitPrice", new BigDecimal(price), "unitOfMeasure", "PIECE"), json));
        HttpHeaders headers = auth(who);
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        return UUID.fromString((String) rest.exchange("/api/products", HttpMethod.POST, new HttpEntity<>(form, headers), Map.class)
                .getBody().get("id"));
    }

    private void stockIn(Person who, UUID product, int quantity, String price) {
        ok(call(who, HttpMethod.POST, "/api/products/" + product + "/stock/stock-in",
                Map.of("quantity", quantity, "unitPrice", new BigDecimal(price)), String.class));
    }

    private void stockOut(Person who, UUID product, int quantity, String reason, String price) {
        Map<String, Object> body = new HashMap<>(Map.of("quantity", quantity, "reason", reason));
        if (price != null) body.put("unitPrice", new BigDecimal(price));
        ok(call(who, HttpMethod.POST, "/api/products/" + product + "/stock/stock-out", body, String.class));
    }

    private void count(Person who, UUID product, int counted) {
        ok(call(who, HttpMethod.POST, "/api/products/" + product + "/stock/count",
                Map.of("countedQuantity", counted), String.class));
    }

    private static Map<String, Object> entry(String amount, String kind, String covers, LocalDate paidOn, String note) {
        Map<String, Object> body = new HashMap<>(Map.of("amount", new BigDecimal(amount), "kind", kind, "covers", covers,
                "paidOn", paidOn.toString()));
        if (note != null) body.put("note", note);
        return body;
    }

    private void add(Person who, String amount, String kind, String covers, LocalDate paidOn, String note) {
        ok(call(who, HttpMethod.POST, "/api/expenses", entry(amount, kind, covers, paidOn, note), String.class));
    }

    private static String path(LocalDate first, LocalDate last) {
        OffsetDateTime from = first.atStartOfDay(PayoutCadence.ZONE).toOffsetDateTime();
        OffsetDateTime to = last.plusDays(1).atStartOfDay(PayoutCadence.ZONE).toOffsetDateTime();
        return "/api/expenses?from=" + from.toInstant() + "&to=" + to.toInstant() + "&firstDay=" + first + "&lastDay=" + last;
    }

    private Map report(Person who, LocalDate first, LocalDate last) {
        return call(who, HttpMethod.GET, path(first, last), null, Map.class).getBody();
    }

    private static List<Map> items(Map report) {
        return (List<Map>) report.get("items");
    }

    private String branchOf(Person who) {
        Map body = call(who, HttpMethod.GET, "/api/branches", null, Map.class).getBody();
        return (String) ((List<Map>) body.get("branches")).get(0).get("id");
    }

    private void put(Person who, String path, Map body) {
        ok(call(who, HttpMethod.PUT, path, body, String.class));
    }

    private static void ok(ResponseEntity<String> response) {
        assertThat(response.getStatusCode().is2xxSuccessful()).as(response.getStatusCode() + " " + response.getBody()).isTrue();
    }

    private <T> ResponseEntity<T> call(Person who, HttpMethod method, String path, Object body, Class<T> type) {
        return rest.exchange(path, method, new HttpEntity<>(body, auth(who)), type);
    }

    private static HttpHeaders auth(Person who) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(who.token());
        return headers;
    }

    private static void assertMoney(Object actual, String expected) {
        assertThat(new BigDecimal(String.valueOf(actual))).isEqualByComparingTo(expected);
    }
}
