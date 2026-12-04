package com.arif.goku.builder

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.arif.goku.brain.BrainRouter
import com.arif.goku.data.db.PersonaEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

data class MiniAppBuildResult(
    val title: String,
    val file: File,
    val fileUriString: String?,
    val htmlContent: String,
    val generatedByAi: Boolean
)

/**
 * Phase 9 Background Mini-App / HTML Builder Engine.
 *
 * Generates self-contained, mobile-responsive single-file HTML/CSS/JS apps under
 * `filesDir/mini_apps/<timestamp>_<slug>.html` on `Dispatchers.IO`, resolves a `FileProvider`
 * `content://` URI, and launches it in Chrome / browser (with in-app WebView fallback).
 */
class MiniAppBuilderEngine(
    context: Context,
    private val brainRouter: BrainRouter
) {
    private val appContext = context.applicationContext

    suspend fun buildAndSaveMiniApp(
        prompt: String,
        activePersona: PersonaEntity? = null
    ): Result<MiniAppBuildResult> = withContext(Dispatchers.IO) {
        try {
            val cleanedPrompt = prompt.trim().ifBlank { "Mobile Utility App" }
            val personaHint = activePersona?.let {
                "Creator Persona: ${it.name} (${it.roleTitle}). Keep UI sleek and user-friendly for ${it.userCallName}."
            }.orEmpty()

            val aiPrompt = buildString {
                appendLine("Generate a complete, self-contained, single-file mobile-responsive HTML5 + CSS3 + vanilla JS mini-app.")
                appendLine("Request: $cleanedPrompt")
                if (personaHint.isNotBlank()) appendLine(personaHint)
                appendLine("Rules:")
                appendLine("- Output ONLY valid HTML starting with <!DOCTYPE html> and ending with </html>.")
                appendLine("- Zero external CDN scripts or external images (100% inline CSS & JS so it works offline).")
                appendLine("- Dark sleek mobile-first UI with large touch targets (48px+), crisp typography, and real interactivity.")
            }

            val aiRes = brainRouter.askMultimodalOrLocal(
                prompt = aiPrompt,
                imageBytes = null,
                systemInstruction = "You are a senior frontend engineer. Output ONLY a single complete <!DOCTYPE html>...</html> document with inline CSS and JavaScript, zero markdown commentary.",
                includeGoogleSearchTool = false
            )

            var usedAi = false
            val html = aiRes.getOrNull()?.let { raw ->
                val extracted = extractValidHtmlOrNull(raw)
                if (extracted != null) {
                    usedAi = true
                    extracted
                } else {
                    null
                }
            } ?: buildOfflineTemplateHtml(cleanedPrompt)

            val miniAppsDir = File(appContext.filesDir, MINI_APPS_DIR).apply {
                if (!exists()) mkdirs()
            }
            val slug = buildSlug(cleanedPrompt)
            val outFile = File(miniAppsDir, "${System.currentTimeMillis()}_$slug.html")
            outFile.writeText(html, Charsets.UTF_8)

            val uri = getFileProviderUri(outFile)?.toString()
            Result.success(
                MiniAppBuildResult(
                    title = inferTitle(cleanedPrompt),
                    file = outFile,
                    fileUriString = uri,
                    htmlContent = html,
                    generatedByAi = usedAi
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    fun getFileProviderUri(file: File): Uri? {
        return try {
            FileProvider.getUriForFile(
                appContext,
                "${appContext.packageName}.fileprovider",
                file
            )
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Attempts to launch the generated HTML file in Chrome or the device's HTML viewer via
     * `FileProvider`. Returns `true` if an external browser activity accepted the intent, or
     * `false` if the caller should open the built-in in-app WebView dialog fallback.
     */
    fun tryOpenInExternalBrowser(file: File): Boolean {
        val uri = getFileProviderUri(file) ?: return false
        return try {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "text/html")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val chromeAvailable = try {
                appContext.packageManager.getPackageInfo("com.android.chrome", 0)
                true
            } catch (_: Throwable) {
                false
            }
            if (chromeAvailable) {
                val chromeIntent = Intent(viewIntent).apply { setPackage("com.android.chrome") }
                if (chromeIntent.resolveActivity(appContext.packageManager) != null) {
                    appContext.startActivity(chromeIntent)
                    return true
                }
            }
            if (viewIntent.resolveActivity(appContext.packageManager) != null) {
                appContext.startActivity(viewIntent)
                true
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun listRecentMiniApps(limit: Int = 10): List<File> {
        return try {
            val dir = File(appContext.filesDir, MINI_APPS_DIR)
            if (!dir.exists()) return emptyList()
            dir.listFiles { f -> f.isFile && f.extension.equals("html", ignoreCase = true) }
                ?.sortedByDescending { it.lastModified() }
                ?.take(limit)
                .orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    companion object {
        const val MINI_APPS_DIR = "mini_apps"

        fun parseBuildMiniAppCommand(rawInput: String): String? {
            val trimmed = rawInput.trim()
            val lower = trimmed.lowercase()
            if (lower.isEmpty()) return null

            val hasWebTarget = lower.contains("website") ||
                lower.contains("webpage") ||
                lower.contains("web page") ||
                lower.contains("mini app") ||
                lower.contains("mini-app") ||
                lower.contains("html") ||
                lower.contains("greeting card") ||
                lower.contains("calculator page") ||
                lower.contains("landing page") ||
                lower.contains("web app") ||
                lower.contains("वेबसाइट")

            val hasBuildVerb = lower.contains("banao") ||
                lower.contains("bana do") ||
                lower.contains("banana") ||
                lower.contains("build") ||
                lower.contains("create") ||
                lower.contains("generate") ||
                lower.contains("design") ||
                lower.contains("बनाओ")

            return if (hasWebTarget && hasBuildVerb) trimmed else null
        }

        fun buildSlug(prompt: String): String {
            val clean = prompt.lowercase(Locale.US)
                .replace(Regex("[^a-z0-9\\s]"), " ")
                .trim()
                .replace(Regex("\\s+"), "_")
                .take(32)
                .trim('_')
            return clean.ifBlank { "mini_app" }
        }

        fun inferTitle(prompt: String): String {
            val cleaned = prompt
                .replace(Regex("(?i)\\b(ek|a|an|goku|please|bana|banao|bana\\s+do|build|create|generate|website|webpage|html|mini\\s*app|page)\\b"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            return cleaned.replaceFirstChar { it.uppercase() }.ifBlank { "Goku Mini-App" }
        }

        fun extractValidHtmlOrNull(raw: String): String? {
            val stripped = raw.trim()
                .removePrefix("```html")
                .removePrefix("```HTML")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            val startIdx = stripped.indexOf("<!DOCTYPE html", ignoreCase = true)
                .takeIf { it >= 0 }
                ?: stripped.indexOf("<html", ignoreCase = true)
            val endIdx = stripped.lastIndexOf("</html>", ignoreCase = true)
            if (startIdx >= 0 && endIdx > startIdx) {
                val html = stripped.substring(startIdx, endIdx + "</html>".length)
                if (html.length >= 120) return html
            }
            return null
        }

        fun buildOfflineTemplateHtml(prompt: String): String {
            val lower = prompt.lowercase()
            return when {
                lower.contains("calculator") || lower.contains("calc") || lower.contains("hisab") ->
                    calculatorTemplateHtml()
                lower.contains("diwali") || lower.contains("greeting") || lower.contains("wish") ||
                    lower.contains("holi") || lower.contains("eid") || lower.contains("birthday") ->
                    greetingTemplateHtml(inferTitle(prompt), prompt)
                lower.contains("timer") || lower.contains("pomodoro") || lower.contains("stopwatch") ->
                    timerTemplateHtml(inferTitle(prompt))
                else ->
                    todoAndNotesTemplateHtml(inferTitle(prompt), prompt)
            }
        }

        private fun escapeHtml(input: String): String {
            return input
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;")
        }

        private fun calculatorTemplateHtml(): String = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1.0">
<title>Goku Neon Calculator</title>
<style>
  *{box-sizing:border-box;font-family:system-ui,-apple-system,sans-serif;}
  body{margin:0;min-height:100vh;background:#070B14;color:#E2E8F0;display:flex;align-items:center;justify-content:center;padding:16px;}
  .card{width:100%;max-width:380px;background:#0F172A;border:1px solid #1E293B;border-radius:24px;padding:18px;box-shadow:0 16px 40px rgba(0,229,255,.12);}
  .brand{font-size:12px;letter-spacing:1.4px;color:#00E5FF;margin-bottom:8px;font-weight:700;}
  .display{background:#070B14;border:1px solid #1E293B;border-radius:16px;padding:16px;text-align:right;margin-bottom:14px;}
  .hist{font-size:13px;color:#94A3B8;min-height:18px;word-break:break-all;}
  .val{font-size:34px;font-weight:700;color:#fff;margin-top:4px;word-break:break-all;}
  .grid{display:grid;grid-template-columns:repeat(4,1fr);gap:10px;}
  button{min-height:56px;border-radius:14px;border:1px solid #1E293B;background:#1E293B;color:#fff;font-size:19px;font-weight:600;cursor:pointer;}
  button:active{transform:scale(.96);}
  .op{color:#00E5FF;background:#0D2436;}
  .eq{background:#00E5FF;color:#070B14;grid-column:span 2;}
  .clr{color:#FF3B5C;background:#2A121B;}
</style>
</head>
<body>
<div class="card">
  <div class="brand">GOKU MINI-APP • CALCULATOR</div>
  <div class="display"><div id="hist" class="hist"></div><div id="val" class="val">0</div></div>
  <div class="grid">
    <button class="clr" onclick="clr()">AC</button>
    <button class="op" onclick="bk()">DEL</button>
    <button class="op" onclick="add('%')">%</button>
    <button class="op" onclick="add('/')">÷</button>
    <button onclick="add('7')">7</button><button onclick="add('8')">8</button><button onclick="add('9')">9</button>
    <button class="op" onclick="add('*')">×</button>
    <button onclick="add('4')">4</button><button onclick="add('5')">5</button><button onclick="add('6')">6</button>
    <button class="op" onclick="add('-')">−</button>
    <button onclick="add('1')">1</button><button onclick="add('2')">2</button><button onclick="add('3')">3</button>
    <button class="op" onclick="add('+')">+</button>
    <button onclick="add('0')">0</button><button onclick="add('.')">.</button>
    <button class="eq" onclick="calc()">=</button>
  </div>
</div>
<script>
  let expr=''; const v=document.getElementById('val'), h=document.getElementById('hist');
  function render(){ v.textContent=expr||'0'; }
  function add(c){ expr+=c; render(); }
  function clr(){ expr=''; h.textContent=''; render(); }
  function bk(){ expr=expr.slice(0,-1); render(); }
  function calc(){
    try{
      if(!/^[0-9+\-*/.%() ]+$/.test(expr)) return;
      const res=Function('"use strict";return ('+expr+')')();
      if(typeof res!=='number'||!isFinite(res)) throw 0;
      h.textContent=expr+' =';
      expr=String(res);
      render();
    }catch(e){ v.textContent='Error'; expr=''; }
  }
</script>
</body>
</html>
        """.trimIndent()

        private fun greetingTemplateHtml(title: String, prompt: String): String {
            val safeTitle = escapeHtml(title)
            val safePrompt = escapeHtml(prompt)
            val isDiwali = prompt.contains("diwali", ignoreCase = true)
            val heading = if (isDiwali) "Shubh Deepavali!" else safeTitle
            val subtitle = if (isDiwali) {
                "Roshni, khushiyan aur kamyabi aapke ghar hamesha bani rahe."
            } else {
                "Dil se shubhkamnayein — $safePrompt"
            }
            return """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1.0">
<title>$safeTitle</title>
<style>
  *{box-sizing:border-box;font-family:system-ui,-apple-system,sans-serif;}
  body{margin:0;min-height:100vh;background:radial-gradient(circle at top,#2B1948,#070B14 70%);color:#FFF8E7;display:flex;align-items:center;justify-content:center;padding:20px;overflow-x:hidden;}
  .card{width:100%;max-width:420px;background:rgba(15,23,42,.88);border:1px solid rgba(255,171,0,.45);border-radius:26px;padding:28px 22px;text-align:center;box-shadow:0 20px 50px rgba(255,171,0,.18);}
  .diya{width:76px;height:38px;margin:0 auto 14px;position:relative;background:linear-gradient(135deg,#D97706,#92400E);border-radius:0 0 42px 42px;}
  .flame{width:22px;height:34px;background:radial-gradient(circle at 50% 70%,#FFFBEB,#F59E0B 60%,#EF4444);border-radius:50% 50% 50% 50%/65% 65% 35% 35%;position:absolute;left:50%;top:-28px;transform:translateX(-50%);animation:flicker 1.4s infinite alternate;}
  @keyframes flicker{from{transform:translateX(-50%) scale(1);}to{transform:translateX(-50%) scale(1.12) rotate(2deg);}}
  h1{margin:8px 0;font-size:30px;color:#FFCA28;}
  p{color:#E2E8F0;line-height:1.55;font-size:15px;}
  input{width:100%;padding:12px 14px;border-radius:12px;border:1px solid #334155;background:#070B14;color:#fff;font-size:15px;margin:14px 0 10px;}
  button{min-height:48px;width:100%;border-radius:12px;border:none;background:linear-gradient(90deg,#FFAB00,#FF6D00);color:#070B14;font-weight:700;font-size:15px;cursor:pointer;}
  .spark{margin-top:12px;color:#00E5FF;font-size:13px;min-height:20px;}
</style>
</head>
<body>
<div class="card">
  <div class="diya"><div class="flame"></div></div>
  <h1 id="headline">$heading</h1>
  <p id="sub">$subtitle</p>
  <input id="nameInput" type="text" placeholder="Apna ya dost ka naam likhein…" />
  <button onclick="personalize()">Card Personalize Karein</button>
  <div id="wish" class="spark"></div>
</div>
<script>
  function personalize(){
    const n=document.getElementById('nameInput').value.trim();
    const w=document.getElementById('wish');
    w.textContent=n?('Warmest wishes to '+n+'! Khushiyon se bhara din mubarak.'):'Pehle upar naam type karein!';
  }
</script>
</body>
</html>
            """.trimIndent()
        }

        private fun timerTemplateHtml(title: String): String {
            val safeTitle = escapeHtml(title)
            return """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1.0">
<title>$safeTitle</title>
<style>
  *{box-sizing:border-box;font-family:system-ui,-apple-system,sans-serif;}
  body{margin:0;min-height:100vh;background:#070B14;color:#E2E8F0;display:flex;align-items:center;justify-content:center;padding:18px;}
  .card{width:100%;max-width:380px;background:#0F172A;border:1px solid #1E293B;border-radius:24px;padding:24px;text-align:center;}
  .tag{color:#00E5FF;font-size:12px;font-weight:700;letter-spacing:1.2px;}
  .clock{font-size:56px;font-weight:800;margin:18px 0;color:#fff;font-variant-numeric:tabular-nums;}
  .row{display:flex;gap:10px;justify-content:center;}
  button{min-height:48px;flex:1;border-radius:12px;border:1px solid #334155;background:#1E293B;color:#fff;font-size:15px;font-weight:700;cursor:pointer;}
  .go{background:#00E5FF;color:#070B14;border:none;}
</style>
</head>
<body>
<div class="card">
  <div class="tag">GOKU MINI-APP • $safeTitle</div>
  <div id="clock" class="clock">25:00</div>
  <div class="row">
    <button class="go" onclick="toggle()">Start / Pause</button>
    <button onclick="resetT()">Reset</button>
  </div>
</div>
<script>
  let sec=1500, id=null;
  function show(){ const m=String(Math.floor(sec/60)).padStart(2,'0'), s=String(sec%60).padStart(2,'0'); document.getElementById('clock').textContent=m+':'+s; }
  function toggle(){ if(id){clearInterval(id);id=null;return;} id=setInterval(()=>{ if(sec>0){sec--;show();}else{clearInterval(id);id=null;} },1000); }
  function resetT(){ clearInterval(id);id=null;sec=1500;show(); }
</script>
</body>
</html>
            """.trimIndent()
        }

        private fun todoAndNotesTemplateHtml(title: String, prompt: String): String {
            val safeTitle = escapeHtml(title)
            val safePrompt = escapeHtml(prompt)
            return """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1.0">
<title>$safeTitle</title>
<style>
  *{box-sizing:border-box;font-family:system-ui,-apple-system,sans-serif;}
  body{margin:0;min-height:100vh;background:#070B14;color:#E2E8F0;padding:18px;display:flex;justify-content:center;}
  .wrap{width:100%;max-width:440px;background:#0F172A;border:1px solid #1E293B;border-radius:22px;padding:18px;align-self:flex-start;}
  .tag{font-size:11px;letter-spacing:1.3px;color:#00E5FF;font-weight:700;}
  h1{margin:6px 0 4px;font-size:22px;color:#fff;}
  .sub{font-size:13px;color:#94A3B8;margin-bottom:14px;}
  .bar{display:flex;gap:8px;}
  input{flex:1;min-height:48px;border-radius:12px;border:1px solid #334155;background:#070B14;color:#fff;padding:0 12px;font-size:15px;}
  button{min-height:48px;padding:0 16px;border-radius:12px;border:none;background:#00E5FF;color:#070B14;font-weight:700;cursor:pointer;}
  ul{list-style:none;padding:0;margin:14px 0 0;display:flex;flex-direction:column;gap:8px;}
  li{background:#070B14;border:1px solid #1E293B;border-radius:12px;padding:12px;display:flex;justify-content:space-between;align-items:center;}
  .done{text-decoration:line-through;color:#64748B;}
</style>
</head>
<body>
<div class="wrap">
  <div class="tag">GOKU MINI-APP</div>
  <h1>$safeTitle</h1>
  <div class="sub">$safePrompt</div>
  <div class="bar"><input id="inp" placeholder="Add item…"/><button onclick="addItem()">Add</button></div>
  <ul id="list"></ul>
</div>
<script>
  const key='goku_mini_${buildSlug(prompt)}';
  let items=[];
  try{ items=JSON.parse(localStorage.getItem(key)||'[]'); if(!Array.isArray(items)) items=[]; }catch(e){ items=[]; }
  function save(){ try{ localStorage.setItem(key, JSON.stringify(items)); }catch(e){} draw(); }
  function addItem(){ const v=document.getElementById('inp').value.trim(); if(!v) return; items.push({t:v,d:false}); document.getElementById('inp').value=''; save(); }
  function toggle(i){ items[i].d=!items[i].d; save(); }
  function del(i){ items.splice(i,1); save(); }
  function draw(){
    const ul=document.getElementById('list'); ul.textContent='';
    items.forEach((x,i)=>{
      const li=document.createElement('li');
      const sp=document.createElement('span');
      sp.textContent=String(x.t||'');
      if(x.d) sp.className='done';
      sp.style.cursor='pointer';
      sp.addEventListener('click', ()=>toggle(i));
      const btn=document.createElement('button');
      btn.textContent='X';
      btn.style.cssText='background:#FF3B5C;color:#fff;min-height:36px';
      btn.addEventListener('click', ()=>del(i));
      li.appendChild(sp);
      li.appendChild(btn);
      ul.appendChild(li);
    });
  }
  draw();
</script>
</body>
</html>
            """.trimIndent()
        }
    }
}
