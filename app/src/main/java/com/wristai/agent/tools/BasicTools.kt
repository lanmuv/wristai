package com.wristai.agent.tools

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.icu.util.ChineseCalendar
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import com.wristai.agent.AgentTool
import com.wristai.agent.ToolContext
import com.wristai.agent.ToolOutput
import com.wristai.agent.argStr
import com.wristai.agent.js.QuickJs
import com.wristai.agent.schema
import com.wristai.data.db.MemoryEntity
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object TimeTool : AgentTool {
    override val name = "get_current_time"
    override val label = "获取时间"
    override val description = "获取手表当前的真实日期、时间、星期、时区和农历日期。回答涉及「现在、今天、明天、星期几、节日」等问题时先调用，不要凭训练数据猜测。"
    override val parameters = schema()

    override suspend fun run(args: JsonObject, ctx: ToolContext): ToolOutput {
        val now = Date()
        val fmt = SimpleDateFormat("yyyy年M月d日 EEEE HH:mm:ss", Locale.CHINA)
        val tz = TimeZone.getDefault()
        val text = "${fmt.format(now)}（时区 ${tz.id}）\n农历：${lunar(now)}"
        return ToolOutput(text, summary = SimpleDateFormat("M月d日 HH:mm", Locale.CHINA).format(now))
    }

    private val lunarMonths = arrayOf("正", "二", "三", "四", "五", "六", "七", "八", "九", "十", "冬", "腊")
    private val lunarDays = arrayOf(
        "初一", "初二", "初三", "初四", "初五", "初六", "初七", "初八", "初九", "初十",
        "十一", "十二", "十三", "十四", "十五", "十六", "十七", "十八", "十九", "二十",
        "廿一", "廿二", "廿三", "廿四", "廿五", "廿六", "廿七", "廿八", "廿九", "三十",
    )
    private val stems = "甲乙丙丁戊己庚辛壬癸"
    private val branches = "子丑寅卯辰巳午未申酉戌亥"
    private val zodiac = "鼠牛虎兔龙蛇马羊猴鸡狗猪"

    fun lunar(date: Date): String = runCatching {
        val c = ChineseCalendar()
        c.time = date
        val year = c.get(ChineseCalendar.YEAR) // 60 年周期内的序号，1 = 甲子
        val idx = (year - 1) % 60
        val month = c.get(ChineseCalendar.MONTH)
        val leap = c.get(ChineseCalendar.IS_LEAP_MONTH) == 1
        val day = c.get(ChineseCalendar.DAY_OF_MONTH)
        "${stems[idx % 10]}${branches[idx % 12]}年（${zodiac[idx % 12]}年）${if (leap) "闰" else ""}${lunarMonths[month]}月${lunarDays[day - 1]}"
    }.getOrDefault("未知")
}

object RunJsTool : AgentTool {
    override val name = "run_js"
    override val label = "运行代码"
    override val description = "在手表本地用 QuickJS 执行 JavaScript，用于精确计算、日期推算、单位换算、数据处理等。" +
        "最后一个表达式的值作为结果，可用 console.log 输出中间值。纯计算沙箱：没有网络、文件、定时器，10 秒超时。"
    override val parameters = schema(Triple("code", "string", "要执行的 JavaScript 代码"))

    override suspend fun run(args: JsonObject, ctx: ToolContext): ToolOutput {
        val r = QuickJs.eval(args.argStr("code"), timeoutMs = 10_000, memLimitMb = 64)
        return if (r.ok) {
            val logs = r.logs.trim()
            val body = buildString {
                append("结果：").append(r.result)
                if (logs.isNotEmpty()) append("\n输出：\n").append(logs.take(32_000))
            }
            ToolOutput(body, summary = r.result.orEmpty().take(60))
        } else {
            ToolOutput("执行出错：${r.error}${r.stack?.let { "\n$it" } ?: ""}", isError = true, summary = r.error.orEmpty().take(60))
        }
    }

    override fun title(args: JsonObject) = "运行代码"
}

object DeviceTool : AgentTool {
    override val name = "get_device_status"
    override val label = "设备状态"
    override val description = "获取手表的电量、充电状态、网络连接类型和系统版本。"
    override val parameters = schema()

    override suspend fun run(args: JsonObject, ctx: ToolContext): ToolOutput {
        val app = ctx.app
        val battery = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.let {
            val l = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val s = it.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (l >= 0) l * 100 / s else -1
        } ?: -1
        val plugged = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val text = "电量：${if (level >= 0) "$level%" else "未知"}${if (plugged) "（充电中）" else ""}\n" +
            "网络：${network(app)}\n系统：Android ${Build.VERSION.RELEASE}，${Build.MANUFACTURER} ${Build.MODEL}"
        return ToolOutput(text, summary = "电量 $level%")
    }

    fun network(app: Context): String {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return "未知"
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "未连接"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "蜂窝网络（eSIM）"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "蓝牙（经手机共享）"
            else -> "已连接"
        }
    }
}

object AskUserTool : AgentTool {
    override val timeoutMs = Long.MAX_VALUE
    override val name = "ask_user"
    override val label = "向你提问"
    override val description = "信息不足、需求有歧义或需要用户做选择时，向用户提问并给出 2-4 个简短选项（用户也可以自己说）。能从上下文推断的事不要问。"
    override val parameters = schema(
        Triple("question", "string", "要问的问题，一句话"),
        Triple("options", "string[]", "2-4 个简短选项"),
    )

    override suspend fun run(args: JsonObject, ctx: ToolContext): ToolOutput {
        val q = args.argStr("question")
        val opts = (args["options"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty().take(4)
        val answer = ctx.ask(q, opts)
        return ToolOutput("用户回答：$answer", summary = answer.take(40))
    }

    override fun title(args: JsonObject) = "提问：${args.argStr("question").take(20)}"
}

object MemorySaveTool : AgentTool {
    override val name = "memory_save"
    override val label = "记住"
    override val description = "把关于用户的长期有用信息（称呼、偏好、生日、常住城市、习惯等）存入长期记忆，以后的对话都会带上。不要存一次性、临时的内容，不要重复存已有的记忆。"
    override val parameters = schema(Triple("fact", "string", "要记住的一句话，50 字以内"))

    override suspend fun run(args: JsonObject, ctx: ToolContext): ToolOutput {
        val fact = args.argStr("fact").trim().take(200)
        if (fact.isEmpty()) return ToolOutput("内容为空", isError = true)
        val id = ctx.memories.insert(MemoryEntity(text = fact))
        return ToolOutput("已记住（编号 $id）", summary = fact.take(40))
    }

    override fun title(args: JsonObject) = "记住：${args.argStr("fact").take(16)}"
}

object MemoryForgetTool : AgentTool {
    override val name = "memory_delete"
    override val label = "忘记"
    override val description = "删除一条过时或错误的长期记忆。编号见用户消息开头的【长期记忆】。"
    override val parameters = schema(Triple("id", "number", "记忆编号"))

    override suspend fun run(args: JsonObject, ctx: ToolContext): ToolOutput {
        val id = args.argStr("id").toDoubleOrNull()?.toLong() ?: return ToolOutput("编号无效", isError = true)
        ctx.memories.delete(id)
        return ToolOutput("已删除记忆 $id", summary = "#$id")
    }
}
