/** 与后端已注册解析器对应的银行编码 */
export interface BankOption {
  label: string;
  value: string;
  /** 搜索用别名（简称/拼音） */
  aliases?: string[];
}

export const BANK_OPTIONS: BankOption[] = [
  { label: '中国工商银行', value: 'ICBC', aliases: ['工商', '工行', 'gsyh', 'icbc'] },
  { label: '中国农业银行', value: 'ABCHX', aliases: ['农业', '农行', 'nyyh', 'abchx'] },
  { label: '中国建设银行', value: 'CCB', aliases: ['建设', '建行', 'jsyh', 'ccb'] },
  { label: '中国银行', value: 'BOC', aliases: ['中行', 'zhongguo', 'boc'] },
  { label: '中国邮政储蓄银行', value: 'PSBC', aliases: ['邮政', '邮储', 'yzyh', 'psbc'] },
  { label: '广西农商联合银行', value: 'GXRCB', aliases: ['农商', '信用社', 'gxncsyyh', 'gxrcb'] },
  { label: '桂林国民村镇银行', value: 'GLGMCZYH', aliases: ['国民村镇', '村镇银行', 'glgmczyh'] },
  { label: '桂林银行', value: 'GLYH', aliases: ['桂林', 'glyh'] },
  { label: '广西北部湾银行', value: 'GBB', aliases: ['北部湾', '湾行', 'gxbbwyh', 'gbb'] },
  { label: '柳州银行', value: 'LZYH', aliases: ['柳州', 'lzyh'] },
  { label: '民生银行', value: 'CMBC', aliases: ['民生', 'cmbc'] },
  { label: '兴业银行', value: 'CIB', aliases: ['兴业', 'cib'] },
  { label: '中国光大银行', value: 'CEB', aliases: ['光大', '光大银行', 'ceb'] },
  { label: '招商银行', value: 'CMB', aliases: ['招行', 'cmb'] },
  { label: '平安银行', value: 'PAB', aliases: ['平安', 'pingan', 'pab'] },
  { label: '微信支付账单', value: 'WECHAT', aliases: ['微信', '财付通', 'wechat'] },
  { label: '其他银行', value: 'GENERIC', aliases: ['其他', '未知', 'generic'] }
];

/** 按关键字过滤银行：命中名称、编码或别名（忽略大小写） */
export function searchBanks(keyword: string): BankOption[] {
  const key = keyword.trim().toLowerCase();
  if (!key) return BANK_OPTIONS;
  return BANK_OPTIONS.filter((bank) => {
    if (bank.label.toLowerCase().includes(key) || bank.value.toLowerCase().includes(key)) {
      return true;
    }
    return (bank.aliases || []).some((alias) => alias.toLowerCase().includes(key));
  });
}
