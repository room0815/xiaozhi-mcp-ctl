/**
 * 脱敏模块 —— 双层脱敏中的「服务端第二层」
 *
 * 原则：宁可多脱，不可漏脱。所有进入存储的用户文本都必须经过这里。
 * 图片由 App 端用 ML Kit OCR 在本地涂抹后上传，服务端记录脱敏标记并在管理端提示人工复核。
 */
'use strict';

function maskKeep(s, head, tail) {
  if (s.length <= head + tail) return '*'.repeat(s.length);
  return s.slice(0, head) + '*'.repeat(Math.max(1, s.length - head - tail)) + s.slice(-tail);
}

/**
 * 对任意文本做脱敏。输入字符串，返回脱敏后的字符串。
 */
function redactText(input) {
  if (input === null || input === undefined) return '';
  let s = String(input);

  // 1) MCP 接入点 / wss 地址（含 token）——整段替换
  s = s.replace(/wss?:\/\/[^\s'"<>)+，。；]+/gi, '[已脱敏:MCP接入点]');

  // 2) Bearer / token 凭据（覆盖带 ?& 前缀、行首、任意位置的裸 token=xxx）
  s = s.replace(/(Bearer\s+)[A-Za-z0-9._~+/-]+=*/gi, '$1[已脱敏]');
  s = s.replace(/(\b(?:token|key|secret|access_token|api_?key|password|passwd|pwd)\s*=\s*)[A-Za-z0-9._~+/-]{4,}/gi, '$1[已脱敏]');
  s = s.replace(/([?&](?:token|key|secret|access_token|api_?key)=)[^&\s'"<>，。；]+/gi, '$1[已脱敏]');
  s = s.replace(/(token\s*[:：]\s*)[A-Za-z0-9._~+/-]{4,}/gi, '$1[已脱敏]');

  // 3) 手机号（中国大陆）
  s = s.replace(/(?<!\d)(1[3-9]\d)(\d{4})(\d{4})(?!\d)/g, '$1****$3');

  // 4) 身份证号
  s = s.replace(/(?<!\d)([1-9]\d{5})(\d{8})(\d{3}[\dXx])(?!\d)/g, '$1********$3');

  // 5) 银行卡号
  s = s.replace(/(?<!\d)(\d{4})\d{8,11}(\d{4})(?!\d)/g, '$1********$2');

  // 6) 邮箱
  s = s.replace(/([A-Za-z0-9._%+-]+)@([A-Za-z0-9.-]+\.[A-Za-z]{2,})/g, (m, u, d) => u[0] + '***@' + d);

  // 7) IP 地址
  s = s.replace(/(?<!\d)(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})(?!\d)/g, '$1.$2.*.*');

  // 8) 微信号 / QQ 号显式标注
  s = s.replace(/(微信号|微信|wx|wechat)\s*[:：]\s*[A-Za-z0-9_-]{5,20}/gi, '$1: [已脱敏]');
  s = s.replace(/(QQ|qq号)\s*[:：]\s*\d{5,12}/gi, '$1: [已脱敏]');

  // 9) 姓名+电话等常见组合里的 11 位数字兜底
  s = s.replace(/(?<!\d)(\d{3})\d{4}(\d{4})(?!\d)/g, '$1****$2');

  return s;
}

/**
 * 递归脱敏对象/数组里的所有字符串字段。
 * skipKeys 中的字段名原样保留（如 id、时间戳、版本号等非用户内容）。
 */
function redactDeep(value, skipKeys) {
  const skip = new Set(skipKeys || []);
  if (typeof value === 'string') return redactText(value);
  if (Array.isArray(value)) return value.map(v => redactDeep(v, skipKeys));
  if (value && typeof value === 'object') {
    const out = {};
    for (const k of Object.keys(value)) {
      out[k] = skip.has(k) ? value[k] : redactDeep(value[k], skipKeys);
    }
    return out;
  }
  return value;
}

/**
 * 统计脱敏命中数量，用于管理端提示「此条包含敏感信息，已自动脱敏」。
 */
function countHits(input) {
  if (!input) return 0;
  const s = String(input);
  const patterns = [
    /wss?:\/\//gi, /Bearer\s+/gi, /1[3-9]\d{9}/g,
    /[1-9]\d{5}\d{8}\d{3}[\dXx]/g, /@[A-Za-z0-9.-]+\.[A-Za-z]{2,}/g
  ];
  let n = 0;
  for (const re of patterns) n += (s.match(re) || []).length;
  return n;
}

module.exports = { redactText, redactDeep, countHits };
