package com.copfire.flint.ui;

import android.graphics.drawable.GradientDrawable;
import java.io.File;
import android.app.Activity;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.copfire.flint.a11y.A11yService;
import com.copfire.flint.kernel.C;
import com.copfire.flint.kernel.SessionMeta;
import com.copfire.flint.kernel.Updater;
import com.copfire.flint.llm.LlmClient;
import com.copfire.flint.kernel.EventBus;
import com.copfire.flint.plugins.PluginHub;
import com.copfire.flint.plugins.PluginManager;
import com.copfire.flint.plugins.PluginSample;
import com.copfire.flint.plugins.PluginStore;
import com.copfire.flint.plugins.PluginSpec;
import com.copfire.flint.plugins.PluginToolSpec;
import com.copfire.flint.tools.ToolRuntime;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.List;

/**
 * 设置页。
 *
 * 设计要点：
 * 1. 模型列表不预设，一律从 /models 接口读取；未有 API Key 时不出模型选项。
 * 2. 填完 Key（或改接口地址）立即自动拉取，不需要额外点「验证」。
 * 3. 任何选项改动都只更新对应那一行的文字 + 局部动画，不 recreate() 整页。
 */
public final class SettingsActivity extends Activity implements PluginSection.Host {

    private static final String K_MODELS_CACHE = "models_cache";

    private SharedPreferences sp;
    private static final int REQ_STORAGE = 1001;
    private static final int REQ_IMPORT = 1002;
    private static final int REQ_EXPORT = 1003;
    private static final int REQ_SETTINGS_EXPORT = 1004;
    private static final int REQ_SETTINGS_IMPORT = 1005;
    private boolean pendingDeviceScope = false;
    private LinearLayout scopeShell;

    /** 模型区容器：内容随「有无 Key / 是否读取中」动态重建。 */
    private LinearLayout modelHost;
    private boolean fetching = false;
    private String fetchError = null;

    private PluginSection pluginSection;

    /** 无障碍未开启时的说明位置（跟随连接状态重建）。 */
    private LinearLayout a11yHintHost;

    /** 插件区：内容随扫描结果动态重建。 */
    private PluginManager pluginMgr;
    private LinearLayout pluginHost;

    /** 已绑定到某个配置项的显示行，改值后只刷新这些行。 */
    private final List<BoundRow> bound = new ArrayList<BoundRow>();

    private interface Fmt { String get(); }

    private static final class BoundRow {
        final String key;
        final TextView view;
        final Fmt fmt;
        BoundRow(String key, TextView view, Fmt fmt) {
            this.key = key; this.view = view; this.fmt = fmt;
        }
    }

    // ------------------------------------------------------------ 生命周期

    /**
     * 在 Activity 挂载前把语言与布局方向写进 Configuration。
     *
     * <p>只对具体的 View 调 setLayoutDirection 是不够的：文本方向、系统控件、
     * 资源里的 localizable 值都来自 Configuration 的 Locale。阿拉伯语等 RTL 语言
     * 必须在这里换掉 Locale，系统才会把整个界面镜像过来。
     */
    @Override
    protected void attachBaseContext(android.content.Context base) {
        android.content.res.Configuration cfg =
                new android.content.res.Configuration(base.getResources().getConfiguration());
        com.copfire.flint.kernel.Lang.applyTo(cfg, base);
        super.attachBaseContext(base.createConfigurationContext(cfg));
    }

    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        FontScale.apply(this);
        // 去掉系统 ActionBar，只保留页面内自绘的返回栏
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        android.app.ActionBar ab = getActionBar();
        if (ab != null) ab.hide();

        Theme.init(this);
        Theme.applySystemBars(this);
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Theme.bg()));
        sp = getSharedPreferences(C.SP_NAME, Context.MODE_PRIVATE);
        // 允许调用方指定打开哪一页（聊天页的「管理配置」直接落到接口页）
        int req = getIntent() == null ? -1 : getIntent().getIntExtra("page", -1);
        if (req >= 0) page = req;
        if (savedPage >= 0) {
            page = savedPage;
            savedPage = -1;
        }
        pluginMgr = PluginHub.get();
        pluginSection = new PluginSection(this, this);
        setContentView(build());

        // 已有 Key 但列表为空（比如旧版本升级上来）：进页面静默读一次
        if (keyValue().length() > 0 && cachedModels().isEmpty()) {
            fetchModels(false);
        }
    }

    /** QQ 机器人状态行：页面可见时每秒刷新，正在连接/已就绪能实时看到。 */
    private TextView qqStatusText;
    private final android.os.Handler qqTick = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable qqTickRun = new Runnable() {
        public void run() {
            if (qqStatusText != null) {
                qqStatusText.setText(Tr.s("状态：") + com.copfire.flint.kernel.QqConfig.status(SettingsActivity.this));
            }
            qqTick.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onPause() {
        super.onPause();
        qqTick.removeCallbacks(qqTickRun);
    }

    @Override
    protected void onResume() {
        super.onResume();
        qqTick.removeCallbacks(qqTickRun);
        qqTick.postDelayed(qqTickRun, 1000);
        refreshValue("__a11y", false);
        refreshA11yHint();
        // 聊天页的模型弹层可能刚刷新过模型缓存，回到设置页同步
        if (modelHost != null) rebuildModelHost(false);
        // 从系统「显示在其他应用上层」页回来：授权了就补上启动
        if (sp.getBoolean(C.KEY_FLOAT_PENDING, false) && FloatService.canOverlay(this)) {
            sp.edit().putBoolean(C.KEY_FLOAT_PENDING, false)
                    .putBoolean(C.KEY_FLOAT, true).apply();
            FloatService.start(this);
            if (floatToggle != null) floatToggle.setChecked(true);
        }
    }

    private Toggle floatToggle;

    private void openOverlayPermission() {
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Throwable t) {
            toast(Tr.s("请在系统设置里允许「显示在其他应用上层」"));
        }
    }

    /** 无障碍未开时在开关行下面常驻一段说明，开了就收起来。 */
    private void refreshA11yHint() {
        if (a11yHintHost == null) return;
        a11yHintHost.removeAllViews();

        int st = com.copfire.flint.a11y.A11yState.of(this);

        if (st == com.copfire.flint.a11y.A11yState.READY) {
            a11yHintHost.addView(divider());
            a11yHintHost.addView(hintRow(Tr.s("无障碍服务已连接，屏幕操作可用。")));
        } else if (st == com.copfire.flint.a11y.A11yState.NOT_LISTED) {
            a11yHintHost.addView(divider());
            a11yHintHost.addView(hintRow(Tr.s("系统未有列出本应用的无障碍服务，所以无障碍列表里未找到可以打开的开关。")
                    + Tr.s("下面几个入口按顺序试，最后一项会生成一份逐项检查结果。")));
        } else if (st == com.copfire.flint.a11y.A11yState.ON_NOT_CONNECTED) {
            a11yHintHost.addView(divider());
            a11yHintHost.addView(hintRow(Tr.s("系统里已经打开了这个服务，但当前尚未连接上。")
                    + Tr.s("通常再请稍候即可；一直不连的话，把本应用从最近任务里划掉重开一次。")));
        } else {
            a11yHintHost.addView(divider());
            a11yHintHost.addView(hintRow(Tr.s("屏幕操作依赖系统的无障碍服务，需要你在系统设置里开启一次。")
                    + Tr.s("点击上方那一行会直接跳到本应用的开关页。")));
        }

        // 下面这些在所有未连接状态下都提供，顺序＝建议尝试的顺序
        if (st != com.copfire.flint.a11y.A11yState.READY) {
            a11yHintHost.addView(actionRow(Tr.s("打开无障碍设置"), new View.OnClickListener() {
                public void onClick(View v) {
                    if (!A11yGuide.openSettings(SettingsActivity.this)) {
                        toast(Tr.s("无法打开系统设置，请手动进入 设置 → 无障碍"));
                    }
                }
            }));
            a11yHintHost.addView(actionRow(Tr.s("打开应用信息（部分系统需先解除限制）"), new View.OnClickListener() {
                public void onClick(View v) {
                    try {
                        startActivity(com.copfire.flint.a11y.A11yState.appDetailsIntent(SettingsActivity.this));
                    } catch (Exception e) {
                        toast(Tr.s("无法打开应用信息页"));
                    }
                }
            }));
            a11yHintHost.addView(actionRow(Tr.s("尝试用 root 直接开启"), new View.OnClickListener() {
                public void onClick(View v) { tryRootEnable(); }
            }));
        }

        a11yHintHost.addView(actionRow(Tr.s("复制无障碍诊断信息"), new View.OnClickListener() {
            public void onClick(View v) {
                String d = com.copfire.flint.a11y.A11yState.selfTest(SettingsActivity.this)
                        + "\n----\n"
                        + com.copfire.flint.a11y.A11yAdmin.diagnostics(SettingsActivity.this);
                android.content.ClipboardManager cm =
                        (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("a11y", d));
                toast(Tr.s("已复制，粘贴发给开发者即可定位问题"));
            }
        }));
    }

    // ------------------------------------------------------------ 长期记忆

    private void pageMemory(LinearLayout body) {
        final com.copfire.flint.kernel.MemoryStore mem =
                new com.copfire.flint.kernel.MemoryStore(getFilesDir());

        body.addView(sectionLabel(Tr.s("长期记忆")));
        LinearLayout card = card();
        TextView preview = new TextView(this);
        String cur = mem.read().trim();
        preview.setText(cur.length() == 0 ? Tr.s("（尚未有任何记忆）") : cur);
        preview.setTextSize(13);
        preview.setTextColor(cur.length() == 0 ? Theme.caption() : Theme.text2());
        preview.setPadding(dp(14), dp(12), dp(14), dp(12));
        preview.setMaxLines(12);
        preview.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(preview);
        card.addView(divider());
        card.addView(actionRow(Tr.s("编辑"), new View.OnClickListener() {
            public void onClick(View v) { editMemory(mem, false); }
        }));
        card.addView(divider());
        card.addView(actionRow(Tr.s("清空记忆"), Theme.danger(), new View.OnClickListener() {
            public void onClick(View v) {
                new AppDialog.Builder(SettingsActivity.this)
                        .setTitle(Tr.s("清空长期记忆"))
                        .setMessage(Tr.s("所有记住的事实都会被删除，无法恢复。"))
                        .setPositiveButton(Tr.s("清空"), Theme.danger(),
                                new android.content.DialogInterface.OnClickListener() {
                                    public void onClick(android.content.DialogInterface d, int w) {
                                        mem.clear();
                                        fillBody();
                                    }
                                })
                        .setNegativeButton(Tr.s("取消"), null)
                        .show();
            }
        }));
        body.addView(card);
        body.addView(hintRow(Tr.s("这份内容会随每次对话一起发给模型。模型可以通过 memory.update 工具")
                + Tr.s("写入新条目；也可以在这里直接改。有体积上限，超出后会从最早的条目开始丢弃。")));
    }

    /** 编辑记忆：整份文本直接改。 */
    private void editMemory(final com.copfire.flint.kernel.MemoryStore mem, boolean unused) {
        final EditText et = new EditText(this);
        et.setText(mem.read());
        et.setTextSize(13);
        et.setTextColor(Theme.text());
        et.setHintTextColor(Theme.caption());
        et.setHint(Tr.s("每行一条，例如：- 2026-11-19 用户偏好深色模式"));
        et.setMinLines(6);
        et.setGravity(Gravity.TOP | Gravity.START);
        et.setBackground(Theme.round(Theme.surface2(), Theme.R_SM, this));
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        new AppDialog.Builder(this)
                .setTitle(Tr.s("编辑长期记忆"))
                .setView(et)
                .setPositiveButton(Tr.s("保存"), new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        mem.write(et.getText() == null ? "" : et.getText().toString());
                        toast(Tr.s("已保存"));
                        fillBody();
                    }
                })
                .setNegativeButton(Tr.s("取消"), null)
                .show();
    }

    // ------------------------------------------------------------ 定时任务

    private void pageSchedules(LinearLayout body) {
        final com.copfire.flint.kernel.ScheduleStore store =
                new com.copfire.flint.kernel.ScheduleStore(this);
        final com.copfire.flint.kernel.Schedules all = store.load();

        body.addView(sectionLabel(Tr.s("定时任务")));
        LinearLayout card = card();
        if (all.items().isEmpty()) {
            card.addView(hintRow(Tr.s("尚未有定时任务。新建后，到点会由系统在后台执行，")
                    + Tr.s("结果保存为一个名为「定时任务」分组的会话，并推送一条通知。")));
        }
        for (int i = 0; i < all.items().size(); i++) {
            final int idx = i;
            final com.copfire.flint.kernel.Schedules.Task t = all.items().get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(14), dp(11), dp(14), dp(11));

            LinearLayout head = new LinearLayout(this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);

            TextView name = new TextView(this);
            name.setText(t.timeText() + "  " + t.repeatText());
            name.setTextSize(14);
            name.setTextColor(t.enabled ? Theme.text() : Theme.caption());
            head.addView(name, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView toggle = new TextView(this);
            toggle.setText(t.enabled ? Tr.s("已启用") : Tr.s("已停用"));
            toggle.setTextSize(12);
            toggle.setTextColor(t.enabled ? Theme.accent() : Theme.caption());
            head.addView(toggle);
            row.addView(head);

            TextView prompt = new TextView(this);
            prompt.setText(t.prompt);
            prompt.setTextSize(11);
            prompt.setTextColor(Theme.caption());
            prompt.setMaxLines(2);
            prompt.setEllipsize(TextUtils.TruncateAt.END);
            prompt.setPadding(0, dp(3), 0, 0);
            row.addView(prompt);

            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    List<MiniMenu.Item> items = new java.util.ArrayList<MiniMenu.Item>();
                    items.add(MiniMenu.Item.of(t.enabled ? Tr.s("停用") : Tr.s("启用"), new Runnable() {
                        public void run() {
                            t.enabled = !t.enabled;
                            store.save(all);
                            store.rescheduleAll();
                            fillBody();
                        }
                    }));
                    items.add(MiniMenu.Item.of(Tr.s("立即执行一次"), new Runnable() {
                        public void run() {
                            android.content.Intent it =
                                    new android.content.Intent(SettingsActivity.this,
                                            com.copfire.flint.service.AutoTaskService.class);
                            it.putExtra("task_id", t.id);
                            if (android.os.Build.VERSION.SDK_INT >= 26) {
                                startForegroundService(it);
                            } else {
                                startService(it);
                            }
                            toast(Tr.s("已触发，稍后查看通知"));
                        }
                    }));
                    items.add(MiniMenu.Item.of(Tr.s("删除"), new Runnable() {
                        public void run() {
                            store.cancel(t.id);
                            all.remove(idx);
                            store.save(all);
                            store.rescheduleAll();
                            fillBody();
                        }
                    }));
                    MiniMenu.show(SettingsActivity.this, v, t.timeText(), items);
                }
            });
            card.addView(row);
            if (i < all.items().size() - 1) card.addView(divider());
        }
        card.addView(divider());
        card.addView(actionRow(Tr.s("＋ 新建任务"), new View.OnClickListener() {
            public void onClick(View v) { editSchedule(store, all); }
        }));
        body.addView(card);
        body.addView(hintRow(Tr.s("使用系统闹钟，不额外申请精确闹钟权限，因此触发时间可能有几分钟误差；")
                + Tr.s("手机重启后会自动重新登记。")));
    }

    /** 新建任务：提示词 + 时间 + 重复方式。 */
    private void editSchedule(final com.copfire.flint.kernel.ScheduleStore store,
                              final com.copfire.flint.kernel.Schedules all) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(6), dp(18), dp(6));

        final EditText etPrompt = fieldInput("", false, Tr.s("例如：汇总今天的天气和日程"));
        final EditText etTime = fieldInput("09:00", false, "HH:mm");
        box.addView(fieldLabel(Tr.s("提示词")));
        box.addView(etPrompt);
        box.addView(fieldLabel(Tr.s("时间（24 小时制，如 09:00）")));
        box.addView(etTime);

        final String[] repeat = {"每天"};
        box.addView(fieldLabel(Tr.s("重复")));
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        final String[] keys = {"每天", "工作日", "一次"};
        final String[] keyLabels = {Tr.s("每天"), Tr.s("工作日"), Tr.s("一次")};
        for (int i = 0; i < keys.length; i++) {
            final String label = keyLabels[i];
            final String keyValue = keys[i];
            TextView chip = new TextView(this);
            chip.setText(label);
            chip.setTextSize(12);
            chip.setTextColor(Theme.link());
            chip.setPadding(dp(10), dp(6), dp(10), dp(6));
            chip.setBackground(Theme.round(Theme.surface2(), Theme.R_SM, this));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(6);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    repeat[0] = keyValue;
                    toast(Tr.s("重复方式：") + label);
                }
            });
            chips.addView(chip);
        }
        box.addView(chips);

        new AppDialog.Builder(this)
                .setTitle(Tr.s("新建定时任务"))
                .setView(box)
                .setPositiveButton(Tr.s("保存"), new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String prompt = etPrompt.getText().toString().trim();
                        String time = etTime.getText().toString().trim();
                        if (prompt.length() == 0) {
                            toast(Tr.s("提示词不能为空"));
                            return;
                        }
                        int h = 9, m = 0;
                        try {
                            String[] parts = time.split(":");
                            h = Math.max(0, Math.min(23, Integer.parseInt(parts[0].trim())));
                            if (parts.length > 1) m = Math.max(0, Math.min(59, Integer.parseInt(parts[1].trim())));
                        } catch (Throwable t) {
                            toast(Tr.s("时间格式应为 HH:mm"));
                            return;
                        }
                        String rep = com.copfire.flint.kernel.Schedules.DAILY;
                        if ("工作日".equals(repeat[0])) rep = com.copfire.flint.kernel.Schedules.WEEKDAYS;
                        else if ("一次".equals(repeat[0])) rep = com.copfire.flint.kernel.Schedules.ONCE;

                        com.copfire.flint.kernel.Schedules.Task task =
                                new com.copfire.flint.kernel.Schedules.Task("", prompt, h, m, rep);
                        all.add(task);
                        store.save(all);
                        store.rescheduleAll();
                        toast(Tr.s("已保存，到点自动执行"));
                        fillBody();
                    }
                })
                .setNegativeButton(Tr.s("取消"), null)
                .show();
    }

    // ------------------------------------------------------------ MCP

    private void pageMcp(LinearLayout body) {
        final org.json.JSONArray servers = com.copfire.flint.kernel.McpServers.load(this);

        body.addView(sectionLabel(Tr.s("MCP 服务器")));
        LinearLayout card = card();
        if (servers.length() == 0) {
            card.addView(hintRow(Tr.s("尚未有接入 MCP 服务器。接入后，每台服务器会成为一个工具")
                    + Tr.s("「mcp.名称」，模型可以先用 action=list 查看它的工具，再调用。")));
        }
        for (int i = 0; i < servers.length(); i++) {
            final int idx = i;
            org.json.JSONObject o = servers.optJSONObject(i);
            if (o == null) continue;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(14), dp(11), dp(14), dp(11));
            TextView name = new TextView(this);
            name.setText(o.optString("name", Tr.s("未命名")));
            name.setTextSize(14);
            name.setTextColor(Theme.text());
            row.addView(name);
            TextView sub = new TextView(this);
            sub.setText(o.optString("url", ""));
            sub.setTextSize(11);
            sub.setTextColor(Theme.caption());
            row.addView(sub);
            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    List<MiniMenu.Item> items = new java.util.ArrayList<MiniMenu.Item>();
                    items.add(MiniMenu.Item.of(Tr.s("删除"), new Runnable() {
                        public void run() {
                            com.copfire.flint.kernel.McpServers.remove(SettingsActivity.this, idx);
                            fillBody();
                        }
                    }));
                    MiniMenu.show(SettingsActivity.this, v, null, items);
                }
            });
            card.addView(row);
            if (i < servers.length() - 1) card.addView(divider());
        }
        card.addView(divider());
        card.addView(actionRow(Tr.s("＋ 添加服务器"), new View.OnClickListener() {
            public void onClick(View v) { editMcp(); }
        }));
        body.addView(card);
        body.addView(hintRow(Tr.s("只支持 HTTP 型服务器（URL 指向 JSON-RPC 端点）。")
                + Tr.s("需要令牌时填 Bearer 值。stdio 型服务器在 Android 上无法启动子进程，未支持。")));
    }

    private void editMcp() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(6), dp(18), dp(6));
        final EditText etName = fieldInput("", false, Tr.s("例如：本机工具"));
        final EditText etUrl = fieldInput("", false, "https://example.com/mcp");
        final EditText etToken = fieldInput("", true, Tr.s("可留空"));
        box.addView(fieldLabel(Tr.s("名称")));
        box.addView(etName);
        box.addView(fieldLabel(Tr.s("地址")));
        box.addView(etUrl);
        box.addView(fieldLabel(Tr.s("令牌")));
        box.addView(etToken);

        new AppDialog.Builder(this)
                .setTitle(Tr.s("添加 MCP 服务器"))
                .setView(box)
                .setPositiveButton(Tr.s("保存"), new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String name = etName.getText().toString().trim();
                        String url = etUrl.getText().toString().trim();
                        if (name.length() == 0) {
                            toast(Tr.s("名称不能为空"));
                            return;
                        }
                        if (!url.startsWith("http://") && !url.startsWith("https://")) {
                            toast(Tr.s("地址需要以 http:// 或 https:// 开头"));
                            return;
                        }
                        com.copfire.flint.kernel.McpServers.add(SettingsActivity.this, name, url,
                                etToken.getText().toString().trim());
                        toast(Tr.s("已添加，重开应用后生效"));
                        fillBody();
                    }
                })
                .setNegativeButton(Tr.s("取消"), null)
                .show();
    }

    // ------------------------------------------------------------ QQ 机器人

    /**
     * QQ 机器人设置。
     *
     * <p>字段直接铺在页面上，不再藏进二级弹窗：机器人配置是「一次填好几个
     * 值」的场景，弹窗里逐项确认反而更麻烦。
     */
    private void pageQq(LinearLayout body) {
        body.addView(sectionLabel(Tr.s("凭据")));
        LinearLayout cred = card();
        cred.addView(fieldLabel("appId"));
        final EditText etId = fieldInput(com.copfire.flint.kernel.QqConfig.appId(this), false, Tr.s("在 q.qq.com 创建机器人后获得"));
        cred.addView(etId);

        cred.addView(fieldLabel(Tr.s("clientSecret（已保存时留空表示不修改）")));
        final EditText etSecret = fieldInput("", true, Tr.s("只在本机加密保存"));
        cred.addView(etSecret);

        cred.addView(divider());
        cred.addView(actionRow(Tr.s("扫码连接（官方绑定流程）"), new View.OnClickListener() {
            public void onClick(View v) { startQqBind(); }
        }));
        cred.addView(divider());
        cred.addView(actionRow(Tr.s("保存凭据"), new View.OnClickListener() {
            public void onClick(View v) {
                String id = etId.getText().toString().trim();
                String secret = etSecret.getText().toString().trim();
                if (secret.length() == 0) {
                    secret = com.copfire.flint.kernel.QqConfig.secret(SettingsActivity.this);
                }
                if (id.length() == 0 || secret.length() == 0) {
                    toast(Tr.s("appId 与 clientSecret 都需要填写"));
                    return;
                }
                com.copfire.flint.kernel.QqConfig.save(SettingsActivity.this, id, secret);
                toast(Tr.s("已保存（secret 已加密）"));
                fillBody();
            }
        }));
        body.addView(cred);

        body.addView(sectionLabel(Tr.s("连接")));
        LinearLayout conn = card();

        // 状态行与启停按钮都留引用：切换时只改文字，不重建整页
        final TextView statusText = new TextView(this);
        qqStatusText = statusText;
        statusText.setText(Tr.s("状态：") + com.copfire.flint.kernel.QqConfig.status(this));
        statusText.setTextSize(13);
        statusText.setTextColor(Theme.text2());
        statusText.setPadding(dp(14), dp(12), dp(14), dp(12));
        conn.addView(statusText);
        conn.addView(divider());

        final TextView toggleBtn = new TextView(this);
        toggleBtn.setText(com.copfire.flint.kernel.QqConfig.enabled(this) ? Tr.s("停用机器人") : Tr.s("启用机器人"));
        toggleBtn.setTextSize(14);
        toggleBtn.setTextColor(Theme.link());
        toggleBtn.setPadding(dp(14), dp(12), dp(14), dp(12));
        toggleBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                toggleQq(!com.copfire.flint.kernel.QqConfig.enabled(SettingsActivity.this),
                        toggleBtn, statusText);
            }
        });
        conn.addView(toggleBtn);
        conn.addView(divider());

        conn.addView(actionRow(Tr.s("测试连接"), new View.OnClickListener() {
            public void onClick(View v) { testQq(); }
        }));
        conn.addView(divider());
        conn.addView(actionRow(Tr.s("QQ 连接日志"), new View.OnClickListener() {
            public void onClick(View v) { gotoPage(19); }
        }));
        body.addView(conn);

        body.addView(sectionLabel(Tr.s("响应范围")));
        LinearLayout scope = card();
        scope.addView(segmentRow(Tr.s("名单模式"),
                new HintFn() {
                    public String get() { return Tr.s("白名单：只响应名单内；黑名单：除名单外都响应"); }
                },
                new ValueIO() {
                    public String get() { return com.copfire.flint.kernel.QqConfig.mode(SettingsActivity.this); }
                    public void set(String k) {
                        // 配置是每条消息实时读取的，改完不需要动服务
                        com.copfire.flint.kernel.QqConfig.setMode(SettingsActivity.this, k);
                    }
                },
                new String[]{"white", "black", "all"},
                new String[]{Tr.s("白名单"), Tr.s("黑名单"), Tr.s("全部")}, null));
        scope.addView(divider());
        scope.addView(segmentRow(Tr.s("群聊"),
                new HintFn() {
                    public String get() { return Tr.s("关闭后群里 @ 机器人不会得到回应"); }
                },
                new ValueIO() {
                    public String get() {
                        return com.copfire.flint.kernel.QqConfig.allowGroup(SettingsActivity.this) ? "on" : "off";
                    }
                    public void set(String k) {
                        com.copfire.flint.kernel.QqConfig.setAllowGroup(SettingsActivity.this, "on".equals(k));
                    }
                },
                new String[]{"on", "off"}, new String[]{Tr.s("允许"), Tr.s("禁止")}, null));
        scope.addView(divider());
        scope.addView(segmentRow(Tr.s("私聊"),
                new HintFn() {
                    public String get() { return Tr.s("关闭后单聊消息不会得到回应"); }
                },
                new ValueIO() {
                    public String get() {
                        return com.copfire.flint.kernel.QqConfig.allowC2c(SettingsActivity.this) ? "on" : "off";
                    }
                    public void set(String k) {
                        com.copfire.flint.kernel.QqConfig.setAllowC2c(SettingsActivity.this, "on".equals(k));
                    }
                },
                new String[]{"on", "off"}, new String[]{Tr.s("允许"), Tr.s("禁止")}, null));
        scope.addView(divider());
        scope.addView(segmentRow(Tr.s("保存聊天记录"),
                new HintFn() {
                    public String get() { return Tr.s("QQ 里的对话是否存进本应用的会话记录"); }
                },
                new ValueIO() {
                    public String get() {
                        return com.copfire.flint.kernel.QqConfig.keepHistory(SettingsActivity.this) ? "on" : "off";
                    }
                    public void set(String k) {
                        com.copfire.flint.kernel.QqConfig.setKeepHistory(SettingsActivity.this, "on".equals(k));
                    }
                },
                new String[]{"on", "off"}, new String[]{Tr.s("保留"), Tr.s("不保留")}, null));
        body.addView(scope);

        body.addView(sectionLabel(Tr.s("提示词")));
        LinearLayout promptCard = card();
        promptCard.addView(actionRow(Tr.s("QQ 机器人提示词"), new View.OnClickListener() {
            public void onClick(View v) { editQqPrompt(); }
        }));
        promptCard.addView(divider());
        promptCard.addView(hintRow(Tr.s("附加在 QQ 机器人默认提示词之后，只对 QQ 对话生效。")));
        body.addView(promptCard);

        // ---- 模型（QQ 机器人专用） ----
        body.addView(sectionLabel(Tr.s("模型")));
        LinearLayout modelCard = card();
        modelCard.addView(actionRow(Tr.s("选择模型") + " · " + com.copfire.flint.kernel.QqConfig.model(this),
                new View.OnClickListener() {
                    public void onClick(View v) {
                        QqModelDialog.show(SettingsActivity.this, new Runnable() {
                            public void run() { fillBody(); }
                        });
                    }
                }));
        body.addView(modelCard);

        // ---- 思考强度（QQ 机器人专用，样式与主界面顶部一致） ----
        body.addView(sectionLabel(Tr.s("思考强度")));
        LinearLayout thinkCard = card();
        final String curQqLevel = com.copfire.flint.kernel.C.normalizeLevel(
                com.copfire.flint.kernel.QqConfig.thinking(this));
        LinearLayout thinkHead = new LinearLayout(this);
        thinkHead.setOrientation(LinearLayout.HORIZONTAL);
        thinkHead.setGravity(Gravity.CENTER_VERTICAL);
        thinkHead.setPadding(dp(16), dp(10), dp(16), dp(2));
        TextView thinkLabel = new TextView(this);
        thinkLabel.setText(Tr.s("思考强度"));
        thinkLabel.setTextSize(13);
        thinkLabel.setTextColor(Theme.text2());
        thinkHead.addView(thinkLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView thinkValue = new TextView(this);
        thinkValue.setText(com.copfire.flint.ui.ReasoningSlider.labelOf(curQqLevel));
        thinkValue.setTextSize(13);
        thinkValue.setTypeface(null, android.graphics.Typeface.BOLD);
        thinkValue.setTextColor(Theme.text());
        thinkHead.addView(thinkValue);
        thinkCard.addView(thinkHead);
        final com.copfire.flint.ui.ReasoningSlider qqSlider = new com.copfire.flint.ui.ReasoningSlider(this);
        qqSlider.setLevel(curQqLevel);
        LinearLayout.LayoutParams qslp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qslp.setMargins(dp(12), dp(2), dp(12), dp(2));
        thinkCard.addView(qqSlider, qslp);
        final TextView thinkDesc = new TextView(this);
        thinkDesc.setTextSize(12);
        thinkDesc.setTextColor(Theme.text3());
        thinkDesc.setPadding(dp(16), dp(2), dp(16), dp(12));
        thinkDesc.setText(com.copfire.flint.ui.ReasoningSlider.descOf(curQqLevel) + " · " + Tr.s("只影响 QQ 机器人的回复"));
        thinkCard.addView(thinkDesc);
        qqSlider.setOnChangeListener(new com.copfire.flint.ui.ReasoningSlider.OnChange() {
            public void onChanged(int index, String key) {
                com.copfire.flint.kernel.QqConfig.setThinking(SettingsActivity.this, key);
                thinkValue.setText(com.copfire.flint.ui.ReasoningSlider.labelOf(key));
                thinkDesc.setText(com.copfire.flint.ui.ReasoningSlider.descOf(key) + " · " + Tr.s("只影响 QQ 机器人的回复"));
            }
        });
        body.addView(thinkCard);

        body.addView(sectionLabel(Tr.s("任务与权限")));
        LinearLayout taskCard = card();
        taskCard.addView(switchRow(Tr.s("允许执行任务"), Tr.s("关闭时只聊天，不调用任何工具"), com.copfire.flint.kernel.QqConfig.tasksEnabled(this), new CompoundCallback() {
            public void onChanged(boolean on) { com.copfire.flint.kernel.QqConfig.setTasksEnabled(SettingsActivity.this, on); }
        }));
        taskCard.addView(divider());
        taskCard.addView(switchRow(Tr.s("屏幕操作（无障碍）"), Tr.s("让 QQ 机器人读屏、点击、输入"), com.copfire.flint.kernel.QqConfig.allowA11y(this), new CompoundCallback() {
            public void onChanged(boolean on) { com.copfire.flint.kernel.QqConfig.setAllowA11y(SettingsActivity.this, on); }
        }));
        taskCard.addView(divider());
        taskCard.addView(switchRow(Tr.s("终端命令"), Tr.s("允许通过 shell 执行本机命令"), com.copfire.flint.kernel.QqConfig.allowShell(this), new CompoundCallback() {
            public void onChanged(boolean on) { com.copfire.flint.kernel.QqConfig.setAllowShell(SettingsActivity.this, on); }
        }));
        taskCard.addView(divider());
        taskCard.addView(switchRow(Tr.s("联网搜索"), Tr.s("允许联网搜索与读取网页"), com.copfire.flint.kernel.QqConfig.allowWeb(this), new CompoundCallback() {
            public void onChanged(boolean on) { com.copfire.flint.kernel.QqConfig.setAllowWeb(SettingsActivity.this, on); }
        }));
        taskCard.addView(divider());
        taskCard.addView(switchRow(Tr.s("允许执行指令"), Tr.s("允许在 QQ 里使用 /clear、/thinking、/memory 等指令"), com.copfire.flint.kernel.QqConfig.commandsEnabled(this), new CompoundCallback() {
            public void onChanged(boolean on) { com.copfire.flint.kernel.QqConfig.setCommandsEnabled(SettingsActivity.this, on); }
        }));
        body.addView(taskCard);

        body.addView(sectionLabel(Tr.s("名单")));
        LinearLayout listCard = card();
        StringBuilder cur = new StringBuilder();
        java.util.List<String> list = com.copfire.flint.kernel.QqConfig.whitelist(this);
        for (int i = 0; i < list.size(); i++) {
            if (cur.length() > 0) cur.append('\n');
            cur.append(list.get(i));
        }
        final EditText etList = new EditText(this);
        etList.setText(cur.toString());
        etList.setTextSize(13);
        etList.setTextColor(Theme.text());
        etList.setHintTextColor(Theme.caption());
        etList.setHint(Tr.s("群 openid 或用户 openid，一行一个"));
        etList.setMinLines(4);
        etList.setGravity(Gravity.TOP | Gravity.START);
        etList.setBackground(Theme.round(Theme.surface2(), Theme.R_SM, this));
        etList.setPadding(dp(12), dp(10), dp(12), dp(10));
        listCard.addView(etList);
        listCard.addView(divider());
        listCard.addView(actionRow(Tr.s("保存名单"), new View.OnClickListener() {
            public void onClick(View v) {
                java.util.List<String> out = new java.util.ArrayList<String>();
                String[] parts = etList.getText().toString().split("\n");
                for (int i = 0; i < parts.length; i++) {
                    if (parts[i].trim().length() > 0) out.add(parts[i].trim());
                }
                com.copfire.flint.kernel.QqConfig.setWhitelist(SettingsActivity.this, out);
                toast(out.isEmpty() && "white".equals(com.copfire.flint.kernel.QqConfig.mode(SettingsActivity.this))
                        ? Tr.s("白名单为空：当前不会响应任何人") : Tr.s("已保存 ") + out.size() + Tr.s(" 项"));
                fillBody();
            }
        }));
        body.addView(listCard);

        body.addView(hintRow(Tr.s("被动回复有 5 分钟窗口，因此机器人会先回「处理中」，")
                + Tr.s("再把 Agent 的结果作为第二条发出。仅支持官方平台，不使用任何个人号协议。")));
            body.addView(sectionLabel(Tr.s("最近收到的来源")));
        LinearLayout recentCard = card();
        java.util.List<String> recent = com.copfire.flint.kernel.QqConfig.recent(this);
        if (recent.isEmpty()) {
            recentCard.addView(hintRow(Tr.s("尚未有收到过消息。对方发一条消息后，这里会显示它的 openid。")));
        } else {
            for (int i = 0; i < recent.size(); i++) {
                final String entry = recent.get(i);
                recentCard.addView(actionRow(entry + Tr.s("  · 点击此处加入名单"), new View.OnClickListener() {
                    public void onClick(View v) {
                        java.util.List<String> cur =
                                com.copfire.flint.kernel.QqConfig.whitelist(SettingsActivity.this);
                        String id = entry.substring(entry.indexOf("  ") + 2).trim();
                        if (!cur.contains(id)) cur.add(id);
                        com.copfire.flint.kernel.QqConfig.setWhitelist(SettingsActivity.this, cur);
                        toast(Tr.s("已加入名单"));
                        fillBody();
                    }
                }));
                if (i < recent.size() - 1) recentCard.addView(divider());
            }
        }
        recentCard.addView(divider());
        recentCard.addView(hintRow(Tr.s("今日已回复 ") + com.copfire.flint.kernel.QqConfig.todayCount(this)
                + Tr.s(" 条，上限 ") + com.copfire.flint.kernel.QqConfig.dailyLimitText(this)));

        // 上限可自行设定：填 0 表示不限制
        LinearLayout limitRow = new LinearLayout(this);
        limitRow.setOrientation(LinearLayout.HORIZONTAL);
        limitRow.setGravity(Gravity.CENTER_VERTICAL);
        limitRow.setPadding(dp(14), dp(10), dp(14), dp(10));

        TextView limitLabel = new TextView(this);
        limitLabel.setText(Tr.s("每日回复上限"));
        limitLabel.setTextSize(14);
        limitLabel.setTextColor(Theme.text());
        limitRow.addView(limitLabel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final EditText etLimit = new EditText(this);
        etLimit.setText(String.valueOf(com.copfire.flint.kernel.QqConfig.dailyLimit(this)));
        etLimit.setTextSize(13);
        etLimit.setTextColor(Theme.text());
        etLimit.setHintTextColor(Theme.caption());
        etLimit.setHint(Tr.s("0 = 不限制"));
        etLimit.setSingleLine(true);
        etLimit.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        etLimit.setBackground(Theme.round(Theme.surface2(), Theme.R_SM, this));
        etLimit.setPadding(dp(10), dp(6), dp(10), dp(6));
        etLimit.setWidth(dp(96));
        limitRow.addView(etLimit);

        TextView limitSave = new TextView(this);
        limitSave.setText(Tr.s("保存"));
        limitSave.setTextSize(13);
        limitSave.setTextColor(Theme.link());
        limitSave.setPadding(dp(12), dp(6), dp(2), dp(6));
        limitSave.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                int n;
                try {
                    n = Integer.parseInt(etLimit.getText().toString().trim());
                } catch (Throwable t) {
                    toast(Tr.s("请填数字，0 表示不限制"));
                    return;
                }
                if (n < 0) n = 0;
                com.copfire.flint.kernel.QqConfig.setDailyLimit(SettingsActivity.this, n);
                toast(n <= 0 ? Tr.s("已设为不限制") : Tr.s("已设为每天 ") + n + Tr.s(" 条"));
                fillBody();
            }
        });
        limitRow.addView(limitSave);
        recentCard.addView(divider());
        recentCard.addView(limitRow);
        body.addView(recentCard);

}

    /** 展示最近收到的原始帧，排查「未连接灵魂」这类问题用。 */
    private void showQqLogs() {
        java.util.List<String> logs = com.copfire.flint.kernel.QqConfig.logs(this);
        StringBuilder sb = new StringBuilder();
        if (logs.isEmpty()) {
            sb.append(Tr.s("尚未有日志。启用机器人后，握手与事件都会记在这里。"));
        } else {
            for (int i = 0; i < logs.size(); i++) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(logs.get(i));
            }
        }
        android.widget.TextView tv = new android.widget.TextView(this);
        tv.setText(sb.toString());
        tv.setTextSize(12);
        tv.setTextColor(Theme.text2());
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(16), dp(12), dp(16), dp(12));

        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(tv);

        new AppDialog.Builder(this)
                .setTitle(Tr.s("连接日志"))
                .setView(sv)
                .setPositiveButton(Tr.s("清空"), new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        com.copfire.flint.kernel.QqConfig.clearLogs(SettingsActivity.this);
                        fillBody();
                    }
                })
                .setNegativeButton(Tr.s("关闭"), null)
                .show();
    }

    /**
     * 扫码连接：官方 Agent 接入的三步之一。
     *
     * <p>只填 appId/appSecret 能连上网关、收到 READY，但机器人未有和这个
     * Agent 建立绑定，控制台会显示「服务未连接」且不推送消息。这里走
     * 官方 connector 的 create_bind_task / poll_bind_result 流程完成绑定。
     */
    private void startQqBind() {
        toast(Tr.s("正在创建绑定任务…"));
        new Thread(new Runnable() {
            public void run() {
                final com.copfire.flint.kernel.QqBind.Task task =
                        com.copfire.flint.kernel.QqBind.create();
                if (!task.ok()) {
                    final String err = task.error;
                    runOnUiThread(new Runnable() {
                        public void run() { toast(err); }
                    });
                    return;
                }
                runOnUiThread(new Runnable() {
                    public void run() { showQqBindDialog(task); }
                });
            }
        }, "qq-bind-create").start();
    }

    /** 展示二维码链接，并开始轮询绑定结果。 */
    private void showQqBindDialog(final com.copfire.flint.kernel.QqBind.Task task) {
        final android.app.Dialog[] holder = new android.app.Dialog[1];
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(8), dp(18), dp(8));

        TextView tip = new TextView(this);
        tip.setText(Tr.s("用手机 QQ 扫描下方二维码完成绑定；扫码后会自动写入 AppID 与 AppSecret。"));
        tip.setTextSize(13);
        tip.setTextColor(Theme.text2());
        tip.setPadding(0, 0, 0, dp(10));
        box.addView(tip);

        // 原生渲染二维码（扫的是这个绑定页面的地址），不必再开浏览器
        android.widget.ImageView qr = new android.widget.ImageView(this);
        qr.setImageBitmap(QrCode.render(task.url, dp(220)));
        qr.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        qr.setBackground(Theme.round(0xFFFFFFFF, Theme.R_SM, this));
        qr.setPadding(dp(8), dp(8), dp(8), dp(8));
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(dp(236), dp(236));
        qlp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
        box.addView(qr, qlp);

        TextView open = new TextView(this);
        open.setText(Tr.s("无法扫码？在浏览器打开"));
        open.setTextSize(13);
        open.setTextColor(Theme.link());
        open.setPadding(0, dp(10), 0, dp(4));
        open.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(task.url)));
                } catch (Throwable ignored) {}
            }
        });
        box.addView(open);

        holder[0] = new AppDialog.Builder(this)
                .setTitle(Tr.s("扫码绑定机器人"))
                .setView(box)
                .setPositiveButton(Tr.s("关闭"), null)
                .show();

        final boolean[] gone = {false};
        new Thread(new Runnable() {
            public void run() {
                for (int i = 0; i < 150 && !gone[0]; i++) {
                    try { Thread.sleep(2000); } catch (Throwable t) { break; }
                    final com.copfire.flint.kernel.QqBind.Result r =
                            com.copfire.flint.kernel.QqBind.poll(task);
                    if (r.status == 2 && r.appId.length() > 0 && r.appSecret.length() > 0) {
                        com.copfire.flint.kernel.QqConfig.save(SettingsActivity.this,
                                r.appId, r.appSecret);
                        gone[0] = true;
                        runOnUiThread(new Runnable() {
                            public void run() {
                                try { if (holder[0] != null) holder[0].dismiss(); } catch (Throwable ignored) {}
                                toast(Tr.s("绑定成功：AppID ") + r.appId);
                                fillBody();
                            }
                        });
                        return;
                    }
                    if (r.status == 3) {
                        gone[0] = true;
                        runOnUiThread(new Runnable() {
                            public void run() { toast(Tr.s("二维码已过期，请重新点扫码连接")); }
                        });
                        return;
                    }
                }
            }
        }, "qq-bind-poll").start();
    }

    /**
     * 完整连接测试：换 token → 取网关 → 真正建立 WebSocket → 等 READY。
     *
     * <p>只测 token 是不够的：token 通过而连接失败，才是「app 说连上了、
     * QQ 说未连上」这种情形的成因。这里把每一步的结果都记进日志。
     */
    private void testQq() {
        final String id = com.copfire.flint.kernel.QqConfig.appId(this);
        final String secret = com.copfire.flint.kernel.QqConfig.secret(this);
        if (id.length() == 0 || secret.length() == 0) {
            toast(Tr.s("先填写并保存凭据"));
            return;
        }
        toast(Tr.s("测试中：换 token → 取网关 → 建连…"));
        com.copfire.flint.kernel.QqConfig.clearLogs(this);
        new Thread(new Runnable() {
            public void run() {
                StringBuilder sb = new StringBuilder();
                com.copfire.flint.kernel.QqSocket sock = null;
                try {
                    com.copfire.flint.kernel.QqApi.Token t =
                            com.copfire.flint.kernel.QqApi.fetchToken(id, secret);
                    if (!t.ok()) {
                        sb.append(Tr.s("token 失败：")).append(t.error);
                        finishTest(sb.toString());
                        return;
                    }
                    sb.append(Tr.s("token 成功\n"));
                    com.copfire.flint.kernel.QqConfig.log(SettingsActivity.this, "token 成功");

                    String gw = com.copfire.flint.kernel.QqApi.gateway(t.value);
                    if (gw.length() == 0) {
                        sb.append(Tr.s("网关获取失败"));
                        finishTest(sb.toString());
                        return;
                    }
                    sb.append(Tr.s("网关：")).append(gw).append('\n');
                    com.copfire.flint.kernel.QqConfig.log(SettingsActivity.this, "网关 " + gw);

                    final boolean[] ready = {false};
                    final StringBuilder close = new StringBuilder();
                    final com.copfire.flint.kernel.QqSocket sock2 = new com.copfire.flint.kernel.QqSocket();
                    sock = sock2;
                    sock2.connect(gw, new com.copfire.flint.kernel.QqSocket.Listener() {
                        public void onOpen() {
                            com.copfire.flint.kernel.QqConfig.log(SettingsActivity.this, "WS 握手成功");
                        }
                        public void onText(String text) {
                            com.copfire.flint.kernel.QqProtocol.Frame f =
                                    com.copfire.flint.kernel.QqProtocol.parseFrame(text);
                            if (f == null) return;
                            com.copfire.flint.kernel.QqConfig.log(SettingsActivity.this,
                                    "op=" + f.op + (f.type.length() > 0 ? " t=" + f.type : ""));
                            if (f.op == com.copfire.flint.kernel.QqProtocol.OP_HELLO) {
                                try {
                                    sock2.send(com.copfire.flint.kernel.QqProtocol.identify(
                                            t.value, com.copfire.flint.kernel.QqProtocol.FULL_INTENTS));
                                    com.copfire.flint.kernel.QqConfig.log(SettingsActivity.this, "已发送 identify");
                                } catch (Throwable e) {
                                    com.copfire.flint.kernel.QqConfig.log(SettingsActivity.this,
                                            Tr.s("identify 发送失败：") + e.getMessage());
                                }
                            }
                            if ("READY".equals(f.type)) ready[0] = true;
                        }
                        public void onClosed(String reason) {
                            close.append(reason);
                        }
                    });

                    // 最多等 8 秒
                    for (int i = 0; i < 16 && !ready[0]; i++) {
                        Thread.sleep(500);
                    }
                    sb.append(ready[0] ? Tr.s("✅ READY 收到：连接可用")
                            : Tr.s("❌ 未收到 READY") + (close.length() > 0 ? "（" + close + "）" : ""));
                } catch (Throwable e) {
                    sb.append(Tr.s("失败：")).append(e.getMessage());
                } finally {
                    try { if (sock != null) sock.close(); } catch (Throwable ignored) {}
                }
                finishTest(sb.toString());
            }
        }, "qq-test").start();
    }

    private void finishTest(final String result) {
        com.copfire.flint.kernel.QqConfig.setStatus(SettingsActivity.this, result);
        runOnUiThread(new Runnable() {
            public void run() {
                toast(result.replace("\n", " "));
                fillBody();
            }
        });
    }

    /**
     * 启用 / 停用机器人。
     *
     * <p>只更新按钮与状态两行文字，不调用 fillBody：整页重建在视觉上等同于
     * 「应用重载了一遍」，用户会以为是崩溃重启。
     */
    private void toggleQq(boolean on, TextView toggleBtn, TextView statusText) {
        com.copfire.flint.kernel.QqConfig.setEnabled(this, on);
        android.content.Intent svc = new android.content.Intent(this,
                com.copfire.flint.service.QqBotService.class);
        String result;
        try {
            if (on) {
                if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
                else startService(svc);
                result = Tr.s("已启用，正在连接…");
            } else {
                stopService(svc);
                result = Tr.s("已停用");
            }
            com.copfire.flint.kernel.QqConfig.setStatus(this, result);
        } catch (Throwable t) {
            result = Tr.s("操作失败：") + t.getMessage();
        }
        if (toggleBtn != null) {
            toggleBtn.setText(on ? Tr.s("停用机器人") : Tr.s("启用机器人"));
        }
        if (statusText != null) {
            statusText.setText(Tr.s("状态：") + com.copfire.flint.kernel.QqConfig.status(this));
        }
        toast(result);
    }

    // ------------------------------------------------------------ 数据管理

    /**
     * 数据管理：导入、导出、清空。
     *
     * <p>导入按文件内容识不要来源（Flint / DeepSeek / ChatGPT / Claude /
     * 通用 JSON、JSONL），无法识不要就明确报错，不会假装成功。
     */
    private void pageData(LinearLayout body) {
        final com.copfire.flint.kernel.SessionStore st =
                new com.copfire.flint.kernel.SessionStore(this);

        body.addView(sectionLabel(Tr.s("对话记录")));
        LinearLayout importCard = card();
        importCard.addView(actionRow(Tr.s("导入对话记录"), new View.OnClickListener() {
            public void onClick(View v) { pickImport(); }
        }));
        importCard.addView(divider());
        importCard.addView(hintRow(Tr.s("直接选导出的 zip 即可，不用先解压。\n")
                + Tr.s("已支持：DeepSeek 导出（chat_sessions 内的会话文件）、ChatGPT、")
                + Tr.s("Claude、本应用的导出包，以及任何「带角色与正文的消息列表」的 JSON。\n")
                + Tr.s("思考过程会一并保留；工具调用记录与免责声明不会导入。\n")
                + Tr.s("导入总是新建会话，不会覆盖现有记录。")));
        importCard.addView(divider());
        importCard.addView(actionRow(Tr.s("导出全部对话记录"), new View.OnClickListener() {
            public void onClick(View v) { pickExport(); }
        }));
        importCard.addView(divider());
        importCard.addView(hintRow(Tr.s("导出的是一个 json 文件，含所有会话、分支与分组；")
                + Tr.s("换设备时导入它即可完整搬过去。")));
        body.addView(importCard);

        body.addView(sectionLabel(Tr.s("应用设置备份")));
        LinearLayout backupCard = card();
        backupCard.addView(actionRow(Tr.s("导出应用设置"), new View.OnClickListener() {
            public void onClick(View v) { pickSettingsExport(); }
        }));
        backupCard.addView(divider());
        backupCard.addView(actionRow(Tr.s("导入应用设置"), new View.OnClickListener() {
            public void onClick(View v) { pickSettingsImport(); }
        }));
        backupCard.addView(divider());
        backupCard.addView(hintRow(Tr.s("备份包含：设置参数、API Key、各套接口配置、QQ 机器人、")
                + Tr.s("MCP 与定时任务。\n")
                + Tr.s("注意：为便于跨设备恢复，API Key 与 QQ AppSecret 在备份文件中是明文，")
                + Tr.s("请妥善保管该文件。导入会覆盖当前同名设置。")));
        body.addView(backupCard);
            body.addView(sectionLabel(Tr.s("清空")));
        LinearLayout dangerCard = card();
        dangerCard.addView(actionRow(Tr.s("删除所有历史对话"), Theme.danger(), new View.OnClickListener() {
            public void onClick(View v) {
                new AppDialog.Builder(SettingsActivity.this)
                        .setTitle(Tr.s("删除所有历史对话"))
                        .setMessage(Tr.s("所有会话、分支和分组都会被删除，无法恢复。")
                                + Tr.s("建议先导出一份备份。确定吗？"))
                        .setPositiveButton(Tr.s("全部删除"), Theme.danger(),
                                new android.content.DialogInterface.OnClickListener() {
                            public void onClick(android.content.DialogInterface d, int w) {
                                st.deleteAll();
                                toast(Tr.s("已删除全部历史，并新建了一个空会话"));
                            }
                        })
                        .setNegativeButton(Tr.s("取消"), null)
                        .show();
            }
        }));
        dangerCard.addView(divider());
        dangerCard.addView(hintRow(Tr.s("只影响本机的会话记录，不影响 API Key、插件与凭据库。")));
        body.addView(dangerCard);

}

    private void pickSettingsExport() {
        String name = "dshandroid-settings-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmm",
                java.util.Locale.US).format(new java.util.Date()) + ".json";
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(android.content.Intent.CATEGORY_OPENABLE);
        i.setType("application/json");
        i.putExtra(android.content.Intent.EXTRA_TITLE, name);
        try {
            startActivityForResult(i, REQ_SETTINGS_EXPORT);
        } catch (Throwable t) {
            toast(Tr.s("未有可用的文件保存位置"));
        }
    }

    private void pickSettingsImport() {
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(android.content.Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(android.content.Intent.EXTRA_MIME_TYPES,
                new String[]{"application/json", "text/plain", "application/octet-stream"});
        try {
            startActivityForResult(i, REQ_SETTINGS_IMPORT);
        } catch (Throwable t) {
            toast(Tr.s("未有可用的文件选择器"));
        }
    }

    private void doSettingsExport(final android.net.Uri uri) {
        new Thread(new Runnable() {
            public void run() {
                String err = null;
                try {
                    org.json.JSONObject all = com.copfire.flint.kernel.AppBackup.exportAll(SettingsActivity.this);
                    java.io.OutputStream os = getContentResolver().openOutputStream(uri);
                    if (os == null) throw new Exception(Tr.s("无法写入"));
                    os.write(all.toString().getBytes("UTF-8"));
                    os.flush();
                    os.close();
                } catch (Throwable e) { err = e.getMessage(); }
                final String e2 = err;
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (e2 != null) toast(Tr.s("导出失败：") + e2);
                        else toast(Tr.s("已导出应用设置"));
                    }
                });
            }
        }, "backup-export").start();
    }

    private void doSettingsImport(final android.net.Uri uri) {
        new Thread(new Runnable() {
            public void run() {
                byte[] data = null;
                try { data = readBytes(uri); } catch (Throwable ignored) {}
                String err = (data == null) ? Tr.s("无法读取这个文件")
                        : com.copfire.flint.kernel.AppBackup.importAll(SettingsActivity.this,
                                new String(data, java.nio.charset.StandardCharsets.UTF_8));
                // 导入后刷新主题与字号
                final String ferr = err;
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (ferr != null) {
                            toast(Tr.s("导入失败：") + ferr);
                        } else {
                            toast(Tr.s("已导入应用设置"));
                            fillBody();
                        }
                    }
                });
            }
        }, "backup-import").start();
    }

    private void pickImport() {
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(android.content.Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(android.content.Intent.EXTRA_MIME_TYPES,
                new String[]{"application/json", "text/plain", "application/octet-stream",
                        "application/zip", "application/x-zip-compressed", "*/*"});
        try {
            startActivityForResult(i, REQ_IMPORT);
        } catch (Throwable t) {
            toast(Tr.s("未有可用的文件选择器"));
        }
    }

    private void pickExport() {
        String name = "dshandroid-chats-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmm",
                java.util.Locale.US).format(new java.util.Date()) + ".json";
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(android.content.Intent.CATEGORY_OPENABLE);
        i.setType("application/json");
        i.putExtra(android.content.Intent.EXTRA_TITLE, name);
        try {
            startActivityForResult(i, REQ_EXPORT);
        } catch (Throwable t) {
            toast(Tr.s("未有可用的文件保存位置"));
        }
    }

    @Override
    protected void onActivityResult(int req, int res, android.content.Intent data) {
        super.onActivityResult(req, res, data);
        if (data == null || data.getData() == null) return;
        android.net.Uri uri = data.getData();
        if (req == REQ_IMPORT) doImport(uri);
        else if (req == REQ_EXPORT) doExport(uri);
        else if (req == REQ_SETTINGS_EXPORT) doSettingsExport(uri);
        else if (req == REQ_SETTINGS_IMPORT) doSettingsImport(uri);
        else if (req == REQ_LOG_EXPORT) doLogExport(uri);
    }

    private void doImport(final android.net.Uri uri) {
        new Thread(new Runnable() {
            public void run() {
                byte[] data = null;
                try {
                    data = readBytes(uri);
                } catch (Throwable ignored) {}
                if (data == null) {
                    final String msg = Tr.s("无法读取这个文件");
                    runOnUiThread(new Runnable() {
                        public void run() { toast(msg); }
                    });
                    return;
                }
                String error = null;
                int sessionsAdded = 0, messages = 0;
                String format = "";
                try {
                    com.copfire.flint.kernel.ChatImport.Result r =
                            com.copfire.flint.kernel.ChatImport.parseBytes(data);
                    format = r.format;
                    com.copfire.flint.kernel.SessionStore st =
                            new com.copfire.flint.kernel.SessionStore(SettingsActivity.this);
                    for (int i = 0; i < r.sessions.size(); i++) {
                        com.copfire.flint.kernel.ChatImport.Imported im = r.sessions.get(i);
                        st.importSession(im.title, im.group, im.messages);
                        sessionsAdded++;
                        messages += im.messages.length();
                    }
                } catch (final Throwable t) {
                    error = t.getMessage();
                }
                final String f = format;
                final int sa = sessionsAdded, ms = messages;
                final String err = error;
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (err != null) {
                            new AppDialog.Builder(SettingsActivity.this)
                                    .setTitle(Tr.s("导入失败"))
                                    .setMessage(err + Tr.s("\n\n能识不要的格式：DeepSeek 导出、ChatGPT 导出、")
                                            + Tr.s("Claude 导出（zip 直读）、本应用的导出包，以及含 role/content 的 JSON 或 JSONL。"))
                                    .setPositiveButton(Tr.s("知道了"), null)
                                    .show();
                            return;
                        }
                        new AppDialog.Builder(SettingsActivity.this)
                                .setTitle(Tr.s("导入完成"))
                                .setMessage(Tr.s("来源：") + f + Tr.s("\n会话 ") + sa + Tr.s(" 个，消息 ") + ms + Tr.s(" 条。")
                                        + Tr.s("\n\n回到聊天页，打开会话列表即可看到。"))
                                .setPositiveButton(Tr.s("知道了"), null)
                                .show();
                    }
                });
            }
        }).start();
    }

    private void doExport(final android.net.Uri uri) {
        new Thread(new Runnable() {
            public void run() {
                String err = null;
                int n = 0;
                try {
                    com.copfire.flint.kernel.SessionStore st =
                            new com.copfire.flint.kernel.SessionStore(SettingsActivity.this);
                    org.json.JSONObject all = st.exportAll();
                    n = all.optJSONArray("sessions") == null ? 0 : all.optJSONArray("sessions").length();
                    java.io.OutputStream os = getContentResolver().openOutputStream(uri);
                    if (os == null) throw new Exception(Tr.s("无法写入"));
                    os.write(all.toString().getBytes("UTF-8"));
                    os.flush();
                    os.close();
                } catch (Throwable t) {
                    err = t.getMessage();
                }
                final String e = err;
                final int count = n;
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (e != null) {
                            new AppDialog.Builder(SettingsActivity.this)
                                    .setTitle(Tr.s("导出失败")).setMessage(e)
                                    .setPositiveButton(Tr.s("知道了"), null).show();
                        } else {
                            toast(Tr.s("已导出 ") + count + Tr.s(" 个会话"));
                        }
                    }
                });
            }
        }).start();
    }

    private byte[] readBytes(android.net.Uri uri) {
        try {
            java.io.InputStream in = getContentResolver().openInputStream(uri);
            if (in == null) return null;
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
                if (bo.size() > 64 * 1024 * 1024) break;   // 64MB 上限，防止选错文件把内存吃光
            }
            in.close();
            return bo.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------ 布局

    /** 0 = 根菜单，其余为子页。 */
    private int page = 0;
    private int savedPage = -1;
    private boolean keyVisible = false;

    /** 外壳只建一次，切页时只换内容，避免整窗重建导致闪。 */
    private TextView titleView;
    private LinearLayout bodyBox;

    private View build() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Theme.bg());
        root.addView(topBar());

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        rootScroll = sv;
        bodyBox = new LinearLayout(this);
        bodyBox.setOrientation(LinearLayout.VERTICAL);
        bodyBox.setPadding(dp(16), dp(4), dp(16), dp(40));
        sv.addView(bodyBox);
        root.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        fillBody();
        return root;
    }

    /** 只重建内容区，标题栏与窗口都不动。 */
    private void fillBody() {
        bound.clear();
        if (bodyBox == null) return;
        bodyBox.removeAllViews();
        if (page == 0) pageRoot(bodyBox);
        else if (page == 1) pageApi(bodyBox);
        else if (page == 2) pageFeatures(bodyBox);
        else if (page == 3) pagePlugins(bodyBox);
        else if (page == 4) pageAppearance(bodyBox);
        else if (page == 6) pageLicense(bodyBox);
        else if (page == 7) pageLanguage(bodyBox);
        else if (page == 8) pageVault(bodyBox);
        else if (page == 9) pagePresets(bodyBox);
        else if (page == 10) pageTerminal(bodyBox);
        else if (page == 11) pageBrowser(bodyBox);
        else if (page == 12) pageComputer(bodyBox);
        else if (page == 13) pageData(bodyBox);
        else if (page == 14) pageMemory(bodyBox);
        else if (page == 25) pageStorage(bodyBox);
        else if (page >= 26 && page <= 29) pageStorageDetail(bodyBox, page);
        else if (page == 30) pageAlpineMirror(bodyBox);
        else if (page == 31) pagePipNpmMirror(bodyBox, true);
        else if (page == 32) pagePipNpmMirror(bodyBox, false);
        else if (page == 33) pageRootfsFiles(bodyBox);
        else if (page == 15) pageSchedules(bodyBox);
        else if (page == 16) pageMcp(bodyBox);
        else if (page == 17) pageQq(bodyBox);
        else if (page == 18) pageRunLog(bodyBox);
        else if (page == 34) pageLogFile(bodyBox);
        else if (page == 19) pageQqLog(bodyBox);
        else if (page == 20) pageAddProvider(bodyBox);
        else if (page == 21) pageAuthMethod(bodyBox);
        else if (page == 22) pageProviderConfig(bodyBox);
        else if (page == 23) pageFontSize(bodyBox);
        else pageAbout(bodyBox);
    }

    /** 根菜单：顶部三个数值 + 按功能分组入口。 */
    private void pageRoot(LinearLayout body) {
        statsHeader(body);

        body.addView(sectionLabel(Tr.s("模型与对话")));
        LinearLayout talk = card();
        addMenu(talk, menuRow(IconView.KEY, Texts.t(this, "endpoint"), Texts.t(this, "sub_endpoint"), 1));
        addMenu(talk, menuRow(IconView.WRENCH, Tr.s("功能设置"), Tr.s("联网、屏幕操作、悬浮窗、上下文记忆"), 2));
        addMenu(talk, menuRow(IconView.DOC, Texts.t(this, "presets"), Tr.s("提前交代工作环境与背景"), 9));
        addMenu(talk, menuRow(IconView.BOOKMARK, Tr.s("长期记忆"), Tr.s("AI 跨对话记住的事实，可查看与编辑"), 14));
        addMenu(talk, menuRow(IconView.PLUGIN, Texts.t(this, "plugins"), Texts.t(this, "sub_plugins"), 3));
        addMenu(talk, menuRow(IconView.PLUGIN, Tr.s("MCP 服务器"), Tr.s("接入外部工具服务器（HTTP）"), 16));
        addMenu(talk, menuRow(IconView.REFRESH, Tr.s("定时任务"), Tr.s("到点自动执行一条提示词"), 15));
        body.addView(talk);

        body.addView(sectionLabel(Tr.s("工具与能力")));
        LinearLayout tools = card();
        addMenu(tools, menuRow(IconView.TERMINAL, Texts.t(this, "terminal"), Tr.s("在应用内执行系统命令"), 10));
        addMenu(tools, menuRow(IconView.WINDOW, Tr.s("内置虚拟机"), Tr.s("实时画面与截图"), 12));
        addMenu(tools, menuRow(IconView.BAG, Texts.t(this, "browser"), Tr.s("查看 AI 正在访问的页面"), 11));
        addMenu(tools, menuRow(IconView.GLOBE, Tr.s("QQ 机器人"), Tr.s("接入官方 QQ 机器人"), 17));
        addMenu(tools, menuRow(IconView.LOCK, Tr.s("凭据库"), Tr.s("给 AI 用的凭据，不进聊天记录"), 8));
        body.addView(tools);

        body.addView(sectionLabel(Tr.s("外观与语言")));
        LinearLayout look = card();
        addMenu(look, menuRow(IconView.PALETTE, Texts.t(this, "appearance"), Texts.t(this, "sub_appearance"), 4));
        addMenu(look, menuRow(IconView.GLOBE, Texts.t(this, "language"), Texts.t(this, "sub_language"), 7));
        body.addView(look);

        body.addView(sectionLabel(Tr.s("数据与关于")));
        LinearLayout sys = card();
        addMenu(sys, menuRow(IconView.BAG, Tr.s("存储"), Tr.s("查看各类数据占用与会话大小"), 25));
        addMenu(sys, menuRow(IconView.DOC, Tr.s("运行日志"), Tr.s("按天/按版本查看运行日志"), 18));
        addMenu(sys, menuRow(IconView.BOOKMARK, Tr.s("数据管理"), Tr.s("导入 / 导出对话记录、清空历史"), 13));
        addMenu(sys, menuRow(IconView.INFO, Texts.t(this, "about"), Texts.t(this, "sub_about"), 5));
        body.addView(sys);
    }

    /** 菜单里连续加一行：中间自动补分隔线。 */
    private void addMenu(LinearLayout card, View row) {
        if (card.getChildCount() > 0) card.addView(divider());
        card.addView(row);
    }

    /** 顶部数值：余额与请求数并排，token 单独一行。 */
    private void statsHeader(LinearLayout body) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.setMargins(0, dp(12), 0, 0);
        row.setLayoutParams(rlp);

        LinearLayout left = statCard(Tr.s("账户余额"), balanceText(), new View.OnClickListener() {
            public void onClick(View v) { refreshBalance(); }
        });
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        llp.setMargins(0, 0, dp(8), 0);
        row.addView(left, llp);

        LinearLayout right = statCard(Tr.s("API 请求数"),
                String.valueOf(com.copfire.flint.kernel.UsageStats.requests(this)), null);
        row.addView(right, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        body.addView(row);

        long total = com.copfire.flint.kernel.UsageStats.totalTokens(this);
        long p = com.copfire.flint.kernel.UsageStats.promptTokens(this);
        long c = com.copfire.flint.kernel.UsageStats.completionTokens(this);
        LinearLayout tok = statCard(Tr.s("累计消耗 token"), formatNum(total), null);
        TextView sub = new TextView(this);
        sub.setText(Tr.s("输入 ") + formatNum(p) + Tr.s(" · 输出 ") + formatNum(c));
        sub.setTextSize(11);
        sub.setTextColor(Theme.caption());
        sub.setPadding(dp(16), 0, dp(16), dp(12));
        tok.addView(sub);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.setMargins(0, dp(8), 0, 0);
        tok.setLayoutParams(tlp);
        body.addView(tok);
    }

    /** 一块数值卡：小标题 + 大数字。 */
    private LinearLayout statCard(String label, String value, View.OnClickListener click) {
        LinearLayout c = card();
        if (click != null) c.setOnClickListener(click);

        TextView l = new TextView(this);
        l.setText(label);
        l.setTextSize(11);
        l.setTextColor(Theme.caption());
        l.setPadding(dp(16), dp(12), dp(16), 0);
        c.addView(l);

        TextView v = new TextView(this);
        v.setText(value);
        v.setTextSize(20);
        v.setTypeface(null, android.graphics.Typeface.BOLD);
        v.setTextColor(Theme.text());
        v.setPadding(dp(16), dp(2), dp(16), dp(12));
        c.addView(v);
        return c;
    }

    private static String formatNum(long n) {
        if (n < 1000) return String.valueOf(n);
        return String.format(java.util.Locale.US, "%,d", n);
    }

    /** 余额：先显示缓存，点击重新查。 */
    private String balanceText() {
        String cached = sp.getString("balance_cache", "");
        if (cached == null || cached.length() == 0) return Tr.s("点击此处查询");
        return cached;
    }

    private void refreshBalance() {
        Snack.show(this, Tr.s("正在查询余额…"));
        new Thread(new Runnable() {
            public void run() {
                final com.copfire.flint.kernel.Balance.Info info =
                        com.copfire.flint.kernel.Balance.fetch(SettingsActivity.this);
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (info.error != null) {
                            Snack.show(SettingsActivity.this, Tr.s("查询失败：") + info.error);
                            return;
                        }
                        String text = info.amount + " " + info.currency;
                        sp.edit().putString("balance_cache", text).apply();
                        fillBody();
                    }
                });
            }
        }, "balance").start();
    }

    private View menuRow(int icon, final String title, String sub, final int target) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), dp(14), dp(16), dp(14));
        r.setBackground(pressable());

        IconView iv = new IconView(this, icon, 20);
        iv.setColor(Theme.text2());
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.setMargins(0, 0, dp(14), 0);
        r.addView(iv, ilp);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(15);
        t.setTextColor(Theme.text());
        col.addView(t);
        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextSize(12);
        s.setTextColor(Theme.caption());
        s.setPadding(0, dp(3), 0, 0);
        col.addView(s);
        r.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView arrow = new TextView(this);
        arrow.setText("\u203A");
        arrow.setTextSize(18);
        arrow.setTextColor(Theme.text3());
        r.addView(arrow);

        r.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { gotoPage(target); }
        });
        return r;
    }

    /**
     * 返回键：先回上一级页面，已经在根页面才退出。
     *
     * <p>之前未有接管返回，按就直接把整个设置页关掉，
     * 哪怕正停在三层菜单里。
     */
    @Override
    public void onBackPressed() {
        if (!navStack.isEmpty() || page != 0) {
            goBack();
            return;
        }
        super.onBackPressed();
    }

    /** 预设服务商列表：点一个就把名称与地址填好，只需再填 API Key。 */
    private void pickPresetProvider(final com.copfire.flint.kernel.SessionStore store,
                                    final com.copfire.flint.kernel.Profiles profiles) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(6), dp(14), dp(6));

        for (int i = 0; i < ENDPOINT_PRESETS.length; i++) {
            final String label = ENDPOINT_PRESETS[i][0];
            final String url = ENDPOINT_PRESETS[i][1];
            TextView row = new TextView(this);
            row.setText(label);
            row.setTextSize(14);
            row.setTextColor(Theme.text());
            row.setPadding(dp(6), dp(12), dp(6), dp(12));
            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    try { if (presetDialog != null) presetDialog.dismiss(); } catch (Throwable ignored) {}
                    editProfileWithPreset(store, profiles, label, url);
                }
            });
            box.addView(row);
            if (i < ENDPOINT_PRESETS.length - 1) box.addView(divider());
        }

        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(box);
        presetDialog = new AppDialog.Builder(this)
                .setTitle(Tr.s("选择服务商"))
                .setView(sv)
                .setNegativeButton(Tr.s("取消"), null)
                .show();
    }

    private android.app.Dialog presetDialog;

    /** 用预设的名称与地址打开编辑弹窗（新增一份配置）。 */
    private void editProfileWithPreset(final com.copfire.flint.kernel.SessionStore store,
                                      final com.copfire.flint.kernel.Profiles profiles,
                                      final String name, final String baseUrl) {
        final int idx = -1;
        final com.copfire.flint.kernel.Profiles.Profile src =
                new com.copfire.flint.kernel.Profiles.Profile(name, baseUrl, "", "", "medium");

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(6), dp(18), dp(6));

        final EditText etName = fieldInput(src.name, false, Tr.s("配置名称"));
        final EditText etBase = fieldInput(src.baseUrl, false, C.DEFAULT_BASE_URL);
        final EditText etKey = fieldInput("", true, "sk-...");
        box.addView(fieldLabel(Tr.s("名称")));
        box.addView(etName);
        box.addView(fieldLabel(Tr.s("接口地址")));
        box.addView(etBase);
        box.addView(fieldLabel("API Key"));
        box.addView(etKey);
        box.addView(hintRow(Tr.s("模型不用在这里填，聊天页的模型弹层会按这套接口读取的列表里直接选。")));

        new AppDialog.Builder(this)
                .setTitle(Tr.s("新增配置 · ") + name)
                .setView(box)
                .setPositiveButton(Tr.s("保存"), new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String n = etName.getText().toString().trim();
                        String b = etBase.getText().toString().trim();
                        String k = etKey.getText().toString().trim();
                        if (n.length() == 0) n = Tr.s("未命名");
                        if (b.length() == 0) b = C.DEFAULT_BASE_URL;
                        if (profiles.nameTaken(n, idx)) { toast(Tr.s("已有同名配置")); return; }
                        profiles.add(new com.copfire.flint.kernel.Profiles.Profile(n, b, k, "", src.level));
                        store.saveProfiles(profiles);
                        toast(Tr.s("已新增配置"));
                        fillBody();
                    }
                })
                .setNegativeButton(Tr.s("取消"), null)
                .show();
    }

    /**
     * 编辑 / 新增一份配置。    /**
     * 编辑 / 新增一份配置。
     *
     * @param idx 已有配置的下标；传 -1 表示新增
     */
    private void editProfile(final com.copfire.flint.kernel.SessionStore store,
                             final com.copfire.flint.kernel.Profiles profiles, final int idx) {
        final boolean isNew = idx < 0;
        final com.copfire.flint.kernel.Profiles.Profile src =
                isNew ? new com.copfire.flint.kernel.Profiles.Profile("", C.DEFAULT_BASE_URL, "", "", "medium")
                      : profiles.get(idx).copy();

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(6), dp(18), dp(6));

        final EditText etName = fieldInput(src.name, false, Tr.s("配置名称，例如「官方」「中转」"));
        final EditText etBase = fieldInput(src.baseUrl, false, C.DEFAULT_BASE_URL);
        final EditText etKey = fieldInput(src.apiKey, true, "sk-...");


        box.addView(fieldLabel(Tr.s("名称")));
        box.addView(etName);
        box.addView(fieldLabel(Tr.s("接口地址")));
        box.addView(etBase);

        // 预设地址：点击填进地址框，仍可继续改
        LinearLayout presets = new LinearLayout(this);
        presets.setOrientation(LinearLayout.HORIZONTAL);
        presets.setPadding(0, dp(6), 0, dp(2));
        for (int i = 0; i < ENDPOINT_PRESETS.length; i++) {
            final String label = ENDPOINT_PRESETS[i][0];
            final String url = ENDPOINT_PRESETS[i][1];
            TextView chip = new TextView(this);
            chip.setText(label);
            chip.setTextSize(11);
            chip.setTextColor(Theme.link());
            chip.setPadding(dp(8), dp(5), dp(8), dp(5));
            chip.setBackground(Theme.round(Theme.surface2(), Theme.R_SM, this));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(6);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    etBase.setText(url);
                    if (etName.getText().toString().trim().length() == 0) etName.setText(label);
                }
            });
            presets.addView(chip);
        }
        android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.addView(presets);
        box.addView(hs);

        box.addView(fieldLabel("API Key"));
        box.addView(etKey);
        box.addView(hintRow(Tr.s("模型不需要在这里填：聊天页的模型弹层会按这套接口读取的列表里直接选。")));

        new AppDialog.Builder(this)
                .setTitle(isNew ? Tr.s("新增配置") : Tr.s("编辑配置"))
                .setView(box)
                .setPositiveButton(Tr.s("保存"), new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String name = etName.getText().toString().trim();
                        String base = etBase.getText().toString().trim();
                        String key = etKey.getText().toString().trim();
                        String model = src.model;   // 上次在该接口用过的模型，换接口时保留
                        if (name.length() == 0) name = Tr.s("未命名");
                        if (profiles.nameTaken(name, idx)) {
                            toast(Tr.s("已有同名配置"));
                            return;
                        }
                        com.copfire.flint.kernel.Profiles.Profile p =
                                new com.copfire.flint.kernel.Profiles.Profile(
                                        name,
                                        base.length() == 0 ? C.DEFAULT_BASE_URL : base,
                                        key, model == null ? "" : model, src.level);
                        p.format = src.format;
                        if (isNew) profiles.add(p);
                        else profiles.update(idx, p);
                        store.saveProfiles(profiles);
                        toast(isNew ? Tr.s("已新增配置") : Tr.s("已保存"));
                        fillBody();
                    }
                })
                .setNegativeButton(Tr.s("取消"), null)
                .show();
    }

    private ScrollView rootScroll;
    /** 每个设置页记住滚动位置：从子页返回时回到原处，而不是跳回顶部。 */
    private final int[] scrollByPage = new int[32];

    /** 页面返回栈：子页按返回键回到进入它的那一页，而不是直接回设置首页。 */
    private final java.util.ArrayList<Integer> navStack = new java.util.ArrayList<Integer>();
    private boolean navGoingBack = false;

    /** 回到上一页（或退出设置）。 */
    private void goBack() {
        if (!navStack.isEmpty()) {
            int prev = navStack.remove(navStack.size() - 1);
            navGoingBack = true;
            gotoPage(prev);
            return;
        }
        if (page != 0) {
            navGoingBack = true;
            gotoPage(0);
            return;
        }
        finish();
    }

    /** 清掉返回栈后进入某页（例如保存配置后回接口列表，返回不该再回到表单）。 */
    private void gotoPageReset(int target) {
        navStack.clear();
        navGoingBack = true;
        gotoPage(target);
    }

    private void gotoPage(int target) {
        if (!navGoingBack && page != target) navStack.add(page);
        navGoingBack = false;
        if (rootScroll != null && page >= 0 && page < scrollByPage.length) {
            scrollByPage[page] = rootScroll.getScrollY();
        }
        page = target;
        final int restore = (target >= 0 && target < scrollByPage.length) ? scrollByPage[target] : 0;
        if (titleView != null) titleView.setText(pageTitle());
        fillBody();
        // 等新内容完成布局再滚：post 会在测量之前执行，scrollTo 会被
        // 夹到旧内容的高度（=0），于是每次都回到顶部。用 PreDraw 才可靠。
        if (rootScroll != null) {
            rootScroll.getViewTreeObserver().addOnPreDrawListener(
                    new android.view.ViewTreeObserver.OnPreDrawListener() {
                        public boolean onPreDraw() {
                            try {
                                rootScroll.getViewTreeObserver().removeOnPreDrawListener(this);
                            } catch (Throwable ignored) {}
                            rootScroll.scrollTo(0, restore);
                            return true;
                        }
                    });
        }
        bodyBox.setAlpha(0f);
        bodyBox.setTranslationX(dp(10));
        bodyBox.animate().alpha(1f).translationX(0).setDuration(170).start();
    }

    // ------------------------------------------------------------ 接口与密钥

    /** 常用接口地址；选中后填进「地址」输入框，仍可继续改。 */
    static final String[][] ENDPOINT_PRESETS = {
            {Tr.s("DeepSeek 官方"), "https://api.deepseek.com"},
            {"OpenAI", "https://api.openai.com/v1"},
            {Tr.s("Anthropic（OpenAI 兼容）"), "https://api.anthropic.com/v1"},
            {Tr.s("Google Gemini（OpenAI 兼容）"), "https://generativelanguage.googleapis.com/v1beta/openai/"},
            {"xAI Grok", "https://api.x.ai/v1"},
            {"Kimi（Moonshot）", "https://api.moonshot.cn/v1"},
            {Tr.s("智谱 GLM"), "https://open.bigmodel.cn/api/paas/v4"},
            {Tr.s("通义千问（兼容模式）"), "https://dashscope.aliyuncs.com/compatible-mode/v1"},
            {"OpenRouter", "https://openrouter.ai/api/v1"},
            {Tr.s("硅基流动"), "https://api.siliconflow.cn/v1"},
            {Tr.s("本地 Ollama"), "http://127.0.0.1:11434/v1"},
    };

    /**
     * 接口与密钥：改成「配置档案」列表。
     *
     * <p>一份档案 = 一组地址 + 密钥 + 模型。常用多套（官方、中转、本地）
     * 时可以并存，点击就切换，不必反复输入密钥。
     */
    private void pageApi(LinearLayout body) {
        final com.copfire.flint.kernel.SessionStore store =
                new com.copfire.flint.kernel.SessionStore(this);
        final com.copfire.flint.kernel.Profiles profiles = store.profiles();

        body.addView(sectionLabel(Tr.s("配置档案")));
        LinearLayout listCard = card();
        for (int i = 0; i < profiles.items().size(); i++) {
            final int idx = i;
            final com.copfire.flint.kernel.Profiles.Profile pf = profiles.items().get(i);
            final boolean activeNow = i == profiles.activeIndex();

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(14), dp(11), dp(14), dp(11));
            row.setBackground(pressable());

            LinearLayout titleRow = new LinearLayout(this);
            titleRow.setOrientation(LinearLayout.HORIZONTAL);
            titleRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView name = new TextView(this);
            name.setText(pf.name == null || pf.name.length() == 0 ? Tr.s("未命名") : pf.name);
            name.setTextSize(14);
            name.setTextColor(Theme.text());
            titleRow.addView(name, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView mark = new TextView(this);
            mark.setText(activeNow ? Tr.s("使用中") : Tr.s("切换"));
            mark.setTextSize(12);
            mark.setTextColor(activeNow ? Theme.accent() : Theme.link());
            titleRow.addView(mark);
            row.addView(titleRow);

            TextView sub = new TextView(this);
            sub.setText((pf.baseUrl == null || pf.baseUrl.length() == 0 ? Tr.s("未填地址") : pf.baseUrl)
                    + (pf.model == null || pf.model.length() == 0 ? "" : "  ·  " + pf.model));
            sub.setTextSize(11);
            sub.setTextColor(Theme.caption());
            sub.setPadding(0, dp(3), 0, 0);
            row.addView(sub);

            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (activeNow) {
                        openConfigPage(idx);
                        return;
                    }
                    profiles.setActive(idx);
                    store.saveProfiles(profiles);
                    toast(Tr.s("已切换到「") + profiles.active().name + "」");
                    fillBody();
                }
            });
            row.setOnLongClickListener(new View.OnLongClickListener() {
                public boolean onLongClick(View v) {
                    List<MiniMenu.Item> items = new java.util.ArrayList<MiniMenu.Item>();
                    items.add(MiniMenu.Item.of(Tr.s("编辑"), new Runnable() {
                        public void run() { openConfigPage(idx); }
                    }));
                    items.add(MiniMenu.Item.of(Tr.s("删除"), new Runnable() {
                        public void run() {
                            String nm = profiles.get(idx) == null ? "" : profiles.get(idx).name;
                            profiles.remove(idx);
                            store.saveProfiles(profiles);
                            toast(Tr.s("已删除「") + nm + "」"
                                    + (profiles.items().isEmpty() ? Tr.s("，当前未有配置") : ""));
                            fillBody();
                        }
                    }));
                    MiniMenu.show(SettingsActivity.this, v, pf.name, items);
                    return true;
                }
            });
            listCard.addView(row);
            if (i < profiles.items().size() - 1) listCard.addView(divider());
        }
        listCard.addView(divider());
        listCard.addView(actionRow(Tr.s("＋ 添加 AI 服务商"), new View.OnClickListener() {
            public void onClick(View v) { gotoPage(20); }
        }));
        body.addView(listCard);
        body.addView(hintRow(Tr.s("每份配置各自保存地址、密钥与模型。聊天页标题下方的模型弹层里也能直接切换。")));

        body.addView(sectionLabel(Tr.s("模型")));
        LinearLayout modelCard = card();
        modelHost = new LinearLayout(this);
        modelHost.setOrientation(LinearLayout.VERTICAL);
        modelCard.addView(modelHost);
        modelCard.addView(divider());
        modelCard.addView(actionRow(Tr.s("重新读取模型列表"), new View.OnClickListener() {
            public void onClick(View v) { fetchModels(true); }
        }));
        body.addView(modelCard);
        rebuildModelHost(false);

        body.addView(hintRow(Tr.s("模型与推理强度在聊天页标题下方切换。")));

        body.addView(sectionLabel(Tr.s("网络")));
        LinearLayout netCard = card();
        String uaNow = sp.getString(C.KEY_USER_AGENT, "");
        netCard.addView(actionRow("User-Agent" + (uaNow.trim().length() == 0 ? Tr.s("（默认）") : "：" + uaNow),
                new View.OnClickListener() {
                    public void onClick(View v) { showUaDialog(); }
                }));
        body.addView(netCard);
        body.addView(hintRow(Tr.s("自定义请求的 User-Agent，留空使用默认 Flint/") + C.VERSION + Tr.s("。仅作用于对话请求。")));
    }

    /** 自定义 User-Agent 弹窗。 */
    private void showUaDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(6), dp(18), dp(6));

        final EditText et = fieldInput(sp.getString(C.KEY_USER_AGENT, ""), false,
                Tr.s("留空使用默认 Flint/") + C.VERSION);
        box.addView(fieldLabel("User-Agent"));
        box.addView(et);
        box.addView(hintRow(Tr.s("发送给模型接口的 User-Agent 头。留空恢复默认。")));

        new AppDialog.Builder(this)
                .setTitle("User-Agent")
                .setView(box)
                .setPositiveButton(Tr.s("保存"), new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String v = et.getText().toString().trim();
                        sp.edit().putString(C.KEY_USER_AGENT, v).apply();
                        com.copfire.flint.kernel.AppLog.i(SettingsActivity.this, "设置",
                                "User-Agent = " + (v.length() == 0 ? Tr.s("默认") : v));
                        toast(v.length() == 0 ? Tr.s("已恢复默认 User-Agent") : Tr.s("已保存 User-Agent"));
                        fillBody();
                    }
                })
                .setNegativeButton(Tr.s("取消"), null)
                .show();
    }

    private TextView fieldLabel(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(11);
        t.setTextColor(Theme.caption());
        t.setPadding(dp(14), dp(12), dp(14), dp(2));
        return t;
    }

    private EditText fieldInput(String value, boolean secret, String hint) {
        EditText et = new EditText(this);
        et.setText(value);
        et.setHint(hint);
        et.setTextSize(14);
        et.setSingleLine(true);
        et.setTextColor(Theme.text());
        et.setHintTextColor(Theme.caption());
        et.setPadding(dp(14), dp(11), dp(14), dp(11));
        et.setBackground(Theme.round(Theme.surface2(), Theme.R_LG, this));
        et.setInputType(InputType.TYPE_CLASS_TEXT
                | (secret ? InputType.TYPE_TEXT_VARIATION_PASSWORD
                          : InputType.TYPE_TEXT_VARIATION_URI));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(14), dp(4), dp(14), dp(6));
        et.setLayoutParams(lp);
        return et;
    }


    // ------------------------------------------------------------ 更新

    private TextView updateStatusView;
    /** 检查中标志：避免连点触发多次请求。 */
    private boolean checking = false;

    private void setUpdateStatus(String text) {
        if (updateStatusView != null) updateStatusView.setText(text);
    }

    // ------------------------------------------------------------ 工具能力

    // ------------------------------------------------------------ 功能设置

    /**
     * 功能设置：把「要开/要关的能力」集中在一页。
     *
     * <p>以前这些散在「工具能力」和「悬浮窗」两页里，找一个开关要翻两层。
     * 现在按能力分组：屏幕操作、悬浮窗、上下文记忆，以后新增的能力也加在这里。
     */
    private void pageFeatures(LinearLayout body) {
        // ---- 屏幕操作 ----
        body.addView(sectionLabel(Tr.s("屏幕操作")));
        LinearLayout a11yCard = card();
        a11yCard.addView(switchRow(Tr.s("屏幕操作（无障碍）"), Tr.s("允许 Agent 读取和操作屏幕"),
                sp.getBoolean(C.KEY_A11Y_ENABLED, true),
                new CompoundCallback() {
                    public void onChanged(boolean checked) {
                        sp.edit().putBoolean(C.KEY_A11Y_ENABLED, checked).apply();
                    }
                }));
        a11yCard.addView(divider());
        a11yCard.addView(row(Tr.s("开启屏幕操作"), "__a11y",
                new Fmt() {
                    public String get() {
                        return com.copfire.flint.a11y.A11yState.describe(SettingsActivity.this);
                    }
                },
                new View.OnClickListener() {
                    public void onClick(View v) {
                        int st = com.copfire.flint.a11y.A11yState.of(SettingsActivity.this);
                        if (st == com.copfire.flint.a11y.A11yState.NOT_LISTED) {
                            // 服务未被系统列出：无障碍页里根本未有这个开关，先去解除受限设置
                            A11yGuide.showDialog(SettingsActivity.this, false);
                            return;
                        }
                        if (!A11yGuide.openSettings(SettingsActivity.this)) {
                            toast(Tr.s("无法打开系统设置，请手动进入 设置 → 无障碍"));
                        }
                    }
                }, true));
        a11yHintHost = new LinearLayout(this);
        a11yHintHost.setOrientation(LinearLayout.VERTICAL);
        a11yCard.addView(a11yHintHost);
        body.addView(a11yCard);

        // ---- 悬浮窗 ----
        body.addView(sectionLabel(Tr.s("悬浮窗")));
        LinearLayout floatCard = card();
        final boolean can = FloatService.canOverlay(this);
        floatCard.addView(hintRow(can
                ? Tr.s("已获得「显示在其他应用上层」权限。")
                : Tr.s("需要先在系统设置里允许「显示在其他应用上层」，否则气泡不会出现。")));

        floatCard.addView(divider());
        LinearLayout floatRow = new LinearLayout(this);
        floatRow.setOrientation(LinearLayout.HORIZONTAL);
        floatRow.setGravity(Gravity.CENTER_VERTICAL);
        floatRow.setPadding(dp(16), dp(12), dp(16), dp(12));

        LinearLayout floatCol = new LinearLayout(this);
        floatCol.setOrientation(LinearLayout.VERTICAL);
        TextView floatTitle = new TextView(this);
        floatTitle.setText(Tr.s("显示悬浮窗"));
        floatTitle.setTextSize(15);
        floatTitle.setTextColor(Theme.text());
        floatCol.addView(floatTitle);
        TextView floatSub = new TextView(this);
        floatSub.setText(Tr.s("任务运行时显示一个贴边胶囊：在干什么、多久、可暂停"));
        floatSub.setTextSize(12);
        floatSub.setTextColor(Theme.caption());
        floatSub.setPadding(0, dp(3), 0, 0);
        floatCol.addView(floatSub);
        floatRow.addView(floatCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        floatToggle = new Toggle(this);
        floatToggle.setChecked(sp.getBoolean(C.KEY_FLOAT, false) && can);
        floatToggle.setOnChangeListener(new Toggle.OnChange() {
            public void onChanged(boolean on) {
                if (on) {
                    if (!FloatService.canOverlay(SettingsActivity.this)) {
                        sp.edit().putBoolean(C.KEY_FLOAT_PENDING, true).apply();
                        floatToggle.setChecked(false);
                        openOverlayPermission();
                        return;
                    }
                    sp.edit().putBoolean(C.KEY_FLOAT, true).apply();
                    FloatService.start(SettingsActivity.this);
                } else {
                    sp.edit().putBoolean(C.KEY_FLOAT, false).apply();
                    if (sp.getBoolean(C.KEY_KEEPALIVE, false)) {
                        FloatService.start(SettingsActivity.this, false);
                    } else {
                        FloatService.stop(SettingsActivity.this);
                    }
                }
            }
        });
        floatRow.addView(floatToggle);
        floatCard.addView(floatRow);

        floatCard.addView(divider());
        floatCard.addView(switchRow(Tr.s("后台常驻"), Tr.s("挂一条常驻通知吊住进程，避免系统把无障碍服务一起回收"),
                sp.getBoolean(C.KEY_KEEPALIVE, false),
                new CompoundCallback() {
                    public void onChanged(boolean on) {
                        sp.edit().putBoolean(C.KEY_KEEPALIVE, on).apply();
                        if (on) {
                            FloatService.start(SettingsActivity.this, sp.getBoolean(C.KEY_FLOAT, false));
                        } else if (!sp.getBoolean(C.KEY_FLOAT, false)) {
                            FloatService.stop(SettingsActivity.this);
                        }
                    }
                }));

        floatCard.addView(divider());
        floatCard.addView(actionRow(Tr.s("授予悬浮窗权限"), new View.OnClickListener() {
            public void onClick(View v) { openOverlayPermission(); }
        }));
        body.addView(floatCard);

        // ---- 上下文记忆 ----
        body.addView(sectionLabel(Tr.s("上下文记忆")));
        LinearLayout memCard = card();
        memCard.addView(switchRow(Tr.s("自动压缩上下文"), Tr.s("接近上限时把较早的对话压成摘要，避免请求被拒"),
                sp.getBoolean(C.KEY_AUTO_COMPACT, true),
                new CompoundCallback() {
                    public void onChanged(boolean on) {
                        sp.edit().putBoolean(C.KEY_AUTO_COMPACT, on).apply();
                    }
                }));
        memCard.addView(divider());
        memCard.addView(row(Tr.s("当前会话"), "__ctx",
                new Fmt() {
                    public String get() {
                        try {
                            com.copfire.flint.kernel.SessionStore st = new com.copfire.flint.kernel.SessionStore(SettingsActivity.this);
                            org.json.JSONArray hist = st.loadCurrentHistory();
                            int n = hist.length();
                            int tok = com.copfire.flint.llm.HistoryCompactor.estimate(hist);
                            return n + Tr.s(" 条消息 · 约 ") + tok + " token";
                        } catch (Throwable t) {
                            return "—";
                        }
                    }
                },
                new View.OnClickListener() {
                    public void onClick(View v) { toast(Tr.s("这是当前会话的上下文占用估算")); }
                }, true));
        memCard.addView(divider());
        memCard.addView(actionRow(Tr.s("立即压缩当前会话"), new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    com.copfire.flint.kernel.SessionStore st =
                            new com.copfire.flint.kernel.SessionStore(SettingsActivity.this);
                    org.json.JSONArray hist = st.loadCurrentHistory();
                    com.copfire.flint.llm.HistoryCompactor.Report rep =
                            com.copfire.flint.llm.HistoryCompactor.fit(hist, 1, 14000);
                    st.saveHistory(st.currentId(), hist);
                    toast(rep.changed
                            ? Tr.s("已压缩：") + rep.tokensBefore + " → " + rep.tokensAfter + " token"
                            : Tr.s("当前不需要压缩"));
                } catch (Throwable t) {
                    toast(Tr.s("压缩失败：") + t.getMessage());
                }
            }
        }));
        body.addView(memCard);
            // ---- 联网搜索 ----
        body.addView(sectionLabel(Tr.s("联网搜索")));
        LinearLayout webCard = card();
        webCard.addView(switchRow(Tr.s("联网搜索"), Tr.s("开启后模型可用本地 web__search / web__fetch 查资料"),
                sp.getBoolean("web_search", false),
                new CompoundCallback() {
                    public void onChanged(boolean checked) {
                        sp.edit().putBoolean("web_search", checked).apply();
                    }
                }));
        body.addView(webCard);
        body.addView(hintRow(Tr.s("开启时，工具表里会带上本地 web__search（搜索）与 web__fetch（读网页）；")
                + Tr.s("关闭时这两个工具不声明，模型不能联网。终端、文件、屏幕等本地工具不受影响。")));

}

    // ------------------------------------------------------------ 插件

    private void pagePlugins(LinearLayout body) {
        // ---- 插件 ----
        body.addView(sectionLabel(Tr.s("插件")));
        LinearLayout pluginCard = card();
        pluginCard.addView(hintRow(Tr.s("把 plugin.json 放进下面这个目录，工具就会出现在对话里。")
                + Tr.s("一个插件一个文件夹，或者直接放单个 .json 文件都可以。")));
        pluginCard.addView(divider());
        pluginCard.addView(actionRow(Tr.s("打开插件市场"), new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    startActivity(new Intent(SettingsActivity.this, MarketActivity.class));
                } catch (Exception e) {
                    toast(Tr.s("无法打开插件市场"));
                }
            }
        }));
        pluginCard.addView(divider());
        pluginCard.addView(actionRow(Tr.s("插件目录 · 点击复制路径"), new View.OnClickListener() {
            public void onClick(View v) {
                String p = pluginMgr().store().primaryPath();
                android.content.ClipboardManager cm =
                        (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("path", p));
                toast(Tr.s("已复制：") + p);
            }
        }));
        pluginCard.addView(divider());
        pluginCard.addView(actionRow(Tr.s("重新扫描插件"), new View.OnClickListener() {
            public void onClick(View v) { rescanPlugins(); }
        }));
        pluginCard.addView(divider());
        pluginCard.addView(actionRow(Tr.s("查看插件格式示例"), new View.OnClickListener() {
            public void onClick(View v) { showPluginSample(); }
        }));
        pluginHost = new LinearLayout(this);
        pluginHost.setOrientation(LinearLayout.VERTICAL);
        pluginCard.addView(pluginHost);
        body.addView(pluginCard);
        pluginSection.rebuild(false);
    }

    // ------------------------------------------------------------ 外观

    private void pageAppearance(LinearLayout body) {
        // ---- 外观 ----
        body.addView(sectionLabel(Tr.s("外观")));
        LinearLayout uiCard = card();
        uiCard.addView(segmentRow(Tr.s("主题"),
                new HintFn() {
                    public String get() { return Tr.s("跟随系统时随系统深色模式自动切换"); }
                },
                new ValueIO() {
                    public String get() { return Theme.mode(SettingsActivity.this); }
                    public void set(String k) {
                        Theme.setMode(SettingsActivity.this, k);
                        // 主题要重绘所有颜色：等这次点击画完再整体淡入淡出重建
                        SettingsActivity.this.findViewById(android.R.id.content)
                                .post(new Runnable() {
                                    public void run() { applyThemeReveal(); }
                                });
                    }
                },
                new String[]{Theme.MODE_SYSTEM, Theme.MODE_LIGHT, Theme.MODE_DARK},
                new String[]{Tr.s("跟随系统"), Tr.s("浅色"), Tr.s("深色")}, null));

        // 字体大小：独立页面（实时预览 + 拖动滑块）
        uiCard.addView(divider());
        uiCard.addView(actionRow(Tr.s("字体大小"), new View.OnClickListener() {
            public void onClick(View v) { gotoPage(23); }
        }));

        body.addView(uiCard);
    }

    private void checkUpdate() {
        if (checking) return;
        checking = true;
        setUpdateStatus(Tr.s("正在检查…"));
        Updater.checkAsync(this, new Updater.Callback() {
            public void onResult(Updater.Release r, String error) {
                checking = false;
                setUpdateStatus(error != null ? (Tr.s("检查失败：") + error)
                        : (r == null ? Tr.s("已是最新版本") : Tr.s("有新版本：") + r.version));
                if (error != null) {
                    toast(error);
                } else if (r != null) {
                    showUpdate(r);
                } else {
                    toast(Tr.s("已是最新版本"));
                }
            }
        });
    }

    /** 更新提示统一走公共卡片。 */
    private void showUpdate(final Updater.Release r) {
        UpdateSheet.show(this, r);
    }

    private void open(String url) {
        if (url == null || url.length() == 0) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)));
        } catch (Exception e) {
            toast(Tr.s("未有可用的浏览器"));
        }
    }

    // ------------------------------------------------------------ 关于

    /** 显示运行日志：最近 300 行，可复制、可清空。 */
    private void showRunLog() {
        String log = com.copfire.flint.kernel.AppLog.tail(this, 300);
        if (log.trim().length() == 0) log = Tr.s("（暂无运行日志）");
        android.widget.TextView tv = new android.widget.TextView(this);
        tv.setText(log);
        tv.setTextSize(11);
        tv.setTextColor(Theme.text2());
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(14), dp(12), dp(14), dp(12));

        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(tv);

        new AppDialog.Builder(this)
                .setTitle(Tr.s("运行日志"))
                .setView(sv)
                .setPositiveButton(Tr.s("清空"), new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        com.copfire.flint.kernel.AppLog.clear(SettingsActivity.this);
                        toast(Tr.s("已清空运行日志"));
                    }
                })
                .setNegativeButton(Tr.s("关闭"), null)
                .show();
    }

    // ------------------------------------------------------------ 日志页

    private static final int REQ_LOG_EXPORT = 1006;
    private String pendingLogText = "";

    /** 把日志导出成一个文本文件。 */
    private void exportLog(String content, String prefix) {
        pendingLogText = content == null ? "" : content;
        String name = prefix + "-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmm",
                java.util.Locale.US).format(new java.util.Date()) + ".txt";
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(android.content.Intent.CATEGORY_OPENABLE);
        i.setType("text/plain");
        i.putExtra(android.content.Intent.EXTRA_TITLE, name);
        try {
            startActivityForResult(i, REQ_LOG_EXPORT);
        } catch (Throwable t) {
            toast(Tr.s("未有可用的文件保存位置"));
        }
    }

    private String logViewPath;

    /** 运行日志：顶部总开关 + 按文件列表，点击查看文件内容。 */
    private void pageRunLog(LinearLayout body) {
        body.addView(sectionLabel(Tr.s("运行日志")));
        LinearLayout top = card();
        top.addView(switchRow(Tr.s("记录日志"), Tr.s("关闭后不再写入新的日志"),
                com.copfire.flint.kernel.AppLog.isEnabled(this), new CompoundCallback() {
                    public void onChanged(boolean on) {
                        com.copfire.flint.kernel.AppLog.setEnabled(SettingsActivity.this, on);
                        fillBody();
                    }
                }));
        body.addView(top);
        body.addView(hintRow(Tr.s("每天一个日志，版本更新后会自动换新文件。")));

        // 操作放在日志文件列表上方
        LinearLayout ops = card();
        ops.addView(actionRow(Tr.s("导出日志"), new View.OnClickListener() {
            public void onClick(View v) {
                exportLog(com.copfire.flint.kernel.AppLog.read(SettingsActivity.this), "dshandroid-run-log");
            }
        }));
        ops.addView(divider());
        ops.addView(actionRow(Tr.s("清空日志"), Theme.danger(), new View.OnClickListener() {
            public void onClick(View v) {
                com.copfire.flint.kernel.AppLog.clear(SettingsActivity.this);
                toast(Tr.s("已清空运行日志"));
                fillBody();
            }
        }));
        body.addView(ops);
        View gap = new View(this);
        body.addView(gap, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(12)));

        java.util.List<File> files = com.copfire.flint.kernel.AppLog.listFiles(this);
        LinearLayout list = card();
        if (files.isEmpty()) {
            list.addView(hintRow(Tr.s("（暂无运行日志）")));
        } else {
            for (int i = 0; i < files.size(); i++) {
                if (i > 0) list.addView(divider());
                list.addView(logRow(files.get(i)));
            }
        }
        body.addView(list);
        body.addView(hintRow(Tr.s("长按日志可删除或导出。")));
    }

    /** 日志文件行：文件名（最多两行）+ 大小 + ›。 */
    private View logRow(final File f) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(14), dp(16), dp(14));
        TextView name = new TextView(this);
        name.setText(f.getName());
        name.setTextSize(15f);
        name.setTextColor(Theme.text());
        name.setMaxLines(2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView sz = new TextView(this);
        sz.setText(fmtSize(f.length()));
        sz.setTextSize(13.5f);
        sz.setTextColor(Theme.text2());
        sz.setPadding(dp(10), 0, 0, 0);
        row.addView(sz);
        TextView arrow = new TextView(this);
        arrow.setText("›");
        arrow.setTextSize(20);
        arrow.setTextColor(Theme.text3());
        arrow.setPadding(dp(8), 0, 0, 0);
        row.addView(arrow);
        row.setBackground(pressable());
        row.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                logViewPath = f.getAbsolutePath();
                gotoPage(34);
            }
        });
        row.setOnLongClickListener(new View.OnLongClickListener() {
            public boolean onLongClick(View v) {
                final String[] items = {Tr.s("导出"), Tr.s("删除")};
                new android.app.AlertDialog.Builder(SettingsActivity.this)
                        .setTitle(f.getName())
                        .setItems(items, new android.content.DialogInterface.OnClickListener() {
                            public void onClick(android.content.DialogInterface d, int which) {
                                if (which == 0) {
                                    exportLog(com.copfire.flint.kernel.AppLog.readFile(f), f.getName());
                                } else {
                                    confirmDeleteLog(f);
                                }
                            }
                        }).show();
                return true;
            }
        });
        return row;
    }

    /** 确认删除单个日志文件。 */
    private void confirmDeleteLog(final File f) {
        new AppDialog.Builder(this)
                .setTitle(Tr.s("删除"))
                .setMessage(f.getName())
                .setNegativeButton(Tr.s("取消"), null)
                .setPositiveButton(Tr.s("删除"), new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        com.copfire.flint.kernel.AppLog.deleteFile(SettingsActivity.this, f);
                        toast(Tr.s("已删除"));
                        gotoPage(18);
                    }
                }).show();
    }

    /** 单个日志文件内容页。 */
    private void pageLogFile(LinearLayout body) {
        File f = logViewPath == null ? null : new File(logViewPath);
        if (f == null || !f.exists()) {
            body.addView(hintRow(Tr.s("（暂无运行日志）")));
            return;
        }
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.END);
        bar.setPadding(dp(16), dp(4), dp(12), dp(0));
        TextView exp = new TextView(this);
        exp.setText(Tr.s("导出"));
        exp.setTextSize(14f);
        exp.setTextColor(Theme.primary());
        exp.setPadding(dp(10), dp(8), dp(10), dp(8));
        exp.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                exportLog(com.copfire.flint.kernel.AppLog.readFile(f), f.getName());
            }
        });
        bar.addView(exp);
        TextView del = new TextView(this);
        del.setText(Tr.s("删除"));
        del.setTextSize(14f);
        del.setTextColor(0xFFE5484D);
        del.setPadding(dp(10), dp(8), dp(10), dp(8));
        del.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { confirmDeleteLog(f); }
        });
        bar.addView(del);
        body.addView(bar);
        body.addView(hintRow(f.getName() + " · " + fmtSize(f.length())));
        String log = com.copfire.flint.kernel.AppLog.readFile(f);
        LinearLayout card = card();
        TextView tv = new TextView(this);
        tv.setText(log.trim().length() == 0 ? Tr.s("（暂无运行日志）") : log);
        tv.setTextSize(11);
        tv.setTextColor(Theme.text2());
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(14), dp(12), dp(14), dp(12));
        card.addView(tv);
        body.addView(card);
    }

    /** QQ 连接日志（独立页面）。 */
    /** 编辑 QQ 机器人专属提示词。 */
    private void editQqPrompt() {
        final EditText et = new EditText(this);
        et.setText(com.copfire.flint.kernel.QqConfig.systemPrompt(this));
        et.setTextSize(13);
        et.setTextColor(Theme.text());
        et.setHintTextColor(Theme.caption());
        et.setHint(Tr.s("例如：回答尽量简短，遇到不确定的先承认未知"));
        et.setMinLines(5);
        et.setGravity(Gravity.TOP | Gravity.START);
        et.setBackground(Theme.round(Theme.surface2(), Theme.R_SM, this));
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        new AppDialog.Builder(this)
                .setTitle(Tr.s("QQ 机器人提示词"))
                .setView(et)
                .setPositiveButton(Tr.s("保存"), new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        com.copfire.flint.kernel.QqConfig.setSystemPrompt(SettingsActivity.this,
                                et.getText() == null ? "" : et.getText().toString());
                        toast(Tr.s("已保存"));
                        fillBody();
                    }
                })
                .setNegativeButton(Tr.s("取消"), null)
                .show();
    }

    private void pageQqLog(LinearLayout body) {
        java.util.List<String> logs = com.copfire.flint.kernel.QqConfig.logs(this);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < logs.size(); i++) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(logs.get(i));
        }
        body.addView(sectionLabel(Tr.s("QQ 连接日志")));
        LinearLayout card = card();
        card.addView(actionRow(Tr.s("导出日志"), new View.OnClickListener() {
            public void onClick(View v) {
                StringBuilder b = new StringBuilder();
                java.util.List<String> l = com.copfire.flint.kernel.QqConfig.logs(SettingsActivity.this);
                for (int i = 0; i < l.size(); i++) {
                    if (b.length() > 0) b.append('\n');
                    b.append(l.get(i));
                }
                exportLog(b.toString(), "dshandroid-qq-log");
            }
        }));
        card.addView(divider());
        card.addView(actionRow(Tr.s("清空日志"), Theme.danger(), new View.OnClickListener() {
            public void onClick(View v) {
                com.copfire.flint.kernel.QqConfig.clearLogs(SettingsActivity.this);
                toast(Tr.s("已清空 QQ 连接日志"));
                fillBody();
            }
        }));
        body.addView(card);

        TextView tv = new TextView(this);
        tv.setText(sb.length() == 0 ? Tr.s("（暂无连接日志）") : sb.toString());
        tv.setTextSize(11);
        tv.setTextColor(Theme.text2());
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(14), dp(12), dp(14), dp(12));
        body.addView(tv);
    }

    private void doLogExport(final android.net.Uri uri) {
        new Thread(new Runnable() {
            public void run() {
                String err = null;
                try {
                    java.io.OutputStream os = getContentResolver().openOutputStream(uri);
                    if (os == null) throw new Exception(Tr.s("无法写入"));
                    os.write(pendingLogText.getBytes("UTF-8"));
                    os.flush();
                    os.close();
                } catch (Throwable e) { err = e.getMessage(); }
                final String e2 = err;
                runOnUiThread(new Runnable() {
                    public void run() {
                        toast(e2 != null ? Tr.s("导出失败：") + e2 : Tr.s("已导出日志"));
                    }
                });
            }
        }, "log-export").start();
    }

    // ------------------------------------------------------------ 添加 AI 服务商

    /** id, 名称, 说明, 默认地址, 自动追加 /v1, 图标色, 图标字符, 短名 */
    private static final String[][] AI_PROVIDERS = {
            {"deepseek", "DeepSeek",
                    Tr.s("DeepSeek 官方 API（deepseek-chat / deepseek-flash）"),
                    "https://api.deepseek.com", "1", "#4D6BFE", "D", "DeepSeek"},
            {"openai", "OpenAI / Compatible API",
                    Tr.s("支持 Codex、DeepSeek、Moonshot、Groq 等兼容厂商"),
                    "https://api.openai.com", "1", "#0EA5E9", "O", "OpenAI"},
            {"anthropic", "Anthropic / Compatible API",
                    Tr.s("支持 Claude 及兼容 Anthropic 协议的服务商"),
                    "https://api.anthropic.com", "1", "#D97757", "A", "Anthropic"},
            {"gemini", "Google Gemini",
                    Tr.s("支持 Gemini 系列及 Google AI Studio"),
                    "https://generativelanguage.googleapis.com/v1beta/openai", "0", "#4E8DF5", "G", "Gemini"},
            {"xai", "xAI (Grok)",
                    Tr.s("支持 Grok 系列模型"),
                    "https://api.x.ai", "1", "#111827", "x", "Grok"},
            {"kimi", "Kimi（Moonshot）",
                    Tr.s("支持 Kimi K2 等 moonshot 系列模型"),
                    "https://api.moonshot.cn", "1", "#5B5BD6", "K", "Kimi"},
            {"openrouter", "OpenRouter",
                    Tr.s("聚合 GPT、Claude、Gemini、Llama 等主流模型"),
                    "https://openrouter.ai/api", "1", "#22C55E", "R", "OpenRouter"},
    };


    private String addProvShort = "OpenAI";
    private String addProvHost = "https://api.openai.com";
    private boolean addProvAutoV1 = true;
    private String addProvFormat = "chat";
    /** >=0 表示正在编辑已有配置，-1 表示新增。 */
    private int editIdx = -1;

    /** 编辑已有配置：打开与「添加 AI 服务商」相同的整页配置页。 */
    private void openConfigPage(int idx) {
        com.copfire.flint.kernel.SessionStore store =
                new com.copfire.flint.kernel.SessionStore(SettingsActivity.this);
        com.copfire.flint.kernel.Profiles profiles = store.profiles();
        com.copfire.flint.kernel.Profiles.Profile p = profiles.get(idx);
        String host = p.baseUrl == null ? "" : p.baseUrl;
        while (host.endsWith("/")) host = host.substring(0, host.length() - 1);
        boolean v1 = host.endsWith("/v1");
        if (v1) host = host.substring(0, host.length() - 3);
        addProvShort = p.name == null ? "" : p.name;
        addProvHost = host;
        addProvAutoV1 = v1;
        addProvFormat = "responses".equals(p.format) ? "responses" : "chat";
        editIdx = idx;
        gotoPage(22);
    }

    /** 圆角方块里的单字母图标。 */
    private TextView glyphBox(String glyph, String colorHex) {
        TextView tv = new TextView(this);
        tv.setText(glyph);
        tv.setTextSize(15);
        tv.setTextColor(0xFFFFFFFF);
        tv.setGravity(Gravity.CENTER);
        int color = 0xFF0EA5E9;
        try {
            color = (int) (Long.parseLong(colorHex.replace("#", ""), 16) | 0xFF000000L);
        } catch (Throwable ignored) {}
        tv.setBackground(Theme.round(color, Theme.R_MD, this));
        tv.setLayoutParams(new LinearLayout.LayoutParams(dp(38), dp(38)));
        return tv;
    }

    /** 服务商行：图标 + 标题 + 说明 + ›。 */
    private View providerRow(String title, String sub, String glyph, String color,
                             View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(12), dp(12), dp(12));
        row.setBackground(pressable());
        row.setOnClickListener(click);

        row.addView(glyphBox(glyph, color));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(15);
        t.setTextColor(Theme.text());
        col.addView(t);
        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextSize(12);
        s.setTextColor(Theme.caption());
        s.setPadding(0, dp(3), 0, 0);
        col.addView(s);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(12);
        row.addView(col, lp);

        TextView chev = new TextView(this);
        chev.setText("›");
        chev.setTextSize(20);
        chev.setTextColor(Theme.caption());
        row.addView(chev);
        return row;
    }

    /** 第 20 页：添加 AI 服务商（选服务商）。 */
    private void pageAddProvider(LinearLayout body) {
        body.addView(sectionLabel(Tr.s("选择 AI 服务商")));
        LinearLayout c = card();
        for (int i = 0; i < AI_PROVIDERS.length; i++) {
            final String[] p = AI_PROVIDERS[i];
            c.addView(providerRow(p[1], p[2], p[6], p[5], new View.OnClickListener() {
                public void onClick(View v) {
                    addProvShort = p[7];
                    addProvHost = p[3];
                    addProvAutoV1 = "1".equals(p[4]);
                    addProvFormat = "chat";
                    editIdx = -1;
                    gotoPage(21);
                }
            }));
            if (i < AI_PROVIDERS.length - 1) c.addView(divider());
        }
        body.addView(c);
        body.addView(hintRow(Tr.s("你可以添加同一服务商的多个实例（例如工作和个人账户）。")
                + Tr.s("OpenAI 和 Anthropic 也支持兼容的第三方端点——选择匹配的协议后再设置自定义 API Base URL。")));

        LinearLayout c2 = card();
        c2.addView(providerRow(Tr.s("新增配置"), Tr.s("手动填写名称、地址与 API Key，设置与其他服务商相同"),
                "＋", "#64748B", new View.OnClickListener() {
                    public void onClick(View v) {
                        addProvShort = Tr.s("自定义");
                        addProvHost = "";
                        addProvAutoV1 = true;
                        addProvFormat = "chat";
                        editIdx = -1;
                        gotoPage(22);
                    }
                }));
        body.addView(c2);
    }

    /** 第 21 页：选择身份验证方式（API Key / OAuth）。 */
    private void pageAuthMethod(LinearLayout body) {
        body.addView(sectionLabel(Tr.s("选择身份验证方式")));
        LinearLayout c = card();
        c.addView(providerRow("API Key",
                Tr.s("支持 OpenAI 官方 API 与兼容的第三方端点"),
                "⚿", "#64748B", new View.OnClickListener() {
                    public void onClick(View v) { gotoPage(22); }
                }));
        c.addView(divider());
        c.addView(providerRow("OAuth", Tr.s("使用 ") + addProvShort + Tr.s(" 账号登录"),
                "◉", "#64748B", new View.OnClickListener() {
                    public void onClick(View v) {
                        toast(Tr.s("OAuth 登录暂未接入，请先用 API Key"));
                    }
                }));
        body.addView(c);
        body.addView(hintRow(Tr.s("选择与你账户匹配的身份验证方式。OAuth 通过服务商的网页流程登录；")
                + Tr.s("API Key 使用账户面板里的密钥。")));
    }

    /** 第 22 页：配置服务商（标识 / 凭证 / 端点 / API FORMAT）。 */
    private void pageProviderConfig(LinearLayout body) {
        // ---- 标识 ----
        body.addView(sectionLabel(Tr.s("标识")));
        LinearLayout c1 = card();
        c1.addView(fieldLabel(Tr.s("标签")));
        final EditText etTag = fieldInput(addProvShort, false, Tr.s("例如 OpenAI"));
        c1.addView(etTag);
        c1.addView(divider());
        c1.addView(hintRow(Tr.s("标签会显示在服务商列表和模型选择器里。")));
        body.addView(c1);

        // ---- 凭证 ----
        body.addView(sectionLabel(Tr.s("凭证")));
        LinearLayout c2 = card();
        c2.addView(fieldLabel("API Key"));
        LinearLayout keyRow = new LinearLayout(this);
        keyRow.setOrientation(LinearLayout.HORIZONTAL);
        keyRow.setGravity(Gravity.CENTER_VERTICAL);
        keyRow.setPadding(dp(14), dp(4), dp(10), dp(6));

        final com.copfire.flint.kernel.SessionStore st =
                new com.copfire.flint.kernel.SessionStore(SettingsActivity.this);
        final com.copfire.flint.kernel.Profiles.Profile pfOld =
                editIdx >= 0 ? st.profiles().get(editIdx) : null;

        final EditText etKey = new EditText(this);
        if (pfOld != null && pfOld.apiKey != null && pfOld.apiKey.length() > 0) {
            etKey.setText(pfOld.apiKey);
        }
        etKey.setHint("sk-...");
        etKey.setTextSize(14);
        etKey.setSingleLine(true);
        etKey.setTextColor(Theme.text());
        etKey.setHintTextColor(Theme.caption());
        etKey.setBackground(Theme.round(Theme.surface2(), Theme.R_LG, this));
        etKey.setPadding(dp(12), dp(11), dp(12), dp(11));
        etKey.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        keyRow.addView(etKey, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final EyeIcon eye = new EyeIcon(this);
        eye.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                boolean show = !eye.isOpen();
                eye.setOpen(show);
                etKey.setInputType(InputType.TYPE_CLASS_TEXT
                        | (show ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                                : InputType.TYPE_TEXT_VARIATION_PASSWORD));
                etKey.setSelection(etKey.getText().length());
            }
        });
        keyRow.addView(eye, new LinearLayout.LayoutParams(dp(34), dp(34)));
        c2.addView(keyRow);
        c2.addView(divider());
        c2.addView(hintRow(Tr.s("密钥只保存在本机的配置档案里。")));
        body.addView(c2);

        // ---- 端点 ----
        body.addView(sectionLabel(Tr.s("端点")));
        LinearLayout c3 = card();
        c3.addView(fieldLabel(Tr.s("自定义 API 地址（可选）")));
        final EditText etHost = fieldInput(addProvHost, false, "https://api.example.com");
        c3.addView(etHost);
        c3.addView(divider());

        LinearLayout v1row = new LinearLayout(this);
        v1row.setOrientation(LinearLayout.HORIZONTAL);
        v1row.setGravity(Gravity.CENTER_VERTICAL);
        v1row.setPadding(dp(16), dp(12), dp(14), dp(12));
        LinearLayout v1col = new LinearLayout(this);
        v1col.setOrientation(LinearLayout.VERTICAL);
        TextView v1t = new TextView(this);
        v1t.setText(Tr.s("自动追加 \"/v1\""));
        v1t.setTextSize(15);
        v1t.setTextColor(Theme.text());
        v1col.addView(v1t);
        TextView v1s = new TextView(this);
        v1s.setText(Tr.s("\"/v1\" 会自动追加 —— 只填主机部分即可。"));
        v1s.setTextSize(12);
        v1s.setTextColor(Theme.caption());
        v1s.setPadding(0, dp(3), 0, 0);
        v1col.addView(v1s);
        v1row.addView(v1col, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final Toggle v1sw = new Toggle(this);
        v1sw.setChecked(addProvAutoV1);
        v1row.addView(v1sw);
        c3.addView(v1row);
        c3.addView(divider());
        c3.addView(hintRow(Tr.s("留空使用默认端点。\"/v1\" 会自动追加 —— 只填主机部分。")));
        body.addView(c3);

        // ---- API FORMAT ----
        body.addView(sectionLabel(Tr.s("接口格式")));
        LinearLayout c4 = card();
        c4.addView(fieldLabel(Tr.s("接口格式")));
        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setPadding(dp(14), dp(6), dp(14), dp(10));

        final boolean isResp = "responses".equals(addProvFormat);
        TextView seg1 = new TextView(this);
        seg1.setText(isResp ? "Chat Completions" : "✓ Chat Completions");
        seg1.setTextSize(13);
        seg1.setTextColor(isResp ? Theme.caption() : Theme.link());
        if (!isResp) seg1.setBackground(Theme.round(Theme.primarySoft(), Theme.R_MD, this));
        seg1.setPadding(dp(12), dp(8), dp(12), dp(8));
        seg1.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (!"chat".equals(addProvFormat)) { addProvFormat = "chat"; fillBody(); }
            }
        });
        seg.addView(seg1);

        TextView seg2 = new TextView(this);
        seg2.setText(isResp ? "✓ Responses API" : "Responses API");
        seg2.setTextSize(13);
        seg2.setTextColor(isResp ? Theme.link() : Theme.caption());
        if (isResp) seg2.setBackground(Theme.round(Theme.primarySoft(), Theme.R_MD, this));
        seg2.setPadding(dp(12), dp(8), dp(12), dp(8));
        seg2.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (!"responses".equals(addProvFormat)) { addProvFormat = "responses"; fillBody(); }
            }
        });
        seg.addView(seg2);
        c4.addView(seg);
        c4.addView(divider());
        c4.addView(hintRow(isResp
                ? Tr.s("POST /responses 格式：input / instructions / 流式事件按 OpenAI Responses API 解析。")
                : Tr.s("标准的 /v1/chat/completions 格式，兼容大多数 OpenAI 兼容服务。")));
        body.addView(c4);

        // ---- 添加按钮 ----
        TextView add = new TextView(this);
        add.setText(editIdx >= 0 ? Tr.s("保存修改") : Tr.s("添加 AI 服务商"));
        add.setTextSize(15);
        add.setGravity(Gravity.CENTER);
        add.setPadding(dp(16), dp(15), dp(16), dp(15));
        add.setTextColor(Theme.onPrimary());
        add.setBackground(Theme.round(Theme.primary(), Theme.R_XL, this));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.setMargins(0, dp(16), 0, dp(8));
        add.setLayoutParams(blp);
        add.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                String tag = etTag.getText().toString().trim();
                if (tag.length() == 0) tag = addProvShort;
                String host = etHost.getText().toString().trim();
                if (host.length() == 0) host = addProvHost;
                while (host.endsWith("/")) host = host.substring(0, host.length() - 1);
                if (v1sw.isChecked() && !host.endsWith("/v1")) host = host + "/v1";
                String key = etKey.getText().toString().trim();
                if (key.length() == 0) { toast(Tr.s("请先填写 API Key")); return; }

                com.copfire.flint.kernel.SessionStore store =
                        new com.copfire.flint.kernel.SessionStore(SettingsActivity.this);
                com.copfire.flint.kernel.Profiles profiles = store.profiles();
                if (profiles.nameTaken(tag, editIdx)) { toast(Tr.s("已有同名配置")); return; }
                if (editIdx >= 0) {
                    com.copfire.flint.kernel.Profiles.Profile old = profiles.get(editIdx);
                    com.copfire.flint.kernel.Profiles.Profile np =
                            new com.copfire.flint.kernel.Profiles.Profile(tag, host, key,
                                    old.model == null ? "" : old.model, old.level);
                    np.format = "responses".equals(addProvFormat) ? "responses" : "chat";
                    profiles.update(editIdx, np);
                    store.saveProfiles(profiles);
                    com.copfire.flint.kernel.AppLog.i(SettingsActivity.this, "配置",
                            Tr.s("修改配置：") + tag + " → " + host + " · " + np.format);
                    toast(Tr.s("已保存：") + tag);
                } else {
                    com.copfire.flint.kernel.Profiles.Profile np =
                            new com.copfire.flint.kernel.Profiles.Profile(tag, host, key, "", "medium");
                    np.format = "responses".equals(addProvFormat) ? "responses" : "chat";
                    profiles.add(np);
                    store.saveProfiles(profiles);
                    com.copfire.flint.kernel.AppLog.i(SettingsActivity.this, "配置",
                            Tr.s("添加 AI 服务商：") + tag + " → " + host + " · " + np.format);
                    toast(Tr.s("已添加服务商：") + tag);
                }
                editIdx = -1;
                gotoPageReset(1);
            }
        });
        body.addView(add);
    }

    /** 第 23 页：字体大小 —— 预览区实时随滑块变化，底部「跟随系统」开关 + 拖动滑块。 */
    /** 存储：各类数据占用概览 + 每个会话占用大小。 */
    private void pageStorage(LinearLayout body) {
        final long alpineBytes = dirSize(com.copfire.flint.tools.ShellEngine.alpineRoot(this));
        final long dbBytes = fileSize(new File(getApplicationInfo().dataDir + "/shared_prefs/dsh_sessions.xml"));
        final com.copfire.flint.kernel.SessionStore store = new com.copfire.flint.kernel.SessionStore(this);
        final java.util.List<SessionMeta> sessions = store.listSessions();
        long totalHist = 0;
        final java.util.HashMap<String, Long> sizes = new java.util.HashMap<String, Long>();
        for (SessionMeta m : sessions) {
            long b = store.historyBytes(m.id);
            sizes.put(m.id, b);
            totalHist += b;
        }

        body.addView(sectionLabel(Tr.s("概览")));
        LinearLayout over = card();
        over.addView(storageRow(0xFF9AA0A6, Tr.s("Shell 容器"), fmtSize(alpineBytes), new View.OnClickListener() {
            public void onClick(View v) { gotoPage(26); }
        }));
        over.addView(divider());
        over.addView(storageRow(0xFF3B82F6, Tr.s("对话数据库"), fmtSize(dbBytes), new View.OnClickListener() {
            public void onClick(View v) { gotoPage(27); }
        }));
        over.addView(divider());
        over.addView(storageRow(0xFF8B5CF6, Tr.s("会话文件"), fmtSize(totalHist), new View.OnClickListener() {
            public void onClick(View v) { gotoPage(28); }
        }));
        long logBytes = 0;
        java.util.List<File> lfs = com.copfire.flint.kernel.AppLog.listFiles(this);
        for (int i = 0; i < lfs.size(); i++) logBytes += lfs.get(i).length();
        over.addView(divider());
        over.addView(storageRow(0xFFFF9F1C, Tr.s("运行日志"), fmtSize(logBytes), new View.OnClickListener() {
            public void onClick(View v) { gotoPage(18); }
        }));
        body.addView(over);

        body.addView(sectionLabel(Tr.s("会话")));
        LinearLayout list = card();
        if (sessions.isEmpty()) {
            list.addView(hintRow(Tr.s("尚未有会话")));
        } else {
            java.util.List<SessionMeta> sorted = new java.util.ArrayList<SessionMeta>(sessions);
            java.util.Collections.sort(sorted, new java.util.Comparator<SessionMeta>() {
                public int compare(SessionMeta a, SessionMeta b) {
                    return a.updatedAt > b.updatedAt ? -1 : (a.updatedAt < b.updatedAt ? 1 : 0);
                }
            });
            for (int i = 0; i < sorted.size(); i++) {
                if (i > 0) list.addView(divider());
                final SessionMeta m = sorted.get(i);
                long b = sizes.containsKey(m.id) ? sizes.get(m.id) : 0;
                String title = (m.title == null || m.title.length() == 0) ? Tr.s("未命名") : m.title;
                list.addView(storageRow(0, title, fmtSize(b), new View.OnClickListener() {
                    public void onClick(View v) { storageSessionId = m.id; gotoPage(29); }
                }));
            }
        }
        body.addView(list);
        body.addView(hintRow(Tr.s("点击任意项查看详情。")));
    }

    /** 存储详情：Shell 容器 / 对话数据库 / 会话文件 / 单个会话。 */
    private void pageStorageDetail(LinearLayout body, int which) {
        com.copfire.flint.kernel.SessionStore store = new com.copfire.flint.kernel.SessionStore(this);
        if (which == 29) {
            // 单个会话详情：显示信息与操作，不自动跳转聊天
            String sid = storageSessionId == null ? "" : storageSessionId;
            SessionMeta target = null;
            for (SessionMeta m : store.listSessions()) if (m.id.equals(sid)) target = m;
            if (target == null) {
                body.addView(hintRow(Tr.s("这个会话已不存在")));
                return;
            }
            final SessionMeta sm = target;
            long bytes = store.historyBytes(sm.id);
            int count = 0;
            try {
                org.json.JSONArray hist = store.loadPath(sm.id);
                for (int i = 0; i < hist.length(); i++) {
                    org.json.JSONObject o = hist.optJSONObject(i);
                    if (o != null && !"system".equals(o.optString("role", ""))) count++;
                }
            } catch (Throwable ignored) {}
            body.addView(sectionLabel(Tr.s("概览")));
            LinearLayout info = card();
            info.addView(storageRow(0, Tr.s("标题"), sm.title == null || sm.title.length() == 0 ? Tr.s("未命名") : sm.title, null));
            info.addView(divider());
            info.addView(storageRow(0, Tr.s("大小"), fmtSize(bytes), null));
            info.addView(divider());
            info.addView(storageRow(0, Tr.s("消息数"), String.valueOf(count), null));
            info.addView(divider());
            info.addView(storageRow(0, Tr.s("更新时间"), fmtTime(sm.updatedAt), null));
            info.addView(divider());
            info.addView(storageRow(0, Tr.s("会话 ID"), sm.id, null));
            body.addView(info);

            body.addView(sectionLabel(Tr.s("操作")));
            LinearLayout ops = card();
            TextView open = new TextView(this);
            open.setText(Tr.s("在聊天中打开"));
            open.setTextSize(14);
            open.setTextColor(Theme.primary());
            open.setPadding(dp(16), dp(14), dp(16), dp(14));
            open.setBackground(pressable());
            open.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { openSessionFromStorage(sm); }
            });
            ops.addView(open);
            ops.addView(divider());
            TextView del = new TextView(this);
            del.setText(Tr.s("删除该会话"));
            del.setTextSize(14);
            del.setTextColor(0xFFE5484D);
            del.setPadding(dp(16), dp(14), dp(16), dp(14));
            del.setBackground(pressable());
            del.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    new AppDialog.Builder(SettingsActivity.this)
                            .setTitle(Tr.s("删除该会话"))
                            .setMessage(Tr.s("删除后无法恢复，其他会话不受影响。"))
                            .setNegativeButton(Tr.s("取消"), null)
                            .setPositiveButton(Tr.s("删除"), new android.content.DialogInterface.OnClickListener() {
                                public void onClick(android.content.DialogInterface d, int w) {
                                    new com.copfire.flint.kernel.SessionStore(SettingsActivity.this).deleteSession(sm.id);
                                    gotoPageReset(25);
                                }
                            }).show();
                }
            });
            ops.addView(del);
            body.addView(ops);
            body.addView(hintRow(Tr.s("删除后无法恢复，其他会话不受影响。")));
            return;
        }
        if (which == 26) {
            File root = com.copfire.flint.tools.ShellEngine.alpineRoot(this);
            body.addView(sectionLabel(Tr.s("概览")));
            LinearLayout info = card();
            info.addView(storageRow(0, Tr.s("大小"), fmtSize(dirSize(root)), null));
            info.addView(divider());
            info.addView(storageRow(0, Tr.s("状态"), com.copfire.flint.tools.ShellEngine.alpineReady(this) ? Tr.s("已安装") : Tr.s("未安装"), null));
            info.addView(divider());
            info.addView(storageRow(0, Tr.s("路径"), root.getAbsolutePath(), null));
            body.addView(info);
            body.addView(sectionLabel(Tr.s("浏览")));
            LinearLayout browse = card();
            browse.addView(storageRow(0, Tr.s("浏览文件"), fmtSize(dirSize(root)), new View.OnClickListener() {
                public void onClick(View v) { showFileList(com.copfire.flint.tools.ShellEngine.alpineRoot(SettingsActivity.this), Tr.s("Shell 容器")); }
            }));
            body.addView(browse);
            body.addView(hintRow(Tr.s("镜像源、重置 Rootfs 等请在 设置 → 终端 里调整。")));
            return;
        }
        if (which == 27) {
            File f = new File(getApplicationInfo().dataDir + "/shared_prefs/dsh_sessions.xml");
            body.addView(sectionLabel(Tr.s("概览")));
            LinearLayout info = card();
            info.addView(storageRow(0, Tr.s("大小"), fmtSize(fileSize(f)), null));
            info.addView(divider());
            info.addView(storageRow(0, Tr.s("会话数"), String.valueOf(store.listSessions().size()), null));
            info.addView(divider());
            info.addView(storageRow(0, Tr.s("路径"), f.getAbsolutePath(), null));
            body.addView(info);
            body.addView(hintRow(Tr.s("会话索引与历史保存的位置（SharedPreferences dsh_sessions）")));
            return;
        }
        // which == 28 会话文件：全部会话占用 + 会话列表
        java.util.List<SessionMeta> sessions = new java.util.ArrayList<SessionMeta>(store.listSessions());
        java.util.Collections.sort(sessions, new java.util.Comparator<SessionMeta>() {
            public int compare(SessionMeta a, SessionMeta b) {
                return a.updatedAt > b.updatedAt ? -1 : (a.updatedAt < b.updatedAt ? 1 : 0);
            }
        });
        long total = 0;
        for (SessionMeta m : sessions) total += store.historyBytes(m.id);
        body.addView(sectionLabel(Tr.s("概览")));
        LinearLayout info = card();
        info.addView(storageRow(0, Tr.s("大小"), fmtSize(total), null));
        info.addView(divider());
        info.addView(storageRow(0, Tr.s("会话数"), String.valueOf(sessions.size()), null));
        body.addView(info);
        body.addView(sectionLabel(Tr.s("会话")));
        LinearLayout list = card();
        if (sessions.isEmpty()) {
            list.addView(hintRow(Tr.s("尚未有会话")));
        } else {
            for (int i = 0; i < sessions.size(); i++) {
                if (i > 0) list.addView(divider());
                final SessionMeta m = sessions.get(i);
                String title = (m.title == null || m.title.length() == 0) ? Tr.s("未命名") : m.title;
                list.addView(storageRow(0, title, fmtSize(store.historyBytes(m.id)), new View.OnClickListener() {
                    public void onClick(View v) {
                        storageSessionId = m.id;
                        gotoPage(29);
                    }
                }));
            }
        }
        body.addView(list);
        body.addView(hintRow(Tr.s("点击会话查看详情与删除，不会自动打开聊天。")));
    }

    private String storageSessionId;

    private static String fmtTime(long ms) {
        if (ms <= 0) return "-";
        return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(new java.util.Date(ms));
    }

    /** 简单的文件浏览弹窗：列出目录一级条目与大小。 */
    private void showFileList(File dir, String title) {
        StringBuilder sb = new StringBuilder();
        File[] arr = dir == null ? null : dir.listFiles();
        if (arr == null || arr.length == 0) {
            sb.append(Tr.s("目录为空"));
        } else {
            java.util.Arrays.sort(arr, new java.util.Comparator<File>() {
                public int compare(File a, File b) { return a.getName().compareToIgnoreCase(b.getName()); }
            });
            for (File f : arr) {
                sb.append(f.isDirectory() ? "📁 " : "📄 ").append(f.getName())
                        .append("    ").append(f.isDirectory() ? fmtSize(dirSize(f)) : fmtSize(f.length())).append('\n');
            }
        }
        showStorageInfo(title, sb.toString());
    }

    /** 概览/会话行：圆点（可选）+ 名称 + 大小 + ›。 */
    private View storageRow(int dotColor, String title, String size, View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(14), dp(16), dp(14));
        if (dotColor != 0) {
            View dot = new View(this);
            GradientDrawable gd = new GradientDrawable();
            gd.setShape(GradientDrawable.OVAL);
            gd.setColor(dotColor);
            dot.setBackground(gd);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(22), dp(22));
            dlp.rightMargin = dp(14);
            row.addView(dot, dlp);
        }
        TextView name = new TextView(this);
        name.setText(title);
        name.setTextSize(15);
        name.setTextColor(Theme.text());
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView sz = new TextView(this);
        sz.setText(size == null ? "" : size);
        sz.setTextSize(13.5f);
        sz.setTextColor(Theme.text2());
        sz.setPadding(dp(10), 0, 0, 0);
        row.addView(sz);
        TextView arrow = new TextView(this);
        arrow.setText(click != null ? "›" : "");
        arrow.setTextSize(20);
        arrow.setTextColor(Theme.text3());
        arrow.setPadding(dp(8), 0, 0, 0);
        row.addView(arrow);
        row.setBackground(pressable());
        if (click != null) row.setOnClickListener(click);
        return row;
    }

    private void showStorageInfo(String title, String msg) {
        new AppDialog.Builder(this)
                .setTitle(title)
                .setMessage(msg)
                .setPositiveButton(Tr.s("确定"), new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {}
                })
                .show();
    }

    private void openSessionFromStorage(SessionMeta m) {
        new com.copfire.flint.kernel.SessionStore(this).setCurrent(m.id);
        startActivity(new android.content.Intent(this, MainActivity.class)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }

    private static String fmtSize(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024L * 1024) return String.format(java.util.Locale.US, "%.2f KB", b / 1024.0);
        if (b < 1024L * 1024 * 1024) return String.format(java.util.Locale.US, "%.2f MB", b / 1048576.0);
        return String.format(java.util.Locale.US, "%.2f GB", b / 1073741824.0);
    }

    private static long fileSize(File f) {
        return f != null && f.exists() ? f.length() : 0;
    }

    private static long dirSize(File d) {
        try {
            if (d == null || !d.exists()) return 0;
            if (d.isFile()) return d.length();
            long sum = 0;
            File[] arr = d.listFiles();
            if (arr != null) for (File f : arr) sum += dirSize(f);
            return sum;
        } catch (Throwable t) {
            return 0;
        }
    }

    private void pageFontSize(LinearLayout body) {
        final String cur = FontScale.keyOf(SettingsActivity.this);
        final boolean followSys = "sys".equals(cur);

        // ---- 预览 ----
        LinearLayout pv = new LinearLayout(this);
        pv.setOrientation(LinearLayout.VERTICAL);
        pv.setPadding(dp(2), dp(4), dp(2), dp(14));

        LinearLayout bubbleRow = new LinearLayout(this);
        bubbleRow.setOrientation(LinearLayout.HORIZONTAL);
        bubbleRow.setGravity(Gravity.END);
        final TextView bubble = new TextView(this);
        bubble.setText(Tr.s("预览文字大小"));
        bubble.setTextColor(Theme.text());
        bubble.setBackground(Theme.round(Theme.surface2(), 18f, this));
        bubble.setPadding(dp(16), dp(12), dp(16), dp(12));
        bubbleRow.addView(bubble);
        pv.addView(bubbleRow);

        final TextView p1 = new TextView(this);
        p1.setText(Tr.s("你可以拖动滑块来调整字体大小。"));
        p1.setTextColor(Theme.text());
        p1.setPadding(0, dp(20), 0, 0);
        pv.addView(p1);

        final TextView p2 = new TextView(this);
        p2.setText(Tr.s("如果在使用过程中存在问题或建议，可到 Copfire工作室 的 GitHub 项目页反馈。"));
        p2.setTextColor(Theme.text());
        p2.setPadding(0, dp(14), 0, 0);
        pv.addView(p2);
        body.addView(pv);

        // ---- 底部面板 ----
        LinearLayout panel = card();

        LinearLayout sysRow = new LinearLayout(this);
        sysRow.setOrientation(LinearLayout.HORIZONTAL);
        sysRow.setGravity(Gravity.CENTER_VERTICAL);
        sysRow.setPadding(dp(16), dp(13), dp(14), dp(13));
        TextView sysT = new TextView(this);
        sysT.setText(Tr.s("跟随系统"));
        sysT.setTextSize(15);
        sysT.setTextColor(Theme.text());
        sysRow.addView(sysT, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final Toggle sysSw = new Toggle(this);
        sysSw.setChecked(followSys);
        sysRow.addView(sysSw);
        panel.addView(sysRow);
        panel.addView(divider());

        // 滑块行：A —— 刻度/滑块 —— A
        LinearLayout sliderRow = new LinearLayout(this);
        sliderRow.setOrientation(LinearLayout.HORIZONTAL);
        sliderRow.setGravity(Gravity.CENTER_VERTICAL);
        sliderRow.setPadding(dp(16), dp(6), dp(16), dp(12));

        TextView aSmall = new TextView(this);
        aSmall.setText("A");
        aSmall.setTextSize(12);
        aSmall.setTextColor(Theme.caption());
        sliderRow.addView(aSmall);

        final android.widget.FrameLayout ff = new android.widget.FrameLayout(this);
        final TextView knobLabel = new TextView(this);
        knobLabel.setTextSize(12);
        knobLabel.setTextColor(Theme.caption());
        knobLabel.setText(FontSlider.labelAt(FontSlider.indexOf(cur)));
        ff.addView(knobLabel);

        final FontSlider fs = new FontSlider(this);
        fs.setIndex(FontSlider.indexOf(cur));
        android.widget.FrameLayout.LayoutParams flp = new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        flp.topMargin = dp(22);
        ff.addView(fs, flp);
        sliderRow.addView(ff, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView aBig = new TextView(this);
        aBig.setText("A");
        aBig.setTextSize(20);
        aBig.setTextColor(Theme.caption());
        sliderRow.addView(aBig);
        panel.addView(sliderRow);
        body.addView(panel);

        // 当前缩放系数：跟随系统时取系统 fontScale
        final float[] curScale = {followSys
                ? android.content.res.Resources.getSystem().getConfiguration().fontScale
                : FontSlider.scaleAt(FontSlider.indexOf(cur))};
        final Runnable applyPreview = new Runnable() {
            public void run() {
                float k = curScale[0];
                bubble.setTextSize(17f * k);
                p1.setTextSize(18f * k);
                p2.setTextSize(18f * k);
            }
        };
        final Runnable placeLabel = new Runnable() {
            public void run() {
                int w = fs.getWidth();
                if (w <= 0) return;
                float inset = 18f * getResources().getDisplayMetrics().density;
                float span = FontSlider.KEYS.length - 1;
                float x = inset + (w - inset * 2) * (fs.index() / span);
                float lx = x - knobLabel.getWidth() / 2f;
                knobLabel.setX(Math.max(0f, Math.min(w - knobLabel.getWidth(), lx)));
            }
        };
        ff.post(placeLabel);
        applyPreview.run();

        sysSw.setOnChangeListener(new Toggle.OnChange() {
            public void onChanged(boolean checked) {
                if (checked) {
                    FontScale.set(SettingsActivity.this, "sys");
                    FontScale.apply(SettingsActivity.this);
                    curScale[0] = android.content.res.Resources.getSystem()
                            .getConfiguration().fontScale;
                } else {
                    String k = FontSlider.keyAt(fs.index());
                    FontScale.set(SettingsActivity.this, k);
                    FontScale.apply(SettingsActivity.this);
                    curScale[0] = FontSlider.scaleAt(fs.index());
                }
                applyPreview.run();
            }
        });

        fs.setOnChangeListener(new FontSlider.OnChange() {
            public void onChanged(int i, String key) {
                if (sysSw.isChecked()) sysSw.setChecked(false);
                FontScale.set(SettingsActivity.this, key);
                FontScale.apply(SettingsActivity.this);
                curScale[0] = FontSlider.scaleAt(i);
                knobLabel.setText(FontSlider.labelAt(i));
                applyPreview.run();
                placeLabel.run();
            }
        });
    }

    /** 从 assets 里读一张图，圆角、铺满宽度。 */
    private void addBanner(LinearLayout body, String asset) {
        try {
            java.io.InputStream in = getAssets().open(asset);
            android.graphics.Bitmap bm = android.graphics.BitmapFactory.decodeStream(in);
            in.close();
            if (bm == null) return;
            android.widget.ImageView iv = new android.widget.ImageView(this);
            iv.setImageBitmap(bm);
            iv.setAdjustViewBounds(true);
            iv.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
            iv.setBackground(Theme.round(Theme.surface(), Theme.R_LG, this));
            iv.setClipToOutline(true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, 0, dp(12));
            iv.setLayoutParams(lp);
            body.addView(iv);
        } catch (Throwable ignored) {}
    }

    private void pageAbout(LinearLayout body) {
        // ---- 宣传画 ----
        addBanner(body, "about_flint.jpg");

        // ---- 版本 ----
        body.addView(sectionLabel(Tr.s("版本")));
        LinearLayout verCard = card();
        verCard.addView(row(Tr.s("当前版本"), null, new Fmt() {
            public String get() { return C.VERSION; }
        }, null, false));
        body.addView(verCard);

        // ---- 更新 ----
        body.addView(sectionLabel(Tr.s("更新")));
        LinearLayout upCard = card();
        updateStatusView = new TextView(this);
        updateStatusView.setTextSize(13);
        updateStatusView.setTextColor(Theme.text());
        updateStatusView.setPadding(dp(16), dp(14), dp(16), dp(14));
        updateStatusView.setText(Updater.lastCheckedText(this));
        upCard.addView(updateStatusView);
        upCard.addView(divider());
        upCard.addView(actionRow(Tr.s("检查更新"), new View.OnClickListener() {
            public void onClick(View v) { checkUpdate(); }
        }));
        upCard.addView(divider());
        upCard.addView(switchRow(Tr.s("自动检查更新"), Tr.s("每次打开应用时查一次，每天最多一次"),
                Updater.autoEnabled(this), new CompoundCallback() {
                    public void onChanged(boolean checked) {
                        Updater.setAutoEnabled(SettingsActivity.this, checked);
                    }
                }));
        upCard.addView(divider());
        upCard.addView(switchRow(Tr.s("接收 Beta 版本"), Tr.s("开启后，测试版本也会提示更新"),
                Updater.betaEnabled(this), new CompoundCallback() {
                    public void onChanged(boolean checked) {
                        Updater.setBetaEnabled(SettingsActivity.this, checked);
                    }
                }));
        upCard.addView(divider());
        final String curSrc = Updater.source(this);
        upCard.addView(actionRow(Tr.s("下载源") + " · " + ("gitee".equals(curSrc) ? "Gitee" : "GitHub"),
                new View.OnClickListener() {
                    public void onClick(View v) {
                        SourceDialog.show(SettingsActivity.this, Tr.s("下载源"), false, new SourceDialog.Pick() {
                            public void onPick(String source) {
                                Updater.setSource(SettingsActivity.this, source);
                                fillBody();
                            }
                        });
                    }
                }));
        body.addView(upCard);

        // ---- 诊断 ----
        body.addView(sectionLabel(Tr.s("诊断")));
        LinearLayout diagCard = card();
        diagCard.addView(actionRow(Tr.s("运行日志"), new View.OnClickListener() {
            public void onClick(View v) { gotoPage(18); }
        }));
        diagCard.addView(divider());
        diagCard.addView(hintRow(Tr.s("排查问题时可导出日志发给开发者。")));
        body.addView(diagCard);

        // ---- 开源 ----
        body.addView(sectionLabel(Tr.s("开源")));
        LinearLayout osCard = card();
        osCard.addView(hintRow(Tr.s("本项目以 PolyForm Noncommercial 1.0.0 协议开放源码（仅限非商业用途），构建脚本随源码一起提供，可以自己跑一遍再签名。")));
        osCard.addView(divider());
        osCard.addView(actionRow(Tr.s("源码仓库"), new View.OnClickListener() {
            public void onClick(View v) { open(com.copfire.flint.kernel.About.REPO); }
        }));
        osCard.addView(divider());
        osCard.addView(actionRow(Tr.s("开源许可"), new View.OnClickListener() {
            public void onClick(View v) { gotoPage(6); }
        }));
        body.addView(osCard);

        // ---- 开发者团队 ----
        body.addView(sectionLabel(Tr.s("开发者团队")));
        addBanner(body, Theme.isDark() ? "about_team_dark.jpg" : "about_team_light.jpg");
        LinearLayout auCard = card();
        auCard.addView(hintRow(Tr.s("Copfire工作室")));
        auCard.addView(divider());
        auCard.addView(hintRow(Tr.s("问题反馈与建议请走仓库 issue，能最快被看到。")));
        auCard.addView(divider());
        auCard.addView(actionRow("GitHub", new View.OnClickListener() {
            public void onClick(View v) { open(com.copfire.flint.kernel.About.GITHUB); }
        }));
        auCard.addView(divider());
        auCard.addView(actionRow(Tr.s("提交 issue"), new View.OnClickListener() {
            public void onClick(View v) { open(com.copfire.flint.kernel.About.ISSUES); }
        }));
        body.addView(auCard);
    }

    // ------------------------------------------------------------ 语言

    private void pageLanguage(LinearLayout body) {
        java.util.List<com.copfire.flint.kernel.Lang.Item> items = com.copfire.flint.kernel.Lang.all();
        String sel = com.copfire.flint.kernel.Lang.selected(this);
        String sys = com.copfire.flint.kernel.Lang.systemTag(this);

        body.addView(sectionLabel(Texts.t(this, "language")));
        LinearLayout c = card();
        c.addView(langRow(null, Texts.t(this, "lang_follow"), systemLabel(sys),
                sel == null || com.copfire.flint.kernel.Lang.SYSTEM.equals(sel)));
        body.addView(c);

        body.addView(sectionLabel(Texts.t(this, "lang_builtin")));
        LinearLayout builtin = card();
        boolean first = true;
        for (int i = 0; i < items.size(); i++) {
            com.copfire.flint.kernel.Lang.Item it = items.get(i);
            if (!com.copfire.flint.kernel.Lang.isBuiltin(it.code)) continue;
            if (!first) builtin.addView(divider());
            first = false;
            builtin.addView(langRow(it.code, it.display(),
                    it.rtl ? Texts.t(this, "lang_rtl") : "", it.code.equals(sel)));
        }
        body.addView(builtin);

        body.addView(sectionLabel(Texts.t(this, "lang_packs")));
        LinearLayout packs = card();
        boolean firstPack = true;
        for (int i = 0; i < items.size(); i++) {
            final com.copfire.flint.kernel.Lang.Item it = items.get(i);
            if (com.copfire.flint.kernel.Lang.isBuiltin(it.code)) continue;
            if (!firstPack) packs.addView(divider());
            firstPack = false;

            boolean installed = com.copfire.flint.kernel.LangPack.installed(this, it.code);
            String sub = installed
                    ? (it.rtl ? Texts.t(this, "lang_rtl") : "")
                    : Texts.t(this, "lang_download");
            View row = langRow(installed ? it.code : null, it.display(), sub, it.code.equals(sel));
            if (!installed) {
                row.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) {
                        downloadPack(it);
                    }
                });
            }
            packs.addView(row);
        }
        body.addView(packs);

        LinearLayout acts = card();
        acts.addView(actionRow(Tr.s("更新已下载的语言包"), new View.OnClickListener() {
            public void onClick(View v) {
                Snack.show(SettingsActivity.this, Tr.s("正在更新语言包…"));
                new Thread(new Runnable() {
                    public void run() {
                        final int failed = com.copfire.flint.kernel.LangPack.updateInstalled(SettingsActivity.this);
                        runOnUiThread(new Runnable() {
                            public void run() {
                                Snack.show(SettingsActivity.this,
                                        failed == 0 ? Tr.s("语言包已是最新") : (Tr.s("有 ") + failed + Tr.s(" 个更新失败")));
                                fillBody();
                            }
                        });
                    }
                }, "langpack-update").start();
            }
        }));
        body.addView(acts);

        body.addView(hintRow(Texts.t(this, "lang_note")));
    }

    /** 下载语言包，成功后立即应用。 */
    private void downloadPack(final com.copfire.flint.kernel.Lang.Item it) {
        Snack.show(this, Texts.t(this, "lang_downloading") + " " + it.display());
        new Thread(new Runnable() {
            public void run() {
                final String err = com.copfire.flint.kernel.LangPack.download(SettingsActivity.this, it.code);
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (err != null) {
                            Snack.show(SettingsActivity.this,
                                    Texts.t(SettingsActivity.this, "lang_failed") + "：" + err);
                            return;
                        }
                        confirmLanguageChange(it.code);
                    }
                });
            }
        }, "langpack").start();
    }

    private String systemLabel(String tag) {
        com.copfire.flint.kernel.Lang.Item it = com.copfire.flint.kernel.Lang.byCode(tag);
        return it != null ? it.display() : tag;
    }

    /** 一行语言；code 为 null 表示「跟随系统」。 */
    private View langRow(final String code, String title, String sub, boolean selected) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), dp(12), dp(16), dp(12));
        r.setBackground(pressable());

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(14);
        t.setTextColor(selected ? Theme.link() : Theme.text());
        col.addView(t);
        if (sub != null && sub.length() > 0) {
            TextView s = new TextView(this);
            s.setText(sub);
            s.setTextSize(11);
            s.setTextColor(Theme.caption());
            s.setPadding(0, dp(2), 0, 0);
            col.addView(s);
        }
        r.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (selected) {
            TextView check = new TextView(this);
            check.setText("\u2713");
            check.setTextSize(15);
            check.setTextColor(Theme.link());
            r.addView(check);
        }

        r.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                String target = code == null ? com.copfire.flint.kernel.Lang.SYSTEM : code;
                String cur = com.copfire.flint.kernel.Lang.selected(SettingsActivity.this);
                if (cur == null ? code == null : cur.equals(target)) return;
                confirmLanguageChange(target);
            }
        });
        return r;
    }

    /**
     * 换语言后提示「重启后生效」：点「重启」才保存选择并重启应用，
     * 点「暂不修改」保持原来的语言。部分界面（服务通知、静态文案等）不重启不会刷新。
     */
    private void confirmLanguageChange(final String target) {
        new AppDialog.Builder(SettingsActivity.this)
                .setTitle(Tr.s("更换语言"))
                .setMessage(Tr.s("更换语言后需要重启应用才能完全生效。现在重启吗？"))
                .setNegativeButton(Tr.s("暂不修改"), null)
                .setPositiveButton(Tr.s("重启"), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        com.copfire.flint.kernel.Lang.setSelected(SettingsActivity.this, target);
                        restartApp();
                    }
                })
                .show();
    }

    /** 彻底重启应用：稍后由系统重新拉起主界面，然后结束当前进程。 */
    private void restartApp() {
        try {
            Intent intent = getPackageManager().getLaunchIntentForPackage(getPackageName());
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                int flags = android.app.PendingIntent.FLAG_CANCEL_CURRENT
                        | (Build.VERSION.SDK_INT >= 23 ? android.app.PendingIntent.FLAG_IMMUTABLE : 0);
                android.app.PendingIntent pi = android.app.PendingIntent.getActivity(this, 0, intent, flags);
                android.app.AlarmManager am = (android.app.AlarmManager) getSystemService(ALARM_SERVICE);
                if (am != null) {
                    am.set(android.app.AlarmManager.RTC, System.currentTimeMillis() + 200, pi);
                }
            }
        } catch (Throwable ignored) {}
        finishAffinity();
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    // ------------------------------------------------------------ 记忆库

    private void pageVault(LinearLayout body) {
        java.util.List<com.copfire.flint.kernel.Vault.Item> items =
                com.copfire.flint.kernel.Vault.list(this);

        body.addView(sectionLabel(Tr.s("凭据库")));
        body.addView(hintRow(Tr.s("这里的值加密保存在本机，AI 只能把值直接填进屏幕输入框，")
                + Tr.s("不会读到内容，也不会出现在聊天记录里。")));

        LinearLayout c = card();
        c.addView(actionRow(Tr.s("新增条目"), new View.OnClickListener() {
            public void onClick(View v) { editVault(null); }
        }));
        body.addView(c);

        if (items.isEmpty()) {
            body.addView(hintRow(Tr.s("尚未有条目。可以把常用网站的账号密码放进来。")));
            return;
        }

        LinearLayout list = card();
        for (int i = 0; i < items.size(); i++) {
            final com.copfire.flint.kernel.Vault.Item it = items.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(16), dp(12), dp(16), dp(12));
            row.setBackground(pressable());

            TextView name = new TextView(this);
            name.setText(it.name);
            name.setTextSize(15);
            name.setTextColor(Theme.text());
            row.addView(name);

            TextView note = new TextView(this);
            note.setText(it.note == null || it.note.length() == 0 ? Tr.s("（无说明）") : it.note);
            note.setTextSize(12);
            note.setTextColor(Theme.caption());
            note.setPadding(0, dp(3), 0, 0);
            row.addView(note);

            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { editVault(it); }
            });
            row.setOnLongClickListener(new View.OnLongClickListener() {
                public boolean onLongClick(View v) {
                    confirmDelete(it);
                    return true;
                }
            });

            if (i > 0) list.addView(divider());
            list.addView(row);
        }
        body.addView(list);
    }

    private void editVault(final com.copfire.flint.kernel.Vault.Item existing) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        final EditText etName = fieldInput(existing == null ? "" : existing.name, false, Tr.s("名称，例如 GitHub"));
        final EditText etNote = fieldInput(existing == null ? "" : existing.note, false, Tr.s("用途，例如 登录网页版"));
        final EditText etValue = fieldInput("", true, existing == null ? Tr.s("密码或密钥") : Tr.s("留空表示不修改"));

        box.addView(fieldLabel(Tr.s("名称")));
        box.addView(etName);
        box.addView(fieldLabel(Tr.s("用途")));
        box.addView(etNote);
        box.addView(fieldLabel(Tr.s("内容（加密保存）")));
        box.addView(etValue);

        new AppDialog.Builder(this)
                .setTitle(existing == null ? Tr.s("新增条目") : Tr.s("编辑条目"))
                .setView(box)
                .setPositiveButton(Tr.s("保存"), new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String name = etName.getText().toString().trim();
                        String note = etNote.getText().toString().trim();
                        String value = etValue.getText().toString();
                        if (name.length() == 0) { Snack.show(SettingsActivity.this, Tr.s("名称不能为空")); return; }
                        if (existing == null && value.length() == 0) {
                            Snack.show(SettingsActivity.this, Tr.s("内容不能为空"));
                            return;
                        }
                        String finalValue = value;
                        if (value.length() == 0 && existing != null) {
                            String old = com.copfire.flint.kernel.Vault.value(SettingsActivity.this, existing.name);
                            finalValue = old == null ? "" : old;
                        }
                        com.copfire.flint.kernel.Vault.put(SettingsActivity.this, name, note, finalValue);
                        if (existing != null && !existing.name.equals(name)) {
                            com.copfire.flint.kernel.Vault.remove(SettingsActivity.this, existing.name);
                        }
                        fillBody();
                        Snack.show(SettingsActivity.this, Tr.s("已保存"));
                    }
                })
                .setNegativeButton(Tr.s("取消"), null)
                .show();
    }

    private void confirmDelete(final com.copfire.flint.kernel.Vault.Item it) {
        new AppDialog.Builder(this)
                .setTitle(Tr.s("删除条目"))
                .setMessage(Tr.s("确定删除「") + it.name + "」？")
                .setPositiveButton(Tr.s("删除"), new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        com.copfire.flint.kernel.Vault.remove(SettingsActivity.this, it.name);
                        fillBody();
                    }
                })
                .setNegativeButton(Tr.s("取消"), null)
                .show();
    }

    // ------------------------------------------------------------ 提示词预设

    private void pagePresets(LinearLayout body) {
        java.util.List<com.copfire.flint.kernel.Presets.Item> items =
                com.copfire.flint.kernel.Presets.all(this);

        body.addView(sectionLabel(Tr.s("提示词预设")));
        body.addView(hintRow(Tr.s("启用中的条目会拼进系统提示词，模型每轮都能看到。")
                + Tr.s("适合写工作环境、项目约定、回答风格这类不用每次重复交代的事。")));

        LinearLayout c = card();
        c.addView(actionRow(Tr.s("新增预设"), new View.OnClickListener() {
            public void onClick(View v) { editPreset(null); }
        }));
        body.addView(c);

        if (items.isEmpty()) {
            body.addView(hintRow(Tr.s("尚未有预设。可以写一条比如「我在做一个 Android 项目，用纯 Java」。"))); 
            return;
        }

        LinearLayout list = card();
        for (int i = 0; i < items.size(); i++) {
            final com.copfire.flint.kernel.Presets.Item it = items.get(i);
            if (i > 0) list.addView(divider());

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(16), dp(10), dp(12), dp(10));

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            TextView title = new TextView(this);
            title.setText(it.title.length() == 0 ? Tr.s("（未命名）") : it.title);
            title.setTextSize(15);
            title.setTextColor(it.enabled ? Theme.text() : Theme.caption());
            col.addView(title);

            TextView preview = new TextView(this);
            String text = it.content.replace('\n', ' ');
            preview.setText(text.length() > 48 ? text.substring(0, 48) + "…" : text);
            preview.setTextSize(12);
            preview.setTextColor(Theme.caption());
            preview.setPadding(0, dp(3), 0, 0);
            col.addView(preview);

            col.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { editPreset(it); }
            });
            col.setOnLongClickListener(new View.OnLongClickListener() {
                public boolean onLongClick(View v) {
                    confirmDeletePreset(it);
                    return true;
                }
            });
            row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Toggle sw = new Toggle(this);
            sw.setChecked(it.enabled);
            sw.setOnChangeListener(new Toggle.OnChange() {
                public void onChanged(boolean checked) {
                    com.copfire.flint.kernel.Presets.setEnabled(SettingsActivity.this, it.id, checked);
                    fillBody();
                }
            });
            row.addView(sw);

            list.addView(row);
        }
        body.addView(list);
    }

    private void editPreset(final com.copfire.flint.kernel.Presets.Item existing) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        final EditText etTitle = fieldInput(existing == null ? "" : existing.title, false, Tr.s("标题，例如 我的工作环境"));
        final EditText etContent = fieldInput(existing == null ? "" : existing.content, false, Tr.s("内容"));
        etContent.setSingleLine(false);
        etContent.setMinLines(4);
        etContent.setGravity(Gravity.TOP | Gravity.START);

        box.addView(fieldLabel(Tr.s("标题")));
        box.addView(etTitle);
        box.addView(fieldLabel(Tr.s("内容")));
        box.addView(etContent);

        new AppDialog.Builder(this)
                .setTitle(existing == null ? Tr.s("新增预设") : Tr.s("编辑预设"))
                .setView(box)
                .setPositiveButton(Tr.s("保存"), new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String title = etTitle.getText().toString().trim();
                        String content = etContent.getText().toString().trim();
                        if (content.length() == 0) {
                            Snack.show(SettingsActivity.this, Tr.s("内容不能为空"));
                            return;
                        }
                        com.copfire.flint.kernel.Presets.put(SettingsActivity.this,
                                existing == null ? null : existing.id,
                                title, content, existing == null || existing.enabled);
                        fillBody();
                        Snack.show(SettingsActivity.this, Tr.s("已保存"));
                    }
                })
                .setNegativeButton(Tr.s("取消"), null)
                .show();
    }

    private void confirmDeletePreset(final com.copfire.flint.kernel.Presets.Item it) {
        new AppDialog.Builder(this)
                .setTitle(Tr.s("删除预设"))
                .setMessage(Tr.s("确定删除「") + it.title + "」？")
                .setPositiveButton(Tr.s("删除"), new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        com.copfire.flint.kernel.Presets.remove(SettingsActivity.this, it.id);
                        fillBody();
                    }
                })
                .setNegativeButton(Tr.s("取消"), null)
                .show();
    }

    // ------------------------------------------------------------ 终端

    private final java.util.Map<String, Long> mirrorLat = new java.util.HashMap<String, Long>();
    private boolean mirrorProbing;

    private static String currentMirrorName(String[][] arr, int idx) {
        return arr[Math.max(0, Math.min(arr.length - 1, idx))][0];
    }

    /** 终端设置：打开终端 + Linux rootfs 状态 / 浏览 / 镜像 / 操作。 */
    private void pageTerminal(LinearLayout body) {
        body.addView(sectionLabel(Tr.s("终端")));
        body.addView(hintRow(Tr.s("在应用内执行系统命令，和 AI 用的 shell.run 是同一套执行器。")
                + Tr.s("以本应用身份运行：未有 root 就做不了需要 root 的事，也无法读取不要的应用私有目录。")));

        LinearLayout c = card();
        c.addView(actionRow(Tr.s("打开终端"), new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    startActivity(new Intent(SettingsActivity.this, TerminalActivity.class));
                } catch (Exception e) {
                    Snack.show(SettingsActivity.this, Tr.s("无法打开终端"));
                }
            }
        }));
        body.addView(c);

        final File rootDir = com.copfire.flint.tools.ShellEngine.alpineRoot(this);
        boolean ready = com.copfire.flint.tools.ShellEngine.alpineReady(this);

        body.addView(sectionLabel(Tr.s("状态")));
        LinearLayout st = card();
        st.addView(storageRow(ready ? 0xFF3B82F6 : 0xFFE5484D, ready ? Tr.s("已安装") : Tr.s("未安装"),
                ready ? "✓" : "✕", null));
        st.addView(divider());
        st.addView(storageRow(0, Tr.s("大小"), fmtSize(dirSize(rootDir)), null));
        st.addView(divider());
        st.addView(storageRow(0, Tr.s("路径"), rootDir.getAbsolutePath(), null));
        body.addView(st);

        body.addView(sectionLabel(Tr.s("浏览")));
        LinearLayout br = card();
        br.addView(actionRow(Tr.s("浏览文件"), new View.OnClickListener() {
            public void onClick(View v) { gotoPage(33); }
        }));
        body.addView(br);

        body.addView(sectionLabel(Tr.s("镜像")));
        LinearLayout mr = card();
        mr.addView(actionRow("Alpine APK · " + currentMirrorName(com.copfire.flint.tools.ShellEngine.ALPINE_MIRRORS,
                com.copfire.flint.tools.ShellEngine.useMirror(this) ? com.copfire.flint.tools.ShellEngine.alpineMirror(this)
                        : com.copfire.flint.tools.ShellEngine.ALPINE_MIRRORS.length - 1), new View.OnClickListener() {
            public void onClick(View v) { gotoPage(30); }
        }));
        mr.addView(divider());
        mr.addView(actionRow("Python pip · " + com.copfire.flint.tools.ShellEngine.PIP_MIRRORS[com.copfire.flint.tools.ShellEngine.pipMirror(this)][0],
                new View.OnClickListener() {
                    public void onClick(View v) { gotoPage(31); }
                }));
        mr.addView(divider());
        mr.addView(actionRow("Node.js npm · " + com.copfire.flint.tools.ShellEngine.NPM_MIRRORS[com.copfire.flint.tools.ShellEngine.npmMirror(this)][0],
                new View.OnClickListener() {
                    public void onClick(View v) { gotoPage(32); }
                }));
        body.addView(mr);
        body.addView(hintRow(Tr.s("镜像会写入 rootfs：/etc/apk/repositories、/root/.config/pip/pip.conf、/root/.npmrc")));

        body.addView(sectionLabel(Tr.s("操作")));
        LinearLayout op = card();
        op.addView(actionRow(Tr.s("重置 Rootfs"), new View.OnClickListener() {
            public void onClick(View v) { confirmRootfsReset(false); }
        }));
        op.addView(divider());
        op.addView(actionRow(Tr.s("重置并备份用户数据"), new View.OnClickListener() {
            public void onClick(View v) { confirmRootfsReset(true); }
        }));
        body.addView(op);
        body.addView(hintRow(Tr.s("重置 Rootfs 会删除全部已安装的包并重新解压；备份模式会在重置前保存 /root 再恢复。")));
    }

    private void confirmRootfsReset(final boolean backup) {
        new AppDialog.Builder(this)
                .setTitle(backup ? Tr.s("重置并备份用户数据") : Tr.s("重置 Rootfs"))
                .setMessage(Tr.s("确定要重置 Rootfs 吗？所有装在里面的包和文件都会被删除。"))
                .setNegativeButton(Tr.s("取消"), null)
                .setPositiveButton(Tr.s("重置"), new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        Snack.show(SettingsActivity.this, Tr.s("正在重置 Rootfs…"));
                        new Thread(new Runnable() {
                            public void run() {
                                final boolean ok = com.copfire.flint.tools.ShellEngine.resetAlpine(SettingsActivity.this, backup);
                                runOnUiThread(new Runnable() {
                                    public void run() {
                                        Snack.show(SettingsActivity.this, ok ? Tr.s("Rootfs 已重置") : Tr.s("重置失败：") + com.copfire.flint.tools.ShellEngine.alpineError());
                                        fillBody();
                                    }
                                });
                            }
                        }, "rootfs-reset").start();
                    }
                }).show();
    }

    /** Alpine APK 镜像页：使用镜像开关 + 当前镜像 + 镜像列表（延迟徽标）。 */
    private void pageAlpineMirror(LinearLayout body) {
        final boolean use = com.copfire.flint.tools.ShellEngine.useMirror(this);
        body.addView(sectionLabel(Tr.s("当前")));
        LinearLayout cur = card();
        cur.addView(switchRow(Tr.s("使用镜像"), Tr.s("关闭后改用官方源"), use, new CompoundCallback() {
            public void onChanged(boolean on) {
                com.copfire.flint.tools.ShellEngine.setUseMirror(SettingsActivity.this, on);
                fillBody();
            }
        }));
        cur.addView(divider());
        int idx = use ? com.copfire.flint.tools.ShellEngine.alpineMirror(this)
                : com.copfire.flint.tools.ShellEngine.ALPINE_MIRRORS.length - 1;
        String[] cm = com.copfire.flint.tools.ShellEngine.ALPINE_MIRRORS[idx];
        cur.addView(infoRow(cm[0], cm[2]));
        body.addView(cur);

        body.addView(sectionLabel(Tr.s("镜像")));
        LinearLayout list = card();
        list.addView(actionRow(Tr.s("检测最快镜像"), new View.OnClickListener() {
            public void onClick(View v) { detectFastestMirror(1); }
        }));
        for (int i = 0; i < com.copfire.flint.tools.ShellEngine.ALPINE_MIRRORS.length; i++) {
            list.addView(divider());
            final int mi = i;
            String[] m = com.copfire.flint.tools.ShellEngine.ALPINE_MIRRORS[i];
            boolean selected = use && com.copfire.flint.tools.ShellEngine.alpineMirror(this) == i;
            list.addView(mirrorRow(selected, m[0], m[1], m[2], mirrorLat.get(m[2]), new View.OnClickListener() {
                public void onClick(View v) {
                    com.copfire.flint.tools.ShellEngine.setAlpineMirror(SettingsActivity.this, mi);
                    fillBody();
                }
            }));
        }
        body.addView(list);
        body.addView(hintRow(Tr.s("apk 源会写入 rootfs 的 /etc/apk/repositories，新装包立即生效。")));
        probeMirrors(com.copfire.flint.tools.ShellEngine.ALPINE_MIRRORS, 1, 1);
    }

    private void pagePipNpmMirror(LinearLayout body, final boolean pip) {
        final String[][] arr = pip ? com.copfire.flint.tools.ShellEngine.PIP_MIRRORS
                : com.copfire.flint.tools.ShellEngine.NPM_MIRRORS;
        final boolean use = pip ? com.copfire.flint.tools.ShellEngine.usePipMirror(this)
                : com.copfire.flint.tools.ShellEngine.useNpmMirror(this);
        final int curIdx = !use ? arr.length - 1
                : (pip ? com.copfire.flint.tools.ShellEngine.pipMirror(this) : com.copfire.flint.tools.ShellEngine.npmMirror(this));
        body.addView(sectionLabel(Tr.s("当前")));
        LinearLayout cur = card();
        cur.addView(switchRow(Tr.s("使用镜像"), Tr.s("关闭后改用官方源"), use, new CompoundCallback() {
            public void onChanged(boolean on) {
                if (pip) com.copfire.flint.tools.ShellEngine.setUsePipMirror(SettingsActivity.this, on);
                else com.copfire.flint.tools.ShellEngine.setUseNpmMirror(SettingsActivity.this, on);
                fillBody();
            }
        }));
        cur.addView(divider());
        cur.addView(infoRow(arr[curIdx][0], arr[curIdx][2]));
        body.addView(cur);

        body.addView(sectionLabel(Tr.s("镜像")));
        LinearLayout list = card();
        list.addView(actionRow(Tr.s("检测最快镜像"), new View.OnClickListener() {
            public void onClick(View v) { detectFastestMirror(pip ? 2 : 3); }
        }));
        for (int i = 0; i < arr.length; i++) {
            list.addView(divider());
            final int mi = i;
            String[] m = arr[i];
            boolean selected = use && curIdx == i;
            list.addView(mirrorRow(selected, m[0], m[1], m[2], mirrorLat.get(m[2]), new View.OnClickListener() {
                public void onClick(View v) {
                    if (pip) com.copfire.flint.tools.ShellEngine.setPipMirror(SettingsActivity.this, mi);
                    else com.copfire.flint.tools.ShellEngine.setNpmMirror(SettingsActivity.this, mi);
                    fillBody();
                }
            }));
        }
        body.addView(list);
        body.addView(hintRow(pip ? Tr.s("pip 源写入 /root/.config/pip/pip.conf") : Tr.s("npm 源写入 /root/.npmrc")));
        probeMirrors(arr, 1, pip ? 2 : 3);
    }


    private void pageRootfsFiles(LinearLayout body) {
        File rootDir = com.copfire.flint.tools.ShellEngine.alpineRoot(this);
        body.addView(hintRow(rootDir.getAbsolutePath()));
        LinearLayout list = card();
        File[] arr = rootDir.listFiles();
        if (arr == null || arr.length == 0) {
            list.addView(hintRow(Tr.s("目录为空")));
        } else {
            java.util.Arrays.sort(arr, new java.util.Comparator<File>() {
                public int compare(File a, File b) { return a.getName().compareToIgnoreCase(b.getName()); }
            });
            for (int i = 0; i < arr.length; i++) {
                if (i > 0) list.addView(divider());
                File f = arr[i];
                list.addView(storageRow(0, f.getName(), f.isDirectory() ? fmtSize(dirSize(f)) : fmtSize(f.length()), null));
            }
        }
        body.addView(list);
    }

    private void detectFastestMirror(int kind) {
        Snack.show(this, Tr.s("正在检测最快镜像…"));
        String[][] arr = kind == 1 ? com.copfire.flint.tools.ShellEngine.ALPINE_MIRRORS
                : (kind == 2 ? com.copfire.flint.tools.ShellEngine.PIP_MIRRORS
                : com.copfire.flint.tools.ShellEngine.NPM_MIRRORS);
        probeMirrors(arr, 2, kind);
    }

    /** 后台探测镜像延迟；mode=1 只刷新徽标，mode=2 选最快并保存。kind：1 Alpine 2 pip 3 npm。 */
    private void probeMirrors(final String[][] arr, final int mode, final int kind) {
        if (mirrorProbing) return;
        final java.util.List<String> todo = new java.util.ArrayList<String>();
        for (int i = 0; i < arr.length; i++) {
            if (!mirrorLat.containsKey(arr[i][2])) todo.add(arr[i][2]);
        }
        if (todo.isEmpty()) return;
        mirrorProbing = true;
        final int[] done = {0};
        final long[] best = {-1};
        final int[] bestIdx = {-1};
        final int n = todo.size();
        for (int i = 0; i < todo.size(); i++) {
            final String url = todo.get(i);
            final int idx = i;
            new Thread(new Runnable() {
                public void run() {
                    long ms = probeUrl(url);
                    synchronized (mirrorLat) { mirrorLat.put(url, ms); }
                    synchronized (done) {
                        done[0]++;
                        if (ms >= 0 && (best[0] < 0 || ms < best[0])) {
                            best[0] = ms;
                            for (int k = 0; k < arr.length; k++) if (arr[k][2].equals(url)) { bestIdx[0] = k; break; }
                        }
                        if (done[0] == n) {
                            mirrorProbing = false;
                            if (mode == 2 && bestIdx[0] >= 0) {
                                if (kind == 1) com.copfire.flint.tools.ShellEngine.setAlpineMirror(SettingsActivity.this, bestIdx[0]);
                                else if (kind == 2) com.copfire.flint.tools.ShellEngine.setPipMirror(SettingsActivity.this, bestIdx[0]);
                                else com.copfire.flint.tools.ShellEngine.setNpmMirror(SettingsActivity.this, bestIdx[0]);
                            }
                            runOnUiThread(new Runnable() {
                                public void run() {
                                    if (mode == 2) {
                                        Snack.show(SettingsActivity.this, Tr.s("已选择最快镜像：")
                                                + arr[Math.max(0, bestIdx[0])][0]);
                                    }
                                    if ((kind == 1 && (page == 10 || page == 30))
                                            || (kind == 2 && page == 31) || (kind == 3 && page == 32)) fillBody();
                                }
                            });
                        }
                    }
                }
            }, "mirror-probe").start();
        }
    }

    private static long probeUrl(String url) {
        java.net.HttpURLConnection c = null;
        try {
            long t0 = System.currentTimeMillis();
            c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            c.setConnectTimeout(2500);
            c.setReadTimeout(2500);
            c.setRequestMethod("HEAD");
            c.setInstanceFollowRedirects(true);
            int code = c.getResponseCode();
            long dt = System.currentTimeMillis() - t0;
            return code >= 200 && code < 500 ? dt : -1;
        } catch (Throwable t) {
            return -1;
        } finally {
            try { if (c != null) c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    /** 镜像列表行：单选圆点 + 名称/地区 + 地址 + 延迟徽标。 */
    private LinearLayout mirrorRow(boolean selected, String name, String region, String url, Long ms, View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(12), dp(16), dp(12));
        View radio = new View(this);
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        if (selected) gd.setColor(Theme.primary());
        else { gd.setColor(0x00000000); gd.setStroke(dp(1.5f), Theme.text3()); }
        radio.setBackground(gd);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(dp(18), dp(18));
        rlp.rightMargin = dp(12);
        row.addView(radio, rlp);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView n = new TextView(this);
        n.setText(region == null ? name : (name + "  " + region));
        n.setTextSize(15f);
        n.setTextColor(Theme.text());
        col.addView(n);
        TextView u = new TextView(this);
        u.setText(url);
        u.setTextSize(12.5f);
        u.setTextColor(Theme.text2());
        u.setSingleLine(true);
        u.setEllipsize(android.text.TextUtils.TruncateAt.END);
        col.addView(u);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView badge = new TextView(this);
        badge.setTextSize(12f);
        if (ms != null) {
            long v = ms;
            if (v < 0) { badge.setText(Tr.s("超时")); badge.setTextColor(Theme.text3()); }
            else {
                badge.setText(v + "ms");
                badge.setTextColor(v < 300 ? 0xFF2BB673 : (v < 1200 ? 0xFFE08A00 : 0xFFE5484D));
            }
        } else badge.setText("");
        row.addView(badge);
        row.setBackground(pressable());
        row.setOnClickListener(click);
        return row;
    }

    private View infoRow(String title, String sub) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(16), dp(12), dp(16), dp(12));
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(15f);
        t.setTextColor(Theme.text());
        row.addView(t);
        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextSize(12.5f);
        s.setTextColor(Theme.text2());
        s.setPadding(0, dp(3), 0, 0);
        row.addView(s);
        return row;
    }


    // ------------------------------------------------------------ 浏览器

    private void pageBrowser(LinearLayout body) {
        body.addView(sectionLabel(Tr.s("内置浏览器")));
        body.addView(hintRow(Tr.s("AI 访问过的页面会在内置浏览器里渲染，你可以接着看、接着点。")
                + Tr.s("浏览器与 AI 共用同一份 Cookie，登录状态一致。")));
        LinearLayout c = card();
        c.addView(actionRow(Tr.s("打开浏览器"), new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    startActivity(new Intent(SettingsActivity.this, BrowserActivity.class));
                } catch (Exception e) {
                    Snack.show(SettingsActivity.this, Tr.s("无法打开浏览器"));
                }
            }
        }));
        body.addView(c);
    }

    // ------------------------------------------------------------ 电脑

    private void pageComputer(LinearLayout body) {
        body.addView(sectionLabel(Tr.s("内置虚拟机")));
        body.addView(hintRow(Tr.s("把内置浏览器的渲染画面实时显示出来——AI 在看什么，这里即可看到什么。")
                + Tr.s("画面来自浏览器自身的绘制结果，不需要录屏权限。")));
        LinearLayout c = card();
        c.addView(actionRow(Tr.s("打开电脑面板"), new View.OnClickListener() {
            public void onClick(View v) { ComputerActivity.open(SettingsActivity.this); }
        }));
        body.addView(c);
    }

    // ------------------------------------------------------------ 开源许可

    private void pageLicense(LinearLayout body) {
        body.addView(sectionLabel("PolyForm Noncommercial 1.0.0"));
        LinearLayout c = card();
        TextView t = new TextView(this);
        t.setText(LICENSE);
        t.setTextSize(11.5f);
        t.setTextColor(Theme.text2());
        t.setTypeface(android.graphics.Typeface.MONOSPACE);
        t.setLineSpacing(dp(3), 1f);
        t.setTextIsSelectable(true);
        t.setPadding(dp(14), dp(14), dp(14), dp(14));
        c.addView(t);
        body.addView(c);

        body.addView(sectionLabel(Tr.s("第三方组件")));
        LinearLayout d = card();
        d.addView(hintRow(Tr.s("org.json —— JSON 解析，仅用于桌面单元测试")));
        d.addView(divider());
        d.addView(hintRow(Tr.s("Android SDK 与系统 WebView —— 由设备系统提供，随系统许可")));
        body.addView(d);

        body.addView(sectionLabel(Tr.s("参考与致谢")));
        LinearLayout r = card();
        r.addView(hintRow(Tr.s("以下项目只参考了设计与算法思路，本仓库不包含它们的源代码。")));
        r.addView(divider());
        TextView a1 = attribution(
                "DeepSeek Harness（MIT）",
                Tr.s("Agent 循环的并发工具调度上限、请求失败重试、上下文溢出后的压缩重试，")
                        + Tr.s("按其公开实现（packages/core/agent-loop）的思路用 Java 重写。"));
        r.addView(a1);
        r.addView(divider());
        TextView a4 = attribution(
                "Lucide（ISC）",
                Tr.s("界面图标的路径取自 Lucide，24×24 网格、2px 圆头描边，绘制时按比例缩放。"));
        r.addView(a4);
        r.addView(divider());
        TextView a3 = attribution(
                "OpenMinis（GPL-3.0）",
                Tr.s("内置浏览器的动作划分（navigate / click / type / find / get_text / cookies 等）")
                        + Tr.s("参考其公开设计，用 Java 对 Android WebView 重新实现；")
                        + Tr.s("本项目未复制其源代码。若需直接移植其代码，本项目须整体改为 GPL-3.0。"));
        r.addView(a3);
        r.addView(divider());
        TextView a2 = attribution(
                "dsh-effort-switcher",
                Tr.s("推理强度滑块的视觉参数（轨道与滑块尺寸、渐变配色、过渡时长）参考该项目；")
                        + Tr.s("该项目未附许可证文件。"));
        r.addView(a2);
        body.addView(r);
    }

    private TextView attribution(String title, String body) {
        TextView t = new TextView(this);
        t.setText(title + "\n" + body);
        t.setTextSize(12);
        t.setTextColor(Theme.text2());
        t.setLineSpacing(dp(3), 1f);
        t.setPadding(dp(14), dp(12), dp(14), dp(12));
        return t;
    }

    private static final String LICENSE =
            "# PolyForm Noncommercial License 1.0.0"
            + ""
            + "Copyright (c) 2026 Copfire Studio"
            + ""
            + "<https://polyformproject.org/licenses/noncommercial/1.0.0>"
            + ""
            + "## Acceptance"
            + ""
            + "In order to get any license under these terms, you must agree to them as both strict obligations and conditions to all your licenses."
            + ""
            + "## Copyright License"
            + ""
            + "The licensor grants you a copyright license for the software to do everything you might do with the software that would otherwise infringe the licensor's copyright in it for any permitted purpose.  However, you may only distribute the software according to [Distribution License](#distribution-license) and make changes or new works based on the software according to [Changes and New Works License](#changes-and-new-works-license)."
            + ""
            + "## Distribution License"
            + ""
            + "The licensor grants you an additional copyright license to distribute copies of the software.  Your license to distribute covers distributing the software with changes and new works permitted by [Changes and New Works License](#changes-and-new-works-license)."
            + ""
            + "## Notices"
            + ""
            + "You must ensure that anyone who gets a copy of any part of the software from you also gets a copy of these terms or the URL for them above, as well as copies of any plain-text lines beginning with `Required Notice:` that the licensor provided with the software.  For example:"
            + ""
            + "> Required Notice: Copyright Yoyodyne, Inc. (http://example.com)"
            + ""
            + "## Changes and New Works License"
            + ""
            + "The licensor grants you an additional copyright license to make changes and new works based on the software for any permitted purpose."
            + ""
            + "## Patent License"
            + ""
            + "The licensor grants you a patent license for the software that covers patent claims the licensor can license, or becomes able to license, that you would infringe by using the software."
            + ""
            + "## Noncommercial Purposes"
            + ""
            + "Any noncommercial purpose is a permitted purpose."
            + ""
            + "## Personal Uses"
            + ""
            + "Personal use for research, experiment, and testing for the benefit of public knowledge, personal study, private entertainment, hobby projects, amateur pursuits, or religious observance, without any anticipated commercial application, is use for a permitted purpose."
            + ""
            + "## Noncommercial Organizations"
            + ""
            + "Use by any charitable organization, educational institution, public research organization, public safety or health organization, environmental protection organization, or government institution is use for a permitted purpose regardless of the source of funding or obligations resulting from the funding."
            + ""
            + "## Fair Use"
            + ""
            + "You may have \"fair use\" rights for the software under the law. These terms do not limit them."
            + ""
            + "## No Other Rights"
            + ""
            + "These terms do not allow you to sublicense or transfer any of your licenses to anyone else, or prevent the licensor from granting licenses to anyone else.  These terms do not imply any other licenses."
            + ""
            + "## Patent Defense"
            + ""
            + "If you make any written claim that the software infringes or contributes to infringement of any patent, your patent license for the software granted under these terms ends immediately. If your company makes such a claim, your patent license ends immediately for work on behalf of your company."
            + ""
            + "## Violations"
            + ""
            + "The first time you are notified in writing that you have violated any of these terms, or done anything with the software not covered by your licenses, your licenses can nonetheless continue if you come into full compliance with these terms, and take practical steps to correct past violations, within 32 days of receiving notice.  Otherwise, all your licenses end immediately."
            + ""
            + "## No Liability"
            + ""
            + "***As far as the law allows, the software comes as is, without any warranty or condition, and the licensor will not be liable to you for any damages arising out of these terms or the use or nature of the software, under any kind of legal claim.***"
            + ""
            + "## Definitions"
            + ""
            + "The **licensor** is the individual or entity offering these terms, and the **software** is the software the licensor makes available under these terms."
            + ""
            + "**You** refers to the individual or entity agreeing to these terms."
            + ""
            + "**Your company** is any legal entity, sole proprietorship, or other kind of organization that you work for, plus all organizations that have control over, are under the control of, or are under common control with that organization.  **Control** means ownership of substantially all the assets of an entity, or the power to direct its management and policies by vote, contract, or otherwise.  Control can be direct or indirect."
            + ""
            + "**Your licenses** are all the licenses granted to you for the software under these terms."
            + ""
            + "**Use** means anything you do with the software requiring one of your licenses.";

    private View topBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(10), dp(16), dp(10));
        bar.setBackgroundColor(Theme.bg());

        IconView back = new IconView(this, IconView.BACK, 20);
        back.setColor(Theme.text());
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { goBack(); }
        });
        bar.addView(back, new LinearLayout.LayoutParams(dp(44), dp(44)));

        titleView = new TextView(this);
        titleView.setText(pageTitle());
        titleView.setTextSize(17);
        titleView.setTypeface(null, android.graphics.Typeface.BOLD);
        titleView.setTextColor(Theme.text());
        bar.addView(titleView);
        return bar;
    }

    private String pageTitle() {
        if (page == 1) return Texts.t(this, "endpoint");
        if (page == 2) return Texts.t(this, "tools");
        if (page == 3) return Texts.t(this, "plugins");
        if (page == 4) return Texts.t(this, "appearance");
        if (page == 5) return Texts.t(this, "about");
        if (page == 6) return Texts.t(this, "license");
        if (page == 7) return Texts.t(this, "language");
        if (page == 8) return Tr.s("凭据库");
        if (page == 9) return Tr.s("提示词预设");
        if (page == 10) return Tr.s("终端");
        if (page == 11) return Tr.s("浏览器");
        if (page == 12) return Tr.s("内置虚拟机");
        if (page == 13) return Tr.s("数据管理");
        if (page == 25) return Tr.s("存储");
        if (page == 30) return "Alpine APK";
        if (page == 31) return "Python pip";
        if (page == 32) return "Node.js npm";
        if (page == 33) return Tr.s("浏览文件");
        if (page == 26) return Tr.s("Shell 容器");
        if (page == 27) return Tr.s("对话数据库");
        if (page == 28) return Tr.s("会话文件");
        if (page == 29) return Tr.s("会话文件");
        if (page == 18 || page == 34) return Tr.s("运行日志");
        if (page == 19) return Tr.s("QQ 连接日志");
        if (page == 20) return Tr.s("添加 AI 服务商");
        if (page == 21) return Tr.s("认证方式");
        if (page == 22) return editIdx >= 0 ? Tr.s("编辑配置") : Tr.s("配置 ") + addProvShort;
        if (page == 23) return Tr.s("字体大小");
        return Texts.t(this, "settings");
    }

    private TextView sectionLabel(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(12);
        t.setTextColor(Theme.caption());
        t.setPadding(dp(4), dp(18), dp(4), dp(8));
        return t;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(Theme.round(Theme.surface(), Theme.R_XL, this));
        return c;
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(Theme.border());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        lp.setMargins(dp(16), 0, dp(16), 0);
        v.setLayoutParams(lp);
        return v;
    }

    /**
     * 通用行：标题 + 右侧值。
     * prefKey 非空时把这一行的 value 注册进去，之后 refreshValue(prefKey) 只更新这一行。
     */
    private View row(String title, String prefKey, Fmt fmt,
                     View.OnClickListener click, boolean arrow) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), dp(14), dp(16), dp(14));
        if (click != null) {
            r.setClickable(true);
            r.setBackground(pressable());
            r.setOnClickListener(click);
        }

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(15);
        t.setTextColor(Theme.text());
        r.addView(t, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView v = new TextView(this);
        v.setTextSize(14);
        v.setTextColor(Theme.text3());
        v.setMaxLines(1);
        v.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        r.addView(v);

        if (arrow) {
            TextView a = new TextView(this);
            a.setText("\u203A");
            a.setTextSize(16);
            a.setTextColor(Theme.caption());
            a.setPadding(dp(8), 0, 0, 0);
            r.addView(a);
        }

        if (fmt != null) {
            String s = fmt.get();
            v.setText(s == null ? "" : s);
            if (prefKey != null) bound.add(new BoundRow(prefKey, v, fmt));
        }
        return r;
    }

    /** 纯动作行（左对齐，类似列表按钮）。 */
    private View actionRow(String text, View.OnClickListener click) {
        return actionRow(text, Theme.link(), click);
    }

    /** 行文字用指定颜色；危险操作用 Theme.danger() 以示警告。 */
    private View actionRow(String text, int color, View.OnClickListener click) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(14);
        t.setTextColor(color);
        t.setPadding(dp(16), dp(14), dp(16), dp(14));
        t.setBackground(pressable());
        t.setOnClickListener(click);
        return t;
    }

    private View switchRow(String title, String sub, boolean checked, final CompoundCallback cb) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), dp(12), dp(16), dp(12));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(15);
        t.setTextColor(Theme.text());
        col.addView(t);
        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextSize(12);
        s.setTextColor(Theme.caption());
        s.setPadding(0, dp(3), 0, 0);
        col.addView(s);
        r.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Toggle sw = new Toggle(this);
        sw.setChecked(checked);
        sw.setOnChangeListener(new Toggle.OnChange() {
            public void onChanged(boolean isChecked) {
                cb.onChanged(isChecked);
            }
        });
        r.addView(sw);
        return r;
    }

    private interface CompoundCallback { void onChanged(boolean checked); }

    // ------------------------------------------------------------ 统一分段器

    /** 分段器取值读写。 */
    private interface ValueIO {
        String get();
        void set(String k);
    }

    /** 选择守卫：返回 false 表示本次不生效，UI 自动回滚。 */
    private interface SegmentGuard {
        boolean onPick(String key);
    }

    private interface HintFn { String get(); }

    /**
     * 设置页统一的「标题 + 说明 + 分段器」行。
     * 推理等级、文件作用域、主题都走这里，保证视觉与交互一致：
     * 点击只重绘这一行，不做整页重建。
     */
    private View segmentRow(String title, final HintFn hintFn,
                            final ValueIO io, final String[] keys, final String[] labels,
                            final SegmentGuard guard) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(14), dp(16), dp(14));

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(15);
        t.setTextColor(Theme.text());
        col.addView(t);

        final TextView hint = new TextView(this);
        hint.setTextSize(11);
        hint.setTextColor(Theme.text3());
        hint.setPadding(0, dp(4), 0, dp(10));
        hint.setText(hintFn == null ? "" : hintFn.get());
        col.addView(hint);

        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setBackground(Theme.round(Theme.surface2(), 12f, this));
        int p = dp(3);
        seg.setPadding(p, p, p, p);

        final List<TextView> chips = new ArrayList<TextView>();
        final HintFn hf = hintFn;
        for (int i = 0; i < keys.length; i++) {
            final TextView b = new TextView(this);
            b.setText(labels[i]);
            b.setTag(keys[i]);
            b.setGravity(Gravity.CENTER);
            b.setTextSize(13);
            b.setPadding(0, dp(9), 0, dp(9));
            b.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    String k = (String) v.getTag();
                    String cur = io.get();
                    if (k.equals(cur)) return;
                    if (guard != null && !guard.onPick(k)) {
                        // 守卫拒绝：回滚到当前值，并刷新说明
                        applySegment(chips, keys, io.get());
                        if (hf != null) hint.setText(hf.get());
                        return;
                    }
                    io.set(k);
                    applySegment(chips, keys, k);
                    bump(v);
                    if (hf != null) hint.setText(hf.get());
                }
            });
            chips.add(b);
            seg.addView(b, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        applySegment(chips, keys, io.get());
        col.addView(seg);
        return col;
    }

    private void applySegment(List<TextView> chips, String[] keys, String cur) {
        for (int i = 0; i < chips.size(); i++) {
            TextView b = chips.get(i);
            boolean on = keys[i].equals(cur);
            b.setTextColor(on ? Theme.onPrimary() : Theme.text2());
            b.setBackground(on ? Theme.round(Theme.primary(), 9f, this) : null);
        }
    }

    /** 行按压反馈：按下时轻微加深，松开恢复。 */
    private android.graphics.drawable.StateListDrawable pressable() {
        android.graphics.drawable.StateListDrawable s =
                new android.graphics.drawable.StateListDrawable();
        s.addState(new int[]{android.R.attr.state_pressed},
                Theme.round(Theme.hoverSolid(), Theme.R_XL, this));
        s.addState(new int[]{}, Theme.round(0x00000000, Theme.R_XL, this));
        return s;
    }

    /** 轻量"按下"反馈。 */
    private void bump(View v) {
        v.setScaleX(0.96f);
        v.setScaleY(0.96f);
        v.animate().scaleX(1f).scaleY(1f).setDuration(140).start();
    }

    // ------------------------------------------------------------ 模型区（接口驱动）

    private void rebuildModelHost(boolean animate) {
        if (modelHost == null) return;
        modelHost.removeAllViews();

        String key = keyValue();
        List<String> models = cachedModels();

        if (key.length() == 0) {
            // 未有 Key：不给任何模型选项，只提示
            modelHost.addView(hintRow(Tr.s("填写 API Key 后自动读取该账号可用的模型")));
        } else if (fetching) {
            modelHost.addView(hintRow(Tr.s("正在读取模型列表\u2026")));
        } else if (!models.isEmpty()) {
            // 未选过模型（或旧值失效）就先落到第一个，保证主界面有值可用
            if (currentModel().length() == 0) {
                sp.edit().putString(C.KEY_MODEL, models.get(0)).apply();
            }
            modelHost.addView(modelDropRow(models));
        } else {
            modelHost.addView(hintRow(fetchError == null
                    ? Tr.s("尚未读取到模型") : Tr.s("读取失败：") + fetchError));
        }

        if (animate) {
            modelHost.setAlpha(0f);
            modelHost.setTranslationY(-dp(3));
            modelHost.animate().alpha(1f).translationY(0).setDuration(180).start();
        }
    }

    private View hintRow(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(12);
        t.setTextColor(Theme.text3());
        t.setPadding(dp(16), dp(12), dp(16), dp(14));
        return t;
    }

    /** 模型下拉入口：一行「模型 | 当前值 ⌄」。 */
    private View modelDropRow(final List<String> models) {
        final LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), dp(13), dp(16), dp(13));

        TextView t = new TextView(this);
        t.setText(Tr.s("模型"));
        t.setTextSize(15);
        t.setTextColor(Theme.text());
        r.addView(t, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView val = new TextView(this);
        val.setText(currentModel());
        val.setTextSize(14);
        val.setTextColor(Theme.text());
        val.setMaxLines(1);
        val.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        r.addView(val);

        final TextView caret = new TextView(this);
        caret.setText("\u2304");
        caret.setTextSize(14);
        caret.setTextColor(Theme.caption());
        caret.setPadding(dp(6), 0, 0, 0);
        r.addView(caret);

        r.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                showModelDropdown(r, val, caret, models);
            }
        });
        return r;
    }

    /** 下拉浮层：从锚点展开，带 scale + alpha 动画。 */
    private void showModelDropdown(View anchor, final TextView val,
                                   final TextView caret, List<String> models) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(Theme.roundOutlined(Theme.panel(), Theme.R_LG, Theme.border(), this));
        panel.setPadding(dp(6), dp(6), dp(6), dp(6));

        // 列表可能很长：外面套一层 ScrollView，超出 320dp 即可滚
        ScrollView scroller = new ScrollView(this);
        scroller.setVerticalScrollBarEnabled(false);
        scroller.addView(panel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final PopupWindow pw = new PopupWindow(this);
        pw.setContentView(scroller);
        pw.setWidth(Math.max(anchor.getWidth(), dp(200)));
        pw.setHeight(Math.min(models.size() * dp(46) + dp(12), dp(320)));
        pw.setBackgroundDrawable(new ColorDrawable(0x00000000));
        pw.setOutsideTouchable(true);
        pw.setFocusable(true);
        if (Build.VERSION.SDK_INT >= 21) pw.setElevation(dp(8));

        final String cur = currentModel();
        for (int i = 0; i < models.size(); i++) {
            final String id = models.get(i);
            boolean on = id.equals(cur);

            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(dp(12), dp(12), dp(12), dp(12));
            if (on) item.setBackground(Theme.round(Theme.surface2(), Theme.R_MD, this));

            TextView name = new TextView(this);
            name.setText(id);
            name.setTextSize(13);
            name.setTextColor(on ? Theme.text() : Theme.text2());
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            item.addView(name, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (on) {
                TextView mk = new TextView(this);
                mk.setText("\u2713");
                mk.setTextSize(13);
                mk.setTextColor(Theme.text());
                mk.setPadding(dp(8), 0, 0, 0);
                item.addView(mk);
            }

            item.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    sp.edit().putString(C.KEY_MODEL, id).apply();
                    pw.dismiss();
                    val.setText(id);
                    val.setAlpha(0f);
                    val.animate().alpha(1f).setDuration(160).start();
                    caret.animate().rotation(0f).setDuration(120).start();
                }
            });
            panel.addView(item, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(46)));
        }

        caret.animate().rotation(180f).setDuration(160).start();
        scroller.setAlpha(0f);
        pw.showAsDropDown(anchor, 0, dp(2));
        scroller.animate().alpha(1f).setDuration(150).start();

        pw.setOnDismissListener(new PopupWindow.OnDismissListener() {
            public void onDismiss() {
                caret.animate().rotation(0f).setDuration(120).start();
            }
        });
    }

    /** 从配置接口读取模型列表（后台线程）。 */
    private void fetchModels(final boolean byUser) {
        final String key = keyValue();
        if (key.length() == 0) {
            if (byUser) toast(Tr.s("请先填写 API Key"));
            rebuildModelHost(true);
            return;
        }
        if (fetching) return;

        fetching = true;
        fetchError = null;
        rebuildModelHost(true);

        final String base = new com.copfire.flint.kernel.SessionStore(SettingsActivity.this)
                .activeBase();
        new Thread(new Runnable() {
            public void run() {
                List<String> got = null;
                String err = null;
                try {
                    got = LlmClient.fetchModels(base, key, SettingsActivity.this);
                } catch (Exception e) {
                    err = e.getMessage();
                    if (err == null || err.length() == 0) err = e.toString();
                }
                final List<String> fm = got;
                final String fe = err;
                runOnUiThread(new Runnable() {
                    public void run() {
                        fetching = false;
                        if (isFinishing()) return;
                        if (fm != null && fm.size() > 0) {
                            saveModels(fm);
                            String cur = currentModel();
                            if (!fm.contains(cur)) {
                                sp.edit().putString(C.KEY_MODEL, fm.get(0)).apply();
                            }
                            fetchError = null;
                            if (byUser) toast(Tr.s("读取到 ") + fm.size() + Tr.s(" 个模型"));
                        } else {
                            fetchError = fe == null ? Tr.s("接口未有返回模型") : fe;
                            if (byUser) toast(Tr.s("读取失败"));
                        }
                        rebuildModelHost(true);
                        refreshValue("__a11y", false);
                    }
                });
            }
        }).start();
    }

    /** 与聊天页模型弹层共用同一份 ModelCache，两边读到的列表始终一致。 */
    private List<String> cachedModels() {
        String base = new com.copfire.flint.kernel.SessionStore(this).activeBase();
        return com.copfire.flint.kernel.ModelCache.get(this, base);
    }

    private void saveModels(List<String> models) {
        String base = new com.copfire.flint.kernel.SessionStore(this).activeBase();
        com.copfire.flint.kernel.ModelCache.put(this, base, models);
    }

    /** 当前模型名（无则空串，界面自己兜底）。 */
    private String currentModel() {
        String m = sp.getString(C.KEY_MODEL, "");
        return m == null ? "" : m;
    }

    private String keyValue() {
        try {
            String kk = new com.copfire.flint.kernel.SessionStore(this).activeKey();
            if (kk != null && kk.length() > 0) return kk;
        } catch (Throwable ignored) {}
        String k = com.copfire.flint.kernel.SecureStore.readKey(sp);
        return k == null ? "" : k.trim();
    }

    // ------------------------------------------------------------ 局部刷新

    /** 只重绘与某个配置项绑定的行，可带轻微上浮淡入。 */
    private void refreshValue(String key, boolean animate) {
        for (int i = 0; i < bound.size(); i++) {
            BoundRow r = bound.get(i);
            if (r.key == null || !r.key.equals(key)) continue;
            String s = r.fmt.get();
            r.view.setText(s == null ? "" : s);
            if (animate) {
                r.view.setAlpha(0f);
                r.view.setTranslationY(-dp(4));
                r.view.animate().alpha(1f).translationY(0).setDuration(180).start();
            }
        }
    }

    // ------------------------------------------------------------ 交互

    // ------------------------------------------------------------ 文件作用域

    /**
     * 作用域行：外壳固定，内部内容可原地重建。
     * 这样权限结果回来后只重绘这一块，不会整页闪。
     */
    private View scopeRow() {
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        scopeShell = shell;
        fillScope(shell);
        return shell;
    }

    private void fillScope(LinearLayout shell) {
        shell.addView(segmentRow(Tr.s("文件作用域"),
                new HintFn() { public String get() { return scopeHintText(); } },
                new ValueIO() {
                    public String get() { return sp.getString(C.KEY_FS_SCOPE, C.SCOPE_WORKSPACE); }
                    public void set(String k) {
                        sp.edit().putString(C.KEY_FS_SCOPE, k).apply();
                    }
                },
                new String[]{C.SCOPE_WORKSPACE, C.SCOPE_DEVICE},
                new String[]{Tr.s("工作区"), Tr.s("全局")},
                new SegmentGuard() {
                    public boolean onPick(String k) {
                        if (C.SCOPE_DEVICE.equals(k) && !hasStorage()) {
                            // 先拿权限，授权后再真正切换（见 onRequestPermissionsResult）
                            pendingDeviceScope = true;
                            requestStorage();
                            return false;
                        }
                        return true;
                    }
                }));
    }

    private void rebuildScopeRow() {
        if (scopeShell == null) return;
        scopeShell.removeAllViews();
        fillScope(scopeShell);
        scopeShell.setAlpha(0f);
        scopeShell.animate().alpha(1f).setDuration(160).start();
    }

    private String scopeHintText() {
        if (C.SCOPE_DEVICE.equals(sp.getString(C.KEY_FS_SCOPE, C.SCOPE_WORKSPACE))) {
            return hasStorage()
                    ? Tr.s("可读写整个设备：/sdcard、/storage 及系统路径")
                    : Tr.s("未获得存储权限，实际仍只能读写工作区");
        }
        return Tr.s("仅限应用私有目录 workspace，越界路径会被直接拒绝");
    }

    private boolean hasStorage() {
        if (Build.VERSION.SDK_INT < 23) return true;
        return checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED
            && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req != REQ_STORAGE) return;
        boolean ok = res != null && res.length > 0;
        if (res != null) {
            for (int i = 0; i < res.length; i++) {
                if (res[i] != android.content.pm.PackageManager.PERMISSION_GRANTED) ok = false;
            }
        }
        if (ok && pendingDeviceScope) {
            pendingDeviceScope = false;
            sp.edit().putString(C.KEY_FS_SCOPE, C.SCOPE_DEVICE).apply();
            toast(Tr.s("已切换到全局模式"));
            rebuildScopeRow();
        } else {
            pendingDeviceScope = false;
            sp.edit().putString(C.KEY_FS_SCOPE, C.SCOPE_WORKSPACE).apply();
            if (!ok) toast(Tr.s("未获得存储权限，已保持工作区模式"));
            rebuildScopeRow();
        }
    }

    /** 换主题需要重绘全部颜色：用淡出→重建→淡入遮盖，避免白闪。 */
    /**
     * 切换主题时用圆形扩散过渡：先截下当前画面，重建新主题后再把旧画面从左上角
     * 收成一个圆（半径由整屏收到 0），视觉上新主题就是从那个角呈半圆扩散开的。
     */
    /**
     * 切换主题：重建界面，并用一层遮罩做「从左上角收拢」的过渡。
     *
     * <p>遮罩优先用旧界面的截图，看起来是旧画面被收走；
     * 截屏失败（硬件加速视图上可能发生）时退回纯色遮罩——动画照旧，绝不因此不切换。
     */
    private void applyThemeReveal() {
        final View content = findViewById(android.R.id.content);
        int w = content == null ? 0 : content.getWidth();
        int h = content == null ? 0 : content.getHeight();

        final int oldBg = Theme.bg();
        android.graphics.Bitmap shot = null;
        if (w > 0 && h > 0) {
            try {
                shot = android.graphics.Bitmap.createBitmap(w, h,
                        android.graphics.Bitmap.Config.ARGB_8888);
                content.draw(new android.graphics.Canvas(shot));
            } catch (Throwable t) {
                shot = null;
            }
        }

        Theme.init(this);
        Theme.applySystemBars(this);
        setContentView(build());

        final android.view.ViewGroup host = findViewById(android.R.id.content);
        if (host == null) return;

        final View overlay;
        if (shot != null) {
            android.widget.ImageView iv = new android.widget.ImageView(this);
            iv.setImageBitmap(shot);
            iv.setScaleType(android.widget.ImageView.ScaleType.FIT_XY);
            overlay = iv;
        } else {
            View v = new View(this);
            v.setBackgroundColor(oldBg);
            overlay = v;
        }
        host.addView(overlay, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        host.post(new Runnable() {
            public void run() {
                int w2 = host.getWidth();
                int h2 = host.getHeight();
                if (w2 <= 0 || h2 <= 0) {
                    try { host.removeView(overlay); } catch (Throwable ignored) {}
                    return;
                }
                float maxR = (float) Math.hypot(w2, h2);
                try {
                    android.animation.Animator a = android.view.ViewAnimationUtils
                            .createCircularReveal(overlay, 0, 0, maxR, 0f);
                    a.setDuration(420);
                    a.setInterpolator(new android.view.animation.DecelerateInterpolator());
                    a.addListener(new android.animation.AnimatorListenerAdapter() {
                        public void onAnimationEnd(android.animation.Animator anim) {
                            try { host.removeView(overlay); } catch (Throwable ignored) {}
                        }
                    });
                    a.start();
                } catch (Throwable t) {
                    // 动画本身不可用时也不要留一块遮罩挡住界面
                    try { host.removeView(overlay); } catch (Throwable ignored) {}
                }
            }
        });
    }

    private void editText(final String label, final String key,
                          final String hint, final boolean numeric) {
        final EditText et = new EditText(this);
        et.setText(sp.getString(key, ""));
        et.setHint(hint);
        et.setTextColor(Theme.text());
        et.setHintTextColor(Theme.caption());
        et.setSingleLine(true);
        if (numeric) et.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);

        new AppDialog.Builder(this)
                .setTitle(label)
                .setView(et)
                .setPositiveButton(Tr.s("保存"), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        String v = et.getText().toString().trim();
                        if (v.length() == 0) sp.edit().remove(key).apply();
                        else sp.edit().putString(key, v).apply();

                        boolean refetch = C.KEY_API_KEY.equals(key) || C.KEY_BASE_URL.equals(key);
                        if (refetch) {
                            // Key / 地址变了，旧模型列表作废
                            sp.edit().remove(K_MODELS_CACHE).apply();
                            fetchError = null;
                            refreshValue(key, true);
                            rebuildModelHost(true);
                            fetchModels(true);   // 填完立即读取，带结果提示
                        } else {
                            refreshValue(key, true);
                        }
                    }
                })
                .setNegativeButton(Tr.s("取消"), null)
                .show();
    }

    private void requestStorage() {
        if (Build.VERSION.SDK_INT < 23) return;
        if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                == android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        requestPermissions(new String[]{
                android.Manifest.permission.READ_EXTERNAL_STORAGE,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE
        }, REQ_STORAGE);
    }

    // ------------------------------------------------------------ 工具


    private static String maskKey(String k) {
        if (k == null || k.length() == 0) return Tr.s("未设置");
        if (k.length() <= 8) return "\u2022\u2022\u2022\u2022";
        return k.substring(0, 4) + "\u2022\u2022\u2022\u2022" + k.substring(k.length() - 4);
    }

    public int dp(float v) { return Theme.dp(this, v); }

    // ------------------------------------------------------------ 检查更新

    /** 检查更新行的右侧文案：检查中 → 本次结果 → 上次检查时间。 */

    private void openUrl(String url) {
        if (url == null || url.length() == 0) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)));
        } catch (Exception e) {
            toast(Tr.s("未有可用的浏览器"));
        }
    }

    /** 本次运行期间的检查结果文案。 */
    private String lastResult = null;

    public void toast(String s) { Snack.show(this, s); }

    /** 在后台线程尝试用 root 开启，回来刷新界面。 */
    private void tryRootEnable() {
        toast(Tr.s("正在尝试…"));
        final Context app = getApplicationContext();
        new Thread(new Runnable() {
            public void run() {
                String err;
                if (!com.copfire.flint.a11y.A11yAdmin.hasRoot()) {
                    err = Tr.s("设备未有 root，这条路走不通。请用系统设置或 ADB 打开。");
                } else {
                    err = com.copfire.flint.a11y.A11yAdmin.enableWithRoot(app);
                }
                final String fe = err;
                runOnUiThread(new Runnable() {
                    public void run() {
                        refreshValue("__a11y", true);
                        refreshA11yHint();
                        toast(fe == null ? Tr.s("已尝试开启，请回到应用看看状态") : fe);
                    }
                });
            }
        }, "a11y-root").start();
    }

    // ------------------------------------------------------------ 插件区

    /** 拿插件管理器：正常情况下主界面已装好，异常情况自己兜一个。 */
    public PluginManager pluginMgr() {
        if (pluginMgr == null) {
            pluginMgr = PluginHub.get();
            if (pluginMgr == null) {
                // 极端情况（直接从设置页冷启动等）：自己建一套，至少能看能改
                pluginMgr = new PluginManager(this, new EventBus(), new ToolRuntime(this));
                pluginMgr.reload();
            }
        }
        return pluginMgr;
    }

    public LinearLayout pluginHost() { return pluginHost; }

    public void rebuildPlugins(boolean animate) {
        if (pluginSection != null) pluginSection.rebuild(animate);
    }

    private void rescanPlugins() {
        PluginManager.Reload r = pluginMgr().rescan();
        rebuildPlugins(false);
        StringBuilder sb = new StringBuilder();
        sb.append(Tr.s("已加载 ")).append(r.enabledCount).append(Tr.s(" 个插件 · "))
          .append(r.toolCount).append(Tr.s(" 个工具"));
        if (r.newCount > 0) sb.append(Tr.s("（新发现 ")).append(r.newCount).append(Tr.s(" 个）"));
        if (!r.errors.isEmpty()) sb.append(" · ").append(r.errors.size()).append(Tr.s(" 个有问题"));
        toast(sb.toString());
    }

    private void showPluginSample() {
        pluginSection.showSample();
    }
}
