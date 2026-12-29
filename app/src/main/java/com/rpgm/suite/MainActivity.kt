
package com.rpgm.suite

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract as DC
import android.view.WindowManager
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

private class Target(val text: String, val width: Int?, val apply: (String) -> Unit)
private val CODE = Regex("""(\\[Tt]\[[^\]]*\]|\\[a-zA-Z]+\[\d+\]|\\[a-zA-Z]+|\\\W|<[^>]+>|%+\d+|\{\d+\})""")

class MainActivity : Activity() {
    private lateinit var key: EditText
    private lateinit var model: EditText
    private lateinit var log: TextView
    private lateinit var start: Button
    private var folder: Uri? = null
    @Volatile private var stop = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val prefs = getPreferences(MODE_PRIVATE)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 64, 32, 32) }
        key = EditText(this).apply { hint = "API key Gemini"; inputType = 129; setText(prefs.getString("key", "")) }
        model = EditText(this).apply { hint = "Model"; setText(prefs.getString("model", "gemini-3.5-flash-lite")) }
        fun button(label: String, action: () -> Unit) =
            Button(this).apply { text = label; setOnClickListener { action() }; box.addView(this) }
        box.addView(key); box.addView(model)
        button("Pilih folder data game") { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 1) }
        start = button("Mulai terjemahkan") {
            val dir = folder
            if (dir == null || key.text.isBlank()) say("Isi API key dan pilih folder dulu.")
            else {
                val k = key.text.toString().trim(); val m = model.text.toString().trim()
                prefs.edit().putString("key", k).putString("model", m).apply()
                stop = false; start.isEnabled = false
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                thread {
                    try { run(dir, k, m) } catch (e: Exception) { say("Berhenti: ${e.message}") }
                    runOnUiThread { start.isEnabled = true; window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                }
            }
        }
        button("Hentikan") { stop = true }
        log = TextView(this).apply { setTextIsSelectable(true) }
        box.addView(ScrollView(this).apply { addView(log) })
        setContentView(box)
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (result == RESULT_OK) { folder = data?.data; say("Folder dipilih: ${folder?.lastPathSegment}") }
    }

    private fun say(s: String) = runOnUiThread { log.append(s + "\n") }

    private fun list(tree: Uri, parent: String): Map<String, Uri> {
        val out = sortedMapOf<String, Uri>()
        val columns = arrayOf(DC.Document.COLUMN_DOCUMENT_ID, DC.Document.COLUMN_DISPLAY_NAME)
        contentResolver.query(DC.buildChildDocumentsUriUsingTree(tree, parent), columns, null, null, null)?.use {
            while (it.moveToNext()) out[it.getString(1)] = DC.buildDocumentUriUsingTree(tree, it.getString(0))
        }
        return out
    }

    private fun run(tree: Uri, apiKey: String, modelName: String) {
        val rootId = DC.getTreeDocumentId(tree)
        val files = list(tree, rootId)
        val outDir = files["hasil_terjemahan"] ?: DC.createDocument(contentResolver,
            DC.buildDocumentUriUsingTree(tree, rootId), DC.Document.MIME_TYPE_DIR, "hasil_terjemahan")!!
        val done = list(tree, DC.getDocumentId(outDir))
        val wanted = Regex("""(Map\d+|CommonEvents|Troops|Actors|Armors|Weapons|Items|Skills|States|Classes|Enemies)\.json""")
        for ((name, uri) in files) {
            if (stop) break
            if (!wanted.matches(name) || name in done) continue
            val raw = contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }.removePrefix("\uFEFF").trim()
            val root: Any = if (raw.startsWith("[")) JSONArray(raw) else JSONObject(raw)
            val targets = mutableListOf<Target>()
            walk(root, targets)
            say("$name: ${targets.size} teks")
            var count = 0
            for (batch in targets.chunked(10)) {
                if (stop) break
                val result = translate(batch.map { it.text }, apiKey, modelName)
                batch.zip(result).forEach { (t, r) -> t.apply(if (t.width != null) wrap(r, t.width) else r) }
                count += batch.size
                say("  $count/${targets.size}")
                Thread.sleep(3000)
            }
            if (stop) break
            val file = DC.createDocument(contentResolver, outDir, "application/json", name)!!
            contentResolver.openOutputStream(file, "wt")!!.use { it.write(root.toString().toByteArray()) }
        }
        say(if (stop) "Dihentikan." else "Selesai. Hasil ada di folder hasil_terjemahan.")
    }

    private fun walk(node: Any?, out: MutableList<Target>) {
        if (node is JSONArray) {
            if ((0 until node.length()).any { node.optJSONObject(it)?.has("code") == true }) events(node, out)
            else for (i in 0 until node.length()) walk(node.opt(i), out)
        } else if (node is JSONObject) {
            for (k in node.keys().asSequence().toList()) {
                val v = node.opt(k)
                // "name" di Map/CommonEvents adalah nama internal, jadi hanya database yang diterjemahkan
                val dbName = k == "name" && (node.has("description") || node.has("nickname") || node.has("traits"))
                if (v is String && v.isNotBlank() && (dbName || k == "description" || k == "profile" ||
                        k == "nickname" || k == "displayName" || k.startsWith("message")))
                    out.add(Target(v, null) { node.put(k, it) })
                else walk(v, out)
            }
        }
    }

    private fun events(list: JSONArray, out: MutableList<Target>) {
        // Dibangun ulang karena terjemahan bisa butuh baris 401 tambahan
        val old = (0 until list.length()).map { list.getJSONObject(it) }
        val rebuilt = mutableListOf<Any>()
        var i = 0
        var face = false
        while (i < old.size) {
            val cmd = old[i]
            val code = cmd.optInt("code")
            val p = cmd.optJSONArray("parameters")
            if (code == 401 && p != null) {
                val group = mutableListOf<JSONObject>()
                while (i < old.size && old[i].optInt("code") == 401) group.add(old[i++])
                val text = group.joinToString(" ") { it.getJSONArray("parameters").getString(0) }
                val marker = JSONObject().put("lines", JSONArray(group))
                rebuilt.add(marker)
                if (text.isNotBlank()) out.add(Target(text, if (face) 38 else 50) { translated ->
                    val lines = translated.split("\n")
                    val indent = group[0].optInt("indent")
                    marker.put("lines", JSONArray(lines.map {
                        JSONObject().put("code", 401).put("indent", indent).put("parameters", JSONArray().put(it))
                    }))
                })
                continue
            }
            if (code == 101 && p != null) {
                face = p.optString(0).isNotEmpty()
                if (p.optString(4).isNotBlank()) out.add(Target(p.getString(4), null) { p.put(4, it) })
            }
            if (code == 102) p?.optJSONArray(0)?.let { c ->
                for (n in 0 until c.length()) out.add(Target(c.getString(n), null) { c.put(n, it) })
            }
            if (code == 405 && p != null && p.optString(0).isNotBlank()) out.add(Target(p.getString(0), 50) { p.put(0, it.replace("\n", " ")) })
            rebuilt.add(cmd)
            i++
        }
        // Teks diterapkan belakangan, lalu daftar diratakan kembali
        if (rebuilt.isNotEmpty()) out.add(Target("", null) {
            while (list.length() > 0) list.remove(list.length() - 1)
            for (item in rebuilt) {
                val lines = (item as JSONObject).optJSONArray("lines")
                if (lines == null) list.put(item) else for (n in 0 until lines.length()) list.put(lines.get(n))
            }
        })
    }

    private fun wrap(text: String, width: Int): String {
        val lines = mutableListOf("")
        for (word in text.split(Regex("\\s+")).filter { it.isNotEmpty() }) {
            val joined = if (lines.last().isEmpty()) word else lines.last() + " " + word
            if (lines.last().isNotEmpty() && joined.replace(CODE, "").length > width) lines.add(word)
            else lines[lines.lastIndex] = joined
        }
        return lines.joinToString("\n")
    }

    private fun translate(texts: List<String>, apiKey: String, modelName: String): List<String> {
        val codes = texts.map { mutableListOf<String>() }
        val safe = JSONArray(texts.mapIndexed { n, t ->
            CODE.replace(t) { codes[n].add(it.value); "[[KODE_${codes[n].size - 1}]]" }
        })
        if (texts.all { it.isEmpty() }) return texts
        val prompt = "Kamu penerjemah video game. Terjemahkan ke Bahasa Indonesia yang natural dan luwes. " +
            "Balas dengan array JSON berisi tepat ${texts.size} string, urutan sama. String kosong tetap kosong. " +
            "Jangan ubah token [[KODE_n]].\n$safe"
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json")
                .put("responseSchema", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING"))))
        var error = ""
        for (attempt in 1..4) {
            val c = URL("https://generativelanguage.googleapis.com/v1beta/models/$modelName:generateContent").openConnection() as HttpURLConnection
            try {
                c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 30000; c.readTimeout = 120000
                c.setRequestProperty("Content-Type", "application/json")
                c.setRequestProperty("x-goog-api-key", apiKey)
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                if (c.responseCode == 200) {
                    val json = JSONObject(c.inputStream.bufferedReader().readText())
                    val parts = json.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
                    val arr = JSONArray((0 until parts.length()).joinToString("") { parts.getJSONObject(it).optString("text") })
                    check(arr.length() == texts.size) { "jumlah baris tidak cocok" }
                    return texts.indices.map { n ->
                        var r = arr.getString(n)
                        codes[n].forEachIndexed { x, code ->
                            check("[[KODE_$x]]" in r) { "kode game hilang" }
                            r = r.replace("[[KODE_$x]]", code)
                        }
                        r
                    }
                }
                error = "HTTP ${c.responseCode}"
                if (c.responseCode in listOf(400, 401, 403, 404)) break
            } catch (e: Exception) { error = e.message ?: "gagal" }
            finally { c.disconnect() }
            say("  Coba lagi ($error)")
            Thread.sleep(20000L * attempt)
        }
        // Satu baris bermasalah tidak boleh menggagalkan satu batch
        if (texts.size > 1 && !error.startsWith("HTTP")) return texts.flatMap { translate(listOf(it), apiKey, modelName) }
        if (!error.startsWith("HTTP")) { say("  Dilewati: ${texts[0].take(40)}"); return texts }
        throw Exception(error)
    }
}
