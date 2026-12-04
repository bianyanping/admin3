package tech.wetech.admin3.riskmetrics.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import tech.wetech.admin3.riskmetrics.model.RiskReport;

@Repository
public interface RiskReportRepository extends JpaRepository<RiskReport, Long> {
}
