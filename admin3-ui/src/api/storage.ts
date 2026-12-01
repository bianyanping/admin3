import request from '../utils/request';
import {BASE_URI} from './base';

export function getStorageConfigList() {
  return request({
    url: `${BASE_URI}/storage/configs`,
    method: 'get'
  });
}

export function createStorageConfig(data: {
  name: string;
  type: string;
  endpoint?: string,
  accessKey?: string,
  secretKey?: string,
  bucketName?: string,
  address?: string,
  storagePath?: string
}) {
  return request({
    url: `${BASE_URI}/storage/configs`,
    method: 'post',
    data: data
  });
}

export function updateStorageConfig(id: number, data: {
  name: string;
  type: string;
  endpoint?: string,
  accessKey?: string,
  secretKey?: string,
  bucketName?: string,
  address?: string,
  storagePath?: string
}) {
  return request({
    url: `${BASE_URI}/storage/configs/${id}`,
    method: 'put',
    data: data
  });
}

export function deleteStorageConfig(id: number) {
  return request({
    url: `${BASE_URI}/storage/configs/${id}`,
    method: 'delete',
  });
}

export function markAsDefaultConfig(id: number) {
  return request({
    url: `${BASE_URI}/storage/configs/${id}:markAsDefault`,
    method: 'post',
  });
}

export function upload(data: { storageId?: string, files: any, category?: string }) {
  // 文件字段必须用 FormData 提交：普通对象会被 axios 序列化成 JSON，后端取不到 files 分片。
  // 不显式设置 Content-Type，交给浏览器/axios 自动补 multipart boundary，否则请求体会解析失败。
  const formData = new FormData();
  const files = Array.isArray(data.files) ? data.files : [data.files];
  files.forEach((file) => {
    if (file) {
      formData.append('files', file);
    }
  });
  if (data.storageId) {
    formData.append('storageId', data.storageId);
  }
  if (data.category) {
    formData.append('category', data.category);
  }
  return request({
    url: `${BASE_URI}/storage/upload`,
    method: 'post',
    data: formData
  });
}

