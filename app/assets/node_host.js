// Flint Node.js 插件宿主：常驻进程，按行 JSON 收发。
// 请求: {id, op:"load"|"call"|"unload"|"describe"|"ping", ...}  回应: {id, ok, ...}
const readline = require('readline');
const path = require('path');
const url = require('url');
const { createRequire } = require('module');

const plugins = new Map();

function reply(obj) { process.stdout.write(JSON.stringify(obj) + '\n'); }

function eventBus() {
  const map = new Map();
  return {
    on(name, fn) { if (!map.has(name)) map.set(name, []); map.get(name).push(fn); return () => { const a = map.get(name) || []; const i = a.indexOf(fn); if (i >= 0) a.splice(i, 1); }; },
    emit(name, ...args) { (map.get(name) || []).slice().forEach(f => { try { f(...args); } catch (e) { console.error(e); } }); },
  };
}

async function loadPlugin(req) {
  const dir = req.dir;
  const pkgPath = path.join(dir, 'package.json');
  let entry = req.entry || 'index.js';
  let pkg = {};
  try { pkg = JSON.parse(require('fs').readFileSync(pkgPath, 'utf8')); entry = pkg.main || pkg.module || 'index.js'; } catch (e) {}
  const requireFrom = createRequire(path.join(dir, 'package.json'));
  const state = { tools: [], disposers: [], name: pkg.name || req.id };
  const ctx = {
    logger: (...a) => console.error('[plugin]', ...a),
    tools: { register(def) { if (def && def.name) state.tools.push(def); return def; } },
    on(name, fn) { state.disposers.push(eventBus().on(name, fn)); },
    once(name, fn) { ctx.on(name, fn); },
    plugin() { /* 子插件占位：直接忽略，不阻断加载 */ },
    service(name) { return undefined; },
    provide() {}, get() { return undefined; },
    emit() {},
    config: pkg.flint || pkg.cordis || {},
  };
  let mod;
  try {
    mod = requireFrom(path.resolve(dir, entry));
  } catch (e) {
    if (e && (e.code === 'ERR_REQUIRE_ESM' || /Cannot use import statement|Unexpected token 'export'/.test(String(e.message)))) {
      mod = await import(url.pathToFileURL(path.resolve(dir, entry)).href);
    } else throw e;
  }
  const apply = (mod && (mod.apply || (mod.default && mod.default.apply))) || (typeof mod === 'function' ? mod : null);
  if (typeof apply !== 'function') throw new Error('插件入口没有导出 apply(ctx)');
  await apply(ctx);
  plugins.set(req.id, state);
  return state.tools.map(t => ({ name: t.name, description: t.description || t.name, parameters: t.parameters || t.inputSchema || { type: 'object', properties: {} } }));
}

const rl = readline.createInterface({ input: process.stdin });
rl.on('line', async (line) => {
  line = line.trim();
  if (!line) return;
  let req;
  try { req = JSON.parse(line); } catch (e) { return; }
  const id = req.id;
  try {
    if (req.op === 'ping') { reply({ id, ok: true, node: process.version }); return; }
    if (req.op === 'load') {
      const tools = await loadPlugin(req);
      reply({ id, ok: true, tools });
      return;
    }
    if (req.op === 'unload') { plugins.delete(req.plugin); reply({ id, ok: true }); return; }
    if (req.op === 'call') {
      const st = plugins.get(req.plugin);
      if (!st) throw new Error('插件未加载: ' + req.plugin);
      let tool = null;
      for (const t of st.tools) if (t.name === req.tool) { tool = t; break; }
      if (!tool) throw new Error('找不到工具: ' + req.tool);
      if (typeof tool.execute !== 'function') throw new Error('工具没有 execute');
      let r = await tool.execute(req.args || {}, ctxArg());
      if (r === undefined || r === null) r = '';
      reply({ id, ok: true, result: typeof r === 'string' ? r : JSON.stringify(r) });
      return;
    }
    reply({ id, ok: false, error: '未知操作: ' + req.op });
  } catch (e) {
    reply({ id, ok: false, error: (e && e.message) ? e.message : String(e) });
  }
});
function ctxArg() { return { signal: undefined }; }
