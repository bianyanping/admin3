package tech.wetech.admin3.riskmetrics.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import tech.wetech.admin3.riskmetrics.model.RiskMetricConfig;

import java.util.List;

@Repository
public interface RiskMetricConfigRepository extends JpaRepository<RiskMetricConfig, Long> {

  List<RiskMetricConfig> findByOrgIdOrderByIdAsc(Long orgId);

  List<RiskMetricConfig> findByOrgIdAndProductCodeOrderByIdAsc(Long orgId, String productCode);
}
