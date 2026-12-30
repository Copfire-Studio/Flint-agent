// Flint Node.js 插件宿主：常驻进程，逐行 JSON-RPC。
const readline = require('readline');
const path = require('path');
const url = require('url');
const { createRequire } = require('module');

const fs = require('fs');
const plugins = new Map();   // id -> { tools:[], commands:{}, disposers:[], dir, ctx }
const services = new Map();  // name -> { value, owner }

function reply(o) { process.stdout.write(JSON.stringify(o) + '\n'); }

function makeCtx(rootId, state) {
  const ctx = {
    logger: { info: (...a) => {}, warn: (...a) => console.error('[plugin]', ...a), error: (...a) => console.error('[plugin]', ...a), debug: (...a) => {} },
    config: state.config || {},
    tools: { register(def) { if (!def || !def.name) throw new Error('工具缺少 name'); state.tools.push(def); return def; } },
    on(name, fn) {
      const bus = state.bus || (state.bus = {});
      const arr = bus[name] || (bus[name] = []);
      arr.push(fn);
      const off = () => { const i = arr.indexOf(fn); if (i >= 0) arr.splice(i, 1); };
      state.disposers.push(off);
      return off;
    },
    once(name, fn) { const off = ctx.on(name, (...a) => { off(); return fn(...a); }); return off; },
    emit(name, ...args) { (state.bus && state.bus[name] || []).slice().forEach(f => { try { f(...args); } catch (e) { console.error(e); } }); },
    effect(fn) { const d = fn(); if (typeof d === 'function') state.disposers.push(d); return () => {}; },
    dispose(fn) { if (typeof fn === 'function') state.disposers.push(fn); },
    service(name, impl) {
      name = String(name);
      services.set(name, { value: impl, owner: rootId });
      state.disposers.push(() => { const cur = services.get(name); if (cur && cur.owner === rootId) services.delete(name); });
      return impl;
    },
    provide(name, impl) { return ctx.service(name, impl); },
    get(name) { const s = services.get(String(name)); return s ? s.value : undefined; },
    command(name, desc, fn) {
      if (typeof desc === 'function') { fn = desc; desc = ''; }
      state.commands[String(name)] = { plugin: rootId, name: String(name), desc: String(desc || ''), fn };
      state.disposers.push(() => { delete state.commands[String(name)]; });
      return () => { delete state.commands[String(name)]; };
    },
    plugin(p, cfg) {
      try {
        const child = makeCtx(rootId, state);
        if (typeof p === 'function') { p(child, cfg); return () => {}; }
        if (p && typeof p.apply === 'function') { p.apply(child, cfg); return () => {}; }
        if (typeof p === 'string') {
          const req = createRequire(path.join(state.dir, 'noop.js'));
          let mod = req(p);
          if (typeof mod === 'function') { mod(child, cfg); return () => {}; }
          if (mod && typeof mod.apply === 'function') { mod.apply(child, cfg); return () => {}; }
        }
      } catch (e) { console.error('[plugin] 子插件加载失败', e && e.message); }
      return () => {};
    },
    inject(deps, fn) { let out; try { out = fn(ctx); } catch (e) { console.error(e); } return out || (() => {}); },
    using() { return ctx; },
    scope() { return ctx; },
    isolate() { return ctx; },
    set(key, val) { state.config[key] = val; return () => {}; },
    prompt(frag) { state.prompts.push(frag); return () => { const i = state.prompts.indexOf(frag); if (i >= 0) state.prompts.splice(i, 1); }; },
    storage: (function () {
      const dir = path.join('/root/.flint/data', String(rootId).replace(/[^A-Za-z0-9._-]/g, '_'));
      const file = path.join(dir, 'storage.json');
      function load() { try { return JSON.parse(fs.readFileSync(file, 'utf8')); } catch (e) { return {}; } }
      function save(o) { try { fs.mkdirSync(dir, { recursive: true }); fs.writeFileSync(file, JSON.stringify(o)); } catch (e) {} }
      return {
        async get(k, def) { const o = load(); return Object.prototype.hasOwnProperty.call(o, k) ? o[k] : def; },
        async set(k, v) { const o = load(); o[k] = v; save(o); },
        async delete(k) { const o = load(); delete o[k]; save(o); },
        async keys() { return Object.keys(load()); },
      };
    })(),
    timer: { setTimeout, setInterval, clearTimeout, clearInterval },
    // 无界面渲染能力：保留空入口，避免插件崩
    slots: new Proxy({}, { get: () => () => undefined }),
    client: new Proxy({}, { get: () => () => undefined }),
    render() { return null; }
  };
  return ctx;
}

async function loadPlugin(req) {
  const dir = req.dir;
  let entry = req.entry || 'index.js';
  let pkg = {};
  try { pkg = JSON.parse(require('fs').readFileSync(path.join(dir, 'package.json'), 'utf8')); entry = pkg.main || pkg.module || req.entry || 'index.js'; } catch (e) {}
  const state = { dir, tools: [], commands: {}, disposers: [], prompts: [], config: pkg.flint || pkg.cordis || {}, bus: {} };
  const ctx = makeCtx(req.id, state);
  const requireFrom = createRequire(path.join(dir, 'package.json'));
  let mod;
  try {
    mod = requireFrom(path.resolve(dir, entry));
  } catch (e) {
    if (e && (e.code === 'ERR_REQUIRE_ESM' || /Cannot use import statement|Unexpected token 'export'/.test(String(e.message)))) {
      mod = await import(url.pathToFileURL(path.resolve(dir, entry)).href);
    } else throw e;
  }
  const apply = (mod && (mod.apply || (mod.default && mod.default.apply))) || (typeof mod === 'function' ? mod : (typeof mod === 'object' && typeof mod.default === 'function' ? mod.default : null));
  if (typeof apply !== 'function') throw new Error('插件入口没有导出 apply(ctx)');
  await apply(ctx, state.config);
  plugins.set(req.id, state);
  return state;
}

function unloadPlugin(id) {
  const st = plugins.get(id);
  if (!st) return;
  for (const d of st.disposers) { try { d(); } catch (e) {} }
  for (const k of Object.keys(st.commands)) delete st.commands[k];
  st.tools = [];
  plugins.delete(id);
}

const rl = readline.createInterface({ input: process.stdin });
rl.on('line', async (line) => {
  line = line.trim();
  if (!line) return;
  let req; try { req = JSON.parse(line); } catch (e) { return; }
  const id = req.id;
  try {
    if (req.op === 'ping') { reply({ id, ok: true, node: process.version }); return; }
    if (req.op === 'event') {
      const ev = String(req.event || ''), payload = req.payload || {};
      for (const st of plugins.values()) {
        const arr = (st.bus && st.bus[ev]) || [];
        arr.slice().forEach(f => { try { const r = f(payload); if (r && r.catch) r.catch(e => console.error(e)); } catch (e) { console.error(e); } });
      }
      return;
    }
    if (req.op === 'load') {
      const st = await loadPlugin(req);
      const cmds = Object.values(st.commands).map(c => ({ plugin: c.plugin, name: c.name, desc: c.desc }));
      reply({ id, ok: true, tools: st.tools.map(t => ({ name: t.name, description: t.description || t.name, parameters: t.parameters || t.inputSchema || { type: 'object', properties: {} } })), commands: cmds });
      return;
    }
    if (req.op === 'unload') { unloadPlugin(req.plugin); reply({ id, ok: true }); return; }
    if (req.op === 'prompts') {
      const out = [];
      for (const st of plugins.values()) for (const f of st.prompts) {
        try { const v = typeof f === 'function' ? f() : f; if (v) out.push(String(v)); } catch (e) {}
      }
      reply({ id, ok: true, prompts: out });
      return;
    }
    if (req.op === 'commands') {
      const out = [];
      for (const st of plugins.values()) for (const c of Object.values(st.commands)) out.push({ plugin: c.plugin, name: c.name, desc: c.desc });
      reply({ id, ok: true, commands: out });
      return;
    }
    if (req.op === 'command') {
      let found = null;
      for (const st of plugins.values()) { if (st.commands[req.name]) { found = st.commands[req.name]; break; } }
      if (req.plugin) { const st = plugins.get(req.plugin); if (st && st.commands[req.name]) found = st.commands[req.name]; }
      if (!found) throw new Error('找不到命令: ' + req.name);
      const args = req.args || {};
      const r = await found.fn({ text: args.text || '', args: args });
      const val = r === undefined || r === null ? '' : (typeof r === 'string' ? r : JSON.stringify(r));
      reply({ id, ok: true, value: val });
      return;
    }
    if (req.op === 'call') {
      const st = plugins.get(req.plugin);
      if (!st) throw new Error('插件未加载: ' + req.plugin);
      let tool = null;
      for (const t of st.tools) if (t.name === req.tool) { tool = t; break; }
      if (!tool) throw new Error('找不到工具: ' + req.tool);
      if (typeof tool.execute !== 'function') throw new Error('工具没有 execute');
      let r = await tool.execute(req.args || {});
      if (r === undefined || r === null) r = '';
      reply({ id, ok: true, result: typeof r === 'string' ? r : JSON.stringify(r) });
      return;
    }
    reply({ id, ok: false, error: '未知操作: ' + req.op });
  } catch (e) {
    reply({ id, ok: false, error: (e && e.message) ? e.message : String(e) });
  }
});
