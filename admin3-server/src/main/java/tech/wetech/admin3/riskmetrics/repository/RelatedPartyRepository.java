package tech.wetech.admin3.riskmetrics.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import tech.wetech.admin3.riskmetrics.model.RelatedParty;

import java.util.List;
import java.util.Optional;

@Repository
public interface RelatedPartyRepository extends JpaRepository<RelatedParty, Long> {

  List<RelatedParty> findByOrgIdAndSubjectHolderNormOrderByIdAsc(Long orgId, String subjectHolderNorm);

  List<RelatedParty> findByOrgIdOrderByIdAsc(Long orgId);

  Optional<RelatedParty> findByIdAndOrgId(Long id, Long orgId);

  List<RelatedParty> findByOrgIdAndSource(Long orgId, String source);

  List<RelatedParty> findByOrgIdAndPartyNameKeyAndSource(Long orgId, String partyNameKey,
                                                         String source);

  List<RelatedParty> findByOrgIdAndSubjectHolderNormAndPartyNameKeyAndSource(
    Long orgId, String subjectHolderNorm, String partyNameKey, String source);

  boolean existsByOrgIdAndPartyNameKeyAndActiveTrue(Long orgId, String partyNameKey);

  @Query("select distinct rp.partyNameKey from RelatedParty rp "
    + "where rp.orgId = :orgId and rp.active = true")
  List<String> findActivePartyKeysByOrgId(@Param("orgId") Long orgId);
}
