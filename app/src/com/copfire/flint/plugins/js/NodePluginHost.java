package com.copfire.flint.plugins.js;

import android.content.Context;

import com.copfire.flint.tools.ShellEngine;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.HashMap;
import java.util.Map;

/**
 * 插件运行在 Linux rootfs 里的真实 Node.js 上（支持 npm 包、ESM、全部 Node API）。
 * 通过 stdin/stdout 逐行 JSON-RPC 通信，进程常驻、崩溃自动重启。
 */
public final class NodePluginHost {
    private static final String HOST_PATH = "/root/.flint/node_host.js";
    private static final String PLUGINS_DIR = "/root/.flint/plugins";
    private static final Object LOCK = new Object();
    private static Context appCtx;
    private static Process proc;
    private static BufferedReader out;
    private static OutputStreamWriter in;
    private static Thread reader;
    private static int nextId = 1;
    private static final Map<Integer, Object[]> WAIT = new HashMap<Integer, Object[]>();
    private static String lastError = "";
    private static final Map<String, JSONArray> TOOLS = new HashMap<String, JSONArray>();

    private NodePluginHost() {}

    public static String lastError() { return lastError; }

    /** 确保 rootfs 里有 node，并且常驻宿主进程已启动。阻塞调用。 */
    private static boolean ensure(Context ctx) {
        synchronized (LOCK) {
            appCtx = ctx.getApplicationContext();
            if (proc != null && alive()) return true;
            try {
                if (!ShellEngine.useAlpine(ctx)) {
                    lastError = "Linux rootfs 未就绪";
                    return false;
                }
                // 把宿主脚本写进 rootfs
                File host = new File(ShellEngine.alpineRoot(ctx), HOST_PATH.substring(1));
                host.getParentFile().mkdirs();
                InputStream is = ctx.getAssets().open("node_host.js");
                FileOutputStream fo = new FileOutputStream(host);
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) > 0) fo.write(buf, 0, n);
                is.close();
                fo.close();
                // 检查 node
                ShellEngine.Result r = ShellEngine.run(ctx, "node -v", 8000);
                if (r == null || r.exit != 0 || r.out == null || r.out.indexOf("v") < 0) {
                    lastError = "rootfs 里尚未有 Node.js（在终端执行 apk add nodejs npm 安装）";
                    return false;
                }
                ProcessBuilder pb = new ProcessBuilder(ShellEngine.shellCommand(ctx, "-c", "node " + HOST_PATH));
                ShellEngine.applyEnv(ctx, pb);
                pb.redirectErrorStream(false);
                proc = pb.start();
                out = new BufferedReader(new InputStreamReader(proc.getInputStream(), "UTF-8"));
                in = new OutputStreamWriter(proc.getOutputStream(), "UTF-8");
                final Process p = proc;
                reader = new Thread(new Runnable() {
                    public void run() {
                        try {
                            String line;
                            while ((line = out.readLine()) != null) {
                                JSONObject o;
                                try { o = new JSONObject(line); } catch (Throwable t) { continue; }
                                int id = o.optInt("id", -1);
                                Object[] slot;
                                synchronized (WAIT) { slot = WAIT.remove(id); }
                                if (slot != null) {
                                    synchronized (slot) { slot[0] = o; slot.notifyAll(); }
                                }
                            }
                        } catch (Throwable ignored) {}
                        synchronized (LOCK) { if (proc == p) proc = null; }
                        synchronized (WAIT) { for (Object[] s : WAIT.values()) { synchronized (s) { s[1] = "node 宿主已退出"; s.notifyAll(); } } WAIT.clear(); }
                    }
                }, "node-host-reader");
                reader.setDaemon(true);
                reader.start();
                lastError = "";
                return true;
            } catch (Throwable t) {
                lastError = "Node 宿主启动失败：" + t;
                return false;
            }
        }
    }

    private static boolean alive() {
        try { proc.exitValue(); return false; } catch (Throwable t) { return true; }
    }

    private static JSONObject rpc(JSONObject req, long timeoutMs) throws Exception {
        synchronized (LOCK) {
            int id = nextId++;
            req.put("id", id);
            Object[] slot = new Object[2];
            synchronized (WAIT) { WAIT.put(id, slot); }
            in.write(req.toString());
            in.write("\n");
            in.flush();
            long deadline = System.currentTimeMillis() + timeoutMs;
            synchronized (slot) {
                while (slot[0] == null && slot[1] == null) {
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) { slot[1] = "调用超时"; break; }
                    slot.wait(left);
                }
            }
            synchronized (WAIT) { WAIT.remove(id); }
            if (slot[1] != null) throw new Exception(String.valueOf(slot[1]));
            return (JSONObject) slot[0];
        }
    }

    private static void copyTree(File from, File to) throws Exception {
        if (from.isDirectory()) {
            to.mkdirs();
            File[] kids = from.listFiles();
            if (kids != null) for (File k : kids) {
                if ("node_modules".equals(k.getName()) && k.isDirectory()) {
                    // node_modules 一并复制，保证 require 正常工作
                }
                copyTree(k, new File(to, k.getName()));
            }
        } else if (from.isFile()) {
            File p = to.getParentFile();
            if (p != null) p.mkdirs();
            FileInputStream fi = new FileInputStream(from);
            FileOutputStream fo = new FileOutputStream(to);
            byte[] buf = new byte[8192];
            int n;
            while ((n = fi.read(buf)) > 0) fo.write(buf, 0, n);
            fi.close();
            fo.close();
        }
    }

    private static String copyPlugin(Context ctx, String pluginId, File dir, File entry) throws Exception {
        File dst = new File(ShellEngine.alpineRoot(ctx), PLUGINS_DIR.substring(1) + "/" + pluginId.replaceAll("[^A-Za-z0-9._-]", "_"));
        if (dst.exists()) deleteTree(dst);
        copyTree(dir, dst);
        String rel = "index.js";
        if (entry != null) {
            try { rel = dir.toURI().relativize(entry.toURI()).getPath(); } catch (Throwable ignored) {}
            if (rel.length() == 0) rel = "index.js";
        }
        return PLUGINS_DIR + "/" + dst.getName() + "/" + rel;
    }

    private static void deleteTree(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
        }
        f.delete();
    }

    /** 加载 Node 插件；返回错误信息，null 表示成功。 */
    public static String load(Context ctx, String pluginId, File dir, File entry) {
        try {
            if (!ensure(ctx)) return lastError;
            String entryInRoot = copyPlugin(ctx, pluginId, dir, entry);
            JSONObject req = new JSONObject();
            req.put("op", "load");
            req.put("id", "0");
            req.put("plugin", pluginId);
            req.put("dir", new File(entryInRoot).getParent());
            req.put("entry", new File(entryInRoot).getName());
            JSONObject r = rpc(req, 60000);
            if (!r.optBoolean("ok", false)) return r.optString("error", "Node 插件加载失败");
            JSONArray ts = r.optJSONArray("tools");
            TOOLS.put(pluginId, ts == null ? new JSONArray() : ts);
            return null;
        } catch (Throwable t) {
            return t.getMessage() == null ? t.toString() : t.getMessage();
        }
    }

    public static JSONArray describe(String pluginId) {
        JSONArray a = TOOLS.get(pluginId);
        return a == null ? new JSONArray() : a;
    }

    public static void unload(String pluginId) {
        if (proc == null) return;
        try {
            JSONObject req = new JSONObject();
            req.put("op", "unload");
            req.put("plugin", pluginId);
            rpc(req, 3000);
        } catch (Throwable ignored) {}
    }

    /** 向所有 Node 插件广播事件（turn/start、tool/call、tool/result、message）。 */
    public static void emitAsync(final String event, final JSONObject payload) {
        if (proc == null) return;
        new Thread(new Runnable() {
            public void run() {
                try {
                    JSONObject req = new JSONObject();
                    req.put("op", "event");
                    req.put("event", event);
                    req.put("payload", payload == null ? new JSONObject() : payload);
                    synchronized (LOCK) {
                        if (in == null) return;
                        in.write(req.toString());
                        in.write("\n");
                        in.flush();
                    }
                } catch (Throwable ignored) {}
            }
        }, "node-host-event").start();
    }

    /** 插件通过 ctx.prompt 贡献的系统提示词片段，拼成一段文本。 */
    public static String promptsText() {
        if (proc == null) return "";
        try {
            JSONObject req = new JSONObject();
            req.put("op", "prompts");
            JSONObject r = rpc(req, 1500);
            JSONArray arr = r.optJSONArray("prompts");
            if (arr == null) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                String t = arr.optString(i, "");
                if (t.length() > 0) { if (sb.length() > 0) sb.append('\n'); sb.append(t); }
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 所有 Node 插件注册的命令。 */
    public static JSONArray commands() {
        if (proc == null) return new JSONArray();
        try {
            JSONObject req = new JSONObject();
            req.put("op", "commands");
            JSONObject r = rpc(req, 4000);
            JSONArray a = r.optJSONArray("commands");
            return a == null ? new JSONArray() : a;
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    /** 执行 Node 插件命令；返回 {"ok":...,"value"/"error":...} JSON 字符串。 */
    public static String runCommand(String pluginId, String name, String argsJson) {
        try {
            JSONObject req = new JSONObject();
            req.put("op", "command");
            req.put("plugin", pluginId);
            req.put("name", name);
            JSONObject args;
            try { args = new JSONObject(argsJson == null ? "{}" : argsJson); } catch (Throwable t) { args = new JSONObject(); }
            req.put("args", args);
            JSONObject r = rpc(req, 15000);
            JSONObject out = new JSONObject();
            out.put("ok", r.optBoolean("ok", false));
            if (r.optBoolean("ok", false)) out.put("value", r.optString("value", ""));
            else out.put("error", r.optString("error", ""));
            return out.toString();
        } catch (Throwable t) {
            try {
                JSONObject out = new JSONObject();
                out.put("ok", false);
                out.put("error", t.getMessage() == null ? String.valueOf(t) : t.getMessage());
                return out.toString();
            } catch (Throwable ignored) { return "{\"ok\":false}"; }
        }
    }

    public static String call(String pluginId, String tool, JSONObject args, long timeoutMs) throws Exception {
        JSONObject req = new JSONObject();
        req.put("op", "call");
        req.put("plugin", pluginId);
        req.put("tool", tool);
        req.put("args", args == null ? new JSONObject() : args);
        JSONObject r = rpc(req, timeoutMs);
        if (!r.optBoolean("ok", false)) throw new Exception(r.optString("error", "工具执行失败"));
        return r.optString("result", "");
    }
}
