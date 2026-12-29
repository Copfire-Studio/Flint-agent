package com.copfire.flint.service;

import com.copfire.flint.ui.Tr;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

import com.copfire.flint.kernel.C;
import com.copfire.flint.kernel.QqApi;
import com.copfire.flint.kernel.QqConfig;
import com.copfire.flint.kernel.QqProtocol;
import com.copfire.flint.kernel.QqSocket;
import com.copfire.flint.kernel.SecureStore;
import com.copfire.flint.kernel.SessionStore;
import com.copfire.flint.kernel.SessionMeta;
import android.content.SharedPreferences;
import com.copfire.flint.llm.AgentLoop;
import com.copfire.flint.llm.LlmClient;
import com.copfire.flint.tools.ToolRuntime;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * QQ 机器人常驻服务。
 *
 * <p>官方只提供 WebSocket 长连接（手机无公网回调），所以这里维持一条连接：
 * 收到 HELLO 开始心跳、发 identify、收到消息交给 Agent 跑一轮，再用
 * 被动回复（带 msg_id）把结果发回去。
 *
 * <p>被动回复有官方限制：5 分钟内、同一 msg_id 最多 5 条。所以先回
 * 「处理中」，结果作为第二条。
 */
public class QqBotService extends Service {

    private static final String CHANNEL = "dsh_qq_bot";
    private static final int NOTI_ID = 4300;
    /** QQ 聊天记录统一放在这个分组里，每个群/好友各自一个会话。 */
    private static final String CHAT_GROUP = "QQ机器人";
    /** 每个聊天（kind:openid）对应哪个会话 id + 标题，重启后复用。 */
    private static final String CHAT_MAP_PREFS = "qq_chat_sessions";

    /** 已处理过的消息 id，避免重连后重复回复。 */
    private final Set<String> seen = new LinkedHashSet<String>();
    private QqSocket socket;
    private volatile boolean running = false;
    private String token = "";
    private long tokenExpireAt = 0;
    private volatile Long seq = null;
    private volatile long lastAckAt = 0;
    private volatile int hbSent = 0;
    private volatile int hbAck = 0;
    private volatile int connSeq = 0;
    /** 当前正在跑的循环，供看门狗取消。 */
    private volatile AgentLoop currentLoop;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!startForegroundCompat()) return START_NOT_STICKY;
        try {
            new SessionStore(this).addGroup(CHAT_GROUP);
        } catch (Throwable ignored) {}
        status(Tr.s("服务已启动，正在连接…"));
        if (!running) {
            running = true;
            new Thread(new Runnable() {
                public void run() { loop(); }
            }, "qq-bot").start();
        }
        return START_STICKY;
    }

    /**
     * 建立前台通知。
     *
     * <p>必须成功：startForegroundService 之后如果没在 5 秒内调用
     * startForeground，系统会直接杀掉进程——用户看到的就是「点启用，
     * 应用重启了一遍」。所以这里逐级降级，绝不静默失败。
     */
    private boolean startForegroundCompat() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (android.os.Build.VERSION.SDK_INT >= 26 && nm != null) {
                nm.createNotificationChannel(new NotificationChannel(CHANNEL, Tr.s("QQ 机器人"),
                        NotificationManager.IMPORTANCE_LOW));
            }
        } catch (Throwable ignored) {}

        Notification n = buildNotification();
        try {
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTI_ID, n, 0x00000001);   // dataSync
            } else if (android.os.Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTI_ID, n, 0);
            } else {
                startForeground(NOTI_ID, n);
            }
            return true;
        } catch (Throwable e) {
            QqConfig.setStatus(this, Tr.s("前台服务启动失败：") + e.getMessage());
            try {
                // 再退一步：不声明类型
                startForeground(NOTI_ID, n);
                return true;
            } catch (Throwable e2) {
                // 彻底不行就自己退出，避免被系统判定超时后杀进程
                stopSelf();
                return false;
            }
        }
    }

    /** 通知构建单独兜底：任何一个 API 出问题都退回最简通知。 */
    private Notification buildNotification() {
        try {
            // Android 8+ 必须指定 channel，否则 startForeground 会抛异常，
            // 服务起不来 → 系统杀进程 → 用户看到「点了启用就崩一下重启」。
            Notification.Builder b = android.os.Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, CHANNEL)
                    : new Notification.Builder(this);
            return b.setContentTitle(Tr.s("QQ 机器人运行中"))
                    .setSmallIcon(android.R.drawable.stat_notify_chat)
                    .setOngoing(true)
                    .build();
        } catch (Throwable e) {
            return new Notification();
        }
    }

    /** 主循环：连接 → 断线退避重连。 */
    private void loop() {
        int backoff = 5;
        while (running) {
            try {
                if (!ensureToken()) {
                    status(Tr.s("获取 token 失败，稍后重试"));
                    sleep(15000);
                    continue;
                }
                String gw = QqApi.gateway(token);
                if (gw.length() == 0) {
                    status(Tr.s("获取网关失败"));
                    sleep(15000);
                    continue;
                }

                final QqSocket s = new QqSocket();
                socket = s;
                s.connect(gw, new QqSocket.Listener() {
                    public void onOpen() {
                        status(Tr.s("已握手，等待 READY…"));
                        QqConfig.log(QqBotService.this, "WS 握手成功（第 " + (++connSeq) + " 次连接）");
                    }

                    public void onText(String text) {
                        try {
                            handleFrame(s, text);
                        } catch (Throwable ignored) {}
                    }

                    public void onClosed(String reason) {
                        status(reason);
                        // 断开必须进日志：控制台判「在线」就看连接是否持续，
                        // 之前只改了状态文字，日志里看不出断没断过。
                        QqConfig.log(QqBotService.this, "连接断开：" + reason);
                    }
                });
                backoff = 5;
                while (running && s.isOpen()) sleep(1000);
            } catch (Throwable e) {
                String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                status(Tr.s("连接失败：") + msg);
                QqConfig.log(this, Tr.s("连接失败：") + msg);
            }
            if (socket != null && socket.lastError().length() > 0) {
                status(Tr.s("连接异常：") + socket.lastError());
            }
            closeSocket();
            if (!running) break;
            QqConfig.log(this, "准备重连，等待 " + backoff + "s");
            sleep(backoff * 1000);
            backoff = Math.min(60, backoff * 2);
        }
    }

    private void handleFrame(QqSocket s, String text) {
        QqProtocol.Frame f = QqProtocol.parseFrame(text);
        if (f == null) {
            QqConfig.log(this, "无法解析的帧：" + text);
            return;
        }
        if (f.op == QqProtocol.OP_HEARTBEAT_ACK) {
            hbAck++;
            lastAckAt = System.currentTimeMillis();
            return;   // ACK 本身不写日志，避免刷满；心跳线程会汇总
        }
        QqConfig.log(this, "op=" + f.op + (f.type.length() > 0 ? " t=" + f.type : ""));
        if (f.seq > 0) seq = Long.valueOf(f.seq);

        switch (f.op) {
            case QqProtocol.OP_HELLO: {
                int interval = f.d == null ? 30000 : f.d.optInt("heartbeat_interval", 30000);
                QqConfig.log(this, "HELLO 心跳间隔=" + interval + "ms");
                try {
                    s.send(QqProtocol.identify(token, QqProtocol.FULL_INTENTS));
                } catch (Throwable ignored) {}
                startHeartbeat(s, interval);
                return;
            }
            case QqProtocol.OP_RECONNECT:
            case QqProtocol.OP_INVALID_SESSION:
                closeSocket();
                return;
            case QqProtocol.OP_DISPATCH:
                if ("READY".equals(f.type)) {
                    // 记下机器人自己的 ID 与 session：用来核对「App 连的是不是
                    // 你在 QQ 里聊的那个机器人」，也是控制台显示在线与否的凭据。
                    String botId = "";
                    String session = "";
                    if (f.d != null) {
                        org.json.JSONObject u = f.d.optJSONObject("user");
                        if (u != null) botId = u.optString("id", "");
                        session = f.d.optString("session_id", "");
                    }
                    QqConfig.log(this, "READY bot=" + botId
                            + (session.length() > 8 ? " session=" + session.substring(0, 8) : ""));
                    startEventProbe();
                    status(Tr.s("已就绪（bot ") + botId + Tr.s("，等待消息）"));
                    return;
                }
                onDispatch(s, f);
                return;
            default:
                return;
        }
    }

    /**
     * 心跳线程。
     *
     * <p>官方网关约 90 秒收不到心跳就会断开（日志里那次 89 秒的
     * connection abort 正是这个）。以前这里只发不记，发没发出去、
     * 有没有被 ACK 完全看不见。现在每次发送与 ACK 都留痕；连续两拍
     * 没有 ACK 就主动重连，而不是等服务器踢。
     */
    private void startHeartbeat(final QqSocket s, final int intervalMs) {
        final int iv = Math.max(5000, intervalMs);
        lastAckAt = System.currentTimeMillis();
        new Thread(new Runnable() {
            public void run() {
                // 第一拍要等满一个间隔再发：官方 SDK 用 setInterval，
                // 之前在 HELLO 后立刻发了一个 seq=null 的心跳，属于抢跑。
                while (running && s.isOpen()) {
                    sleep(iv);
                    if (!s.isOpen()) return;
                    try {
                        hbSent++;
                        QqConfig.log(QqBotService.this, "心跳 #" + hbSent + " 发送 seq=" + seq);
                        s.send(QqProtocol.heartbeat(seq));
                    } catch (Throwable e) {
                        QqConfig.log(QqBotService.this, "心跳发送失败：" + e.getMessage());
                    }
                    if (s.isOpen() && System.currentTimeMillis() - lastAckAt > iv * 2L) {
                        QqConfig.log(QqBotService.this, "心跳超时（已发 " + hbSent
                                + "，ACK " + hbAck + "），主动重连");
                        s.close();
                        return;
                    }
                }
            }
        }, "qq-heartbeat").start();
    }

    private void onDispatch(final QqSocket s, QqProtocol.Frame f) {
        final QqProtocol.Incoming in = QqProtocol.incoming(f);
        if (in == null) {
            // 事件类型认识但解析不出消息，说明字段结构和预期不同，必须留痕
            if (QqProtocol.EVENT_GROUP_AT.equals(f.type) || QqProtocol.EVENT_C2C.equals(f.type)) {
                QqConfig.log(this, "事件无法解析：" + f.type + " d=" + (f.d == null ? "null" : f.d.toString()));
            }
            return;
        }
        QqConfig.log(this, "收到 " + in.kind + " " + in.openid + "：" + shorten(in.content));
        if (!seen.contains(in.dedupKey())) {
            seen.add(in.dedupKey());
            if (seen.size() > 500) seen.clear();      // 避免无限增长
            // 记下来源，方便用户把它们加入名单
            QqConfig.noteSource(this, in.kind, in.openid);
            if (!QqConfig.allowed(this, in.kind, in.openid)) {
                status(Tr.s("已忽略一条消息（不在允许范围）：") + in.kind + " " + in.openid);
                return;
            }
            int limit = QqConfig.dailyLimit(this);
            if (limit > 0 && QqConfig.todayCount(this) >= limit) {
                status(Tr.s("已达到今日回复上限 ") + limit + Tr.s(" 条"));
                return;
            }
            QqConfig.bumpToday(this);
            if (in.content.trim().length() == 0) return;

            // 不再先回「收到，正在处理…」，生成完直接用这条 msg_id 被动回复；
            // 只有超过 45 秒还没生成好才发一句进度提醒（见 startWatchdog）。
            final boolean[] done = {false};
            // 看门狗：先安抚一句，再硬性中止，避免用户那边一直「正在输入」
            startWatchdog(in, done, 45, 180);
            new Thread(new Runnable() {
                public void run() {
                    String answer;
                    try {
                        if (QqConfig.commandsEnabled(QqBotService.this) && in.content.trim().startsWith("/")) {
                            answer = handleCommand(in);
                        } else {
                            answer = runAgent(in);
                        }
                    } catch (Throwable e) {
                        answer = Tr.s("处理时出错：") + e.getMessage();
                    }
                    done[0] = true;
                    if (answer == null || answer.trim().length() == 0) {
                        answer = Tr.s("（没有生成内容）");
                    }
                    reply(in, answer, 2);
                }
            }, "qq-reply").start();
        }
    }

    /** 跑一轮 Agent（每个聊天独立会话，群聊里按发送者区分身份），返回文本结果。 */
    private String runAgent(final QqProtocol.Incoming in) {
        final StringBuilder out = new StringBuilder();
        QqConfig.log(this, "开始生成…");
        try {
            String base = getSharedPreferences(C.SP_NAME, MODE_PRIVATE)
                    .getString(C.KEY_BASE_URL, C.DEFAULT_BASE_URL);
            String key = new com.copfire.flint.kernel.SessionStore(this).activeKey();
            String model = getSharedPreferences(C.SP_NAME, MODE_PRIVATE)
                    .getString(C.KEY_MODEL, C.MODEL_CHAT);
            if (key.length() == 0) return Tr.s("本机还没有配置 API Key。");

            SessionStore sessions = new SessionStore(this);
            sessions.addGroup(CHAT_GROUP);
            String sid = ensureChatSession(sessions, in);
            JSONArray history = loadModelHistory(sessions, sid);
            String prompt = "group".equals(in.kind) ? speakerLine(in) : in.content;

            LlmClient client = new LlmClient(this, base, key, model, 8192);
            client.setReasoningLevel(QqConfig.thinking(this));
            client.skipWebSwitch = true; // 联网工具由 QQ 权限开关决定（ToolRuntime.setQqGate）
            ToolRuntime tools = new ToolRuntime(this);
            // QQ 机器人工具权限：总开关 + 无障碍 / 终端 / 联网 独立开关
            tools.setQqGate(QqConfig.tasksEnabled(this), QqConfig.allowA11y(this),
                    QqConfig.allowShell(this), QqConfig.allowWeb(this));
            AgentLoop loop = new AgentLoop(client, tools, systemPrompt());
            currentLoop = loop;
            loop.run(history, prompt, new AgentLoop.Sink() {
                public void onDelta(String d) { out.append(d); }
                public void onToolCall(String name, String args) {}
                public void onToolResult(String name, String result) {}
                public void onError(String msg) { out.append(Tr.s("[错误] ")).append(msg); }
            });

            QqConfig.log(this, "生成完成，长度 " + out.length());
            if (QqConfig.keepHistory(this)) sessions.saveHistoryKeepTitle(sid, history);
        } catch (Throwable e) {
            QqConfig.log(this, "生成异常：" + e.getMessage());
            if (out.length() == 0) return Tr.s("处理失败：") + e.getMessage();
        }
        String text = out.toString().trim();
        if (text.length() == 0) text = Tr.s("（没有产生回复）");
        return text.length() > 1500 ? text.substring(0, 1500) + "…" : text;
    }

    /** QQ 里允许的 / 指令（需先在设置里打开「允许执行指令」）。 */
    private String handleCommand(QqProtocol.Incoming in) {
        String cmd = in.content.trim();
        int sp = cmd.indexOf(' ');
        String name = (sp < 0 ? cmd : cmd.substring(0, sp)).toLowerCase();
        String arg = sp < 0 ? "" : cmd.substring(sp + 1).trim();
        if ("/help".equals(name)) {
            return Tr.s("可用指令：\n/clear 清空本会话的聊天记录\n/thinking 0-5 设置推理强度\n/memory on|off 开关提示词预设\n/help 查看这条说明");
        }
        SessionStore sessions = new SessionStore(this);
        String sid = ensureChatSession(sessions, in);
        if ("/clear".equals(name)) {
            sessions.saveHistoryKeepTitle(sid, new JSONArray());
            return Tr.s("已清空当前会话的聊天记录");
        }
        if ("/thinking".equals(name)) {
            if (!arg.matches("\\d+")) return Tr.s("参数要是 0-5 的数字");
            int lv = Integer.parseInt(arg);
            if (lv < 0 || lv > 5) return Tr.s("参数超出范围，只接受 0-5");
            QqConfig.setThinking(this, String.valueOf(lv));
            return Tr.s("推理强度已设为 ") + lv;
        }
        if ("/memory".equals(name)) {
            SharedPreferences p = getSharedPreferences(C.SP_NAME, MODE_PRIVATE);
            boolean cur = p.getBoolean("presets_on", true);
            boolean next;
            if ("on".equalsIgnoreCase(arg)) next = true;
            else if ("off".equalsIgnoreCase(arg)) next = false;
            else if (arg.length() == 0 || "toggle".equalsIgnoreCase(arg)) next = !cur;
            else next = cur;
            p.edit().putBoolean("presets_on", next).apply();
            return next ? Tr.s("提示词预设：已启用") : Tr.s("提示词预设：已停用");
        }
        if ("/compact".equals(name)) return Tr.s("QQ 对话暂不支持 /compact，可用 /clear 清空记录");
        return Tr.s("没有这条指令，输入 /help 看可用列表");
    }

    private String systemPrompt() {
        String base = Tr.s("你是通过 QQ 与用户对话的助手。回答简洁，不要使用 Markdown 表格。")
                + Tr.s("群聊里可能有多个不同的人发言，每条用户消息前的【名字#短ID】标明发送者；请按发送者分别识别身份和偏好：某人让你称呼他为「主人」，只对这个人有效；别人问「我是谁」时不能套用别人的称呼。");
        // 继承应用整体的提示词预设（设置 → 提示词预设，受 /memory 开关控制）
        if (getSharedPreferences(C.SP_NAME, MODE_PRIVATE).getBoolean("presets_on", true)) {
            String presets = com.copfire.flint.kernel.Presets.activeText(this);
            if (presets != null && presets.length() > 0) base = base + "\n\n" + presets;
        }
        String extra = QqConfig.systemPrompt(this);
        if (extra != null && extra.length() > 0) base = base + "\n\n" + extra;
        return base;
    }

    /** 群聊里区分每个发送者：消息前加【显示名#短ID】，同一人前后发言可对应上。 */
    private String speakerLine(QqProtocol.Incoming in) {
        return "【" + senderLabel(in) + "】" + in.content;
    }

    private String senderLabel(QqProtocol.Incoming in) {
        String name = in.senderName;
        if (name == null || name.length() == 0) {
            name = "group".equals(in.kind) ? Tr.s("群成员") : Tr.s("QQ 好友");
        }
        String id = in.senderId.length() > 0 ? in.senderId : in.openid;
        return name + "#" + shortId(id);
    }

    private static String shortId(String id) {
        if (id == null) return "";
        if (id.length() <= 6) return id;
        return id.substring(id.length() - 6);
    }

    /** 会话标题：群名 / 对方昵称；事件里拿不到就退回「QQ群+短ID」/「QQ+短ID」。 */
    private String chatTitle(QqProtocol.Incoming in) {
        if (in.chatName != null && in.chatName.length() > 0) return in.chatName;
        if ("group".equals(in.kind)) return Tr.s("QQ群 ") + shortId(in.openid);
        if (in.senderName != null && in.senderName.length() > 0) return in.senderName;
        return "QQ " + shortId(in.openid);
    }

    /** 找到（或新建）这个聊天的会话：固定放在「QQ机器人」分组里，标题就是群名/昵称。 */
    private String ensureChatSession(SessionStore sessions, QqProtocol.Incoming in) {
        String chatKey = in.kind + ":" + in.openid;
        SharedPreferences sp = getSharedPreferences(CHAT_MAP_PREFS, MODE_PRIVATE);
        JSONObject map;
        try {
            map = new JSONObject(sp.getString("map", "{}"));
        } catch (Throwable t) {
            map = new JSONObject();
        }
        String id = map.optString(chatKey, "");
        boolean exists = false;
        if (id.length() > 0) {
            for (SessionMeta m : sessions.listSessions()) {
                if (id.equals(m.id)) { exists = true; break; }
            }
        }
        String title = chatTitle(in);
        if (!exists) {
            id = sessions.importSession(title, CHAT_GROUP, new JSONArray());
            QqConfig.log(this, "新建 QQ 会话：" + title + " -> " + id);
        } else if (!title.equals(map.optString(chatKey + ":title", ""))) {
            sessions.renameSession(id, title);
        }
        try {
            map.put(chatKey, id);
            map.put(chatKey + ":title", title);
            sp.edit().putString("map", map.toString()).apply();
        } catch (Throwable ignored) {}
        return id;
    }

    /** 取出该聊天的历史给模型：去掉旧 system 消息，只保留最近 60 条。 */
    private JSONArray loadModelHistory(SessionStore sessions, String sid) {
        JSONArray all = sessions.loadPath(sid);
        java.util.ArrayList<JSONObject> keep = new java.util.ArrayList<JSONObject>();
        for (int i = 0; i < all.length(); i++) {
            JSONObject m = all.optJSONObject(i);
            if (m == null) continue;
            if ("system".equals(m.optString("role", ""))) continue;
            keep.add(m);
        }
        JSONArray out = new JSONArray();
        int start = Math.max(0, keep.size() - 60);
        for (int i = start; i < keep.size(); i++) out.put(keep.get(i));
        return out;
    }

    /** 发送回复；无论成败都写日志，避免「界面没反应」却查不到原因。 */
    private void reply(QqProtocol.Incoming in, String text, int seqNo) {
        try {
            if (token.length() == 0) {
                QqConfig.log(this, "回复失败：没有 token");
                return;
            }
            String err = QqApi.sendText(token, in.kind, in.openid, text, in.msgId, seqNo);
            QqConfig.log(this, "回复#" + seqNo + (err.length() == 0 ? " 成功" : " 失败：" + err));
            if (err.length() > 0) status(Tr.s("发送失败：") + err);
        } catch (Throwable e) {
            QqConfig.log(this, "回复异常：" + e.getMessage());
        }
    }

    /**
     * 生成看门狗。
     *
     * @param remindAfter 多少秒后先回一句「还在处理」
     * @param abortAfter  多少秒后强制取消生成并告知结果
     */
    private void startWatchdog(final QqProtocol.Incoming in, final boolean[] done,
                               final int remindAfter, final int abortAfter) {
        new Thread(new Runnable() {
            public void run() {
                try {
                    Thread.sleep(remindAfter * 1000L);
                    if (!done[0]) {
                        reply(in, Tr.s("还在处理，稍等一下…"), 3);
                        QqConfig.log(QqBotService.this, "已发送进度提醒");
                    }
                    long left = (abortAfter - remindAfter) * 1000L;
                    if (left > 0) Thread.sleep(left);
                    if (!done[0]) {
                        AgentLoop l = currentLoop;
                        if (l != null) l.cancel();
                        QqConfig.log(QqBotService.this, "生成超时，已取消");
                    }
                } catch (Throwable ignored) {}
            }
        }, "qq-watchdog").start();
    }

    /** READY 之后 90 秒内有没有收到任何消息事件。 */
    private volatile long readyAt = 0;
    private volatile int dispatchCount = 0;

    private void startEventProbe() {
        readyAt = System.currentTimeMillis();
        dispatchCount = 0;
        new Thread(new Runnable() {
            public void run() {
                try {
                    Thread.sleep(90000);
                } catch (Throwable ignored) {}
                if (dispatchCount == 0 && running) {
                    status(Tr.s("已连接，但 90 秒内没有收到任何消息事件：")
                            + Tr.s("请在 q.qq.com 检查「沙箱测试成员」是否包含你自己的 QQ，")
                            + Tr.s("以及机器人的私聊/群消息事件订阅是否已开通"));
                    QqConfig.log(QqBotService.this, "事件自检：90 秒零事件");
                }
            }
        }, "qq-probe").start();
    }

    private static String shorten(String s) {
        if (s == null) return "";
        String t = s.replace("\n", " ");
        return t.length() > 40 ? t.substring(0, 40) + "…" : t;
    }

    private boolean ensureToken() {
        if (token.length() > 0 && System.currentTimeMillis() < tokenExpireAt) return true;
        QqApi.Token t = QqApi.fetchToken(QqConfig.appId(this), QqConfig.secret(this));
        if (!t.ok()) {
            status(t.error);
            return false;
        }
        token = t.value;
        tokenExpireAt = t.expiresAt;
        return true;
    }

    private void status(String s) {
        QqConfig.setStatus(this, s);
    }

    private void closeSocket() {
        try {
            if (socket != null) socket.close();
        } catch (Throwable ignored) {}
        socket = null;
    }

    private void sleep(long ms) {
        try { Thread.sleep(ms); } catch (Throwable ignored) {}
    }

    @Override
    public void onDestroy() {
        running = false;
        closeSocket();
        status(Tr.s("已停止"));
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
