package com.example.tvinstaller

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.ViewGroup
import android.widget.*
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private var ipkUri: Uri? = null
    private lateinit var etIp: EditText
    private lateinit var etPort: EditText
    private lateinit var etUser: EditText
    private lateinit var etPass: EditText
    private lateinit var tvFile: TextView
    private lateinit var tvLog: TextView
    private lateinit var btnInstall: Button
    private lateinit var scroll: ScrollView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("tv", MODE_PRIVATE)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        fun edit(hint: String, text: String, type: Int = InputType.TYPE_CLASS_TEXT) =
            EditText(this).apply { this.hint = hint; setText(text); inputType = type; setSingleLine() }
        etIp = edit("TV IP (e.g. 192.168.0.105)", prefs.getString("ip", "") ?: "")
        etPort = edit("SSH port", prefs.getString("port", "22") ?: "22", InputType.TYPE_CLASS_NUMBER)
        etUser = edit("Username", prefs.getString("user", "root") ?: "root")
        etPass = edit("Password (blank if none)", prefs.getString("pass", "") ?: "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        tvFile = TextView(this).apply { text = "No IPK selected"; setPadding(0, 24, 0, 8) }
        val btnPick = Button(this).apply { text = "Select IPK file" }
        btnInstall = Button(this).apply { text = "Install on TV" }
        tvLog = TextView(this).apply { textSize = 13f; setTextIsSelectable(true) }
        scroll = ScrollView(this).apply {
            addView(tvLog)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        listOf(etIp, etPort, etUser, etPass, btnPick, tvFile, btnInstall, scroll).forEach { root.addView(it) }
        setContentView(root)

        btnPick.setOnClickListener {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            startActivityForResult(i, 1)
        }
        btnInstall.setOnClickListener {
            val uri = ipkUri
            if (uri == null) { log("Select an IPK first"); return@setOnClickListener }
            prefs.edit()
                .putString("ip", etIp.text.toString().trim())
                .putString("port", etPort.text.toString().trim())
                .putString("user", etUser.text.toString().trim())
                .putString("pass", etPass.text.toString()).apply()
            btnInstall.isEnabled = false
            tvLog.text = ""
            thread { install(uri) }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == RESULT_OK) {
            ipkUri = data?.data
            tvFile.text = ipkUri?.let { name(it) } ?: "No IPK selected"
        }
    }

    private fun name(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use {
            val idx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (it.moveToFirst() && idx >= 0) return it.getString(idx)
        }
        return uri.lastPathSegment ?: "file"
    }

    private fun log(s: String) = runOnUiThread {
        tvLog.append(s + "\n")
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun install(uri: Uri) {
        val remote = "/media/developer/temp/app.ipk"
        try {
            val session = JSch().getSession(
                etUser.text.toString().trim().ifEmpty { "root" },
                etIp.text.toString().trim(),
                etPort.text.toString().trim().toIntOrNull() ?: 22
            )
            session.setPassword(etPass.text.toString())
            session.setConfig("StrictHostKeyChecking", "no")
            log("Connecting...")
            session.connect(10000)
            log("Connected. Uploading...")

            val up = session.openChannel("exec") as ChannelExec
            up.setCommand("mkdir -p /media/developer/temp && cat > $remote")
            val os = up.outputStream
            up.connect()
            var total = 0L
            contentResolver.openInputStream(uri)!!.use { ins ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    os.write(buf, 0, n); total += n
                }
            }
            os.flush(); os.close()
            var w = 0
            while (!up.isClosed && w++ < 100) Thread.sleep(100)
            up.disconnect()
            log("Uploaded ${total / 1024} KB. Installing...")

            val ins = session.openChannel("exec") as ChannelExec
            ins.setCommand(
                "luna-send -i luna://com.webos.appInstallService/dev/install " +
                "'{\"id\":\"com.ares.defaultName\",\"ipkUrl\":\"$remote\",\"subscribe\":true}'"
            )
            val reader = ins.inputStream.bufferedReader()
            ins.setErrStream(System.err)
            ins.connect()
            val start = System.currentTimeMillis()
            var result = "Timeout (no final status)"
            val lineThread = thread {
                try {
                    while (true) {
                        val line = reader.readLine() ?: break
                        log(line)
                        val l = line.lowercase()
                        if (l.contains("\"returnvalue\":false") || l.contains("failed")) { result = "FAILED"; break }
                        if (l.contains("installed")) { result = "SUCCESS - app installed"; break }
                    }
                } catch (_: Exception) {}
            }
            while (lineThread.isAlive && System.currentTimeMillis() - start < 120000) Thread.sleep(200)
            ins.disconnect()

            val rm = session.openChannel("exec") as ChannelExec
            rm.setCommand("rm -f $remote"); rm.connect(); Thread.sleep(300); rm.disconnect()
            session.disconnect()
            log("== $result ==")
        } catch (e: Exception) {
            log("Error: ${e.message}")
        } finally {
            runOnUiThread { btnInstall.isEnabled = true }
        }
    }
}
