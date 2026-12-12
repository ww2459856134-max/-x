package top.bogey.touch_tool.service.controller;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 悬浮手柄面板：左手摇杆 + A/B/X/Y 按键簇 + L1/R1 + Start/Select。
 * 所有输入实时转换为蓝牙 HID 手柄报告发出（手机此时是宿主的真手柄）。
 * 按键编号：A=1 B=2 X=3 Y=4 L1=5 R1=6 Select=9 Start=10。
 */
public class GamepadFloatView extends View {
    public interface CollapseListener {
        void onCollapse();
    }

    private static final int BTN_A = 1, BTN_B = 2, BTN_X = 3, BTN_Y = 4, BTN_L1 = 5, BTN_R1 = 6, BTN_SELECT = 9, BTN_START = 10;

    private final HidGamepadController controller;
    private CollapseListener collapseListener;
    private final String[] stateRef = new String[]{""};

    // 尺寸（px，onSizeChanged 时按屏幕宽度换算）
    private float stickR, knobR, btnR, trigR, smallR;
    private float panelH;

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint basePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint knobPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint btnPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint btnOnPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint statePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    // 左摇杆状态
    private float stickX, stickY, knobDx, knobDy;
    private boolean stickTouching;
    private int stickPointer = -1;

    // 按键状态：pointerId -> 按键编号；pressed 为按下的按键集合
    private final Map<Integer, Integer> pointerToButton = new TreeMap<>();
    private final TreeSet<Integer> pressed = new TreeSet<>();

    private long lastSend = 0;

    public GamepadFloatView(Context context, HidGamepadController controller) {
        super(context);
        this.controller = controller;
        controller.setListener(state -> {
            stateRef[0] = state;
            invalidate();
        });

        bgPaint.setColor(0xAA1C1C22);
        basePaint.setColor(0x4DFFFFFF);
        basePaint.setStyle(Paint.Style.STROKE);
        basePaint.setStrokeWidth(3);
        knobPaint.setColor(0xE6E6E6E6);
        btnPaint.setColor(0x4DFFFFFF);
        btnOnPaint.setColor(0xFF64D2FF);
        textPaint.setColor(0xFFF2F2F2);
        textPaint.setTextAlign(Paint.Align.CENTER);
        statePaint.setColor(0xFFB9B9C0);
        statePaint.setTextAlign(Paint.Align.LEFT);
    }

    public void setCollapseListener(CollapseListener listener) {
        collapseListener = listener;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        float density = getResources().getDisplayMetrics().density;
        float unit = Math.min(w / 390f, density * 1.25f); // 390dp 基准，小屏自动缩小
        stickR = 56 * unit;
        knobR = 24 * unit;
        btnR = 22 * unit;
        trigR = 25 * unit;
        smallR = 19 * unit;
        panelH = h;
        textPaint.setTextSize(18 * unit);
        statePaint.setTextSize(12 * unit);
    }

    // ===== 布局计算 =====
    private float stickCx() {
        return stickR + 34 * Math.max(1, getResources().getDisplayMetrics().density / 2f) + 20;
    }

    private float stickCy() {
        return panelH - stickR - 26;
    }

    private float abxyCx() {
        return getWidth() - btnR - 40;
    }

    private float abxyCy() {
        return panelH - btnR - 44;
    }

    private float abxySpacing() {
        return btnR * 2 + 12;
    }

    private float l1X() {
        return getWidth() * 0.52f;
    }

    private float l1Y() {
        return 38;
    }

    private float r1X() {
        return getWidth() - trigR - 30;
    }

    private float r1Y() {
        return 38;
    }

    private float selectX() {
        return getWidth() * 0.36f;
    }

    private float selectY() {
        return 92;
    }

    private float startX() {
        return getWidth() * 0.36f + smallR * 2 + 18;
    }

    private float startY() {
        return 92;
    }

    private float closeX() {
        return 34;
    }

    private float closeY() {
        return 38;
    }

    private float dist(float x1, float y1, float x2, float y2) {
        return (float) Math.sqrt((x1 - x2) * (x1 - x2) + (y1 - y2) * (y1 - y2));
    }

    // ===== 绘制 =====
    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        rect.set(0, 0, getWidth(), getHeight());
        canvas.drawRoundRect(rect, 28, 28, bgPaint);

        // 连接状态
        canvas.drawText("手柄: " + stateRef[0], closeX() + smallR + 16, closeY() + 5, statePaint);

        // 左摇杆
        canvas.drawCircle(stickCx(), stickCy(), stickR, basePaint);
        float kx = stickCx() + knobDx, ky = stickCy() + knobDy;
        canvas.drawCircle(kx, ky, knobR, knobPaint);

        // L1 / R1
        drawBtn(canvas, l1X(), l1Y(), trigR, "L1", BTN_L1);
        drawBtn(canvas, r1X(), r1Y(), trigR, "R1", BTN_R1);
        // Select / Start
        drawBtn(canvas, selectX(), selectY(), smallR, "SEL", BTN_SELECT);
        drawBtn(canvas, startX(), startY(), smallR, "STA", BTN_START);

        // ABXY 菱形簇
        float s = abxySpacing();
        float cx = abxyCx(), cy = abxyCy();
        drawBtn(canvas, cx, cy, btnR, "A", BTN_A);
        drawBtn(canvas, cx + s, cy, btnR, "B", BTN_B);
        drawBtn(canvas, cx - s, cy, btnR, "X", BTN_X);
        drawBtn(canvas, cx, cy - s, btnR, "Y", BTN_Y);

        // 收起按钮
        canvas.drawCircle(closeX(), closeY(), smallR, basePaint);
        canvas.drawText("收", closeX(), closeY() + 6, textPaint);
    }

    private void drawBtn(Canvas canvas, float x, float y, float r, String label, int btn) {
        boolean on = pressed.contains(btn);
        canvas.drawCircle(x, y, r, on ? btnOnPaint : btnPaint);
        canvas.drawText(label, x, y + r / 3f, textPaint);
    }

    // ===== 触摸 =====
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    handleDown(event.getPointerId(0), event.getX(0), event.getY(0));
                } else {
                    int i = event.getActionIndex();
                    handleDown(event.getPointerId(i), event.getX(i), event.getY(i));
                }
            }
            case MotionEvent.ACTION_MOVE -> {
                for (int i = 0; i < event.getPointerCount(); i++) {
                    handleMove(event.getPointerId(i), event.getX(i), event.getY(i));
                }
            }
            case MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                if (event.getActionMasked() == MotionEvent.ACTION_POINTER_UP) {
                    int i = event.getActionIndex();
                    handleUp(event.getPointerId(i));
                } else {
                    // 整个手势结束：清空全部状态
                    pressed.clear();
                    pointerToButton.clear();
                    resetStick();
                    stickPointer = -1;
                }
            }
        }
        sendReport();
        return true;
    }

    private void handleDown(int pointerId, float x, float y) {
        if (dist(x, y, closeX(), closeY()) <= smallR + 8) {
            if (collapseListener != null) collapseListener.onCollapse();
            return;
        }
        if (!stickTouching && dist(x, y, stickCx(), stickCy()) <= stickR + 24) {
            stickTouching = true;
            stickPointer = pointerId;
            handleMove(pointerId, x, y);
            return;
        }
        int btn = hitButton(x, y);
        if (btn != 0) pointerToButton.put(pointerId, btn);
    }

    private int hitButton(float x, float y) {
        if (dist(x, y, abxyCx(), abxyCy()) <= btnR + 8) return BTN_A;
        if (dist(x, y, abxyCx() + abxySpacing(), abxyCy()) <= btnR + 8) return BTN_B;
        if (dist(x, y, abxyCx() - abxySpacing(), abxyCy()) <= btnR + 8) return BTN_X;
        if (dist(x, y, abxyCx(), abxyCy() - abxySpacing()) <= btnR + 8) return BTN_Y;
        if (dist(x, y, l1X(), l1Y()) <= trigR + 8) return BTN_L1;
        if (dist(x, y, r1X(), r1Y()) <= trigR + 8) return BTN_R1;
        if (dist(x, y, selectX(), selectY()) <= smallR + 8) return BTN_SELECT;
        if (dist(x, y, startX(), startY()) <= smallR + 8) return BTN_START;
        return 0;
    }

    private void handleMove(int pointerId, float x, float y) {
        if (pointerId == stickPointer) {
            float dx = x - stickCx(), dy = y - stickCy();
            float len = (float) Math.sqrt(dx * dx + dy * dy);
            float max = stickR - knobR * 0.4f;
            if (len > max) {
                dx = dx / len * max;
                dy = dy / len * max;
            }
            knobDx = dx;
            knobDy = dy;
            invalidate();
        } else {
            Integer btn = pointerToButton.get(pointerId);
            if (btn != null) {
                if (hitButton(x, y) == btn) pressed.add(btn);
                else pressed.remove(btn);
                invalidate();
            }
        }
    }

    private void handleUp(int pointerId) {
        if (pointerId == stickPointer) {
            resetStick();
            stickPointer = -1;
            stickTouching = false;
        } else {
            Integer btn = pointerToButton.remove(pointerId);
            if (btn != null) pressed.remove(btn);
        }
        invalidate();
    }

    private void resetStick() {
        stickTouching = false;
        knobDx = 0;
        knobDy = 0;
        invalidate();
    }

    /** 摇杆位置 + 按键位图 → HID 报告（限频 ~60Hz） */
    private void sendReport() {
        long now = System.currentTimeMillis();
        if (now - lastSend < 16) return;
        lastSend = now;

        float max = stickR - knobR * 0.4f;
        float nx = knobDx / max, ny = knobDy / max;
        float mag = (float) Math.sqrt(nx * nx + ny * ny);
        if (mag < 0.08f) {
            nx = 0;
            ny = 0;
        }
        int x = Math.max(-127, Math.min(127, Math.round(nx * 127)));
        int y = Math.max(-127, Math.min(127, Math.round(ny * 127)));

        // 十字帽：摇杆偏移超过 45% 视为方向输入
        int hat = 8;
        if (mag > 0.45f) {
            double angle = Math.toDegrees(Math.atan2(nx, -ny)); // 0=上，顺时针
            if (angle < 0) angle += 360;
            hat = (int) Math.round(angle / 45.0) % 8;
        }

        int[] buttons = pressed.stream().mapToInt(Integer::intValue).toArray();
        controller.sendReport(x, y, 0, 0, hat, buttons);
    }
}
