/**
 * 加密存储模块 —— 用户反馈数据的落盘
 *
 * 设计要点：
 *  - 每条反馈用 AES-256-GCM 加密，认证标签防篡改
 *  - 主密钥来自环境变量 FEEDBACK_KEY，缺省时从 data/.key 读取（该文件绝不进公开仓库）
 *  - 明文永不落盘；管理端查看时才在内存中解密
 *  - 图片为 App 端本地 OCR 涂抹后的脱敏图，此处只做密文保存
 */
'use strict';

const crypto = require('crypto');
const fs = require('fs');
const path = require('path');

const DATA_DIR = process.env.FEEDBACK_DATA_DIR || path.join(__dirname, '..', 'data');
const KEY_FILE = path.join(DATA_DIR, '.key');
const INDEX_FILE = path.join(DATA_DIR, 'index.json.enc');

function ensureDir() {
  if (!fs.existsSync(DATA_DIR)) fs.mkdirSync(DATA_DIR, { recursive: true });
}

/** 获取 32 字节主密钥 */
function getKey() {
  ensureDir();
  if (process.env.FEEDBACK_KEY) {
    return crypto.createHash('sha256').update(process.env.FEEDBACK_KEY).digest();
  }
  if (fs.existsSync(KEY_FILE)) {
    return fs.readFileSync(KEY_FILE);
  }
  const key = crypto.randomBytes(32);
  fs.writeFileSync(KEY_FILE, key, { mode: 0o600 });
  return key;
}

function encrypt(obj) {
  const key = getKey();
  const iv = crypto.randomBytes(12);
  const cipher = crypto.createCipheriv('aes-256-gcm', key, iv);
  const plain = Buffer.from(JSON.stringify(obj), 'utf8');
  const enc = Buffer.concat([cipher.update(plain), cipher.final()]);
  const tag = cipher.getAuthTag();
  return {
    v: 1,
    iv: iv.toString('base64'),
    tag: tag.toString('base64'),
    data: enc.toString('base64')
  };
}

function decrypt(blob) {
  const key = getKey();
  const decipher = crypto.createDecipheriv('aes-256-gcm', key, Buffer.from(blob.iv, 'base64'));
  decipher.setAuthTag(Buffer.from(blob.tag, 'base64'));
  const plain = Buffer.concat([
    decipher.update(Buffer.from(blob.data, 'base64')),
    decipher.final()
  ]);
  return JSON.parse(plain.toString('utf8'));
}

function saveEncrypted(file, blob) {
  ensureDir();
  fs.writeFileSync(path.join(DATA_DIR, file), JSON.stringify(blob), { mode: 0o600 });
}

function readEncrypted(file) {
  const p = path.join(DATA_DIR, file);
  if (!fs.existsSync(p)) return null;
  return JSON.parse(fs.readFileSync(p, 'utf8'));
}

/** 追加一条反馈，返回记录 id */
function addFeedback(record) {
  const id = Date.now().toString(36) + '-' + crypto.randomBytes(4).toString('hex');
  record.id = id;
  record.receivedAt = new Date().toISOString();
  saveEncrypted('fb-' + id + '.json.enc', encrypt(record));

  // 索引只存 id 与元信息（不含用户内容），便于列表展示
  let index = [];
  const idxBlob = readEncrypted('index.json.enc');
  if (idxBlob) {
    try { index = decrypt(idxBlob); } catch (e) { index = []; }
  }
  index.unshift({
    id,
    receivedAt: record.receivedAt,
    type: record.type || 'feedback',
    appVersion: record.appVersion || '',
    hasImages: !!(record.images && record.images.length),
    redactionHits: record.redactionHits || 0
  });
  saveEncrypted('index.json.enc', encrypt(index));
  return id;
}

function listFeedback() {
  const idxBlob = readEncrypted('index.json.enc');
  if (!idxBlob) return [];
  try { return decrypt(idxBlob); } catch (e) { return []; }
}

function getFeedback(id) {
  const blob = readEncrypted('fb-' + id + '.json.enc');
  if (!blob) return null;
  try { return decrypt(blob); } catch (e) { return null; }
}

function deleteFeedback(id) {
  const p = path.join(DATA_DIR, 'fb-' + id + '.json.enc');
  if (fs.existsSync(p)) fs.unlinkSync(p);
  let index = listFeedback().filter(x => x.id !== id);
  saveEncrypted('index.json.enc', encrypt(index));
}

function stats() {
  const list = listFeedback();
  return {
    total: list.length,
    withImages: list.filter(x => x.hasImages).length,
    autoReports: list.filter(x => x.type === 'auto').length
  };
}

module.exports = {
  addFeedback, listFeedback, getFeedback, deleteFeedback, stats,
  encrypt, decrypt, DATA_DIR, KEY_FILE
};
