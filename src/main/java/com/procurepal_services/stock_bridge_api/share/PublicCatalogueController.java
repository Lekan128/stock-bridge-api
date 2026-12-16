package com.procurepal_services.stock_bridge_api.share;

import com.procurepal_services.stock_bridge_api.auth.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * A customer opening a catalogue link, procurepaddy.com/s/&lt;name&gt; (GADGET_SELLERS_PLAN.md §9). No account by design:
 * the name finds one branch's link, and ShareService names the company in every query (the tenant filter is off on
 * public paths). Limited per address; answers 404 to a name that isn't working.
 */
@RestController
@RequestMapping("/api/public/catalogue")
@RequiredArgsConstructor
public class PublicCatalogueController {

    private static final int LIMIT_PER_MINUTE = 60;
    private static final Duration WINDOW = Duration.ofMinutes(1);

    private final ShareService shareService;
    private final SharedLinkService sharedLinkService;
    private final Map<String, Deque<Instant>> recent = new ConcurrentHashMap<>();

    @GetMapping("/{name}")
    public ResponseEntity<ShareService.PublicCatalogue> open(@PathVariable String name,
            @RequestParam(defaultValue = "0") int page, @RequestParam(required = false) String q, HttpServletRequest request) {
        limit(request.getRemoteAddr());
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header("X-Robots-Tag", "noindex")
                .body(shareService.open(name, page, q));
    }

    /** A link to picked products: found by its code alone, so renaming the catalogue doesn't break it. */
    @GetMapping("/{name}/{code}")
    public ResponseEntity<SharedLinkService.PublicLink> picked(@PathVariable String name, @PathVariable String code,
            HttpServletRequest request) {
        limit(request.getRemoteAddr());
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header("X-Robots-Tag", "noindex")
                .body(sharedLinkService.open(code));
    }

    @ExceptionHandler(ShareException.class)
    public ResponseEntity<ApiError> handle(ShareException exception) {
        return ResponseEntity.status(exception.status()).body(new ApiError(exception.getMessage()));
    }

    private void limit(String callerAddress) {
        String key = callerAddress == null ? "unknown" : callerAddress;
        Instant now = Instant.now();
        Instant cutoff = now.minus(WINDOW);
        if (recent.size() > 10_000) {
            recent.clear();
        }
        Deque<Instant> history = recent.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        synchronized (history) {
            while (!history.isEmpty() && !history.peekFirst().isAfter(cutoff)) {
                history.pollFirst();
            }
            if (history.size() >= LIMIT_PER_MINUTE) {
                throw new ShareException(HttpStatus.TOO_MANY_REQUESTS, "Too many tries. Wait a minute, then try again.");
            }
            history.addLast(now);
        }
    }
}
