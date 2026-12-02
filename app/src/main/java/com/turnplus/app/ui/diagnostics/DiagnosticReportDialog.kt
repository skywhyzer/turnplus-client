// TURNPLUS Client — UI: предпросмотр и отправка диагностического отчёта (поддержка / GitHub Issues).
package com.turnplus.app.ui.diagnostics

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.turnplus.app.diagnostics.DiagnosticReportBuilder
import com.turnplus.app.ui.theme.TurnplusColors
import com.turnplus.core.engine.LatencyResult
import kotlinx.coroutines.launch

/**
 * Диалог предпросмотра диагностического отчёта с гарантированной очисткой секретов
 * и явными действиями пользователя: копирование, отправка в поддержку или GitHub Issues.
 */
@Composable
fun DiagnosticReportDialog(
    context: Context,
    triggerReason: String,
    batchResults: Map<String, LatencyResult> = emptyMap(),
    onDismiss: () -> Unit,
    onFeedback: (String) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var report by remember { mutableStateOf<DiagnosticReportBuilder.GeneratedReport?>(null) }
    var buildError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(triggerReason, batchResults) {
        runCatching {
            DiagnosticReportBuilder.buildReport(
                context = context,
                triggerReason = triggerReason,
                batchResults = batchResults,
            )
        }.onSuccess {
            report = it
        }.onFailure {
            buildError = it.message ?: "Не удалось сформировать отчёт"
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Outlined.BugReport,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text("Диагностический отчёт")
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = TurnplusColors.terminalGreen.copy(alpha = 0.12f),
                    border = BorderStroke(1.dp, TurnplusColors.terminalGreen.copy(alpha = 0.35f)),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Security,
                            contentDescription = null,
                            tint = TurnplusColors.terminalGreen,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Пароли, токены, ключи, ссылки на звонки и секреты подписок автоматически очищены.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TurnplusColors.terminalGreen,
                        )
                    }
                }

                when {
                    buildError != null -> {
                        Text(
                            text = buildError!!,
                            color = TurnplusColors.terminalRed,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }

                    report == null -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 120.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp))
                        }
                    }

                    else -> {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 160.dp, max = 300.dp),
                            shape = RoundedCornerShape(12.dp),
                            color = TurnplusColors.terminalBg,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Text(
                                text = report!!.markdown,
                                color = TurnplusColors.terminalText,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                modifier = Modifier
                                    .verticalScroll(rememberScrollState())
                                    .padding(10.dp),
                            )
                        }
                        Text(
                            text = "Проверьте текст выше и выберите способ отправки:",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            val ready = report
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (ready != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                DiagnosticReportBuilder.copyToClipboard(context, ready.markdown)
                                onFeedback("Отчёт скопирован в буфер обмена")
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                        ) {
                            Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Копия", maxLines = 1, softWrap = false, fontSize = 13.sp)
                        }
                        Button(
                            onClick = {
                                scope.launch {
                                    DiagnosticReportBuilder.shareReportToSupport(context, ready)
                                        .onFailure { onFeedback(it.message ?: "Не удалось открыть меню отправки") }
                                }
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                        ) {
                            Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Поддержка", maxLines = 1, softWrap = false, fontSize = 13.sp)
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            DiagnosticReportBuilder.openGitHubIssue(context, ready)
                                .onSuccess {
                                    onFeedback("Полный отчёт скопирован в буфер — вставьте его в GitHub Issue")
                                }
                                .onFailure {
                                    onFeedback(it.message ?: "Не удалось открыть GitHub")
                                }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Icon(Icons.Outlined.BugReport, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Создать GitHub Issue", fontWeight = FontWeight.Medium)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("Закрыть")
                    }
                }
            }
        },
    )
}
