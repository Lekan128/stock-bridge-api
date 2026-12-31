package com.procurepal_services.stock_bridge_api.expense;

import com.procurepal_services.stock_bridge_api.security.AuthenticatedUserPrincipal;
import com.procurepal_services.stock_bridge_api.settlement.PayoutCadence;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Expenses and the profit after them (V126). VIEW_ANALYTICS sees everyone's and the profit; RECORD_EXPENSES adds and
 * changes them, and without VIEW_ANALYTICS sees only the ones they added.
 */
@RestController
@RequestMapping("/api/expenses")
@RequiredArgsConstructor
public class ExpenseController {

    private final ExpenseService expenseService;
    private final ExpenseExportService expenseExportService;

    public record KindRequest(ExpenseKind kind) {}

    /**
     * @param from with {@code to}, the moments sales are read over; {@code firstDay} and {@code lastDay} are the same days
     *     by the reader's calendar, both included. Without the days, they are worked out in Lagos time.
     */
    @GetMapping
    @PreAuthorize("hasAnyAuthority('RECORD_EXPENSES', 'VIEW_ANALYTICS')")
    public ExpenseReport report(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate firstDay,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate lastDay,
            @RequestParam(required = false) UUID branchId,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal, Authentication who) {
        return expenseService.report(principal.getClientId(), principal.getUserId(), seesProfit(who),
                days(from, to, firstDay, lastDay), branchId);
    }

    @GetMapping("/export")
    @PreAuthorize("hasAnyAuthority('RECORD_EXPENSES', 'VIEW_ANALYTICS')")
    public ResponseEntity<byte[]> export(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate firstDay,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate lastDay,
            @RequestParam(required = false) UUID branchId,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal, Authentication who) {
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"expenses.xlsx\"")
                .body(expenseExportService.export(principal.getClientId(),
                        report(from, to, firstDay, lastDay, branchId, principal, who)));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('RECORD_EXPENSES')")
    public void add(@RequestBody ExpenseService.Entry entry, @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        expenseService.add(principal.getClientId(), principal.getUserId(), entry);
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('RECORD_EXPENSES')")
    public void change(@PathVariable UUID id, @RequestBody ExpenseService.Entry entry,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal, Authentication who) {
        expenseService.change(principal.getClientId(), principal.getUserId(), seesProfit(who), id, entry);
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('RECORD_EXPENSES')")
    public void remove(@PathVariable UUID id, @AuthenticationPrincipal AuthenticatedUserPrincipal principal, Authentication who) {
        expenseService.remove(principal.getClientId(), principal.getUserId(), seesProfit(who), id);
    }

    /** This month's of an expense that repeats every month. */
    @PostMapping("/{id}/again")
    @PreAuthorize("hasAuthority('RECORD_EXPENSES')")
    public void addAgain(@PathVariable UUID id, @AuthenticationPrincipal AuthenticatedUserPrincipal principal, Authentication who) {
        expenseService.addAgain(principal.getClientId(), principal.getUserId(), seesProfit(who), id);
    }

    @PostMapping("/{id}/stop")
    @PreAuthorize("hasAuthority('RECORD_EXPENSES')")
    public void stopRepeating(@PathVariable UUID id, @AuthenticationPrincipal AuthenticatedUserPrincipal principal, Authentication who) {
        expenseService.stopRepeating(principal.getClientId(), principal.getUserId(), seesProfit(who), id);
    }

    /** What a cost taken out of a drawer was for: only for someone who sees those. */
    @PutMapping("/till/{id}")
    @PreAuthorize("hasAuthority('RECORD_EXPENSES') and hasAuthority('VIEW_ANALYTICS')")
    public void sayWhatFor(@PathVariable UUID id, @RequestBody KindRequest request,
            @AuthenticationPrincipal AuthenticatedUserPrincipal principal) {
        expenseService.sayWhatFor(principal.getClientId(), principal.getUserId(), id, request.kind());
    }

    private static boolean seesProfit(Authentication who) {
        return who.getAuthorities().stream().anyMatch(authority -> "VIEW_ANALYTICS".equals(authority.getAuthority()));
    }

    private static ExpenseService.Days days(OffsetDateTime from, OffsetDateTime to, LocalDate firstDay, LocalDate lastDay) {
        if (!from.isBefore(to)) {
            throw new IllegalArgumentException("from must be before to");
        }
        LocalDate first = firstDay != null ? firstDay : from.atZoneSameInstant(PayoutCadence.ZONE).toLocalDate();
        LocalDate last = lastDay != null ? lastDay : to.minusNanos(1).atZoneSameInstant(PayoutCadence.ZONE).toLocalDate();
        if (last.isBefore(first)) {
            throw new IllegalArgumentException("from must be before to");
        }
        return new ExpenseService.Days(from, to, first, last);
    }
}
