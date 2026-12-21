package com.procurepal_services.stock_bridge_api.email;

import com.procurepal_services.stock_bridge_api.email.template.AccountEmails;
import com.procurepal_services.stock_bridge_api.email.verification.VerificationLink;
import com.procurepal_services.stock_bridge_api.email.template.OrderEmails;
import com.procurepal_services.stock_bridge_api.email.template.ProductEmails;
import com.procurepal_services.stock_bridge_api.email.template.SettlementEmails;
import com.procurepal_services.stock_bridge_api.email.template.SetupEmails;
import com.procurepal_services.stock_bridge_api.email.template.TalkToUsEmails;
import com.procurepal_services.stock_bridge_api.email.template.VendorEmails;
import com.procurepal_services.stock_bridge_api.entity.Client;
import com.procurepal_services.stock_bridge_api.entity.Order;
import com.procurepal_services.stock_bridge_api.entity.OrderItem;
import com.procurepal_services.stock_bridge_api.entity.OrderStatus;
import com.procurepal_services.stock_bridge_api.entity.User;
import com.procurepal_services.stock_bridge_api.entity.VendorWaitlistApplication;
import com.procurepal_services.stock_bridge_api.repository.ClientRepository;
import com.procurepal_services.stock_bridge_api.repository.OrderItemRepository;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * The one door business code knocks on to send an email. Every method is
 * fire-and-forget, returns void, and cannot throw.
 *
 * <h2>What each method actually does</h2>
 * Resolves recipients, loads whatever the template needs, renders it, and hands the
 * finished {@link EmailMessage} to {@link EmailDispatcher}. All of that runs
 * synchronously, inside the caller's transaction - which is the point: entities are
 * still attached, lazy associations still resolve, and {@code TenantContext} is
 * still whatever the caller set. Only the SES call itself is deferred, to after the
 * commit and onto another thread. See {@link EmailDispatcher} for why the boundary
 * is drawn exactly there.
 *
 * <h2>Why it mirrors NotificationService instead of replacing it</h2>
 * These are two different channels with different guarantees, not one feature with
 * two backends. The bell is transactional, tenant-scoped, and cheap enough to fire
 * for every event; email is external, irrevocable, and rationed to the events a
 * person would want to be interrupted for. Merging them would force one set of
 * rules onto both, and the rules genuinely differ - most visibly in that a rollback
 * must erase a notification and cannot un-send an email.
 *
 * <p>They are called from the same places on purpose, so "what does the system tell
 * people when X happens" has one answer to read, in the service where X happens.
 */
@Service
@RequiredArgsConstructor
public class EmailNotificationService {

    private final EmailDispatcher dispatcher;
    private final EmailRecipients recipients;
    private final EmailProperties emailProperties;
    private final OrderItemRepository orderItemRepository;
    private final ClientRepository clientRepository;
    private final com.procurepal_services.stock_bridge_api.repository.UserRepository userRepository;

    /**
     * To the SELLER of one order - ProcurePal or the vendor - the moment it becomes real.
     * Pairs with NotificationType.NEW_ORDER. One per order; for a card checkout it already
     * says "paid", so the seller gets no separate payment email for the same moment.
     */
    public void newOrderForSeller(Order order) {
        dispatcher.dispatchQuietly(() -> OrderEmails.newOrderForSeller(
                recipients.forSeller(order), order, itemsOf(order), buyerNameOf(order), baseUrl()));
    }

    /**
     * To the buyer: ONE receipt for everything one checkout just made real - a section per
     * seller, and for a card checkout it doubles as the payment confirmation. See
     * {@link OrderEmails#checkoutConfirmedForBuyer} for why this replaced one receipt plus
     * one payment email per order.
     */
    public void checkoutConfirmedForBuyer(List<Order> orders) {
        if (orders == null || orders.isEmpty()) {
            return;
        }
        dispatcher.dispatchQuietly(() -> OrderEmails.checkoutConfirmedForBuyer(
                recipients.forOrderBuyer(orders.getFirst()),
                orders.stream()
                        .map(order -> new OrderEmails.SellerPart(order, itemsOf(order), sellerNameOf(order)))
                        .toList(),
                baseUrl()));
    }

    /** To the buyer: the seller moved the order to a step worth an email (see OrderLifecycleService). */
    public void orderStatusChanged(Order order, OrderStatus target, String note) {
        dispatcher.dispatchQuietly(() -> OrderEmails.orderStatusChangedForBuyer(
                recipients.forOrderBuyer(order), order, target, note, baseUrl()));
    }

    /** To the seller: the buyer cancelled, so do not prepare or dispatch it. */
    public void orderCancelledByBuyer(Order order, String reason) {
        dispatcher.dispatchQuietly(() -> OrderEmails.orderCancelledByBuyerForSeller(
                recipients.forSeller(order), order, buyerNameOf(order), reason, baseUrl()));
    }

    /**
     * Money arrived for orders that were ALREADY placed (late or pay-on-delivery settlement).
     * One email to the buyer for the whole payment, one to each order's seller. A normal card
     * checkout never comes here - its receipt and the sellers' new-order emails say "paid".
     */
    public void latePaymentReceived(List<Order> orders) {
        if (orders == null || orders.isEmpty()) {
            return;
        }
        paymentReceiptForBuyer(orders);
        for (Order order : orders) {
            dispatcher.dispatchQuietly(() -> OrderEmails.paymentReceivedForSeller(
                    recipients.forSeller(order), order, buyerNameOf(order), baseUrl()));
        }
    }

    /** To the account's OLD address: its email was changed (see AccountEmails.emailAddressChanged). */
    public void emailAddressChanged(String oldAddress, User user, String newAddress) {
        dispatcher.dispatchQuietly(() -> AccountEmails.emailAddressChanged(
                List.of(oldAddress), user.getUsername(), clientNameOf(user.getClientId()), newAddress));
    }

    /** To the buyer only: one receipt for a payment on orders that were already placed. */
    public void paymentReceiptForBuyer(List<Order> orders) {
        if (orders == null || orders.isEmpty()) {
            return;
        }
        dispatcher.dispatchQuietly(() -> OrderEmails.paymentReceivedForBuyer(
                recipients.forOrderBuyer(orders.getFirst()), orders, baseUrl()));
    }

    /** To the buyer: a card payment was declined or short, once for the attempt. The orders are still payable. */
    public void paymentFailed(List<Order> orders, String reason) {
        if (orders == null || orders.isEmpty()) {
            return;
        }
        dispatcher.dispatchQuietly(() -> OrderEmails.paymentFailedForBuyer(
                recipients.forOrderBuyer(orders.getFirst()), orders, reason, baseUrl()));
    }

    /**
     * To a brand-new tenant's account holder, right after signup.
     *
     * <h2>Why this one message carries the verification link</h2>
     * {@code link} is nullable and is the token {@code EmailVerificationService}
     * just minted. Folding it in here rather than sending a second "please confirm
     * your address" mail is deliberate: a new account holder gets one message
     * instead of two near-identical ones seconds apart, the link that actually
     * unblocks their account is the primary call to action rather than competing
     * with a friendly greeting, and there is one delivery to fail instead of two.
     * {@code AccountEmails.welcome} says the same at more length.
     *
     * <p>Null means "no link could be issued" - no plausible address, or no
     * configured base URL - and renders exactly the email this sent before the
     * verification flow existed. It is never an error: this whole class is
     * fire-and-forget.
     */
    public void welcomeNewClient(Client client, User ownerUser, VerificationLink link) {
        dispatcher.dispatchQuietly(() -> AccountEmails.welcome(
                recipients.forUser(ownerUser), client.getName(), ownerUser.getUsername(), baseUrl(),
                urlOf(link), expiresInOf(link)));
    }

    /**
     * To a user an admin just created. {@code roleName} is passed rather than read
     * off the user because {@code User.role} is a lazy association, and while it
     * does resolve here (this runs in the caller's transaction), depending on that
     * would make this method quietly fragile to being called from anywhere else.
     */
    public void userInvited(User user, String roleName, VerificationLink link) {
        dispatcher.dispatchQuietly(() -> AccountEmails.userInvited(
                recipients.forUser(user), clientNameOf(user.getClientId()), user.getUsername(),
                roleName, baseUrl(), urlOf(link), expiresInOf(link)));
    }

    /**
     * To a user who asked for their confirmation link again - the standalone
     * verification email, with no welcome and no invitation wrapped around it.
     *
     * <p>Unlike the two above, {@code link} is required here: this message has
     * nothing else to say, so dispatching it without a link would send somebody a
     * mail whose entire subject is a button that is not there. Callers check first;
     * see {@code EmailVerificationService.resend}.
     *
     * <p>The address is read from the resolved recipient list rather than off the
     * user, so the email states exactly the address it was sent to. A resend is very
     * often triggered because the first one went somewhere wrong, and naming the
     * real destination is how a reader discovers a typo instead of waiting for mail
     * that will never arrive.
     */
    public void verifyEmailAddress(User user, VerificationLink link) {
        dispatcher.dispatchQuietly(() -> {
            List<String> to = recipients.forUser(user);
            return AccountEmails.verifyEmailAddress(
                    to, clientNameOf(user.getClientId()), to.isEmpty() ? "" : to.getFirst(),
                    urlOf(link), expiresInOf(link));
        });
    }

    /** To a user whose password an administrator just reset. */
    public void passwordResetByAdmin(User user) {
        dispatcher.dispatchQuietly(() -> AccountEmails.passwordChanged(
                recipients.forUser(user), user.getUsername(), clientNameOf(user.getClientId())));
    }

    /**
     * Self-service reset links, to the exact address that asked - not to
     * {@code recipients.forUser}, which might pick a different column of the same
     * user. The link proves control of THIS inbox, so it must go to this inbox.
     */
    public void passwordReset(String address, List<AccountEmails.ResetLink> links, String expiresIn) {
        dispatcher.dispatchQuietly(() -> AccountEmails.passwordReset(List.of(address), links, expiresIn));
    }

    /** To the inbox that just used a reset link, so a takeover cannot happen silently. */
    public void passwordChangedBySelf(String address, User user) {
        dispatcher.dispatchQuietly(() -> AccountEmails.passwordChangedBySelf(
                List.of(address), user.getUsername(), clientNameOf(user.getClientId())));
    }

    /** To a tenant's admin contact when ProcurePal suspends or restores the account. */
    public void clientStatusChanged(Client client) {
        dispatcher.dispatchQuietly(() -> AccountEmails.accountStatusChanged(
                recipients.forClient(client.getId()), client.getName(), client.isActive(), baseUrl()));
    }

    // ------------------------------------------------------------------------
    // Vendor waitlist. Four messages, three of which go to somebody who has no
    // account and may never have one - see VendorEmails for why that decides
    // their EmailKind, and why getting it wrong means silence rather than an
    // error anybody would notice.
    // ------------------------------------------------------------------------

    /**
     * To ProcurePal: a business has applied to sell. One argument rather than the
     * nine fields the template needs, because this one is called from a public
     * endpoint where the entity has just been saved and is certainly attached - and
     * because a nine-argument call at the dispatch site is where a field gets
     * transposed with the one beside it.
     */
    public void vendorApplicationReceivedForOperator(VendorWaitlistApplication application) {
        dispatcher.dispatchQuietly(() -> VendorEmails.newApplicationForOperator(
                recipients.forVendorWaitlist(),
                application.getBusinessName(),
                application.getEmail(),
                application.getContactPhone(),
                application.getAddressLine1(),
                application.getAddressLine2(),
                application.getCity(),
                application.getState(),
                application.getNotes(),
                application.getCreatedAt(),
                baseUrl()));
    }

    /**
     * To the applicant: we have it.
     *
     * <p>Note what the recipient list is - {@code List.of(application.getEmail())},
     * built here rather than by an {@code EmailRecipients} method. That class
     * resolves audiences from rows the platform owns (a client's contact of record,
     * a user's address); an applicant's address is neither, it is a string a
     * stranger typed into a public form thirty seconds ago. Giving it a method
     * there would imply a lookup that does not exist. {@link EmailMessage}'s own
     * plausibility filter is what stops a malformed one reaching SES.
     */
    public void vendorApplicationReceivedForApplicant(VendorWaitlistApplication application) {
        dispatcher.dispatchQuietly(() -> VendorEmails.applicationReceived(
                List.of(application.getEmail()), application.getBusinessName()));
    }

    /**
     * To the applicant: approved, and here is the account.
     *
     * <p>{@code link} is nullable on exactly the terms {@link #welcomeNewClient}
     * describes - null means no link could be issued (no plausible address, no
     * configured base URL) and renders the approval without a confirm block rather
     * than failing.
     */
    public void vendorApplicationApproved(
            VendorWaitlistApplication application, Client vendor, User vendorUser, VerificationLink link) {
        dispatcher.dispatchQuietly(() -> VendorEmails.applicationApproved(
                List.of(application.getEmail()),
                vendor.getName(),
                vendorUser.getUsername(),
                application.getReviewNote(),
                baseUrl(),
                urlOf(link),
                expiresInOf(link)));
    }

    /** To the applicant: not this time, and the reviewer's note is the reason. */
    public void vendorApplicationRejected(VendorWaitlistApplication application) {
        dispatcher.dispatchQuietly(() -> VendorEmails.applicationRejected(
                List.of(application.getEmail()),
                application.getBusinessName(),
                application.getReviewNote()));
    }

    // ------------------------------------------------------------------------
    // Product catalog: "can't find your unit? tell us". See ProductEmails for
    // why this is TRANSACTIONAL rather than following VendorEmails' applicant
    // pattern.
    // ------------------------------------------------------------------------

    /**
     * To ProcurePal: a tenant has asked for a unit of measure that is not on
     * {@code UnitOfMeasure}'s fixed list.
     *
     * <h2>dispatch, not dispatchQuietly - unlike every other method above</h2>
     * Every method above this one is a courtesy fired off the side of some
     * other transaction that has already done its real work - an order
     * placed, a password reset - and that work must not be undone because a
     * template dereferenced something it should not have. This call site has
     * no such "real work": sending this email <em>is</em> the entire purpose
     * of the request that triggers it - {@code POST
     * /api/products/unit-of-measure-requests} does nothing else. Swallowing a
     * rendering failure here would let the endpoint answer 202 "request
     * received" for a request that was, in fact, silently dropped, which is
     * worse than surfacing the failure as the 500 an honest error should be.
     * See {@link EmailDispatcher#dispatchQuietly} for the failure mode this
     * deliberately does not adopt, and confirm with its Javadoc why plain
     * {@link EmailDispatcher#dispatch} is the right call here: this is not
     * nested inside a transaction that must survive a rendering bug in an
     * unrelated template.
     *
     * @param companyName the requester's tenant, for a reviewer to search by
     * @param requesterName who asked, already resolved by the caller (falls
     *     back to a username when no first/last name is on file)
     * @param requesterEmail nullable - see {@link ProductEmails#unitOfMeasureRequested}
     * @param requestedUnit what they typed, e.g. "50L Jerry Can"
     * @param note optional context; blank renders no note block
     */
    public void unitOfMeasureRequested(
            String companyName,
            String requesterName,
            String requesterEmail,
            String requestedUnit,
            String note,
            OffsetDateTime submittedAt) {
        dispatcher.dispatch(ProductEmails.unitOfMeasureRequested(
                recipients.forUnitOfMeasureRequests(),
                companyName,
                requesterName,
                requesterEmail,
                requestedUnit,
                note,
                submittedAt));
    }

    private List<OrderItem> itemsOf(Order order) {
        return orderItemRepository.findAllByOrderIdOrderByCreatedAtAsc(order.getId());
    }

    /**
     * The buyer's company name, for ProcurePal's copy of an order email. Falls back
     * to the same wording OrderLifecycleService uses for the bell, so the two
     * channels do not describe one deleted client differently.
     */
    /**
     * To every super admin: a super admin changed the vendor escrow hold (M9).
     *
     * <p>Fire-and-forget like everything else here, and that property is
     * load-bearing rather than incidental on this one: the caller has already
     * written the settings row and its audit row, and a failing email must not
     * unwind a money-policy change that has been made and recorded. See
     * {@code VendorSettlementSettingsService}, which additionally wraps this call -
     * belt and braces on top of this class's own never-throws contract, because the
     * cost of being wrong here is a rolled-back audit trail.
     *
     * <p>Recipients come from {@code EmailRecipients.forSuperAdmins()} INSIDE the
     * supplier, not outside it. That is the convention every method in this class
     * follows and it matters: {@code dispatchQuietly} only absorbs what happens
     * within the lambda, so a recipient lookup evaluated eagerly as an argument
     * would throw past it.
     *
     * @param changedByUsername the actor, already resolved by the caller - not read
     *     from a principal here, because this class is handed values rather than
     *     identities and because the caller has just written the same string onto
     *     the audit row it must agree with.
     */
    public void escrowHoldChanged(
            int previousHoldDays,
            int newHoldDays,
            String changedByUsername,
            OffsetDateTime changedAt,
            String reason,
            int payoutPeriodDays) {
        dispatcher.dispatchQuietly(() -> SettlementEmails.escrowHoldChanged(
                recipients.forSuperAdmins(),
                previousHoldDays,
                newHoldDays,
                changedByUsername,
                changedAt,
                reason,
                payoutPeriodDays,
                baseUrl()));
    }

    private String buyerNameOf(Order order) {
        return clientRepository.findById(order.getClientId())
                .map(Client::getName)
                .orElse("A customer");
    }

    /** Null when unknown; the template then says "The seller" rather than a wrong name. */
    private String sellerNameOf(Order order) {
        return order.getSellerClientId() == null
                ? null
                : clientRepository.findById(order.getSellerClientId()).map(Client::getName).orElse(null);
    }

    /** The owner's evening digest of every branch, to someone who turned it on (multi-branch section 5.13). */
    public void branchDigest(UUID userId, UUID clientId,
            com.procurepal_services.stock_bridge_api.analytics.dto.BranchTableResponse table) {
        com.procurepal_services.stock_bridge_api.entity.User user = userRepository.findById(userId).orElse(null);
        if (user == null) {
            return;
        }
        dispatcher.dispatchQuietly(() -> com.procurepal_services.stock_bridge_api.email.template.BranchEmails.dailyDigest(
                recipients.forUser(user), clientNameOf(clientId), table, baseUrl(),
                clientId == null ? null : clientRepository.findById(clientId).map(Client::getCurrency).orElse(null)));
    }

    private String clientNameOf(UUID clientId) {
        return clientId == null
                ? "your company"
                : clientRepository.findById(clientId).map(Client::getName).orElse("your company");
    }

    /**
     * Null-tolerant readers for the nullable {@link VerificationLink}, so the three
     * senders above stay one expression each and no template ever receives a
     * dereferenced null. Blank is what the templates already treat as "no confirm
     * block", so null and "unconfigured base URL" collapse to the same rendering.
     */
    private static String urlOf(VerificationLink link) {
        return link == null ? null : link.url();
    }

    private static String expiresInOf(VerificationLink link) {
        return link == null ? null : link.expiresIn();
    }

    /** To the support inbox: a shop booked a setup; reply on WhatsApp now (LANDING_PAGE_PLAN.md rule 5). */
    public void setupRequested(
            String businessName, String whatsapp, String source, boolean founding,
            LocalDate setupWeekStarts, OffsetDateTime requestedAt, String replyUrl) {
        dispatcher.dispatchQuietly(() -> SetupEmails.setupRequested(
                recipients.forSetupRequests(), businessName, whatsapp, source, founding,
                setupWeekStarts, requestedAt, replyUrl, baseUrl()));
    }

    /** To the support inbox: a shop sent its product list from the app (step 5). */
    public void productListReceived(String businessName, String companyId, String whatsapp, int files) {
        dispatcher.dispatchQuietly(() -> SetupEmails.listReceived(
                recipients.forSetupRequests(), businessName, companyId, whatsapp, files, baseUrl()));
    }

    /** A Talk to us message, for the team: who, where, and how to reply. */
    public record TalkToUsAlert(String sender, String companyName, String businessId, String message, String pageLabel,
            String branchName, String replyOn, String replyTo, boolean photo, OffsetDateTime sentAt) {
    }

    /** To the support inbox: someone wrote from Talk to us in the app (V124). The phones are told too. */
    public void talkToUsMessage(TalkToUsAlert alert) {
        dispatcher.dispatchQuietly(() -> TalkToUsEmails.newMessage(recipients.forSetupRequests(), alert, baseUrl()));
    }

    private String baseUrl() {
        return emailProperties.normalizedAppBaseUrl();
    }
}
