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
}
