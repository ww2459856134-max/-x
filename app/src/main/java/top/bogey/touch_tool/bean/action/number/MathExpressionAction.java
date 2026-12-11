package top.bogey.touch_tool.bean.action.number;

import com.google.gson.JsonObject;

import net.objecthunter.exp4j.Expression;
import net.objecthunter.exp4j.ExpressionBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.action.parent.CalculateAction;
import top.bogey.touch_tool.bean.action.parent.DynamicPinsAction;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinDouble;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinNumber;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinAutoPinString;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinString;
import top.bogey.touch_tool.bean.pin.special_pin.NotLinkAblePin;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.service.TaskRunnable;

public class MathExpressionAction extends CalculateAction implements DynamicPinsAction {
    private final transient Pin expressionPin = new NotLinkAblePin(new PinAutoPinString(), R.string.math_expression_action_express);
    private final transient Pin resultPin = new Pin(new PinDouble(), R.string.math_expression_action_result, true);

    public MathExpressionAction() {
        super(ActionType.MATH_EXPRESSION);
        addPins(expressionPin, resultPin);
    }

    public MathExpressionAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(expressionPin, resultPin);
        reAddPins(new Pin(new PinDouble()));
    }

    // 编译缓存：同一表达式 + 变量集只 tokenize/编译一次（第八轮 P1-1）。
    // 放在循环里时原来每次迭代都重新编译；缓存 64 个，超限整体清空防无界增长。
    private static final Map<String, Expression> EXPRESSION_CACHE = new ConcurrentHashMap<>();
    private static final int EXPRESSION_CACHE_MAX = 64;

    @Override
    public void calculate(TaskRunnable runnable, Pin pin) {
        PinString expression = getPinValue(runnable, expressionPin);
        String expressionStr = expression.getValue();
        if (expressionStr == null || expressionStr.isEmpty()) return;

        List<Pin> dynamicPins = getDynamicPins();
        try {
            StringBuilder keyBuilder = new StringBuilder(expressionStr);
            for (Pin dynamicPin : dynamicPins) keyBuilder.append('#').append(dynamicPin.getTitle());
            if (EXPRESSION_CACHE.size() >= EXPRESSION_CACHE_MAX) EXPRESSION_CACHE.clear();
            Expression exp = EXPRESSION_CACHE.computeIfAbsent(keyBuilder.toString(), key -> {
                ExpressionBuilder builder = new ExpressionBuilder(expressionStr);
                dynamicPins.forEach(dynamicPin -> builder.variable(dynamicPin.getTitle()));
                return builder.build();
            });

            // exp4j 的 setVariable/evaluate 非线程安全，并行分支共享同一缓存实例时串行化
            synchronized (exp) {
                dynamicPins.forEach(dynamicPin -> {
                    PinNumber<?> value = getPinValue(runnable, dynamicPin);
                    exp.setVariable(dynamicPin.getTitle(), value.doubleValue());
                });
                double result = exp.evaluate();
                resultPin.getValue(PinDouble.class).setValue(result);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    @Override
    public List<Pin> getDynamicPins() {
        List<Pin> pins = new ArrayList<>();
        boolean start = false;
        for (Pin pin : getPins()) {
            if (start) pins.add(pin);
            if (pin == resultPin) start = true;
        }
        return pins;
    }

    // 新画布编辑器在公式编辑完成后调用重建动态针脚；
    // X 版表达式是固定针脚（NotLinkAblePin），无需重建，保留兼容空实现
    public void resetDynamicPins(Task task) {
    }
}
