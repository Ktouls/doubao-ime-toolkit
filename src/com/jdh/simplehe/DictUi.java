package com.jdh.simplehe;

import android.app.Activity;
import android.app.Dialog;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.HashSet;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * 设置页「自定义词库」卡片 UI：
 * <ul>
 *   <li>导入词表：系统文件选择器（SAF）选 百度/搜狗/手心短语挂接、Rime词库。</li>
 *   <li>编辑码表：弹窗手动编辑 码=位次,词 或 Rime 词 编码（空格分隔），保存后重建词库。</li>
 *   <li>清空词库：删除导入/自定义，恢复默认无词库。</li>
 * </ul>
 */
public final class DictUi {
    private static final int REQ_IMPORT = 0x4A44;
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final HashSet<String> RESULT_HOOKED = new HashSet<>();
    private static volatile Context appCtxStatic;
    private static volatile WeakReference<TextView> statusRef;

    private DictUi() {
    }

    // ================= 设置页卡片 =================

    public static void attachCard(Context ctx, ViewGroup parent, View prev) {
        try {
            if (ctx == null || parent == null) return;
            if (parent.findViewWithTag("jdh_dict_card") != null) return;
            appCtxStatic = ctx.getApplicationContext();
            final float d = ctx.getResources().getDisplayMetrics().density;
            final boolean dark = isDark(ctx);

            LinearLayout card = new LinearLayout(ctx);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setTag("jdh_dict_card");
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(dark ? 0xFF1F1F1F : 0xFFFFFFFF);
            bg.setCornerRadius(16f * d);
            card.setBackground(bg);
            int padH = Math.round(20f * d), padV = Math.round(14f * d);
            card.setPadding(padH, padV, padH, padV);

            TextView title = new TextView(ctx);
            title.setText("自定义词库");
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            title.setTextColor(dark ? 0xFFEDEDED : 0xFF1A1A1A);
            card.addView(title);

            TextView sub = new TextView(ctx);
            sub.setText(DictManager.statusText(ctx));
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            sub.setTextColor(dark ? 0xFF8E8E93 : 0xFF8A8A8A);
            sub.setPadding(0, Math.round(3f * d), 0, 0);
            card.addView(sub);
            statusRef = new WeakReference<>(sub);

            TextView hint = new TextView(ctx);
            hint.setText("导入支持：百度/搜狗/手心短语挂接、Rime词库。");
            hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            hint.setTextColor(dark ? 0xFF7C7C82 : 0xFF9A9A9F);
            hint.setPadding(0, Math.round(2f * d), 0, 0);
            card.addView(hint);

            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, Math.round(8f * d), 0, 0);
            TextView bImport = makeAction(ctx, "导入词表", dark, d);
            TextView bEdit = makeAction(ctx, "编辑码表", dark, d);
            TextView bReset = makeAction(ctx, "清空词库", dark, d);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            blp.rightMargin = Math.round(6f * d);
            row.addView(bImport, blp);
            LinearLayout.LayoutParams blp2 = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            blp2.leftMargin = Math.round(3f * d);
            blp2.rightMargin = Math.round(3f * d);
            row.addView(bEdit, blp2);
            LinearLayout.LayoutParams blp3 = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            blp3.leftMargin = Math.round(6f * d);
            row.addView(bReset, blp3);
            card.addView(row);

            bImport.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Activity act = findActivity(v.getContext());
                    if (act == null) {
                        toastStatic("找不到界面，无法打开文件选择器");
                        return;
                    }
                    try { hookActivityResult(act); } catch (Throwable ignored) { }
                    pickFile(act);
                }
            });
            bEdit.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Activity act = findActivity(v.getContext());
                    if (act == null) {
                        toastStatic("找不到界面");
                        return;
                    }
                    showEditor(act);
                }
            });
            bReset.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Activity act = findActivity(v.getContext());
                    if (act == null) {
                        toastStatic("找不到界面");
                        return;
                    }
                    confirmReset(act);
                }
            });

            if (prev != null && prev.getParent() == parent) {
                int idx = parent.indexOfChild(prev);
                ViewGroup.LayoutParams plp = prev.getLayoutParams();
                if (parent instanceof LinearLayout && plp instanceof LinearLayout.LayoutParams) {
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT);
                    lp.leftMargin = ((LinearLayout.LayoutParams) plp).leftMargin;
                    lp.rightMargin = ((LinearLayout.LayoutParams) plp).rightMargin;
                    lp.topMargin = Math.round(6f * d);
                    lp.bottomMargin = ((LinearLayout.LayoutParams) plp).bottomMargin;
                    parent.addView(card, idx + 1, lp);
                } else {
                    parent.addView(card, idx + 1);
                }
            } else {
                parent.addView(card);
            }
            HeLog.f("ABOUT", "已插入自定义词库卡片");
        } catch (Throwable t) {
            HeLog.f("ERR", "插入自定义词库卡片失败: " + t);
        }
    }

    private static TextView makeAction(Context ctx, String text, boolean dark, float d) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTextColor(dark ? 0xFF6F89F8 : 0xFF4D6DF6);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(0, Math.round(8f * d), 0, Math.round(8f * d));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(dark ? 0xFF262A3D : 0xFFEEF0FF);
        bg.setCornerRadius(8f * d);
        tv.setBackground(bg);
        tv.setClickable(true);
        return tv;
    }

    private static boolean isDark(Context ctx) {
        try {
            return (ctx.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable t) {
            return false;
        }
    }

    private static Activity findActivity(Context ctx) {
        try {
            Context c = ctx;
            for (int i = 0; i < 12 && c != null; i++) {
                if (c instanceof Activity) return (Activity) c;
                if (c instanceof ContextWrapper) c = ((ContextWrapper) c).getBaseContext();
                else break;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static int dialogTheme(Context c) {
        return isDark(c) ? android.R.style.Theme_DeviceDefault_Dialog_Alert
                : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert;
    }

    private static void refreshStatus() {
        try {
            final TextView tv = statusRef == null ? null : statusRef.get();
            if (tv == null) return;
            final Context c = appCtxStatic != null ? appCtxStatic : tv.getContext();
            final String txt = DictManager.statusText(c);
            UI.post(new Runnable() {
                @Override
                public void run() {
                    try { tv.setText(txt); } catch (Throwable ignored) { }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static void toastStatic(final String msg) {
        try {
            UI.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        Context c = appCtxStatic;
                        if (c == null) return;
                        Toast.makeText(c, msg, Toast.LENGTH_LONG).show();
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    // ================= 导入词表 =================

    private static void hookActivityResult(Activity act) {
        try {
            Method m = findMethodInHierarchy(act.getClass(), "onActivityResult",
                    int.class, int.class, Intent.class);
            if (m == null) return;
            String key = m.getDeclaringClass().getName();
            synchronized (RESULT_HOOKED) {
                if (RESULT_HOOKED.contains(key)) return;
                RESULT_HOOKED.add(key);
            }
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args == null || param.args.length < 3) return;
                        int req = (Integer) param.args[0];
                        if (req != REQ_IMPORT) return;
                        int res = (Integer) param.args[1];
                        Object o = param.args[2];
                        if (res != Activity.RESULT_OK || !(o instanceof Intent)) return;
                        Uri uri = ((Intent) o).getData();
                        if (uri != null) startImport(uri);
                    } catch (Throwable t) {
                        HeLog.f("ERR", "onActivityResult 处理失败: " + t);
                    }
                }
            });
            HeLog.f("DICT", "onActivityResult Hook 已安装 " + key);
        } catch (Throwable t) {
            HeLog.f("ERR", "hook onActivityResult 失败: " + t);
        }
    }

    private static Method findMethodInHierarchy(Class<?> cls, String name, Class<?>... types) {
        for (Class<?> k = cls; k != null; k = k.getSuperclass()) {
            try {
                Method m = k.getDeclaredMethod(name, types);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static void pickFile(Activity act) {
        try {
            Intent it = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            it.addCategory(Intent.CATEGORY_OPENABLE);
            it.setType("*/*");
            act.startActivityForResult(it, REQ_IMPORT);
            toastStatic("请选择导入百度/搜狗/手心短语挂接、Rime词库格式。");
        } catch (Throwable t) {
            toastStatic("打开文件选择器失败：" + t.getMessage());
        }
    }

    private static void startImport(final Uri uri) {
        toastStatic("正在读取并生成词库…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Context ctx = appCtxStatic;
                    if (ctx == null) throw new IllegalStateException("context 为空");
                    InputStream in = ctx.getContentResolver().openInputStream(uri);
                    if (in == null) throw new IllegalStateException("无法打开所选文件");
                    byte[] data;
                    try {
                        data = readAll(in);
                    } finally {
                        try { in.close(); } catch (Throwable ignored) { }
                    }
                    String name = fileNameOf(uri);
                    String msg = DictManager.importBase(ctx, data, name);
                    try { CpNative.reloadIfLoaded(); } catch (Throwable ignored) { }
                    toastStatic("已导入 " + name + "：" + msg);
                } catch (Throwable t) {
                    toastStatic("导入失败：" + t.getMessage());
                } finally {
                    refreshStatus();
                }
            }
        }, "jdh-dict-import").start();
    }

    private static String fileNameOf(Uri uri) {
        try {
            String s = uri.getLastPathSegment();
            if (s == null) s = uri.toString();
            int colon = s.lastIndexOf(':');
            if (colon >= 0) s = s.substring(colon + 1);
            int slash = s.lastIndexOf('/');
            if (slash >= 0) s = s.substring(slash + 1);
            return s;
        } catch (Throwable t) {
            return "导入词表";
        }
    }

    // ================= 对话框样式（适配豆包：圆角大卡片、米白/深棕底、蓝字按钮） =================

    private static Dialog makeDialog(Context c, View content) {
        Dialog d = new Dialog(c);
        try { d.requestWindowFeature(Window.FEATURE_NO_TITLE); } catch (Throwable ignored) { }
        d.setContentView(content);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
            w.setGravity(Gravity.CENTER);
        }
        return d;
    }

    private static void showDialogSized(Dialog d) {
        d.show();
        try {
            Window w = d.getWindow();
            if (w != null) {
                w.setLayout(LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
            }
        } catch (Throwable ignored) {
        }
    }

    private static LinearLayout dialogCard(Context c, float d, boolean dark, FrameLayout[] rootOut) {
        FrameLayout root = new FrameLayout(c);
        root.setPadding(Math.round(22f * d), Math.round(6f * d), Math.round(22f * d), Math.round(6f * d));
        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(dark ? 0xFF1F1F1F : 0xFFFFFFFF);
        bg.setCornerRadius(20f * d);
        card.setBackground(bg);
        card.setPadding(Math.round(24f * d), Math.round(20f * d), Math.round(24f * d), Math.round(12f * d));
        root.addView(card, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        rootOut[0] = root;
        return card;
    }

    private static TextView dialogTitle(Context c, float d, boolean dark, String text) {
        TextView tv = new TextView(c);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        tv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        tv.setTextColor(dark ? 0xFFEDEDED : 0xFF1A1A1A);
        return tv;
    }

    private static TextView dialogBody(Context c, float d, boolean dark, String text) {
        TextView tv = new TextView(c);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setTextColor(dark ? 0xFF8E8E93 : 0xFF8A8A8A);
        tv.setLineSpacing(Math.round(3f * d), 1f);
        tv.setPadding(0, Math.round(10f * d), 0, 0);
        return tv;
    }

    private static TextView dialogButton(Context c, float d, String text, int color, boolean bold) {
        TextView tv = new TextView(c);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        int ph = Math.round(16f * d), pv = Math.round(10f * d);
        tv.setPadding(ph, pv, ph, pv);
        tv.setClickable(true);
        return tv;
    }

    private static void addButtonsRow(Context c, float d, LinearLayout card, TextView cancel, TextView ok) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Math.round(4f * d);
        row.addView(cancel);
        View gap = new View(c);
        row.addView(gap, new LinearLayout.LayoutParams(Math.round(6f * d), 1));
        row.addView(ok);
        card.addView(row, lp);
    }

    // ================= 手动编辑码表 =================

    private static void showEditor(final Activity act) {
        try {
            final Context c = act;
            final float d = c.getResources().getDisplayMetrics().density;
            final boolean dark = isDark(c);
            final FrameLayout[] ro = new FrameLayout[1];
            LinearLayout card = dialogCard(c, d, dark, ro);

            card.addView(dialogTitle(c, d, dark, "手动编辑码表"));
            card.addView(dialogBody(c, d, dark,
                    "每行一条，兼容百度/搜狗/手心短语挂接、Rime词库格式。\n"
                            + "例：\n"
                            + "vgrf=1,中国人能飞\n"
                            + "中国人能飞\tvgrf"));

            final EditText et = new EditText(c);
            et.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            et.setTypeface(android.graphics.Typeface.MONOSPACE);
            et.setGravity(Gravity.TOP | Gravity.START);
            et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            et.setTextColor(dark ? 0xFFEDEDED : 0xFF1A1A1A);
            et.setHintTextColor(dark ? 0xFF6C6C70 : 0xFFB0B0B5);
            et.setHint("vgrf=1,中国人能飞");
            et.setText(DictManager.loadCustom(c));
            GradientDrawable ebg = new GradientDrawable();
            ebg.setColor(dark ? 0xFF2C2C2E : 0xFFF5F5F5);
            ebg.setCornerRadius(14f * d);
            et.setBackground(ebg);
            int ep = Math.round(12f * d);
            et.setPadding(ep, ep, ep, ep);
            LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, Math.round(210f * d));
            elp.topMargin = Math.round(14f * d);
            card.addView(et, elp);

            final int gray = dark ? 0xFF8E8E93 : 0xFF8A8A8A;
            final Dialog[] holder = new Dialog[1];
            TextView cancel = dialogButton(c, d, "取消", gray, false);
            TextView save = dialogButton(c, d, "保存", dark ? 0xFF6F89F8 : 0xFF4D6DF6, true);
            cancel.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (holder[0] != null) holder[0].dismiss();
                }
            });
            save.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    String text = et.getText().toString();
                    String err = DictManager.validateCustom(text);
                    if (err != null) {
                        Toast.makeText(c, "格式错误：" + err, Toast.LENGTH_LONG).show();
                        return;
                    }
                    if (holder[0] != null) holder[0].dismiss();
                    toastStatic("正在保存并重建词库…");
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                Context cx = appCtxStatic != null ? appCtxStatic : c.getApplicationContext();
                                String msg = DictManager.saveCustom(cx, text);
                                try { CpNative.reloadIfLoaded(); } catch (Throwable ignored) { }
                                toastStatic("已保存：" + msg);
                            } catch (Throwable t) {
                                toastStatic("保存失败：" + t.getMessage());
                            } finally {
                                refreshStatus();
                            }
                        }
                    }, "jdh-dict-save").start();
                }
            });
            addButtonsRow(c, d, card, cancel, save);
            Dialog dialog = makeDialog(c, ro[0]);
            holder[0] = dialog;
            showDialogSized(dialog);
        } catch (Throwable t) {
            HeLog.f("ERR", "打开编辑码表对话框失败: " + t);
            toastStatic("打开编辑界面失败：" + t.getMessage());
        }
    }

    // ================= 清空词库 =================

    private static void confirmReset(final Activity act) {
        try {
            final Context c = act;
            final float d = c.getResources().getDisplayMetrics().density;
            final boolean dark = isDark(c);
            final FrameLayout[] ro = new FrameLayout[1];
            LinearLayout card = dialogCard(c, d, dark, ro);

            card.addView(dialogTitle(c, d, dark, "清空词库"));
            card.addView(dialogBody(c, d, dark,
                    "会删除导入的词表和手动编辑的自定义条目，回到豆包原生候选。"));

            final Dialog[] holder = new Dialog[1];
            final int gray = dark ? 0xFF8E8E93 : 0xFF8A8A8A;
            TextView cancel = dialogButton(c, d, "取消", gray, false);
            TextView ok = dialogButton(c, d, "清空", dark ? 0xFF6F89F8 : 0xFF4D6DF6, true);
            cancel.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (holder[0] != null) holder[0].dismiss();
                }
            });
            ok.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (holder[0] != null) holder[0].dismiss();
                    toastStatic("正在清空词库…");
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                Context cx = appCtxStatic != null ? appCtxStatic : c.getApplicationContext();
                                DictManager.clearUserDict(cx);
                                try { CpNative.reloadIfLoaded(); } catch (Throwable ignored) { }
                                toastStatic("已清空词库（默认无词库）");
                            } catch (Throwable t) {
                                toastStatic("清空失败：" + t.getMessage());
                            } finally {
                                refreshStatus();
                            }
                        }
                    }, "jdh-dict-reset").start();
                }
            });
            addButtonsRow(c, d, card, cancel, ok);
            Dialog dialog = makeDialog(c, ro[0]);
            holder[0] = dialog;
            showDialogSized(dialog);
        } catch (Throwable t) {
            HeLog.f("ERR", "清空词库确认框失败: " + t);
        }
    }

    // ================= 豆包样式开关（蓝底白钮，自绘） =================

    public interface OnToggle {
        void onToggle(boolean checked);
    }

    public static View makeToggleSwitch(Context ctx, boolean checked, boolean dark, final OnToggle listener) {
        final JdhSwitch sw = new JdhSwitch(ctx, checked, dark);
        sw.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean nc = !sw.checked;
                sw.setCheckedAnimated(nc);
                if (listener != null) listener.onToggle(nc);
            }
        });
        return sw;
    }

    public static final class JdhSwitch extends View {
        final float d;
        final boolean dark;
        boolean checked;
        float anim; // 0=关 1=开
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        JdhSwitch(Context c, boolean checked, boolean dark) {
            super(c);
            this.checked = checked;
            this.dark = dark;
            this.anim = checked ? 1f : 0f;
            this.d = c.getResources().getDisplayMetrics().density;
            setClickable(true);
            setFocusable(true);
        }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            setMeasuredDimension(Math.round(46f * d), Math.round(26f * d));
        }

        void setCheckedAnimated(boolean c) {
            checked = c;
            float target = c ? 1f : 0f;
            if (anim == target) return;
            try {
                ValueAnimator va = ValueAnimator.ofFloat(anim, target);
                va.setDuration(160);
                va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                    @Override
                    public void onAnimationUpdate(ValueAnimator animation) {
                        anim = (Float) animation.getAnimatedValue();
                        invalidate();
                    }
                });
                va.start();
            } catch (Throwable t) {
                anim = target;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float r = h / 2f;
            int trackColor = checked
                    ? (dark ? 0xFF5B79F8 : 0xFF4D6DF6)
                    : (dark ? 0xFF3A3A3C : 0xFFD9D9DE);
            paint.setColor(trackColor);
            canvas.drawRoundRect(0f, 0f, w, h, r, r, paint);
            float thumbR = r - 2.5f * d;
            float minX = r;
            float maxX = w - r;
            float cx = minX + (maxX - minX) * anim;
            paint.setColor(0xFFFFFFFF);
            canvas.drawCircle(cx, r, thumbR, paint);
        }
    }

    // ================= 飞键映射表编辑 =================

    public interface AliasEditorListener {
        void onSave(java.util.List<String[]> pairs);
    }

    public static void showAliasEditor(final android.content.Context ctx,
                                       final java.util.List<String[]> pairs,
                                       final AliasEditorListener listener) {
        try {
            // 必须用 Activity 建 Dialog（Application context 没有 window token，
            // 会报 Unable to add window -- token null is not valid）。
            Activity aliasAct = findActivity(ctx);
            final Context c = aliasAct != null ? aliasAct : ctx;
            final float d = c.getResources().getDisplayMetrics().density;
            final boolean dark = isDark(c);
            final FrameLayout[] ro = new FrameLayout[1];
            LinearLayout card = dialogCard(c, d, dark, ro);

            card.addView(dialogTitle(c, d, dark, "编辑飞键映射"));
            card.addView(dialogBody(c, d, dark,
                    "每行一条，格式：飞键编码=标准编码\n"
                            + "例：\n"
                            + "qo=qia\n"
                            + "xo=xiu\n"
                            + "# 以 # 开头的行会被忽略"));

            final EditText et = new EditText(c);
            et.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            et.setTypeface(android.graphics.Typeface.MONOSPACE);
            et.setGravity(Gravity.TOP | Gravity.START);
            et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            et.setTextColor(dark ? 0xFFEDEDED : 0xFF1A1A1A);
            et.setHintTextColor(dark ? 0xFF6C6C70 : 0xFFB0B0B5);
            et.setHint("qo=qia\nxo=xiu");

            // 加载现有映射
            StringBuilder sb = new StringBuilder();
            if (pairs != null) {
                for (String[] pair : pairs) {
                    if (pair != null && pair.length >= 2) {
                        sb.append(pair[0]).append('=').append(pair[1]).append('\n');
                    }
                }
            }
            et.setText(sb.toString());

            GradientDrawable ebg = new GradientDrawable();
            ebg.setColor(dark ? 0xFF2C2C2E : 0xFFF5F5F5);
            ebg.setCornerRadius(14f * d);
            et.setBackground(ebg);
            int ep = Math.round(12f * d);
            et.setPadding(ep, ep, ep, ep);
            LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, Math.round(210f * d));
            elp.topMargin = Math.round(14f * d);
            card.addView(et, elp);

            final int gray = dark ? 0xFF8E8E93 : 0xFF8A8A8A;
            final Dialog[] holder = new Dialog[1];
            TextView cancel = dialogButton(c, d, "取消", gray, false);
            TextView save = dialogButton(c, d, "保存", dark ? 0xFF6F89F8 : 0xFF4D6DF6, true);
            cancel.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (holder[0] != null) holder[0].dismiss();
                }
            });
            save.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    String text = et.getText().toString();
                    java.util.List<String[]> result = new java.util.ArrayList<>();
                    boolean error = false;
                    for (String line : text.split("\n")) {
                        line = line.trim();
                        if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue;
                        int eq = line.indexOf('=');
                        if (eq <= 0 || eq + 1 >= line.length()) {
                            toastStatic("格式错误：该行缺少 = 或字段为空\n" + line);
                            error = true;
                            break;
                        }
                        String alias = line.substring(0, eq).trim();
                        String std = line.substring(eq + 1).trim();
                        if (alias.isEmpty() || std.isEmpty()) {
                            toastStatic("格式错误：编码为空\n" + line);
                            error = true;
                            break;
                        }
                        result.add(new String[]{alias, std});
                    }
                    if (error) return;
                    if (holder[0] != null) holder[0].dismiss();
                    if (listener != null) listener.onSave(result);
                }
            });
            addButtonsRow(c, d, card, cancel, save);
            Dialog dialog = makeDialog(c, ro[0]);
            holder[0] = dialog;
            showDialogSized(dialog);
        } catch (Throwable t) {
            HeLog.f("ERR", "打开飞键映射编辑对话框失败: " + t);
            toastStatic("打开编辑界面失败：" + t.getMessage());
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(256 * 1024);
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toByteArray();
    }
}
