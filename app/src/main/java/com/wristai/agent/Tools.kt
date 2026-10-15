package com.wristai.agent

import android.content.Context
import androidx.compose.runtime.Immutable
import com.wristai.data.db.MemoryDao
import com.wristai.data.settings.AppSettings
import com.wristai.llm.Source
import com.wristai.llm.ToolSpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** 回答里展示的一个步骤：一次搜索或一次工具调用 */
@Immutable
@Serializable
data class Step(
    /** "search" | "tool" */
    val kind: String,
    val name: String,
    val title: String,
    val detail: String = "",
    val isError: Boolean = false,
)

data class ToolOutput(
    val content: String,
    val isError: Boolean = false,
    /** 展示在步骤卡片上的简短结果 */
    val summary: String = "",
    val sources: List<Source> = emptyList(),
)

class ToolContext(
    val app: Context,
    val settings: AppSettings,
    val memories: MemoryDao,
    /** ask_user：挂起直到用户在界面上作答 */
    val ask: suspend (question: String, options: List<String>) -> String,
)

interface AgentTool {
    val name: String
    /** 界面上显示的中文名 */
    val label: String
    val description: String
    val parameters: JsonObject
    /** 生成步骤卡片标题，例如「读取网页 example.com」 */
    fun title(args: JsonObject): String = label
    suspend fun run(args: JsonObject, ctx: ToolContext): ToolOutput

    fun spec() = ToolSpec(name, description, parameters)
}

/** 简化的 JSON Schema 构造：所有参数都是 string / number / string 数组 */
fun schema(vararg props: Triple<String, String, String>, required: List<String> = props.map { it.first }): JsonObject =
    buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            props.forEach { (name, type, desc) ->
                putJsonObject(name) {
                    if (type == "string[]") {
                        put("type", "array")
                        putJsonObject("items") { put("type", "string") }
                    } else {
                        put("type", type)
                    }
                    put("description", desc)
                }
            }
        }
        putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
    }

fun JsonObject.argStr(key: String): String = (this[key] as? JsonPrimitive)?.content.orEmpty()
