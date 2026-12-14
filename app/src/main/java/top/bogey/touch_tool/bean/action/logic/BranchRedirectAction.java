package top.bogey.touch_tool.bean.action.logic;

import android.graphics.Bitmap;
import android.graphics.Point;
import android.graphics.Rect;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionCheckResult;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.action.parent.DynamicPinsAction;
import top.bogey.touch_tool.bean.action.parent.ExecuteAction;
import top.bogey.touch_tool.bean.other.NodeInfo;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBoolean;
import top.bogey.touch_tool.bean.pin.pin_objects.PinObject;
import top.bogey.touch_tool.bean.pin.pin_objects.PinAdd;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_execute.PinBranchExecute;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_execute.PinExecute;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinNodePathString;
import top.bogey.touch_tool.bean.pin.special_pin.AlwaysShowPin;
import top.bogey.touch_tool.bean.save.model.LiteRTModel;
import top.bogey.touch_tool.bean.save.model.ModelResult;
import top.bogey.touch_tool.bean.save.model.ModelSaver;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.bean.task.Variable;
import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.service.TaskRunnable;
import top.bogey.touch_tool.ui.custom.float_view.MarkTargetFloatView;
import top.bogey.touch_tool.ui.custom.float_view.TouchPathFloatView;
import top.bogey.touch_tool.utils.AppUtil;
import top.bogey.touch_tool.utils.DisplayUtil;

/**
 * 分流跳转：多条分支规则从上到下逐条识别屏幕，
 * 首个命中的分支走对应的出线（跳转下一个节点/任务/结束由连线决定），
 * 全部未命中走「未命中」出线。命中时可选择点击目标后再跳转。
 */
public class BranchRedirectAction extends ExecuteAction implements DynamicPinsAction {
    private final static Pin morePin = new Pin(new PinBranchExecute(), 0, true);

    private final transient Pin addPin = new AlwaysShowPin(new PinAdd(morePin), R.string.branch_action_add, true);
    private final transient Pin elsePin = new Pin(new PinExecute(), R.string.branch_action_no_match, true);

    public BranchRedirectAction() {
        super(ActionType.BRANCH_REDIRECT);
        // 默认两个分支针脚，可以移除
        Pin secondPin = new Pin(new PinBranchExecute(), R.string.pin_execute, true, true);
        addPins(secondPin, addPin, elsePin);
    }

    public BranchRedirectAction(JsonObject jsonObject) {
        super(jsonObject);
        // 动态分支引脚与默认分支引脚同类，全部在 PinAdd 之前，一次 reAdd 全部吃回来
        reAddPins(morePin);
        reAddPins(addPin, elsePin);
    }

    @Override
    public List<Pin> getDynamicPins() {
        List<Pin> result = new ArrayList<>();
        boolean start = false;
        for (Pin pin : getPins()) {
            if (pin == addPin) start = false;
            if (start) result.add(pin);
            if (pin == outPin) start = true;
        }
        return result;
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        for (Pin branch : getDynamicPins()) {
            if (runnable.isCurrentInterrupt()) return;
            PinBranchExecute value = branch.getValue(PinBranchExecute.class);
            if (value == null) continue;
            BranchRule rule = value.getRule();
            if (!rule.isValid()) continue;

            Match match = matchRule(runnable, rule);
            if (match == null) return; // 中断
            if (!match.hit) continue;

            runnable.addLog(new top.bogey.touch_tool.bean.other.log.LogInfo(
                    new top.bogey.touch_tool.bean.other.log.NormalLog("分流跳转: 命中 " + rule)), 0);

            writeResultVar(runnable, rule.resultVar, true);
            if (rule.clickAfter && match.point != null) {
                click(runnable, match.point.x + rule.offsetX, match.point.y + rule.offsetY);
            }
            executeNext(runnable, branch);
            return;
        }

        // 全部未命中
        runnable.addLog(new top.bogey.touch_tool.bean.other.log.LogInfo(
                new top.bogey.touch_tool.bean.other.log.NormalLog("分流跳转: 全部未命中")), 0);
        executeNext(runnable, elsePin);
    }

    @Override
    public void check(ActionCheckResult result, Task task) {
        super.check(result, task);
        boolean needOcr = false;
        for (Pin branch : getDynamicPins()) {
            PinBranchExecute value = branch.getValue(PinBranchExecute.class);
            if (value != null && value.getRule().type == BranchRule.TYPE_OCR) needOcr = true;
        }
        if (needOcr && ModelSaver.getInstance().getModelList(LiteRTModel.ModelType.OCR).isEmpty()) {
            result.addResult(ActionCheckResult.ResultType.ERROR, R.string.check_need_ocr_module_error);
        }
    }

    //--------------------------------------------------------------------------------------------------

    private static class Match {
        final boolean hit;
        final Point point;

        Match(boolean hit, Point point) {
            this.hit = hit;
            this.point = point;
        }
    }

    // 带超时重试匹配；取反条件只查一次（未出现即命中，不等超时）
    private Match matchRule(TaskRunnable runnable, BranchRule rule) {
        long startTime = System.currentTimeMillis();
        while (true) {
            Match match = matchOnce(runnable, rule);
            if (match == null) return null;
            if (match.hit) return match;
            if (rule.not) return match;
            if (rule.timeout <= 0 || System.currentTimeMillis() - startTime >= rule.timeout) return match;
            runnable.sleep(200);
        }
    }

    private Match matchOnce(TaskRunnable runnable, BranchRule rule) {
        MainAccessibilityService service = MainApplication.getInstance().getService();
        Point point = null;
        boolean hit = false;

        switch (rule.type) {
            case BranchRule.TYPE_IMAGE -> {
                if (service == null) break;
                Bitmap bitmap = service.tryGetScreenShot();
                if (bitmap == null) break;
                Rect rect = DisplayUtil.matchTemplate(bitmap, rule.image.getImage(), rule.area.getValue(), rule.similarity, 1, false);
                hit = rect != null && !rect.isEmpty();
                if (hit) {
                    point = new Point(rect.centerX(), rect.centerY());
                    MarkTargetFloatView.showTargetArea(rect);
                }
            }
            case BranchRule.TYPE_NODE_TEXT -> {
                Rect area = rule.area.getValue();
                NodeInfo node = findNodeByIndex(NodeInfo.getActiveWindow() == null ? null :
                        NodeInfo.getActiveWindow().findChildrenByText(rule.text, area), rule.index);
                hit = node != null;
                if (hit) {
                    point = new Point(node.area.centerX(), node.area.centerY());
                    MarkTargetFloatView.showTargetArea(node.area);
                }
            }
            case BranchRule.TYPE_NODE_ID -> {
                Rect area = rule.area.getValue();
                NodeInfo node = findNodeByIndex(NodeInfo.getActiveWindow() == null ? null :
                        NodeInfo.getActiveWindow().findChildrenById(rule.id, area), rule.index);
                hit = node != null;
                if (hit) {
                    point = new Point(node.area.centerX(), node.area.centerY());
                    MarkTargetFloatView.showTargetArea(node.area);
                }
            }
            case BranchRule.TYPE_NODE_PATH -> {
                NodeInfo node = new PinNodePathString(rule.path).findNode(NodeInfo.getWindows(), true);
                hit = node != null;
                if (hit) {
                    point = new Point(node.area.centerX(), node.area.centerY());
                    MarkTargetFloatView.showTargetArea(node.area);
                }
            }
            case BranchRule.TYPE_COLOR -> {
                if (service == null) break;
                Bitmap bitmap = service.tryGetScreenShot();
                if (bitmap == null) break;
                List<Rect> rectList = DisplayUtil.matchColor(bitmap, rule.color, rule.area.getValue(), rule.similarity);
                hit = rectList != null && !rectList.isEmpty();
                if (hit) {
                    Rect rect = rectList.get(0);
                    point = new Point(rect.centerX(), rect.centerY());
                    MarkTargetFloatView.showTargetArea(rect);
                }
            }
            case BranchRule.TYPE_OCR -> {
                if (service == null) break;
                List<LiteRTModel> models = ModelSaver.getInstance().getModelList(LiteRTModel.ModelType.OCR);
                if (models.isEmpty()) break;
                Bitmap bitmap = service.tryGetScreenShot();
                if (bitmap == null) break;
                List<ModelResult> results = models.get(0).execute(service, bitmap, rule.similarity / 100f);
                for (ModelResult result : results) {
                    if (result.getValue() * 100 < rule.similarity) continue;
                    if (AppUtil.isStringContains(result.getText(), rule.text)) {
                        hit = true;
                        android.graphics.RectF area = result.getArea();
                        point = new Point((int) area.centerX(), (int) area.centerY());
                        MarkTargetFloatView.showTargetArea(new Rect((int) area.left, (int) area.top, (int) area.right, (int) area.bottom));
                        break;
                    }
                }
            }
            case BranchRule.TYPE_VARIABLE -> {
                Variable variable = findVariableByTitle(runnable.getTask(), rule.varName);
                hit = isTruthy(variable == null ? null : variable.getValue());
            }
        }

        if (rule.not) {
            // 未匹配到：取反。取反命中时没有可点击目标
            return new Match(!hit, null);
        }
        return new Match(hit, point);
    }

    private NodeInfo findNodeByIndex(List<NodeInfo> nodes, int index) {
        if (nodes == null || nodes.isEmpty()) return null;
        int i = Math.max(0, index);
        if (i >= nodes.size()) return null;
        return nodes.get(i);
    }

    private Variable findVariableByTitle(Task task, String title) {
        if (title == null || title.isEmpty()) return null;
        // 沿父任务链向上找，子任务也能引用主流程的变量（与 upFindVariable 语义一致）
        Task current = task;
        while (current != null) {
            for (Variable variable : current.getVariables()) {
                if (title.equals(variable.getTitle())) return variable;
            }
            current = current.getParent();
        }
        return null;
    }

    private boolean isTruthy(PinObject value) {
        if (value == null) return false;
        if (value instanceof PinBoolean pinBoolean) return pinBoolean.getValue();
        String s = value.toString();
        return s != null && !s.isEmpty() && !s.equalsIgnoreCase("false") && !"0".equals(s.trim());
    }

    private void writeResultVar(TaskRunnable runnable, String varTitle, boolean value) {
        if (varTitle == null || varTitle.isEmpty()) return;
        Variable variable = findVariableByTitle(runnable.getTask(), varTitle);
        if (variable != null) variable.setSaveValue(new PinBoolean(value));
    }

    private void click(TaskRunnable runnable, int x, int y) {
        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service == null) return;
        service.runGesture(x, y, 50, null);
        TouchPathFloatView.showGesture(x, y);
    }
}
