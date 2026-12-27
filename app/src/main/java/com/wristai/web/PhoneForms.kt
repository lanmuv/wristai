package com.wristai.web

import com.wristai.data.settings.AppSettings
import com.wristai.data.settings.Presets
import com.wristai.data.settings.SearchEngine
import com.wristai.llm.Http
import com.wristai.llm.LlmException
import com.wristai.voice.VoicePlatforms
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.jsoup.nodes.Entities
import java.util.UUID

/** 手机上填 Key 的网页，和把填好的内容写进设置 */
object PhoneKeys {
    internal class Field(val id: String, val label: String, val filled: Boolean, val secret: Boolean = true)

    internal fun groups(s: AppSettings): List<Pair<String, List<Field>>> {
        val added = s.providers.map { it.baseUrl.trimEnd('/') }.toSet()
        return listOf(
            "已添加的模型服务" to s.providers.map { Field("p:${it.id}", it.name, it.apiKey.isNotBlank()) },
            "添加新的模型服务（填了 Key 就会加上）" to Presets.providerTemplates()
                .filter { it.models.isNotEmpty() && it.baseUrl.trimEnd('/') !in added && !it.id.startsWith("deepseek-") }
                .map { Field("t:${it.id}", it.name, false) },
            "联网搜索" to SearchEngine.entries.filter { it.needsKey }.map { Field("s:${it.name}", it.label, !s.search.keys[it.name].isNullOrBlank()) },
            "语音识别和朗读" to VoicePlatforms.all.flatMap { p ->
                p.fields.filter { it.secret || it.default.isBlank() && it.options.isEmpty() }.map { f ->
                    Field("v:${p.id}:${f.key}", "${p.name} · ${f.label}", !s.voice.creds[p.id]?.get(f.key).isNullOrBlank(), f.secret)
                }
            },
        ).filter { it.second.isNotEmpty() }
    }

    fun parse(json: String): Map<String, String> =
        Http.json.decodeFromString(MapSerializer(String.serializer(), String.serializer()), json).mapValues { it.value.trim() }.filterValues { it.isNotEmpty() }

    /** 留空的不改。返回新的设置和改了几项 */
    fun apply(s: AppSettings, values: Map<String, String>): Pair<AppSettings, Int> {
        val known = groups(s).flatMap { it.second }.map { it.id }.toSet()
        var out = s
        var count = 0
        for ((id, value) in values) {
            if (id !in known) continue
            if (value.length > 4000 || value.any { it !in ' '..'~' }) throw LlmException("有一项里面有空行、中文或全角符号，请重新复制")
            val part = id.substring(2)
            out = when (id[0]) {
                'p' -> out.copy(providers = out.providers.map { if (it.id == part) it.copy(apiKey = value) else it })
                't' -> {
                    val made = Presets.providerTemplates().first { it.id == part }.copy(id = UUID.randomUUID().toString(), apiKey = value)
                    // 现在用的还没有 Key，就直接换成刚填好的这个
                    val switch = out.provider?.apiKey.isNullOrBlank()
                    out.copy(
                        providers = out.providers + made,
                        providerId = if (switch) made.id else out.providerId,
                        model = if (switch) made.models.first() else out.model,
                    )
                }
                's' -> out.copy(search = out.search.copy(keys = out.search.keys + (part to value)))
                else -> {
                    val (platform, key) = part.split(':', limit = 2)
                    out.copy(voice = out.voice.copy(creds = out.voice.creds + (platform to out.voice.creds[platform].orEmpty() + (key to value))))
                }
            }
            count++
        }
        if (count == 0) throw LlmException("还没有填任何一项")
        return out to count
    }

    fun html(s: AppSettings) = phonePage(
        "给腕上AI 填 Key",
        "只填要改的，留空的保持原样。手表上已有的 Key 不会显示在这里。",
        groups(s).joinToString("") { (title, fields) ->
            "<h2>${Entities.escape(title)}</h2>" + fields.joinToString("") {
                "<label>${Entities.escape(it.label)}<input name=\"${Entities.escape(it.id)}\" type=\"${if (it.secret) "password" else "text"}\" " +
                    "autocomplete=\"off\" autocapitalize=\"off\" spellcheck=\"false\" placeholder=\"${if (it.filled) "已填写" else "未填写"}\"></label>"
            }
        } + "<label class=\"show\"><input type=\"checkbox\" id=\"show\"> 显示填的内容</label><button id=\"go\">保存到手表</button>",
        """
show.onchange=()=>document.querySelectorAll('input[name]').forEach(i=>i.type=show.checked?'text':'password');
go.onclick=async()=>{const v={};document.querySelectorAll('input[name]').forEach(i=>{if(i.value.trim())v[i.name]=i.value.trim()});
go.disabled=true;const r=await send('',JSON.stringify(v));say(r.text,r.ok);go.disabled=r.ok;if(r.ok)go.textContent='已保存，可以关掉这个页面'};
""",
    )
}

object PhoneFiles {
    fun html() = phonePage(
        "传给腕上AI",
        "支持图片、PDF、Word、PPT 和文本文件，每个不超过 30 MB。传完在手表上提问。",
        "<label class=\"pick\">选图片<input type=\"file\" id=\"images\" accept=\"image/*\" multiple hidden></label>" +
            "<label class=\"pick\">选文件<input type=\"file\" id=\"files\" multiple hidden></label><ul id=\"done\"></ul>",
        """
async function up(input){for(const f of input.files){const li=document.createElement('li');li.textContent=f.name+' 正在传…';done.append(li);
const r=await send(f.name,f);li.textContent=f.name+' '+(r.ok?'✓':'✗ '+r.text);li.className=r.ok?'ok':'bad'}input.value=''}
images.onchange=()=>up(images);files.onchange=()=>up(files);
""",
    )
}

private fun phonePage(title: String, note: String, body: String, script: String) = """<!DOCTYPE html><html lang="zh"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>$title</title><style>
:root{color-scheme:light dark}body{font:16px/1.5 system-ui;max-width:560px;margin:0 auto;padding:20px 18px 60px}
h1{font-size:22px;margin:0}h2{font-size:15px;margin:28px 0 4px;color:#3b6fd4}p{color:#888;margin:6px 0}
label{display:block;margin-top:12px}input[name]{display:block;width:100%;box-sizing:border-box;margin-top:4px;padding:11px;font:15px ui-monospace,monospace;border:1px solid #8886;border-radius:10px;background:transparent;color:inherit}
button,.pick{display:block;width:100%;box-sizing:border-box;margin-top:18px;padding:14px;border:0;border-radius:14px;background:#3b6fd4;color:#fff;font-size:17px;text-align:center}
button:disabled{opacity:.6}.show{color:#888}#msg{position:sticky;bottom:12px;padding:12px;border-radius:12px;background:#2a7d46;color:#fff}#msg.bad,.bad{color:#d33}#msg.bad{background:#b3261e;color:#fff}
ul{padding:0;list-style:none}li{padding:8px 0;border-bottom:1px solid #8883;word-break:break-all}.ok{color:#2a9d4f}</style></head><body>
<h1>$title</h1><p>$note</p>$body<div id="msg" hidden></div><script>
const ${'$'}=id=>document.getElementById(id);
function say(t,ok){const m=${'$'}('msg');m.hidden=false;m.textContent=t;m.className=ok?'':'bad'}
async function send(name,body){try{const r=await fetch(location.pathname+(name?'?name='+encodeURIComponent(name):''),{method:'POST',body});if(!r.ok&&r.status!=413)throw 0;return await r.json()}catch(e){return{ok:false,text:'没有连上手表。手表上的二维码页面要一直开着'}}}
const show=${'$'}('show'),go=${'$'}('go'),images=${'$'}('images'),files=${'$'}('files'),done=${'$'}('done');
$script</script></body></html>"""
