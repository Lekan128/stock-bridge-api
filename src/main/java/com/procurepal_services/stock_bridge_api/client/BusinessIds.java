package com.procurepal_services.stock_bridge_api.client;

import com.procurepal_services.stock_bridge_api.repository.ClientRepository;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * The Business ID a new company signs up with (SIGNUP_SETUP_PLAN.md, owner's review 2026-12-07): the
 * one the form shows is the one it gets, never a silent "-2". Signup checks it as the owner types the
 * name, and a taken one comes back with a few free ones to pick from, none of them ending in a number.
 */
@Component
@RequiredArgsConstructor
public class BusinessIds {

    /** Room for a suggestion's ending inside the column's 63 characters. */
    static final int MAX_BASE = 56;
    private static final int MAX_LENGTH = 63;
    private static final int SUGGESTIONS = 3;

    private final ClientRepository clientRepository;
    private final ClientProvisioning clientProvisioning;

    public record Check(String id, boolean available, List<String> suggestions) {
    }

    /**
     * The Business ID for this name, or for the one the owner typed, and whether it is free. A taken
     * one comes with up to three free suggestions. {@code country} is the form's guess from the phone's
     * time zone ("rw"), used for one suggestion; anything that isn't two letters is ignored.
     */
    public Check check(String name, String typed, String country) {
        String id = idFor(name, typed);
        if (id == null) {
            return new Check("", false, List.of());
        }
        if (isFree(id)) {
            return new Check(id, true, List.of());
        }
        return new Check(id, false, suggestionsFor(id, country));
    }

    /**
     * The ID a signup gets: the one typed, else one made from the name. A taken one is refused with
     * suggestions rather than given an ending, so the owner gets the ID the form showed them.
     *
     * @throws ClientIdentifierTakenException if it already belongs to a company
     */
    public String requireFree(String name, String typed) {
        String id = idFor(name, typed);
        if (id == null) {
            // A name with no letters or digits at all: nothing to show or suggest, so a random one.
            return clientProvisioning.slugify("");
        }
        if (!isFree(id)) {
            throw new ClientIdentifierTakenException(id, suggestionsFor(id, null));
        }
        return id;
    }

    private String idFor(String name, String typed) {
        String source = typed != null && !typed.isBlank() ? typed : name;
        if (source == null || source.isBlank()) {
            return null;
        }
        String id = ClientProvisioning.slugPart(source);
        if (id.isEmpty()) {
            return null;
        }
        if (id.length() > MAX_LENGTH) {
            id = id.substring(0, MAX_LENGTH).replaceAll("-+$", "");
        }
        return id;
    }

    private List<String> suggestionsFor(String id, String country) {
        String base = id.length() > MAX_BASE ? id.substring(0, MAX_BASE).replaceAll("-+$", "") : id;
        // Without a number ending, as the owner asked: the name run together, with the country, with
        // "the" in front, then a few plain endings.
        Set<String> candidates = new LinkedHashSet<>();
        if (base.contains("-")) {
            candidates.add(base.replace("-", ""));
        }
        String code = country == null ? "" : country.trim().toLowerCase(Locale.ROOT);
        if (code.matches("[a-z]{2}")) {
            candidates.add(base + "-" + code);
        }
        if (!base.startsWith("the-")) {
            candidates.add("the-" + base);
        }
        for (String ending : List.of("hq", "co", "group", "biz")) {
            candidates.add(base + "-" + ending);
        }
        List<String> free = new ArrayList<>();
        for (String candidate : candidates) {
            if (free.size() == SUGGESTIONS) {
                break;
            }
            if (!candidate.equals(id) && candidate.length() <= MAX_LENGTH && isFree(candidate)) {
                free.add(candidate);
            }
        }
        return free;
    }

    private boolean isFree(String id) {
        return clientRepository.findBySlug(id).isEmpty();
    }
}
