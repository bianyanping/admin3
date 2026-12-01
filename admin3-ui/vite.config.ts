import {defineConfig} from 'vite';
import vue from '@vitejs/plugin-vue';
import VueSetupExtend from 'vite-plugin-vue-setup-extend';
import AutoImport from 'unplugin-auto-import/vite';
import Components from 'unplugin-vue-components/vite';
import {ElementPlusResolver} from 'unplugin-vue-components/resolvers';

export default defineConfig({
	base: './',
	resolve: {
		alias: {
			// src 别名：统一使用 @/xxx 引入工具与组件
			'@': '/src',
		},
	},
	plugins: [
		vue(),
		VueSetupExtend(),
		AutoImport({
			resolvers: [ElementPlusResolver()]
		}),
		Components({
			resolvers: [ElementPlusResolver()]
		})
	],
	server: {
		host: '0.0.0.0',
		proxy: {
			// 开发环境前端仍使用 /admin3 前缀，由代理去掉后转发到根路径后端
			// 后端本地为 HTTP + 80（server.port: 80，无 SSL），不要指向 https/443
			'/admin3': {
				target: 'http://127.0.0.1',
				changeOrigin: true,
				rewrite: (p) => p.replace(/^\/admin3/, ''),
			},
			// 头像等文件访问地址为 /storage/fetch/xxx，后端根路径下可直接访问
			'/storage': {
				target: 'http://127.0.0.1',
				changeOrigin: true,
			},
		},
	},
	optimizeDeps: {
		include: ['schart.js']
	}
});
