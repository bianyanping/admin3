export default defineAppConfig({
  // 按需注入：微信「上传/提审」要求开启（未开启时会拦截上传，提示与按需注入相关）。
  // 作用：只注入当前页面实际用到的自定义组件，减小启动时的注入成本与包体。
  //
  // 已知风险：Taro 通过递归自定义组件（comp）渲染页面，部分基础库（如 3.18.0 灰度）
  // 在按需注入模式下可能把动态组件解析成 "wx://not-found"，报
  // "Component is not found in path \"wx://not-found\""。
  // 本项目所有 usingComponents 均为静态声明（页面 -> ../../comp，comp 自引用），
  // 不存在动态 require 的组件；若真机/工具仍报该错，优先检查基础库版本并关闭灰度。
  lazyCodeLoading: 'requiredComponents',
  pages: [
    'pages/home/index',
    'pages/statements/index',
    'pages/analysis/index',
    'pages/mine/index',
    'pages/statement-detail/index',
    'pages/credit-reports/index',
    'pages/credit-report-detail/index',
    'pages/tag-stats/index',
    'pages/login/index'
  ],
  window: {
    backgroundTextStyle: 'light',
    navigationBarBackgroundColor: '#165dff',
    navigationBarTitleText: '个人收支记账',
    navigationBarTextStyle: 'white',
    backgroundColor: '#f5f6f7'
  },
  tabBar: {
    color: '#86909c',
    selectedColor: '#165dff',
    backgroundColor: '#ffffff',
    borderStyle: 'white',
    list: [
      {
        pagePath: 'pages/home/index',
        text: '首页',
        iconPath: 'assets/tabbar/home.png',
        selectedIconPath: 'assets/tabbar/home-selected.png'
      },
      {
        pagePath: 'pages/statements/index',
        text: '账单',
        iconPath: 'assets/tabbar/receipt.png',
        selectedIconPath: 'assets/tabbar/receipt-selected.png'
      },
      {
        pagePath: 'pages/mine/index',
        text: '我的',
        iconPath: 'assets/tabbar/user.png',
        selectedIconPath: 'assets/tabbar/user-selected.png'
      }
    ]
  }
});
