import { defineConfig, type UserConfigExport } from '@tarojs/cli';
import TsconfigPathsPlugin from 'tsconfig-paths-webpack-plugin';
import devConfig from './dev';
import prodConfig from './prod';
// https://taro-docs.jd.com/docs/next/config#defineconfig-辅助函数
export default defineConfig<'webpack5'>(async (merge, { command, mode }) => {
  // 开发构建（--watch）与正式构建输出到不同目录，避免正式构建覆盖本地调试产物
  const isDev = process.env.NODE_ENV === 'development';
  const baseConfig: UserConfigExport<'webpack5'> = {
    projectName: 'taro_template',
    date: '2025-12-10',
    designWidth: 375,
    deviceRatio: {
      640: 2.34 / 2,
      750: 1,
      375: 2,
      828: 1.81 / 2,
    },
    sourceRoot: 'src',
    // 开发产物固定写入 dist-dev，正式构建才写入 dist
    outputRoot: process.env.TARO_OUTPUT_DIR || (isDev ? 'dist-dev' : 'dist'),
    plugins: ['@tarojs/plugin-html'],
    defineConstants: {
      // 允许通过环境变量切换后端地址（真机预览填电脑局域网 IP）
      'process.env.TARO_APP_API_BASE': JSON.stringify(process.env.TARO_APP_API_BASE || ''),
      // 默认后端地址：开发构建（--watch）指向本机后端，正式构建指向线上域名
      'process.env.TARO_APP_DEFAULT_API_BASE': JSON.stringify(
        isDev ? 'http://127.0.0.1:80' : 'https://yhzdls.site'
      ),
      // 云开发 AnyService 配置：必须显式声明，否则小程序产物会残留裸 process.env 引用，
      // 运行时报 "ReferenceError: process is not defined"
      'process.env.TARO_APP_CLOUD_ENV_ID': JSON.stringify(process.env.TARO_APP_CLOUD_ENV_ID || ''),
      'process.env.TARO_APP_ANY_SERVICE_NAME': JSON.stringify(process.env.TARO_APP_ANY_SERVICE_NAME || ''),
      'process.env.TARO_APP_USE_ANY_SERVICE': JSON.stringify(process.env.TARO_APP_USE_ANY_SERVICE || ''),
    },
    copy: {
      patterns: [],
      options: {},
    },
    framework: 'react',
    compiler: {
      type: 'webpack5',
      prebundle: {
        enable: false,
      },
    },
    cache: {
      enable: false, // Webpack 持久化缓存配置，建议开启。默认配置请参考：https://docs.taro.zone/docs/config-detail#cache
    },
    mini: {
      // 默认头像等图片一律输出为独立文件（不内联 base64），
      // 避免小程序 <Image src> 在不同基础库上对 dataURI 表现不一致
      imageUrlLoaderOption: {
        limit: 0,
      },
      postcss: {
        pxtransform: {
          enable: true,
          config: {
            selectorBlackList: ['nut-'],
          },
        },
        cssModules: {
          enable: true, // 开启 CSS Modules
          config: {
            namingPattern: 'module', // 仅 *.module.scss 生效
            generateScopedName: '[name]__[local]___[hash:base64:5]',
          },
        },
      },
      webpackChain(chain) {
        chain.resolve.plugin('tsconfig-paths').use(TsconfigPathsPlugin);
      },
    },
    h5: {
      publicPath: '/',
      staticDirectory: 'static',
      output: {
        filename: 'js/[name].[hash:8].js',
        chunkFilename: 'js/[name].[chunkhash:8].js',
      },
      miniCssExtractPluginOption: {
        ignoreOrder: true,
        filename: 'css/[name].[hash].css',
        chunkFilename: 'css/[name].[chunkhash].css',
      },
      postcss: {
        autoprefixer: {
          enable: true,
          config: {},
        },
        cssModules: {
          enable: true, // 开启 CSS Modules
          config: {
            namingPattern: 'module', // 仅 *.module.scss 生效
            generateScopedName: '[name]__[local]___[hash:base64:5]',
          },
        },
        pxtransform: {
          enable: true,
          config: {
            selectorBlackList: ['body'],
            baseFontSize: 37.5,
            unitPrecision: 5,
          },
        },
      },
      webpackChain(chain) {
        chain.resolve.plugin('tsconfig-paths').use(TsconfigPathsPlugin);
      },
    },
    rn: {
      appName: 'taroDemo',
      postcss: {
        cssModules: {
          enable: true,
        },
      },
    },
  };
  if (process.env.NODE_ENV === 'development') {
    // 本地开发构建配置（不混淆压缩）
    return merge({}, baseConfig, devConfig);
  }
  // 生产构建配置（默认开启压缩混淆等）
  return merge({}, baseConfig, prodConfig);
});
