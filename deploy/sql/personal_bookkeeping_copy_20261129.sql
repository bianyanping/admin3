-- =============================================================================
-- 展示文案同步脚本：金融口径 -> 个人记账口径
-- -----------------------------------------------------------------------------
-- 目标数据库：MySQL 8.0（resource 表结构沿用现有定义），InnoDB / utf8mb4
-- 作用范围：仅修改 resource 表的 name 字段（菜单/按钮显示名称）
--           以及（可选，见第 4 节）risk_tag 内置标签名称、关键词分组说明
--
-- 重要说明：
--   1. 不新增、不删除任何资源，不改 permission / url / parent_id / type / icon，
--      因此角色授权（role_resource）与前端路由、权限校验完全不受影响。
--   2. 全部为 UPDATE 语句：重复执行结果一致（幂等），不会产生重复数据。
--   3. 菜单定位优先使用 url（稳定且唯一）；url 相同的父子菜单再用 permission 区分。
--      这样即使历史脚本调整过 permission（例如「风险数据库」父菜单被改为 risk），
--      也能正确命中，不会漏改。
--   4. 若服务器上某些菜单不存在（例如风险库子菜单脚本未执行过），
--      对应 UPDATE 影响 0 行，属于正常情况，不影响其他语句。
--   5. 执行前请先备份 resource（以及准备执行第 4 节时的 risk_tag、keyword_group）：
--      mysqldump -u<user> -p admin3 resource risk_tag keyword_group > backup_copy_$(date +%F).sql
--   6. 本脚本不涉及代码标识符、接口路径、表名/字段名、枚举值的修改。
-- =============================================================================

SET NAMES utf8mb4;

-- =============================================================================
-- 1. 一级/二级菜单（type = 0）
-- =============================================================================

-- 1.1 收支账单（原：银行流水）。父菜单与子菜单共用 url，用 permission 区分
UPDATE `resource` SET `name` = '收支账单'
WHERE `type` = 0
  AND `url` = '/bank-statements'
  AND (`permission` = 'bankStatement' OR `permission` IS NULL);

-- 1.2 账单列表（原：流水单列表）
UPDATE `resource` SET `name` = '账单列表'
WHERE `type` = 0
  AND `url` = '/bank-statements'
  AND `permission` = 'bankStatement:view';

-- 1.3 收支分析（原：流水单分析）
UPDATE `resource` SET `name` = '收支分析'
WHERE `type` = 0
  AND `url` = '/bank-statement-analysis';

-- 1.4 负债台账（原：网贷分析）
UPDATE `resource` SET `name` = '负债台账'
WHERE `type` = 0
  AND `url` = '/lending-analysis';

-- 1.5 关键词维护（原：网贷关键词库）
UPDATE `resource` SET `name` = '关键词维护'
WHERE `type` = 0
  AND `url` = '/lending-platforms';

-- 1.6 个人标记库（原：风险数据库）
--     注意：历史上 risk_module_permissions_20261120.sql 会把父菜单权限改为 risk，
--     用 permission='risk:view' 定位会漏改，这里统一按 url 命中。
UPDATE `resource` SET `name` = '个人标记库'
WHERE `type` = 0
  AND `url` = '/risk-database';

-- 1.7 个人标记库子菜单（原：资方数据库 / 黑名单数据库 / 交易对手数据库）
UPDATE `resource` SET `name` = '出资方名录'
WHERE `type` = 0
  AND `url` = '/risk-database?tab=funder';

UPDATE `resource` SET `name` = '重点关注名单'
WHERE `type` = 0
  AND `url` = '/risk-database?tab=blacklist';

UPDATE `resource` SET `name` = '往来对象名录'
WHERE `type` = 0
  AND `url` = '/risk-database?tab=counterparty';

-- =============================================================================
-- 2. 按钮权限（type = 1）
--    按 permission 定位，避免服务器自增 id 与本地不一致导致改错行
-- =============================================================================

UPDATE `resource` SET `name` = '上传账单'
WHERE `permission` = 'bankStatement:upload' AND `type` = 1;

UPDATE `resource` SET `name` = '分享账单'
WHERE `permission` = 'bankStatement:share' AND `type` = 1;

UPDATE `resource` SET `name` = '查看负债统计'
WHERE `permission` = 'lending:view' AND `type` = 1;

UPDATE `resource` SET `name` = '维护关键词'
WHERE `permission` = 'lending:manage' AND `type` = 1;

UPDATE `resource` SET `name` = '维护出资方'
WHERE `permission` = 'risk:funder:manage' AND `type` = 1;

UPDATE `resource` SET `name` = '维护重点关注'
WHERE `permission` = 'risk:blacklist:manage' AND `type` = 1;

UPDATE `resource` SET `name` = '维护往来对象'
WHERE `permission` = 'risk:counterparty:manage' AND `type` = 1;

-- 说明：
--   「查看明细」「下载原文件」「导出明细」以及系统管理（sys / user / role /
--   resource / log / storage）下的菜单与按钮文案保持不变，故不在此列出。

-- =============================================================================
-- 3. 执行结果核对
--    预期 16 行：9 个菜单（含个人标记库的 3 个子菜单）+ 7 个按钮；
--    若服务器未执行过风险库子菜单脚本，行数会相应减少，属正常情况。
-- =============================================================================

SELECT `id`, `name`, `permission`, `type`, `url`, `parent_id`
FROM `resource`
WHERE `url` IN (
    '/bank-statements', '/bank-statement-analysis',
    '/lending-analysis', '/lending-platforms', '/risk-database',
    '/risk-database?tab=funder', '/risk-database?tab=blacklist', '/risk-database?tab=counterparty'
  )
   OR `permission` IN (
    'bankStatement:upload', 'bankStatement:share',
    'lending:view', 'lending:manage',
    'risk:funder:manage', 'risk:blacklist:manage', 'risk:counterparty:manage'
  )
ORDER BY `type`, `id`;

-- 若上面结果里仍有「风险数据库」「资方数据库」等旧名称，说明该行自定义过 url，
-- 可按 id 精确修正（示例，执行前先用 SELECT 确认）：
-- UPDATE `resource` SET `name` = '个人标记库' WHERE `id` = <实际 id>;

-- =============================================================================
-- 4. 可选：内置标签与预置分组说明同步
-- -----------------------------------------------------------------------------
-- 这些名称是库里的数据，页面上会直接展示。代码里新建库时的默认值已改为
-- 个人记账口径，但已存在的数据不会自动改名，如需保持一致请确认后执行本节。
--
-- 标签通过 tag_id 与业务关联，改 name 不会影响已打标数据、可见范围或统计口径；
-- 关键词分组按创建人独立，改 description 不影响分组、关键词与统计结果。
-- 重复执行结果一致。若服务器没有对应表（从未使用该模块），请跳过本节。
-- =============================================================================

UPDATE `risk_tag` SET `name` = '外部出资方'
WHERE `code` = 'FUNDER' AND `name` <> '外部出资方';

UPDATE `risk_tag` SET `name` = '重点关注对象'
WHERE `code` = 'BLACKLIST_CP' AND `name` <> '重点关注对象';

UPDATE `risk_tag` SET `name` = '重点关注户名'
WHERE `code` = 'BLACKLIST_CUSTOMER' AND `name` <> '重点关注户名';

UPDATE `risk_tag` SET `name` = '日常消费类'
WHERE `code` = 'CONSUMER' AND `name` <> '日常消费类';

-- 仅更新仍为旧预置文案的分组，不影响用户自行修改过的说明
UPDATE `keyword_group`
SET `remark` = '收入中的工资、货款类进账'
WHERE `remark` = '入账中的工资、货款类收入';

-- 核对标签名称
SELECT `id`, `code`, `name`, `subject_type` FROM `risk_tag` ORDER BY `id`;
