package com.procurepal_services.stock_bridge_api.profile;

import com.procurepal_services.stock_bridge_api.email.EmailNotificationService;
import com.procurepal_services.stock_bridge_api.email.verification.EmailVerificationService;
import com.procurepal_services.stock_bridge_api.entity.Client;
import com.procurepal_services.stock_bridge_api.entity.User;
import com.procurepal_services.stock_bridge_api.profile.dto.ChangePasswordRequest;
import com.procurepal_services.stock_bridge_api.profile.dto.ProfileResponse;
import com.procurepal_services.stock_bridge_api.profile.dto.UpdateProfileRequest;
import com.procurepal_services.stock_bridge_api.repository.ClientRepository;
import com.procurepal_services.stock_bridge_api.repository.UserRepository;
import com.procurepal_services.stock_bridge_api.user.UserNotFoundException;
import java.time.OffsetDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The self-only half of user management. Every method takes the caller's own
 * id, resolved from the authenticated principal by ProfileController - there
 * is no path variable to point at somebody else, which is why these endpoints
 * can be open to every authenticated tenant user with no permission check.
 *
 * The lookup still goes through findByIdForCurrentTenant rather than
 * findById: the id comes from a token, and a token outliving its user's tenant
 * (or a future flow that mints one differently) should fail closed the same
 * way every other tenant-scoped read does.
 */
@Service
@RequiredArgsConstructor
public class ProfileService {

    private final UserRepository userRepository;
    private final ClientRepository clientRepository;
    private final PasswordEncoder passwordEncoder;
    private final EmailVerificationService emailVerificationService;
    private final EmailNotificationService emailNotificationService;

    @Transactional(readOnly = true)
    public ProfileResponse get(UUID callerId) {
        User user = findSelfOrThrow(callerId);
        return ProfileResponse.from(user, findClientOrThrow(user));
    }

    /** The buttons quick mode may show, in the order it shows them (Tables and Tickets: V105). */
    private static final List<String> QUICK_MODE_TABS = List.of("tables", "bills", "tickets", "sell", "in", "out", "move", "ask", "count");

    /**
     * One to four buttons, each once, from quick mode's own, in its order, as stored; null for empty (the app's own
     * choice). Shared by the person's own Profile and their manager's Edit (V105).
     */
    public static String quickModeTabs(List<String> tabs) {
        if (tabs == null || tabs.isEmpty()) {
            return null;
        }
        Set<String> chosen = new LinkedHashSet<>(tabs);
        if (chosen.size() != tabs.size()) {
            throw new QuickModeTabsInvalidException("Each button can be chosen once.");
        }
        if (chosen.size() > 4) {
            throw new QuickModeTabsInvalidException("Quick mode has room for 4 buttons.");
        }
        if (!QUICK_MODE_TABS.containsAll(chosen)) {
            throw new QuickModeTabsInvalidException("Choose from Tables, Tabs, Tickets, Sell, Stock in, Stock out, Move, Ask and Count.");
        }
        return String.join(",", QUICK_MODE_TABS.stream().filter(chosen::contains).toList());
    }

    /**
     * Quick mode's buttons as this person wants them (owner, 2026-11-01): one to four, kept in quick mode's own
     * order. Empty or absent puts the app's own choice back. What they're allowed to do isn't checked here - quick
     * mode leaves out any button their role doesn't give them, now or later.
     */
    @Transactional
    public ProfileResponse setQuickModeTabs(UUID callerId, List<String> tabs) {
        User user = findSelfOrThrow(callerId);
        user.setQuickModeTabs(quickModeTabs(tabs));
        return ProfileResponse.from(user, findClientOrThrow(user));
    }

    /**
     * Replaces the profile fields wholesale (see UpdateProfileRequest) - a
     * field the user left empty is cleared, not silently preserved.
     */
    @Transactional
    public ProfileResponse update(UUID callerId, UpdateProfileRequest request) {
        User user = findSelfOrThrow(callerId);
        // Before the field is overwritten, because the decision below is about the
        // difference between the old value and the new one.
        AddressChange change = applyAddressChange(user, normalize(request.email()));
        user.setFirstName(normalize(request.firstName()));
        user.setLastName(normalize(request.lastName()));
        user.setEmail(normalize(request.email()));
        user.setPhone(normalize(request.phone()));
        user.setJobTitle(normalize(request.jobTitle()));
        notifyAddressChange(user, change);
        return ProfileResponse.from(user, findClientOrThrow(user));
    }

    /**
     * Sets the email field back to unverified when this edit actually moves the
     * account to a different address, and retires any link that is still in flight.
     *
     * <h2>Why this is not optional</h2>
     * Without it, PUT /api/me is a way to mark ANY address verified. Verify
     * ada@mine.example, which is legitimate and easy; then edit the profile to
     * finance@somebodyelse.example. The row still says is_email_verified = TRUE, and
     * EmailEligibility reads that flag against whatever address the row currently
     * holds - so the new address is now eligible for this company's order receipts
     * on the strength of a click that concerned a completely different inbox. Every
     * other part of this feature exists to stop exactly that, and the profile form
     * would be the one door left open.
     *
     * <p>It is the same hole the token's address binding closes from the other
     * direction (see {@code EmailVerificationService.verify}), which is why the two
     * are written together: the binding stops an in-flight link being redirected at
     * a new address, and this stops an already-redeemed one being reused for one.
     *
     * <h2>Why the comparison is on the EFFECTIVE address, not on users.email</h2>
     * The naive check - "did the email column change" - gets the account holder
     * wrong, and account holders are most of the verified rows on the platform. A
     * tenant's first user signs up with an email address as their USERNAME and
     * frequently has users.email null; EmailEligibility matches either column, so
     * for that row the username IS the verified address. Such a user typing their
     * own address into the email field, or clearing it again, would look like a
     * change under the naive check and would pointlessly un-verify an address they
     * have proved twice over.
     *
     * <p>So both sides are reduced to "the address this row actually asserts" -
     * email if there is one, otherwise username - and verification survives when
     * that is unchanged. Note the username itself cannot be edited here, which is
     * what makes this comparison total.
     *
     * <h2>What it deliberately does not do</h2>
     * It does not send anything itself - {@link #notifyAddressChange} does, after the
     * row holds the new address. The confirmation link it sends spends the SAME
     * per-user budget as the resend endpoint, so a PUT is still not an unbounded
     * "mail any address" primitive; and an exhausted budget skips the send rather
     * than refusing the save, so nobody is refused a name change because of their
     * email history.
     *
     * <p>It also clears the flag for the OLD address as a side effect, since the
     * flag is per-row rather than per-address. That is a real, accepted cost - a
     * grandfathered account holder who adds a different contact email goes dark
     * until they confirm it. The alternative is trusting an address nobody has
     * confirmed, and between the two only one of them can be undone by the user.
     */
    private AddressChange applyAddressChange(User user, String newEmail) {
        String before = effectiveAddress(user.getEmail(), user.getUsername());
        String after = effectiveAddress(newEmail, user.getUsername());
        if (Objects.equals(before, after)) {
            return null;
        }
        boolean wasVerified = user.isEmailVerified();

        // Any live token is bound to the address it was mailed to, so after this
        // edit it can never be redeemed anyway - verify() would refuse it on the
        // binding check. Retiring it explicitly is what turns that dead end into
        // something answerable: the row records superseded_at, so "I clicked the
        // link and it said invalid" has an explanation instead of looking like an
        // expiry that had not happened yet.
        emailVerificationService.supersedeOutstanding(user.getId(), OffsetDateTime.now());

        if (user.isEmailVerified()) {
            user.setEmailVerified(false);
            user.setEmailVerifiedAt(null);
        }
        return new AddressChange(before, after, wasVerified);
    }

    /** What an edit did to the account's address, for the two emails that follow it. */
    private record AddressChange(String before, String after, boolean wasVerified) {
    }

    /**
     * The two emails an address change warrants, sent AFTER the row holds the new address
     * (the confirmation link is bound to whatever the row says):
     * <ul>
     *   <li>a confirmation link to the NEW address, so the user does not have to hunt for
     *       a resend button - rate-limited with the resend budget, never failing the save;</li>
     *   <li>a security notice to the OLD address, only if it had been confirmed, so a
     *       takeover is visible to the person who still controls the old inbox.</li>
     * </ul>
     */
    private void notifyAddressChange(User user, AddressChange change) {
        if (change == null) {
            return;
        }
        if (change.wasVerified() && change.before() != null) {
            emailNotificationService.emailAddressChanged(
                    change.before(), user, change.after() == null ? "(no address)" : change.after());
        }
        if (change.after() != null) {
            emailVerificationService.sendAfterAddressChange(user);
        }
    }

    /**
     * The address a users row asserts: its email if it has one, otherwise its
     * username. Lowercased, because that is how EmailEligibility, EmailMessage and
     * EmailVerificationService all compare addresses, and a comparison here that
     * disagreed with them would be deciding about a different string than the one
     * being mailed.
     *
     * @return null when the row asserts no address at all - a sub-user called
     *     "warehouse-lead" with no email, for whom there is nothing to verify and
     *     so nothing to un-verify
     */
    private static String effectiveAddress(String email, String username) {
        String candidate = email != null && !email.isBlank() ? email : username;
        return candidate == null || candidate.isBlank() ? null : candidate.trim().toLowerCase(Locale.ROOT);
    }

    @Transactional
    public void changePassword(UUID callerId, ChangePasswordRequest request) {
        User user = findSelfOrThrow(callerId);

        // Current password first: a caller who can't prove who they are gets the
        // same answer whether or not their new password was well-formed.
        if (!passwordEncoder.matches(request.currentPassword(), user.getPasswordHash())) {
            throw new IncorrectCurrentPasswordException();
        }
        if (!request.newPassword().equals(request.confirmNewPassword())) {
            throw new PasswordMismatchException();
        }

        user.setPasswordHash(passwordEncoder.encode(request.newPassword()));
    }

    private User findSelfOrThrow(UUID callerId) {
        return userRepository.findByIdForCurrentTenant(callerId).orElseThrow(UserNotFoundException::new);
    }

    private Client findClientOrThrow(User user) {
        return clientRepository.findById(user.getClientId())
                .orElseThrow(() -> new IllegalStateException("User " + user.getId() + " has no client"));
    }

    /** Blank is how a form says "empty"; the database should say NULL. */
    private String normalize(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
