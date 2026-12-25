package com.wuwa.helper.core;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 锁屏数字键盘解析与自动输入模块（纯 Java，依赖 Android Accessibility API）。
 *
 * <p>流程：
 * <ol>
 *   <li>扫描当前所有窗口的无障碍节点，找出锁屏数字键盘按键
 *       （text 为单个数字 0~9，visible=true、enabled=true，且 clickable=true 或
 *       id 含 password_dial_key）；</li>
 *   <li>解析每个按键 bounds [x1,y1][x2,y2]，计算中心点 (cx, cy)，
 *       建立「数字 → 中心坐标」映射；重复键按 id 含 password_dial_key 优先，
 *       仍冲突则报错，不猜测坐标；</li>
 *   <li>按密码字符串顺序生成点击序列；任一字符缺失即报错，不补全、不改写密码；</li>
 *   <li>逐位派发无障碍点击手势，等待系统响应后点击下一位。</li>
 * </ol>
 *
 * <p>所有坐标均来自当前语义树的 bounds 计算，不含任何硬编码坐标或密码；
 * 密码与点击计划仅保存在内存中，不写入磁盘。
 */
public final class LockScreenKeypad {

    /** 锁屏数字键盘按键的 id 标记。 */
    public static final String KEY_ID_MARK = "password_dial_key";

    private static final int MAX_TREE_DEPTH = 60;
    private static final long TAP_PRESS_MS = 60L;
    private static final long TAP_GAP_MS = 150L;
    private static final long AFTER_LAST_TAP_MS = 350L;
    private static final int SCAN_RETRY_COUNT = 10;
    private static final long SCAN_RETRY_DELAY_MS = 300L;

    private LockScreenKeypad() {
    }

    /** 一个数字键候选节点（供纯逻辑测试与运行时共用）。 */
    public static final class KeyNode {
        public final String digit;
        public final String viewId;
        public final boolean clickable;
        public final boolean focusable;
        public final boolean enabled;
        public final boolean visible;
        public final int left;
        public final int top;
        public final int right;
        public final int bottom;

        public KeyNode(String digit, String viewId, boolean clickable, boolean focusable,
                       boolean enabled, boolean visible,
                       int left, int top, int right, int bottom) {
            this.digit = digit;
            this.viewId = viewId;
            this.clickable = clickable;
            this.focusable = focusable;
            this.enabled = enabled;
            this.visible = visible;
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        public int centerX() {
            return (int) Math.round((left + right) / 2.0);
        }

        public int centerY() {
            return (int) Math.round((top + bottom) / 2.0);
        }

        public boolean hasDialKeyId() {
            return viewId != null && viewId.contains(KEY_ID_MARK);
        }
    }

    /** 一次点击动作：数字与其中心坐标。 */
    public static final class Tap {
        public final String digit;
        public final int x;
        public final int y;

        public Tap(String digit, int x, int y) {
            this.digit = digit;
            this.x = x;
            this.y = y;
        }
    }

    /** 解析结果：ok() 为 true 时 keyMap / taps 有效，否则 error 为失败原因。 */
    public static final class Plan {
        public final String password;
        /** 数字 → {cx, cy}，按 0~9 顺序。 */
        public final Map<String, int[]> keyMap;
        public final List<Tap> taps;
        public final String error;

        Plan(String password, Map<String, int[]> keyMap, List<Tap> taps, String error) {
            this.password = password;
            this.keyMap = keyMap;
            this.taps = taps;
            this.error = error;
        }

        public boolean ok() {
            return error == null;
        }

        /** 按约定格式输出 JSON（仅内存使用，不要写入磁盘，含明文密码）。 */
        public String toJson() {
            StringBuilder sb = new StringBuilder();
            sb.append("{\"key_map\":{");
            boolean first = true;
            for (Map.Entry<String, int[]> e : keyMap.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append('"').append(e.getKey()).append("\":[")
                        .append(e.getValue()[0]).append(',').append(e.getValue()[1]).append(']');
            }
            sb.append("},\"password\":\"").append(jsonEscape(password == null ? "" : password)).append("\"");
            sb.append(",\"tap_sequence\":[");
            for (int i = 0; i < taps.size(); i++) {
                if (i > 0) sb.append(',');
                Tap t = taps.get(i);
                sb.append("{\"digit\":\"").append(t.digit).append("\",\"x\":")
                        .append(t.x).append(",\"y\":").append(t.y).append('}');
            }
            sb.append("],\"status\":\"").append(ok() ? "ok" : "error")
                    .append("\",\"error\":\"")
                    .append(jsonEscape(error == null ? "" : error)).append("\"}");
            return sb.toString();
        }
    }

    /** 自动输入回调（主线程）。 */
    public interface Callback {
        void onSuccess(Plan plan);

        void onFailure(String reason);
    }

    /**
     * 延迟后在锁屏数字键盘上输入密码。
     *
     * @param service   无障碍服务
     * @param password  明文数字密码（可变、可为任意长度/重复数字）
     * @param delayMs   开始前的等待时间，留出锁屏时间
     * @param callback  结果回调（主线程）
     */
    public static void enterPin(final AccessibilityService service, final String password,
                                long delayMs, final Callback callback) {
        final Handler handler = new Handler(Looper.getMainLooper());
        if (service == null) {
            callback.onFailure("无障碍服务未连接");
            return;
        }
        if (password == null || password.isEmpty()) {
            callback.onFailure("密码为空");
            return;
        }
        for (int i = 0; i < password.length(); i++) {
            if (!isDigit(password.charAt(i))) {
                callback.onFailure("仅支持数字密码");
                return;
            }
        }
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                attempt(service, password, handler, callback, SCAN_RETRY_COUNT);
            }
        }, delayMs);
    }

    private static void attempt(final AccessibilityService service, final String password,
                                final Handler handler, final Callback callback, final int retriesLeft) {
        List<KeyNode> nodes = scan(service);
        final Plan plan = plan(nodes, password);
        if (plan.ok()) {
            tapStep(service, plan, handler, callback, 0);
            return;
        }
        // 刚锁屏时键盘可能尚未出现：仅在完全没有按键时重试，其它错误立即返回
        if (retriesLeft > 0 && plan.keyMap.isEmpty()) {
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    attempt(service, password, handler, callback, retriesLeft - 1);
                }
            }, SCAN_RETRY_DELAY_MS);
            return;
        }
        callback.onFailure(plan.error);
    }

    private static void tapStep(final AccessibilityService service, final Plan plan,
                                final Handler handler, final Callback callback, final int index) {
        if (index >= plan.taps.size()) {
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    callback.onSuccess(plan);
                }
            }, AFTER_LAST_TAP_MS);
            return;
        }
        final Tap tap = plan.taps.get(index);
        Path path = new Path();
        path.moveTo(tap.x, tap.y);
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, TAP_PRESS_MS);
        GestureDescription gesture = new GestureDescription.Builder().addStroke(stroke).build();
        boolean dispatched = service.dispatchGesture(gesture, new AccessibilityService.GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        tapStep(service, plan, handler, callback, index + 1);
                    }
                }, TAP_GAP_MS);
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                callback.onFailure("手势被取消（第 " + (index + 1) + " 次点击）");
            }
        }, handler);
        if (!dispatched) {
            callback.onFailure("手势派发失败（第 " + (index + 1) + " 次点击）");
        }
    }

    /** 从当前所有窗口采集文本为单个数字的节点（不预过滤，过滤交给 plan）。 */
    public static List<KeyNode> scan(AccessibilityService service) {
        List<KeyNode> out = new ArrayList<>();
        if (service == null) return out;
        List<AccessibilityWindowInfo> windows = service.getWindows();
        if (windows == null) return out;
        for (AccessibilityWindowInfo window : windows) {
            if (window == null) continue;
            AccessibilityNodeInfo root = window.getRoot();
            if (root == null) continue;
            try {
                collect(root, out, 0);
            } finally {
                root.recycle();
            }
        }
        return out;
    }

    private static void collect(AccessibilityNodeInfo node, List<KeyNode> out, int depth) {
        if (node == null || depth > MAX_TREE_DEPTH) return;
        CharSequence textCs = node.getText();
        String text = textCs == null ? null : textCs.toString();
        if (text != null && text.length() == 1 && isDigit(text.charAt(0))) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            out.add(new KeyNode(
                    text,
                    node.getViewIdResourceName(),
                    node.isClickable(),
                    node.isFocusable(),
                    node.isEnabled(),
                    node.isVisibleToUser(),
                    r.left, r.top, r.right, r.bottom));
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            try {
                collect(child, out, depth + 1);
            } finally {
                child.recycle();
            }
        }
    }

    /**
     * 纯逻辑：根据数字键候选与密码生成点击计划。不硬编码任何坐标或密码。
     */
    public static Plan plan(List<KeyNode> nodes, String password) {
        if (password == null || password.isEmpty()) {
            return fail(password, "密码为空");
        }
        for (int i = 0; i < password.length(); i++) {
            if (!isDigit(password.charAt(i))) {
                return fail(password, "仅支持数字密码");
            }
        }
        Map<String, List<KeyNode>> byDigit = new LinkedHashMap<>();
        if (nodes != null) {
            for (KeyNode n : nodes) {
                if (!isCandidate(n)) continue;
                List<KeyNode> list = byDigit.get(n.digit);
                if (list == null) {
                    list = new ArrayList<>();
                    byDigit.put(n.digit, list);
                }
                list.add(n);
            }
        }
        Map<String, int[]> keyMap = new TreeMap<>();
        for (int d = 0; d <= 9; d++) {
            String digit = String.valueOf(d);
            List<KeyNode> list = byDigit.get(digit);
            if (list == null || list.isEmpty()) continue;
            KeyNode chosen = choose(digit, list);
            if (chosen == null) {
                return fail(password, "重复数字键冲突: " + digit);
            }
            keyMap.put(digit, new int[]{chosen.centerX(), chosen.centerY()});
        }
        if (keyMap.isEmpty()) {
            return fail(password, "未找到数字键盘（请确认锁屏密码键盘已显示）");
        }
        List<Tap> taps = new ArrayList<>();
        for (int i = 0; i < password.length(); i++) {
            String digit = String.valueOf(password.charAt(i));
            int[] c = keyMap.get(digit);
            if (c == null) {
                return fail(password, "缺少数字键: " + digit);
            }
            taps.add(new Tap(digit, c[0], c[1]));
        }
        return new Plan(password, keyMap, taps, null);
    }

    /** 触发条件：单数字、可见、可用，clickable 或 id 含 password_dial_key，bounds 有效。 */
    private static boolean isCandidate(KeyNode n) {
        if (n == null || n.digit == null || n.digit.length() != 1) return false;
        if (!isDigit(n.digit.charAt(0))) return false;
        if (!n.visible || !n.enabled) return false;
        if (!n.hasDialKeyId() && !n.clickable) return false;
        return n.right > n.left && n.bottom > n.top;
    }

    /**
     * 同一数字出现多个候选：优先 id 含 password_dial_key 的节点；
     * 若仍多个则要求中心点一致，否则判为冲突返回 null。
     */
    private static KeyNode choose(String digit, List<KeyNode> list) {
        List<KeyNode> dial = new ArrayList<>();
        for (KeyNode n : list) {
            if (n.hasDialKeyId()) dial.add(n);
        }
        List<KeyNode> pool = dial.isEmpty() ? list : dial;
        KeyNode first = pool.get(0);
        for (int i = 1; i < pool.size(); i++) {
            KeyNode other = pool.get(i);
            if (other.centerX() != first.centerX() || other.centerY() != first.centerY()) {
                return null;
            }
        }
        return first;
    }

    private static Plan fail(String password, String error) {
        return new Plan(password, new TreeMap<String, int[]>(), new ArrayList<Tap>(), error);
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static String jsonEscape(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default: sb.append(c);
            }
        }
        return sb.toString();
    }
}
