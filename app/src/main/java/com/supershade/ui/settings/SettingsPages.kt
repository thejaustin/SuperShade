package com.supershade.ui.settings

import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.SwipeDown
import androidx.compose.material.icons.filled.ViewModule
import androidx.compose.material.icons.filled.Vibration
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.supershade.haptics.LocalSuperHaptics
import com.supershade.settings.HapticStrength
import com.supershade.settings.PopupStyle
import com.supershade.settings.ShadeSettings
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import com.supershade.integration.OhoBridge
import androidx.compose.runtime.produceState
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import org.koin.compose.koinInject

/** Pages of the settings hub. The home page lists the rest. */
enum class SettingsPage(
    val title: String,
    val summary: String,
    val icon: ImageVector,
) {
    HOME("Settings", "", Icons.Default.Info),
    SETUP("Setup & permissions", "Notification access, overlay, accessibility, Shizuku", Icons.Default.Security),
    GESTURES("Gestures", "Pull-down split, One Hand Operation+, system shade", Icons.Default.SwipeDown),
    APPEARANCE("Appearance", "Theme, backdrop, accent colour, borders", Icons.Default.Palette),
    TILES("Quick settings", "Tile shape, size, columns, wide cards", Icons.Default.ViewModule),
    NOTIFICATIONS("Notifications", "Density, sorting, categories, hidden apps", Icons.Default.Notifications),
    FEEDBACK("Haptics & popups", "Vibration strength, popup style and opacity", Icons.Default.Vibration),
    ABOUT("About", "Version, updates, what's new", Icons.Default.Info),
}

/**
 * Search index: setting name -> page. Kept by hand next to the pages; add a line when a
 * setting is added so search keeps finding everything.
 */
private val searchIndex: List<Pair<String, SettingsPage>> = listOf(
    "Notification access" to SettingsPage.SETUP,
    "Display over other apps (overlay)" to SettingsPage.SETUP,
    "Accessibility service" to SettingsPage.SETUP,
    "Modify system settings" to SettingsPage.SETUP,
    "Shizuku" to SettingsPage.SETUP,
    "Panel layout: together or separate" to SettingsPage.GESTURES,
    "Status bar pull split" to SettingsPage.GESTURES,
    "Panel switcher pill" to SettingsPage.GESTURES,
    "Block native system shade" to SettingsPage.GESTURES,
    "One Hand Operation+ (Good Lock)" to SettingsPage.GESTURES,
    "Shade style & OS design" to SettingsPage.APPEARANCE,
    "Theme mode, dark, AMOLED" to SettingsPage.APPEARANCE,
    "Glass & backdrop" to SettingsPage.APPEARANCE,
    "Accent colour" to SettingsPage.APPEARANCE,
    "Wallpaper Monet strength" to SettingsPage.APPEARANCE,
    "Card border" to SettingsPage.APPEARANCE,
    "Tile shape" to SettingsPage.TILES,
    "Tile size" to SettingsPage.TILES,
    "Tile columns, grid density" to SettingsPage.TILES,
    "Wide connectivity cards" to SettingsPage.TILES,
    "Device control & media" to SettingsPage.TILES,
    "Notification density" to SettingsPage.NOTIFICATIONS,
    "Classification engine" to SettingsPage.NOTIFICATIONS,
    "Category tabs" to SettingsPage.NOTIFICATIONS,
    "App routing" to SettingsPage.NOTIFICATIONS,
    "Hide sticky notifications" to SettingsPage.NOTIFICATIONS,
    "Lock screen media widget" to SettingsPage.NOTIFICATIONS,
    "Hidden categories" to SettingsPage.NOTIFICATIONS,
    "Haptic strength, vibration" to SettingsPage.FEEDBACK,
    "Popup style, pure black, glass" to SettingsPage.FEEDBACK,
    "Popup opacity" to SettingsPage.FEEDBACK,
    "Check for updates" to SettingsPage.ABOUT,
    "What's new" to SettingsPage.ABOUT,
)

@Composable
internal fun SettingsPageHeader(page: SettingsPage, onBack: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
        }
        Text(page.title, style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold))
    }
}

/** Home page: search, then one row per page. */
@Composable
internal fun SettingsHub(activeServiceCount: Int, onOpen: (SettingsPage) -> Unit) {
    val haptics = LocalSuperHaptics.current
    var query by rememberSaveable { mutableStateOf("") }

    OutlinedTextField(
        value = query,
        onValueChange = { query = it },
        placeholder = { Text("Search settings") },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { query = "" }) { Icon(Icons.Default.Close, contentDescription = "Clear") }
            }
        },
        singleLine = true,
        shape = RoundedCornerShape(28.dp),
        modifier = Modifier.fillMaxWidth(),
    )

    val q = query.trim()
    if (q.isNotEmpty()) {
        val hits = searchIndex.filter { (name, page) ->
            name.contains(q, ignoreCase = true) || page.title.contains(q, ignoreCase = true)
        }
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column {
                if (hits.isEmpty()) {
                    Text(
                        "Nothing matches \"$q\"",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(18.dp),
                    )
                }
                hits.forEachIndexed { i, (name, page) ->
                    if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f))
                    HubRow(title = name, summary = page.title, icon = page.icon) {
                        haptics?.lightTap()
                        onOpen(page)
                    }
                }
            }
        }
        return
    }

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            SettingsPage.entries.filter { it != SettingsPage.HOME }.forEachIndexed { i, page ->
                if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f))
                val summary = if (page == SettingsPage.SETUP) "$activeServiceCount of 5 ready · ${page.summary}" else page.summary
                HubRow(title = page.title, summary = summary, icon = page.icon) {
                    haptics?.lightTap()
                    onOpen(page)
                }
            }
        }
    }
}

@Composable
private fun HubRow(title: String, summary: String, icon: ImageVector, onClick: () -> Unit) {
    Surface(onClick = onClick, color = androidx.compose.ui.graphics.Color.Transparent) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 14.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                if (summary.isNotEmpty()) {
                    Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Icon(Icons.Default.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SettingsCard(title: String, subtitle: String? = null, content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column {
                Text(title, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
                if (subtitle != null) {
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            content()
        }
    }
}

/** Haptic strength, popup style and popup opacity. Reads and writes ShadeSettings directly. */
@Composable
internal fun FeedbackSettingsPage(settings: ShadeSettings = koinInject()) {
    val haptics = LocalSuperHaptics.current
    val scope = rememberCoroutineScope()
    val strength by settings.hapticStrength.collectAsState(initial = HapticStrength.NORMAL)
    val style by settings.popupStyle.collectAsState(initial = PopupStyle.MATCH_THEME)
    val opacity by settings.popupOpacity.collectAsState(initial = 0.9f)

    SettingsCard(
        title = "Haptic strength",
        subtitle = "Applies to all of SuperShade. Also follows your phone's touch vibration setting.",
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HapticStrength.entries.forEach { option ->
                FilterChip(
                    selected = strength == option,
                    onClick = {
                        scope.launch {
                            settings.setHapticStrength(option)
                            // Let the user feel the new strength right away.
                            com.supershade.haptics.SuperHaptics.strength = option.scale
                            haptics?.tileToggleOn()
                        }
                    },
                    label = { Text(option.label) },
                )
            }
        }
    }

    SettingsCard(title = "Popup style", subtitle = "How heads-up notifications look over other apps.") {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PopupStyle.entries.forEach { option ->
                val selected = style == option
                Surface(
                    onClick = {
                        haptics?.segmentTick()
                        scope.launch { settings.setPopupStyle(option) }
                    },
                    shape = RoundedCornerShape(16.dp),
                    color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(12.dp),
                    ) {
                        PopupSwatch(option)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(option.label, style = MaterialTheme.typography.titleSmall)
                            Text(option.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }

    var dragOpacity by remember(opacity) { mutableFloatStateOf(opacity) }
    SettingsCard(title = "Popup opacity", subtitle = "${(dragOpacity * 100).toInt()}%") {
        com.supershade.ui.components.StateSlider(
            value = dragOpacity,
            onValueChange = {
                val step = (it * 20).toInt()
                if (step != (dragOpacity * 20).toInt()) haptics?.sliderTick()
                dragOpacity = it
            },
            onValueChangeFinished = { scope.launch { settings.setPopupOpacity(dragOpacity) } },
            valueRange = 0.3f..1f,
        )
    }
}

@Composable
private fun PopupSwatch(style: PopupStyle) {
    val cs = MaterialTheme.colorScheme
    val (bg, border) = when (style) {
        PopupStyle.MATCH_THEME -> cs.surfaceContainerHighest to null
        PopupStyle.PURE_BLACK -> androidx.compose.ui.graphics.Color.Black to cs.outlineVariant
        PopupStyle.GLASS -> cs.surfaceContainerHighest.copy(alpha = 0.45f) to cs.outline
        PopupStyle.SOLID -> cs.surfaceContainerHigh to null
        PopupStyle.OUTLINE -> androidx.compose.ui.graphics.Color(0xFF0B0D10) to cs.primary
    }
    Box(
        modifier = Modifier
            .size(width = 44.dp, height = 28.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .then(
                if (border != null) Modifier.background(androidx.compose.ui.graphics.Color.Transparent) else Modifier
            ),
    ) {
        if (border != null) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = androidx.compose.ui.graphics.Color.Transparent,
                border = BorderStroke(1.5.dp, border),
                modifier = Modifier.size(width = 44.dp, height = 28.dp),
            ) {}
        }
    }
}

/**
 * Good Lock One Hand Operation+. A single toggle sends OHO+'s Notification panel / Quick panel
 * gestures to SuperShade; below it, each gesture on each handle can be set individually.
 * Everything goes back to OHO+'s own actions when SuperShade is turned off
 * (see [com.supershade.integration.OhoBridge]).
 */
@Composable
internal fun OneHandOperationCard() {
    val context = LocalContext.current
    val settings: ShadeSettings = koinInject()
    val oho: OhoBridge = koinInject()
    if (!remember { oho.isInstalled }) return
    val scope = rememberCoroutineScope()
    val replacePanels by settings.ohoAutoLink.collectAsState(initial = true)
    val status by oho.state.collectAsState()
    val choices by oho.choices.collectAsState()
    // Re-read after every sync so the list shows what OHO+ actually holds.
    val handles by produceState(initialValue = emptyList<OhoBridge.Handle>(), status, choices) {
        value = withContext(Dispatchers.IO) { oho.readHandles() }
    }

    SettingsCard(
        title = "One Hand Operation+",
        subtitle = "Open SuperShade from your side gestures.",
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.PanTool, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Replace panel gestures", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Gestures set to Notification panel or Quick panel open SuperShade instead. " +
                        "Turning SuperShade off puts them back.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = replacePanels, onCheckedChange = { v -> scope.launch { settings.setOhoAutoLink(v) } })
        }

        val line = when (val st = status) {
            is OhoBridge.Status.Linked -> when (st.count) {
                0 -> "No gesture opens SuperShade yet."
                1 -> "1 gesture opens SuperShade."
                else -> "${st.count} gestures open SuperShade."
            }
            OhoBridge.Status.NoPermission -> "Needs Shizuku once, to let SuperShade change One Hand Operation+ settings."
            is OhoBridge.Status.Failed -> "Couldn't update One Hand Operation+: ${st.message}"
            else -> null
        }
        if (line != null) {
            Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }

        val active = handles.filter { it.enabled }
        if (active.isNotEmpty()) {
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            Text("Per gesture", style = MaterialTheme.typography.labelLarge)
            active.forEach { handle ->
                Text(
                    handle.title,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
                handle.gestures.forEach { g -> OhoGestureRow(g) { oho.setChoice(g.slotKey, it) } }
            }
            val off = handles.count { !it.enabled }
            if (off > 0) {
                Text(
                    "$off handle${if (off == 1) " is" else "s are"} turned off in One Hand Operation+.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        TextButton(onClick = {
            val launch = context.packageManager.getLaunchIntentForPackage(OhoBridge.PACKAGE)
            if (launch != null) context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }) { Text("Open One Hand Operation+") }
    }
}

@Composable
private fun OhoGestureRow(g: OhoBridge.Gesture, onChoose: (OhoBridge.Choice) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val now = when (g.opens) {
        OhoBridge.Choice.NOTIFICATIONS -> "SuperShade notifications"
        OhoBridge.Choice.QUICK_SETTINGS -> "SuperShade quick settings"
        else -> OhoBridge.describe(g.ohoAction)
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(g.kind.label, style = MaterialTheme.typography.bodyMedium)
            Text(
                if (g.opens != null) "$now (OHO+: ${OhoBridge.describe(g.ohoAction)})" else now,
                style = MaterialTheme.typography.bodySmall,
                color = if (g.opens != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Box {
            TextButton(onClick = { menu = true }) {
                Text(
                    when (g.choice) {
                        OhoBridge.Choice.AUTO -> "Auto"
                        OhoBridge.Choice.NOTIFICATIONS -> "Notifications"
                        OhoBridge.Choice.QUICK_SETTINGS -> "Quick settings"
                        OhoBridge.Choice.KEEP -> "OHO+ action"
                    },
                )
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                listOf(
                    OhoBridge.Choice.AUTO to "Auto (follow the toggle)",
                    OhoBridge.Choice.NOTIFICATIONS to "SuperShade notifications",
                    OhoBridge.Choice.QUICK_SETTINGS to "SuperShade quick settings",
                    OhoBridge.Choice.KEEP to "Keep OHO+ action",
                ).forEach { (choice, label) ->
                    DropdownMenuItem(
                        text = { Text(label) },
                        onClick = { menu = false; onChoose(choice) },
                    )
                }
            }
        }
    }
}
