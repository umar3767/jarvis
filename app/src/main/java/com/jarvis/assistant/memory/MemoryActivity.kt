package com.jarvis.assistant.memory

import android.os.Bundle
import android.content.Intent
import android.widget.EditText
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.ui.*
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.jarvis.assistant.R
import com.jarvis.assistant.ui.padForSystemBars
import java.util.concurrent.Executors

/**
 * Everything Jarvis has been asked to remember: notes and taught app names. Tap a note to edit it, hold any row to
 * delete it. All of it is stored on this phone only.
 */
class MemoryActivity : AppCompatActivity() {
    private val historyOnly by lazy { intent.getBooleanExtra(EXTRA_HISTORY, false) }
    private lateinit var store: MemoryStore
    private var records by mutableStateOf<List<MemoryStore.Item>?>(null)
    internal val loaded get() = records != null
    private val io = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = MemoryStore.get(this)
        val content = ComposeView(this)
        setContentView(content)
        content.padForSystemBars()
        content.setContent { Journal() }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable private fun Journal() {
        val rows = records.orEmpty()
        Column(Modifier.fillMaxSize().background(Paper), horizontalAlignment = Alignment.CenterHorizontally) {
            Masthead(false, { finish() }) {
                startActivity(Intent(this@MemoryActivity, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_TAB, R.id.nav_settings).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
                finish()
            }
            LazyColumn(Modifier.widthIn(max = 640.dp).fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(horizontal = 23.dp, vertical = 22.dp)) {
                item {
                    Copy(if (historyOnly) "История" else "Память", 29, tracking = -.05f, medium = true)
                    Spacer(Modifier.height(10.dp))
                    Copy(if (historyOnly) "Откройте задачу, чтобы увидеть её шаги. Удерживайте запись для удаления."
                        else "Заметки и названия приложений хранятся на этом устройстве. Нажмите для изменения, удерживайте для удаления.", 12, Muted)
                    Spacer(Modifier.height(24.dp))
                    RuleLine()
                    if (records != null && rows.isEmpty()) {
                        Copy(if (historyOnly) "Здесь появятся выполненные задачи." else "Пока нет сохранённых записей.",
                            color = Muted, modifier = Modifier.padding(vertical = 24.dp))
                    }
                }
                items(rows, key = { "${it.kind}:${it.id}" }) { record ->
                    Column(Modifier.fillMaxWidth().combinedClickable(onClick = { edit(record) },
                        onLongClick = { confirmDelete(record) }).padding(vertical = 15.dp)) {
                        Copy(MemoryLabels.title(this@MemoryActivity, record), 15)
                        Copy(MemoryLabels.detail(this@MemoryActivity, record), 12, Muted)
                    }
                    RuleLine()
                }
                if (rows.isNotEmpty()) item {
                    Copy(if (historyOnly) "Очистить историю" else "Удалить всё", 13, Color(0xffa43d31),
                        Modifier.fillMaxWidth().clickable { confirmClear() }.padding(vertical = 16.dp))
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }

    private fun refresh() {
        if (isFinishing || isDestroyed) return
        io.execute {
            val result = runCatching { if (historyOnly) store.history() else store.all() }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val loaded = result.getOrElse {
                    Toast.makeText(this, R.string.load_failed, Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                records = loaded
            }
        }
    }

    private fun edit(item: MemoryStore.Item) {
        if (item.kind == MemoryStore.Kind.TASK) {
            TaskReplayDialog.forTask(item).show(supportFragmentManager, "task-replay")
            return
        }
        if (item.kind != MemoryStore.Kind.FACT) {
            confirmDelete(item)
            return
        }
        val input = EditText(this).apply { setText(item.title); setSelection(text.length) }
        AlertDialog.Builder(this)
            .setTitle(R.string.edit_note)
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val text = input.text.toString()
                if (SensitiveFilter.isSensitive(text)) Toast.makeText(this, SensitiveFilter.REFUSAL, Toast.LENGTH_SHORT).show()
                else updateStore { store.updateFact(item.id, text) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmDelete(item: MemoryStore.Item) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.delete_memory, MemoryLabels.title(this, item)))
            .setPositiveButton(R.string.delete) { _, _ -> updateStore { store.delete(item.kind, item.id) } }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setMessage(if (historyOnly) R.string.confirm_clear_history else R.string.confirm_clear_all)
            .setPositiveButton(R.string.delete) { _, _ ->
                updateStore { if (historyOnly) store.clearHistory() else store.clearAll() }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun updateStore(change: () -> Unit) {
        io.execute {
            val result = runCatching(change)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (result.isSuccess) refresh()
                else Toast.makeText(this, R.string.update_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    companion object { const val EXTRA_HISTORY = "task_history" }
}
