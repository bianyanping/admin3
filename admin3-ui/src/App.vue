<template>
    <el-config-provider :locale="zhCn">
        <router-view />
        <!-- 备案信息：固定在页脚，登录页等无主框架页面同样可见 -->
        <footer class="site-footer">
            <a href="https://beian.miit.gov.cn/" target="_blank" rel="noopener noreferrer">
                粤ICP备2026195810号
            </a>
            <a
                class="site-footer-police"
                href="https://beian.mps.gov.cn/#/query/webSearch?code=44030002021065"
                target="_blank"
                rel="noreferrer"
            >
                <img class="site-footer-police-icon" :src="policeBadge" alt="" />
                粤公网安备44030002021065号
            </a>
        </footer>
    </el-config-provider>
</template>

<script setup lang="ts">
import {ElConfigProvider} from 'element-plus';
import zhCn from 'element-plus/es/locale/lang/zh-cn';
import policeBadge from './assets/img/beian-police.png';</script>
<style>
@import './assets/css/main.css';
@import './assets/css/color-dark.css';
</style>
