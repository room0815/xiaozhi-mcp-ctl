/**
 * 小智 MCP 控制台 · 服务端（OTA 下载 + 用户反馈）
 *
 * 端点：
 *   GET  /                      下载页
 *   GET  /api/version           版本信息 JSON
 *   GET  /api/download          最新版 APK
 *   GET  /api/download?version=x 指定版本 APK
 *   GET  /health                健康检查
 *   POST /api/feedback          提交用户反馈（服务端二次脱敏 + 加密存储）
 *   GET  /admin                 管理后台页面
 *   POST /admin/auth            管理口令登录
 *   GET  /admin/stats           统计
 *   GET  /admin/list            反馈列表
 *   GET  /admin/get?id=         反馈详情（解密）
 *   POST /admin/delete?id=      删除反馈
 *
 * 鉴权：OTA 下载由平台网关的 sharecode 负责；管理后台用独立口令 + 内存 token。
 * 数据安全：用户反馈经双层脱敏后 AES-256-GCM 加密落盘，明文永不写文件。
 */
const http = require('http');
const fs = require('fs');
const path = require('path');
const url = require('url');
const crypto = require('crypto');

const redact = require('./lib/redact');
const store = require('./lib/store');

const PORT = process.env.PORT || 3000;
const PUBLIC = path.join(__dirname, 'public');
const APKS = path.join(PUBLIC, 'apks');
const versionData = JSON.parse(fs.readFileSync(path.join(__dirname, 'version.json'), 'utf8'));
const allowed = new Set(versionData.versions.map(v => v.name));

// 管理口令：环境变量优先，缺省用固定默认值（部署时务必设置 ADMIN_PASS）
const ADMIN_PASS = process.env.ADMIN_PASS || 'xiaozhi-admin-2026';
const adminTokens = new Map(); // token -> 过期时间

const MIME = {
  '.html': 'text/html; charset=utf-8', '.css': 'text/css; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8', '.json': 'application/json; charset=utf-8',
  '.png': 'image/png', '.jpg': 'image/jpeg', '.svg': 'image/svg+xml'
};

function json(res, code, obj) {
  res.writeHead(code, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store'
  });
  res.end(JSON.stringify(obj));
}

function readBody(req, limit) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on('data', c => {
      size += c.length;
      if (size > (limit || 20 * 1024 * 1024)) {
        reject(new Error('payload too large'));
        req.destroy();
        return;
      }
      chunks.push(c);
    });
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')));
    req.on('error', reject);
  });
}

function checkAdmin(req) {
  const t = req.headers['x-admin-token'];
  if (!t) return false;
  const exp = adminTokens.get(t);
  if (!exp) return false;
  if (exp < Date.now()) { adminTokens.delete(t); return false; }
  return true;
}

function serveStatic(res, pathname) {
  let rel = pathname === '/' ? '/index.html' : pathname;
  let safeRel = path.normalize(rel).replace(/^(\.\.[/\\])+/, '');
  const file = path.join(PUBLIC, safeRel);
  if (file.indexOf(PUBLIC) !== 0 || !fs.existsSync(file) || !fs.statSync(file).isFile()) {
    res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
    return res.end('not found');
  }
  const ext = path.extname(file).toLowerCase();
  const cache = pathname === '/' ? 'no-cache' : 'public, max-age=3600';
  res.writeHead(200, { 'Content-Type': MIME[ext] || 'application/octet-stream', 'Cache-Control': cache });
  return fs.createReadStream(file).pipe(res);
}

const server = http.createServer(async function (req, res) {
  let u;
  try { u = url.parse(req.url, true); }
  catch (e) { return json(res, 400, { error: 'bad request' }); }
  const pathname = u.pathname;
  const method = req.method;

  // ---------- 健康检查 ----------
  if (pathname === '/health') {
    res.writeHead(200, { 'Content-Type': 'text/plain; charset=utf-8' });
    return res.end('ok');
  }

  // ---------- OTA：版本信息 ----------
  if (pathname === '/api/version' && method === 'GET') {
    return json(res, 200, versionData);
  }

  // ---------- OTA：下载 APK ----------
  if (pathname === '/api/download' && method === 'GET') {
    const v = u.query.version || versionData.name;
    if (!allowed.has(v)) return json(res, 404, { error: 'version not found' });
    const file = path.join(APKS, 'xiaozhi-mcp-ctl-' + v + '.apk');
    if (!fs.existsSync(file)) return json(res, 404, { error: 'apk not found' });
    const stat = fs.statSync(file);
    res.writeHead(200, {
      'Content-Type': 'application/vnd.android.package-archive',
      'Content-Disposition': 'attachment; filename="xiaozhi-mcp-ctl-' + v + '.apk"',
      'Content-Length': stat.size,
      'Cache-Control': 'no-store'
    });
    return fs.createReadStream(file).pipe(res);
  }

  // ---------- 提交用户反馈 ----------
  if (pathname === '/api/feedback' && method === 'POST') {
    let body;
    try { body = JSON.parse(await readBody(req)); }
    catch (e) { return json(res, 400, { error: 'invalid json' }); }
    if (!body || typeof body !== 'object') return json(res, 400, { error: 'invalid body' });

    // 服务端二次脱敏（skip 掉元信息字段，其余全部递归脱敏）
    const skip = ['id', 'receivedAt', 'appVersion', 'type', 'appVersionCode', 'consent', 'redactionHits'];
    const textHit = redact.countHits(body.text) + redact.countHits(JSON.stringify(body.logs || {}));
    const record = {
      type: body.type === 'auto' ? 'auto' : 'feedback',
      appVersion: String(body.appVersion || '').slice(0, 40),
      appVersionCode: body.appVersionCode || 0,
      consent: body.consent === true,
      text: redact.redactText(body.text || '').slice(0, 20000),
      logs: redact.redactDeep(body.logs || {}, skip),
      device: redact.redactDeep(body.device || {}, skip),
      notes: redact.redactText(body.notes || '').slice(0, 2000),
      images: Array.isArray(body.images) ? body.images.slice(0, 6).map(x => String(x).slice(0, 2 * 1024 * 1024)) : [],
      redactionHits: textHit
    };
    // 没有有效内容则拒绝
    if (!record.text.trim() && !record.logs && !record.images.length) {
      return json(res, 400, { error: 'empty feedback' });
    }
    const id = store.addFeedback(record);
    return json(res, 200, { ok: true, id });
  }

  // ---------- 管理后台：登录 ----------
  if (pathname === '/admin/auth' && method === 'POST') {
    let body;
    try { body = JSON.parse(await readBody(req)); }
    catch (e) { return json(res, 400, { error: 'invalid json' }); }
    if (!body || body.password !== ADMIN_PASS) return json(res, 401, { error: '口令错误' });
    const token = crypto.randomBytes(24).toString('hex');
    adminTokens.set(token, Date.now() + 2 * 60 * 60 * 1000);
    return json(res, 200, { token });
  }

  // ---------- 管理后台：需鉴权 ----------
  if (pathname.indexOf('/admin/') === 0 && pathname !== '/admin/auth') {
    if (!checkAdmin(req)) return json(res, 401, { error: 'unauthorized' });
    if (pathname === '/admin/stats' && method === 'GET') return json(res, 200, store.stats());
    if (pathname === '/admin/list' && method === 'GET') return json(res, 200, store.listFeedback());
    if (pathname === '/admin/get' && method === 'GET') {
      const d = store.getFeedback(u.query.id);
      return d ? json(res, 200, d) : json(res, 404, { error: 'not found' });
    }
    if (pathname === '/admin/delete' && method === 'POST') {
      store.deleteFeedback(u.query.id);
      return json(res, 200, { ok: true });
    }
    return json(res, 404, { error: 'not found' });
  }

  // ---------- 管理后台页面 ----------
  if (pathname === '/admin' && method === 'GET') {
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' });
    return fs.createReadStream(path.join(PUBLIC, 'admin.html')).pipe(res);
  }

  // ---------- 静态文件 ----------
  if (method === 'GET' || method === 'HEAD') return serveStatic(res, pathname);

  return json(res, 404, { error: 'not found' });
});

server.listen(PORT, '0.0.0.0', function () {
  console.log('小智 MCP 控制台服务端已启动，端口 ' + PORT);
});
