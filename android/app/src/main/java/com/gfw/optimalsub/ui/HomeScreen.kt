package com.gfw.optimalsub.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SignalCellularAlt
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gfw.optimalsub.core.LogCategory
import com.gfw.optimalsub.core.LogEntry
import com.gfw.optimalsub.core.LogLevel
import com.gfw.optimalsub.core.NetworkProfile
import com.gfw.optimalsub.net.VpnStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class LogFilter(val label: String) {
    ALL("全部"),
    IMPORTANT("关键/告警"),
    CFST("测速"),
    SUB("订阅"),
}

@Composable
fun HomeScreen(viewModel: MainViewModel) {
    val context = LocalContext.current
    val cfg by viewModel.config.collectAsState()
    val optState by viewModel.state.collectAsState()
    val net by viewModel.network.collectAsState()
    val progress by viewModel.progress.collectAsState()
    val server by viewModel.serverStatus.collectAsState()
    val logs by viewModel.logs.collectAsState()
    val pendingConfirm by viewModel.pendingConfirmDialog.collectAsState()
    val waitingVpnStop by viewModel.waitingVpnStop.collectAsState()

    var selectedFilter by remember { mutableStateOf(LogFilter.ALL) }
    val filteredLogs = remember(logs, selectedFilter) {
        when (selectedFilter) {
            LogFilter.ALL -> logs
            LogFilter.IMPORTANT -> logs.filter {
                it.level == LogLevel.SUCCESS || it.level == LogLevel.WARN || it.level == LogLevel.ERROR
            }
            LogFilter.CFST -> logs.filter { it.category == LogCategory.CFST || it.category == LogCategory.SEED }
            LogFilter.SUB -> logs.filter { it.category == LogCategory.SUB || it.category == LogCategory.CLASH }
        }
    }

    val listState = rememberLazyListState()
    LaunchedEffect(filteredLogs.size) {
        if (filteredLogs.isNotEmpty()) {
            listState.animateScrollToItem(filteredLogs.lastIndex)
        }
    }

    if (pendingConfirm != null) {
        val req = pendingConfirm!!
        val physicalProfile = net.detectedProfile
        val selectedProfile = optState.activeProfile
        val vpnIntercepting = net.vpnStatus == VpnStatus.ROUTED_THROUGH_VPN
        val seedsCount = optState.profileState(physicalProfile).seeds.size
        val modeDesc = when {
            req.forceFull -> "强制全量测速"
            cfg.seedCount > 0 && seedsCount > 0 -> "优先种子轮（${seedsCount} 个种子），不达标自动转全量"
            else -> "全量测速（当前档案无历史种子）"
        }

        AlertDialog(
            onDismissRequest = { viewModel.dismissConfirmDialog() },
            icon = {
                Icon(
                    imageVector = if (vpnIntercepting) Icons.Default.Warning else if (physicalProfile == NetworkProfile.WIFI) Icons.Default.Wifi else Icons.Default.SignalCellularAlt,
                    contentDescription = null,
                    tint = if (vpnIntercepting) Color(0xFFF59E0B) else MaterialTheme.colorScheme.primary,
                )
            },
            title = { Text("确认优选【${physicalProfile.label}】") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("• 实际测速网络：${physicalProfile.label}（结果将写入【${physicalProfile.label}】档案）")
                    Text("• 测速方式：$modeDesc，端口 ${cfg.effectiveTestPort}（丢包上限：种子 ${cfg.seedMaxLossRate} / 全量 ${cfg.maxLossRate}）")
                    if (selectedProfile != physicalProfile) {
                        Text(
                            text = "• 提醒：当前卡片选的是【${selectedProfile.label}】，如需测【${selectedProfile.label}】请先切换手机网络后再测。",
                            color = Color(0xFFD97706),
                        )
                    }
                    if (vpnIntercepting) {
                        Text(
                            text = "• 代理警告：检测到 Clash VPN 正在接管流量，建议先停用 Clash 再测，避免测速失真。",
                            color = Color(0xFFD97706),
                        )
                    } else {
                        Text(
                            text = "• 网络状态：${net.statusText}",
                            color = Color(0xFF10B981),
                        )
                    }
                }
            },
            confirmButton = {
                if (vpnIntercepting) {
                    Button(onClick = { viewModel.stopClashAndOptimize(context) }) {
                        Text("停止 Clash 并测速")
                    }
                } else {
                    Button(onClick = { viewModel.confirmStartOptimizeDirect() }) {
                        Text("开始测速")
                    }
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = { viewModel.dismissConfirmDialog() }) {
                        Text("取消")
                    }
                    if (vpnIntercepting) {
                        TextButton(onClick = { viewModel.confirmStartOptimizeDirect() }) {
                            Text("仍直接测速")
                        }
                    }
                }
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 1. 状态总览卡片（含 Wi-Fi / 移动网络 双档案切换）
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // 双档案切换条：Wi-Fi / 移动网络 + 自动跟随网络
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ProfileSwitchTile(
                        profile = NetworkProfile.WIFI,
                        savedIp = optState.wifi.bestIp,
                        selected = optState.activeProfile == NetworkProfile.WIFI,
                        isCurrentNetwork = net.hasNetwork && net.detectedProfile == NetworkProfile.WIFI,
                        onClick = { viewModel.selectProfile(NetworkProfile.WIFI) },
                        modifier = Modifier.weight(1f),
                    )
                    ProfileSwitchTile(
                        profile = NetworkProfile.CELLULAR,
                        savedIp = optState.cellular.bestIp,
                        selected = optState.activeProfile == NetworkProfile.CELLULAR,
                        isCurrentNetwork = net.hasNetwork && net.detectedProfile == NetworkProfile.CELLULAR,
                        onClick = { viewModel.selectProfile(NetworkProfile.CELLULAR) },
                        modifier = Modifier.weight(1f),
                    )
                    FilterChip(
                        selected = optState.autoFollowNetwork,
                        onClick = { viewModel.setAutoFollowNetwork(!optState.autoFollowNetwork) },
                        label = { Text("自动", fontSize = 11.sp) },
                        leadingIcon = {
                            Icon(
                                Icons.Default.Sync,
                                contentDescription = "自动跟随网络",
                                modifier = Modifier.size(14.dp),
                            )
                        },
                        modifier = Modifier.height(50.dp),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "当前生效优选 IP（${optState.activeProfile.label}）",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.clickable(enabled = optState.bestIp.isNotEmpty()) {
                                copyToClipboard(context, "优选 IP", optState.bestIp)
                            },
                        ) {
                            Text(
                                text = optState.bestIp.ifEmpty { "尚未优选" },
                                style = MaterialTheme.typography.headlineSmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = if (optState.bestIp.isNotEmpty()) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                            if (optState.bestIp.isNotEmpty()) {
                                Spacer(Modifier.width(6.dp))
                                Icon(
                                    Icons.Default.ContentCopy,
                                    contentDescription = "复制 IP",
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    // 网络 / VPN 状态徽章
                    val badgeColor = when {
                        !net.hasNetwork -> Color(0xFFEF4444)
                        net.vpnStatus == VpnStatus.ROUTED_THROUGH_VPN -> Color(0xFFF59E0B)
                        else -> Color(0xFF10B981)
                    }
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(badgeColor.copy(alpha = 0.14f))
                            .clickable { viewModel.refreshNetwork() }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(badgeColor)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = when (net.vpnStatus) {
                                VpnStatus.DIRECT_NO_VPN -> "${net.transportLabel} · 直连"
                                VpnStatus.BYPASSED_VPN -> "已绕过 VPN"
                                VpnStatus.ROUTED_THROUGH_VPN -> "VPN 接管中"
                            },
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = badgeColor,
                        )
                    }
                }

                // 延迟 / 速度 / 轮次信息
                val metricsLine = buildString {
                    if (optState.bestLatency.isNotEmpty()) append("延迟 ${optState.bestLatency}ms")
                    if (optState.bestSpeed.isNotEmpty()) {
                        if (isNotEmpty()) append("  ·  ")
                        append("速度 ${optState.bestSpeed}MB/s")
                    }
                    if (optState.bestLoss.isNotEmpty()) {
                        if (isNotEmpty()) append("  ·  ")
                        append("丢包 ${optState.bestLoss}")
                    }
                    if (optState.bestRegion.isNotEmpty() && optState.bestRegion != "N/A") {
                        if (isNotEmpty()) append("  ·  ")
                        append(optState.bestRegion)
                    }
                    val roundLabel = when (optState.lastRound) {
                        "seed" -> "种子轮"
                        "full" -> "全量轮"
                        "manual" -> "手动指定"
                        else -> ""
                    }
                    if (roundLabel.isNotEmpty()) {
                        if (isNotEmpty()) append("  ·  ")
                        append(roundLabel)
                    }
                    if (optState.updatedAtMs > 0) {
                        if (isNotEmpty()) append("  ·  ")
                        append(formatShortTime(optState.updatedAtMs))
                    }
                }
                if (metricsLine.isNotEmpty()) {
                    Text(
                        text = metricsLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (cfg.subUrl.isBlank()) {
                    Text(
                        text = "提示：尚未配置上游 sub_url，请先到右下角「设置」填写，或直接点击优选测速。",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFD97706),
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

                // 本地订阅服务行
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clickable { copyToClipboard(context, "本地订阅地址", cfg.localSubUrl) },
                    ) {
                        Text(
                            text = if (server.running) "本地订阅服务 · 运行中" else "本地订阅服务 · 未启动",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (server.running) Color(0xFF10B981) else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = cfg.localSubUrl,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Switch(
                        checked = server.running,
                        onCheckedChange = { viewModel.setLocalServerEnabled(it) },
                    )
                }
            }
        }

        // 2. 主操作按钮 + 进度条 + Clash Meta 联动区
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (progress.running) {
                    Button(
                        onClick = { viewModel.stopOptimize() },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    ) {
                        Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("停止测速")
                    }
                } else {
                    Button(
                        onClick = { viewModel.requestOptimize(forceFull = false) },
                        enabled = !waitingVpnStop,
                        modifier = Modifier.weight(1.35f),
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (waitingVpnStop) "等待停用 Clash..." else "开始优选",
                            maxLines = 1,
                        )
                    }
                    OutlinedButton(
                        onClick = { viewModel.requestOptimize(forceFull = true) },
                        enabled = !waitingVpnStop,
                        modifier = Modifier.weight(0.9f),
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("强制全量", maxLines = 1)
                    }
                }
            }

            if (progress.running) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "[${progress.targetProfile.label}] ${progress.phase.label}",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = progress.detailText,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (progress.total > 0) {
                            LinearProgressIndicator(
                                progress = { progress.fraction },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }

            // Clash Meta 快捷控制条
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val vpnOn = net.isSystemVpnActive
                OutlinedButton(
                    onClick = {
                        if (vpnOn) viewModel.stopClash(context) else viewModel.startClash(context)
                    },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                ) {
                    Icon(
                        Icons.Default.PowerSettingsNew,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = if (vpnOn) Color(0xFFEF4444) else Color(0xFF10B981),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(if (vpnOn) "关闭 Clash" else "启动 Clash", fontSize = 12.sp, maxLines = 1)
                }

                OutlinedButton(
                    onClick = { viewModel.openClash(context) },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                ) {
                    Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("打开 Clash", fontSize = 12.sp, maxLines = 1)
                }

                OutlinedButton(
                    onClick = { viewModel.importSubToClash(context) },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                ) {
                    Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("导入订阅", fontSize = 12.sp, maxLines = 1)
                }
            }
        }

        // 3. 重要日志面板（占剩余全部空间）
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF0F172A)),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LogFilter.entries.forEach { f ->
                            FilterChip(
                                selected = selectedFilter == f,
                                onClick = { selectedFilter = f },
                                label = { Text(f.label, fontSize = 11.sp) },
                                modifier = Modifier.height(28.dp),
                            )
                        }
                    }
                    Row {
                        IconButton(
                            onClick = { copyToClipboard(context, "运行日志", viewModel.exportLogsText()) },
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                Icons.Default.ContentCopy,
                                contentDescription = "复制日志",
                                tint = Color(0xFF94A3B8),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        IconButton(
                            onClick = { viewModel.clearLogs() },
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                Icons.Default.DeleteSweep,
                                contentDescription = "清空日志",
                                tint = Color(0xFF94A3B8),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }

                HorizontalDivider(color = Color(0xFF1E293B))

                if (filteredLogs.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "暂无日志",
                            color = Color(0xFF64748B),
                            fontSize = 13.sp,
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(filteredLogs, key = { it.id }) { entry ->
                            LogRow(entry)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LogRow(entry: LogEntry) {
    val timeText = remember(entry.timestampMs) {
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(entry.timestampMs))
    }
    val msgColor = when (entry.level) {
        LogLevel.INFO -> Color(0xFFCBD5E1)
        LogLevel.SUCCESS -> Color(0xFF34D399)
        LogLevel.WARN -> Color(0xFFFBBF24)
        LogLevel.ERROR -> Color(0xFFF87171)
    }
    val tagColor = when (entry.category) {
        LogCategory.CFST -> Color(0xFF38BDF8)
        LogCategory.SEED -> Color(0xFFA78BFA)
        LogCategory.SUB -> Color(0xFF2DD4BF)
        LogCategory.CLASH -> Color(0xFFFB923C)
        LogCategory.NETWORK -> Color(0xFF60A5FA)
        LogCategory.SYSTEM -> Color(0xFF94A3B8)
    }

    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "$timeText ",
            color = Color(0xFF64748B),
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
        )
        Text(
            text = "[${entry.category.tag}] ",
            color = tagColor,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = entry.message,
            color = msgColor,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            lineHeight = 16.sp,
            modifier = Modifier.weight(1f),
        )
    }
}

fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(context, "已复制$label", Toast.LENGTH_SHORT).show()
}

private fun formatShortTime(tsMs: Long): String {
    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(tsMs))
}

@Composable
private fun ProfileSwitchTile(
    profile: NetworkProfile,
    savedIp: String,
    selected: Boolean,
    isCurrentNetwork: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = MaterialTheme.colorScheme.primary
    val bg = if (selected) accent.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
    val borderColor = if (selected) accent else Color.Transparent

    Row(
        modifier = modifier
            .heightIn(min = 50.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .border(1.dp, borderColor, RoundedCornerShape(10.dp))
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (profile == NetworkProfile.WIFI) Icons.Default.Wifi else Icons.Default.SignalCellularAlt,
            contentDescription = profile.label,
            modifier = Modifier.size(16.dp),
            tint = if (selected) accent else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(5.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = profile.label,
                    fontSize = 12.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    color = if (selected) accent else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
                if (isCurrentNetwork) {
                    Spacer(Modifier.width(4.dp))
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF10B981))
                    )
                }
            }
            Text(
                text = savedIp.ifEmpty { "未测速" },
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
