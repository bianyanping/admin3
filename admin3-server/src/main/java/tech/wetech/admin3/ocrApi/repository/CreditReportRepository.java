package tech.wetech.admin3.ocrApi.repository;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;
import tech.wetech.admin3.ocrApi.model.CreditReport;

import java.util.Optional;

@Repository
public interface CreditReportRepository extends JpaRepository<CreditReport, Long>,
  JpaSpecificationExecutor<CreditReport> {

  /**
   * 按报告编号查找（判重用）
   */
  Optional<CreditReport> findByReportNo(String reportNo);

  /**
   * 按身份证号查找最近一份
   */
  Optional<CreditReport> findTopByIdNoOrderByReportTimeDesc(String idNo);

  /**
   * 按姓名/企业名称模糊分页查询
   */
  Page<CreditReport> findByNameContaining(String name, Pageable pageable);

  @Query("select count(r) from CreditReport r")
  long countReports();
}
