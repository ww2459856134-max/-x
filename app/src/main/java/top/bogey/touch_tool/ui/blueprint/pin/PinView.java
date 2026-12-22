package top.bogey.touch_tool.ui.blueprint.pin;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PointF;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;

import com.google.android.material.button.MaterialButton;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.Action;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.PinInfo;
import top.bogey.touch_tool.bean.pin.PinListener;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBase;
import top.bogey.touch_tool.bean.pin.pin_objects.PinObject;
import top.bogey.touch_tool.bean.pin.special_pin.AlwaysShowPin;
import top.bogey.touch_tool.bean.pin.special_pin.NotShowPin;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.ui.blueprint.BlueprintView;
import top.bogey.touch_tool.ui.blueprint.card.ActionCard;
import top.bogey.touch_tool.ui.blueprint.card.IDynamicPinCard;
import top.bogey.touch_tool.ui.blueprint.pin_slot.PinSlotView;
import top.bogey.touch_tool.ui.blueprint.pin_widget.PinWidget;
import top.bogey.touch_tool.utils.DisplayUtil;

public abstract class PinView extends FrameLayout implements PinListener {
    private static PinObject copyValue;

    protected final ActionCard card;
    protected final Pin pin;
    protected final boolean custom;

    protected PinSlotView slotView;

    // 折叠态（卡片只显示一排接口）：不为隐藏的按钮创建视图，展开时统一补上
    private boolean expandMode = false;

    /** 卡片展开/折叠时切换针脚形态：true = 折叠态（轻量），false = 展开态（完整） */
    public void applyExpandMode(boolean light) {
        if (expandMode == light) return;
        expandMode = light;
        init();
    }

    public PinView(@NonNull Context context, ActionCard card, Pin pin, boolean custom) {
        super(context);
        this.card = card;
        this.pin = pin;
        this.custom = custom;

        pin.addListener(this);
    }

    protected void init() {
        ViewGroup slotBox = getSlotBox();
        if (slotBox != null) {
            slotBox.removeAllViews();
            PinInfo info = PinInfo.getPinInfo(pin.getValue());
            try {
                Constructor<? extends PinSlotView> constructor = info.getSlot().getConstructor(Context.class, Pin.class);
                slotView = constructor.newInstance(getContext(), pin);
                slotBox.addView(slotView);
            } catch (IllegalAccessException | InstantiationException | NoSuchMethodException | InvocationTargetException e) {
                e.printStackTrace();
            }
        }

        // 折叠态：卡片只有一排接口，复制/删除/拖拽按钮本来就不可见，
        // 这里直接不建，等卡片展开（applyExpandMode）时再补。是否可删仍按原规则登记，
        // 展开时据此设置可见性与点击行为
        // card 可为 null（PinCachedView 缓存视图无宿主卡片），折叠态直接按可展开处理
        expandMode = card == null || card.isLightPin(pin.getId());

        Button removeButton = getRemoveButton();
        if (removeButton != null) {
            // 动态针脚可直接删；普通参数针脚走「打标记」的软删除，位置和值都保留
            boolean removable = pin.isDynamic() || pin.canRemove();
            if (expandMode) {
                removeButton.setVisibility(GONE);
            } else {
                removeButton.setVisibility(removable ? VISIBLE : GONE);
                removeButton.setOnClickListener(v -> {
                    if (pin.isDynamic()) card.removePin(pin);
                    else card.softRemovePin(pin);
                });
            }
        }

        // 拖动柄只出现在可拖动排序的卡片里，且只给动态添加的针脚做提示
        Button dragButton = getDragButton();
        if (dragButton != null) {
            boolean dragAble = !expandMode && card instanceof IDynamicPinCard && pin.isDynamic();
            dragButton.setVisibility(dragAble ? VISIBLE : GONE);
        }

        Button copyButton = getCopyAndPasteButton();
        if (copyButton != null && !expandMode) {
            copyButton.setOnClickListener(v -> {
                if (copyValue == null || !pin.isSameClass(copyValue)) {
                    copyValue = (PinObject) pin.getValue().copy();
                    BlueprintView.tryRefreshPinView();
                } else {
                    pin.getValue().sync(copyValue);
                    refreshPin();
                    copyValue = null;
                    BlueprintView.tryRefreshPinView();
                }
            });
        }

        refreshPin();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        // 抑制一下recycleView的滚动，让针脚连线能够生效
        if (card instanceof IDynamicPinCard dynamicPinCard) {
            float x = event.getX();
            float y = event.getY();
            if (event.getAction() == MotionEvent.ACTION_DOWN) {
                PointF pointF = DisplayUtil.getLocationRelativeToView(this, card);
                if (card.getLinkAblePinView((x + pointF.x) * card.getScaleX(), (y + pointF.y) * card.getScaleY()) == this) {
                    dynamicPinCard.suppressLayout();
                }
            }
        }
        return super.onTouchEvent(event);
    }

    public abstract Button getRemoveButton();

    // 可拖动排序的针脚布局提供拖动柄，其余返回 null
    public Button getDragButton() {
        return null;
    }

    public abstract ViewGroup getSlotBox();

    public abstract TextView getTitleView();

    public abstract ViewGroup getWidgetBox();

    public abstract Button getCopyAndPasteButton();

    public void refreshPin() {
        if (slotView != null) slotView.setLinked(pin.isLinked());

        TextView textView = getTitleView();
        if (textView != null) {
            textView.setVisibility(VISIBLE);
            textView.setText(pin.getTitle());
            if (pin.getTitle() == null || pin.getTitle().isEmpty()) {
                if (pin.isVertical()) {
                    textView.setText(R.string.pin_execute);
                } else {
                    textView.setVisibility(GONE);
                }
            }
        }

        refreshCopyButton();

        // 长按针脚标题：快速预览当前值（画布场景下由 CardLayoutView 的长按统一处理，这里兜底普通场景）
        TextView titleView = getTitleView();
        if (titleView != null) {
            titleView.setOnLongClickListener(v -> {
                PinValuePopup.showAsDropDown(v, pin);
                return true;
            });
        }

        ViewGroup widgetBox = getWidgetBox();
        if (widgetBox != null) {
            widgetBox.removeAllViews();

            PinInfo info = PinInfo.getPinInfo(pin.getValue());
            if (info != null) {
                Class<? extends PinWidget<? extends PinBase>> widgetClass = info.getWidget();
                if (widgetClass != null) {
                    try {
                        PinWidget<? extends PinBase> widget = widgetClass.getConstructor(Context.class, ActionCard.class, PinView.class, info.getClazz(), boolean.class).newInstance(getContext(), card, this, pin.getValue(), custom);
                        widgetBox.addView(widget);
                    } catch (Exception e) {
                        Log.d("TAG", "refreshPin: " + info);
                        e.printStackTrace();
                    }
                }
            }
        }
    }

    public void refreshCopyButton() {
        MaterialButton button = (MaterialButton) getCopyAndPasteButton();
        if (button == null || expandMode) return;

        boolean visible = (pin.getValue() instanceof PinObject) && (!pin.isLinked());
        button.setVisibility(visible ? View.VISIBLE : View.GONE);

        if (copyValue == null || !pin.isSameClass(copyValue)) {
            button.setIconResource(R.drawable.icon_copy);
        } else {
            button.setIconResource(R.drawable.icon_content_paste);
        }
    }

    public void expand(Action.ExpandType expandType) {
        // 缓存视图（PinCachedView）无宿主卡片，形态固定，跟随卡片展开无意义
        if (card == null) return;
        // 形态始终跟着卡片走（造卡时卡片已设好折叠态，这里再对齐一次成本极低）
        boolean light = card.isLightPin(pin.getId());
        if (expandMode != light) {
            expandMode = light;
            init();
        }
        if (pin instanceof AlwaysShowPin) return;
        // 用户删除的针脚：直接不渲染，但数据仍在列表原位，随时可以恢复
        if (pin.isRemoved()) {
            setVisibility(GONE);
            return;
        }
        if (pin instanceof NotShowPin) {
            setVisibility(GONE);
            return;
        }

        if (pin.showAble(card.getTask())) {
            // 全显示
            if (expandType == Action.ExpandType.FULL) {
                setVisibility(VISIBLE);
            } else {
                // 连接不为空，必须显示
                if (pin.getLinks().isEmpty()) {
                    // 半开的显示非隐藏针脚
                    if (expandType == Action.ExpandType.HALF) {
                        if (pin.isHide()) setVisibility(GONE);
                        else setVisibility(VISIBLE);
                    } else setVisibility(GONE);
                } else {
                    setVisibility(VISIBLE);
                }
            }
        } else {
            setVisibility(GONE);
        }
    }

    public PointF getSlotPosInLayout(float scale) {
        View view = getSlotBox();
        // 缓存视图无宿主卡片，不存在画布坐标语义，给安全零值
        if (card == null) return new PointF(0, 0);
        PointF pos = DisplayUtil.getLocationRelativeToView(view, card);
        pos.x *= scale;
        pos.y *= scale;
        if (pin.isVertical()) {
            pos.x += view.getWidth() * scale / 2;
            if (pin.isOut()) {
                pos.y += view.getHeight() * scale;
            }
        } else {
            pos.y += view.getHeight() * scale / 2;
            if (pin.isOut()) {
                pos.x += view.getWidth() * scale;
            }
        }
        pos.offset(card.getX(), card.getY());
        return pos;
    }

    public ActionCard getCard() {
        return card;
    }

    public Pin getPin() {
        return pin;
    }

    @ColorInt
    public int getPinColor() {
        if (slotView != null) return slotView.getPinColor();
        return Color.GRAY;
    }

    private boolean linkHint = false;

    // 连线提示：拖动针脚时高亮可连接的针脚（底色 + 描边用针脚自身颜色，一眼区分类型）
    public void setLinkHint(boolean hint) {
        if (linkHint == hint) return;
        linkHint = hint;
        if (hint) {
            android.graphics.drawable.GradientDrawable drawable = new android.graphics.drawable.GradientDrawable();
            drawable.setColor(DisplayUtil.getAttrColor(getContext(), com.google.android.material.R.attr.colorSecondaryContainer));
            drawable.setCornerRadius(DisplayUtil.dp2px(getContext(), 6));
            drawable.setStroke((int) DisplayUtil.dp2px(getContext(), 1.5f), getPinColor());
            setBackground(drawable);
        } else {
            setBackground(null);
        }
    }

    @Override
    public void onLinkedTo(Task task, Pin origin, Pin to) {
        post(this::refreshPin);
    }

    @Override
    public void onUnLinkedFrom(Task task, Pin origin, Pin from) {
        post(this::refreshPin);
    }

    @Override
    public void onValueReplaced(Task task, Pin origin, PinBase value) {
        post(this::init);
    }

    @Override
    public void onValueUpdated(Task task, Pin origin, PinBase value) {
        // 值更新只重排本卡（可见性可能随值变化），不再触发全画布刷新（编辑器专项 #1）；
        // 折叠/删除等显式操作仍走 refreshPinsExpand 的全量路径
        if (card != null) post(card::refreshPinsExpandLocal);
    }

    @Override
    public void onTitleChanged(Pin origin, String title) {
        post(this::refreshPin);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        // 针脚视图会被列表回收后重新挂回来，重新挂载时要把监听补上
        pin.addListener(this);
    }

    @Override
    protected void onDetachedFromWindow() {
        pin.removeListener(this);
        super.onDetachedFromWindow();
    }
}
