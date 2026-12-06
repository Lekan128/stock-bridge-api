package com.procurepal_services.stock_bridge_api.demo.visitor;

import com.procurepal_services.stock_bridge_api.demo.DemoResetService;
import com.procurepal_services.stock_bridge_api.storage.S3ImageService;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes a visitor demo and everything it made (owner, 2026-12-03: "make sure demo deletes itself even if it is
 * creating something temporary for it"): its sign-ins, every row of the company, the company, and the pictures the
 * visitor uploaded to S3 under {@code demo/visitors/<id>/}.
 *
 * <p>Only ever a visitor demo: every statement that removes the company names {@code is_visitor_demo}, so a wrong id
 * can never reach a real customer or the shared demo. Safe to repeat: if it stops halfway, the next sweep finishes it.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VisitorDemoRemover {

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final DemoResetService demoResetService;
    private final S3ImageService s3ImageService;

    /** Deletes it; false when the id isn't a visitor demo (nothing is touched then). */
    public boolean delete(UUID clientId) {
        MapSqlParameterSource params = new MapSqlParameterSource("clientId", clientId);
        Boolean exists = transactions.execute(tx -> {
            Boolean visitor = jdbc.query("SELECT is_visitor_demo FROM clients WHERE id = :clientId", params,
                    (rs, n) -> rs.getBoolean(1)).stream().findFirst().orElse(null);
            if (visitor == null) {
                return Boolean.FALSE;
            }
            if (!visitor) {
                log.error("Refused to delete company {} as a visitor demo: it isn't one", clientId);
                return null;
            }
            // Sign-ins first: refresh_tokens names users without a foreign key, so nothing else removes them.
            jdbc.update("""
                    DELETE FROM refresh_tokens WHERE subject_type = 'USER'
                      AND subject_id IN (SELECT id FROM users WHERE client_id = :clientId)
                    """, params);
            // The rows that must go in order (the same list SuperAdmin's reset uses, kept complete by its test)...
            demoResetService.wipe(clientId);
            // ...product history has a client_id but no foreign key to the company...
            jdbc.update("DELETE FROM product_changes WHERE client_id = :clientId", params);
            // ...and the rest goes with the company: every other company table cascades from clients.
            jdbc.update("DELETE FROM clients WHERE id = :clientId AND is_visitor_demo", params);
            return Boolean.TRUE;
        });
        if (exists == null) {
            return false;
        }
        // After the rows, so a failed delete leaves no demo pointing at missing pictures. If S3 refuses, the hourly
        // folder sweep tries again: the company is gone, so its folder counts as a leftover.
        s3ImageService.deleteVisitorFolder(clientId);
        if (Boolean.TRUE.equals(exists)) {
            log.info("Visitor demo {} deleted", clientId);
        }
        return true;
    }
}
