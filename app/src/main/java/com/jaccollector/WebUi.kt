package com.jaccollector

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet6Address
import java.net.InetAddress

/**
 * A small page on http://<box>:9117/ for managing the server list from a phone or a computer in
 * the home network (typing an address with a TV remote is painful). Plain HTML, no libraries.
 *
 * Only for the home network, and only for pages opened on the box's own address:
 *  - the caller must be on the local network;
 *  - the Host must be an IP address or a local name (stops DNS rebinding from a website);
 *  - changes need the X-JC header and no foreign Origin, and /jc/ answers carry no CORS headers,
 *    so another website open in the same browser can neither read nor change anything.
 * The shared list itself is switched on only on the box: that is where the user agrees to share.
 */
object WebUi {
    class Answer(val code: Int, val type: String, val body: ByteArray)

    private fun json(o: Any) = Answer(200, "application/json; charset=utf-8", o.toString().toByteArray())
    private fun deny(msg: String) = Answer(403, "text/plain; charset=utf-8", msg.toByteArray())

    fun isPage(path: String) = path == "/" || path.isEmpty() || path.startsWith("/jc")

    fun handle(ctx: Context, method: String, path: String, headers: Map<String, String>,
               form: Map<String, String>, client: InetAddress?): Answer {
        if (!homeNetwork(client)) return deny("Only from the home network")
        val host = headers["host"].orEmpty()
        if (!localHost(host)) return deny("Open the page by the box's IP address")
        if (method == "POST") {
            val origin = headers["origin"]
            if (headers["x-jc"] != "1" || (origin != null && origin != "http://$host")) return deny("Forbidden")
        }
        return when {
            method == "GET" && (path == "/" || path.isEmpty() || path == "/jc" || path == "/jc/") ->
                Answer(200, "text/html; charset=utf-8", PAGE.toByteArray())
            method == "GET" && path == "/jc/state" -> json(state(ctx))
            method == "POST" && path == "/jc/add" -> {
                val err = SourceOps.add(ctx, form["url"].orEmpty(), form["own"] == "1", form["key"].orEmpty(),
                    shareKey = form["sharekey"] == "1")
                if (err == null) RequestLog.add("web: added ${Store.normalizeUrl(form["url"].orEmpty()).substringAfter("://")}")
                json(JSONObject().put("ok", err == null).put("error", err ?: ""))
            }
            method == "POST" && path == "/jc/toggle" -> { SourceOps.toggle(ctx, form["url"].orEmpty()); json(JSONObject().put("ok", true)) }
            method == "POST" && path == "/jc/delete" -> {
                SourceOps.remove(ctx, form["url"].orEmpty())
                RequestLog.add("web: removed ${form["url"].orEmpty().substringAfter("://")}")
                json(JSONObject().put("ok", true))
            }
            method == "POST" && path == "/jc/probe" -> {
                // same anti-spam as the button on the TV: every 60 s at most
                if (!Store.allow(ctx, "probe_btn", 60_000)) {
                    json(JSONObject().put("ok", false).put("error",
                        "Проверка только что была, можно снова через ${Store.waitSeconds(ctx, "probe_btn", 60_000)} с"))
                } else {
                    Thread { Aggregator.probe(ctx) }.start()
                    json(JSONObject().put("ok", true))
                }
            }
            // one server only (its address in "url"); the result shows in /jc/state a moment later
            method == "POST" && path == "/jc/probe1" -> {
                val src = Store.sources(ctx).firstOrNull {
                    Store.normalizeUrl(it.url).equals(Store.normalizeUrl(form["url"].orEmpty()), true)
                }
                if (src == null) json(JSONObject().put("ok", false).put("error", "Сервер не найден"))
                else {
                    val err = Aggregator.probeSingle(ctx, src)
                    json(JSONObject().put("ok", err == null).put("error", err ?: ""))
                }
            }
            else -> Answer(404, "text/plain", "not found".toByteArray())
        }
    }

    private fun state(ctx: Context): JSONObject {
        val now = System.currentTimeMillis()
        val list = JSONArray()
        Aggregator.restore(ctx)
        for (src in Store.sources(ctx)) {
            val st = Aggregator.states[src.name]
            val (text, level) = SourceOps.state(src, now)
            val answered = level == SourceOps.Level.OK && st != null && st.lastCount >= 0
            list.put(JSONObject()
                .put("name", src.name).put("url", src.url).put("enabled", src.enabled)
                .put("state", text).put("level", level.name)
                .put("count", if (answered) st!!.lastCount else -1)
                .put("ms", if (answered) st!!.lastMs else -1)
                .put("error", st?.lastError ?: "")
                .put("own", Community.isPersonal(src)))
        }
        return JSONObject()
            .put("version", BuildConfig.VERSION_NAME)
            .put("share", Store.shareEnabled(ctx))
            .put("sources", list)
            .put("log", JSONArray(RequestLog.all()))
    }

    private fun homeNetwork(a: InetAddress?): Boolean {
        if (a == null) return false
        if (a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress) return true
        // IPv6 unique local addresses (fc00::/7) are home networks too
        return a is Inet6Address && (a.address[0].toInt() and 0xFE) == 0xFC
    }

    /** An IP address, "localhost" or a home-network name, never a public domain. */
    private fun localHost(hostHeader: String): Boolean {
        if (hostHeader.startsWith("[")) return true // IPv6 literal, e.g. [fe80::1]:9117
        val h = hostHeader.substringBefore(':').lowercase()
        if (h.isEmpty()) return false
        if (h == "localhost" || h.matches(Regex("[0-9.]+"))) return true
        return !h.contains('.') || h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home")
    }

    private val PAGE = """<!doctype html>
<html lang="ru"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><meta name="google" content="notranslate">
<title>JacCollector</title>
<style>
*{box-sizing:border-box}body{margin:0;background:#0b0d10;color:#e6e9ee;font:15px/1.4 system-ui,-apple-system,Segoe UI,Roboto,sans-serif}
.w{max-width:860px;margin:0 auto;padding:18px 14px 40px}
h1{font-size:20px;margin:0}h2{font-size:16px;margin:26px 0 10px}.mut{color:#8a93a0}.dim{color:#5c6570}
.top{display:flex;align-items:center;gap:10px}.jc{background:#4f8cff;color:#fff;font-weight:700;border-radius:8px;width:34px;height:34px;display:flex;align-items:center;justify-content:center;font-size:13px}
.card{background:#12151a;border:1px solid #222831;border-radius:12px}
.row{display:flex;align-items:center;gap:12px;padding:12px 14px;border-top:1px solid #222831}.row:first-child{border-top:0}
.dot{width:9px;height:9px;border-radius:50%;flex:none}.nm{font-weight:600}.u{font:12px ui-monospace,monospace;color:#5c6570;word-break:break-all}
.grow{flex:1;min-width:0}.act{display:flex;gap:8px;flex:none}.st{font-size:13px;white-space:nowrap}
button{font:inherit;font-size:13px;border-radius:8px;border:1px solid #222831;background:#191e25;color:#e6e9ee;padding:7px 12px;cursor:pointer}
button.p{background:#4f8cff;border-color:#4f8cff;color:#fff}button.x{color:#ef5d5d}
input[type=text]{font:inherit;width:100%;padding:10px 12px;border-radius:8px;border:1px solid #222831;background:#0b0d10;color:#e6e9ee}
.f{padding:14px;display:grid;gap:10px}.msg{font-size:13px;min-height:18px}.pill{font-size:11px;font-weight:700;border-radius:10px;padding:2px 9px}
@media(max-width:560px){.row{flex-wrap:wrap}.grow{flex:1 1 calc(100% - 30px)}.st{flex:1;margin-left:21px}}
</style></head><body><div class="w">
<div class="top"><div class="jc">JC</div><div><h1>JacCollector</h1><div class="dim" id="ver"></div></div></div>
<h2>Серверы <span class="mut" id="cnt"></span> <button id="probe" style="float:right">Проверить связь</button></h2>
<div class="card" id="list"><div class="row mut">Загружаю…</div></div>
<h2>Добавить сервер</h2>
<div class="card f">
<input type="text" id="url" placeholder="адрес, например jacred.su" autocapitalize="off" autocorrect="off">
<label id="ownl"><input type="checkbox" id="own"> Свой сервер (например Jackett дома)</label>
<input type="text" id="key" placeholder="API key Jackett (можно пусто)" style="display:none">
<div class="mut" id="note" style="font-size:13px"></div>
<div><button class="p" id="add">Добавить</button></div><div class="msg" id="msg"></div>
</div>
<h2>Журнал запросов</h2>
<pre class="card" id="log" style="padding:12px 14px;margin:0;font:12px/1.5 ui-monospace,monospace;color:#8a93a0;white-space:pre-wrap;word-break:break-word"></pre>
<p class="dim" style="font-size:13px">Общий список: <span id="share"></span>. Включается и выключается на самой приставке, в разделе «Загрузить».</p>
</div><script>
var S={},C={OK:'#3ccf8e',WARN:'#f0b429',BAD:'#ef5d5d',OFF:'#5c6570',NONE:'#5c6570'};
function el(t,c,x){var e=document.createElement(t);if(c)e.className=c;if(x!=null)e.textContent=x;return e}
function post(p,d){return fetch(p,{method:'POST',headers:{'X-JC':'1','Content-Type':'application/x-www-form-urlencoded'},body:new URLSearchParams(d)}).then(function(r){return r.json()})}
function load(){fetch('/jc/state').then(function(r){return r.json()}).then(function(s){S=s;draw()}).catch(function(){})}
function draw(){
 document.getElementById('ver').textContent='версия '+S.version;
 var L=document.getElementById('list');L.innerHTML='';var ok=0;
 S.sources.forEach(function(x){
  if(x.level=='OK')ok++;
  var r=el('div','row'),d=el('div','dot');d.style.background=C[x.level];r.appendChild(d);
  var g=el('div','grow');g.appendChild(el('div','nm',x.name));
  var sub=x.url;if(x.count>=0)sub+='  ·  '+x.count+' раздач  ·  '+x.ms+' мс';if(x.error&&x.level!='OK')sub+='  ·  '+(x.error.length>40?x.error.slice(0,40)+'…':x.error);
  g.appendChild(el('div','u',sub));r.appendChild(g);
  var st=el('div','st',x.state);st.style.color=C[x.level]==C.NONE?'#8a93a0':C[x.level];r.appendChild(st);
  var act=el('div','act');
  var t=el('button','',x.enabled?'Выключить':'Включить');t.onclick=function(){post('/jc/toggle',{url:x.url}).then(load)};act.appendChild(t);
  var del=el('button','x','Удалить');del.onclick=function(){if(confirm('Удалить '+x.name+'?'))post('/jc/delete',{url:x.url}).then(load)};act.appendChild(del);
  r.appendChild(act);
  L.appendChild(r)});
 if(!S.sources.length)L.appendChild(el('div','row mut','Список пуст — добавьте сервер ниже'+(S.share?'.':' или включите общий список на приставке.')));
 document.getElementById('cnt').textContent=S.sources.length?('работают '+ok+' из '+S.sources.length):'';
 var sh=document.getElementById('share');sh.textContent=S.share?'ВКЛ':'ВЫКЛ';sh.className='pill';sh.style.background=S.share?'#4f8cff':'#222831';sh.style.color=S.share?'#fff':'#8a93a0';
 document.getElementById('log').textContent=(S.log||[]).join(String.fromCharCode(10))||'Пока ничего — запросы появятся, когда плеер начнёт искать';
 var own=document.getElementById('own');if(!S.share){own.checked=true;own.disabled=true}else own.disabled=false;sync()}
function sync(){var o=document.getElementById('own').checked;
 document.getElementById('key').style.display=o?'':'none';
 document.getElementById('url').placeholder=o?'адрес, например http://192.168.1.10:9117':'адрес, например jacred.su';
 document.getElementById('note').textContent=!S.share?'Общий список выключен: можно добавить только личный сервер — домашний адрес или сервер с API-ключом.':(o?'':'Публичные адреса попадают в общий список.')}
document.getElementById('own').onchange=sync;
document.getElementById('add').onclick=function(){var m=document.getElementById('msg');
 var u=document.getElementById('url').value.trim(),k=document.getElementById('key').value.trim(),o=document.getElementById('own').checked;
 // own server with a key on an internet address: share it with everybody or keep it?
 var host=u.replace(/^[a-z]+:\/\//i,'').split(/[\/:]/)[0].toLowerCase();
 var home=!host.includes('.')||/^(localhost|10\.|127\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.)/.test(host)||/\.(local|lan|home|internal)$/.test(host);
 var share=false,N=String.fromCharCode(10);
 if(o&&k&&S.share&&u&&!home&&confirm('Поделиться сервером с остальными?'+N+N+'OK — отдать его в общий список вместе с API-ключом.'+N+'Отмена — пользоваться только у себя.'))
  share=confirm('Адрес и API-ключ попадут в общий список: сервер смогут подключить все пользователи JacCollector, и их поиски пойдут на ваш сервер. Забрать ключ обратно нельзя — только сменить его в Jackett.'+N+N+'Точно поделиться?');
 m.style.color='#8a93a0';m.textContent='Добавляю…';
 post('/jc/add',{url:document.getElementById('url').value,own:document.getElementById('own').checked?'1':'0',key:document.getElementById('key').value,sharekey:share?'1':'0'}).then(function(r){
  if(r.ok){m.style.color='#3ccf8e';m.textContent=share?'Добавлен, проверяю и отправляю в общий список…':'Добавлен, проверяю связь…';document.getElementById('url').value='';document.getElementById('key').value='';load();setTimeout(load,4000)}
  else{m.style.color='#ef5d5d';m.textContent=r.error}}).catch(function(){m.style.color='#ef5d5d';m.textContent='Нет связи с приставкой'})};
document.getElementById('probe').onclick=function(){post('/jc/probe',{}).then(function(r){var m=document.getElementById('msg');
 if(r.ok){m.style.color='#8a93a0';m.textContent='Проверяю серверы…';setTimeout(load,5000);setTimeout(load,12000)}else{m.style.color='#f0b429';m.textContent=r.error}})};
load();setInterval(load,5000);
</script></body></html>"""
}
