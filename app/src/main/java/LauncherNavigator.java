package com.wuwa.helper.core;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ContentValues;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 桌面页识别与「鸣潮」图标自动定位模块（纯 Java，依赖 Android Accessibility API）。
 *
 * <p>工作流程：
 * <ol>
 *   <li>从当前焦点窗口 bounds 取 screenWidth / screenHeight，不硬编码任何分辨率；</li>
 *   <li>在 com.android.launcher 的 {@code com.android.launcher:id/workspace} 下，
 *       按 children 顺序取得全部桌面页（第 1 页、第 2 页……即从左到右）；</li>
 *   <li>按「页面 bounds 与屏幕 [0, screenWidth] 的相交宽度」判断当前页：
 *       visible=true 且相交 &gt; 50% 屏幕宽度的页面为当前页；否则取相交最大的页面。
 *       该算法天然兼容离屏页被裁剪为 right &lt; left 或负数的情形；</li>
 *   <li>在全部页面的子树中精确匹配 text 或 desc 等于「鸣潮」的节点，
 *       优先 clickable / focusable / visible 的图标；</li>
 *   <li>按目标页与当前页的先后顺序，用无障碍手势左滑或右滑，等待过渡后重新抓树复判；</li>
 *   <li>目标可见后计算其屏幕中心坐标，导出 JSON 报告到指定目录，并用手势点击该中心。</li>
 * </ol>
 *
 * <p>注意：离屏页节点的 bounds 是相对偏移后的裁剪坐标，不能直接作为点击坐标；
 * 必须滑到目标页后重新采集语义树再取中心坐标。
 */
public final class LauncherNavigator {

    public static final String LAUNCHER_PACKAGE = "com.android.launcher";
    public static final String WORKSPACE_ID = "com.android.launcher:id/workspace";
    public static final String TARGET_TEXT = "鸣潮";

    private static final String TAG = "LauncherNavigator";
    private static final int MAX_SWIPES = 10;
    private static final int MAX_TREE_DEPTH = 60;
    private static final long SWIPE_DURATION_MS = 320L;
    private static final long CLICK_DURATION_MS = 90L;
    private static final long SETTLE_DELAY_MS = 700L;

    private final AccessibilityService service;
    private final File exportDir;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Callback callback;
    private int swipeCount;

    private LauncherNavigator(AccessibilityService service, File exportDir, Callback callback) {
        this.service = service;
        this.exportDir = exportDir;
        this.callback = callback;
    }

    /** 默认导出目录：Download/WuwaHelper。 */
    public static File defaultExportDir() {
        return new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), "WuwaHelper");
    }

    /** 启动一次定位流程；所有手势与回调均在主线程执行，不阻塞调用方。 */
    public static void locateAndLaunch(AccessibilityService service, File exportDir,
                                       Callback callback) {
        File dir = exportDir != null ? exportDir : defaultExportDir();
        new LauncherNavigator(service, dir, callback).start();
    }

    public interface Callback {
        void onSuccess(Result result);

        void onFailure(String reason);
    }

    public enum Direction {
        NONE,       // 无法决策
        SWIPE_LEFT, // 手指向左滑，进入右侧页面
        SWIPE_RIGHT,// 手指向右滑，进入左侧页面
        READY       // 目标已在当前页且可见
    }

    /** 纯 Java 坐标盒子，便于脱离 Android 环境做单元测试。 */
    public static final class Bounds {
        public final int left;
        public final int top;
        public final int right;
        public final int bottom;

        public Bounds(int left, int top, int right, int bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        public static Bounds from(Rect r) {
            return new Bounds(r.left, r.top, r.right, r.bottom);
        }

        /** 与屏幕 [0, screenWidth] 的相交宽度；right < left 的异常裁剪自然归零。 */
        public int overlapWithScreen(int screenWidth) {
            return Math.max(0, Math.min(right, screenWidth) - Math.max(left, 0));
        }

        public boolean valid() {
            return right > left && bottom > top;
        }

        public int centerX() {
            return (left + right) / 2;
        }

        public int centerY() {
            return (top + bottom) / 2;
        }

        @Override
        public String toString() {
            return "[" + left + "," + top + "][" + right + "," + bottom + "]";
        }
    }

    /** 语义树节点的不可变快照（不持有 AccessibilityNodeInfo 引用，避免 recycle 后悬空）。 */
    public static final class NodeModel {
        public final String text;
        public final String desc;
        public final String viewId;
        public final String pkg;
        public final String className;
        public final Bounds bounds;
        public final boolean clickable;
        public final boolean focusable;
        public final boolean visible;
        public final int depth;

        public NodeModel(String text, String desc, String viewId, String pkg, String className,
                         Bounds bounds, boolean clickable, boolean focusable, boolean visible,
                         int depth) {
            this.text = text;
            this.desc = desc;
            this.viewId = viewId;
            this.pkg = pkg;
            this.className = className;
            this.bounds = bounds;
            this.clickable = clickable;
            this.focusable = focusable;
            this.visible = visible;
            this.depth = depth;
        }
    }

    /** workspace 的一个直接子页面，pageIndex 从 1 开始（按 children 顺序即从左到右）。 */
    public static final class PageModel {
        public final int pageIndex;
        public final Bounds bounds;
        public final boolean visible;
        public final List<NodeModel> descendants = new ArrayList<>();
        public int overlapWidth;

        public PageModel(int pageIndex, Bounds bounds, boolean visible) {
            this.pageIndex = pageIndex;
            this.bounds = bounds;
            this.visible = visible;
        }
    }

    /** 一次完整采集的结果。 */
    public static final class Snapshot {
        public final int screenWidth;
        public final int screenHeight;
        public final Bounds workspaceBounds;
        public final List<PageModel> pages;

        public Snapshot(int screenWidth, int screenHeight, Bounds workspaceBounds,
                        List<PageModel> pages) {
            this.screenWidth = screenWidth;
            this.screenHeight = screenHeight;
            this.workspaceBounds = workspaceBounds;
            this.pages = pages;
        }
    }

    /** 纯逻辑分析结论。 */
    public static final class Analysis {
        public final int screenWidth;
        public final int screenHeight;
        public final int currentPage;      // 1-based，0 表示无
        public final int currentOverlap;   // 当前页与屏幕的相交宽度
        public final int targetPage;       // 1-based，0 表示未找到
        public final NodeModel target;     // null 表示未找到
        public final Direction direction;
        public final String error;         // null 表示正常

        private Analysis(int screenWidth, int screenHeight, int currentPage, int currentOverlap,
                         int targetPage, NodeModel target, Direction direction, String error) {
            this.screenWidth = screenWidth;
            this.screenHeight = screenHeight;
            this.currentPage = currentPage;
            this.currentOverlap = currentOverlap;
            this.targetPage = targetPage;
            this.target = target;
            this.direction = direction;
            this.error = error;
        }
    }

    /** 最终执行结果。 */
    public static final class Result {
        public final int screenWidth;
        public final int screenHeight;
        public final int currentPage;
        public final int targetPage;
        public final int swipeCount;
        public final int centerX;
        public final int centerY;
        public final Bounds targetBounds;
        public final String exportPath;
        public final boolean clicked;

        Result(int screenWidth, int screenHeight, int currentPage, int targetPage, int swipeCount,
               int centerX, int centerY, Bounds targetBounds, String exportPath, boolean clicked) {
            this.screenWidth = screenWidth;
            this.screenHeight = screenHeight;
            this.currentPage = currentPage;
            this.targetPage = targetPage;
            this.swipeCount = swipeCount;
            this.centerX = centerX;
            this.centerY = centerY;
            this.targetBounds = targetBounds;
            this.exportPath = exportPath;
            this.clicked = clicked;
        }

        @Override
        public String toString() {
            return "Result{screen=" + screenWidth + "x" + screenHeight
                    + ", currentPage=" + currentPage + ", targetPage=" + targetPage
                    + ", swipes=" + swipeCount + ", center=(" + centerX + "," + centerY + ")"
                    + ", bounds=" + targetBounds + ", export=" + exportPath + "}";
        }
    }

    // ------------------------------------------------------------------
    // 纯核心算法：可脱离 Android 运行时直接单元测试
    // ------------------------------------------------------------------

    /**
     * 判断当前页、在全部页面查找目标、决定滑动方向。
     *
     * @param screenWidth  焦点窗口宽度（focusedWindow.bounds.right）
     * @param screenHeight 焦点窗口高度（focusedWindow.bounds.bottom）
     * @param pages        workspace 的直接子页面，按 children 顺序
     */
    public static Analysis analyze(int screenWidth, int screenHeight, List<PageModel> pages) {
        if (screenWidth <= 0 || screenHeight <= 0) {
            return new Analysis(screenWidth, screenHeight, 0, 0, 0, null, Direction.NONE,
                    "无法获取有效的焦点窗口宽高");
        }
        if (pages == null || pages.isEmpty()) {
            return new Analysis(screenWidth, screenHeight, 0, 0, 0, null, Direction.NONE,
                    "未找到桌面 workspace 页面");
        }

        // 1) 当前页：visible 且相交宽度 > 50% 屏幕宽度；否则取相交最大者。
        PageModel current = null;
        int bestOverlap = -1;
        for (PageModel page : pages) {
            page.overlapWidth = page.bounds.overlapWithScreen(screenWidth);
            if (page.visible && page.overlapWidth > screenWidth / 2.0f
                    && page.overlapWidth > bestOverlap) {
                bestOverlap = page.overlapWidth;
                current = page;
            }
        }
        if (current == null) {
            bestOverlap = -1;
            for (PageModel page : pages) {
                if (page.overlapWidth > bestOverlap) {
                    bestOverlap = page.overlapWidth;
                    current = page;
                }
            }
        }

        // 2) 全页查找「鸣潮」，优先 clickable / focusable / visible 的图标节点。
        PageModel targetPageModel = null;
        NodeModel bestTarget = null;
        int bestScore = Integer.MIN_VALUE;
        for (PageModel page : pages) {
            for (NodeModel node : page.descendants) {
                if (!matchesTarget(node)) continue;
                int score = priority(node);
                if (score > bestScore) {
                    bestScore = score;
                    bestTarget = node;
                    targetPageModel = page;
                }
            }
        }
        if (bestTarget == null) {
            return new Analysis(screenWidth, screenHeight, current.pageIndex,
                    current.overlapWidth, 0, null, Direction.NONE,
                    "在桌面 workspace 中未找到精确匹配「" + TARGET_TEXT + "」的图标");
        }

        int targetPage = targetPageModel.pageIndex;
        Direction direction;
        if (targetPage == current.pageIndex) {
            boolean targetVisible = bestTarget.visible
                    && bestTarget.bounds.valid()
                    && bestTarget.bounds.overlapWithScreen(screenWidth) > 0;
            direction = targetVisible ? Direction.READY : Direction.NONE;
        } else if (targetPage < current.pageIndex) {
            direction = Direction.SWIPE_RIGHT;
        } else {
            direction = Direction.SWIPE_LEFT;
        }

        return new Analysis(screenWidth, screenHeight, current.pageIndex,
                current.overlapWidth, targetPage, bestTarget, direction, null);
    }

    /** text 或 desc 精确等于「鸣潮」；「云•鸣潮」「鸣潮助手」等均不匹配。 */
    private static boolean matchesTarget(NodeModel node) {
        return TARGET_TEXT.equals(trim(node.text)) || TARGET_TEXT.equals(trim(node.desc));
    }

    private static int priority(NodeModel node) {
        return (node.visible ? 8 : 0) + (node.clickable ? 4 : 0) + (node.focusable ? 2 : 0);
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    // ------------------------------------------------------------------
    // 无障碍树采集
    // ------------------------------------------------------------------

    /** 从焦点窗口采集屏幕尺寸、workspace 及其全部页面子树。 */
    public static Snapshot captureSnapshot(AccessibilityService service) {
        AccessibilityWindowInfo focused = null;
        List<AccessibilityWindowInfo> windows = service.getWindows();
        if (windows != null) {
            for (AccessibilityWindowInfo window : windows) {
                if (window != null && window.isFocused()) {
                    focused = window;
                    break;
                }
            }
        }
        AccessibilityNodeInfo root = focused != null
                ? focused.getRoot() : service.getRootInActiveWindow();
        Rect windowRect = new Rect();
        if (focused != null) {
            focused.getBoundsInScreen(windowRect);
        } else if (root != null) {
            root.getBoundsInScreen(windowRect);
        }
        // 按要求：screenWidth = focusedWindow.bounds.right，screenHeight = focusedWindow.bounds.bottom
        int screenWidth = windowRect.right;
        int screenHeight = windowRect.bottom;

        if (root == null) {
            return new Snapshot(screenWidth, screenHeight, null, new ArrayList<>());
        }
        AccessibilityNodeInfo workspace = null;
        try {
            workspace = findWorkspace(root);
            if (workspace == null) {
                return new Snapshot(screenWidth, screenHeight, null, new ArrayList<>());
            }
            Rect wsRect = new Rect();
            workspace.getBoundsInScreen(wsRect);
            Bounds workspaceBounds = Bounds.from(wsRect);

            List<PageModel> pages = new ArrayList<>();
            int childCount = workspace.getChildCount();
            for (int i = 0; i < childCount; i++) {
                AccessibilityNodeInfo pageNode = workspace.getChild(i);
                if (pageNode == null) continue;
                try {
                    Rect pageRect = new Rect();
                    pageNode.getBoundsInScreen(pageRect);
                    PageModel page = new PageModel(i + 1, Bounds.from(pageRect),
                            pageNode.isVisibleToUser());
                    collectDescendants(pageNode, page.descendants, 0);
                    pages.add(page);
                } finally {
                    pageNode.recycle();
                }
            }
            return new Snapshot(screenWidth, screenHeight, workspaceBounds, pages);
        } finally {
            if (workspace != null && workspace != root) workspace.recycle();
            root.recycle();
        }
    }

    private static boolean isWorkspace(AccessibilityNodeInfo node) {
        return LAUNCHER_PACKAGE.equals(trim(node.getPackageName()))
                && WORKSPACE_ID.equals(trim(node.getViewIdResourceName()));
    }

    private static String trim(CharSequence s) {
        return s == null ? "" : s.toString().trim();
    }

    private static AccessibilityNodeInfo findWorkspace(AccessibilityNodeInfo node) {
        if (node == null || isWorkspace(node)) return node;
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            AccessibilityNodeInfo hit = findWorkspace(child);
            if (hit != null) return hit;
            child.recycle();
        }
        return null;
    }

    /** 递归把页面子树转为纯 POJO；页面自身也作为第一个节点存入。 */
    private static void collectDescendants(AccessibilityNodeInfo node, List<NodeModel> out,
                                           int depth) {
        if (node == null || depth > MAX_TREE_DEPTH) return;
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        out.add(new NodeModel(
                node.getText() == null ? null : node.getText().toString(),
                node.getContentDescription() == null ? null
                        : node.getContentDescription().toString(),
                node.getViewIdResourceName(),
                node.getPackageName() == null ? null : node.getPackageName().toString(),
                node.getClassName() == null ? null : node.getClassName().toString(),
                Bounds.from(r),
                node.isClickable(),
                node.isFocusable(),
                node.isVisibleToUser(),
                depth
        ));
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            try {
                collectDescendants(child, out, depth + 1);
            } finally {
                child.recycle();
            }
        }
    }

    // ------------------------------------------------------------------
    // 状态机：滑动 → 复判 → 导出 → 点击
    // ------------------------------------------------------------------

    private void start() {
        handler.post(this::step);
    }

    private void step() {
        if (swipeCount > MAX_SWIPES) {
            fail("滑动 " + MAX_SWIPES + " 次仍未定位到「" + TARGET_TEXT + "」，已中止");
            return;
        }
        Snapshot snapshot;
        Analysis analysis;
        try {
            snapshot = captureSnapshot(service);
            analysis = analyze(snapshot.screenWidth, snapshot.screenHeight, snapshot.pages);
        } catch (Exception e) {
            fail("采集语义树失败：" + e.getMessage());
            return;
        }
        if (analysis.error != null) {
            fail(analysis.error);
            return;
        }

        if (analysis.direction == Direction.READY) {
            int cx = analysis.target.bounds.centerX();
            int cy = analysis.target.bounds.centerY();
            if (cx < 0 || cx >= analysis.screenWidth || cy < 0 || cy >= analysis.screenHeight) {
                fail("目标中心坐标超出屏幕范围：(" + cx + "," + cy + ")");
                return;
            }
            String exportPath;
            try {
                exportPath = exportReport(snapshot, analysis, cx, cy);
            } catch (Exception e) {
                fail("导出坐标失败：" + e.getMessage());
                return;
            }
            final int finalCx = cx;
            final int finalCy = cy;
            final String finalPath = exportPath;
            final Analysis finalAnalysis = analysis;
            clickAt(service, cx, cy, clicked ->
                    callback.onSuccess(new Result(
                            analysis.screenWidth, analysis.screenHeight,
                            analysis.currentPage, analysis.targetPage, swipeCount,
                            finalCx, finalCy, analysis.target.bounds, finalPath, clicked)));
            android.util.Log.i(TAG, "定位完成：" + finalAnalysis.targetPage + " 页，中心=("
                    + finalCx + "," + finalCy + ")，导出=" + finalPath);
            return;
        }

        if (analysis.direction == Direction.SWIPE_LEFT
                || analysis.direction == Direction.SWIPE_RIGHT) {
            boolean right = analysis.direction == Direction.SWIPE_RIGHT;
            swipeCount++;
            performSwipe(snapshot, analysis, right, () ->
                    handler.postDelayed(this::step, SETTLE_DELAY_MS));
            return;
        }

        fail("目标「" + TARGET_TEXT + "」在第 " + analysis.targetPage
                + " 页，但当前未处于可见状态，请重试");
    }

    private void performSwipe(Snapshot snapshot, Analysis analysis, boolean right,
                              Runnable onSettled) {
        int w = snapshot.screenWidth;
        int h = snapshot.screenHeight;
        // 纵向取当前页（或 workspace）的垂直中点，避开状态栏与底部 dock
        float y;
        if (analysis.currentPage > 0 && analysis.currentPage <= snapshot.pages.size()) {
            Bounds pageBounds = snapshot.pages.get(analysis.currentPage - 1).bounds;
            y = (pageBounds.top + pageBounds.bottom) / 2f;
        } else if (snapshot.workspaceBounds != null) {
            y = (snapshot.workspaceBounds.top + snapshot.workspaceBounds.bottom) / 2f;
        } else {
            y = h / 2f;
        }
        y = clamp(y, 100f, h - 100f);

        float startX = right ? w * 0.18f : w * 0.82f;
        float endX = right ? w * 0.82f : w * 0.18f;
        Path path = new Path();
        path.moveTo(startX, y);
        path.lineTo(endX, y);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, SWIPE_DURATION_MS))
                .build();
        service.dispatchGesture(gesture, new AccessibilityService.GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                onSettled.run();
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                fail("滑动手势被取消");
            }
        }, handler);
    }

    private void clickAt(AccessibilityService service, int x, int y,
                         java.util.function.Consumer<Boolean> onDone) {
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, CLICK_DURATION_MS))
                .build();
        service.dispatchGesture(gesture, new AccessibilityService.GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                onDone.accept(true);
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                onDone.accept(false);
            }
        }, handler);
    }

    private void fail(String reason) {
        android.util.Log.w(TAG, reason);
        callback.onFailure(reason);
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    // ------------------------------------------------------------------
    // 导出 JSON 到指定目录
    // ------------------------------------------------------------------

    private String exportReport(Snapshot snapshot, Analysis analysis, int cx, int cy)
            throws Exception {
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(new Date());
        String fileName = "wuwa_locate_" + stamp + ".json";
        JSONObject json = new JSONObject();
        json.put("timestamp", stamp);
        json.put("target", TARGET_TEXT);
        json.put("screenWidth", snapshot.screenWidth);
        json.put("screenHeight", snapshot.screenHeight);
        json.put("currentPage", analysis.currentPage);
        json.put("targetPage", analysis.targetPage);
        json.put("swipeCount", swipeCount);
        json.put("centerX", cx);
        json.put("centerY", cy);
        json.put("click", true);

        JSONObject bounds = new JSONObject();
        bounds.put("left", analysis.target.bounds.left);
        bounds.put("top", analysis.target.bounds.top);
        bounds.put("right", analysis.target.bounds.right);
        bounds.put("bottom", analysis.target.bounds.bottom);
        json.put("targetBounds", bounds);

        JSONArray pages = new JSONArray();
        for (PageModel page : snapshot.pages) {
            JSONObject p = new JSONObject();
            p.put("pageIndex", page.pageIndex);
            p.put("visible", page.visible);
            p.put("overlapWidth", page.overlapWidth);
            p.put("bounds", page.bounds.toString());
            pages.put(p);
        }
        json.put("pages", pages);

        byte[] data = json.toString(2).getBytes(StandardCharsets.UTF_8);
        // 优先写入调用方指定的目录
        if (exportDir != null) {
            try {
                if (!exportDir.exists() && !exportDir.mkdirs()) {
                    throw new IOException("无法创建目录 " + exportDir);
                }
                File file = new File(exportDir, fileName);
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(data);
                }
                return file.getAbsolutePath();
            } catch (IOException ignored) {
                // Android 10+ 分区存储可能拒绝公共目录直写，回退 MediaStore
            }
        }
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
        values.put(MediaStore.Downloads.MIME_TYPE, "application/json");
        String subDir = Environment.DIRECTORY_DOWNLOADS + "/WuwaHelper";
        values.put(MediaStore.Downloads.RELATIVE_PATH, subDir);
        android.net.Uri uri = service.getContentResolver()
                .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("无法创建导出文件");
        try (java.io.OutputStream out = service.getContentResolver().openOutputStream(uri)) {
            if (out == null) throw new IOException("无法写入导出文件");
            out.write(data);
        }
        return subDir + "/" + fileName;
    }
}
