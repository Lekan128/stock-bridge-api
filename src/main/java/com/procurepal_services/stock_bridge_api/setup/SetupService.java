package com.procurepal_services.stock_bridge_api.setup;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.procurepal_services.stock_bridge_api.branch.AreaService;
import com.procurepal_services.stock_bridge_api.branch.BranchService;
import com.procurepal_services.stock_bridge_api.branch.dto.AreaRequest;
import com.procurepal_services.stock_bridge_api.branch.dto.AreaUpdateRequest;
import com.procurepal_services.stock_bridge_api.branch.dto.BranchRequest;
import com.procurepal_services.stock_bridge_api.entity.Client;
import com.procurepal_services.stock_bridge_api.entity.SettingChangeSource;
import com.procurepal_services.stock_bridge_api.repository.ClientRepository;
import com.procurepal_services.stock_bridge_api.selling.SellingSettingsService;
import com.procurepal_services.stock_bridge_api.selling.TableService;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Set-up after signup (SIGNUP_SETUP_PLAN.md step 3, owner 2026-12-07): three steps you can skip, straight after
 * Create account - 1 Your business, 2 Your branches, 3 What you'll use.
 *
 * <p>The answers are kept as they are given ({@link #save}), so "Finish later" and Back lose nothing, and the checklist's
 * Continue reopens set-up where it was left. Nothing in the company changes until {@link #finish}, which applies every
 * answer at once: the branches, their starting areas, and the switches. Only a company that signed up with set-up has
 * it; the companies from before never see it.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SetupService {

    static final String RESTAURANT = "RESTAURANT";
    static final String SHOP = "SHOP";
    static final int DONE = 4;
    static final int MAX_BRANCHES = 20;

    private final ClientRepository clientRepository;
    private final NamedParameterJdbcTemplate jdbc;
    private final JsonMapper jsonMapper;
    private final BranchService branchService;
    private final AreaService areaService;
    private final SellingSettingsService sellingSettingsService;
    private final TableService tableService;
    private final com.procurepal_services.stock_bridge_api.share.ShareService shareService;
    private final jakarta.persistence.EntityManager entityManager;

    /** The answers kept between steps (clients.setup_answers). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Answers(List<String> branches, SetupFeatures features) {
    }

    /**
     * Where set-up stands, for the page and the checklist.
     *
     * @param step null for a company without set-up; 1 to 3; 4 once finished.
     * @param branches the names step 2 shows: the answers so far, otherwise the company's branches.
     * @param features step 3's answers so far; null until it is answered.
     * @param suggested what step 3 starts with for each kind ("RESTAURANT", "SHOP", and "NONE" for no kind).
     */
    public record State(Integer step, String kind, List<String> branches, SetupFeatures features,
            Map<String, SetupFeatures> suggested) {
    }

    /** One step's answers; {@code step} is where set-up now stands (1 to 3). */
    public record Progress(Integer step, String kind, List<String> branches, SetupFeatures features) {
    }

    /**
     * Finish: every answer, applied at once. A null {@code branches} means step 2 was skipped (one branch, as now); a
     * null {@code features}, that step 3 was (stock only, with Areas on, and "Choose what you use" on the checklist).
     */
    public record Finish(String kind, List<String> branches, SetupFeatures features) {
    }

    @Transactional(readOnly = true)
    public State state(UUID clientId) {
        Client client = requireClient(clientId);
        Answers answers = answers(clientId);
        List<String> branches = answers.branches() != null && !answers.branches().isEmpty()
                ? answers.branches()
                : branchNames(clientId);
        return new State(client.getSetupStep(), client.getBusinessKind(), branches, answers.features(), Map.of(
                RESTAURANT, SetupFeatures.suggested(RESTAURANT),
                SHOP, SetupFeatures.suggested(SHOP),
                "NONE", SetupFeatures.suggested(null)));
    }

    /** Keeps one step's answers and where set-up stands: Next, Back and "Finish later". Changes nothing else. */
    @Transactional
    public State save(UUID clientId, Progress progress) {
        Client client = requireOpen(clientId);
        if (progress.step() != null) {
            if (progress.step() < 1 || progress.step() > 3) {
                throw refused("Set-up has three steps.");
            }
            client.setSetupStep(progress.step());
        }
        client.setBusinessKind(kind(progress.kind()));
        clientRepository.save(client);
        Answers before = answers(clientId);
        writeAnswers(clientId, new Answers(
                progress.branches() == null ? before.branches() : names(progress.branches()),
                progress.features() == null ? before.features() : progress.features()));
        return state(clientId);
    }

    /** "Start with these", or a skipped last step: applies everything, and set-up is done. */
    @Transactional
    public State finish(UUID clientId, UUID userId, Finish finish) {
        Client client = requireOpen(clientId);
        String kind = kind(finish.kind());
        client.setBusinessKind(kind);
        clientRepository.save(client);

        List<UUID> branches = applyBranches(clientId, finish.branches());
        boolean skipped = finish.features() == null;
        SetupFeatures features = skipped ? SetupFeatures.stockOnly() : finish.features();

        if (SetupFeatures.on(features.areas())) {
            for (UUID branchId : branches) {
                startingAreas(clientId, branchId, kind, userId);
            }
        }
        boolean sells = SetupFeatures.on(features.recordSales());
        if (sells != client.isSellsStock()) {
            sellingSettingsService.update(sells, SettingChangeSource.SETUP, null, userId);
        }
        // These are part of selling: without it they stay off.
        if (sells && SetupFeatures.on(features.madeHere())) {
            sellingSettingsService.updateMadeHere(true, userId);
        }
        if (sells && SetupFeatures.on(features.countCash())) {
            sellingSettingsService.updateCountsCash(true, userId);
        }
        if (sells && SetupFeatures.on(features.bills())) {
            sellingSettingsService.updateKeepsBills(true, SettingChangeSource.SETUP, userId);
        }
        if (sells && SetupFeatures.on(features.tickets())) {
            branches.forEach(branchId -> tableService.setTickets(clientId, branchId, true));
        }
        if (branches.size() > 1 && SetupFeatures.on(features.branchPrices())) {
            sellingSettingsService.updateBranchPrices(true, null, userId);
        }
        // Reread: the selling settings above saved their own copy of the company.
        client = requireClient(clientId);
        client.setChargesWanted(sells && SetupFeatures.on(features.charges()));
        // Not about selling: a company that only keeps stock can share its products or use groups too.
        client.setUsesGroups(SetupFeatures.on(features.groups()));
        client.setFeaturesUnchosen(skipped);
        client.setSetupStep(DONE);
        clientRepository.save(client);
        if (SetupFeatures.on(features.shareProducts())) {
            shareService.setOn(clientId, true);
        }
        // Kept: Tables is read from here until Settings → Features (step 4); Bills has its switch (V118).
        writeAnswers(clientId, new Answers(branchNames(clientId), features));
        log.info("Set-up finished for company {}: kind {}, {} branch(es), step 3 {}", clientId, kind, branches.size(),
                skipped ? "skipped" : "answered");
        return state(clientId);
    }

    /** "Choose what you use" was opened from the checklist: the item goes. */
    @Transactional
    public void featuresSeen(UUID clientId) {
        jdbc.update("UPDATE clients SET features_unchosen = FALSE WHERE id = :clientId", params(clientId));
    }

    // ------------------------------------------------------------------------------------------- applying

    /**
     * Step 2: the first name renames the main branch (Head Office unless changed); the others are added. Skipped: the
     * branches stay as they are. Returns the company's open branches, main first.
     */
    private List<UUID> applyBranches(UUID clientId, List<String> wanted) {
        List<String> names = wanted == null ? List.of() : names(wanted);
        if (!names.isEmpty()) {
            UUID main = jdbc.queryForObject(
                    "SELECT id FROM branches WHERE client_id = :clientId AND is_default", params(clientId), UUID.class);
            String mainName = jdbc.queryForObject("SELECT name FROM branches WHERE id = :id", Map.of("id", main), String.class);
            if (!names.getFirst().equalsIgnoreCase(mainName)) {
                branchService.update(main, new BranchRequest(names.getFirst(), null));
            }
            Set<String> have = new LinkedHashSet<>();
            branchNames(clientId).forEach(name -> have.add(name.toLowerCase(Locale.ROOT)));
            for (String name : names.subList(1, names.size())) {
                if (have.add(name.toLowerCase(Locale.ROOT))) {
                    branchService.add(new BranchRequest(name, null));
                }
            }
            // The rename is on the entity; what follows reads the branches with SQL.
            entityManager.flush();
        }
        return jdbc.queryForList("""
                SELECT id FROM branches WHERE client_id = :clientId AND is_active
                ORDER BY is_default DESC, created_at
                """, params(clientId), UUID.class);
    }

    /**
     * A branch's starting areas (owner, round 4): Store, Kitchen and Bar for a restaurant, hotel or bar; Store and Shop
     * floor otherwise, where the Store takes deliveries and the Shop floor sells. The Store is the area every branch
     * already has. A branch that already has areas is left as it is.
     */
    private void startingAreas(UUID clientId, UUID branchId, String kind, UUID userId) {
        if (!areaService.mayAddArea(clientId)) {
            return;
        }
        List<UUID> areas = jdbc.queryForList(
                "SELECT id FROM areas WHERE client_id = :clientId AND branch_id = :branchId AND is_active",
                params(clientId).addValue("branchId", branchId), UUID.class);
        if (areas.size() != 1) {
            return;
        }
        if (RESTAURANT.equals(kind)) {
            areaService.add(branchId, new AreaRequest(List.of(
                    new AreaRequest.NewArea("Kitchen", true, true, false),
                    new AreaRequest.NewArea("Bar", true, false, false))), userId);
        } else {
            areaService.add(branchId, new AreaRequest(List.of(
                    new AreaRequest.NewArea("Shop floor", true, false, false, true))), userId);
            areaService.update(areas.getFirst(), new AreaUpdateRequest(null, null, null, null, null, false), userId);
        }
    }

    // --------------------------------------------------------------------------------------------- helpers

    private Client requireClient(UUID clientId) {
        return clientRepository.findById(clientId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private Client requireOpen(UUID clientId) {
        Client client = requireClient(clientId);
        if (client.getSetupStep() == null || client.getSetupStep() >= DONE) {
            throw new SetupRefusedException(HttpStatus.CONFLICT,
                    "Set-up is already done. Change what you use in Settings → Features.");
        }
        return client;
    }

    private static String kind(String typed) {
        if (typed == null || typed.isBlank()) {
            return null;
        }
        String kind = typed.trim().toUpperCase(Locale.ROOT);
        if (!RESTAURANT.equals(kind) && !SHOP.equals(kind)) {
            throw refused("Pick one of the two kinds of business.");
        }
        return kind;
    }

    /** The names as typed: trimmed, blanks and repeats left out. */
    private static List<String> names(List<String> typed) {
        List<String> names = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String name : typed) {
            String trimmed = name == null ? "" : name.trim();
            if (!trimmed.isEmpty() && seen.add(trimmed.toLowerCase(Locale.ROOT))) {
                if (trimmed.length() > 255) {
                    throw refused("A branch name can be up to 255 characters.");
                }
                names.add(trimmed);
            }
        }
        if (names.size() > MAX_BRANCHES) {
            throw refused("Set-up takes up to " + MAX_BRANCHES + " branches. Add more later from Branches.");
        }
        return names;
    }

    private List<String> branchNames(UUID clientId) {
        return jdbc.queryForList("""
                SELECT name FROM branches WHERE client_id = :clientId AND is_active
                ORDER BY is_default DESC, created_at
                """, params(clientId), String.class);
    }

    private Answers answers(UUID clientId) {
        String json = jdbc.queryForObject("SELECT setup_answers::text FROM clients WHERE id = :clientId", params(clientId),
                String.class);
        return json == null ? new Answers(null, null) : jsonMapper.readValue(json, Answers.class);
    }

    private void writeAnswers(UUID clientId, Answers answers) {
        jdbc.update("UPDATE clients SET setup_answers = CAST(:json AS jsonb) WHERE id = :clientId",
                params(clientId).addValue("json", jsonMapper.writeValueAsString(answers)));
    }

    private static MapSqlParameterSource params(UUID clientId) {
        return new MapSqlParameterSource("clientId", clientId);
    }

    private static SetupRefusedException refused(String message) {
        return new SetupRefusedException(HttpStatus.BAD_REQUEST, message);
    }
}
