package tech.wetech.admin3.riskmetrics.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import tech.wetech.admin3.riskmetrics.model.RiskMetricSnapshot;

import java.time.LocalDate;
import java.util.List;

@Repository
public interface RiskMetricSnapshotRepository extends JpaRepository<RiskMetricSnapshot, Long> {

  List<RiskMetricSnapshot> findByOrgIdAndHolderNormAndPeriodStartAndPeriodEnd(
    Long orgId, String holderNorm, LocalDate periodStart, LocalDate periodEnd);
}
