<template>
  <div class="page">
    <div class="risk-head">
      <div class="risk-head-main">
        <span class="risk-title">个人标记库</span>
        <span class="card-sub" v-if="summary && canViewCounterparty">
          往来对象由 {{ summary.counterpartyTotal }} 条记录收录 · 日常消费类过滤
          {{ summary.consumerCount }} 条 · 户名 {{ summary.customerCount }} 个
          <template v-if="summary.syncTime"> · 收录时间 {{ summary.syncTime }}</template>
        </span>
      </div>
      <div class="risk-head-ops">
        <el-button v-if="canViewRisk" :icon="DataAnalysis" @click="tagStatsVisible = true">标签统计</el-button>
        <el-button v-if="canManageCounterparty" :icon="RefreshRight" :loading="syncing" @click="handleSync">重建对象名录</el-button>
      </div>
    </div>

    <el-tabs v-model="activeTab" class="risk-tabs" @tab-change="onTabChange">
      <!-- ==================== ① 出资方名录 ==================== -->
      <el-tab-pane v-if="canViewFunder" label="出资方名录" name="funder">
        <div class="handle-box">
          <el-input
            v-model="funderQuery.keyword"
            placeholder="往来对象名称 / 卡号"
            class="handle-input"
            clearable
            @keyup.enter="searchFunders"
          ></el-input>
          <el-button type="primary" :icon="Search" @click="searchFunders">搜索</el-button>
          <el-button v-if="canViewCounterparty" type="warning" :icon="Pointer" @click="goCounterparty">去往来对象名录标记</el-button>
          <span class="card-sub">共 {{ funderTotal }} 个外部出资方（手工标记）</span>
        </div>

        <el-table :data="funderRows" border size="small" class="table" v-loading="funderLoading">
          <el-table-column label="往来对象名称" min-width="200">
            <template #default="{ row }">
              <span class="name-line">{{ row.displayName }}</span>
              <RiskTags :tags="row.tags" />
            </template>
          </el-table-column>
          <el-table-column label="卡号 / 账号" min-width="190">
            <template #default="{ row }">
              <span class="mono">{{ row.accountNos || '--' }}</span>
            </template>
          </el-table-column>
          <el-table-column prop="txnCount" label="笔数" width="80" align="right"></el-table-column>
          <el-table-column label="收入 / 支出" min-width="150" align="right">
            <template #default="{ row }">
              <div class="income"><MoneyText :value="row.incomeTotal" />（{{ row.incomeCount }} 笔）</div>
              <div class="expense"><MoneyText :value="row.expenseTotal" />（{{ row.expenseCount }} 笔）</div>
            </template>
          </el-table-column>
          <el-table-column label="最近往来" width="105">
            <template #default="{ row }">{{ row.lastDate || '--' }}</template>
          </el-table-column>
          <el-table-column label="操作" width="100" align="center" fixed="right">
            <template #default="{ row }">
              <el-button v-if="canManageFunder" text type="danger" size="small" @click="handleUnmarkFunder(row)">解除出资方</el-button>
              <span v-else class="muted">--</span>
            </template>
          </el-table-column>
        </el-table>
        <el-empty
          v-if="!funderLoading && funderRows.length === 0"
          description="暂无外部出资方；可在「往来对象名录」页对任意往来对象打「外部出资方」标记"
        ></el-empty>

        <div class="pagination">
          <el-pagination
            background
            layout="total, prev, pager, next"
            :current-page="funderQuery.page"
            :page-size="funderQuery.size"
            :total="funderTotal"
            @current-change="onFunderPage"
          ></el-pagination>
        </div>
      </el-tab-pane>

      <!-- ==================== ② 重点关注名单 ==================== -->
      <el-tab-pane v-if="canViewBlacklist" label="重点关注名单" name="blacklist">
        <div class="handle-box">
          <el-input
            v-model="customerKeyword"
            placeholder="户名"
            class="handle-input"
            clearable
            @keyup.enter="loadCustomers"
          ></el-input>
          <el-button type="primary" :icon="Search" @click="loadCustomers">搜索</el-button>
          <span class="card-sub">
            共 {{ customers.length }} 个户名 · 重点关注 {{ blacklistCount }} 个 ·
            标记对象是户名，不是往来对象
          </span>
        </div>

        <el-table :data="customers" border size="small" class="table" v-loading="customerLoading">
          <el-table-column label="户名" min-width="200">
            <template #default="{ row }">
              <span class="name-line">{{ row.name }}</span>
              <RiskTags :tags="row.tags" />
            </template>
          </el-table-column>
          <el-table-column prop="accountCount" label="账户数" width="90" align="right"></el-table-column>
          <el-table-column prop="statementCount" label="账单数" width="100" align="right"></el-table-column>
          <el-table-column prop="transactionCount" label="明细笔数" width="100" align="right"></el-table-column>
          <el-table-column label="账期" min-width="190">
            <template #default="{ row }">{{ row.firstDate || '--' }} ~ {{ row.lastDate || '--' }}</template>
          </el-table-column>
          <el-table-column label="操作" width="240" align="center" fixed="right">
            <template #default="{ row }">
              <template v-if="canManageBlacklist">
                <el-button
                  v-if="!hasTag(row.tags, 'BLACKLIST_CUSTOMER')"
                  text
                  type="danger"
                  size="small"
                  @click="markCustomer(row)"
                >标记重点关注</el-button>
                <el-button v-else text type="primary" size="small" @click="unmarkCustomer(row)">解除</el-button>
                <el-button text type="primary" size="small" @click="openTagDialog('CUSTOMER', row)">标签</el-button>
              </template>
              <span v-else class="muted">--</span>
            </template>
          </el-table-column>
        </el-table>
        <el-empty v-if="!customerLoading && customers.length === 0" description="暂无户名数据"></el-empty>
      </el-tab-pane>

      <!-- ==================== ③ 往来对象名录 ==================== -->
      <el-tab-pane v-if="canViewCounterparty" label="往来对象名录" name="counterparty">
        <el-row :gutter="12" class="risk-stats" v-if="summary">
          <el-col :xs="12" :sm="12" :md="6">
            <div class="stat-card">
              <div class="stat-label">收录对象</div>
              <div class="stat-value">{{ summary.counterpartyTotal }}</div>
              <div class="stat-sub">名称 + 卡号/账号，按名称归并</div>
            </div>
          </el-col>
          <el-col :xs="12" :sm="12" :md="6">
            <div class="stat-card">
              <div class="stat-label">保留对象</div>
              <div class="stat-value income">{{ summary.keptCount }}</div>
              <div class="stat-sub">个人 / 公司类名称</div>
            </div>
          </el-col>
          <el-col :xs="12" :sm="12" :md="6">
            <div class="stat-card">
              <div class="stat-label">日常消费类已过滤</div>
              <div class="stat-value expense">{{ summary.consumerCount }}</div>
              <div class="stat-sub">涉及 {{ summary.consumerTxnCount }} 笔记录</div>
            </div>
          </el-col>
          <el-col :xs="12" :sm="12" :md="6">
            <div class="stat-card">
              <div class="stat-label">过滤规则</div>
              <div class="stat-value">{{ summary.ruleCount }}</div>
              <div class="stat-sub">关键词 / 名单，可增删启停</div>
            </div>
          </el-col>
        </el-row>

        <div class="exclude-bar" v-if="summary">
          <div class="exclude-line">
            <span class="exclude-label">过滤规则</span>
            <el-tag
              v-for="rule in summary.rules.slice(0, 8)"
              :key="rule.keyword + rule.matchType"
              size="small"
              type="info"
              class="rule-chip"
              disable-transitions
            >{{ rule.keyword }}<span class="chip-count">{{ rule.count }}</span></el-tag>
            <span class="muted" v-if="summary.rules.length === 0">未配置过滤规则</span>
          </div>
          <div class="exclude-line">
            <span class="exclude-label">过滤示例</span>
            <span class="card-sub">{{ summary.consumerSamples.join('、') || '--' }}</span>
            <el-button
              v-if="canManageCounterparty"
              text
              type="primary"
              size="small"
              class="rule-config-btn"
              @click="openRuleDrawer"
            >
              过滤规则配置
            </el-button>
          </div>
        </div>

        <div class="handle-box">
          <el-input
            v-model="cpQuery.keyword"
            placeholder="往来对象名称 / 卡号"
            class="handle-input"
            clearable
            @keyup.enter="searchCounterparties"
          ></el-input>
          <el-select v-model="cpQuery.consumer" class="handle-select" @change="searchCounterparties">
            <el-option label="仅看保留对象" value="EXCLUDE"></el-option>
            <el-option label="全部（含消费型）" value="INCLUDE"></el-option>
            <el-option label="仅看消费型" value="ONLY"></el-option>
          </el-select>
          <el-button type="primary" :icon="Search" @click="searchCounterparties">搜索</el-button>
          <span class="card-sub">共 {{ cpTotal }} 条 · 服务端分页，按名称/卡号搜索</span>
        </div>

        <el-table
          :data="cpRows"
          border
          size="small"
          class="table"
          v-loading="cpLoading"
          @sort-change="onSortChange"
        >
          <el-table-column label="往来对象名称" min-width="210">
            <template #default="{ row }">
              <span class="name-line">{{ row.displayName }}</span>
              <RiskTags :tags="row.tags" />
              <el-tag v-if="row.consumer" size="small" type="info" class="consumer-tag" disable-transitions>
                消费型·{{ row.consumerRules }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="卡号 / 账号" min-width="180">
            <template #default="{ row }">
              <span class="mono">{{ row.accountNos || '--' }}</span>
              <div class="sub" v-if="row.accountCount > 1">{{ row.accountCount }} 个账号</div>
            </template>
          </el-table-column>
          <el-table-column prop="txnCount" label="笔数" width="82" align="right" sortable="custom"></el-table-column>
          <el-table-column prop="incomeTotal" label="收入" width="130" align="right" sortable="custom">
            <template #default="{ row }">
              <div class="income"><MoneyText :value="row.incomeTotal" /></div>
              <div class="sub">{{ row.incomeCount }} 笔</div>
            </template>
          </el-table-column>
          <el-table-column prop="expenseTotal" label="支出" width="130" align="right" sortable="custom">
            <template #default="{ row }">
              <div class="expense"><MoneyText :value="row.expenseTotal" /></div>
              <div class="sub">{{ row.expenseCount }} 笔</div>
            </template>
          </el-table-column>
          <el-table-column prop="lastDate" label="最近往来" width="110" sortable="custom">
            <template #default="{ row }">{{ row.lastDate || '--' }}</template>
          </el-table-column>
          <el-table-column label="标记操作" min-width="260" align="center" fixed="right">
            <template #default="{ row }">
              <el-button
                v-if="canManageFunder"
                text
                size="small"
                :type="hasTag(row.tags, 'FUNDER') ? 'warning' : 'primary'"
                @click="toggleCpTag(row, 'FUNDER')"
              >{{ hasTag(row.tags, 'FUNDER') ? '取消出资方' : '标记出资方' }}</el-button>
              <el-button
                v-if="canManageCounterparty"
                text
                size="small"
                :type="hasTag(row.tags, 'BLACKLIST_CP') ? 'danger' : 'primary'"
                @click="toggleCpTag(row, 'BLACKLIST_CP')"
              >{{ hasTag(row.tags, 'BLACKLIST_CP') ? '取消关注' : '重点关注' }}</el-button>
              <el-button
                v-if="canManageCounterparty"
                text
                size="small"
                type="primary"
                @click="openTagDialog('COUNTERPARTY', row)"
              >标签</el-button>
              <span v-if="!canManageFunder && !canManageCounterparty" class="muted">--</span>
            </template>
          </el-table-column>
        </el-table>
        <el-empty v-if="!cpLoading && cpRows.length === 0" description="暂无匹配的往来对象"></el-empty>

        <div class="pagination">
          <el-pagination
            background
            layout="total, prev, pager, next"
            :current-page="cpQuery.page"
            :page-size="cpQuery.size"
            :total="cpTotal"
            @current-change="onCpPage"
          ></el-pagination>
        </div>
      </el-tab-pane>

      <!-- ==================== ④ 征信报告 ==================== -->
      <el-tab-pane v-if="canViewCounterparty" label="征信报告" name="credit">
        <div class="handle-box">
          <el-input
            v-model="creditName"
            placeholder="按姓名/企业名称筛选"
            class="handle-input"
            clearable
            @keyup.enter="searchCredit"
          ></el-input>
          <el-button type="primary" :icon="Search" @click="searchCredit">搜索</el-button>
          <span class="card-sub">上传个人或企业信用报告 PDF，解析结果用于征信类风险指标（X02–X05）</span>
        </div>

        <div v-if="canManageCounterparty" class="handle-box">
          <input ref="creditFileInput" type="file" accept="application/pdf" @change="onCreditFile" />
          <el-input v-model="creditPassword" placeholder="PDF 密码（可选）" style="width: 180px" clearable></el-input>
          <el-button type="primary" :loading="creditUploading" @click="uploadCredit">上传解析</el-button>
        </div>

        <el-table :data="creditRows" border size="small" class="table" v-loading="creditLoading">
          <el-table-column label="类型" width="110">
            <template #default="{ row }">
              <el-tag size="small" :type="row.reportType === 'CORP' ? 'success' : 'info'" disable-transitions>
                {{ row.reportType === 'CORP' ? '企业信用报告' : '个人信用报告' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="reportNo" label="报告编号" min-width="170" show-overflow-tooltip></el-table-column>
          <el-table-column prop="reportTime" label="报告时间" width="160"></el-table-column>
          <el-table-column prop="name" label="姓名/企业名称" min-width="160" show-overflow-tooltip></el-table-column>
          <el-table-column label="证件号" min-width="170">
            <template #default="{ row }"><span class="mono">{{ row.idNo || '--' }}</span></template>
          </el-table-column>
          <el-table-column label="贷款余额" width="130" align="right">
            <template #default="{ row }">
              <MoneyText v-if="row.loanBalance != null" :value="row.loanBalance" />
              <span v-else>--</span>
            </template>
          </el-table-column>
          <el-table-column label="关注类/不良类" width="150" align="right">
            <template #default="{ row }">
              <span class="muted">
                {{ row.attentionBalance == null ? '--' : formatWan(row.attentionBalance) }} /
                {{ row.badBalance == null ? '--' : formatWan(row.badBalance) }}
              </span>
            </template>
          </el-table-column>
          <el-table-column prop="loanCount" label="贷款/账户" width="100" align="right"></el-table-column>
          <el-table-column prop="creditCardCount" label="信用卡数" width="90" align="right"></el-table-column>
          <el-table-column prop="guaranteeForCompanyCount" label="对外担保" width="90" align="right"></el-table-column>
          <el-table-column prop="createUser" label="上传人" width="100"></el-table-column>
          <el-table-column label="操作" width="150" align="center" fixed="right">
            <template #default="{ row }">
              <el-button text type="primary" size="small" @click="showCreditDetail(row)">明细</el-button>
              <el-button
                v-if="canManageCounterparty"
                text
                type="danger"
                size="small"
                @click="handleDeleteCredit(row)"
              >删除</el-button>
            </template>
          </el-table-column>
        </el-table>
        <el-empty
          v-if="!creditLoading && creditRows.length === 0"
          description="暂无征信报告；上传后可在流水分析页看到征信类指标"
        ></el-empty>

        <div class="pagination">
          <el-pagination
            background
            layout="total, prev, pager, next"
            :current-page="creditPage"
            :page-size="creditSize"
            :total="creditTotal"
            @current-change="onCreditPage"
          ></el-pagination>
        </div>

        <el-dialog v-model="creditDetailVisible" title="征信明细" width="1100px" append-to-body>
          <el-table :data="creditDetailItems" size="small" max-height="520">
            <el-table-column label="类型" width="110">
              <template #default="{ row }">{{ creditItemTypeLabel(row.itemType) }}</template>
            </el-table-column>
            <el-table-column prop="orgName" label="机构" min-width="180" show-overflow-tooltip></el-table-column>
            <el-table-column prop="productType" label="业务种类" width="130" show-overflow-tooltip></el-table-column>
            <el-table-column prop="openDate" label="开立/查询" width="105"></el-table-column>
            <el-table-column label="到期/结清" width="105">
              <template #default="{ row }">{{ row.closeDate || row.expiryDate || '--' }}</template>
            </el-table-column>
            <el-table-column label="金额" width="120" align="right">
              <template #default="{ row }">
                <MoneyText v-if="row.amount != null" :value="row.amount" />
                <span v-else>--</span>
              </template>
            </el-table-column>
            <el-table-column label="余额/已用" width="120" align="right">
              <template #default="{ row }">
                <MoneyText v-if="(row.balance ?? row.usedAmount) != null" :value="row.balance ?? row.usedAmount" />
                <span v-else>--</span>
              </template>
            </el-table-column>
            <el-table-column prop="riskClass" label="五级分类" width="85"></el-table-column>
            <el-table-column prop="status" label="状态" width="90"></el-table-column>
            <el-table-column label="逾期" width="120" align="right">
              <template #default="{ row }">
                <span v-if="row.overdueAmount != null">{{ formatWan(row.overdueAmount) }}</span>
                <span v-else>--</span>
              </template>
            </el-table-column>
            <el-table-column prop="lastRepayDate" label="最近还款" width="105"></el-table-column>
            <el-table-column prop="rawSentence" label="原文" min-width="200" show-overflow-tooltip></el-table-column>
          </el-table>
        </el-dialog>
      </el-tab-pane>
    </el-tabs>

    <!-- 过滤规则配置 -->
    <el-drawer v-model="ruleDrawer" title="日常消费类对象过滤规则" size="680px">
      <div class="rule-drawer">
        <div class="handle-box">
          <el-button type="primary" size="small" :icon="Plus" @click="openRuleForm(null)">新增规则</el-button>
          <span class="card-sub">
            包含=名称含关键词即过滤；完全一致=仅过滤同名对象（如「京东」保留「京东物流运输有限公司」）
          </span>
        </div>
        <el-table :data="rules" border size="small" class="table">
          <el-table-column prop="keyword" label="关键词" width="120" show-overflow-tooltip></el-table-column>
          <el-table-column label="匹配方式" width="90" align="center">
            <template #default="{ row }">
              <el-tag size="small" :type="row.matchType === 'EXACT' ? 'warning' : 'info'" disable-transitions>
                {{ row.matchType === 'EXACT' ? '完全一致' : '包含' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="category" label="分类" width="100"></el-table-column>
          <el-table-column label="状态" width="70" align="center">
            <template #default="{ row }">
              <el-switch :model-value="row.enabled" @change="(val: boolean) => toggleRule(row, val)"></el-switch>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="120" align="center">
            <template #default="{ row }">
              <el-button text type="primary" size="small" @click="openRuleForm(row)">编辑</el-button>
              <el-button v-if="!row.builtin" text type="danger" size="small" @click="removeRule(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </el-drawer>

    <el-dialog v-model="ruleDialog" :title="ruleForm.id ? '编辑过滤规则' : '新增过滤规则'" width="480px">
      <el-form :model="ruleForm" label-width="90px">
        <el-form-item label="关键词" required>
          <el-input v-model="ruleForm.keyword" maxlength="128" placeholder="如：抖音、美团、京东"></el-input>
        </el-form-item>
        <el-form-item label="匹配方式">
          <el-select v-model="ruleForm.matchType" style="width: 100%">
            <el-option label="包含（推荐）" value="CONTAINS"></el-option>
            <el-option label="完全一致" value="EXACT"></el-option>
          </el-select>
        </el-form-item>
        <el-form-item label="分类">
          <el-input v-model="ruleForm.category" maxlength="64" placeholder="如：电商 / 外卖 / 支付"></el-input>
        </el-form-item>
        <el-form-item label="启用">
          <el-switch v-model="ruleForm.enabled"></el-switch>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="ruleDialog = false">取消</el-button>
        <el-button type="primary" :loading="ruleSaving" @click="saveRule">确定</el-button>
      </template>
    </el-dialog>

    <!-- 标签统计 -->
    <RiskTagStatsDrawer v-model="tagStatsVisible" />

    <!-- 自定义标签 -->
    <RiskTagDialog
      v-model="tagDialogVisible"
      :subject-type="tagDialogType"
      :subject-key="tagDialogKey"
      :current-tags="tagDialogTags"
      :can-manage="tagDialogType === 'CUSTOMER' ? canManageBlacklist : canManageCounterparty"
      @changed="onTagDialogChanged"
    />
  </div>
</template>

<script setup lang="ts">
import {computed, onMounted, ref, watch} from 'vue';
import {useRoute, useRouter} from 'vue-router';
import {ElMessage, ElMessageBox} from 'element-plus';
import {DataAnalysis, Plus, Pointer, RefreshRight, Search} from '@element-plus/icons-vue';
import RiskTags from '../components/RiskTags.vue';
import RiskTagDialog from '../components/RiskTagDialog.vue';
import RiskTagStatsDrawer from '../components/RiskTagStatsDrawer.vue';
import MoneyText from '../components/MoneyText.vue';
import type {RiskTagItem} from '../composables/useRiskTags';
import {useBasicStore} from '../store/basic';
import {
  createExclusionRule,
  deleteExclusionRule,
  getRiskSummary,
  linkRiskTag,
  listExclusionRules,
  listRiskCounterparties,
  listRiskCustomers,
  setExclusionRuleEnabled,
  syncRiskCounterparties,
  unlinkRiskTag,
  updateExclusionRule,
} from '../api/risk';
import {
  deleteCreditReport,
  getCreditReport,
  listCreditReports,
  uploadCreditReport,
} from '../api/bankStatement';
import type {CreditReportRow} from '../api/bankStatement';

interface RuleStat {
  keyword: string;
  matchType: string;
  count: number;
  txnCount: number;
}

interface Summary {
  counterpartyTotal: number;
  consumerCount: number;
  keptCount: number;
  consumerTxnCount: number;
  customerCount: number;
  blacklistCustomerCount: number;
  funderCount: number;
  ruleCount: number;
  syncTime: string;
  rules: RuleStat[];
  consumerSamples: string[];
}

interface CounterpartyRow {
  id: number;
  nameKey: string;
  displayName: string;
  accountNos: string;
  accountCount: number;
  txnCount: number;
  incomeCount: number;
  incomeTotal: number;
  expenseCount: number;
  expenseTotal: number;
  holderCount: number;
  firstDate: string;
  lastDate: string;
  consumer: boolean;
  consumerRules: string;
  tags: RiskTagItem[];
}

interface CustomerRow {
  nameKey: string;
  name: string;
  accountCount: number;
  statementCount: number;
  transactionCount: number;
  creditReportCount: number;
  totalIncome: number;
  totalExpense: number;
  firstDate: string;
  lastDate: string;
  tags: RiskTagItem[];
}

interface ExclusionRule {
  id: number;
  keyword: string;
  matchType: string;
  category: string;
  enabled: boolean;
  builtin: boolean;
  remark: string;
}

const summary = ref<Summary | null>(null);
const syncing = ref(false);
// 标签统计抽屉
const tagStatsVisible = ref(false);

// ==================== 模块权限 ====================
const MODULE_TABS = [
  {name: 'funder', permission: 'risk:funder:view'},
  {name: 'blacklist', permission: 'risk:blacklist:view'},
  {name: 'counterparty', permission: 'risk:counterparty:view'},
  {name: 'credit', permission: 'risk:counterparty:view'},
];

const basicStore = useBasicStore();
const route = useRoute();
const router = useRouter();
const permissions = computed<string[]>(() => (basicStore.userinfo?.permissions as any) || []);
const can = (permission: string) =>
  permissions.value.includes('*') || permissions.value.includes(permission);
const canViewFunder = computed(() => can('risk:funder:view'));
const canViewBlacklist = computed(() => can('risk:blacklist:view'));
const canViewCounterparty = computed(() => can('risk:counterparty:view'));
const canManageFunder = computed(() => can('risk:funder:manage'));
const canManageBlacklist = computed(() => can('risk:blacklist:manage'));
const canManageCounterparty = computed(() => can('risk:counterparty:manage'));
// 标签统计入口：任一风险库 view 权限即可见
const canViewRisk = computed(() => canViewFunder.value || canViewBlacklist.value || canViewCounterparty.value);
const allowedTabs = computed(() => MODULE_TABS.filter((tab) => can(tab.permission)));

const resolveTab = (name: string | undefined) => {
  const allowed = allowedTabs.value;
  if (name && allowed.some((tab) => tab.name === name)) {
    return name;
  }
  return allowed[0]?.name;
};

const activeTab = ref(resolveTab(typeof route.query.tab === 'string' ? route.query.tab : undefined) || 'funder');

const funderQuery = ref({keyword: '', page: 1, size: 20});
const funderRows = ref<CounterpartyRow[]>([]);
const funderTotal = ref(0);
const funderLoading = ref(false);

const customerKeyword = ref('');
const customers = ref<CustomerRow[]>([]);
const customerLoading = ref(false);

const cpQuery = ref({
  keyword: '',
  consumer: 'EXCLUDE',
  sortBy: 'txnCount',
  sortDir: 'desc',
  page: 1,
  size: 20,
});
const cpRows = ref<CounterpartyRow[]>([]);
const cpTotal = ref(0);
const cpLoading = ref(false);

const ruleDrawer = ref(false);
const rules = ref<ExclusionRule[]>([]);
const ruleDialog = ref(false);
const ruleSaving = ref(false);
const ruleForm = ref<any>({id: null, keyword: '', matchType: 'CONTAINS', category: '', enabled: true});

// ==================== 征信报告 ====================
const creditName = ref('');
const creditRows = ref<CreditReportRow[]>([]);
const creditLoading = ref(false);
const creditPage = ref(1);
const creditSize = ref(20);
const creditTotal = ref(0);
const creditFileInput = ref<HTMLInputElement | null>(null);
const creditFile = ref<File | null>(null);
const creditPassword = ref('');
const creditUploading = ref(false);
const creditDetailVisible = ref(false);
const creditDetailItems = ref<any[]>([]);

const formatWan = (value: number) => `${(value / 10000).toFixed(2)}万`;

const creditItemTypeLabel = (type: string) => {
  switch (type) {
    case 'CREDIT_CARD':
      return '信用卡';
    case 'LOAN':
      return '贷款';
    case 'GUARANTEE':
      return '担保';
    case 'CREDIT_LINE':
      return '授信';
    case 'BILL':
      return '票据';
    case 'ORG_QUERY':
      return '机构查询';
    case 'PERSON_QUERY':
      return '个人查询';
    default:
      return type || '--';
  }
};

const loadCredit = async () => {
  creditLoading.value = true;
  try {
    const res: any = await listCreditReports({
      name: creditName.value || undefined,
      page: creditPage.value,
      size: creditSize.value,
    });
    creditRows.value = (res?.data?.content || []) as CreditReportRow[];
    creditTotal.value = res?.data?.totalElements || 0;
  } catch (e: any) {
    ElMessage.error(e?.message || '征信报告加载失败');
  } finally {
    creditLoading.value = false;
  }
};

const searchCredit = () => {
  creditPage.value = 1;
  loadCredit();
};

const onCreditPage = (page: number) => {
  creditPage.value = page;
  loadCredit();
};

const onCreditFile = (event: Event) => {
  const input = event.target as HTMLInputElement;
  creditFile.value = input.files?.[0] || null;
};

const uploadCredit = async () => {
  if (!creditFile.value) {
    ElMessage.warning('请选择征信 PDF 文件');
    return;
  }
  creditUploading.value = true;
  try {
    const res: any = await uploadCreditReport(creditFile.value, creditPassword.value || undefined);
    const result: any = res?.data || {};
    if (result?.duplicated) {
      ElMessage.warning(result.message || '该报告已存在');
    } else {
      const typeLabel = result?.reportType === 'CORP' ? '企业' : '个人';
      ElMessage.success(`${typeLabel}信用报告已解析入库：${result?.name || ''}，明细 ${result?.itemCount ?? 0} 条`);
    }
    creditFile.value = null;
    if (creditFileInput.value) {
      creditFileInput.value.value = '';
    }
    await loadCredit();
  } catch (e: any) {
    ElMessage.error(e?.message || '上传解析失败');
  } finally {
    creditUploading.value = false;
  }
};

const showCreditDetail = async (row: CreditReportRow) => {
  try {
    const res: any = await getCreditReport(row.id);
    creditDetailItems.value = res?.data?.items || [];
    creditDetailVisible.value = true;
  } catch (e: any) {
    ElMessage.error(e?.message || '征信明细加载失败');
  }
};

const handleDeleteCredit = (row: CreditReportRow) => {
  ElMessageBox.confirm(
    `确认删除「${row.name || row.reportNo}」的征信报告？报告明细将一并删除，且不可恢复。`,
    '删除征信报告',
    {type: 'warning'}
  )
    .then(() => deleteCreditReport(row.id))
    .then(() => {
      ElMessage.success('已删除');
      if (creditRows.value.length === 1 && creditPage.value > 1) {
        creditPage.value -= 1;
      }
      loadCredit();
      loadSummary();
    })
    .catch(() => {
    });
};

const hasTag = (tags: RiskTagItem[] | undefined, code: string) =>
  (tags || []).some((tag) => tag.code === code);

const blacklistCount = computed(() =>
  customers.value.filter((c) => hasTag(c.tags, 'BLACKLIST_CUSTOMER')).length);

const loadSummary = () => {
  if (!canViewCounterparty.value) {
    return;
  }
  getRiskSummary().then((res: any) => {
    summary.value = res.data;
  });
};

const loadFunders = () => {
  funderLoading.value = true;
  listRiskCounterparties({
    keyword: funderQuery.value.keyword || undefined,
    consumer: 'INCLUDE',
    tagCode: 'FUNDER',
    page: funderQuery.value.page,
    size: funderQuery.value.size,
    sortBy: 'lastDate',
    sortDir: 'desc',
  }).then((res: any) => {
    funderRows.value = res.data?.content || [];
    funderTotal.value = res.data?.totalElements || 0;
  }).finally(() => {
    funderLoading.value = false;
  });
};

const loadCustomers = () => {
  customerLoading.value = true;
  listRiskCustomers({keyword: customerKeyword.value || undefined})
    .then((res: any) => {
      customers.value = res.data || [];
    })
    .finally(() => {
      customerLoading.value = false;
    });
};

const loadCounterparties = () => {
  cpLoading.value = true;
  listRiskCounterparties({
    keyword: cpQuery.value.keyword || undefined,
    consumer: cpQuery.value.consumer,
    page: cpQuery.value.page,
    size: cpQuery.value.size,
    sortBy: cpQuery.value.sortBy,
    sortDir: cpQuery.value.sortDir,
  }).then((res: any) => {
    cpRows.value = res.data?.content || [];
    cpTotal.value = res.data?.totalElements || 0;
  }).finally(() => {
    cpLoading.value = false;
  });
};

const loadTab = (tab: string | undefined) => {
  if (tab === 'funder') {
    loadFunders();
  } else if (tab === 'blacklist') {
    loadCustomers();
  } else if (tab === 'counterparty') {
    loadCounterparties();
  } else if (tab === 'credit') {
    loadCredit();
  }
  loadSummary();
};

/**
 * 切换模块：无权限的页签回落到第一个有权访问的模块，并把模块同步到 URL，保证菜单高亮与直达链接一致。
 */
const applyTab = (name: string | undefined, forceLoad: boolean) => {
  const next = resolveTab(name);
  if (!next) {
    return false;
  }
  const changed = activeTab.value !== next;
  activeTab.value = next;
  if (route.query.tab !== next) {
    router.replace({path: route.path, query: {...route.query, tab: next}});
  }
  if (changed || forceLoad) {
    loadTab(next);
  }
  return true;
};

const onTabChange = (name: string | number) => {
  applyTab(String(name), true);
};

const goCounterparty = () => {
  applyTab('counterparty', true);
};

watch(() => route.query.tab, (value) => {
  applyTab(typeof value === 'string' ? value : undefined, false);
});

const searchFunders = () => {
  funderQuery.value.page = 1;
  loadFunders();
};

const onFunderPage = (page: number) => {
  funderQuery.value.page = page;
  loadFunders();
};

const searchCounterparties = () => {
  cpQuery.value.page = 1;
  loadCounterparties();
};

const onCpPage = (page: number) => {
  cpQuery.value.page = page;
  loadCounterparties();
};

const onSortChange = ({prop, order}: { prop: string; order: string | null }) => {
  cpQuery.value.sortBy = prop || 'txnCount';
  cpQuery.value.sortDir = order === 'ascending' ? 'asc' : 'desc';
  cpQuery.value.page = 1;
  loadCounterparties();
};

const handleSync = () => {
  syncing.value = true;
  syncRiskCounterparties()
    .then(() => {
      ElMessage.success('对象名录已重建');
      loadTab(activeTab.value);
    })
    .finally(() => {
      syncing.value = false;
    });
};

const handleUnmarkFunder = (row: CounterpartyRow) => {
  ElMessageBox.confirm(`确认取消「${row.displayName}」的外部出资方标记？`, '取消标记', {type: 'warning'})
    .then(() => unlinkRiskTag('COUNTERPARTY', row.displayName, 'FUNDER'))
    .then(() => {
      ElMessage.success('已取消出资方标记');
      loadFunders();
      loadSummary();
    })
    .catch(() => {
    });
};

const toggleCpTag = (row: CounterpartyRow, tagCode: string) => {
  const marked = hasTag(row.tags, tagCode);
  const action = marked
    ? unlinkRiskTag('COUNTERPARTY', row.displayName, tagCode)
    : linkRiskTag('COUNTERPARTY', row.displayName, tagCode);
  action
    .then((res: any) => {
      if (marked) {
        row.tags = (row.tags || []).filter((tag) => tag.code !== tagCode);
      } else if (res?.data) {
        row.tags = res.data;
      }
      ElMessage.success(marked ? '已取消标记' : '已标记');
      loadSummary();
    })
    .catch(() => {
    });
};

const markCustomer = (row: CustomerRow) => {
  linkRiskTag('CUSTOMER', row.name, 'BLACKLIST_CUSTOMER')
    .then((res: any) => {
      row.tags = res.data || row.tags;
      ElMessage.success('已标记重点关注户名');
      loadSummary();
    })
    .catch(() => {
    });
};

const unmarkCustomer = (row: CustomerRow) => {
  ElMessageBox.confirm(`确认解除「${row.name}」的重点关注标记？`, '解除重点关注', {type: 'warning'})
    .then(() => unlinkRiskTag('CUSTOMER', row.name, 'BLACKLIST_CUSTOMER'))
    .then(() => {
      row.tags = (row.tags || []).filter((tag) => tag.code !== 'BLACKLIST_CUSTOMER');
      ElMessage.success('已解除重点关注');
      loadSummary();
    })
    .catch(() => {
    });
};

// ==================== 自定义标签 ====================

const tagDialogVisible = ref(false);
const tagDialogType = ref<'COUNTERPARTY' | 'CUSTOMER'>('COUNTERPARTY');
const tagDialogKey = ref('');
const tagDialogTags = ref<RiskTagItem[]>([]);
const tagDialogRow = ref<CounterpartyRow | CustomerRow | null>(null);

const openTagDialog = (subjectType: 'COUNTERPARTY' | 'CUSTOMER', row: CounterpartyRow | CustomerRow) => {
  tagDialogType.value = subjectType;
  tagDialogKey.value = subjectType === 'CUSTOMER'
    ? (row as CustomerRow).name
    : (row as CounterpartyRow).displayName;
  tagDialogTags.value = [...(row.tags || [])];
  tagDialogRow.value = row;
  tagDialogVisible.value = true;
};

/** 打标结果直接回写当前行，表格内 RiskTags 即时刷新 */
const onTagDialogChanged = (tags: RiskTagItem[]) => {
  tagDialogTags.value = tags;
  if (tagDialogRow.value) {
    tagDialogRow.value.tags = tags;
  }
  loadSummary();
};

// ==================== 剔除规则 ====================

const loadRules = () => {
  listExclusionRules().then((res: any) => {
    rules.value = res.data || [];
  });
};

const openRuleDrawer = () => {
  ruleDrawer.value = true;
  loadRules();
};

const openRuleForm = (row: ExclusionRule | null) => {
  ruleForm.value = row
    ? {...row}
    : {id: null, keyword: '', matchType: 'CONTAINS', category: '', enabled: true};
  ruleDialog.value = true;
};

const saveRule = () => {
  if (!ruleForm.value.keyword.trim()) {
    ElMessage.warning('请输入关键词');
    return;
  }
  ruleSaving.value = true;
  const payload = {...ruleForm.value};
  const request = payload.id
    ? updateExclusionRule(payload.id, payload)
    : createExclusionRule(payload);
  request
    .then(() => {
      ElMessage.success('已保存，对象名录将按新规则重建');
      ruleDialog.value = false;
      loadRules();
      loadSummary();
      loadCounterparties();
    })
    .finally(() => {
      ruleSaving.value = false;
    });
};

const toggleRule = (row: ExclusionRule, enabled: boolean) => {
  setExclusionRuleEnabled(row.id, enabled)
    .then(() => {
      row.enabled = enabled;
      ElMessage.success(enabled ? '已启用' : '已停用，对象名录将按新规则重建');
      loadSummary();
      loadCounterparties();
    })
    .catch(() => {
    });
};

const removeRule = (row: ExclusionRule) => {
  ElMessageBox.confirm(`确认删除过滤规则「${row.keyword}」？`, '删除规则', {type: 'warning'})
    .then(() => deleteExclusionRule(row.id))
    .then(() => {
      ElMessage.success('已删除');
      loadRules();
      loadSummary();
      loadCounterparties();
    })
    .catch(() => {
    });
};

onMounted(() => {
  const queryTab = typeof route.query.tab === 'string' ? route.query.tab : undefined;
  if (!applyTab(queryTab, true)) {
    router.replace('/403');
  }
});
</script>

<style scoped>
.page {
  background: #fff;
  border-radius: 4px;
  padding: 16px;
  box-sizing: border-box;
}

.risk-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 8px;
}

.risk-head-main {
  display: flex;
  align-items: baseline;
  gap: 12px;
  flex-wrap: wrap;
}

.risk-head-ops {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.risk-head-ops :deep(.el-button + .el-button) {
  margin-left: 0;
}

.risk-title {
  font-size: 18px;
  font-weight: 600;
  color: #303133;
}

.risk-tabs :deep(.el-tabs__header) {
  margin-bottom: 12px;
}

.handle-box {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  margin-bottom: 12px;
}

.handle-box > * {
  margin: 0;
}

.handle-input {
  width: 220px;
}

.handle-select {
  width: 160px;
}

.card-sub {
  color: #909399;
  font-size: 12px;
}

.risk-stats {
  margin: 4px 0 10px;
}

.stat-card {
  background: #f5f7fa;
  border-radius: 6px;
  padding: 10px 14px;
}

.stat-label {
  color: #909399;
  font-size: 12px;
}

.stat-value {
  font-size: 22px;
  font-weight: 600;
  color: #303133;
  line-height: 1.4;
}

.stat-sub {
  color: #909399;
  font-size: 12px;
}

.income {
  color: #67c23a;
}

.expense {
  color: #f56c6c;
}

.muted {
  color: #c0c4cc;
}

.exclude-bar {
  background: #fafafa;
  border: 1px solid #ebeef5;
  border-radius: 6px;
  padding: 8px 12px;
  margin-bottom: 12px;
}

.exclude-line {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  line-height: 26px;
}

.exclude-label {
  color: #606266;
  font-size: 12px;
  font-weight: 600;
}

.rule-chip {
  margin: 0;
}

.chip-count {
  margin-left: 4px;
  opacity: .7;
}

.rule-config-btn {
  margin-left: auto;
}

.name-line {
  margin-right: 6px;
  font-weight: 500;
  color: #303133;
}

.mono {
  font-family: Consolas, Monaco, monospace;
  font-size: 12px;
  color: #606266;
  word-break: break-all;
}

.sub {
  color: #909399;
  font-size: 12px;
}

.consumer-tag {
  margin-left: 6px;
}

.rule-drawer :deep(.handle-box) {
  margin-bottom: 12px;
}

@media (max-width: 768px) {
  .page {
    padding: 10px 8px;
  }

  .risk-head {
    align-items: flex-start;
    flex-direction: column;
  }

  .handle-input,
  .handle-select {
    width: 100%;
  }
}
</style>
