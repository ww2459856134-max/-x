@file:Suppress("unused")

package top.bogey.touch_tool.rust

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Point
import android.util.Base64
import android.util.Log
import android.os.SystemClock
import top.bogey.touch_tool.MainApplication
import top.bogey.touch_tool.bean.pin.pin_objects.PinObject
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinString
import top.bogey.touch_tool.ui.custom.float_view.StickScreenFloatView
import top.bogey.touch_tool.utils.DisplayUtil
import top.bogey.touch_tool.utils.EAnchor
import top.bogey.touch_tool.utils.float_window_manager.FloatWindow
import uniffi.touch_tool_core.FfiFindImageRequest
import uniffi.touch_tool_core.FfiMatchResult
import uniffi.touch_tool_core.FfiStickRequest
import uniffi.touch_tool_core.HostPlatform

/**
 * Rust 引擎的宿主钩子实现：Rust 侧调度，本类只做平台副作用。
 *
 * 关键对接点（全部复用现有代码，零新 JNI）：
 * - 识图 → DisplayUtil.matchTemplateResult（现成 Java 静态封装，底层走
 *   native-lib.cpp 的 OpenCV 管线：TM_CCOEFF_NORMED + GPU + 多尺度 + 灰度）
 * - 贴图 → StickScreenFloatView.showStick（现成浮窗）
 * - 等待 → SystemClock.sleep
 *
 * 日志双通道：Log.d（logcat 排查）+ logSink（任务日志树，RustEngineBridge 注入）。
 * logSink 用 java.util.function.Consumer：Java 侧方法引用可直接传入。
 */
class TouchHostPlatform(private val logSink: java.util.function.Consumer<String>? = null) : HostPlatform {

    // ===== 识图 =====
    override fun findImage(req: FfiFindImageRequest): FfiMatchResult? {
        // 源图：引擎传了数据线图就用它；None = 取当前屏幕截图（对齐 FindImageAction.find）
        val source: Bitmap? = if (req.source != null) {
            decodeImage(req.source)
        } else {
            MainApplication.getInstance().service?.tryGetScreenShot()
        }
        // 帧为空按未命中返回（对齐 Java：禁止空帧进入匹配链）
        if (source == null || source.isRecycled) return null

        val template = decodeImage(req.template) ?: return null
        val result = DisplayUtil.matchTemplateResult(
            source,
            template,
            null,                       // ROI：引擎未传（Java 端 find 也不读 areaPin）
            req.similarity.toInt(),
            req.scaleIndex.toInt(),     // 多尺度档位（match_image_scale 数组下标）
            req.canny
        )
        template.recycle()
        return result?.let {
            FfiMatchResult(
                left = it.area.left.toDouble(),
                top = it.area.top.toDouble(),
                right = it.area.right.toDouble(),
                bottom = it.area.bottom.toDouble(),
                score = it.value            // 0..1，引擎侧 resultSimilarity = score*100
            )
        }
    }

    // ===== 贴图 =====
    override fun showStick(req: FfiStickRequest): String {
        val tag = StickScreenFloatView.showStick(
            PinString().apply { setValue(req.value) } as PinObject,
            anchorByText(req.anchor),
            anchorByText(req.gravity),
            Point(req.posX.toInt(), req.posY.toInt())
        )
        // 自动关闭（对齐 StickScreenAction.execute：主线程 postDelayed 移除）
        if (req.autoCloseSecs > 0 && tag != null) {
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                FloatWindow.dismiss(tag)
            }, req.autoCloseSecs * 1000L)
        }
        return tag ?: ""
    }

    // ===== 等待 / 日志 =====
    override fun sleep(ms: ULong) {
        SystemClock.sleep(ms.toLong())
    }

    override fun log(text: String) {
        Log.d(TAG, text)
        logSink?.accept(text)
    }

    // ===== 工具 =====

    /** PinImage Base64 → Bitmap（对齐 PinImage.getImage：Base64.NO_WRAP） */
    private fun decodeImage(base64: String?): Bitmap? {
        if (base64.isNullOrEmpty()) return null
        return try {
            val bytes = Base64.decode(base64, Base64.NO_WRAP)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (e: Exception) {
            Log.w(TAG, "模板图解码失败", e)
            null
        }
    }

    /**
     * 锚点文本 → EAnchor（对齐 string_array.xml 的 anchor 数组顺序）：
     * 左上/上/右上/左/中/右/左下/下/右下
     */
    private fun anchorByText(text: String): EAnchor {
        return when (text) {
            "左上" -> EAnchor.TOP_LEFT
            "上" -> EAnchor.TOP_CENTER
            "右上" -> EAnchor.TOP_RIGHT
            "左" -> EAnchor.CENTER_LEFT
            "中" -> EAnchor.CENTER
            "右" -> EAnchor.CENTER_RIGHT
            "左下" -> EAnchor.BOTTOM_LEFT
            "下" -> EAnchor.BOTTOM_CENTER
            "右下" -> EAnchor.BOTTOM_RIGHT
            else -> EAnchor.CENTER // 旧任务缺省（PinSingleSelect 默认 index 4 = CENTER）
        }
    }

    companion object {
        private const val TAG = "TouchRustHost"
    }
}

/**
 * 自检冒烟平台：什么都不做（识图未命中、贴图无、等待空转）。
 * 只用于 RustEngineManager 的引擎冒烟测试：确认原生库可用、任务可解析可执行。
 */
object RustSmokeHost : HostPlatform {
    override fun findImage(req: FfiFindImageRequest): FfiMatchResult? = null
    override fun showStick(req: FfiStickRequest): String = ""
    override fun sleep(ms: ULong) {}
    override fun log(text: String) {}
}
