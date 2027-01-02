package com.procurepal_services.stock_bridge_api.demo;

import static com.procurepal_services.stock_bridge_api.demo.DemoSeeder.LAGOS;
import static com.procurepal_services.stock_bridge_api.demo.DemoSeeder.at;

import com.procurepal_services.stock_bridge_api.branch.AreaMoveService;
import com.procurepal_services.stock_bridge_api.branch.AreaService;
import com.procurepal_services.stock_bridge_api.branch.BranchService;
import com.procurepal_services.stock_bridge_api.branch.StockRequestService;
import com.procurepal_services.stock_bridge_api.branch.dto.AreaMoveRequest;
import com.procurepal_services.stock_bridge_api.branch.dto.AreaRequest;
import com.procurepal_services.stock_bridge_api.branch.dto.AreaUpdateRequest;
import com.procurepal_services.stock_bridge_api.branch.dto.BranchRequest;
import com.procurepal_services.stock_bridge_api.branch.dto.StockRequestCreateRequest;
import com.procurepal_services.stock_bridge_api.companyvendor.CompanyVendorService;
import com.procurepal_services.stock_bridge_api.companyvendor.dto.CompanyVendorRequest;
import com.procurepal_services.stock_bridge_api.demo.DemoShopCatalog.Item;
import com.procurepal_services.stock_bridge_api.entity.OutReason;
import com.procurepal_services.stock_bridge_api.expected.ExpectedDeliveryService;
import com.procurepal_services.stock_bridge_api.expected.dto.ExpectedDeliveryRequest;
import com.procurepal_services.stock_bridge_api.expected.dto.ExpectedDeliveryResponse;
import com.procurepal_services.stock_bridge_api.product.ProductManagementService;
import com.procurepal_services.stock_bridge_api.product.category.CompanyCategoryService;
import com.procurepal_services.stock_bridge_api.product.dto.CreateProductRequest;
import com.procurepal_services.stock_bridge_api.selling.PaymentAccountService;
import com.procurepal_services.stock_bridge_api.selling.SalePaymentMethod;
import com.procurepal_services.stock_bridge_api.selling.SellingSettingsService;
import com.procurepal_services.stock_bridge_api.stock.StockManagementService;
import com.procurepal_services.stock_bridge_api.stock.dto.StockCountRequest;
import com.procurepal_services.stock_bridge_api.stock.dto.StockInRequest;
import com.procurepal_services.stock_bridge_api.stock.dto.StockOutRequest;
import com.procurepal_services.stock_bridge_api.transfer.TransferService;
import com.procurepal_services.stock_bridge_api.transfer.dto.ReceiptRequest;
import com.procurepal_services.stock_bridge_api.transfer.dto.TransferRequest;
import com.procurepal_services.stock_bridge_api.user.RoleManagementService;
import com.procurepal_services.stock_bridge_api.user.dto.CreateRoleRequest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Fills an empty visitor demo with a supermarket's last {@value DemoSeeder#DAYS} days, ending now
 * (TRY_THE_DEMO_PLAN.md, version 4; owner, 2026-12-05: two branches, simple). Surulere is the main branch: suppliers
 * deliver to its Warehouse, which fills its own Shop floor every morning and sends stock to Yaba twice a week. Both
 * shop floors sell at the till every day.
 *
 * <p>Like {@link DemoSeeder}, everything goes through the services the app's screens use, so the figures add up as
 * they would for a real shop; only the dates are set by hand where a service stamps "now".
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DemoShopSeeder {

    static final String MAIN_BRANCH = "Surulere";
    static final String SECOND_BRANCH = "Yaba";
    static final String MANAGER_ROLE = "Branch manager";
    static final String CASHIER_ROLE = "Cashier";

    /** Yaba is smaller: this share of Surulere's sales. */
    private static final BigDecimal YABA_SHARE = new BigDecimal("0.7");
    /** Days of sales a shop floor is filled up to. */
    private static final int SHELF_DAYS = 3;
    /** Days of sales Yaba is sent at a time: the days to the next transfer and a few more. */
    private static final int YABA_DAYS = 7;

    /** Not sent to Yaba in the last days, so they're low there when a prospect looks. */
    private static final Set<String> LOW_AT_YABA = Set.of("milk-tin", "sugar", "tissue", "malt");
    /** Not put out at Surulere in the last days: still in the warehouse, waiting to be moved. */
    private static final Set<String> LOW_ON_SURULERE_FLOOR = Set.of("noodles", "veg-oil");
    /** Not delivered in the last days: low in the warehouse, on the order due today. */
    private static final Set<String> LOW_IN_WAREHOUSE = Set.of("tomato-paste", "spaghetti");

    private static final List<String> DAMAGED_NOTES = List.of(
            "Bag torn on the shelf",
            "Dented tin, customer refused it",
            "Bottle broke while packing the shelf",
            "Rats got into the carton",
            "Leaking, can't sell");
    private static final List<String> EXPIRED_NOTES = List.of(
            "Past its date",
            "Found behind newer stock, expired",
            "Expired last week");

    private final BranchService branchService;
    private final AreaService areaService;
    private final AreaMoveService areaMoveService;
    private final CompanyVendorService companyVendorService;
    private final CompanyCategoryService companyCategoryService;
    private final ProductManagementService productManagementService;
    private final StockManagementService stockManagementService;
    private final TransferService transferService;
    private final ExpectedDeliveryService expectedDeliveryService;
    private final SellingSettingsService sellingSettingsService;
    private final PaymentAccountService paymentAccountService;
    private final RoleManagementService roleManagementService;
    private final StockRequestService stockRequestService;
    private final DemoSeeder demoSeeder;
    private final DemoSelling demoSelling;
    private final NamedParameterJdbcTemplate jdbc;

    @PersistenceContext
    private EntityManager entityManager;

    private int writesSinceClear;

    /** See {@link DemoSeeder}: the session is emptied every few writes so each stays as fast as the first. */
    /** The end of one piece of the fill, as in {@link DemoSeeder.Progress}: committed where the caller commits in pieces. */
    private void checkpoint(DemoSeeder.Progress progress) {
        entityManager.flush();
        entityManager.clear();
        writesSinceClear = 0;
        progress.checkpoint();
    }

    private void written() {
        if (++writesSinceClear >= 15) {
            entityManager.flush();
            entityManager.clear();
            writesSinceClear = 0;
        }
    }

    /** One branch's shop floor (and, at Surulere, the warehouse behind it). */
    private static final class Shop {
        final UUID branch;
        final String name;
        final BigDecimal share;
        UUID floor;
        UUID warehouse;
        UUID account;
        /** Who records its stock: the storekeeper at Surulere, the branch manager at Yaba. */
        UUID recorder;
        /** Who sells at its till. */
        UUID seller;

        Shop(UUID branch, String name, BigDecimal share) {
            this.branch = branch;
            this.name = name;
            this.share = share;
        }
    }

    record Staff(UUID storekeeper, UUID manager, UUID cashier) {
    }

    public DemoSeeder.Result seed(UUID clientId, UUID ownerId, DemoSeeder.Progress progress) {
        Random random = new Random(20261205L);
        OffsetDateTime now = OffsetDateTime.now(LAGOS);
        LocalDate firstDay = now.toLocalDate().minusDays(DemoSeeder.DAYS);
        OffsetDateTime start = firstDay.atTime(7, 0).atZone(LAGOS).toOffsetDateTime();

        inTransit.clear();
        progress.accept("Setting up the branches and shop floors");
        branchService.setEnabledBySupport(clientId, true);
        sellingSettingsService.turnOnForDemoShop(clientId);
        UUID mainId = jdbc.queryForObject(
                "SELECT id FROM branches WHERE client_id = :clientId AND is_default", params(clientId), UUID.class);
        branchService.update(mainId, new BranchRequest(MAIN_BRANCH, "+234 800 000 0011", "24 Adeniran Ogunsanya Street, Surulere, Lagos"));
        UUID yabaId = branchService.add(new BranchRequest(SECOND_BRANCH, "+234 800 000 0012", "7 Herbert Macaulay Way, Yaba, Lagos")).id();
        Shop surulere = new Shop(mainId, MAIN_BRANCH, BigDecimal.ONE);
        Shop yaba = new Shop(yabaId, SECOND_BRANCH, YABA_SHARE);
        setUpAreas(surulere, yaba, clientId, ownerId);
        List<Shop> shops = List.of(surulere, yaba);
        checkpoint(progress);

        surulere.account = paymentAccountService.add(clientId, surulere.branch,
                new PaymentAccountService.AccountRequest("GTBank", "Demo Supermarket Ltd", "0000031234", true)).id();
        yaba.account = paymentAccountService.add(clientId, yaba.branch,
                new PaymentAccountService.AccountRequest("Moniepoint", "Demo Supermarket Ltd", "0000045678", true)).id();

        progress.accept("Adding the staff");
        Staff staff = ensureStaff(clientId, ownerId, surulere, yaba);
        surulere.recorder = staff.storekeeper();
        surulere.seller = staff.cashier();
        yaba.recorder = staff.manager();
        yaba.seller = staff.manager();
        checkpoint(progress);

        progress.accept("Adding suppliers and products");
        Map<String, UUID> categories = new HashMap<>();
        for (String name : DemoShopCatalog.CATEGORIES) {
            categories.put(name, companyCategoryService.create(name).id());
        }
        Map<String, UUID> suppliers = new LinkedHashMap<>();
        for (DemoShopCatalog.Supplier supplier : DemoShopCatalog.SUPPLIERS) {
            suppliers.put(supplier.key(), companyVendorService.create(new CompanyVendorRequest(
                    supplier.name(), supplier.phone(), supplier.email(), null, null, "Lagos", "Lagos",
                    supplier.notes(), null, null, null, null)).id());
        }
        Map<String, UUID> products = new LinkedHashMap<>();
        int pictures = 0;
        for (Item item : DemoShopCatalog.ITEMS) {
            products.put(item.key(), createProduct(item, categories, suppliers, ownerId));
            if (products.size() % 10 == 0) {
                checkpoint(progress);
            }
        }
        // Saved and let go of before the pictures are set with SQL, or a held copy writes them back empty (DemoSeeder).
        checkpoint(progress);
        for (Item item : DemoShopCatalog.ITEMS) {
            if (item.picture() != null && demoSeeder.attachPicture(clientId, products.get(item.key()), item.picture())) {
                pictures++;
            }
        }
        checkpoint(progress);

        progress.accept("Playing back " + DemoSeeder.DAYS + " days of the shop");
        Map<String, BigDecimal> stock = new HashMap<>();
        List<UUID> toReceive = new ArrayList<>();
        int transfers = 0;
        for (int day = 0; day <= DemoSeeder.DAYS; day++) {
            LocalDate date = firstDay.plusDays(day);
            boolean lastDays = day > DemoSeeder.DAYS - 6;
            double busy = busyness(date);

            // Yesterday's transfer arrives at Yaba first thing.
            OffsetDateTime receiveAt = at(date, 8, 0, now);
            if (receiveAt != null) {
                for (UUID transferId : toReceive) {
                    transferService.receive(transferId, new ReceiptRequest(UUID.randomUUID(), receiveAt, true, null), ownerId);
                    written();
                    arrive(transferId, yaba, stock);
                }
                toReceive.clear();
            }

            // Deliveries to the warehouse; on the first day, everything (and Yaba's opening stock, straight in).
            for (Item item : DemoShopCatalog.ITEMS) {
                int offset = Math.floorMod(item.key().hashCode(), item.deliverEvery());
                boolean due = day == 0 || (day + offset) % item.deliverEvery() == 0;
                if (!due || (lastDays && LOW_IN_WAREHOUSE.contains(item.key()))) {
                    continue;
                }
                OffsetDateTime at = at(date, 7, 15 + random.nextInt(60), now);
                if (at == null) {
                    continue;
                }
                BigDecimal total = item.dailySales().multiply(BigDecimal.ONE.add(YABA_SHARE));
                // Enough until the next delivery and a few days more, plus a pack to send Yaba whole.
                deliver(surulere, surulere.warehouse, item, products, suppliers,
                        total.multiply(BigDecimal.valueOf(item.deliverEvery() + 4L)).add(item.size()), day, at, stock, random);
                if (day == 0) {
                    deliver(yaba, yaba.floor, item, products, suppliers,
                            item.dailySales().multiply(YABA_SHARE).multiply(BigDecimal.valueOf(YABA_DAYS)), day, at, stock, random);
                }
            }

            // The morning fill of Surulere's shop floor from the warehouse.
            OffsetDateTime fillAt = at(date, 8, 45, now);
            if (fillAt != null) {
                fillShelves(surulere, products, stock, lastDays, fillAt);
            }

            // The day's till: three sales a day at each branch.
            for (Shop shop : shops) {
                sell(shop, date, day, busy, products, stock, random, now);
            }

            // Mondays and Thursdays the warehouse sends Yaba its week; it arrives the next morning. The one sent
            // yesterday is still on the way.
            boolean sendDay = date.getDayOfWeek() == DayOfWeek.MONDAY || date.getDayOfWeek() == DayOfWeek.THURSDAY;
            if ((sendDay && day < DemoSeeder.DAYS - 1) || day == DemoSeeder.DAYS - 1) {
                OffsetDateTime at = at(date, 15, 0, now);
                if (at != null) {
                    UUID sent = sendToYaba(surulere, yaba, products, stock, lastDays, at, ownerId);
                    if (sent != null) {
                        transfers++;
                        if (day < DemoSeeder.DAYS - 1) {
                            toReceive.add(sent);
                        }
                    }
                }
            }

            // Now and then something is damaged or past its date.
            if (day % 6 == 4) {
                OffsetDateTime at = at(date, 17, 30, now);
                if (at != null) {
                    writeOff(shops.get(random.nextInt(shops.size())), products, stock, random, at);
                }
            }

            // Sunday evening: one shelf group counted at each shop floor, in turn.
            if (date.getDayOfWeek() == DayOfWeek.SUNDAY) {
                OffsetDateTime at = at(date, 21, 0, now);
                if (at != null) {
                    String category = DemoShopCatalog.CATEGORIES.get((day / 7) % DemoShopCatalog.CATEGORIES.size());
                    for (Shop shop : shops) {
                        count(shop, category, products, stock, random, at);
                    }
                }
            }

            if (day % 10 == 0) {
                progress.accept("Playing back " + DemoSeeder.DAYS + " days of the shop (" + date + ")");
            }
            checkpoint(progress);
        }

        progress.accept("Leaving a few things low");
        leaveLow(yaba, products, stock, random, now.minusHours(2));
        checkpoint(progress);

        progress.accept("Adding purchase orders and a stock request");
        int orders = addOrders(surulere, yaba, products, suppliers, staff, now, ownerId);
        stockRequestService.ask(new StockRequestCreateRequest(UUID.randomUUID(), surulere.branch, surulere.warehouse,
                surulere.floor, now.minusMinutes(35), "Shelves are nearly empty", List.of(
                        new StockRequestCreateRequest.Line(products.get("noodles"), BigDecimal.valueOf(40), "PIECE"),
                        new StockRequestCreateRequest.Line(products.get("veg-oil"), BigDecimal.valueOf(12), "PIECE"))),
                ownerId);
        checkpoint(progress);

        progress.accept("Setting the dates");
        entityManager.flush();
        demoSeeder.backdate(clientId, start);
        entityManager.flush();
        demoSelling.expenses(clientId, surulere.branch, yaba.branch, now.toLocalDate(), ownerId, DemoSelling.SHOP_COSTS);

        long movements = jdbc.queryForObject(
                "SELECT count(*) FROM stock_movements WHERE client_id = :clientId", params(clientId), Long.class);
        return new DemoSeeder.Result(products.size(), suppliers.size(), pictures, movements, transfers, orders, 3);
    }

    // ------------------------------------------------------------------------------------------- set-up

    /**
     * Surulere: its first area becomes the Warehouse (deliveries land there; it sells nothing) and a Shop floor is
     * added. Yaba: its first area is its Shop floor, where its transfers land and its till sells from.
     */
    private void setUpAreas(Shop surulere, Shop yaba, UUID clientId, UUID ownerId) {
        // The first area is made by a trigger when the branch row is written, so the branches go in first.
        entityManager.flush();
        surulere.warehouse = originalArea(clientId, surulere.branch);
        surulere.floor = areaService.add(surulere.branch, new AreaRequest(List.of(
                new AreaRequest.NewArea("Shop floor", true, false, false, true))), ownerId).getFirst().id();
        areaService.update(surulere.warehouse, new AreaUpdateRequest("Warehouse", null, null, null, null, false), ownerId);
        yaba.floor = originalArea(clientId, yaba.branch);
        areaService.update(yaba.floor, new AreaUpdateRequest("Shop floor", null, null, null, null, true), ownerId);
    }

    private UUID originalArea(UUID clientId, UUID branchId) {
        return jdbc.queryForObject("""
                SELECT id FROM areas WHERE client_id = :clientId AND branch_id = :branchId AND is_original
                """, params(clientId).addValue("branchId", branchId), UUID.class);
    }

    private UUID createProduct(Item item, Map<String, UUID> categories, Map<String, UUID> suppliers, UUID ownerId) {
        CreateProductRequest request = new CreateProductRequest(
                item.name(),
                "DS-" + item.key().toUpperCase().replace('-', '_'),
                null,
                item.sellPrice(),
                item.lowStock(),
                "PIECE",
                item.packUnit(),
                item.size(),
                null,
                categories.get(item.category()),
                null,
                null,
                null,
                null,
                null,
                List.of(new CreateProductRequest.SupplierLink(
                        // Per stock unit, as SupplierLink takes it - not per pack (see DemoSeeder).
                        suppliers.get(item.supplierKey()), null,
                        item.packCost().divide(item.size(), 2, java.math.RoundingMode.HALF_UP), item.packUnit(), item.size())),
                null);
        return productManagementService.create(request.forAllBranches(), null, ownerId).id();
    }

    /**
     * The warehouse's storekeeper, Yaba's branch manager and Surulere's cashier, with passwords nobody knows: they are
     * there to be seen, and to be tried with "Try it as". The branch manager makes purchase orders that wait for the
     * owner's approval, like the restaurant's head chef; the cashier starts on the till.
     */
    private Staff ensureStaff(UUID clientId, UUID ownerId, Shop surulere, Shop yaba) {
        UUID storekeeperRole = jdbc.queryForObject(
                "SELECT id FROM roles WHERE client_id IS NULL AND name = 'STOREKEEPER'", new MapSqlParameterSource(), UUID.class);
        UUID managerRole = roleId(clientId, MANAGER_ROLE);
        if (managerRole == null) {
            Set<String> codes = new HashSet<>(jdbc.queryForList("""
                    SELECT p.code FROM roles r JOIN role_permissions rp ON rp.role_id = r.id
                    JOIN permissions p ON p.id = rp.permission_id
                    WHERE r.client_id IS NULL AND r.name = 'STOREKEEPER'
                    """, new MapSqlParameterSource(), String.class));
            codes.remove("SEND_PURCHASE_ORDER");
            codes.add("CREATE_PURCHASE_ORDER");
            // Picking a supplier needs the supplier list; without it the order form has nobody to order from.
            codes.add("VIEW_VENDORS");
            managerRole = roleManagementService.create(new CreateRoleRequest(MANAGER_ROLE,
                    "Runs one branch: receives its stock, sells, counts. Purchase orders wait for approval.", codes)).id();
        }
        UUID cashierRole = roleId(clientId, CASHIER_ROLE);
        if (cashierRole == null) {
            cashierRole = roleManagementService.create(new CreateRoleRequest(CASHIER_ROLE,
                    "Sells at the till.", Set.of("STOCK_OUT", "VIEW_PRODUCTS"))).id();
        }
        UUID storekeeper = demoSeeder.ensureUser(clientId, ownerId, "chidi.eze", "Chidi", "Eze", "Storekeeper",
                storekeeperRole, surulere.branch);
        UUID manager = demoSeeder.ensureUser(clientId, ownerId, "funmi.adebayo", "Funmi", "Adebayo", "Branch manager",
                managerRole, yaba.branch);
        // The cashier works the Shop floor only: the till opens there, not in the warehouse.
        UUID cashier = demoSeeder.ensureUser(clientId, ownerId, "ngozi.obi", "Ngozi", "Obi", "Cashier",
                cashierRole, surulere.branch, List.of(surulere.floor));
        entityManager.flush();
        // The cashier opens straight on the till, in quick mode.
        jdbc.update("UPDATE users SET starts_in_quick = TRUE, quick_mode_tabs = 'sell' WHERE id = :id",
                new MapSqlParameterSource("id", cashier));
        return new Staff(storekeeper, manager, cashier);
    }

    private UUID roleId(UUID clientId, String name) {
        return jdbc.query("SELECT id FROM roles WHERE client_id = :clientId AND name = :name",
                params(clientId).addValue("name", name), (rs, n) -> rs.getObject("id", UUID.class))
                .stream().findFirst().orElse(null);
    }

    // ------------------------------------------------------------------------------------------ history

    /** Whole packs, enough to bring the area up to {@code target} pieces. */
    private void deliver(Shop shop, UUID area, Item item, Map<String, UUID> products, Map<String, UUID> suppliers,
            BigDecimal target, int day, OffsetDateTime at, Map<String, BigDecimal> stock, Random random) {
        String key = key(area, item.key());
        BigDecimal short_ = target.subtract(stock.getOrDefault(key, BigDecimal.ZERO));
        if (short_.signum() <= 0) {
            return;
        }
        BigDecimal packs = short_.divide(item.size(), 0, RoundingMode.CEILING).max(BigDecimal.ONE);
        // Prices drift a little from delivery to delivery.
        BigDecimal price = DemoSeeder.roundPrice(item.packCost().multiply(BigDecimal.valueOf(0.96 + random.nextDouble() * 0.08)));
        stockManagementService.stockIn(products.get(item.key()), new StockInRequest(
                packs, price, day == 0 ? "Opening stock" : null, item.packUnit(), suppliers.get(item.supplierKey()),
                null, null, at, null, null, null, shop.branch, area), shop.recorder);
        written();
        stock.merge(key, packs.multiply(item.size()), BigDecimal::add);
    }

    /** Fills Surulere's shelves to {@value #SHELF_DAYS} days of sales, in one move from the warehouse. */
    private void fillShelves(Shop surulere, Map<String, UUID> products, Map<String, BigDecimal> stock, boolean lastDays,
            OffsetDateTime at) {
        List<AreaMoveRequest.Line> lines = new ArrayList<>();
        for (Item item : DemoShopCatalog.ITEMS) {
            if (lastDays && LOW_ON_SURULERE_FLOOR.contains(item.key())) {
                continue;
            }
            String floorKey = key(surulere.floor, item.key());
            String warehouseKey = key(surulere.warehouse, item.key());
            // Days of sales, and never left at its reorder level: a slow seller still has a full-looking shelf.
            BigDecimal wanted = item.dailySales().multiply(BigDecimal.valueOf(SHELF_DAYS))
                    .max(BigDecimal.valueOf(item.lowStock() * 2L))
                    .subtract(stock.getOrDefault(floorKey, BigDecimal.ZERO)).setScale(0, RoundingMode.CEILING);
            BigDecimal quantity = wanted.min(stock.getOrDefault(warehouseKey, BigDecimal.ZERO)).setScale(0, RoundingMode.FLOOR);
            if (quantity.signum() <= 0) {
                continue;
            }
            lines.add(new AreaMoveRequest.Line(products.get(item.key()), quantity, "PIECE", false));
            stock.merge(warehouseKey, quantity.negate(), BigDecimal::add);
            stock.merge(floorKey, quantity, BigDecimal::add);
        }
        if (lines.isEmpty()) {
            return;
        }
        areaMoveService.move(new AreaMoveRequest(UUID.randomUUID(), surulere.branch, surulere.warehouse, surulere.floor,
                at, false, "Morning shelf fill", lines), surulere.recorder);
        written();
    }

    /**
     * The day's sales at one shop floor, as three sales (morning, afternoon, evening), each product in one of them.
     * Slow sellers are rung up every other day, two days' worth, which keeps the play-back quick.
     */
    private void sell(Shop shop, LocalDate date, int day, double busy, Map<String, UUID> products,
            Map<String, BigDecimal> stock, Random random, OffsetDateTime now) {
        // One time per sale: every line of a sale is rung up together.
        OffsetDateTime[] times = {at(date, 11, random.nextInt(50), now), at(date, 15, random.nextInt(50), now),
                at(date, 19, random.nextInt(50), now)};
        UUID[] sales = {UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()};
        for (Item item : DemoShopCatalog.ITEMS) {
            boolean slow = item.dailySales().compareTo(BigDecimal.valueOf(5)) < 0;
            if (slow && day % 2 == 1) {
                continue;
            }
            double wanted = item.dailySales().multiply(shop.share).doubleValue() * (slow ? 2 : 1) * busy
                    * (0.75 + random.nextDouble() * 0.5);
            String key = key(shop.floor, item.key());
            BigDecimal quantity = BigDecimal.valueOf(Math.round(wanted)).min(stock.getOrDefault(key, BigDecimal.ZERO))
                    .setScale(0, RoundingMode.FLOOR);
            int slot = random.nextInt(3);
            OffsetDateTime at = times[slot];
            if (quantity.signum() <= 0 || at == null) {
                continue;
            }
            UUID saleId = sales[slot];
            SalePaymentMethod method = DemoSeeder.paymentFor(saleId);
            stockManagementService.stockOut(products.get(item.key()), new StockOutRequest(
                    quantity, item.sellPrice(), null, "PIECE", null, at, null, OutReason.SALE, saleId, null,
                    shop.branch, shop.floor, method, method == SalePaymentMethod.TRANSFER ? shop.account : null),
                    shop.seller);
            written();
            stock.merge(key, quantity.negate(), BigDecimal::add);
        }
    }

    /** Whole packs from the warehouse, enough for Yaba's next {@value #YABA_DAYS} days above its reorder level. */
    private UUID sendToYaba(Shop surulere, Shop yaba, Map<String, UUID> products, Map<String, BigDecimal> stock,
            boolean lastDays, OffsetDateTime at, UUID ownerId) {
        List<TransferRequest.Line> lines = new ArrayList<>();
        Map<String, BigDecimal> moving = new LinkedHashMap<>();
        for (Item item : DemoShopCatalog.ITEMS) {
            if (lastDays && LOW_AT_YABA.contains(item.key())) {
                continue;
            }
            // Sent when what Yaba has wouldn't last above its reorder level until the next delivery is on the shelf
            // (up to five days: Thursday's send, then Monday's, received the morning after - and the last send is left
            // on the way), topped up to a week above that level, in whole packs; a slow seller in a big carton gets one
            // carton that lasts weeks. Then Yaba looks the same whichever day the visitor comes.
            BigDecimal daily = item.dailySales().multiply(YABA_SHARE);
            BigDecimal have = stock.getOrDefault(key(yaba.floor, item.key()), BigDecimal.ZERO);
            BigDecimal level = BigDecimal.valueOf(item.lowStock());
            BigDecimal reorderAt = level.add(daily.multiply(BigDecimal.valueOf(5)));
            if (have.compareTo(reorderAt) > 0) {
                continue;
            }
            BigDecimal wanted = level.add(daily.multiply(BigDecimal.valueOf(YABA_DAYS))).max(reorderAt).subtract(have);
            BigDecimal packs = wanted.divide(item.size(), 0, RoundingMode.CEILING).max(BigDecimal.ONE);
            String warehouseKey = key(surulere.warehouse, item.key());
            BigDecimal pieces = packs.multiply(item.size());
            if (stock.getOrDefault(warehouseKey, BigDecimal.ZERO).compareTo(pieces) < 0) {
                continue;
            }
            lines.add(new TransferRequest.Line(products.get(item.key()), packs, item.packUnit()));
            moving.put(item.key(), pieces);
            stock.merge(warehouseKey, pieces.negate(), BigDecimal::add);
        }
        if (lines.isEmpty()) {
            return null;
        }
        UUID id = transferService.send(new TransferRequest(UUID.randomUUID(), surulere.branch, yaba.branch, at,
                "Sunday (driver)", "+234 800 000 0019", "Yaba's restock", lines, false), ownerId).id();
        written();
        inTransit.put(id, moving);
        return id;
    }

    /** What each transfer on the road carries, in pieces, until it arrives. Emptied at each fill's start. */
    private final Map<UUID, Map<String, BigDecimal>> inTransit = new java.util.concurrent.ConcurrentHashMap<>();

    private void arrive(UUID transferId, Shop yaba, Map<String, BigDecimal> stock) {
        Map<String, BigDecimal> carried = inTransit.remove(transferId);
        if (carried != null) {
            carried.forEach((itemKey, pieces) -> stock.merge(key(yaba.floor, itemKey), pieces, BigDecimal::add));
        }
    }

    private void writeOff(Shop shop, Map<String, UUID> products, Map<String, BigDecimal> stock, Random random,
            OffsetDateTime at) {
        Item item = DemoShopCatalog.ITEMS.get(random.nextInt(DemoShopCatalog.ITEMS.size()));
        String key = key(shop.floor, item.key());
        BigDecimal quantity = BigDecimal.valueOf(1 + random.nextInt(2)).min(stock.getOrDefault(key, BigDecimal.ZERO));
        if (quantity.signum() <= 0) {
            return;
        }
        boolean expired = random.nextInt(3) == 0;
        List<String> notes = expired ? EXPIRED_NOTES : DAMAGED_NOTES;
        stockManagementService.stockOut(products.get(item.key()), new StockOutRequest(
                quantity, null, notes.get(random.nextInt(notes.size())), "PIECE", null, at, null,
                expired ? OutReason.EXPIRED : OutReason.DAMAGED, null, null, shop.branch, shop.floor, null, null),
                shop.recorder);
        written();
        stock.merge(key, quantity.negate(), BigDecimal::add);
    }

    /** A shelf group counted; now and then a piece or two is missing. */
    private void count(Shop shop, String category, Map<String, UUID> products, Map<String, BigDecimal> stock,
            Random random, OffsetDateTime at) {
        for (Item item : DemoShopCatalog.ITEMS) {
            if (!item.category().equals(category)) {
                continue;
            }
            String key = key(shop.floor, item.key());
            BigDecimal have = stock.getOrDefault(key, BigDecimal.ZERO);
            BigDecimal missing = random.nextInt(6) == 0 ? BigDecimal.valueOf(1 + random.nextInt(2)) : BigDecimal.ZERO;
            BigDecimal counted = have.subtract(missing).max(BigDecimal.ZERO);
            stockManagementService.count(products.get(item.key()), new StockCountRequest(counted, at,
                    missing.signum() > 0 ? "Short at the Sunday count" : null, shop.branch, shop.floor), shop.recorder);
            written();
            stock.put(key, counted);
        }
    }

    /** Yaba's held-back items sold down under their level this morning, so Low stock has something to show. */
    private void leaveLow(Shop yaba, Map<String, UUID> products, Map<String, BigDecimal> stock, Random random,
            OffsetDateTime at) {
        UUID saleId = UUID.randomUUID();
        for (String itemKey : LOW_AT_YABA) {
            Item item = DemoShopCatalog.item(itemKey);
            String key = key(yaba.floor, itemKey);
            BigDecimal sold = stock.getOrDefault(key, BigDecimal.ZERO)
                    .subtract(BigDecimal.valueOf(item.lowStock() / 2)).setScale(0, RoundingMode.FLOOR);
            if (sold.signum() <= 0) {
                continue;
            }
            stockManagementService.stockOut(products.get(itemKey), new StockOutRequest(
                    sold, item.sellPrice(), null, "PIECE", null, at, null, OutReason.SALE, saleId, null,
                    yaba.branch, yaba.floor, SalePaymentMethod.TRANSFER, yaba.account), yaba.seller);
            written();
            stock.merge(key, sold.negate(), BigDecimal::add);
        }
    }

    /**
     * Three orders in different states: the branch manager's, waiting for the owner's approval; one sent and due today;
     * one sent and two days late.
     */
    private int addOrders(Shop surulere, Shop yaba, Map<String, UUID> products, Map<String, UUID> suppliers, Staff staff,
            OffsetDateTime now, UUID ownerId) {
        LocalDate today = now.toLocalDate();
        expectedDeliveryService.create(new ExpectedDeliveryRequest(
                suppliers.get("oshodi-drinks"), today.plusDays(2).toString(), null, "For the weekend",
                List.of(line(products, "malt", "4"), line(products, "cola", "6"), line(products, "water", "10")),
                yaba.branch, true, false, null, null, "Students are back - drinks are going fast."), staff.manager());

        ExpectedDeliveryResponse dueToday = expectedDeliveryService.create(order(suppliers.get("mushin-foods"), today,
                surulere.branch, "Weekly food cupboard",
                line(products, "tomato-paste", "4"), line(products, "spaghetti", "6"), line(products, "rice-5kg", "4"),
                line(products, "noodles", "10")), ownerId);
        expectedDeliveryService.markShared(dueToday.id(), ownerId, ExpectedDeliveryService.ShareChannel.WHATSAPP);

        ExpectedDeliveryResponse late = expectedDeliveryService.create(order(suppliers.get("apapa-dairy"), today.plusDays(1),
                surulere.branch, "Milk and cereals",
                line(products, "milk-tin", "3"), line(products, "cornflakes", "2"), line(products, "cocoa", "2")), ownerId);
        expectedDeliveryService.markShared(late.id(), ownerId, ExpectedDeliveryService.ShareChannel.WHATSAPP);

        entityManager.flush();
        jdbc.update("UPDATE expected_deliveries SET created_at = :at WHERE id = :id",
                new MapSqlParameterSource("at", now.minusDays(3)).addValue("id", dueToday.id()));
        jdbc.update("UPDATE expected_deliveries SET created_at = :at, expected_date = :due WHERE id = :id",
                new MapSqlParameterSource("at", now.minusDays(6))
                        .addValue("due", java.sql.Date.valueOf(today.minusDays(2)))
                        .addValue("id", late.id()));
        return 3;
    }

    private static ExpectedDeliveryRequest order(UUID supplierId, LocalDate due, UUID branchId, String note,
            ExpectedDeliveryRequest.Line... lines) {
        return new ExpectedDeliveryRequest(supplierId, due.toString(), null, note, List.of(lines), branchId, true,
                false, null, null, null);
    }

    /** Packs, named with their size the way the order form offers them: "CARTON:40". */
    private static ExpectedDeliveryRequest.Line line(Map<String, UUID> products, String key, String packs) {
        Item item = DemoShopCatalog.item(key);
        BigDecimal unitCost = item.packCost();
        return new ExpectedDeliveryRequest.Line(products.get(key), item.packUnit() + ":" + item.packSize(),
                new BigDecimal(packs), unitCost);
    }

    // -------------------------------------------------------------------------------------------- helpers

    /** Month-end and weekends are busy; Mondays quiet. */
    private static double busyness(LocalDate date) {
        double week = DemoSeeder.busyness(date.getDayOfWeek());
        return date.getDayOfMonth() >= 25 ? week * 1.2 : week;
    }

    private static String key(UUID areaId, String itemKey) {
        return areaId + "|" + itemKey;
    }

    private static MapSqlParameterSource params(UUID clientId) {
        return new MapSqlParameterSource("clientId", clientId);
    }
}
