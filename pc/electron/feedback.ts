import os from 'node:os';
import type { LinkFlowEdition } from './edition';
import type { TransportType } from './protocol';

/** ご意見の本文の最大文字数（サーバー側の上限と合わせる） */
export const FEEDBACK_MESSAGE_MAX = 4000;
/** 連絡先の最大文字数 */
export const FEEDBACK_CONTACT_MAX = 200;
/** 送信のタイムアウト（ミリ秒） */
export const FEEDBACK_TIMEOUT_MS = 15_000;

/** 端末情報（アプリの版・OS・CPU）。ホスト名・ユーザー名などは含めない */
export interface FeedbackDeviceInfo {
  appVersion: string;
  edition: LinkFlowEdition;
  os: string;
  device: string;
}

/** 画面に表示する「付ける情報」のプレビュー */
export interface FeedbackPreview {
  deviceInfo: FeedbackDeviceInfo;
  /** 接続の状態（'lan' | 'tethering' | 'relay' | 'p2p' | 'none'） */
  transport: string;
}

/** 画面から送られる送信リクエスト */
export interface FeedbackSendRequest {
  message: string;
  contact?: string;
  includeDeviceInfo: boolean;
  includeConnection: boolean;
}

/** サーバーへ送る JSON */
export interface FeedbackPayload {
  platform: 'pc';
  message: string;
  contact?: string;
  appVersion?: string;
  edition?: LinkFlowEdition;
  device?: string;
  os?: string;
  transport?: string;
}

/** 送信結果（画面に返す。本文などは含めない） */
export type FeedbackResult =
  | { ok: true }
  | { ok: false; kind: 'invalid' | 'http' | 'network'; status?: number; message: string };

/** 接続経路を文字列にする。つながっていなければ 'none' */
export function describeTransportForFeedback(connected: boolean, transport: TransportType | null): string {
  if (!connected || !transport) return 'none';
  return transport;
}

/** OS の表記（例: "Windows 10.0.26300"）。ホスト名などは使わない */
export function describeOs(platform: NodeJS.Platform, release: string): string {
  const name =
    platform === 'win32' ? 'Windows' : platform === 'darwin' ? 'macOS' : platform === 'linux' ? 'Linux' : platform;
  return `${name} ${release}`;
}

/** 端末情報を集める（個人を特定しうる値は入れない） */
export function collectDeviceInfo(appVersion: string, edition: LinkFlowEdition): FeedbackDeviceInfo {
  return {
    appVersion,
    edition,
    os: describeOs(process.platform, os.release()),
    device: process.arch
  };
}

/** 送る JSON を作る。空の任意項目は入れず、外した情報も入れない */
export function buildFeedbackPayload(
  request: FeedbackSendRequest,
  preview: FeedbackPreview
): FeedbackPayload {
  const payload: FeedbackPayload = {
    platform: 'pc',
    message: request.message.trim()
  };
  const contact = (request.contact ?? '').trim();
  if (contact) payload.contact = contact;
  if (request.includeDeviceInfo) {
    const info = preview.deviceInfo;
    if (info.appVersion) payload.appVersion = info.appVersion;
    if (info.edition) payload.edition = info.edition;
    if (info.device) payload.device = info.device;
    if (info.os) payload.os = info.os;
  }
  if (request.includeConnection && preview.transport) {
    payload.transport = preview.transport;
  }
  return payload;
}

/** 状態コードに対応する日本語の案内 */
export function describeFeedbackFailure(status: number | null): string {
  if (status === null) return '送れませんでした。インターネットにつながっているか確かめてください';
  if (status === 429) return '送る回数が多すぎます。少し時間をおいてから送ってください';
  if (status === 400 || status === 413) {
    return '内容を送れませんでした。本文が長すぎないか確かめてください';
  }
  return '送れませんでした。時間をおいてもう一度お試しください';
}

/** 中継サーバーの URL からご意見の送信先を作る（末尾の / は除く） */
export function buildFeedbackUrl(relayUrl: string): string {
  return `${relayUrl.trim().replace(/\/+$/, '')}/feedback`;
}

type FetchLike = (url: string, init: RequestInit) => Promise<{ status: number; ok: boolean }>;

/** ご意見を送る。本文・連絡先はログに出さない */
export async function sendFeedback(
  relayUrl: string,
  request: FeedbackSendRequest,
  preview: FeedbackPreview,
  fetchImpl: FetchLike = fetch as unknown as FetchLike,
  timeoutMs: number = FEEDBACK_TIMEOUT_MS
): Promise<FeedbackResult> {
  const message = request.message.trim();
  if (message.length < 1 || message.length > FEEDBACK_MESSAGE_MAX) {
    return { ok: false, kind: 'invalid', message: describeFeedbackFailure(400) };
  }
  const contact = (request.contact ?? '').trim();
  if (contact.length > FEEDBACK_CONTACT_MAX) {
    return { ok: false, kind: 'invalid', message: describeFeedbackFailure(400) };
  }
  const payload = buildFeedbackPayload(request, preview);
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const res = await fetchImpl(buildFeedbackUrl(relayUrl), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
      signal: controller.signal
    });
    if (res.ok) return { ok: true };
    return { ok: false, kind: 'http', status: res.status, message: describeFeedbackFailure(res.status) };
  } catch {
    // エラーの詳細に本文が含まれることはないが、念のためログには出さない
    return { ok: false, kind: 'network', message: describeFeedbackFailure(null) };
  } finally {
    clearTimeout(timer);
  }
}
