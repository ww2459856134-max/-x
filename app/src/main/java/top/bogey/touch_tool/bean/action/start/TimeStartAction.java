package top.bogey.touch_tool.bean.action.start;

import com.google.gson.JsonObject;

import java.util.Calendar;
import java.util.HashMap;
import java.util.Map;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionCheckResult;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBoolean;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinSingleSelect;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinDate;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinInteger;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinPeriodic;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinTime;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinString;
import top.bogey.touch_tool.bean.pin.special_pin.NotLinkAblePin;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.service.TaskRunnable;
import top.bogey.touch_tool.utils.AppUtil;
import top.bogey.touch_tool.utils.VariableInterpolation;

public class TimeStartAction extends StartAction {
    private final transient Pin showTimeLogPin = new NotLinkAblePin(new PinBoolean(true), R.string.time_start_action_show_time_log);
    private final transient Pin datePin = new Pin(new PinDate(), R.string.time_start_action_date) {
        @Override
        public boolean showAble(Task context) {
            return showDateLine();
        }

        @Override
        public boolean isHide() {
            return !showDateLine();
        }
    };
    private final transient Pin timePin = new Pin(new PinTime(), R.string.time_start_action_time) {
        @Override
        public boolean showAble(Task context) {
            return showDateLine();
        }

        @Override
        public boolean isHide() {
            return !showDateLine();
        }
    };
    private final transient Pin periodic = new Pin(new PinPeriodic(), R.string.time_start_action_periodic) {
        @Override
        public boolean showAble(Task context) {
            return showDateLine();
        }

        @Override
        public boolean isHide() {
            return !showDateLine();
        }
    };
    // 多时间点：每天固定的 HH:mm[:ss] 列表（如 08:00,12:30,21:00），留空不用；支持连线传入或 {变量} 插值
    private final transient Pin timesPin = new Pin(new PinString(), R.string.time_start_action_times) {
        @Override
        public boolean showAble(Task context) {
            return showTimesLine();
        }

        @Override
        public boolean isHide() {
            return !showTimesLine();
        }
    };
    // 倒计时：从设置时刻起 X 分钟后执行一次，触发后自动清零，0 = 关闭
    private final transient Pin countdownPin = new Pin(new PinInteger(0), R.string.time_start_action_countdown) {
        @Override
        public boolean showAble(Task context) {
            return showCountdownLine();
        }

        @Override
        public boolean isHide() {
            return !showCountdownLine();
        }
    };
    // 星期过滤：仅多时间点模式生效，1~7 表示周一~周日，逗号分隔（如 1,2,3,4,5），留空 = 每天
    private final transient Pin daysPin = new Pin(new PinString(""), R.string.time_start_action_days) {
        @Override
        public boolean showAble(Task context) {
            return showTimesLine();
        }

        @Override
        public boolean isHide() {
            return !showTimesLine();
        }
    };
    // 生效模式：0=默认模式(日期+间隔) 1=多段时间(多时间点) 2=倒计时模式；新建卡片默认"默认模式"（精简形态）
    private final transient Pin modePin = new Pin(new PinSingleSelect(R.array.time_start_mode, 0), R.string.time_start_action_mode);
    // 倒计时单位：0=分钟（旧任务缺省兼容） 1=秒，仅倒计时模式显示
    private final transient Pin unitPin = new Pin(new PinSingleSelect(R.array.time_start_countdown_unit, 0), R.string.time_start_action_unit) {
        @Override
        public boolean showAble(Task context) {
            return showCountdownLine();
        }

        @Override
        public boolean isHide() {
            return !showCountdownLine();
        }
    };
    // 倒计时序列/变量：填单个值（支持 {变量} 插值，触发后循环重计）或逗号分隔阶梯（如 10,30,60，逐轮递进循环）；留空则用上方数值针脚（仅一次）
    private final transient Pin countdownSeqPin = new Pin(new PinString(""), R.string.time_start_action_countdown_seq) {
        @Override
        public boolean showAble(Task context) {
            return showCountdownLine();
        }

        @Override
        public boolean isHide() {
            return !showCountdownLine();
        }
    };
    // 阶梯步进索引（内部针脚，不显示）：记录下次倒计时取序列第几项
    private final transient Pin seqStepPin = new NotLinkAblePin(new PinInteger(0), R.string.time_start_action_seq_step) {
        @Override
        public boolean showAble(Task context) {
            return false;
        }

        @Override
        public boolean isHide() {
            return true;
        }
    };

    public TimeStartAction() {
        super(ActionType.TIME_START);
        // 新针脚必须追加在末尾，旧任务按位置同步
        addPins(showTimeLogPin, datePin, timePin, periodic, timesPin, countdownPin, daysPin, modePin, unitPin, countdownSeqPin, seqStepPin);
    }

    public TimeStartAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(showTimeLogPin, datePin, timePin, periodic, timesPin, countdownPin, daysPin, modePin, unitPin, countdownSeqPin, seqStepPin);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        super.execute(runnable, pin);
        executeNext(runnable, executePin);
    }

    public long getStartTime() {
        long date = datePin.getValue(PinDate.class).getValue();
        long time = timePin.getValue(PinTime.class).getValue();
        return AppUtil.mergeDateTime(date, time);
    }

    public long getPeriodic() {
        return periodic.getValue(PinPeriodic.class).getValue();
    }

    public boolean isShowTimeLog() {
        return showTimeLogPin.getValue(PinBoolean.class).getValue();
    }

    public long getCountdownMinutes() {
        return countdownPin.getValue(PinInteger.class).getValue();
    }

    /** 倒计时毫秒数：数值 × 单位（分钟/秒），旧任务缺省单位按分钟 */
    public long getCountdownMillis() {
        long value = getCountdownMinutes();
        if (value <= 0) return 0;
        PinSingleSelect unit = unitPin.getValue(PinSingleSelect.class);
        int index = unit != null ? unit.getIndex() : 0;
        return value * (index == 1 ? 1000L : 60 * 1000L);
    }

    /** 是否配置了倒计时（数值针脚或序列针脚任一有值） */
    public boolean hasCountdown() {
        if (getCountdownMillis() > 0) return true;
        String seq = countdownSeqPin.getValue(PinString.class).getValue();
        return seq != null && !seq.trim().isEmpty();
    }

    /** 序列针脚原始文本（未插值），空表示未使用 */
    public String getCountdownSeq() {
        String seq = countdownSeqPin.getValue(PinString.class).getValue();
        return seq != null ? seq.trim() : "";
    }

    /** 阶梯步进索引（内部针脚） */
    private int getSeqStep() {
        return seqStepPin.getValue(PinInteger.class).getValue();
    }

    /**
     * 有效倒计时毫秒数（带变量插值 + 阶梯解析）：
     * 序列针脚有值时优先——单个值（支持 {变量}，触发后由 advanceCountdown 保持循环），
     * 或逗号分隔阶梯（10,30,60 逐轮递进，走完一轮回到开头循环）；留空则退回数值针脚（仅一次）。
     */
    public long getEffectiveCountdownMillis(Task task) {
        String seq = getCountdownSeq();
        if (seq.isEmpty()) return getCountdownMillis();
        if (task != null && seq.contains("{")) {
            try {
                seq = VariableInterpolation.interpolate(task, seq);
            } catch (Exception ignored) {
            }
        }
        String[] parts = seq.split("[,，]");
        if (parts.length == 0) return 0;
        int step = getSeqStep();
        step = ((step % parts.length) + parts.length) % parts.length;
        String part = parts[step].trim();
        if (part.isEmpty()) return 0;
        long value;
        try {
            value = Long.parseLong(part);
        } catch (NumberFormatException e) {
            return 0;
        }
        if (value <= 0) return 0;
        PinSingleSelect unit = unitPin.getValue(PinSingleSelect.class);
        int index = unit != null ? unit.getIndex() : 0;
        return value * (index == 1 ? 1000L : 60 * 1000L);
    }

    /**
     * 触发后推进倒计时状态（在触发链调用，调用方负责保存任务）：
     * 用序列针脚时步进到下一项（末项回到开头，实现循环）；仅用数值针脚时清零（保持老的一次性行为）。
     */
    public void advanceCountdown() {
        String seq = getCountdownSeq();
        if (seq.isEmpty()) {
            resetCountdown();
            return;
        }
        String[] parts = seq.split("[,，]");
        int len = Math.max(1, parts.length);
        seqStepPin.setValue(new PinInteger((getSeqStep() + 1) % len));
    }

    // ==================== 按生效模式动态显隐针脚 ====================
    // mode 0=默认模式(日期+间隔,精简) 1=多段时间(多时间点) 2=倒计时模式

    private int modeIndex() {
        PinSingleSelect select = modePin.getValue(PinSingleSelect.class);
        return select != null ? select.getIndex() : 0;
    }

    /** 是否处于倒计时模式（生效模式第 2 项） */
    public boolean isCountdownMode() {
        return modeIndex() == 2;
    }

    /** 当前生效模式序号（0=默认模式 1=多段时间 2=倒计时模式），供卡片角标展示 */
    public int getModeIndexPublic() {
        return modeIndex();
    }

    private boolean showTimesLine() {
        return modeIndex() == 1;
    }

    private boolean showDateLine() {
        return modeIndex() == 0;
    }

    private boolean showCountdownLine() {
        return modeIndex() == 2;
    }

    /** 倒计时触发后清零，保证只执行一次 */
    public void resetCountdown() {
        countdownPin.setValue(new PinInteger(0));
    }

    /** 星期过滤集合：用户输入 1~7（周一~周日），映射到 Calendar.DAY_OF_WEEK；空集合 = 不限。 */
    public java.util.Set<Integer> getAllowedDays() {
        java.util.Set<Integer> days = new java.util.HashSet<>();
        String value = daysPin.getValue(PinString.class).getValue();
        if (value == null) return days;
        for (String part : value.split("[,，\\s]+")) {
            if (part.trim().isEmpty()) continue;
            try {
                int d = Integer.parseInt(part.trim());
                if (d >= 1 && d <= 7) days.add(d == 7 ? Calendar.SUNDAY : d + 1);
            } catch (NumberFormatException ignored) {
            }
        }
        return days;
    }


    // 统一计算下一次触发时间，返回毫秒时间戳，不再需要排期返回 -1
    public long getNextStartTime(long current) {
        return getNextStartTime(current, null);
    }

    /** 倒计时线：现在起 X 分钟/秒后（按单位针脚，序列/变量优先）；未启用返回 -1。 */
    private long nextCountdown(long current, Task task) {
        long countdown = getEffectiveCountdownMillis(task);
        return countdown > 0 ? current + countdown : -1;
    }

    /** 多时间点线：每天 HH:mm[:ss] 列表 + 星期过滤，最近的下一个；未启用返回 -1。 */
    private long nextTimes(long current, Task task) {
        String times = timesPin.getValue(PinString.class).getValue();
        if (task != null && times != null && times.contains("{")) {
            try {
                times = VariableInterpolation.interpolate(task, times);
            } catch (Exception ignored) {
            }
        }
        if (times == null || times.trim().isEmpty()) return -1;
        java.util.Set<Integer> allowed = getAllowedDays();
        long best = -1;
        for (String part : times.split("[,，]")) {
            String[] hms = part.trim().split(":");
            if (hms.length != 2 && hms.length != 3) continue;
            try {
                int hour = Integer.parseInt(hms[0].trim());
                int minute = Integer.parseInt(hms[1].trim());
                int second = hms.length == 3 ? Integer.parseInt(hms[2].trim()) : 0;
                if (hour < 0 || hour > 23 || minute < 0 || minute > 59 || second < 0 || second > 59) continue;
                Calendar calendar = Calendar.getInstance();
                calendar.setTimeInMillis(current);
                calendar.set(Calendar.HOUR_OF_DAY, hour);
                calendar.set(Calendar.MINUTE, minute);
                calendar.set(Calendar.SECOND, second);
                calendar.set(Calendar.MILLISECOND, 0);
                // 星期过滤：当天不允许（或已过）时向后逐日找最近允许的日子，最多找 8 天
                for (int i = 0; i < 8; i++) {
                    if (calendar.getTimeInMillis() > current && allowed.contains(calendar.get(Calendar.DAY_OF_WEEK))) break;
                    calendar.add(Calendar.DAY_OF_MONTH, 1);
                }
                if (calendar.getTimeInMillis() <= current) continue;
                if (best < 0 || calendar.getTimeInMillis() < best) best = calendar.getTimeInMillis();
            } catch (NumberFormatException ignored) {
            }
        }
        return best;
    }

    /** 日期+时间线：固定起点 + 可选间隔循环；未启用返回 -1。 */
    private long nextDatePeriodic(long current) {
        long next = getStartTime();
        if (next <= 0) return -1;
        long periodicValue = getPeriodic();
        if (periodicValue > 0) {
            long l = current - next;
            if (l > 0) {
                int loop = (int) Math.ceil(l * 1f / periodicValue);
                next = next + loop * periodicValue;
                // 如果算出的下个开始时间没有大于现在时间30s，应该是算错了，下个开始时间再加个间隔
                if (next - current < 30 * 1000) next += periodicValue;
            }
        }
        return next < current ? -1 : next;
    }

    public long getNextStartTime(long current, Task task) {
        // 生效模式：0=默认模式(日期+间隔) 1=多段时间(多时间点) 2=倒计时模式
        int mode = 0;
        PinSingleSelect select = modePin.getValue(PinSingleSelect.class);
        if (select != null) mode = select.getIndex();

        switch (mode) {
            case 1:
                return nextTimes(current, task);
            case 2:
                return nextCountdown(current, task);
            default:
                return nextDatePeriodic(current);
        }
    }

    @Override
    public void check(ActionCheckResult result, Task task) {
        super.check(result, task);
        if (!SettingSaver.PERMISSION_EXACT_ALARM.get()) {
            result.addResult(ActionCheckResult.ResultType.ERROR, R.string.check_need_exact_alarm_permission_error);
        }
    }
}
