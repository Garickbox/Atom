package com.garickbox.atom

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

data class MainActions(
    val onFabClick: () -> Unit,
    val onAcceptClick: () -> Unit,
    val onPeerSend: (Peer) -> Unit,
    val onPeerShowQr: (Peer) -> Unit,
    val onPeerHistory: (Peer) -> Unit,
    val onPeerForget: (Peer) -> Unit,
    val onTransferAction: (String) -> Unit,
    val onMenuAction: (String) -> Unit,
    val onAcceptTvClick: () -> Unit,
    val onTvSettingsClick: () -> Unit,
    val onInstallUpdate: (String) -> Unit = {},
    val onShowQrTvClick: () -> Unit = {},
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(isTv: Boolean, actions: MainActions) {
    val peers by AtomController.peers.collectAsState()
    val transfer by AtomController.transferState.collectAsState()
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var receiveActive by remember { mutableStateOf(WidgetReceiveService.isActive) }
    var tvRemainSec by remember {
        mutableLongStateOf(
            if (WidgetReceiveService.isActive) {
                ((WidgetReceiveService.activeUntil - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
            } else 0L
        )
    }

    LaunchedEffect(Unit) {
        while (true) {
            delay(15_000L)
            nowMs = System.currentTimeMillis()
        }
    }

    LaunchedEffect(isTv) {
        if (!isTv) return@LaunchedEffect
        while (true) {
            val active = WidgetReceiveService.isActive
            receiveActive = active
            tvRemainSec = if (active) {
                ((WidgetReceiveService.activeUntil - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
            } else 0L
            delay(1_000L)
        }
    }

    val live = remember(peers, nowMs) {
        peers.filter { nowMs - it.lastSeenMs < 5 * 60_000L && it.name.isNotBlank() }
            .sortedByDescending { it.lastSeenMs }
    }

    // B208.2: auto-dismiss Success через 3.5с (6с на TV для кнопки История) -> Idle
    LaunchedEffect(transfer, isTv) {
        if (transfer is TransferState.Success) {
            delay(if (isTv) 6000L else 3500L)
            if (AtomController.transferState.value is TransferState.Success) {
                AtomController.transferState.value = TransferState.Idle
            }
        }
    }

    var showEasterEgg by remember { mutableStateOf(false) }
    var peerSheetFor by remember { mutableStateOf<Peer?>(null) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { MainTopBar(isTv = isTv, actions = actions) },
        floatingActionButton = {
            if (!isTv) {
                TransferFab(
                    onClick = actions.onFabClick,
                    onLongClick = { showEasterEgg = true }
                )
            }
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item { Spacer(Modifier.height(4.dp)) }

            if (transfer !is TransferState.Idle) {
                item { TransferCard(transfer, actions, isTv = isTv) }
            }

            if (isTv) {
                item {
                    TvAcceptPanel(
                        deviceName = AtomController.myName.ifBlank { "TV" },
                        receiveActive = receiveActive,
                        remainSec = tvRemainSec,
                        onAcceptClick = {
                            actions.onAcceptTvClick()
                            receiveActive = !receiveActive
                            tvRemainSec = if (receiveActive) WidgetReceiveService.DURATION_MS / 1000L else 0L
                        },
                        onShowQrClick = actions.onShowQrTvClick,
                        onSendClick = actions.onFabClick,
                        onSettingsClick = actions.onTvSettingsClick
                    )
                }
            } else if (transfer is TransferState.Idle || transfer is TransferState.Success) {
                item {
                    HeroBlock(
                        deviceName = AtomController.myName.ifBlank { "Это устройство" },
                        onAcceptClick = actions.onAcceptClick,
                        onSendClick = actions.onFabClick
                    )
                }
            }

            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "📡 Устройства рядом",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    if (live.isNotEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Text(
                                "${live.size}",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
            }

            if (live.isEmpty()) {
                item { EmptyPeersCard() }
            } else {
                items(live, key = { it.id.ifBlank { it.ip } }) { peer ->
                    PeerCard(peer = peer, nowMs = nowMs, isTv = isTv) { peerSheetFor = peer }
                }
            }

            item { Spacer(Modifier.height(84.dp)) }
        }
    }

    peerSheetFor?.let { peer ->
        PeerActionSheet(
            peer = peer,
            onDismiss = { peerSheetFor = null },
            onSend = { peerSheetFor = null; actions.onPeerSend(peer) },
            onShowQr = { peerSheetFor = null; actions.onPeerShowQr(peer) },
            onHistory = { peerSheetFor = null; actions.onPeerHistory(peer) },
            onForget = { peerSheetFor = null; actions.onPeerForget(peer) }
        )
    }

    if (showEasterEgg) {
        EasterEggOverlay(onDismiss = { showEasterEgg = false })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainTopBar(isTv: Boolean, actions: MainActions) {
    var menuOpen by remember { mutableStateOf(false) }
    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.background
        ),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("⚛️", fontSize = 22.sp)
                Spacer(Modifier.width(8.dp))
                Text("Атом", fontWeight = FontWeight.Bold)
            }
        },
        actions = {
            if (!isTv) {
                IconButton(onClick = { actions.onMenuAction("update") }) {
                    Text("🔄", fontSize = 20.sp)
                }
            }
            Box {
                IconButton(
                    onClick = { menuOpen = true },
                    modifier = Modifier.tvFocusable(isTv, CircleShape)
                ) { Text("⋮", fontSize = 22.sp) }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    if (isTv) {
                        DropdownMenuItem(
                            text = { Text("🔄 Проверить обновления") },
                            onClick = { menuOpen = false; actions.onMenuAction("update") }
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("📜 История") },
                        onClick = { menuOpen = false; actions.onMenuAction("history") }
                    )
                    DropdownMenuItem(
                        text = { Text("⚙️ Настройки") },
                        onClick = { menuOpen = false; actions.onMenuAction("settings") }
                    )
                    DropdownMenuItem(
                        text = { Text("ℹ️ О программе") },
                        onClick = { menuOpen = false; actions.onMenuAction("about") }
                    )
                }
            }
        }
    )
}

@Composable
private fun HeroBlock(
    deviceName: String,
    onAcceptClick: () -> Unit,
    onSendClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp,
        shadowElevation = 2.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.linearGradient(
                        colors = listOf(
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                            MaterialTheme.colorScheme.tertiary.copy(alpha = 0.06f),
                            Color.Transparent
                        )
                    )
                )
                .padding(20.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.85f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF10B981))
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "$deviceName · P2P готов",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
                Text("⚛️", fontSize = 54.sp)
                Spacer(Modifier.height(6.dp))
                Text(
                    "Прямая передача без облака",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "Wi-Fi Direct 5 GHz · QR · NFC · проверка SHA-256",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(18.dp))
                Button(
                    onClick = onAcceptClick,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                    shape = RoundedCornerShape(16.dp),
                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 2.dp)
                ) {
                    Text(
                        "📥  Принять (QR + NFC)",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Spacer(Modifier.height(10.dp))
                FilledTonalButton(
                    onClick = onSendClick,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text(
                        "📤  Выбрать файлы и отправить",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }
}

@Composable
private fun TvAcceptPanel(
    deviceName: String,
    receiveActive: Boolean,
    remainSec: Long,
    onAcceptClick: () -> Unit,
    onShowQrClick: () -> Unit,
    onSendClick: () -> Unit,
    onSettingsClick: () -> Unit,
) {
    val primaryFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        try { primaryFocus.requestFocus() } catch (_: Exception) {}
    }
    val timerLabel = if (receiveActive && remainSec > 0) {
        " (${remainSec / 60}:%02d)".format(remainSec % 60)
    } else ""

    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = if (receiveActive) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.secondaryContainer
            ) {
                Text(
                    if (receiveActive) "📺 $deviceName · приём активен$timerLabel"
                    else "📺 $deviceName · P2P готов",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (receiveActive) MaterialTheme.colorScheme.onPrimaryContainer
                    else MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                )
            }
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = onAcceptClick,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(60.dp)
                    .focusRequester(primaryFocus)
                    .tvFocusable(true, RoundedCornerShape(16.dp)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Text(
                    if (receiveActive) "⏹  Остановить приём$timerLabel" else "📥  Принять 10 мин",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Spacer(Modifier.height(12.dp))
            FilledTonalButton(
                onClick = onShowQrClick,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .tvFocusable(true, RoundedCornerShape(16.dp)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Text("📱  Показать QR для телефона", fontSize = 17.sp, fontWeight = FontWeight.Medium)
            }
            Spacer(Modifier.height(12.dp))
            FilledTonalButton(
                onClick = onSendClick,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .tvFocusable(true, RoundedCornerShape(16.dp)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Text("📂  Отправить файлы", fontSize = 17.sp, fontWeight = FontWeight.Medium)
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                onClick = onSettingsClick,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .tvFocusable(true, RoundedCornerShape(16.dp)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Text("⚙️  Настройки", fontSize = 16.sp)
            }
        }
    }
}

@Composable
private fun EmptyPeersCard() {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.2.dp)
            Spacer(Modifier.width(12.dp))
            Column {
                Text("Ищу устройства рядом…", fontWeight = FontWeight.Medium, fontSize = 14.sp)
                Text(
                    "Или нажмите «Принять» для QR / NFC подключения",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun PeerCard(peer: Peer, nowMs: Long, isTv: Boolean = false, onClick: () -> Unit) {
    val isLive = nowMs - peer.lastSeenMs < 30_000L
    val ago = AtomFormat.ago(peer.lastSeenMs, nowMs)
    val bandLabel = if (peer.mac.isNotBlank()) "P2P" else "LAN"
    val initial = peer.name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "A"

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .tvFocusable(isTv, RoundedCornerShape(18.dp))
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    initial,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    peer.name,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        Text(
                            bandLabel,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        ago,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            PulsingDot(active = isLive)
        }
    }
}

@Composable
private fun PulsingDot(active: Boolean) {
    if (!active) {
        Box(
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        )
        return
    }
    val transition = rememberInfiniteTransition(label = "pulse")
    val alpha by transition.animateFloat(
        initialValue = 0.55f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Reverse),
        label = "alpha"
    )
    Box(
        Modifier
            .size(11.dp)
            .clip(CircleShape)
            .background(Color(0xFF10B981).copy(alpha = alpha))
    )
}

@Composable
private fun TransferCard(state: TransferState, actions: MainActions, isTv: Boolean = false) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
    ) {
        Box(
            Modifier.background(
                Brush.verticalGradient(
                    colors = listOf(
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.08f),
                        Color.Transparent
                    )
                )
            )
        ) {
            Column(Modifier.padding(16.dp)) {
                when (state) {
                    is TransferState.Running -> RunningBlock(state, actions, isTv = isTv)
                    is TransferState.Paused -> PausedBlock(state, actions, isTv = isTv)
                    is TransferState.Success -> SuccessBlock(state, actions, isTv = isTv)
                    is TransferState.Failed -> FailedBlock(state, actions, isTv = isTv)
                    is TransferState.UpdatePending -> UpdateBlock(state, actions, isTv = isTv)
                    else -> {}
                }
            }
        }
    }
}

@Composable
private fun RunningBlock(s: TransferState.Running, actions: MainActions, isTv: Boolean = false) {
    val pct = if (s.bytesTotal > 0L) (s.bytesSent * 100L / s.bytesTotal).toInt().coerceIn(0, 100) else 0
    val animPct by animateFloatAsState(targetValue = pct.toFloat(), animationSpec = tween(350), label = "pct")
    val targetSpeedColor = when {
        s.bytesPerSecond >= 15L * 1024 * 1024 -> Color(0xFF10B981)
        s.bytesPerSecond >= 5L * 1024 * 1024 -> MaterialTheme.colorScheme.primary
        s.bytesPerSecond > 0 -> Color(0xFFF59E0B)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val speedColor by animateColorAsState(targetSpeedColor, animationSpec = tween(350), label = "speedColor")
    val eta = remember(s.bytesPerSecond, s.bytesSent, s.bytesTotal) {
        AtomFormat.eta(s.bytesSent, s.bytesTotal, s.bytesPerSecond)
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
            PulseEmoji(if (s.isReceiver) "📥" else "📤")
            Spacer(Modifier.width(6.dp))
            Text(
                "${if (s.isReceiver) "←" else "→"} ${s.peerName}",
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (!s.isReceiver) {
            IconButton(
                onClick = { actions.onTransferAction(TransferNotification.ACTION_PAUSE) },
                modifier = Modifier.tvFocusable(isTv, CircleShape)
            ) {
                Text("⏸")
            }
            if (s.fileCount > 1) {
                IconButton(
                    onClick = { actions.onTransferAction(TransferNotification.ACTION_SKIP) },
                    modifier = Modifier.tvFocusable(isTv, CircleShape)
                ) {
                    Text("⏭")
                }
            }
        }
        IconButton(
            onClick = { actions.onTransferAction(TransferNotification.ACTION_CANCEL) },
            modifier = Modifier.tvFocusable(isTv, CircleShape)
        ) {
            Text("✕")
        }
    }
    Spacer(Modifier.height(6.dp))
    val fileLabel = if (s.fileCount > 1) "📦 Файл ${s.fileIndex} из ${s.fileCount} · ${s.fileName}" else "📦 ${s.fileName}"
    Text(
        fileLabel,
        fontSize = 13.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
    Spacer(Modifier.height(12.dp))
    ShimmerBar(progress = animPct / 100f, active = true)
    Spacer(Modifier.height(8.dp))
    Row {
        Text(
            "${AtomFormat.bytes(s.bytesSent)} / ${AtomFormat.bytes(s.bytesTotal)}",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Text("$pct%", fontSize = 13.sp, fontWeight = FontWeight.Bold)
    }
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("⚡ ${AtomFormat.speed(s.bytesPerSecond)}", fontSize = 13.sp, color = speedColor, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.width(12.dp))
        val hz = AtomController.currentP2pFrequencyHz
        when {
            hz >= 5000 -> Text("📶 5 GHz", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            hz >= 2400 -> Text("📶 2.4 GHz", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.weight(1f))
        Text("⏱ $eta", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ShimmerBar(progress: Float, active: Boolean = true) {
    val transition = rememberInfiniteTransition(label = "shimmer")
    val shift by transition.animateFloat(
        initialValue = -1f,
        targetValue = 2f,
        animationSpec = infiniteRepeatable(tween(1600, easing = LinearEasing), RepeatMode.Restart),
        label = "shift"
    )
    val p = progress.coerceIn(0f, 1f)
    val glowColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)
    val trackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
    Box(
        Modifier
            .fillMaxWidth()
            .height(10.dp)
            .clip(RoundedCornerShape(5.dp))
            .background(trackColor)
            .drawBehind {
                drawRoundRect(
                    color = glowColor,
                    size = size.copy(width = size.width * p),
                    cornerRadius = CornerRadius(5.dp.toPx()),
                    style = Stroke(width = 2.dp.toPx())
                )
            }
    ) {
        Box(
            Modifier
                .fillMaxHeight()
                .fillMaxWidth(p)
                .clip(RoundedCornerShape(5.dp))
                .background(
                    Brush.horizontalGradient(
                        0f to MaterialTheme.colorScheme.primary,
                        0.5f to MaterialTheme.colorScheme.tertiary,
                        1f to MaterialTheme.colorScheme.primary,
                        startX = shift * 500f,
                        endX = shift * 500f + 500f
                    )
                )
        )
        if (active && p < 1f) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.linearGradient(
                            0f to Color.Transparent,
                            0.45f to Color.White.copy(alpha = 0.25f),
                            0.55f to Color.White.copy(alpha = 0.25f),
                            1f to Color.Transparent,
                            start = Offset(shift * 600f, 0f),
                            end = Offset(shift * 600f + 300f, 0f)
                        )
                    )
            )
        }
    }
}

@Composable
private fun PulseEmoji(emoji: String) {
    val transition = rememberInfiniteTransition(label = "pulseEmoji")
    val scaleV by transition.animateFloat(
        initialValue = 0.9f,
        targetValue = 1.1f,
        animationSpec = infiniteRepeatable(tween(800, easing = LinearEasing), RepeatMode.Reverse),
        label = "scale"
    )
    Text(emoji, fontSize = 18.sp, modifier = Modifier.scale(scaleV))
}

@Composable
private fun PausedBlock(s: TransferState.Paused, actions: MainActions, isTv: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("⏸ Пауза · ${s.peerName}", fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = Modifier.weight(1f))
        IconButton(
            onClick = { actions.onTransferAction(TransferNotification.ACTION_RESUME) },
            modifier = Modifier.tvFocusable(isTv, CircleShape)
        ) { Text("▶") }
        IconButton(
            onClick = { actions.onTransferAction(TransferNotification.ACTION_CANCEL) },
            modifier = Modifier.tvFocusable(isTv, CircleShape)
        ) { Text("✕") }
    }
    Spacer(Modifier.height(6.dp))
    Text("📦 Файл ${s.fileIndex} из ${s.fileCount} · ${s.fileName}", fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    Spacer(Modifier.height(6.dp))
    val pct = if (s.bytesTotal > 0L) (s.bytesSent * 100L / s.bytesTotal).toInt() else 0
    Text(
        "${AtomFormat.bytes(s.bytesSent)} / ${AtomFormat.bytes(s.bytesTotal)} · $pct%",
        fontSize = 12.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun SuccessBlock(s: TransferState.Success, actions: MainActions, isTv: Boolean = false) {
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(Unit) {
        try { haptic.performHapticFeedback(HapticFeedbackType.LongPress) } catch (_: Exception) {}
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f)) {
            Text("✅ Готово · ${s.peerName}", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Color(0xFF10B981))
            Spacer(Modifier.height(4.dp))
            Text(
                "${s.fileCount} ${AtomFormat.pluralFiles(s.fileCount)} · ${AtomFormat.bytes(s.bytesTotal)}",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (isTv) {
            OutlinedButton(
                onClick = { actions.onMenuAction("history") },
                modifier = Modifier.tvFocusable(true, RoundedCornerShape(12.dp)),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text("📜 История", fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun FailedBlock(s: TransferState.Failed, actions: MainActions, isTv: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("⚠️ Ошибка · ${s.peerName}", fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = Modifier.weight(1f))
        IconButton(
            onClick = { actions.onTransferAction(TransferNotification.ACTION_CANCEL) },
            modifier = Modifier.tvFocusable(isTv, CircleShape)
        ) { Text("✕") }
    }
    Spacer(Modifier.height(4.dp))
    Text(s.reason, fontSize = 13.sp, color = MaterialTheme.colorScheme.error)
}

@Composable
private fun UpdateBlock(s: TransferState.UpdatePending, actions: MainActions, isTv: Boolean = false) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .tvFocusable(isTv, RoundedCornerShape(12.dp))
            .clip(RoundedCornerShape(12.dp))
            .clickable { actions.onInstallUpdate(s.apkUri) },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("⬆️ Обновление Атома build-${s.versionCode}", fontWeight = FontWeight.Bold, fontSize = 15.sp)
            Spacer(Modifier.height(4.dp))
            Text(
                "От ${s.peerName} · нажмите для установки",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.primary
            )
        }
        FilledTonalButton(
            onClick = { actions.onInstallUpdate(s.apkUri) },
            modifier = Modifier.tvFocusable(isTv, RoundedCornerShape(12.dp)),
            shape = RoundedCornerShape(12.dp)
        ) {
            Text("Установить", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TransferFab(onClick: () -> Unit, onLongClick: () -> Unit) {
    val haptic = LocalHapticFeedback.current
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primary,
        shadowElevation = 6.dp
    ) {
        Box(
            Modifier
                .size(58.dp)
                .clip(CircleShape)
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onLongClick()
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            Text("📂", fontSize = 24.sp)
        }
    }
}

@Composable
private fun EasterEggOverlay(onDismiss: () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.78f))
            .clickable(onClick = onDismiss),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("⚛️", fontSize = 112.sp)
            Spacer(Modifier.height(16.dp))
            Text("Atom ${BuildConfig.VERSION_NAME}", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text("build-${BuildConfig.VERSION_CODE}", color = Color.White.copy(alpha = 0.75f), fontSize = 14.sp)
            Spacer(Modifier.height(8.dp))
            Text("P2P без интернета и облаков", color = Color.White.copy(alpha = 0.6f), fontSize = 12.sp)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PeerActionSheet(
    peer: Peer,
    onDismiss: () -> Unit,
    onSend: () -> Unit,
    onShowQr: () -> Unit,
    onHistory: () -> Unit,
    onForget: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val initial = peer.name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "A"
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Text(initial, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimaryContainer)
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(peer.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(
                        peer.ip.ifBlank { peer.mac },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            ActionRow("📤", "Отправить файлы", onSend)
            ActionRow("📥", "Показать QR для приёма", onShowQr)
            ActionRow("📜", "История с этим устройством", onHistory)
            ActionRow("🗑", "Забыть устройство", onForget)
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun ActionRow(emoji: String, label: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(emoji, fontSize = 22.sp)
        Spacer(Modifier.width(12.dp))
        Text(label, fontSize = 15.sp, fontWeight = FontWeight.Medium)
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
}
