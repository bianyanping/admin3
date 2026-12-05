<template>
  <div class="card risk-metrics-panel" :class="{'is-collapsed': isCardCollapsed('panel')}">
    <div class="card-head">
      <span class="card-title collapse-head" @click="toggleCard('panel')">指标统计</span>
      <span class="card-sub">
        <template v-if="metrics">
          {{ metrics.accountHolder }} · {{ metrics.periodStart }} ~ {{ metrics.periodEnd }}
          · 完整月 {{ metrics.completeMonths }} 个
        </template>
        <template v-else>近 12 个自然月</template>
      </span>
    </div>

    <div class="rm-toolbar">
      <el-date-picker
        v-model="range"
        type="daterange"
        value-format="YYYY-MM-DD"
        start-placeholder="开始日期"
        end-placeholder="结束日期"
        size="small"
        class="rm-range"
        :clearable="true"
        @change="load"
      />
      <el-button size="small" :icon="Refresh" :loading="loading" @click="load">刷新</el-button>
      <el-button
        size="small"
        type="primary"
        :loading="exporting"
        @click="onExport"
      >导出 Excel</el-button>
      <el-button
        size="small"
        type="success"
        :icon="Document"
        :loading="exportingPdf"
        @click="onExportPdf"
      >导出 PDF</el-button>
      <el-button v-if="canManage" size="small" @click="openRelated">关联方</el-button>
      <el-button size="small" @click="openCategory">对手分类</el-button>
      <el-button size="small" @click="openCredit">综合信息</el-button>
    </div>

    <div v-if="metrics" class="rm-meta">
      <span>生成于 {{ (metrics.generatedAt || '').replace('T', ' ').slice(0, 19) }}</span>
      <span class="rm-meta-note">{{ metrics.periodNote }}</span>
    </div>

    <el-alert
      v-for="(warning, index) in metrics?.warnings || []"
      :key="index"
      :title="warning"
      type="warning"
      :closable="false"
      show-icon
      class="rm-warning"
    />

    <div v-if="error" class="rm-error">
      <span>指标统计加载失败：{{ error }}</span>
      <el-button text type="primary" size="small" @click="load">重试</el-button>
    </div>

    <div v-if="metrics" class="rm-sections">
      <div
        v-for="group in metrics.groups"
        :key="group.code"
        class="rm-section"
        :class="{'is-collapsed': isCardCollapsed('rm-' + group.code)}"
      >
        <div class="rm-section-head">
          <span class="rm-group-title collapse-head" @click="toggleCard('rm-' + group.code)">
            {{ group.name }}
          </span>
          <el-tag size="small" effect="plain" class="rm-group-count">{{ group.metrics.length }} 项</el-tag>
          <el-tag
            v-if="levelCount(group, 'DANGER')"
            size="small"
            type="danger"
            class="rm-group-count"
          >高风险 {{ levelCount(group, 'DANGER') }}</el-tag>
          <el-tag
            v-if="levelCount(group, 'WARN')"
            size="small"
            type="warning"
            class="rm-group-count"
          >关注 {{ levelCount(group, 'WARN') }}</el-tag>
        </div>
        <el-table :data="group.metrics" size="small" class="rm-table collapse-body" :show-header="true">
          <el-table-column prop="code" label="编码" width="72" />
          <el-table-column prop="name" label="指标" width="180" />
          <el-table-column label="数值" min-width="230">
            <template #default="{ row }">
              <span class="rm-value" :class="levelClass(row.level)">{{ row.valueText || '--' }}</span>
              <el-tag size="small" :type="levelTagType(row.level)" class="rm-level">
                {{ levelLabel(row.level) }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="note" label="口径说明" min-width="280" show-overflow-tooltip />
          <el-table-column label="操作" width="150">
            <template #default="{ row }">
              <el-button
                v-if="row.items && row.items.length"
                text
                type="primary"
                size="small"
                @click="showItems(row)"
              >明细</el-button>
              <el-button
                v-if="drillType(row.code)"
                text
                size="small"
                @click="openDetails(row)"
              >下钻</el-button>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </div>

    <!-- 指标明细 -->
    <el-dialog v-model="itemsVisible" :title="itemsTitle" width="820px" append-to-body>
      <el-table :data="itemsRows" size="small" max-height="480">
        <el-table-column prop="name" label="名称" min-width="170" show-overflow-tooltip />
        <el-table-column label="收入" width="140" align="right">
          <template #default="{ row }">{{ row.income == null ? '--' : formatCny(row.income) }}</template>
        </el-table-column>
        <el-table-column label="支出" width="140" align="right">
          <template #default="{ row }">{{ row.expense == null ? '--' : formatCny(row.expense) }}</template>
        </el-table-column>
        <el-table-column prop="count" label="笔数/个数" width="100" align="right" />
        <el-table-column label="金额/指数" width="140" align="right">
          <template #default="{ row }">
            {{ row.amount == null ? '--' : (row.amount < 10 && row.amount > -10 ? row.amount : formatCny(row.amount)) }}
          </template>
        </el-table-column>
        <el-table-column prop="extra" label="说明" min-width="140" show-overflow-tooltip />
      </el-table>
    </el-dialog>

    <!-- 指标下钻 -->
    <el-dialog v-model="detailsVisible" :title="detailsTitle" width="900px" append-to-body>
      <el-table :data="detailsRows" size="small" max-height="480">
        <el-table-column prop="transDate" label="日期" width="110" />
        <el-table-column prop="transTime" label="时间" width="90" />
        <el-table-column prop="direction" label="方向" width="70" />
        <el-table-column label="金额" width="140" align="right">
          <template #default="{ row }">{{ formatCny(row.amount) }}</template>
        </el-table-column>
        <el-table-column prop="counterpartyName" label="交易对手" min-width="160" show-overflow-tooltip />
        <el-table-column prop="summary" label="摘要" min-width="180" show-overflow-tooltip />
        <el-table-column prop="accountHolder" label="户名" min-width="120" show-overflow-tooltip />
      </el-table>
      <el-pagination
        v-model:current-page="detailsPage"
        :page-size="detailsSize"
        :total="detailsTotal"
        layout="total, prev, pager, next"
        class="rm-pagination"
        @current-change="loadDetails"
      />
    </el-dialog>

    <!-- 关联方 -->
    <el-drawer v-model="relatedVisible" title="关联方名单" size="820px" append-to-body>
      <el-form :inline="true" size="small" class="rm-inline-form">
        <el-form-item label="关联方">
          <el-input v-model="relatedForm.partyName" placeholder="法人/股东/亲属/关联公司" />
        </el-form-item>
        <el-form-item label="关系">
          <el-select v-model="relatedForm.relationType" style="width: 130px">
            <el-option v-for="item in relationTypes" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="证件号">
          <el-input v-model="relatedForm.idNo" placeholder="可选" />
        </el-form-item>
        <el-form-item label="账号">
          <el-input v-model="relatedForm.accountNo" placeholder="可选" />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :loading="saving" @click="createRelated">新增</el-button>
        </el-form-item>
      </el-form>
      <el-table :data="relatedRows" size="small" max-height="520">
        <el-table-column prop="partyName" label="关联方" min-width="160" />
        <el-table-column label="关系" width="110">
          <template #default="{ row }">{{ relationLabel(row.relationType) }}</template>
        </el-table-column>
        <el-table-column prop="idNo" label="证件号" width="170" show-overflow-tooltip />
        <el-table-column prop="accountNo" label="账号" width="150" show-overflow-tooltip />
        <el-table-column prop="remark" label="备注" min-width="120" show-overflow-tooltip />
        <el-table-column label="操作" width="90">
          <template #default="{ row }">
            <el-button text type="danger" size="small" @click="removeRelated(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-drawer>

    <!-- 对手分类 -->
    <el-drawer v-model="categoryVisible" title="交易对手经营属性分类" size="900px" append-to-body>
      <div class="rm-inline-form">
        <el-select v-model="categoryFilter" size="small" clearable placeholder="全部分类" style="width: 160px" @change="searchCategories">
          <el-option v-for="(label, value) in categoryLabels" :key="value" :label="label" :value="value" />
        </el-select>
        <el-input v-model="categoryKeyword" size="small" placeholder="对手名称" style="width: 200px" @change="searchCategories" />
        <el-button size="small" @click="searchCategories">查询</el-button>
      </div>
      <el-table v-loading="categoryLoading" :data="categoryRows" size="small" max-height="520">
        <el-table-column prop="displayName" label="对手名称" min-width="200" show-overflow-tooltip />
        <el-table-column prop="txnCount" label="交易笔数" width="90" align="right" />
        <el-table-column label="分类" width="220">
          <template #default="{ row }">
            <el-select
              v-if="canManage"
              :model-value="row.category"
              size="small"
              @change="(value: string) => changeCategory(row, value)"
            >
              <el-option v-for="(label, value) in categoryLabels" :key="value" :label="label" :value="value" />
            </el-select>
            <el-tag v-else size="small">{{ row.categoryLabel }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="来源" width="100">
          <template #default="{ row }">{{ row.categorySource === 'MANUAL' ? '人工' : '自动' }}</template>
        </el-table-column>
      </el-table>
      <el-pagination
        v-model:current-page="categoryPage"
        :page-size="categorySize"
        :total="categoryTotal"
        layout="total, prev, pager, next"
        class="rm-pagination"
        @current-change="loadCategories"
      />
    </el-drawer>

    <!-- 综合信息 -->
    <el-drawer v-model="creditVisible" title="综合信息" size="900px" append-to-body>
      <div class="rm-inline-form" v-if="canManage">
        <input ref="creditFileInput" type="file" accept="application/pdf" class="rm-file" @change="onCreditFile" />
        <el-input v-model="creditPassword" size="small" placeholder="PDF 密码（可选）" style="width: 180px" />
        <el-button size="small" type="primary" :loading="uploading" @click="uploadCredit">上传解析</el-button>
      </div>
      <div v-if="creditSummary?.available" class="rm-credit-summary">
        <div>
          主体：<b>{{ creditSummary.name || '--' }}</b>
          <el-tag size="small" effect="plain" class="rm-group-count">
            {{ creditSummary.reportType === 'CORP' ? '企业综合信息' : '个人综合信息' }}
          </el-tag>
        </div>
        <template v-if="creditSummary.reportType === 'CORP'">
          <div>贷款余额：<b>{{ formatCny(creditSummary.loanBalance) }}</b></div>
          <div>担保余额：<b>{{ formatCny(creditSummary.guaranteeBalance) }}</b></div>
          <div>关注类余额：<b>{{ formatCny(creditSummary.attentionBalance) }}</b></div>
          <div>不良类余额：<b>{{ formatCny(creditSummary.badBalance) }}</b></div>
          <div>逾期/关注账户：<b>{{ creditSummary.overdueCount ?? 0 }}</b> 个</div>
        </template>
        <template v-else>
          <div>信用卡已用：<b>{{ formatCny(creditSummary.cardUsed) }}</b></div>
          <div>贷款余额：<b>{{ formatCny(creditSummary.loanBalance) }}</b></div>
          <div>担保余额：<b>{{ formatCny(creditSummary.guaranteeBalance) }}</b></div>
          <div>逾期账户：<b>{{ creditSummary.overdueCount ?? 0 }}</b> 个</div>
          <div>查询次数：近 1 月 {{ creditSummary.query1m ?? 0 }} / 3 月 {{ creditSummary.query3m ?? 0 }} / 6 月 {{ creditSummary.query6m ?? 0 }}</div>
        </template>
      </div>
      <div v-else class="rm-drawer-tip">该户名暂无综合信息，上传后 X02–X05 指标即可用。</div>
      <el-table :data="creditRows" size="small" max-height="420" @row-click="showCreditDetail">
        <el-table-column label="类型" width="120">
          <template #default="{ row }">
            {{ row.reportType === 'CORP' ? '企业综合信息' : '个人综合信息' }}
          </template>
        </el-table-column>
        <el-table-column prop="reportNo" label="报告编号" min-width="170" show-overflow-tooltip />
        <el-table-column prop="reportTime" label="报告时间" width="170" />
        <el-table-column prop="name" label="姓名/企业名称" min-width="150" show-overflow-tooltip />
        <el-table-column prop="loanCount" label="贷款/账户" width="100" align="right" />
        <el-table-column prop="creditCardCount" label="信用卡" width="80" align="right" />
        <el-table-column prop="createUser" label="上传人" width="100" />
      </el-table>
      <el-dialog v-model="creditDetailVisible" title="综合信息明细" width="1100px" append-to-body>
        <el-table :data="creditDetailItems" size="small" max-height="500">
          <el-table-column prop="itemType" label="类型" width="120" />
          <el-table-column prop="orgName" label="机构" min-width="180" show-overflow-tooltip />
          <el-table-column prop="productType" label="业务种类" width="130" show-overflow-tooltip />
          <el-table-column prop="openDate" label="开立/查询" width="110" />
          <el-table-column label="到期/结清" width="110">
            <template #default="{ row }">{{ row.closeDate || row.expiryDate || '--' }}</template>
          </el-table-column>
          <el-table-column label="金额" width="120" align="right">
            <template #default="{ row }">{{ row.amount == null ? '--' : formatCny(row.amount) }}</template>
          </el-table-column>
          <el-table-column label="余额/已用" width="120" align="right">
            <template #default="{ row }">
              {{ (row.balance ?? row.usedAmount) == null ? '--' : formatCny(row.balance ?? row.usedAmount) }}
            </template>
          </el-table-column>
          <el-table-column prop="riskClass" label="五级分类" width="90" />
          <el-table-column prop="status" label="状态" width="110" />
          <el-table-column prop="rawSentence" label="原文" min-width="200" show-overflow-tooltip />
        </el-table>
      </el-dialog>
    </el-drawer>

  </div>
</template>

<script setup lang="ts">
import {computed, onMounted, reactive, ref, watch} from 'vue';
import {ElMessage, ElMessageBox} from 'element-plus';
import {Document, Refresh} from '@element-plus/icons-vue';
import {
  createRelatedParty,
  deleteRelatedParty,
  exportRiskReport,
  exportRiskReportPdf,
  getCreditReport,
  getCreditSummary,
  getRiskMetricDetails,
  getRiskMetrics,
  listCounterpartyCategories,
  listCreditReports,
  listRelatedParties,
  readBlobErrorMessage,
  saveBlob,
  updateCounterpartyCategory,
  uploadCreditReport
} from '../api/bankStatement';
import type {
  CreditReportRow,
  CreditReportSummary,
  RelatedPartyRow,
  RiskMetricGroup,
  RiskMetricItem,
  RiskMetricsResponse,
  RiskMetricView
} from '../api/bankStatement';
import {formatCny} from '../utils/money';
import {useBasicStore} from '../store/basic';
import {useCardCollapse} from '../composables/useCardCollapse';

const props = defineProps<{ holder: string }>();

const basicStore = useBasicStore();
const permissions = computed<string[]>(() => (basicStore.userinfo?.permissions as string[]) || []);
const can = (permission: string) => permissions.value.includes('*') || permissions.value.includes(permission);
const canManage = computed(() => can('risk:counterparty:manage'));

const range = ref<[string, string] | null>(null);
const loading = ref(false);
const exporting = ref(false);
const exportingPdf = ref(false);
const metrics = ref<RiskMetricsResponse | null>(null);
const error = ref('');
// 面板与各维度小节的折叠状态按分析页记忆，复用统一折叠实现
const {isCardCollapsed, toggleCard} = useCardCollapse('BANK_ANALYSIS_RISK_METRICS_COLLAPSED');

const relationTypes = [
  {value: 'LEGAL_PERSON', label: '法人'},
  {value: 'SHAREHOLDER', label: '股东'},
  {value: 'CONTROLLER', label: '实控人'},
  {value: 'RELATIVE', label: '亲属'},
  {value: 'RELATED_COMPANY', label: '关联公司'},
  {value: 'OTHER', label: '其他'}
];

const relationLabel = (value?: string) =>
  relationTypes.find((item) => item.value === value)?.label || '其他';

const levelLabel = (level: string) => {
  if (level === 'DANGER') return '高风险';
  if (level === 'WARN') return '关注';
  if (level === 'UNKNOWN') return '数据不足';
  return '正常';
};
const levelTagType = (level: string) => {
  if (level === 'DANGER') return 'danger';
  if (level === 'WARN') return 'warning';
  if (level === 'UNKNOWN') return 'info';
  return 'success';
};
const levelClass = (level: string) => {
  if (level === 'DANGER') return 'is-danger';
  if (level === 'WARN') return 'is-warn';
  if (level === 'UNKNOWN') return 'is-unknown';
  return '';
};
const levelCount = (group: RiskMetricGroup, level: string) =>
  group.metrics.filter((metric) => metric.level === level).length;

const query = () => ({
  accountHolder: props.holder,
  startDate: range.value?.[0] || undefined,
  endDate: range.value?.[1] || undefined
});

const load = async () => {
  if (!props.holder) {
    metrics.value = null;
    return;
  }
  loading.value = true;
  error.value = '';
  try {
    const res: any = await getRiskMetrics(query());
    metrics.value = (res.data || null) as RiskMetricsResponse;
  } catch (e: any) {
    error.value = e?.message || '请稍后重试';
  } finally {
    loading.value = false;
  }
};

const onExport = async () => {
  if (!props.holder) return;
  exporting.value = true;
  try {
    const response = await exportRiskReport(query());
    saveBlob(response, `指标统计_${props.holder}.xlsx`);
  } catch (e: any) {
    ElMessage.error(await readBlobErrorMessage(e) || '导出失败');
  } finally {
    exporting.value = false;
  }
};

const onExportPdf = async () => {
  if (!props.holder) return;
  exportingPdf.value = true;
  try {
    const response = await exportRiskReportPdf(query());
    saveBlob(response, `指标统计_${props.holder}.pdf`);
  } catch (e: any) {
    ElMessage.error(await readBlobErrorMessage(e) || '导出 PDF 失败');
  } finally {
    exportingPdf.value = false;
  }
};

// ==================== 明细 / 下钻 ====================

const itemsVisible = ref(false);
const itemsTitle = ref('');
const itemsRows = ref<RiskMetricItem[]>([]);

const showItems = (row: RiskMetricView) => {
  itemsTitle.value = `${row.name}（${row.code}）明细`;
  itemsRows.value = row.items || [];
  itemsVisible.value = true;
};

const drillType = (code: string): 'INCOME' | 'EXPENSE' | 'LARGE' | 'INTEGRAL' | 'NIGHT' | 'CASH' | null => {
  if (['A01', 'R12'].includes(code)) return 'LARGE';
  if (['A02', 'A14'].includes(code)) return 'CASH';
  if (['A04', 'B06'].includes(code)) return 'INTEGRAL';
  if (['A05', 'B07'].includes(code)) return 'NIGHT';
  if (code === 'R05') return 'INCOME';
  if (['B02', 'D09'].includes(code)) return 'EXPENSE';
  return null;
};

const detailsVisible = ref(false);
const detailsTitle = ref('');
const detailsRows = ref<any[]>([]);
const detailsTotal = ref(0);
const detailsPage = ref(1);
const detailsSize = 20;
let detailsType: string | null = null;

const openDetails = (row: RiskMetricView) => {
  detailsType = drillType(row.code);
  if (!detailsType) return;
  detailsTitle.value = `${row.name}（${row.code}）逐笔明细`;
  detailsPage.value = 1;
  detailsVisible.value = true;
  loadDetails();
};

const loadDetails = async () => {
  if (!detailsType || !props.holder) return;
  try {
    const result: any = await getRiskMetricDetails({
      accountHolder: props.holder,
      startDate: range.value?.[0] || undefined,
      endDate: range.value?.[1] || undefined,
      type: detailsType as any,
      page: detailsPage.value,
      size: detailsSize
    });
    detailsRows.value = result.data?.items || [];
    detailsTotal.value = result.data?.total || 0;
  } catch (e: any) {
    ElMessage.error(e?.message || '明细加载失败');
  }
};

// ==================== 关联方 ====================

const saving = ref(false);
const relatedVisible = ref(false);
const relatedRows = ref<RelatedPartyRow[]>([]);
const relatedForm = reactive({
  partyName: '',
  relationType: 'LEGAL_PERSON',
  idNo: '',
  accountNo: '',
  remark: ''
});

const loadRelated = async () => {
  if (!props.holder) return;
  try {
    const res: any = await listRelatedParties({subjectHolder: props.holder});
    relatedRows.value = (res.data || []) as RelatedPartyRow[];
  } catch (e: any) {
    ElMessage.error(e?.message || '关联方加载失败');
  }
};

const openRelated = () => {
  relatedVisible.value = true;
  loadRelated();
};

const createRelated = async () => {
  if (!relatedForm.partyName.trim()) {
    ElMessage.warning('请填写关联方名称');
    return;
  }
  saving.value = true;
  try {
    await createRelatedParty({subjectHolder: props.holder, ...relatedForm});
    relatedForm.partyName = '';
    relatedForm.idNo = '';
    relatedForm.accountNo = '';
    relatedForm.remark = '';
    ElMessage.success('已新增关联方');
    await loadRelated();
    await load();
  } catch (e: any) {
    ElMessage.error(e?.message || '新增失败');
  } finally {
    saving.value = false;
  }
};

const removeRelated = async (row: RelatedPartyRow) => {
  try {
    await ElMessageBox.confirm(`确认删除关联方「${row.partyName}」？`, '提示', {type: 'warning'});
  } catch {
    return;
  }
  try {
    await deleteRelatedParty(row.id);
    ElMessage.success('已删除');
    await loadRelated();
    await load();
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败');
  }
};

// ==================== 对手分类 ====================

const categoryVisible = ref(false);
const categoryLabels = ref<Record<string, string>>({});
const categoryRows = ref<any[]>([]);
const categoryFilter = ref('');
const categoryKeyword = ref('');
const categoryLoading = ref(false);
const categoryTotal = ref(0);
const categoryPage = ref(1);
const categorySize = 20;

const loadCategories = async () => {
  if (!props.holder) return;
  categoryLoading.value = true;
  try {
    const result: any = await listCounterpartyCategories({
      accountHolder: props.holder,
      category: categoryFilter.value || undefined,
      keyword: categoryKeyword.value || undefined,
      page: categoryPage.value,
      size: categorySize
    });
    categoryLabels.value = result.data?.categories || {};
    categoryRows.value = result.data?.rows || [];
    categoryTotal.value = result.data?.total || 0;
  } catch (e: any) {
    ElMessage.error(e?.message || '对手分类加载失败');
  } finally {
    categoryLoading.value = false;
  }
};

const searchCategories = () => {
  categoryPage.value = 1;
  loadCategories();
};

const openCategory = () => {
  categoryVisible.value = true;
  categoryPage.value = 1;
  loadCategories();
};

const changeCategory = async (row: any, category: string) => {
  try {
    await updateCounterpartyCategory(row.nameKey, category, row.displayName, props.holder);
    ElMessage.success('分类已更新');
    await loadCategories();
    await load();
  } catch (e: any) {
    ElMessage.error(e?.message || '分类更新失败');
  }
};

// ==================== 征信 ====================

const creditVisible = ref(false);
const creditRows = ref<CreditReportRow[]>([]);
const creditSummary = ref<CreditReportSummary | null>(null);
const creditFileInput = ref<HTMLInputElement | null>(null);
const creditFile = ref<File | null>(null);
const creditPassword = ref('');
const uploading = ref(false);
const creditDetailVisible = ref(false);
const creditDetailItems = ref<any[]>([]);

const loadCredit = async () => {
  if (!props.holder) return;
  try {
    const rowsRes: any = await listCreditReports({name: props.holder});
    creditRows.value = (rowsRes?.data?.content || []) as CreditReportRow[];
    const summaryRes: any = await getCreditSummary(props.holder);
    creditSummary.value = (summaryRes?.data || null) as CreditReportSummary | null;
  } catch (e: any) {
    ElMessage.error(e?.message || '综合信息加载失败');
  }
};

const openCredit = () => {
  creditVisible.value = true;
  loadCredit();
};

const onCreditFile = (event: Event) => {
  const input = event.target as HTMLInputElement;
  creditFile.value = input.files?.[0] || null;
};

const uploadCredit = async () => {
  if (!creditFile.value) {
    ElMessage.warning('请选择 PDF 文件');
    return;
  }
  uploading.value = true;
  try {
    const res: any = await uploadCreditReport(creditFile.value, creditPassword.value || undefined);
    const result: any = res?.data || {};
    if (result?.duplicated) {
      ElMessage.warning(result.message || '报告已存在');
    } else {
      const typeLabel = result?.reportType === 'CORP' ? '企业' : '个人';
      ElMessage.success(`${typeLabel}报告已解析入库：${result?.name || ''}，明细 ${result?.itemCount ?? 0} 条`);
    }
    creditFile.value = null;
    if (creditFileInput.value) {
      creditFileInput.value.value = '';
    }
    await loadCredit();
    await load();
  } catch (e: any) {
    ElMessage.error(e?.message || '上传解析失败');
  } finally {
    uploading.value = false;
  }
};

const showCreditDetail = async (row: CreditReportRow) => {
  try {
    const res: any = await getCreditReport(row.id);
    creditDetailItems.value = res?.data?.items || [];
    creditDetailVisible.value = true;
  } catch (e: any) {
    ElMessage.error(e?.message || '明细加载失败');
  }
};

watch(() => props.holder, () => {
  load();
  if (categoryVisible.value) {
    categoryPage.value = 1;
    loadCategories();
  }
});

onMounted(load);
</script>

<style scoped>
.risk-metrics-panel {
  margin: 12px 0;
  padding: 10px 12px;
  border: 1px solid #ebeef5;
  border-radius: 6px;
  background: #fff;
}

.card-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  margin-bottom: 0;
}

.card-title {
  font-size: 15px;
  font-weight: 600;
  color: #303133;
  flex: none;
  white-space: nowrap;
}

.card-sub {
  font-size: 12px;
  color: #909399;
}

.rm-section {
  margin-top: 8px;
  padding-top: 8px;
  border-top: 1px solid #f0f2f5;
}

.rm-section-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  margin-bottom: 4px;
}

.rm-toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 8px;
}

.rm-range {
  max-width: 260px;
}

.rm-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 14px;
  margin: 4px 0 8px;
  font-size: 12px;
  color: #909399;
}

.rm-meta-note {
  color: #b1b3b8;
}

.rm-warning {
  margin-bottom: 6px;
}

.rm-error {
  display: flex;
  align-items: center;
  gap: 10px;
  color: #f56c6c;
  font-size: 13px;
  padding: 6px 0;
}

.rm-group-title {
  font-weight: 600;
  margin-right: 8px;
}

.rm-group-count {
  margin-right: 6px;
}

.rm-value {
  font-weight: 600;
  margin-right: 6px;
}

.rm-value.is-danger {
  color: #f56c6c;
}

.rm-value.is-warn {
  color: #e6a23c;
}

.rm-value.is-unknown {
  color: #909399;
  font-weight: 400;
}

.rm-table :deep(.el-table__cell) {
  padding: 4px 0;
}

.rm-pagination {
  margin-top: 10px;
  justify-content: flex-end;
}

.rm-drawer-tip {
  font-size: 12px;
  color: #909399;
  margin-bottom: 10px;
}

.rm-inline-form {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 10px;
}

.rm-credit-summary {
  display: flex;
  flex-wrap: wrap;
  gap: 16px;
  font-size: 13px;
  padding: 8px 10px;
  background: #f5f7fa;
  border-radius: 4px;
  margin-bottom: 10px;
}

.rm-file {
  font-size: 12px;
}
</style>
