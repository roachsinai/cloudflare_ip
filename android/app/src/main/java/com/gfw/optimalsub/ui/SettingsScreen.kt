package com.gfw.optimalsub.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gfw.optimalsub.core.AppConfig
import com.gfw.optimalsub.core.SubUrlParser

@Composable
fun SettingsScreen(viewModel: MainViewModel) {
    val context = LocalContext.current
    val cfg by viewModel.config.collectAsState()

    var subUrl by remember(cfg) { mutableStateOf(cfg.subUrl) }
    var origIpOverride by remember(cfg) { mutableStateOf(cfg.originalIpOverride) }
    var testPortOverride by remember(cfg) { mutableStateOf(cfg.testPortOverride?.toString().orEmpty()) }
    var serverPort by remember(cfg) { mutableStateOf(cfg.serverPort.toString()) }
    var pingCount by remember(cfg) { mutableStateOf(cfg.pingCount.toString()) }
    var downloadCount by remember(cfg) { mutableStateOf(cfg.downloadCount.toString()) }
    var downloadTime by remember(cfg) { mutableStateOf(cfg.downloadTimeSec.toString()) }
    var seedCount by remember(cfg) { mutableStateOf(cfg.seedCount.toString()) }
    var seedMaxLatency by remember(cfg) { mutableStateOf(cfg.seedMaxLatencyMs.toString()) }
    var seedMinSpeed by remember(cfg) { mutableStateOf(cfg.seedMinSpeedMb.toString()) }
    var seedMaxLoss by remember(cfg) { mutableStateOf(cfg.seedMaxLossRate.toString()) }
    var maxLoss by remember(cfg) { mutableStateOf(cfg.maxLossRate.toString()) }
    var extraArgs by remember(cfg) { mutableStateOf(cfg.cfstExtraArgs) }
    var upstreamProxy by remember(cfg) { mutableStateOf(cfg.upstreamProxy) }
    var cacheSeconds by remember(cfg) { mutableStateOf(cfg.upstreamCacheSeconds.toString()) }

    val liveParsed = remember(subUrl) { SubUrlParser.parse(subUrl) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. 订阅配置
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("上游订阅配置", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)

                OutlinedTextField(
                    value = subUrl,
                    onValueChange = { subUrl = it },
                    label = { Text("真实订阅地址 (sub_url)") },
                    placeholder = { Text("https://sub.example.com:8443/sub?target=clash&url=vless...") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )

                // 实时解析预览
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "自动解析预览",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "原节点 IP: ${liveParsed.autoOrigIp ?: "未识别（需下方手动填写）"}   ·   节点端口: ${liveParsed.autoProxyPort ?: "默认 443"}",
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        )
                        Text(
                            text = "订阅域名: ${liveParsed.subHost ?: "-"}:${liveParsed.subPort}   ·   备选 SNI: ${liveParsed.origSni ?: "-"}",
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = origIpOverride,
                        onValueChange = { origIpOverride = it },
                        label = { Text("要替换的原地址（IP/域名）") },
                        placeholder = { Text("如 1.2.3.4 或原 server") },
                        singleLine = true,
                        modifier = Modifier.weight(1.3f),
                    )
                    OutlinedTextField(
                        value = serverPort,
                        onValueChange = { serverPort = it.filter(Char::isDigit) },
                        label = { Text("本地端口") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(0.7f),
                    )
                }
                Text(
                    text = "说明：/sub 会把上游订阅 YAML 里这个「原地址」全部替换成最新优选 IP；若上方已自动识别出原节点 IP，此处可留空。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = upstreamProxy,
                        onValueChange = { upstreamProxy = it },
                        label = { Text("上游代理（可选，如 http://127.0.0.1:7890）") },
                        singleLine = true,
                        modifier = Modifier.weight(1.3f),
                    )
                    OutlinedTextField(
                        value = cacheSeconds,
                        onValueChange = { cacheSeconds = it.filter(Char::isDigit) },
                        label = { Text("缓存(s)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(0.6f),
                    )
                }
            }
        }

        // 2. cfst 测速参数
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("cfst 测速参数", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            downloadCount = "5"
                            downloadTime = "5"
                            pingCount = "4"
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("手机省流量 (5×5s)", fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = {
                            downloadCount = "10"
                            downloadTime = "10"
                            pingCount = "4"
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("桌面默认 (10×10s)", fontSize = 12.sp)
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = testPortOverride,
                        onValueChange = { testPortOverride = it.filter(Char::isDigit) },
                        label = { Text("测速端口(空=自动)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = pingCount,
                        onValueChange = { pingCount = it.filter(Char::isDigit) },
                        label = { Text("延迟次数 -t") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = downloadCount,
                        onValueChange = { downloadCount = it.filter(Char::isDigit) },
                        label = { Text("下载数量 -dn") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = downloadTime,
                        onValueChange = { downloadTime = it.filter(Char::isDigit) },
                        label = { Text("单IP时长(s) -dt") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }

                OutlinedTextField(
                    value = extraArgs,
                    onValueChange = { extraArgs = it },
                    label = { Text("附加 cfst 参数（可选）") },
                    placeholder = { Text("例如：-tlr 0.2 -n 100") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // 3. 种子池门槛配置
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("两步测速 · 种子池与丢包门槛", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = seedCount,
                        onValueChange = { seedCount = it.filter(Char::isDigit) },
                        label = { Text("种子数(0=禁用)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = seedMaxLatency,
                        onValueChange = { seedMaxLatency = it.filter(Char::isDigit) },
                        label = { Text("延迟上限(ms)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = seedMinSpeed,
                        onValueChange = { seedMinSpeed = it },
                        label = { Text("速度下限(MB/s)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f),
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = seedMaxLoss,
                        onValueChange = { seedMaxLoss = it },
                        label = { Text("种子丢包上限(0=零丢包)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = maxLoss,
                        onValueChange = { maxLoss = it },
                        label = { Text("全量丢包上限(-tlr)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f),
                    )
                }
                Text(
                    text = "选优按综合有效速度 = 速度 × (1 - 丢包率)² 排序；种子轮全未达标时自动回退全量并换血种子池。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Button(
            onClick = {
                val updated = AppConfig(
                    subUrl = subUrl.trim(),
                    originalIpOverride = origIpOverride.trim(),
                    testPortOverride = testPortOverride.toIntOrNull(),
                    serverPort = serverPort.toIntOrNull() ?: 9986,
                    seedCount = seedCount.toIntOrNull() ?: 10,
                    seedMaxLatencyMs = seedMaxLatency.toIntOrNull() ?: 400,
                    seedMinSpeedMb = seedMinSpeed.toDoubleOrNull() ?: 2.0,
                    seedMaxLossRate = (seedMaxLoss.toDoubleOrNull() ?: 0.0).coerceIn(0.0, 1.0),
                    maxLossRate = (maxLoss.toDoubleOrNull() ?: 0.25).coerceIn(0.0, 1.0),
                    pingCount = pingCount.toIntOrNull() ?: 4,
                    downloadCount = downloadCount.toIntOrNull() ?: 5,
                    downloadTimeSec = downloadTime.toIntOrNull() ?: 5,
                    cfstExtraArgs = extraArgs.trim(),
                    upstreamCacheSeconds = cacheSeconds.toIntOrNull() ?: 60,
                    profileUpdateHours = cfg.profileUpdateHours,
                    upstreamProxy = upstreamProxy.trim(),
                )
                viewModel.saveConfig(updated)
                Toast.makeText(context, "配置已保存", Toast.LENGTH_SHORT).show()
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("保存配置")
        }

        Spacer(Modifier.height(16.dp))
    }
}
