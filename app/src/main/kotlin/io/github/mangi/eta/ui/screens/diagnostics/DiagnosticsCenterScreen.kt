package io.github.mangi.eta.ui.screens.diagnostics

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import io.github.mangi.eta.R
import io.github.mangi.eta.core.CrashRecordView
import io.github.mangi.eta.core.CrashRecorder
import io.github.mangi.eta.core.DiagnosticsBundle
import io.github.mangi.eta.core.SharedStorage
import io.github.mangi.eta.data.db.DatabaseMaintenance
import io.github.mangi.eta.ui.components.EtaPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.components.MiuixDialogActions
import io.github.mangi.eta.ui.components.MiuixScaffoldPage
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 设置 → 关于 → 诊断与日志：把「导出诊断包」和「崩溃记录」合成一个入口。
 *
 * 两件事性质相关（都是出事之后的现场），原来在关于页各占一行、还各自带箭头指向不存在
 * 的下一级；合并后动作就地执行：生成诊断包、点开看崩溃摘要（脱敏，可复制）、
 * 逐份分享崩溃记录、清空留证，都不离开本页。
 */
@Composable
internal fun DiagnosticsCenterScreen(onBack: () -> Unit) {
    // 启动系统分享面板必须用 Activity 上下文（或至少带 NEW_TASK）：
    // applicationContext 直接 startActivity 会抛 AndroidRuntimeException，失败被吞就是「闪一下」。
    val host = LocalContext.current
    val context = host.applicationContext
    val scope = rememberCoroutineScope()
    var crashes by remember { mutableStateOf<List<File>>(emptyList()) }
    var bundleCount by remember { mutableStateOf(0) }
    var autoCount by remember { mutableStateOf(0) }
    var pending by remember { mutableStateOf(false) }
    var payload by remember { mutableStateOf<ByteArray?>(null) }
    var sharingName by remember { mutableStateOf<String?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var lastSaved by remember { mutableStateOf<String?>(null) }
    var round by remember { mutableStateOf(0) }
    var dbChecking by remember { mutableStateOf(false) }
    // 崩溃记录内置查看：列表行异常简名（只读文件头部）+ 当前打开的脱敏摘要。
    var crashLabels by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var viewingName by remember { mutableStateOf<String?>(null) }
    var viewingDetail by remember { mutableStateOf<CrashRecordView.Detail?>(null) }
    var viewingLoading by remember { mutableStateOf(false) }

    // 目录不可写（没给所有文件访问权限等）时退回系统文件选择器。
    val saver = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        val bytes = payload
        payload = null
        if (uri == null || bytes == null) return@rememberLauncherForActivityResult
        scope.launch {
            val saved = runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { stream ->
                        stream.write(bytes)
                    } ?: error("诊断包输出流不可用")
                }
            }.isSuccess
            Toast.makeText(
                context,
                if (saved) "诊断包已保存" else "诊断包保存失败",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    LaunchedEffect(round) {
        withContext(Dispatchers.IO) {
            val records = CrashRecorder.records(context)
            crashes = records
            // 列表行顺带显示异常类型：每份只读头部 4 KB 解析，不整份读入。
            crashLabels = records.mapNotNull { file ->
                val head = runCatching {
                    file.inputStream().use { stream ->
                        String(stream.readNBytes(4096), Charsets.UTF_8)
                    }
                }.getOrNull() ?: return@mapNotNull null
                CrashRecordView.exceptionLabel(head)?.let { file.name to it }
            }.toMap()
            bundleCount = countZips(File(DiagnosticsBundle.DEFAULT_DIR))
            autoCount = countZips(File(SharedStorage.DIAGNOSTICS_AUTO_DIR))
        }
    }

    val openCrash: (File) -> Unit = { file ->
        if (!viewingLoading) {
            viewingLoading = true
            scope.launch {
                val detail = withContext(Dispatchers.IO) {
                    runCatching { CrashRecordView.parse(file.readText(Charsets.UTF_8)) }.getOrNull()
                }
                viewingLoading = false
                if (detail == null) {
                    Toast.makeText(
                        context,
                        context.getString(R.string.diag_crash_read_failed),
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    viewingName = file.name
                    viewingDetail = detail
                }
            }
        }
    }

    val exportBundle: () -> Unit = {
        if (!pending) {
            pending = true
            scope.launch {
                val bytes = runCatching {
                    withContext(Dispatchers.IO) { DiagnosticsBundle.collect(context) }
                }.getOrNull()
                pending = false
                if (bytes == null) {
                    Toast.makeText(context, "诊断包生成失败", Toast.LENGTH_SHORT).show()
                } else {
                    val name = DiagnosticsBundle.defaultFileName()
                    val saved = withContext(Dispatchers.IO) {
                        runCatching {
                            val dir = File(DiagnosticsBundle.DEFAULT_DIR)
                            if (!SharedStorage.ensureDirectory(dir)) error("无法创建诊断包目录")
                            File(dir, name).apply { writeBytes(bytes) }
                        }.getOrNull()
                    }
                    if (saved != null) {
                        lastSaved = "${saved.name} · ${saved.length() / 1024} KB"
                        round += 1
                        Toast.makeText(context, "诊断包已存到：${saved.absolutePath}", Toast.LENGTH_LONG).show()
                    } else {
                        payload = bytes
                        saver.launch(name)
                    }
                }
            }
        }
    }

    val share: (File) -> Unit = { file ->
        if (sharingName == null) {
            sharingName = file.name
            scope.launch {
                val uri = runCatching {
                    withContext(Dispatchers.IO) {
                        val dir = File(context.cacheDir, "diagnostics").apply { mkdirs() }
                        val target = File(dir, file.name)
                        target.writeBytes(file.readBytes())
                        FileProvider.getUriForFile(context, context.packageName + ".fileprovider", target)
                    }
                }.getOrNull()
                sharingName = null
                if (uri == null) {
                    Toast.makeText(context, "崩溃记录导出失败", Toast.LENGTH_SHORT).show()
                } else {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val chooser = Intent.createChooser(send, "分享崩溃记录")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { host.startActivity(chooser) }.onFailure { error ->
                        Toast.makeText(
                            context,
                            "打不开分享面板：" + (error.message ?: error.javaClass.simpleName),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
        }
    }

    MiuixScaffoldPage(title = "诊断与日志", onBack = onBack) {
        item(key = "diagnostics-head") {
            EtaPreferenceGroup {
                EtaPreference(
                    title = "出事之后的现场都在这",
                    summary = "诊断包带走整份上下文，崩溃记录一份一份留着；两者都只读采集，不改设置",
                )
            }
        }

        item(key = "diagnostics-bundle") {
            EtaPreferenceGroupTitle("诊断包")
            EtaPreferenceGroup {
                EtaPreference(
                    title = if (pending) "正在收集…" else "生成诊断包",
                    summary = lastSaved?.let { "上次生成：$it" }
                        ?: "状态快照 + 崩溃现场 + 自留日志 + 行为核查 + 最近 logcat",
                    enabled = !pending,
                    endActions = {
                        EtaTextButton(
                            text = if (pending) "收集中" else "生成",
                            enabled = !pending,
                            onClick = exportBundle,
                        )
                    },
                )
                EtaPreferenceDivider(hasLeading = true)
                EtaPreference(
                    title = "已存诊断包",
                    summary = "手动 $bundleCount 份 · 自动 $autoCount 份（每周一次，只留最近 4 份）",
                )
            }
        }

        item(key = "diagnostics-database") {
            EtaPreferenceGroupTitle("数据库")
            EtaPreferenceGroup {
                EtaPreference(
                    title = if (dbChecking) "正在体检…" else "数据库体检与修复",
                    summary = "检查索引一致性，发现损坏时重建索引（只重建索引，不改会话与设置）",
                    enabled = !dbChecking,
                    endActions = {
                        EtaTextButton(
                            text = if (dbChecking) "体检中" else "开始",
                            enabled = !dbChecking,
                            onClick = {
                                scope.launch {
                                    dbChecking = true
                                    val report = runCatching {
                                        DatabaseMaintenance.checkAndRepair(context)
                                    }
                                    dbChecking = false
                                    val message = report.fold(
                                        onSuccess = { result ->
                                            when (result.verdict) {
                                                DatabaseMaintenance.Verdict.HEALTHY -> "数据库索引正常"
                                                DatabaseMaintenance.Verdict.REPAIRED ->
                                                    "已重建索引，复检通过（修复前 ${result.problems.size} 条异常）"

                                                DatabaseMaintenance.Verdict.STILL_BROKEN ->
                                                    "仍有 ${result.problems.size} 处异常：" +
                                                        result.problems.firstOrNull().orEmpty()
                                            }
                                        },
                                        onFailure = { failure ->
                                            "体检失败：${failure.message ?: failure.javaClass.simpleName}"
                                        },
                                    )
                                    Toast.makeText(host, message, Toast.LENGTH_LONG).show()
                                }
                            },
                        )
                    },
                )
            }
        }

        item(key = "diagnostics-crash") {
            EtaPreferenceGroupTitle("崩溃记录（${crashes.size} / 最多 ${CrashRecorder.MAX_KEPT} 份）")
            EtaPreferenceGroup {
                if (crashes.isEmpty()) {
                    EtaPreference(
                        title = "暂无崩溃记录",
                        summary = "崩溃时会自动留证到 files/crash，含调用栈与日志尾部",
                    )
                } else {
                    crashes.forEachIndexed { index, file ->
                        if (index > 0) EtaPreferenceDivider(hasLeading = true)
                        EtaPreference(
                            title = file.name,
                            summary = crashSummary(file, crashLabels[file.name]) +
                                " · " + stringResource(R.string.diag_crash_tap_hint),
                            enabled = sharingName == null,
                            onClick = { openCrash(file) },
                            endActions = {
                                EtaTextButton(
                                    text = "分享",
                                    enabled = sharingName == null,
                                    onClick = { share(file) },
                                )
                            },
                        )
                    }
                    EtaPreferenceDivider(hasLeading = true)
                    EtaPreference(
                        title = "清空崩溃记录",
                        summary = "只删留证文件，不动诊断包、不影响运行",
                        endActions = {
                            EtaTextButton(
                                text = "清空",
                                onClick = { confirmClear = true },
                            )
                        },
                    )
                }
            }
        }
    }

    val detail = viewingDetail
    if (detail != null) {
        // 展示与复制共用同一份脱敏文本，所见即所复制。
        val unknown = stringResource(R.string.diag_crash_unknown)
        val summaryText = buildString {
            append(stringResource(R.string.diag_crash_label_time)).append("：")
                .append(detail.time ?: unknown).append('\n')
            append(stringResource(R.string.diag_crash_label_exception)).append("：")
                .append(detail.exceptionType ?: unknown).append('\n')
            detail.message?.let {
                append(stringResource(R.string.diag_crash_label_message)).append("：")
                    .append(it).append('\n')
            }
            detail.metaLines.forEach { append(it).append('\n') }
            append('\n').append(stringResource(R.string.diag_crash_label_stack)).append("：\n")
            append(detail.stackSummary.ifBlank { stringResource(R.string.diag_crash_stack_empty) })
            if (detail.stackTruncated) {
                append('\n').append(stringResource(R.string.diag_crash_stack_truncated))
            }
        }
        EtaWindowDialog(
            show = true,
            title = viewingName,
            summary = stringResource(R.string.diag_crash_view_hint),
            onDismissRequest = { viewingDetail = null; viewingName = null },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 400.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                SelectionContainer {
                    Text(
                        text = summaryText,
                        style = MiuixTheme.textStyles.body2.copy(fontFamily = FontFamily.Monospace),
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
            MiuixDialogActions(
                confirmText = stringResource(R.string.diag_crash_copy),
                cancelText = stringResource(R.string.diag_crash_close),
                onCancel = { viewingDetail = null; viewingName = null },
                onConfirm = {
                    val manager = context.getSystemService(ClipboardManager::class.java)
                    val copied = manager != null && runCatching {
                        manager.setPrimaryClip(ClipData.newPlainText("Eta crash summary", summaryText))
                    }.isSuccess
                    Toast.makeText(
                        context,
                        context.getString(
                            if (copied) R.string.diag_crash_copied else R.string.diag_crash_read_failed,
                        ),
                        Toast.LENGTH_SHORT,
                    ).show()
                },
            )
        }
    }

    if (confirmClear) {
        EtaWindowDialog(
            show = true,
            title = "清空崩溃记录？",
            summary = "会删掉全部 ${crashes.size} 份留证，删了没法恢复。",
            onDismissRequest = { confirmClear = false },
        ) {
            MiuixDialogActions(
                confirmText = "清空",
                destructive = true,
                onCancel = { confirmClear = false },
                onConfirm = {
                    confirmClear = false
                    scope.launch {
                        withContext(Dispatchers.IO) { CrashRecorder.clear(context) }
                        round += 1
                        Toast.makeText(context, "已清空崩溃记录", Toast.LENGTH_SHORT).show()
                    }
                },
            )
        }
    }
}

private fun countZips(dir: File): Int = dir
    .listFiles { file -> file.isFile && file.name.startsWith("Eta-诊断包-") && file.name.endsWith(".zip") }
    ?.size ?: 0

private fun crashSummary(file: File, exceptionLabel: String?): String {
    val kb = (file.length() + 1023) / 1024
    val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(file.lastModified()))
    return if (exceptionLabel.isNullOrBlank()) "$time · $kb KB" else "$time · $kb KB · $exceptionLabel"
}
