package com.copfire.flint.llm;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 聊天请求体的构造。抽成独立类是为了能用纯 JVM 测试锁住两件容易写错的事：
 *
 * <ol>
 *   <li>「推理强度」要真的发给服务端（{@code reasoning_effort}），
 *       而不是只把 {@code max_tokens} 调小——后者只限制输出长度，不影响思考深度。</li>
 *   <li>带 {@code tools} 时，assistant 历史里的 {@code reasoning_content}
 *       必须原样回传。官方文档写明：凡是带 tools 的请求，后续每一轮都要回传
 *       reasoning_content（即使该轮未有发生工具调用），否则服务端返回 400。</li>
 * </ol>
 *
 * <p>只依赖 org.json，不碰 Android API。
 */
public final class ChatBody {

    private ChatBody() {}

    /**
     * 组装请求体。
     *
     * @param model      模型名
     * @param messages   历史消息（可能含界面自用字段，这里会筛掉）
     * @param tools      工具声明；null 或空表示不启用工具
     * @param stream     是否流式
     * @param maxTokens  输出上限
     * @param effort     推理强度；null 表示不显式指定（取服务端默认）
     * @param thinkingOff 是否明确关闭思考模式
     */
    /**
     * 消息内容。
     *
     * <p>纯文本仍是字符串，保持既有行为；一旦带 {@code images}
     * （base64 或 data URL 数组），转成 OpenAI 的 content 数组：
     * 先一个 text 块，再若干 image_url 块。
     */
    public static Object contentOf(JSONObject m) throws Exception {
        String text = m.optString("content", "");
        JSONArray images = m.optJSONArray("images");
        if (images == null || images.length() == 0) return text;

        JSONArray blocks = new JSONArray();
        if (text.length() > 0) {
            JSONObject t = new JSONObject();
            t.put("type", "text");
            t.put("text", text);
            blocks.put(t);
        }
        for (int i = 0; i < images.length(); i++) {
            String url = images.optString(i, "");
            if (url.length() == 0) continue;
            if (!url.startsWith("data:")) url = "data:image/jpeg;base64," + url;
            JSONObject img = new JSONObject();
            img.put("type", "image_url");
            JSONObject holder = new JSONObject();
            holder.put("url", url);
            img.put("image_url", holder);
            blocks.put(img);
        }
        return blocks;
    }

    /**
     * 追加 DeepSeek 服务端联网搜索工具。
     *
     * <p>官方 "Web Tools"：在 tools 里声明 type 为 deepseek_web_search /
     * deepseek_read_url 的条目后，模型会自行决定是否联网搜索、打开链接，
     * 搜索与抓取都在服务端完成，客户端不需要实现任何执行逻辑。
     * 目前文档要求用 deepseek-flash 模型。
     */
    public static JSONArray webTools() throws Exception {
        JSONArray out = new JSONArray();
        org.json.JSONObject w = new org.json.JSONObject();
        w.put("type", "deepseek_web_search");
        out.put(w);
        org.json.JSONObject r = new org.json.JSONObject();
        r.put("type", "deepseek_read_url");
        out.put(r);
        return out;
    }

    /**
     * 清理历史里的孤儿 tool 消息：服务端要求 role=tool 必须紧跟在带对应 tool_calls 的
     * assistant 消息之后，否则整单 400。裁剪历史（QQ 会话只保留最近 N 条、压缩、删除）
     * 后可能出现孤立的 tool 结果，这里统一修掉：
     * 1. 未有对应 tool_call 的 tool 消息直接丢弃；
     * 2. assistant 里未有收到结果的 tool_call 从 tool_calls 数组里剔除。
     */
    public static JSONArray sanitizeHistory(JSONArray messages) {
        JSONArray out = new JSONArray();
        if (messages == null) return out;
        java.util.ArrayList<String> pending = null;
        int asstIndex = -1;
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            String role = m.optString("role", "");
            if ("tool".equals(role)) {
                String id = m.optString("tool_call_id", "");
                if (pending != null && id.length() > 0 && pending.remove(id)) out.put(m);
                continue;
            }
            if (pending != null) {
                finishPending(out, asstIndex, pending);
                pending = null;
                asstIndex = -1;
            }
            if ("assistant".equals(role)) {
                java.util.ArrayList<String> ids = callIds(m);
                if (ids != null && ids.size() > 0) {
                    pending = ids;
                    asstIndex = out.length();
                }
            }
            out.put(m);
        }
        if (pending != null) finishPending(out, asstIndex, pending);
        return out;
    }

    private static java.util.ArrayList<String> callIds(JSONObject assistant) {
        java.util.ArrayList<String> ids = new java.util.ArrayList<String>();
        JSONArray tc = assistant.optJSONArray("tool_calls");
        if (tc != null) {
            for (int i = 0; i < tc.length(); i++) {
                JSONObject t = tc.optJSONObject(i);
                if (t == null) continue;
                String id = t.optString("id", "");
                if (id.length() > 0) ids.add(id);
            }
        }
        JSONArray st = assistant.optJSONArray("server_tool_calls");
        if (st != null) {
            for (int i = 0; i < st.length(); i++) {
                JSONObject t = st.optJSONObject(i);
                if (t == null) continue;
                String id = t.optString("id", "");
                if (id.length() > 0) ids.add(id);
            }
        }
        return ids.isEmpty() ? null : ids;
    }

    private static void finishPending(JSONArray out, int asstIndex, java.util.ArrayList<String> stillPending) {
        try {
        if (stillPending.isEmpty() || asstIndex < 0 || asstIndex >= out.length()) return;
        JSONObject a = out.optJSONObject(asstIndex);
        if (a == null) return;
        JSONArray tc = a.optJSONArray("tool_calls");
        if (tc == null) return;
        JSONArray kept = new JSONArray();
        for (int i = 0; i < tc.length(); i++) {
            JSONObject t = tc.optJSONObject(i);
            if (t == null) continue;
            String id = t.optString("id", "");
            if (!stillPending.contains(id)) kept.put(t);
        }
        if (kept.length() == tc.length()) return;
        if (kept.length() == 0) {
            a.remove("tool_calls");
            if (a.optString("content", "").length() == 0 && a.optJSONArray("server_tool_calls") == null) {
                out.remove(asstIndex);
            }
        } else {
            a.put("tool_calls", kept);
        }
        } catch (Throwable ignored) {}
    }

    public static JSONObject build(String model, JSONArray messages, JSONArray tools,
                                   boolean stream, int maxTokens,
                                   String effort, boolean thinkingOff) throws Exception {
        JSONObject body = new JSONObject();
        body.put("model", model);

        boolean hasTools = tools != null && tools.length() > 0;

        // 先修好 tool / tool_calls 配对，避免裁剪历史后出现孤儿 tool 消息导致 400
        messages = sanitizeHistory(messages);

        // 历史里可能混有界面专用的记录（role 不是标准角色），
        // 直接发过去会被服务端当成非法格式整单拒绝，这里先筛一遍。
        JSONArray safe = new JSONArray();
        if (messages != null) {
            for (int i = 0; i < messages.length(); i++) {
                JSONObject m = messages.optJSONObject(i);
                if (m == null) continue;
                String role = m.optString("role", "");
                if (!"system".equals(role) && !"user".equals(role)
                        && !"assistant".equals(role) && !"tool".equals(role)) {
                    continue;
                }
                // 只保留接口认识的字段：历史里还存着 reasoning / interrupted / hidden
                // 这些界面自用标记，混进请求里某些服务端会直接整单拒绝。
                JSONObject clean = new JSONObject();
                clean.put("role", role);
                if (m.has("content")) {
                    // 带图片的消息要发 content 数组：文本块 + 若干 image_url 块
                    clean.put("content", contentOf(m));
                }
                if (m.has("tool_calls")) clean.put("tool_calls", m.opt("tool_calls"));
                // 服务端联网工具的回传记录必须原样带上，否则之前读过的网页不再进上下文
                if (m.has("server_tool_calls")) clean.put("server_tool_calls", m.opt("server_tool_calls"));
                if (m.has("annotations")) clean.put("annotations", m.opt("annotations"));
                if (m.has("tool_call_id")) clean.put("tool_call_id", m.opt("tool_call_id"));
                if (m.has("name")) clean.put("name", m.opt("name"));
                // 带 tools 时思考链必须回传，否则下一轮 400。
                // reasoning 为空就不加，免得给服务端塞一个空串。
                if (hasTools && "assistant".equals(role)) {
                    String r = m.optString("reasoning", "");
                    if (r.length() > 0) clean.put("reasoning_content", r);
                }
                safe.put(clean);
            }
        }
        body.put("messages", safe);
        body.put("max_tokens", maxTokens);

        if (effort != null && effort.length() > 0) body.put("reasoning_effort", effort);
        if (thinkingOff) {
            JSONObject think = new JSONObject();
            think.put("type", "disabled");
            body.put("thinking", think);
        }

        if (hasTools) {
            body.put("tools", tools);
            body.put("tool_choice", "auto");
        }
        body.put("stream", stream);
        return body;
    }
}
