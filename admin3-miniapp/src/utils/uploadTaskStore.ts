import type { UploadProgress, UploadStage } from '@/services/api';

/**
 * 全局上传任务状态：上传/解析在页面之外仍会继续，
 * 页面切走再回来（useDidShow）时从这里恢复进度，避免进度丢失或重复提交。
 */
export interface UploadTaskState {
  /** 是否有进行中的上传/解析任务 */
  active: boolean;
  /** 当前阶段：读取文件 / 单次上传 / 分片上传 / 轮询解析 */
  stage?: UploadStage;
  /** 直接展示的一句话，例如「正在上传第 3/21 片」「解析中，已等待 42 秒」 */
  text: string;
  fileName?: string;
  /** 任务开始时间（ms），用于计算已等待秒数 */
  startedAt: number;
  attempt?: number;
  index?: number;
  total?: number;
}

type Listener = (state: UploadTaskState) => void;

const listeners = new Set<Listener>();

let state: UploadTaskState = {
  active: false,
  text: '',
  startedAt: 0
};

const emit = () => {
  listeners.forEach((listener) => listener(state));
};

/** 当前任务状态（只读快照） */
export const getUploadTask = (): UploadTaskState => state;

/** 订阅任务状态，立即回调一次；返回取消订阅函数 */
export const subscribeUploadTask = (listener: Listener): (() => void) => {
  listeners.add(listener);
  listener(state);
  return () => {
    listeners.delete(listener);
  };
};

/** 开始一个上传任务（读取文件前调用） */
export const beginUploadTask = (fileName: string, text = '正在读取文件'): void => {
  state = {
    active: true,
    stage: 'prepare',
    text,
    fileName,
    startedAt: Date.now()
  };
  emit();
};

/** 更新阶段与文案 */
export const updateUploadTask = (progress: UploadProgress): void => {
  state = {
    ...state,
    active: true,
    stage: progress.stage,
    text: progress.text,
    attempt: progress.attempt,
    index: progress.index,
    total: progress.total
  };
  emit();
};

/** 任务结束（成功/失败/取消都会走到这里） */
export const endUploadTask = (): void => {
  state = { active: false, text: '', startedAt: 0 };
  emit();
};

/** 已等待秒数（任务未开始时返回 0） */
export const uploadElapsedSeconds = (): number =>
  state.active && state.startedAt > 0
    ? Math.max(0, Math.floor((Date.now() - state.startedAt) / 1000))
    : 0;

/** 阶段文案：分片上传显示「第 N/M 片」，其余直接用 text */
export const uploadStageText = (task: UploadTaskState): string => {
  if (task.stage === 'chunk' && task.index && task.total) {
    return `上传中，第 ${task.index}/${task.total} 片`;
  }
  return task.text || '正在处理';
};
