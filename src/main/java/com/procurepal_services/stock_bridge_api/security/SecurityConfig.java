package com.procurepal_services.stock_bridge_api.security;

import com.procurepal_services.stock_bridge_api.config.CorsProperties;
import com.procurepal_services.stock_bridge_api.tenant.TenantResolutionFilter;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.http.MediaType;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * Stateless JWT-based API security. Two filters are wired into the chain in
 * addition to Spring Security's own:
 * - JwtAuthenticationFilter, before UsernamePasswordAuthenticationFilter,
 *   which authenticates the request from the Authorization header.
 * - TenantResolutionFilter, after it, which reads the principal that filter
 *   set and resolves TenantContext/the Hibernate tenant filter from it.
 *
 * @EnableMethodSecurity turns on @PreAuthorize; permission-code claims are
 * exposed as authorities by JwtAuthenticationFilter, so e.g.
 * @PreAuthorize("hasAuthority('MANAGE_USERS')") works directly against them.
 * No endpoints use it yet - that starts in the user management step.
 */
@Configuration
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private static final String[] PERMIT_ALL_PATHS = {
        "/api/auth/login",
        "/api/auth/refresh",
        // Self-service password reset: the caller has no working password by
        // definition. Request reveals nothing and is rate-limited; check and complete
        // are protected by the single-use emailed token. See PasswordResetService.
        "/api/auth/password-reset/request",
        "/api/auth/password-reset/check",
        "/api/auth/password-reset/complete",
        "/api/clients/signup",
        // Whether a Business ID is free, as the sign-up form is typed (BusinessIds). Says only taken
        // or free - IDs are not secret, staff type them to log in - and is rate limited per address
        // (BusinessIdCheckLimiter).
        "/api/clients/signup/business-id",
        // The currencies signup offers (V116, SignupCurrencies): codes only, the same for everyone.
        "/api/clients/signup/currencies",
        // The public "apply to sell on ProcurePaddy" form. Unauthenticated by
        // necessity: an applicant has no account and, if we reject them, never
        // will - a login wall in front of it would mean asking businesses to sign
        // up as a buyer in order to ask to be a seller.
        //
        // Same HAZARD as every path in this list: no principal, so TenantContext
        // is empty and the Hibernate tenant filter is DISABLED for the whole
        // request. The handler behind it does not depend on that filter and must
        // not start to - vendor_waitlist_applications is deliberately not
        // tenant-scoped (an applicant has no clients row to be scoped to), so
        // there is nothing for the filter to do. See VendorWaitlistService.
        //
        // It also creates a row and sends two emails, one to a caller-chosen
        // address, which is the abuse shape POST /api/me/email-verification
        // already has. It is rate limited the same way, by the same mechanism -
        // see VendorWaitlistRateLimiter.
        "/api/vendor-waitlist",
        // The Procurepaddy landing page's founding offer: its live numbers, and booking a setup
        // with a business name and a WhatsApp number (LANDING_PAGE_PLAN.md). Public by
        // necessity: the lead comes before any account. Same HAZARD as the rest of this list
        // (no principal, tenant filter disabled); setup_requests is deliberately not tenant-scoped
        // and SetupRequestService uses plain JDBC. Rate limited per address and per number - see
        // SetupRequestRateLimiter.
        "/api/public/founding-offer",
        "/api/public/setup-requests",
        // A supplier opening a purchase order from the link in an email or WhatsApp message. No
        // account by design; the long random token in the path is the access check, and the
        // handler looks up by it alone (tenant filter off, as for the rest of this list) and
        // answers 404 to anything that does not match. Rate limited per address. See
        // PublicPurchaseOrderService.
        "/api/public/purchase-orders/**",
        // A supplier typing their prices into a price request, from the link in the buyer's message
        // (PURCHASE_ORDER_PLAN.md section 11.3). Same model as the order link: the token is the access
        // check, the handler looks up by it alone and can touch only that supplier's reply; limited per
        // address. See PublicPriceRequestController.
        "/api/public/price-requests/**",
        // A customer opening a shop's catalogue link, /s/<name> (GADGET_SELLERS_PLAN.md section 9). No account by design;
        // the name finds one branch's link. Same HAZARD as the rest of this list (no principal, tenant filter off):
        // ShareService names the company in every query. Limited per address. See PublicCatalogueController.
        "/api/public/catalogue/**",
        // Try the demo (TRY_THE_DEMO_PLAN.md): a visitor with no account asks for a demo of their own, and the
        // landing page asks whether to show the button. Same HAZARD as the rest of this list (no principal, tenant
        // filter off); VisitorDemoService names what it reads in every query. A new demo needs a Cloudflare
        // Turnstile check and is limited per address and in all; the browser's random key finds only its own.
        "/api/public/demo",
        "/api/public/demo/start",
        "/api/public/demo/status",
        "/api/superadmin/auth/login",
        "/api/superadmin/auth/refresh",
        "/actuator/health",
        "/actuator/health/**",
        // ProcurePal storefront, browsable before signing in - a wholesale price
        // list is the shop window, not a privilege.
        //
        // HAZARD: these run with NO authenticated principal, so
        // TenantResolutionFilter leaves TenantContext empty and the Hibernate
        // tenant filter (layer 1 of tenant isolation) DISABLED for the whole
        // request. A query that would normally be scoped for free is not scoped at
        // all here. Every handler behind these paths must therefore filter
        // explicitly: on is_marketplace_listed = true AND is_active = true AND
        // approval_status = 'APPROVED', and on client_id being one of the ACTIVE
        // SELLERS (SellerDirectory.activeSellerIds() - the platform owner plus
        // active vendors). Do not add a path here whose handler relies on the
        // tenant filter.
        //
        // The seller pin widened from one id to a set when selling opened up to
        // vendors; it did not go away, and it must not. Every buying company on
        // the platform keeps its private inventory in the same products table, so
        // an unpinned query here publishes all of it.
        "/api/marketplace/catalog/**",
        "/api/marketplace/categories",
        // The seller directory and per-vendor storefront headers. Same hazard, and
        // one specific to them: they read `clients`, which holds every buying
        // company too, so the handler must return active SELLERS only - never a
        // filtered view of the whole tenant list. See SellerNotFoundException.
        "/api/marketplace/sellers/**",
        "/api/marketplace/settings",
        // Same hazard, plus one more: this is called by Monnify, not by a browser,
        // so there is no token to authenticate and CSRF is disabled app-wide. Its
        // only authentication is the provider signature, which the handler MUST
        // verify before acting on the payload.
        "/api/payments/monnify/webhook",
        // ====================================================================
        // Email eligibility (see the email package). All three are registered
        // here ahead of the controllers that will serve them, because three
        // separate pieces of work each needed a line in this array and editing
        // one shared file three ways is how merges go wrong. Until a controller
        // exists a permitted path with no handler simply 404s, which is exactly
        // what an unimplemented route should do and is harmless in the meantime.
        //
        // All three carry the same HAZARD as the storefront paths above: no
        // authenticated principal, so TenantContext is empty and the Hibernate
        // tenant filter is DISABLED for the whole request. Every handler behind
        // them must scope its own queries explicitly and must treat its request
        // body as hostile - the token or signature in the payload is the only
        // authentication any of them will ever have.
        //
        // CSRF: disabled application-wide (see the filter chain below), so none
        // of these needs an exemption and none should add one. That is a
        // deliberate property of a stateless bearer-token API with no cookies -
        // there is no ambient credential for a cross-site POST to borrow - and
        // it is what already lets the Monnify webhook above work at all.
        //
        // Confirms a token emailed to an address, flipping users.is_email_
        // verified. Unauthenticated by necessity: the whole point is that the
        // recipient may not have an account they can sign into yet, and the
        // token in the body is the credential.
        "/api/email/verify",
        // RFC 8058 one-click unsubscribe. Unauthenticated by necessity in a
        // stronger sense than the others: the caller is the MAIL CLIENT, POSTing
        // the List-Unsubscribe URL on the reader's behalf with no browser
        // session, no token of ours and no user interaction. It must succeed on
        // the first POST or the mail provider treats the unsubscribe as broken,
        // so it can never redirect to a login.
        "/api/email/unsubscribe",
        // AWS SNS delivering SES bounce and complaint notifications, which flip
        // the same two flags off. Same shape as the Monnify webhook above: no
        // token to authenticate, so the handler MUST verify the SNS message
        // signature before acting on anything in the payload, and must handle
        // SubscriptionConfirmation as well as Notification.
        "/api/webhooks/ses/notifications",
        // Resend delivering the same bounce and complaint events, signed by Svix.
        // ResendWebhookService verifies that signature (and its timestamp) before
        // acting on anything, and refuses everything when no secret is set.
        "/api/webhooks/resend",
        // ====================================================================
        // springdoc-openapi: browsable API docs, not a tenant/superadmin resource.
        "/v3/api-docs",
        "/v3/api-docs/**",
        "/swagger-ui.html",
        "/swagger-ui/**"
    };

    /** The paths anyone may call; TenantResolutionFilter leaves the Hibernate filter off on them. */
    public static String[] permitAllPaths() {
        return PERMIT_ALL_PATHS.clone();
    }

    private final TenantResolutionFilter tenantResolutionFilter;
    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final CorsProperties corsProperties;

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http.csrf(AbstractHttpConfigurer::disable)
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // Spring Security filters every dispatcher type, so when the
                        // container forwards a 404/400/500 to /error that forward is
                        // authorized again - and /error belongs to nobody, so an
                        // anonymous caller got 403 instead of the status the app
                        // actually chose. That silently broke the public storefront:
                        // an unknown product slug under the permitted
                        // /api/marketplace/catalog/** would answer 403 rather than
                        // 404. The error dispatch only renders a decision already
                        // made, so re-authorizing it protects nothing. Must be first,
                        // or the /api/** rules below match the forwarded URI first.
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(PERMIT_ALL_PATHS).permitAll()
                        // Order matters: the superadmin rule must be checked before the
                        // general /api/** rule, or it would never be reached.
                        .requestMatchers("/api/superadmin/**")
                        .hasAuthority(JwtAuthenticationFilter.AUDIENCE_SUPERADMIN_AUTHORITY)
                        .requestMatchers("/api/**")
                        .hasAuthority(JwtAuthenticationFilter.AUDIENCE_TENANT_AUTHORITY)
                        .anyRequest().authenticated())
                .exceptionHandling(ex -> ex.authenticationEntryPoint(unauthenticatedEntryPoint()))
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(tenantResolutionFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    /**
     * 401 for "we do not know who you are", so that 403 can keep meaning "we know who you are and
     * you may not do this". Without this bean Spring Security has no entry point to fall back on -
     * httpBasic and formLogin are both disabled above, and each is what would otherwise contribute
     * one - so it defaults to {@code Http403ForbiddenEntryPoint} and answers 403 to everything,
     * including a request carrying no token at all.
     *
     * <h2>Why this is a client-visible bug and not a cosmetic status-code preference</h2>
     * {@code JwtAuthenticationFilter} deliberately does not reject a bad token itself: it clears
     * the context and lets the request continue as anonymous, so that the permit-all routes still
     * work. An EXPIRED token therefore arrives here indistinguishable from no token - and an
     * access token expires every {@code JWT_ACCESS_TOKEN_EXPIRATION_MS} (15 minutes by default),
     * which is to say constantly, in the middle of whatever the user is doing.
     *
     * <p>The web client's single-flight refresh-retry (see {@code createApiClient.ts}) is keyed on
     * {@code status === 401}, which is the correct thing for it to key on. Answering 403 meant it
     * never fired: the refresh token sat in local storage, unused, while the screen the user was
     * on rendered whatever it shows when a fetch fails. That is how "Could not load this product's
     * current details." appeared in the middle of confirming a delivery receipt - not a permission
     * problem, and not a server error, just a fifteen-minute-old access token that nothing was
     * allowed to notice had expired.
     *
     * <p>Spring's {@code ExceptionTranslationFilter} routes to this entry point only when the
     * request is anonymous, and to the access-denied handler when it is authenticated but lacks an
     * authority - so the genuine 403s ({@code @PreAuthorize} on a permission the user does not
     * hold) are untouched by this and stay 403.
     *
     * <p>The body mirrors the shape Boot's own error handling produces for the other statuses, so
     * a client parsing one can parse the other.
     */
    private AuthenticationEntryPoint unauthenticatedEntryPoint() {
        return (request, response, authException) -> {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write(
                    "{\"timestamp\":\"" + Instant.now()
                            + "\",\"status\":401,\"error\":\"Unauthorized\",\"path\":\""
                            + request.getRequestURI() + "\"}");
        };
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(corsProperties.allowedOrigins());
        // PATCH is not optional and was not here until bulk import needed it. Nothing in the app
        // used PATCH before - updates were PUT - so its absence cost nothing and was invisible.
        // Bulk import's review screen is built on four PATCHes (repair a cell, skip a row, remap a
        // column, answer a question), which is the entire fix-and-continue loop, and a method
        // missing from this list is refused by the CorsFilter with a bare 403 "Invalid CORS
        // request" before it reaches any controller. From a browser that meant the file could be
        // uploaded and looked at and never corrected.
        //
        // Nothing caught it because nothing could: MockMvc and TestRestTemplate are same-origin
        // and never preflight, and the review screens were developed against an in-memory mock
        // that made no HTTP request at all. CorsIntegrationTest now preflights PATCH explicitly.
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        // Idempotency-Key is sent on every stock write (StockIdempotencyService). A header missing
        // from this list fails the browser's preflight with a bare 403 before any controller runs -
        // the PATCH lesson above, for headers - so CorsIntegrationTest preflights it explicitly.
        configuration.setAllowedHeaders(List.of("Authorization", "Content-Type", "Idempotency-Key"));
        // Exposed so the client can tell a replayed answer from a fresh one; a non-safelisted
        // response header is otherwise hidden from cross-origin JavaScript.
        configuration.setExposedHeaders(List.of("Idempotent-Replayed"));
        // The frontend sends bearer tokens via the Authorization header and keeps
        // them in memory/localStorage rather than cookies, so there's no
        // cross-site cookie to protect and no reason to allow credentialed CORS
        // requests. Only flip this to true if a future flow starts relying on
        // cookies (e.g. an httpOnly refresh-token cookie).
        configuration.setAllowCredentials(false);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        // "/api/superadmin/**" is a prefix of "/api/**", so this one registration
        // already applies the same CORS config to both consistently.
        source.registerCorsConfiguration("/api/**", configuration);
        return source;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
