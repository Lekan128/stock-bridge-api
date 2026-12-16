package com.procurepal_services.stock_bridge_api.repository;

import com.procurepal_services.stock_bridge_api.entity.ProductGroup;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ProductGroupRepository extends JpaRepository<ProductGroup, UUID> {

    List<ProductGroup> findAllByClientIdOrderByNameAsc(UUID clientId);

    Optional<ProductGroup> findByIdAndClientId(UUID id, UUID clientId);

    Optional<ProductGroup> findByClientIdAndNameKey(UUID clientId, String nameKey);

    /** Active products per group, for the list's counts: rows of {groupId, count}. */
    @Query("select p.productGroup.id, count(p) from Product p "
            + "where p.clientId = :clientId and p.active = true and p.productGroup is not null "
            + "group by p.productGroup.id")
    List<Object[]> countActiveProductsByGroup(@Param("clientId") UUID clientId);

    /** "Move to another group": every product of one group into another. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Product p set p.productGroup = :to, p.updatedAt = CURRENT_TIMESTAMP "
            + "where p.clientId = :clientId and p.productGroup = :from")
    int moveProducts(@Param("clientId") UUID clientId, @Param("from") ProductGroup from, @Param("to") ProductGroup to);

    /** A renamed group: its products count as changed, so phones holding the catalogue take the new name. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Product p set p.updatedAt = CURRENT_TIMESTAMP where p.clientId = :clientId and p.productGroup = :group")
    int touchProducts(@Param("clientId") UUID clientId, @Param("group") ProductGroup group);

    /** A removed group: its products go back to being on their own (the FK would too; this also marks them changed). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Product p set p.productGroup = null, p.updatedAt = CURRENT_TIMESTAMP "
            + "where p.clientId = :clientId and p.productGroup = :group")
    int releaseProducts(@Param("clientId") UUID clientId, @Param("group") ProductGroup group);

    /** "Put in a group" for ticked products (GADGET_SELLERS_PLAN.md §9.10): each leaves any group it was in. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Product p set p.productGroup = :to, p.updatedAt = CURRENT_TIMESTAMP "
            + "where p.clientId = :clientId and p.id in :ids")
    int placeProducts(@Param("clientId") UUID clientId, @Param("ids") java.util.Collection<UUID> ids, @Param("to") ProductGroup to);

    /** A group's products, for its row on Settings › Groups: id, name, SKU, photo, selling price, active. */
    @Query("select p.id, p.name, p.sku, p.imageUrl, p.unitPrice, p.active from Product p "
            + "where p.clientId = :clientId and p.productGroup = :group order by p.active desc, lower(p.name)")
    java.util.List<Object[]> productsIn(@Param("clientId") UUID clientId, @Param("group") ProductGroup group);

    /** Which of these products are in a group now, and which: id, name, group id, group name. */
    @Query("select p.id, p.name, g.id, g.name from Product p join p.productGroup g "
            + "where p.clientId = :clientId and p.id in :ids order by p.name")
    java.util.List<Object[]> groupsOf(@Param("clientId") UUID clientId, @Param("ids") java.util.Collection<UUID> ids);
}
