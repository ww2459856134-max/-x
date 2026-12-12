package top.bogey.touch_tool.bean.action.point;

import android.graphics.Path;
import android.graphics.PointF;
import android.os.SystemClock;

import java.util.Collections;

import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.service.TaskRunnable;

/**
 * 摇杆按住会话：跨动作卡保持"手指按在摇杆上"的状态。
 * 原理：无障碍手势用 StrokeDescription 续接（continueStroke + willContinue），
 * 上一段手势结束后接着派发下一段续接手势，手指全程不抬起。
 * 全局单会话（游戏只有一个摇杆），任务结束时自动松开防卡死。
 */
public class JoystickSession {
    private static final Object LOCK = new Object();
    private static android.accessibilityservice.GestureDescription.StrokeDescription lastStroke;
    private static PointF lastPos;
    private static TaskRunnable holder;
    private static final top.bogey.touch_tool.service.ITaskListener FINISH_LISTENER = new top.bogey.touch_tool.service.ITaskListener() {
        @Override
        public void onFinish(TaskRunnable runnable) {
            MainAccessibilityService service = top.bogey.touch_tool.MainApplication.getInstance().getService();
            if (service != null) {
                // 任务结束（含手动停止/中断）时自动松开摇杆，防止手指永远按着
                new Thread(() -> release(service), "joystick-auto-release").start();
            }
        }
    };

    public static boolean isActive() {
        return lastStroke != null;
    }

    public static PointF lastPos() {
        return lastPos;
    }

    public static android.accessibilityservice.GestureDescription.StrokeDescription lastStroke() {
        return lastStroke;
    }

    /**
     * 按下摇杆（首次）或改向（续接），并记住持有任务。阻塞直到该段手势分发完成。
     * center 为首次按下点；target 为本段终点。
     */
    public static boolean hold(TaskRunnable runnable, MainAccessibilityService service, PointF center, PointF target, long slideMs) {
        synchronized (LOCK) {
            Path path = new Path();
            PointF from = (lastStroke != null && lastPos != null) ? lastPos : center;
            path.moveTo(from.x, from.y);
            path.lineTo(target.x, target.y);

            android.accessibilityservice.GestureDescription.StrokeDescription stroke;
            if (lastStroke != null) {
                stroke = lastStroke.continueStroke(path, 0, slideMs, true);
            } else {
                stroke = new android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, slideMs, true);
            }

            if (!dispatch(service, stroke)) return false;
            if (lastStroke == null && holder != runnable) {
                holder = runnable;
                runnable.addListener(FINISH_LISTENER);
            }
            lastStroke = stroke;
            lastPos = new PointF(target.x, target.y);
            return true;
        }
    }

    /** 松开摇杆：续接一小段并结束（willContinue=false）。返回 null 成功，否则错误描述。 */
    public static String release(MainAccessibilityService service) {
        synchronized (LOCK) {
            if (lastStroke == null) return null;
            PointF pos = lastPos != null ? lastPos : new PointF(0, 0);
            Path path = new Path();
            path.moveTo(pos.x, pos.y);
            // 路径必须非零长度，挪 1px 无感知
            path.lineTo(pos.x, pos.y - 1);
            android.accessibilityservice.GestureDescription.StrokeDescription stroke =
                    lastStroke.continueStroke(path, 0, 50, false);
            if (!dispatch(service, stroke)) {
                return "松开手势分发失败";
            }
            lastStroke = null;
            lastPos = null;
            if (holder != null) {
                holder.removeListener(FINISH_LISTENER);
                holder = null;
            }
            return null;
        }
    }

    /** 串行派发一段手势并等待完成（续接手势必须在前一段完成后派发） */
    private static boolean dispatch(MainAccessibilityService service,
                                    android.accessibilityservice.GestureDescription.StrokeDescription stroke) {
        boolean[] done = new boolean[]{false};
        service.runGesture(Collections.singleton(stroke), result -> {
            done[0] = result;
            synchronized (LOCK) {
                LOCK.notifyAll();
            }
        });
        long deadline = SystemClock.elapsedRealtime() + 5000;
        while (!done[0] && SystemClock.elapsedRealtime() < deadline) {
            try {
                LOCK.wait(100);
            } catch (InterruptedException ignored) {
            }
        }
        return done[0];
    }
}
