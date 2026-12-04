package com.oms.module.website.repository;

import com.oms.module.website.entity.WebProductLink;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface WebProductLinkRepository extends JpaRepository<WebProductLink, Long> {

    Optional<WebProductLink> findByVariantId(Long variantId);

    Optional<WebProductLink> findByWooProductIdAndWooVariationId(Long wooProductId, Long wooVariationId);

    List<WebProductLink> findByVariantIdIn(Collection<Long> variantIds);
}
