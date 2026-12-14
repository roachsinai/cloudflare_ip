package com.gfw.optimalsub.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.SignalCellularAlt
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gfw.optimalsub.core.CfstResultRow
import com.gfw.optimalsub.core.NetworkProfile

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RankingScreen(viewModel: MainViewModel) {
    val context = LocalContext.current
    val optState by viewModel.state.collectAsState()
    val cfg by viewModel.config.collectAsState()
    val updatingIpRanges by viewModel.updatingIpRanges.collectAsState()

    val ranked = optState.resultRows.filter { it.speedValue > 0.0 }
    val displayRows = if (ranked.isNotEmpty()) ranked else optState.resultRows.take(50)

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 档案切换行
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NetworkProfile.entries.forEach { p ->
                    val ps = optState.profileState(p)
                    FilterChip(
                        selected = optState.activeProfile == p,
                        onClick = { viewModel.selectProfile(p) },
                        leadingIcon = {
                            Icon(
                                imageVector = if (p == NetworkProfile.WIFI) Icons.Default.Wifi else Icons.Default.SignalCellularAlt,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                        label = {
                            Text(
                                text = "${p.label}（${ps.bestIp.ifEmpty { "未测" }}）",
                                fontSize = 12.sp,
                            )
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // 种子池 & IP 段维护卡片
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${optState.activeProfile.label}种子池 (${optState.seeds.size}/${cfg.seedCount}) · CF段 (${optState.ipRangeCount})",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (optState.seeds.isNotEmpty()) {
                            TextButton(onClick = { viewModel.clearSeeds() }) {
                                Icon(Icons.Default.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("清空种子", fontSize = 12.sp)
                            }
                        }
                    }

                    if (optState.seeds.isEmpty()) {
                        Text(
                            text = "种子池为空，首次全量测速完成后将自动录入历史高速 IP。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            optState.seeds.forEach { ip ->
                                AssistChip(
                                    onClick = { copyToClipboard(context, "种子 IP", ip) },
                                    label = {
                                        Text(
                                            text = ip,
                                            fontSize = 11.sp,
                                            fontFamily = FontFamily.Monospace,
                                        )
                                    },
                                )
                            }
                        }
                    }

                    OutlinedButton(
                        onClick = { viewModel.updateCloudflareIpRanges() },
                        enabled = !updatingIpRanges,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (updatingIpRanges) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text("正在更新 Cloudflare IPv4 段...")
                        } else {
                            Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("更新 Cloudflare 官方 IPv4 段列表")
                        }
                    }
                }
            }
        }

        // 排行榜标题
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (ranked.isNotEmpty()) {
                        "本轮测速排行（有下载速度 ${ranked.size} 个）"
                    } else {
                        "本轮测速排行（共 ${optState.resultRows.size} 个）"
                    },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "点击图钉可手动选用",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (displayRows.isEmpty()) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "尚无测速结果，请在首页点击「开始优选」。",
                        modifier = Modifier.padding(16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            items(displayRows, key = { "${it.rank}_${it.ip}" }) { row ->
                ResultRowCard(
                    row = row,
                    isBest = row.ip == optState.bestIp,
                    onCopy = { copyToClipboard(context, "IP", row.ip) },
                    onPin = { viewModel.pinManualBestIp(row) },
                )
            }
        }

        item { Spacer(Modifier.height(12.dp)) }
    }
}

@Composable
private fun ResultRowCard(
    row: CfstResultRow,
    isBest: Boolean,
    onCopy: () -> Unit,
    onPin: () -> Unit,
) {
    val bgColor = if (isBest) {
        Color(0xFF10B981).copy(alpha = 0.14f)
    } else {
        MaterialTheme.colorScheme.surface
    }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCopy() },
        colors = CardDefaults.cardColors(containerColor = bgColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "#${row.rank}",
                modifier = Modifier.width(34.dp),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = if (isBest) Color(0xFF10B981) else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = row.ip,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                        ),
                    )
                    if (isBest) {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "当前",
                            fontSize = 10.sp,
                            color = Color(0xFF10B981),
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(Color(0xFF10B981).copy(alpha = 0.18f))
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                }
                Text(
                    text = "延迟 ${row.latencyMs}ms · 速度 ${row.speedMb}MB/s · 丢包 ${row.loss} · ${row.region.ifEmpty { "-" }}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!isBest) {
                IconButton(onClick = onPin) {
                    Icon(
                        Icons.Default.PushPin,
                        contentDescription = "设为当前优选 IP",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
    }
}
