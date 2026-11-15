package top.bogey.touch_tool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import top.bogey.touch_tool.bean.action.Action;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinString;
import top.bogey.touch_tool.bean.save.task.TaskMigrator;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.utils.GsonUtil;

/**
 * 存档兼容性测试（纯 JVM，不需要模拟器）。
 * <p>
 * 目标是守住两类回归：
 * 1. 给字段加 {@code @SerializedName} 之后，JSON 结构必须与改动前完全一致；
 * 2. 老数据（没有 schemaVersion）能正常读出，并且不被误判成损坏。
 */
public class SchemaCompatTest {

    /** 新增注解不能改变任何 JSON key 的名字 */
    @Test
    public void serializedNameKeepsJsonKeys() {
        Task task = new Task();
        String json = GsonUtil.toJson(task);
        JsonObject obj = JsonParser.parseString(json).getAsJsonObject();

        // 这些 key 是历史存档里真实存在的，一旦消失说明 @SerializedName 绑错了名字
        assertTrue("缺少 createTime 字段", obj.has("createTime"));
        assertTrue("缺少 actionManager 字段", obj.has("actionManager"));
        assertTrue("缺少 tagManager 字段", obj.has("tagManager"));
        assertTrue("缺少 flag 字段", obj.has("flag"));
    }

    /** 往返序列化必须稳定：toJson → fromJson → toJson 两次结果一致 */
    @Test
    public void roundTripIsStable() {
        Task task = new Task();
        task.setTitle("测试任务");

        String first = GsonUtil.toJson(task);
        Task back = GsonUtil.gson.fromJson(first, Task.class);
        assertNotNull(back);
        String second = GsonUtil.toJson(back);

        assertEquals("往返后 JSON 结构发生了变化", first, second);
    }

    /** 老数据没有 schemaVersion，应当被识别为 0 并迁移到当前版本 */
    @Test
    public void oldDataWithoutVersionIsMigrated() {
        JsonObject old = JsonParser.parseString("{\"createTime\":123,\"flag\":1}").getAsJsonObject();

        assertEquals("老数据版本应当是 0", 0, TaskMigrator.readVersion(old));

        JsonObject migrated = TaskMigrator.migrate(old);
        assertNotNull(migrated);
        assertEquals("迁移后应等于当前版本", TaskMigrator.currentVersion(), TaskMigrator.readVersion(migrated));
        assertEquals("迁移不能改动业务字段", 123, migrated.get("createTime").getAsLong());
        assertEquals("迁移不能改动业务字段", 1, migrated.get("flag").getAsInt());
    }

    /** 来自更高版本的数据不能被降级改写 */
    @Test
    public void futureDataIsLeftUntouched() {
        JsonObject future = JsonParser.parseString(
                "{\"schemaVersion\":999,\"createTime\":456,\"unknownField\":\"x\"}").getAsJsonObject();

        JsonObject result = TaskMigrator.migrate(future);
        assertEquals("未来版本的数据不应被降级", 999, TaskMigrator.readVersion(result));
        assertTrue("未来版本引入的字段必须保留", result.has("unknownField"));
    }

    /** 已是最新版本的数据走原路返回，不做多余改写 */
    @Test
    public void currentVersionIsNoop() {
        JsonObject current = JsonParser.parseString(
                "{\"schemaVersion\":" + TaskMigrator.currentVersion() + ",\"createTime\":789}").getAsJsonObject();
        JsonObject result = TaskMigrator.migrate(current);
        assertEquals(789, result.get("createTime").getAsLong());
    }

    /** 空/畸形输入不应抛异常 */
    @Test
    public void malformedInputDoesNotThrow() {
        assertNull(TaskMigrator.migrate(null));
        assertEquals(0, TaskMigrator.readVersion(null));

        JsonObject weird = JsonParser.parseString("{\"schemaVersion\":\"abc\"}").getAsJsonObject();
        // 版本号不是数字时按老数据处理，不能崩
        assertEquals(0, TaskMigrator.readVersion(weird));
    }

    /** 引脚连线的 map 字段也必须稳定持久化（历史 bug 高发点） */
    @Test
    public void pinLinksSurviveRoundTrip() {
        Pin pin = new Pin(new PinString("v"));
        pin.getLinks().put("out", "otherPinId");

        String json = GsonUtil.toJson(pin);
        Pin back = GsonUtil.gson.fromJson(json, Pin.class);
        assertNotNull(back);
        assertEquals("引脚连线丢失", "otherPinId", back.getLinks().get("out"));
    }
}
