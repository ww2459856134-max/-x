package top.bogey.touch_tool.ui.blueprint;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ComposePathEffect;
import android.graphics.CornerPathEffect;
import android.graphics.DashPathEffect;
import android.graphics.LightingColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Point;
import android.graphics.PointF;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.util.Log;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.Action;
import top.bogey.touch_tool.bean.action.ActionInfo;
import top.bogey.touch_tool.bean.action.parent.SyncAction;
import top.bogey.touch_tool.bean.action.variable.GetOrSetVariableAction;
import top.bogey.touch_tool.bean.action.variable.GetVariableAction;
import top.bogey.touch_tool.bean.action.variable.SetVariableAction;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.PinInfo;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_execute.PinExecute;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.bean.save.task.TaskSaveListener;
import top.bogey.touch_tool.bean.save.task.TaskSaver;
import top.bogey.touch_tool.bean.save.variable.VariableSaveListener;
import top.bogey.touch_tool.bean.save.variable.VariableSaver;
import top.bogey.touch_tool.bean.other.run.RunResultSaver;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.bean.task.Variable;
import top.bogey.touch_tool.ui.blueprint.card.ActionCard;
import top.bogey.touch_tool.ui.blueprint.card.ShowTextActionCard;
import top.bogey.touch_tool.ui.blueprint.pin.PinCachedView;
import top.bogey.touch_tool.ui.blueprint.pin.PinView;
import top.bogey.touch_tool.ui.blueprint.pin.PinValuePopup;
import top.bogey.touch_tool.ui.blueprint.selecter.select_action.ActionRecommend;
import top.bogey.touch_tool.ui.blueprint.selecter.select_action.SelectActionByPinDialog;
import top.bogey.touch_tool.ui.blueprint.selecter.select_action.SelectActionDialog;
import top.bogey.touch_tool.utils.DisplayUtil;

public class CardLayoutView extends FrameLayout implements TaskSaveListener, VariableSaveListener, RunResultSaver.OnRunResultListener {
    public static final int GRID_DP_SIZE = 12;

    public enum TouchState {
        TOUCH_NONE,
        TOUCH_BACKGROUND,
        TOUCH_CARD,
        TOUCH_PIN,
        TOUCH_VALUE_PIN,

        TOUCH_SCALE,
        TOUCH_SELECT_AREA,

        TOUCH_DRAG_BACKGROUND,
        TOUCH_DRAG_CARD,
        TOUCH_DRAG_PIN,
        TOUCH_DRAG_LINK
    }

    private static final long LONG_TOUCH_TIME = 300L;

    private final Handler longTouchHandler;
    private final Handler doubleTouchHandler;

    private final float gridSize;
    private final Paint gridPaint;
    private final Paint linkPaint;

    // 绘制缓存：连线 Path / 角点效果 / 选中颜色滤镜跨帧复用，
    // 拖动缩放时每帧几十条连线不再重建对象，消除 GC 抖动（第七轮 P1-1）
    private final Path linkPath = new Path();
    private CornerPathEffect cornerPathEffect = null;
    private float cornerEffectGridSize = -1;
    private LightingColorFilter selectedColorFilter = null;

    private final ScaleGestureDetector detector;

    private TouchState touchState = TouchState.TOUCH_NONE;
    final Set<ActionCard> selectedCards = new HashSet<>();
    private ActionCard touchedCard;

    private final Map<String, String> selectedLinks = new HashMap<>();
    private PinView touchedPin;
    private PinView lastTouchedPin;
    private PinView dragOnPin;

    private RectF selectArea = new RectF();
    private SelectActionDialog actionDialog = null;

    private ViewGroup cacheBox = null;
    private RectF cacheBoxArea = new RectF();
    private final List<CachedPin> cachedPins = new ArrayList<>();

    private float startX, startY, realStartX, realStartY;
    private float lastX, lastY, realLastX, realLastY;
    private boolean movingTouch = false;

    private float offsetX, offsetY, scale;
    private final Map<Task, TaskEditLayoutInfo> layoutInfoMap = new HashMap<>();

    private final Map<String, ActionCard> cards = new HashMap<>();
    private Task task;
    private List<Action> actions;

    private boolean editable = true;

    // 打开任务分帧加载预算（v124）：单帧最多花 8ms 造卡，剩余留给渲染
    private static final long LOAD_BUDGET_MS = 8;
    private static final int LOAD_MIN_BATCH = 4;
    // 加载代次：切换任务时自增，用来作废上一轮还在排队的加载链
    private int loadGeneration = 0;

    private boolean loaded = false;

    // 视口矩形：只在测量尺寸变化时重建，避免每张卡每次定位都 new RectF
    private final RectF windowRect = new RectF();

    // 视口坐标分配 & 可视性判定复用同一个 RectF，消除每张卡每次定位的 1~3 次堆分配
    private final RectF tmpCardRect = new RectF();

    // 是否已完成过首帧布局；首帧前算出的坐标与可见性都作废，由 onLayout 统一补算
    private boolean layoutApplied = false;

    // 校验已排队：合并多次 checkCards() 请求，避免重复跑全量 check()
    private boolean checkScheduled = false;

    // ===== 平移快速路径 =====
    // 缩放不变时，平移只是所有卡片整体位移：容器用 translation 一帧挪完，
    // 不再逐卡 setX/setY（100 张卡每次移动事件要碰 100 个 View）。
    // 代价是容器坐标系临时出现了位移，所以在按下、缩放、程序化取坐标前必须先归位。
    private float panCorrectionX = 0;
    private float panCorrectionY = 0;

    // ===== 造卡时序调度（v135）=====
    // 打开任务时，用户最先看到的是卡片的摆放形状。原来的顺序是"按 x+y 从左上角依次造"，
    // 于是屏幕中心的卡片要排队等在几百张卡之后。这里改成：
    //   1) 先按视口把动作分成「首屏可见」与「其余」，首屏内按离屏幕中心远近排序，
    //      用较大的帧预算快速铺出用户正在看的那一片；
    //   2) 其余动作用较小预算一帧一帧补，绝不抢首屏的帧；
    //   3) 用户一按屏幕就暂停补造（拖动/缩放/点击优先），松手 120ms 后自动续上。
    // 不改变 task 里的动作列表顺序，只影响 View 的建造顺序。
    private static final long LOAD_FIRST_BUDGET_MS = 32;
    private static final int LOAD_FIRST_MIN_BATCH = 8;
    private static final long LOAD_REST_BUDGET_MS = 3;
    private static final int LOAD_REST_MIN_BATCH = 2;

    private List<Action> loadVisible = Collections.emptyList();
    private List<Action> loadRest = Collections.emptyList();
    private int loadRestIndex = 0;
    private boolean loadPaused = false;
    private float loadCenterX = 0;
    private float loadCenterY = 0;

    public CardLayoutView(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        RunResultSaver.getInstance().addListener(this);

        setSaveEnabled(false);
        setSaveFromParentEnabled(false);

        longTouchHandler = new Handler(Looper.getMainLooper());
        doubleTouchHandler = new Handler(Looper.getMainLooper());

        gridSize = DisplayUtil.dp2px(context, GRID_DP_SIZE);

        gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        gridPaint.setStrokeWidth(1);
        gridPaint.setStyle(Paint.Style.STROKE);
        gridPaint.setColor(DisplayUtil.getAttrColor(context, com.google.android.material.R.attr.colorPrimaryVariant));
        gridPaint.setAlpha(50);

        linkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        linkPaint.setStyle(Paint.Style.STROKE);
        linkPaint.setStrokeCap(Paint.Cap.ROUND);
        linkPaint.setStrokeJoin(Paint.Join.ROUND);

        detector = new ScaleGestureDetector(context, new ScaleGestureDetector.OnScaleGestureListener() {
            @Override
            public boolean onScale(@NonNull ScaleGestureDetector detector) {
                float oldScale = scale;
                scale *= detector.getScaleFactor();
                scale = Math.clamp(scale, 0.2f, 2f);

                float v = 1 - scale / oldScale;
                float focusX = detector.getFocusX() - offsetX;
                float focusY = detector.getFocusY() - offsetY;

                offsetX += focusX * v;
                offsetY += focusY * v;

                updateCardsPos();
                invalidate();
                return true;
            }

            @Override
            public boolean onScaleBegin(@NonNull ScaleGestureDetector detector) {
                commitPan();
                touchState = TouchState.TOUCH_SCALE;
                return true;
            }

            @Override
            public void onScaleEnd(@NonNull ScaleGestureDetector detector) {
                touchState = TouchState.TOUCH_NONE;
            }
        });
        detector.setQuickScaleEnabled(true);

        TaskSaver.getInstance().addListener(this);
        VariableSaver.getInstance().addListener(this);
    }

    @Override
    public void onRunResultRecorded() {
        refreshRunBadges();
    }

    @Override
    public void onRunResultRecorded(String actionId) {
        // 定向刷新：只更新刚执行的那个动作的角标，不再全卡遍历（手动执行专项 #1）
        ActionCard card = cards.get(actionId);
        if (card != null) card.refreshRunBadge();
    }

    /** 平移：缩放未变时的快速路径，只挪容器，不逐卡定位 */
    private void panBy(float dx, float dy) {
        panCorrectionX -= dx;
        panCorrectionY -= dy;
        setTranslationX(-panCorrectionX);
        setTranslationY(-panCorrectionY);
        if (panCorrectionX == 0 && panCorrectionY == 0) updateCardsPos();
    }

    /** 归位：把容器上的平移量换成每张卡的真实坐标，之后坐标运算与前缀逻辑都按原语义走 */
    private void commitPan() {
        if (panCorrectionX == 0 && panCorrectionY == 0) return;
        panCorrectionX = 0;
        panCorrectionY = 0;
        setTranslationX(0);
        setTranslationY(0);
        updateCardsPos();
    }

    // 刷新全部卡片运行角标（编辑页 onResume 时也调用一次兜底）
    public void refreshRunBadges() {
        cards.values().forEach(ActionCard::refreshRunBadge);
    }

    @Override
    protected void onDetachedFromWindow() {
        RunResultSaver.getInstance().removeListener(this);
        super.onDetachedFromWindow();
        TaskSaver.getInstance().removeListener(this);
        VariableSaver.getInstance().removeListener(this);
    }

    public void setTask(Task task) {
        if (this.task != null) {
            TaskEditLayoutInfo layoutInfo = layoutInfoMap.computeIfAbsent(this.task, t -> new TaskEditLayoutInfo());
            layoutInfo.setOffsetX(offsetX);
            layoutInfo.setOffsetY(offsetY);
            layoutInfo.setScale(scale);
        }
        TaskEditLayoutInfo layoutInfo = layoutInfoMap.computeIfAbsent(task, t -> new TaskEditLayoutInfo());

        this.task = task;
        loaded = false;
        layoutApplied = false;
        offsetX = layoutInfo.getOffsetX();
        offsetY = layoutInfo.getOffsetY();
        scale = layoutInfo.getScale();
        cleanSelectedCards();
        clearCachePins();

        cards.values().forEach(this::removeView);
        cards.clear();

        actions = task.getActions();
        actions.sort((o1, o2) -> {
            Point pos1 = o1.getPos();
            Point pos2 = o2.getPos();
            return (pos1.x + pos1.y) - (pos2.x + pos2.y);
        });
        loadGeneration++;
        loadCards(0);
    }

    private void loadCards(int start) {
        if (actions == null) return;
        // 页面暂时不在窗口上（退出编辑页 / 被临时移除）：先不造卡，排进 View 的 RunQueue，
        // 重新挂载后自动继续，既不后台空跑也不会留下半页卡片
        // （start == 0 时 setTask 是在 onCreateView 里同步调用的，此时可能尚未 attach，不能拦）
        if (start > 0 && !isAttachedToWindow()) {
            final int gen = loadGeneration;
            post(() -> {
                if (gen == loadGeneration) loadCards(start);
            });
            return;
        }
        if (start == 0) planLoadOrder();

        int total = loadVisible.size();
        boolean firstScreen = start < total;
        int from = firstScreen ? start : start - total;
        // 首屏给足预算（用户就在看这一片），补造阶段每帧只占 3ms，剩下的帧留给滚动与渲染
        long budget = firstScreen ? LOAD_FIRST_BUDGET_MS : LOAD_REST_BUDGET_MS;
        int minBatch = firstScreen ? LOAD_FIRST_MIN_BATCH : LOAD_REST_MIN_BATCH;
        long deadline = SystemClock.uptimeMillis() + budget;

        int i = from;
        int end = firstScreen ? total : loadRest.size();
        while (i < end) {
            Action action = firstScreen ? loadVisible.get(i) : loadRest.get(i);
            buildCard(action);
            i++;
            if (i - from >= minBatch && SystemClock.uptimeMillis() >= deadline) break;
        }
        if (!firstScreen) loadRestIndex = i;

        if (i >= end) {
            if (firstScreen) {
                // 首屏铺完，接着补其余（补造前让出一帧，先让首屏画出来）
                postOnAnimation(() -> loadCards(total));
            } else {
                checkCards();
                invalidate();
                loaded = true;
            }
        } else {
            final int next = firstScreen ? i : total + i;
            final int gen = loadGeneration;
            postOnAnimation(() -> {
                // 期间切换过任务则本轮作废，否则会用新任务的数据从旧索引续造
                if (gen != loadGeneration) return;
                // 用户正在操作画布：暂停补造，等松手（见 scheduleResumeLoad）
                if (!firstScreen && loadPaused) return;
                loadCards(next);
            });
        }
    }

    private void buildCard(Action action) {
        try {
            if (action instanceof SyncAction syncAction) syncAction.sync(task);
            ActionCard card = newCard(action);
            cards.put(action.getId(), card);
            addView(card);
            // 造一张就定位一张：不必等全部造完才统一摆位，首屏卡片能立刻出现在正确位置
            if (layoutApplied) updateCardPos(card);
        } catch (Exception e) {
            // 单张卡构造失败不再中断整条加载链
            Log.e("CardLayoutView", "造卡失败已跳过: " + action.getType(), e);
        }
    }

    // 按当前视口把动作分成「首屏」与「其余」，首屏内离屏幕中心近的先造
    private void planLoadOrder() {
        List<Action> all = new ArrayList<>(actions);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            // 首帧前拿不到视口：退化为原顺序（x+y 从左上到右下）
            loadVisible = all;
            loadRest = Collections.emptyList();
            loadRestIndex = 0;
            return;
        }
        loadCenterX = w / 2f;
        loadCenterY = h / 2f;
        float pad = gridSize * 2;
        final float left = -pad;
        final float top = -pad;
        final float right = w + pad;
        final float bottom = h + pad;
        final float grid = getScaleGridSize();
        final float ox = offsetX;
        final float oy = offsetY;
        final float cx = loadCenterX;
        final float cy = loadCenterY;

        List<Action> visible = new ArrayList<>();
        List<Action> rest = new ArrayList<>();
        for (Action action : all) {
            Point pos = action.getPos();
            float x = pos.x * grid + ox;
            float y = pos.y * grid + oy;
            // 按网格坐标粗判即可：卡片尺寸远小于一格误差，判定偏保守也不会漏
            if (x >= left && x <= right && y >= top && y <= bottom) visible.add(action);
            else rest.add(action);
        }
        // 离屏幕中心近的优先：大任务里用户一眼看的是中间那几张
        visible.sort((a1, a2) -> {
            Point p1 = a1.getPos();
            Point p2 = a2.getPos();
            float d1 = Math.abs(p1.x * grid + ox - cx) + Math.abs(p1.y * grid + oy - cy);
            float d2 = Math.abs(p2.x * grid + ox - cx) + Math.abs(p2.y * grid + oy - cy);
            return Float.compare(d1, d2);
        });
        loadVisible = visible;
        loadRest = rest;
        loadRestIndex = 0;
    }

    // 松手后恢复补造：连拖带点的一连串操作只触发一次
    private void scheduleResumeLoad() {
        if (!loadPaused) return;
        loadPaused = false;
        if (loaded || actions == null) return;
        longTouchHandler.removeCallbacks(resumeLoadRunnable);
        longTouchHandler.postDelayed(resumeLoadRunnable, 120);
    }

    private final Runnable resumeLoadRunnable = () -> {
        if (loaded || actions == null || !isAttachedToWindow()) return;
        // 回到"首屏已铺完、正在补造"的位置继续
        loadCards(loadVisible.size() + loadRestIndex);
    };

    public ActionCard newCard(Action action) {
        ActionInfo info = ActionInfo.getActionInfo(action.getType());
        try {
            assert info != null;
            Constructor<? extends ActionCard> constructor = info.getCardClass().getConstructor(Context.class, Task.class, Action.class);
            return constructor.newInstance(getContext(), task, action);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // 添加卡片
    public ActionCard addCard(Action action) {
        if (action == null) return null;
        // 单个任务内只能有一个
        if (action.hasFlag(Action.SINGLE_IN_TASK)) {
            List<Action> actions = task.getActions(action.getClass());
            if (!actions.isEmpty()) {
                Toast.makeText(getContext(), R.string.custom_action_single_error, Toast.LENGTH_SHORT).show();
                return null;
            }
        }

        if (action instanceof SyncAction syncAction) {
            // 任务中这个动作互相同步数据
            if (action.hasFlag(Action.SYNC_IN_TASK)) {
                List<Action> actions = task.getActions(action.getClass());
                if (!actions.isEmpty()) {
                    Action first = actions.get(0);
                    Action newCopy = first.newCopy();
                    newCopy.setPos(action.getPos());
                    syncAction = (SyncAction) newCopy;
                    action = newCopy;
                }
            }
            syncAction.sync(task);
        }

        task.addAction(action);
        ActionCard card = newCard(action);
        cards.put(action.getId(), card);
        addView(card);
        updateCardPos(card);
        return card;
    }

    public void removeCard(ActionCard card) {
        Action action = card.getAction();
        action.getPins().forEach(pin -> pin.clearLinks(task));
        task.removeAction(action.getId());
        cards.remove(action.getId());
        removeView(card);

        if (selectedCards.remove(card)) refreshEditView();
    }

    public void initCardPos(ActionCard card) {
        card.measure(0, 0);
        float width = card.getMeasuredWidth() * scale;
        float height = card.getMeasuredHeight() * scale;
        float x, y;
        if (lastX <= 0 && lastY <= 0) {
            x = (getWidth() - width) / 2f;
            y = (getHeight() - height) / 5f;
        } else {
            x = lastX - width / 2f;
            y = lastY - height / 2f;
        }
        card.getAction().setPos((int) ((x - offsetX) / getScaleGridSize()), (int) ((y - offsetY) / getScaleGridSize()));
        updateCardPos(card);
    }

    public void updateCardPos(ActionCard card) {
        card.setScaleX(scale);
        card.setScaleY(scale);
        Action action = card.getAction();
        Point pos = action.getPos();
        float x = pos.x * getScaleGridSize() + offsetX;
        float y = pos.y * getScaleGridSize() + offsetY;
        card.updateCardPos(x, y);

        // 容器还没测量（首帧前）：算出来的可见性一定是错的，先不写
        if (getWidth() <= 0 || getHeight() <= 0) return;
        RectF area = getCardArea(card);
        area.offset(offsetX, offsetY);
        boolean intersects = RectF.intersects(windowRect, area);
        boolean contains = windowRect.contains(area);
        card.setNeedDraw(intersects || contains);
    }

    public void updateCardsPos() {
        updateCardsPos(cards);
    }

    public void updateCardsPos(Map<String, ActionCard> cards) {
        cards.values().forEach(card -> {
            updateCardPos(card);
            if (card instanceof ShowTextActionCard) card.bringToFront();
        });
    }

    public ActionCard getActionCard(Action action) {
        return cards.get(action.getId());
    }

    private ActionCard getActionCard(float x, float y, boolean checkLock) {
        List<ActionCard> cards = new ArrayList<>(this.cards.values());
        cards.sort((o1, o2) -> indexOfChild(o2) - indexOfChild(o1));
        for (ActionCard card : cards) {
            if (checkLock && card.getAction().isLocked()) continue;
            RectF area = getCardArea(card);
            if (area.contains(x, y)) return card;
        }
        return null;
    }

    public void focusCard(String actionId) {
        focusCard(cards.get(actionId));
    }

    public void focusCard(ActionCard card) {
        if (card == null) return;

        commitPan();
        cleanSelectedCards();
        addSelectedCard(card);
        card.bringToFront();
        Action action = card.getAction();
        Point pos = action.getPos();
        float x = -pos.x * getScaleGridSize() + (getWidth() - card.getWidth() * scale) / 2f;
        float y = -pos.y * getScaleGridSize() + (getHeight() - card.getHeight() * scale) / 3f;
        ValueAnimator animator = ValueAnimator.ofFloat(0, 1);
        animator.addUpdateListener(animation -> {
            float value = (float) animation.getAnimatedValue();
            offsetX += (x - offsetX) * value;
            offsetY += (y - offsetY) * value;
            updateCardsPos();
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                card.startFocusAnim();
            }
        });
        animator.start();
    }

    public void addSelectedCard(Action action) {
        ActionCard card = getActionCard(action);
        if (card != null) addSelectedCard(card);
    }

    private void addSelectedCard(ActionCard card) {
        selectedCards.add(card);
        card.setSelected(true);
        refreshEditView();
    }

    public boolean removeSelectedCard(Action action) {
        ActionCard card = getActionCard(action);
        if (card != null) return removeSelectedCard(card);
        return false;
    }

    private boolean removeSelectedCard(ActionCard card) {
        boolean removed = selectedCards.remove(card);
        card.setSelected(false);
        refreshEditView();
        return removed;
    }

    public void cleanSelectedCards() {
        selectedCards.forEach(card -> card.setSelected(false));
        selectedCards.clear();
        refreshEditView();
    }

    private void refreshEditView() {
        BlueprintView.tryShowFloatingToolBar(!selectedCards.isEmpty());
    }

    public void refreshPinView() {
        cards.forEach((id, card) -> card.getPinViews().forEach((pinId, pinView) -> pinView.refreshCopyButton()));
    }

    private RectF getCardArea(ActionCard card) {
        float gridSize = getScaleGridSize();
        Point cardPos = card.getAction().getPos();
        float cardX = cardPos.x * gridSize;
        float cardY = cardPos.y * gridSize;
        float cardWidth = card.getWidth() * scale;
        float cardHeight = card.getHeight() * scale;
        tmpCardRect.set(cardX, cardY, cardX + cardWidth, cardY + cardHeight);
        return tmpCardRect;
    }

    private RectF calculateCardsArea(Collection<ActionCard> cards) {
        List<PointF> points = new ArrayList<>();
        cards.forEach(card -> {
            RectF cardArea = getCardArea(card);
            points.add(new PointF(cardArea.left, cardArea.top));
            points.add(new PointF(cardArea.right, cardArea.bottom));
        });
        return DisplayUtil.getPointFsArea(points);
    }

    public float getScaleGridSize() {
        return gridSize * scale;
    }

    public float getGridSize() {
        return gridSize;
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent event) {
        float x = event.getX();
        float y = event.getY();
        if (!editable) return true;

        // 指针坐标是窗口坐标，而下面取卡/取针脚用的是容器坐标：平移期间容器带位移，先归位。
        // 归位会改 offsetX，必须在下面算 realX/realY 之前做
        commitPan();

        float realX = x - offsetX;
        float realY = y - offsetY;
        ActionCard card = getActionCard(realX, realY, false);
        if (card != null) {
            if (card.isEmptyPosition(x - card.getX(), y - card.getY())) {
                return true;
            }
        }
        return super.onInterceptTouchEvent(event);
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        detector.onTouchEvent(event);
        if (touchState == TouchState.TOUCH_SCALE) {
            longTouchHandler.removeCallbacksAndMessages(null);
            doubleTouchHandler.removeCallbacksAndMessages(null);
            return true;
        }

        float gridSize = getScaleGridSize();
        float x = event.getX();
        float y = event.getY();
        float realX = x - offsetX;
        float realY = y - offsetY;

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                startX = x;
                startY = y;
                realStartX = realX;
                realStartY = realY;

                lastX = x;
                lastY = y;
                realLastX = realX;
                realLastY = realY;

                // 手指一落屏就暂停补造卡片：拖动、缩放、点选都比"后台把剩下的卡造完"更急
                if (!loaded) loadPaused = true;

                touchState = TouchState.TOUCH_BACKGROUND;
                touchedCard = null;
                touchedPin = null;
                selectedLinks.clear();
                movingTouch = false;

                longTouchHandler.removeCallbacksAndMessages(null);

                if (editable) {
                    CachedPin cachedPin = findCachedPin(x, y);
                    if (cachedPin != null) {
                        if (cachedPin.isDragPin()) {
                            touchState = TouchState.TOUCH_PIN;
                            touchedPin = cachedPin.getTouchedPin();
                        } else {
                            touchState = TouchState.TOUCH_DRAG_LINK;
                            touchedPin = cachedPin.getTouchedPin();
                            selectedLinks.putAll(cachedPin.getSelectedLinks());
                        }
                        removeCachePin(cachedPin);
                    } else {
                        ActionCard card = getActionCard(realX, realY, true);
                        if (card != null) {
                            // 画布层兜底：点在运行结果角标上直接弹详情，不走选中/拖动
                            if (card.isRunBadgeHit(x - card.getX(), y - card.getY())) {
                                card.showRunResultDialog();
                                return true;
                            }

                            touchState = TouchState.TOUCH_CARD;
                            touchedCard = card;

                            card.bringToFront();
                            PinView pinView = card.getLinkAblePinView(x - card.getX(), y - card.getY());
                            if (pinView != null) {
                                touchState = TouchState.TOUCH_PIN;
                                touchedPin = pinView;
                            } else {
                                // 值预览：整行针脚命中（含标题、不可连线针脚）
                                PinView valuePin = card.getValuePinView(x - card.getX(), y - card.getY());
                                if (valuePin != null) {
                                    touchState = TouchState.TOUCH_VALUE_PIN;
                                    touchedPin = valuePin;
                                }
                            }
                        }
                    }
                }

                switch (touchState) {
                    case TOUCH_BACKGROUND -> {
                        if (!editable) break;
                        longTouchHandler.postDelayed(() -> {
                            touchState = TouchState.TOUCH_SELECT_AREA;
                            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                        }, LONG_TOUCH_TIME);
                    }

                    case TOUCH_VALUE_PIN -> longTouchHandler.postDelayed(() -> {
                        touchState = TouchState.TOUCH_NONE;
                        PinValuePopup.showAt(getContext(), touchedPin.getPin(), this, x, y);
                    }, LONG_TOUCH_TIME);

                    case TOUCH_PIN -> longTouchHandler.postDelayed(() -> {
                        Pin pin = touchedPin.getPin();
                        // 未连线的针脚长按：弹出值预览（默认值 + 上次运行值）
                        if (!pin.isLinked()) {
                            touchState = TouchState.TOUCH_NONE;
                            PinValuePopup.showAt(getContext(), pin, this, x, y);
                            return;
                        }
                        if (pin.isLinked()) {
                            touchState = TouchState.TOUCH_DRAG_LINK;
                            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                            selectedLinks.putAll(pin.getLinks());
                            pin.clearLinks(task);
                            updateLinkHints();
                        }

                        Pin linkedPin = pin.getLinkedPin(task);
                        if (linkedPin == null) return;
                        Action action = task.getAction(linkedPin.getOwnerId());
                        if (action == null) return;

                        touchState = TouchState.TOUCH_NONE;
                        focusCard(action.getId());
                    }, LONG_TOUCH_TIME);
                }
            }
            case MotionEvent.ACTION_MOVE -> {
                if (Math.abs(x - startX) > getScaleGridSize() || Math.abs(y - startY) > getScaleGridSize()) movingTouch = true;

                if (movingTouch) {
                    longTouchHandler.removeCallbacksAndMessages(null);

                    switch (touchState) {
                        case TOUCH_BACKGROUND -> touchState = TouchState.TOUCH_DRAG_BACKGROUND;
                        case TOUCH_CARD -> {
                            touchState = TouchState.TOUCH_DRAG_CARD;
                            if (!selectedCards.contains(touchedCard)) {
                                cleanSelectedCards();
                                addSelectedCard(touchedCard);
                            }
                        }
                        case TOUCH_PIN -> {
                            touchState = TouchState.TOUCH_DRAG_PIN;
                            cleanSelectedCards();
                            updateLinkHints();
                        }
                        case TOUCH_VALUE_PIN -> {
                            touchState = TouchState.TOUCH_DRAG_CARD;
                            if (!selectedCards.contains(touchedCard)) {
                                cleanSelectedCards();
                                addSelectedCard(touchedCard);
                            }
                        }
                    }
                }

                // 边界移动
                if (touchState != TouchState.TOUCH_DRAG_BACKGROUND) sideMove(x, y);

                switch (touchState) {
                    case TOUCH_DRAG_BACKGROUND -> {
                        float dx = x - lastX;
                        float dy = y - lastY;
                        offsetX += dx;
                        offsetY += dy;
                        lastX = x;
                        lastY = y;
                        panBy(dx, dy);
                        // 容器的 translation 只影响绘制、不影响布局，这里主动请求重绘即可，
                        // 不必等 ViewRootImpl 因为 setTranslationX 触发的那一轮全局 dirty 判定
                        invalidate();
                    }

                    case TOUCH_SELECT_AREA -> {
                        cleanSelectedCards();
                        selectArea = new RectF(realStartX, realStartY, x - offsetX, y - offsetY);
                        selectArea.sort();
                        cards.values().forEach(card -> {
                            RectF cardArea = getCardArea(card);
                            if (cardArea.intersect(selectArea)) addSelectedCard(card);
                        });
                    }

                    case TOUCH_DRAG_CARD -> {
                        int dx = (int) ((x - offsetX - realLastX) / gridSize);
                        int dy = (int) ((y - offsetY - realLastY) / gridSize);

                        selectedCards.forEach(card -> {
                            Action action = card.getAction();
                            if (action.isLocked()) return;
                            Point pos = action.getPos();
                            if (dx != 0) pos.x += dx;
                            if (dy != 0) pos.y += dy;
                            updateCardPos(card);
                        });

                        realLastX += dx * gridSize;
                        realLastY += dy * gridSize;
                    }

                    case TOUCH_DRAG_PIN, TOUCH_DRAG_LINK -> {
                        lastX = x;
                        lastY = y;
                        PinView tmpDragOnPin = dragOnPin;
                        dragOnPin = null;
                        ActionCard card = getActionCard(lastX - offsetX, lastY - offsetY, true);
                        if (card != null) {
                            PinView currPosPinView = card.getLinkAblePinView(lastX - card.getX(), lastY - card.getY());
                            if (currPosPinView != null) {
                                if (isTouchLinkablePin(touchState, currPosPinView.getPin())) {
                                    dragOnPin = currPosPinView;
                                }
                            }
                        }
                        if (dragOnPin != null && dragOnPin != tmpDragOnPin) {
                            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                        }
                    }
                }
            }

            case MotionEvent.ACTION_UP -> {
                longTouchHandler.removeCallbacksAndMessages(null);
                scheduleResumeLoad();
                clearLinkHints();

                switch (touchState) {
                    case TOUCH_BACKGROUND -> cleanSelectedCards();

                    case TOUCH_CARD -> {
                        if (!removeSelectedCard(touchedCard)) {
                            if (selectedCards.size() == 1) {
                                cleanSelectedCards();
                            }
                            addSelectedCard(touchedCard);
                        }
                    }

                    case TOUCH_PIN -> {
                        doubleTouchHandler.removeCallbacksAndMessages(null);
                        if (lastTouchedPin == touchedPin) {
                            Pin pin = touchedPin.getPin();
                            pin.clearLinks(task);
                            lastTouchedPin = null;
                        } else {
                            lastTouchedPin = touchedPin;
                            doubleTouchHandler.postDelayed(() -> {
                                if (lastTouchedPin != null) {
                                    Pin pin = lastTouchedPin.getPin();
                                    Pin linkedPin = pin.getLinkedPin(task);
                                    if (linkedPin != null) {
                                        Action action = task.getAction(linkedPin.getOwnerId());
                                        if (action != null) {
                                            focusCard(action.getId());
                                        }
                                    }
                                }
                                lastTouchedPin = null;
                            }, LONG_TOUCH_TIME);
                        }
                    }

                    case TOUCH_DRAG_PIN, TOUCH_DRAG_LINK -> {
                        // 拖动到缓存面板上
                        if (cacheBoxArea.contains(x, y)) {
                            addCachePin();
                        } else {
                            ActionCard card = getActionCard(realX, realY, false);
                            if (card != null) {
                                boolean handled = false;
                                PinView pinView = card.getLinkAblePinView(x - card.getX(), y - card.getY());
                                if (pinView != null) {
                                    Pin pin = pinView.getPin();
                                    if (touchState == TouchState.TOUCH_DRAG_PIN) {
                                        if (pin.linkAble(touchedPin.getPin())) {
                                            pin.mutualAddLink(task, touchedPin.getPin());
                                            handled = true;
                                        }
                                    } else {
                                        handled = pin.addLinks(task, selectedLinks);
                                    }
                                }

                                if (!handled) tryLinkTouchPin(card.getAction());
                            } else {
                                showActionSelector();
                            }
                        }
                    }
                }
                touchState = TouchState.TOUCH_NONE;
                lastX = 0;
                lastY = 0;
            }

            // 手势被打断（来电、多指变单指等）也要把补造续上，否则卡片会停在半截
            default -> {
                scheduleResumeLoad();
            }
        }
        invalidate();
        return true;
    }

    private void sideMove(float x, float y) {
        float triggerWidth = gridSize * 3;
        float sideMoveX = 0, sideMoveY = 0;
        if (x <= triggerWidth) {
            sideMoveX = 20;
        } else if (x >= getWidth() - triggerWidth) {
            sideMoveX = -20;
        }

        if (y <= triggerWidth) {
            sideMoveY = 20;
        } else if (y >= getHeight() - triggerWidth) {
            sideMoveY = -20;
        }

        offsetX += sideMoveX;
        offsetY += sideMoveY;
        panBy(sideMoveX, sideMoveY);
    }

    public boolean isTouchLinkablePin(TouchState touchState, Pin pin) {
        if (!pin.linkAble(task)) return false;

        if (touchState == TouchState.TOUCH_DRAG_PIN) {
            if (touchedPin == null) return false;
            Pin touchPin = touchedPin.getPin();
            return pin.linkAble(task) && pin.linkAble(touchPin);
        } else if (touchState == TouchState.TOUCH_DRAG_LINK) {
            if (selectedLinks.isEmpty()) return false;
            boolean flag = true;
            for (Map.Entry<String, String> entry : selectedLinks.entrySet()) {
                String key = entry.getKey();
                String value = entry.getValue();
                ActionCard actionCard = cards.get(value);
                if (actionCard == null) continue;
                PinView pinView = actionCard.getPinView(key);
                if (pinView == null) continue;
                if (!pinView.getPin().linkAble(pin)) {
                    flag = false;
                    break;
                }
            }
            return flag;
        }
        return false;
    }

    public Pin getTouchLinkblePin(TouchState touchState, Action action) {
        for (Pin pin : action.getPins()) {
            if (isTouchLinkablePin(touchState, pin)) {
                return pin;
            }
        }
        return null;
    }

    private void tryLinkTouchPin(Action action) {
        tryLinkTouchPin(touchState, action);
    }

    public void tryLinkTouchPin(TouchState touchState, Action action) {
        Pin linkblePin = getTouchLinkblePin(touchState, action);
        if (linkblePin == null) return;

        Pin p = touchedPin.getPin();

        if (touchState == TouchState.TOUCH_DRAG_PIN) {
            linkblePin.mutualAddLink(task, p);
        } else if (touchState == TouchState.TOUCH_DRAG_LINK) {
            linkblePin.addLinks(task, selectedLinks);
        }
    }

    // 连线提示：拖动针脚/连线时高亮画布上所有可连接的针脚，不能连的不亮
    private void updateLinkHints() {
        boolean dragging = touchState == TouchState.TOUCH_DRAG_PIN || touchState == TouchState.TOUCH_DRAG_LINK;
        if (!dragging) return;
        cards.values().forEach(card -> card.getPinViews().forEach((id, pinView) -> {
            Pin pin = pinView.getPin();
            boolean hint = pinView.getVisibility() == VISIBLE && isTouchLinkablePin(touchState, pin);
            pinView.setLinkHint(hint);
        }));
    }

    private void clearLinkHints() {
        cards.values().forEach(card -> card.getPinViews().forEach((id, pinView) -> pinView.setLinkHint(false)));
    }

    private void showActionSelector() {
        TouchState touchState = this.touchState;
        float lastX = this.lastX;
        float lastY = this.lastY;

        Pin pin = touchedPin.getPin();
        // 来源动作：推荐“下一步动作”时需要知道用户是从哪个动作的针脚拖出来的
        Action sourceAction = task.getAction(pin.getOwnerId());
        if (touchState == TouchState.TOUCH_DRAG_PIN) {
            pin = new Pin(pin.getValue(), 0, pin.isOut());
        } else {
            pin = new Pin(pin.getValue(), 0, !pin.isOut());
        }

        // 连环添加：从执行针脚拖出时可连续添加动作并自动串接
        boolean chainMode = SettingSaver.BLUEPRINT_CHAIN_ADD.get()
                && touchState == TouchState.TOUCH_DRAG_PIN
                && pin.isOut()
                && pin.getValue() instanceof PinExecute;

        actionDialog = new SelectActionByPinDialog(getContext(), task, sourceAction, pin, action -> {
            // 统计学习：记录用户真实的连线组合，供后续推荐排序
            ActionRecommend.recordLink(sourceAction == null ? null : sourceAction.getType(), action.getType());
            if (chainMode) {
                chainAdd(sourceAction, action, lastX, lastY, 0);
                return;
            }
            ActionCard card = addCard(action);
            if (card != null) {
                tryLinkTouchPin(touchState, action);
                action.setPos((int) ((lastX - offsetX) / getScaleGridSize()), (int) ((lastY - offsetY) / getScaleGridSize()));
                updateCardPos(card);
            }
            if (actionDialog != null) actionDialog.dismiss();
        });
        actionDialog.show();
    }

    /**
     * 连环添加：新卡片自动接到上一环的输出执行针脚上，然后刷新弹窗继续推荐下一环。
     * 关闭弹窗即结束连环。
     */
    private void chainAdd(Action prevAction, Action action, float x, float y, int level) {
        ActionCard card = addCard(action);
        if (card == null) {
            if (actionDialog != null) actionDialog.dismiss();
            return;
        }
        // 与上一环连线：上一动作的第一个输出执行针脚 → 新动作的第一个输入执行针脚
        // 注意必须用任务里的真实针脚连线（存的是针脚 id），不能用副本
        if (prevAction != null) {
            Pin outExec = findExecutePin(prevAction, true);
            Pin inExec = findExecutePin(action, false);
            if (outExec != null && inExec != null) inExec.mutualAddLink(task, outExec);
        }
        float step = level * 2.5f * getScaleGridSize();
        action.setPos((int) ((x - offsetX) / getScaleGridSize()), (int) ((y + step - offsetY) / getScaleGridSize()));
        updateCardPos(card);

        // 刷新弹窗：推荐改为基于新动作，继续选下一环
        if (actionDialog != null) actionDialog.dismiss();
        actionDialog = new SelectActionByPinDialog(getContext(), task, action, new Pin(new PinExecute(), 0, true), nextAction -> {
            ActionRecommend.recordLink(action.getType(), nextAction.getType());
            chainAdd(action, nextAction, x, y, level + 1);
        });
        actionDialog.show();
    }

    private Pin findExecutePin(Action action, boolean out) {
        for (Pin pin : action.getPins()) {
            if (pin.isOut() == out && pin.getValue() instanceof PinExecute) return pin;
        }
        return null;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        windowRect.set(0, 0, w, h);
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        // 首次布局或尺寸变化后补算一次：首帧前算出的坐标/可见性作废，这里统一重算
        if (changed || !layoutApplied) {
            layoutApplied = true;
            updateCardsPos();
        }
    }

    public Bitmap takeTaskCapture() {
        cleanSelectedCards();

        float tmpScale = scale;
        float tmpOffsetX = offsetX;
        float tmpOffsetY = offsetY;

        // 将所有卡片设置为未缩放大小
        scale = 1;
        offsetX = 0;
        offsetY = 0;
        updateCardsPos();
        cards.values().forEach(card -> card.setNeedDraw(true));

        int cornerOffsetScale = CardLayoutHelper.CORNER_GRID_COUNT;
        // 计算所有卡片的绘制区域
        RectF area = calculateCardsArea(cards.values());
        area.left -= gridSize * (cornerOffsetScale + 1);
        area.top -= gridSize * (cornerOffsetScale + 1);
        area.right += gridSize * (cornerOffsetScale + 1);
        area.bottom += gridSize * (cornerOffsetScale + 1);

        scale = Math.min(4096 / area.width(), 4096 / area.height());
        updateCardsPos();
        area = calculateCardsArea(cards.values());
        area.left -= gridSize * (cornerOffsetScale + 1);
        area.top -= gridSize * (cornerOffsetScale + 1);
        area.right += gridSize * (cornerOffsetScale + 1);
        area.bottom += gridSize * (cornerOffsetScale + 1);

        // 设置偏移
        offsetX = -area.left;
        offsetY = -area.top;
        updateCardsPos();
        cards.values().forEach(card -> card.setNeedDraw(true));

        Bitmap bitmap = Bitmap.createBitmap((int) area.width(), (int) area.height(), Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(DisplayUtil.getAttrColor(getContext(), com.google.android.material.R.attr.colorSurface));
        dispatchDraw(canvas);

        scale = tmpScale;
        offsetX = tmpOffsetX;
        offsetY = tmpOffsetY;
        updateCardsPos();
        return bitmap;
    }

    /**
     * 绘制背景网格
     *
     * @param canvas   画布
     * @param startX   绝对起始位置
     * @param startY   绝对起始位置
     * @param gridSize 网格大小
     */
    private void drawBackground(Canvas canvas, float startX, float startY, float gridSize) {
        canvas.save();
        float offsetX = startX % gridSize;
        float offsetY = startY % gridSize;
        canvas.translate(offsetX, offsetY);

        startX = startX - offsetX;
        startY = startY - offsetY;

        float row = canvas.getHeight() / gridSize;
        float col = canvas.getWidth() / gridSize;

        float bigGridSize = gridSize * 10;
        for (int i = 0; i < row; i++) {
            float y = i * gridSize;
            if (startY == y) {
                gridPaint.setStrokeWidth(5);
            } else {
                float offset = Math.abs((startY - y) % bigGridSize);
                boolean isBig = offset < 1 || offset > bigGridSize - 1;
                gridPaint.setStrokeWidth(isBig ? 2 : 0.5f);
            }
            canvas.drawLine(-gridSize, y, canvas.getWidth() + gridSize, y, gridPaint);
        }

        for (int i = 0; i < col; i++) {
            float x = i * gridSize;
            if (startX == x) {
                gridPaint.setStrokeWidth(5);
            } else {
                float offset = Math.abs((startX - x) % bigGridSize);
                boolean isBig = offset < 1 || offset > bigGridSize - 1;
                gridPaint.setStrokeWidth(isBig ? 2 : 0.5f);
            }
            canvas.drawLine(x, -gridSize, x, canvas.getHeight() + gridSize, gridPaint);
        }

        canvas.restore();
    }

    @Override
    protected void dispatchDraw(@NonNull Canvas canvas) {
        float gridSize = getScaleGridSize();
        drawBackground(canvas, offsetX, offsetY, gridSize);


        CornerPathEffect cornerPathEffect = getCornerPathEffect(gridSize);
        linkPaint.setPathEffect(cornerPathEffect);

        linkPaint.setStrokeWidth(gridSize / 4);
        // 所有卡片的连线，不包括选中的卡，因为选中的卡的连线要置顶
        cards.values().forEach(card -> {
            if (selectedCards.contains(card)) return;

            Action action = card.getAction();
            action.getPins().forEach(pin -> {
                // 输出针脚才需要画线
                if (!pin.isOut()) return;
                PointF startPoint = slotPosInLayout(card, pin);
                if (startPoint == null) return;

                pin.getLinks().forEach((key, value) -> {
                    ActionCard actionCard = cards.get(value);
                    if (actionCard == null) return;
                    if (selectedCards.contains(actionCard)) return;

                    // 骨架卡的针脚没有 View，按 action 数据取
                    Pin endPin = actionCard.getAction().getPinById(key);
                    if (endPin == null) return;
                    PointF endPoint = slotPosInLayout(actionCard, endPin);
                    if (endPoint == null) return;

                    int startColor = pinColorOf(card, pin);
                    int endColor = pinColorOf(actionCard, endPin);

                    if (endPin.isSameClass(pin)) {
                        linkPaint.setShader(null);
                        linkPaint.setColor(endColor);
                    } else {
                        linkPaint.setShader(new LinearGradient(startPoint.x, startPoint.y, endPoint.x, endPoint.y, startColor, endColor, Shader.TileMode.CLAMP));
                        linkPaint.setColor(Color.WHITE);
                    }

                    canvas.drawPath(calculateLinkPath(startPoint, endPoint, pin.isVertical(), linkPath), linkPaint);
                });
            });
        });

        linkPaint.setStrokeWidth(gridSize / 2);
        if (selectedColorFilter == null) {
            selectedColorFilter = new LightingColorFilter(
                    getResources().getColor(R.color.SelectedPinMul, null),
                    getResources().getColor(R.color.SelectedPinAdd, null));
        }
        linkPaint.setColorFilter(selectedColorFilter);
        // 选中的卡片
        selectedCards.forEach(card -> {
            Action action = card.getAction();
            action.getPins().forEach(pin -> {
                PointF startPoint = slotPosInLayout(card, pin);
                if (startPoint == null) return;

                pin.getLinks().forEach((key, value) -> {
                    ActionCard actionCard = cards.get(value);
                    if (actionCard == null) return;

                    Pin endPin = actionCard.getAction().getPinById(key);
                    if (endPin == null) return;
                    PointF endPoint = slotPosInLayout(actionCard, endPin);
                    if (endPoint == null) return;

                    int startColor = pinColorOf(card, pin);
                    int endColor = pinColorOf(actionCard, endPin);
                    linkPaint.setColor(endColor);

                    if (endPin.isSameClass(pin)) {
                        linkPaint.setShader(null);
                        linkPaint.setColor(endColor);
                    } else {
                        linkPaint.setShader(new LinearGradient(startPoint.x, startPoint.y, endPoint.x, endPoint.y, startColor, endColor, Shader.TileMode.CLAMP));
                        linkPaint.setColor(Color.WHITE);
                    }

                    if (endPin.isOut()) {
                        canvas.drawPath(calculateLinkPath(endPoint, startPoint, pin.isVertical(), linkPath), linkPaint);
                    } else {
                        canvas.drawPath(calculateLinkPath(startPoint, endPoint, pin.isVertical(), linkPath), linkPaint);
                    }
                });
            });
        });

        linkPaint.setShader(null);
        linkPaint.setColorFilter(null);
        linkPaint.setStrokeWidth(gridSize / 4);

        // 拖动针脚，要么连线，要么挪线
        if (touchedPin != null && (touchState == TouchState.TOUCH_DRAG_PIN || touchState == TouchState.TOUCH_DRAG_LINK)) {
            linkPaint.setColor(DisplayUtil.getAttrColor(getContext(), com.google.android.material.R.attr.colorPrimaryInverse));

            if (dragOnPin != null) {
                Pin pin = dragOnPin.getPin();
                if (touchedPin.getPin().isSameClass(pin)) {
                    linkPaint.setShader(null);
                    linkPaint.setColor(touchedPin.getPinColor());
                } else {
                    PointF startPoint = touchedPin.getSlotPosInLayout(scale);
                    PointF endPoint = dragOnPin.getSlotPosInLayout(scale);
                    linkPaint.setShader(new LinearGradient(startPoint.x, startPoint.y, endPoint.x, endPoint.y, touchedPin.getPinColor(), dragOnPin.getPinColor(), Shader.TileMode.CLAMP));
                    linkPaint.setColor(Color.WHITE);
                }
            }

            if (touchState == TouchState.TOUCH_DRAG_PIN) {
                canvas.drawPath(calculateLinkPath(touchedPin, linkPath), linkPaint);
            } else {
                for (Map.Entry<String, String> entry : selectedLinks.entrySet()) {
                    String key = entry.getKey();
                    String value = entry.getValue();
                    ActionCard actionCard = cards.get(value);
                    if (actionCard == null) continue;
                    PinView pinView = actionCard.getPinView(key);
                    if (pinView == null) continue;

                    canvas.drawPath(calculateLinkPath(pinView, linkPath), linkPaint);
                }
            }
        }

        super.dispatchDraw(canvas);

        if (touchState == TouchState.TOUCH_SELECT_AREA || !selectedCards.isEmpty()) {
            DashPathEffect dashPathEffect = new DashPathEffect(new float[]{gridSize, gridSize}, 0);
            linkPaint.setPathEffect(new ComposePathEffect(cornerPathEffect, dashPathEffect));
            linkPaint.setColor(DisplayUtil.getAttrColor(getContext(), com.google.android.material.R.attr.colorPrimaryVariant));
            RectF area = new RectF();
            if (touchState == TouchState.TOUCH_SELECT_AREA) {
                area.set(selectArea);
            } else {
                area.set(calculateCardsArea(selectedCards));
                area.left -= gridSize;
                area.top -= gridSize;
                area.right += gridSize;
                area.bottom += gridSize;
            }
            area.offset(offsetX, offsetY);
            canvas.drawRect(area, linkPaint);
        }
    }

    private Path calculateLinkPath(PinView start, PinView end) {
        Path path = new Path();
        calculateLinkPath(start, end, path);
        return path;
    }

    /** 复用传入 Path 画连线，避免每帧新建 */
    private Path calculateLinkPath(PinView start, PinView end, Path out) {
        PointF startPoint = start.getSlotPosInLayout(scale);
        PointF endPoint = end.getSlotPosInLayout(scale);
        CardLayoutHelper.calculateLinkPath(getScaleGridSize(), startPoint, endPoint, start.getPin().isVertical(), out);
        return out;
    }

    // S1：骨架卡的针脚没有 View，直接按坐标画线
    private Path calculateLinkPath(PointF startPoint, PointF endPoint, boolean vertical, Path out) {
        CardLayoutHelper.calculateLinkPath(getScaleGridSize(), startPoint, endPoint, vertical, out);
        return out;
    }

    /** 取针脚在画布上的坐标：完整卡走 PinView，骨架卡走几何估算 */
    private PointF slotPosInLayout(ActionCard card, Pin pin) {
        PinView pinView = card.getPinView(pin.getId());
        if (pinView != null) return pinView.getSlotPosInLayout(scale);
        return null;
    }

    private int pinColorOf(ActionCard card, Pin pin) {
        PinView pinView = card.getPinView(pin.getId());
        if (pinView != null) return pinView.getPinColor();
        PinInfo info = PinInfo.getPinInfo(pin.getValue().getType(), pin.getValue().getSubType());
        return info == null ? Color.GRAY : info.getColor();
    }

    private Path calculateLinkPath(PinView pinView) {
        Path path = new Path();
        calculateLinkPath(pinView, path);
        return path;
    }

    /** 复用传入 Path 画拖动中的连线，避免每帧新建 */
    private Path calculateLinkPath(PinView pinView, Path out) {
        PointF pos = pinView.getSlotPosInLayout(scale);
        if (pinView.getPin().isOut()) {
            CardLayoutHelper.calculateLinkPath(getScaleGridSize(), pos, new PointF(lastX, lastY), pinView.getPin().isVertical(), out);
        } else {
            CardLayoutHelper.calculateLinkPath(getScaleGridSize(), new PointF(lastX, lastY), pos, pinView.getPin().isVertical(), out);
        }
        return out;
    }

    /** 角点效果按网格尺寸缓存，缩放变化时才重建 */
    private CornerPathEffect getCornerPathEffect(float size) {
        if (cornerPathEffect == null || cornerEffectGridSize != size) {
            cornerPathEffect = new CornerPathEffect(size * CardLayoutHelper.CORNER_GRID_COUNT / 2);
            cornerEffectGridSize = size;
        }
        return cornerPathEffect;
    }

    public void checkCards() {
        if (!Looper.getMainLooper().isCurrentThread()) return;
        // 打开任务时不再同步跑全量校验（check() 会写 errorText，且要遍历针脚与连线）；
        // 延后到布局完成之后执行，并用标志位合并 onCreate/onRemove/onSave 的重复请求
        if (checkScheduled) return;
        checkScheduled = true;
        post(() -> {
            checkScheduled = false;
            int count = 0;
            for (ActionCard card : cards.values()) {
                boolean result = card.check();
                if (!result) count++;
            }
            if (count == 0) return;
            Toast.makeText(getContext(), getContext().getString(R.string.card_check_error_tips, count), Toast.LENGTH_SHORT).show();
        });
    }

    public void syncCards() {
        if (!Looper.getMainLooper().isCurrentThread()) return;

        for (ActionCard card : cards.values()) {
            Action action = card.getAction();
            if (action instanceof SyncAction syncAction) {
                syncAction.sync(task);
                card.refreshCardInfo();
            }
        }
    }

    public void initCacheBoxArea(View areaView, ViewGroup cacheBox) {
        this.cacheBox = cacheBox;

        int[] viewLocation = new int[2];
        int[] layoutLocation = new int[2];

        areaView.getLocationInWindow(viewLocation);
        getLocationInWindow(layoutLocation);

        int x = viewLocation[0] - layoutLocation[0];
        int y = viewLocation[1] - layoutLocation[1];
        cacheBoxArea = new RectF(x, y, x + areaView.getWidth(), y + areaView.getHeight());
    }

    private CachedPin findCachedPin(float x, float y) {
        for (CachedPin cachedPin : cachedPins) {
            View slotDragBox = cachedPin.getPinView().getSlotDragBox();
            int[] pinLocation = new int[2];
            slotDragBox.getLocationInWindow(pinLocation);
            if (new RectF(pinLocation[0], pinLocation[1], pinLocation[0] + slotDragBox.getWidth(), pinLocation[1] + slotDragBox.getHeight()).contains(x, y)) {
                return cachedPin;
            }
        }
        return null;
    }

    private void addCachePin() {
        if (cachedPins.size() >= 4) return;

        PinCachedView pinView = new PinCachedView(getContext(), touchedPin.getPin());
        DisplayUtil.setViewHeight(pinView, (int) DisplayUtil.dp2px(getContext(), 102));
        CachedPin cachedPin = new CachedPin(pinView, touchedPin, selectedLinks);
        cachedPins.add(cachedPin);

        cacheBox.addView(pinView);
    }

    private void removeCachePin(CachedPin cachedPin) {
        cachedPins.remove(cachedPin);
        cacheBox.removeView(cachedPin.getPinView());
    }

    private void clearCachePins() {
        for (CachedPin cachedPin : cachedPins) {
            cacheBox.removeView(cachedPin.getPinView());
        }
        cachedPins.clear();
    }

    public Task getTask() {
        return task;
    }

    public float getScale() {
        return scale;
    }

    public void setEditable(boolean editable) {
        this.editable = editable;
    }

    public boolean isLoaded() {
        return loaded;
    }

    public List<Action> getSelectedActions() {
        List<Action> actions = new ArrayList<>();
        for (ActionCard card : selectedCards) {
            actions.add(card.getAction());
        }
        return actions;
    }

    public List<Action> getSelectedActionsCopy() {
        Map<String, Action> actionMap = new HashMap<>();
        Map<String, Action> copiedActionMap = new HashMap<>();

        for (ActionCard card : selectedCards) {
            Action action = card.getAction();
            actionMap.put(action.getId(), action);
            Action copiedAction = action.newCopy();
            copiedActionMap.put(copiedAction.getUid(), copiedAction);
        }

        for (ActionCard card : selectedCards) {
            Action action = card.getAction();
            Action copiedAction = copiedActionMap.get(action.getUid());
            if (copiedAction == null) continue;
            for (Pin pin : action.getPins()) {
                if (!pin.isLinked()) continue;
                Pin copiedPin = copiedAction.getPinByUid(pin.getUid());
                if (copiedPin == null) continue;
                for (Map.Entry<String, String> entry : pin.getLinks().entrySet()) {
                    String pinId = entry.getKey();
                    String actionId = entry.getValue();
                    Action linkedAction = actionMap.get(actionId);
                    if (linkedAction == null) continue;
                    Pin linkedPin = linkedAction.getPinById(pinId);
                    if (linkedPin == null) continue;
                    Action linkedCopiedAction = copiedActionMap.get(linkedAction.getUid());
                    if (linkedCopiedAction == null) continue;
                    Pin linkedCopiedPin = linkedCopiedAction.getPinByUid(linkedPin.getUid());
                    if (linkedCopiedPin == null) continue;
                    copiedPin.directAddLink(linkedCopiedPin);
                    linkedCopiedPin.directAddLink(copiedPin);
                }
            }
        }

        List<Action> actions = new ArrayList<>();
        for (Action action : copiedActionMap.values()) {
            action.setUid(UUID.randomUUID().toString());
            actions.add(action);
        }
        return actions;
    }

    @Override
    public void onCreate(Task task) {

    }

    @Override
    public void onUpdate(Task task) {
        syncCards();
        checkCards();
    }

    @Override
    public void onRemove(Task task) {
        checkCards();
    }

    @Override
    public void onCreate(Variable var) {

    }

    @Override
    public void onUpdate(Variable var) {
        // 变量更新只刷新引用了该变量的卡片，避免每次写变量全卡 sync + 重建（编辑器专项 #2）
        if (var == null || var.getId() == null) return;
        String varId = var.getId();
        boolean touched = false;
        for (ActionCard card : cards.values()) {
            Action action = card.getAction();
            boolean hit = (action instanceof GetVariableAction get && varId.equals(get.getVarId()))
                    || (action instanceof SetVariableAction set && varId.equals(set.getVarId()))
                    || (action instanceof GetOrSetVariableAction getSet && varId.equals(getSet.getVarId()));
            if (hit && action instanceof SyncAction syncAction) {
                syncAction.sync(task);
                card.refreshCardInfo();
                touched = true;
            }
        }
        if (touched) checkCards();
    }

    @Override
    public void onRemove(Variable var) {
        checkCards();
    }

    private static class TaskEditLayoutInfo {
        private static final float DEFAULT_OFFSET = DisplayUtil.dp2px(MainApplication.getInstance(), 5 * GRID_DP_SIZE);
        private float scale = 0.75f;
        private float offsetX = DEFAULT_OFFSET;
        private float offsetY = DEFAULT_OFFSET;

        public float getScale() {
            return scale;
        }

        public void setScale(float scale) {
            this.scale = scale;
        }

        public float getOffsetX() {
            return offsetX;
        }

        public void setOffsetX(float offsetX) {
            this.offsetX = offsetX;
        }

        public float getOffsetY() {
            return offsetY;
        }

        public void setOffsetY(float offsetY) {
            this.offsetY = offsetY;
        }
    }

    private static class CachedPin {
        private final PinCachedView pinView;
        private final PinView touchedPin;
        private final Map<String, String> selectedLinks = new HashMap<>();

        public CachedPin(PinCachedView pinView, PinView touchedPin, Map<String, String> selectedLinks) {
            this.pinView = pinView;
            this.touchedPin = touchedPin;
            if (selectedLinks != null) this.selectedLinks.putAll(selectedLinks);
        }

        public PinCachedView getPinView() {
            return pinView;
        }

        public PinView getTouchedPin() {
            return touchedPin;
        }

        public Map<String, String> getSelectedLinks() {
            return selectedLinks;
        }

        public boolean isDragPin() {
            return selectedLinks.isEmpty();
        }
    }
}
