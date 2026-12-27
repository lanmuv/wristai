package com.wristai.agent.tools

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.provider.CalendarContract
import com.wristai.agent.AgentTool
import com.wristai.agent.ToolContext
import com.wristai.agent.ToolOutput
import com.wristai.agent.argStr
import com.wristai.agent.schema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * 写入系统日历来实现提醒：ColorOS 手表会拦截第三方 App 自设的唤醒闹钟，
 * 而系统日历 Provider 排的提醒不受影响，息屏也能准时响。
 */
object CalendarTool : AgentTool {
    override val name = "add_calendar_event"
    override val label = "添加日程"
    override val description = "在手表系统日历里添加一个日程并设置提醒，用于「提醒我…」「帮我记一下…点…」之类的请求。" +
        "时间用 yyyy-MM-dd HH:mm 格式（先调用 get_current_time 确认今天日期）。"
    override val parameters = schema(
        Triple("title", "string", "日程标题"),
        Triple("start", "string", "开始时间，yyyy-MM-dd HH:mm"),
        Triple("minutes_before", "number", "提前多少分钟提醒，默认 0"),
        Triple("duration_minutes", "number", "持续分钟数，默认 30"),
        required = listOf("title", "start"),
    )

    override fun title(args: JsonObject) = "日程：${args.argStr("title").take(14)}"

    override suspend fun run(args: JsonObject, ctx: ToolContext): ToolOutput = withContext(Dispatchers.IO) {
        val app = ctx.app
        if (app.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            return@withContext ToolOutput("没有日历权限，请让用户在 设置 → Agent → 日程提醒 里授权", isError = true)
        }
        val start = runCatching {
            // 严格解析：2 月 30 日之类的无效日期不能被悄悄滚到下个月
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).apply { isLenient = false }.parse(args.argStr("start").trim())!!.time
        }.getOrElse { return@withContext ToolOutput("时间格式应为 yyyy-MM-dd HH:mm", isError = true) }
        val duration = (args.argStr("duration_minutes").toDoubleOrNull()?.toLong() ?: 30L).coerceIn(1L, 7L * 24 * 60)
        val before = (args.argStr("minutes_before").toDoubleOrNull()?.toInt() ?: 0).coerceIn(0, 7 * 24 * 60)
        val calId = app.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID),
            "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ${CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR}",
            null,
            "${CalendarContract.Calendars.IS_PRIMARY} DESC",
        )?.use { c -> if (c.moveToFirst()) c.getLong(0) else null }
            ?: return@withContext ToolOutput("手表上没有可写入的日历", isError = true)
        val eventUri = app.contentResolver.insert(
            CalendarContract.Events.CONTENT_URI,
            ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, calId)
                put(CalendarContract.Events.TITLE, args.argStr("title"))
                put(CalendarContract.Events.DTSTART, start)
                put(CalendarContract.Events.DTEND, start + duration * 60_000)
                put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
                put(CalendarContract.Events.HAS_ALARM, 1)
            },
        ) ?: return@withContext ToolOutput("写入日历失败", isError = true)
        val eventId = eventUri.lastPathSegment?.toLongOrNull()
        val reminder = try {
            if (eventId == null) null else app.contentResolver.insert(
                CalendarContract.Reminders.CONTENT_URI,
                ContentValues().apply {
                    put(CalendarContract.Reminders.EVENT_ID, eventId)
                    put(CalendarContract.Reminders.MINUTES, before)
                    put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
                },
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (reminder == null) {
            return@withContext ToolOutput(
                "日程已建好，提醒没加上。不要重复创建，请让用户在日历里手动加提醒。",
                summary = "日程已建好，提醒没加上",
            )
        }
        ToolOutput("已添加日程「${args.argStr("title")}」，${args.argStr("start")}，提前 $before 分钟提醒", summary = args.argStr("start"))
    }
}
