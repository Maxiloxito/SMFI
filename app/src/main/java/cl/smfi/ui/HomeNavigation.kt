package cl.smfi.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Assignment
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun HomeNavigation(
    selected: Screen,
    onCatalogs: () -> Unit,
    onInbox: () -> Unit,
    onHome: () -> Unit,
    onExport: () -> Unit,
    onSettings: () -> Unit,
) {
    val destinations = listOf(
        NavigationDestination(Screen.Catalogs, "Catálogos", Icons.AutoMirrored.Outlined.MenuBook, onCatalogs),
        NavigationDestination(Screen.Inspections, "Bandeja", Icons.Outlined.Inbox, onInbox),
        NavigationDestination(Screen.Home, "Inicio", Icons.Outlined.Home, onHome),
        NavigationDestination(Screen.Export, "Exportar", Icons.Outlined.Download, onExport),
        NavigationDestination(Screen.Settings, "Configuraciones", Icons.Outlined.Settings, onSettings),
    )
    val (catalogs, inbox, home, export, settings) = destinations
    Column(Modifier.fillMaxWidth().background(Ink).navigationBarsPadding()) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 5.dp)) {
            val density = LocalDensity.current
            val spread = maxWidth >= 344.dp * density.fontScale
            val labelStyle = MaterialTheme.typography.labelSmall.copy(
                fontFamily = Condensed, fontSize = 14.sp, lineHeight = 16.sp, letterSpacing = 0.sp,
            )
            val settingsWidth = maxWidth * (if (spread) 1.3f / 5.6f else 1.4f / 3.8f)
            val labelWidth = rememberTextMeasurer().measure(
                settings.label, style = labelStyle.copy(fontWeight = FontWeight.Bold), maxLines = 1,
            ).size.width
            val settingsLabel = if (with(density) { settingsWidth.roundToPx() } >= labelWidth + 2)
                settings.label else "Ajustes"
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup()) {
                if (spread) {
                    destinations.forEachIndexed { index, destination ->
                        val weight = if (index == 0 || index == destinations.lastIndex) 1.3f else 1f
                        NavigationTab(destination, selected, labelStyle, Modifier.weight(weight).fillMaxHeight(),
                            if (destination.screen == Screen.Settings) settingsLabel else destination.label)
                    }
                } else {
                    Column(Modifier.weight(1.4f)) {
                        NavigationTab(catalogs, selected, labelStyle, Modifier.fillMaxWidth())
                        NavigationTab(inbox, selected, labelStyle, Modifier.fillMaxWidth())
                    }
                    Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                        NavigationTab(home, selected, labelStyle, Modifier.fillMaxWidth())
                    }
                    Column(Modifier.weight(1.4f)) {
                        NavigationTab(export, selected, labelStyle, Modifier.fillMaxWidth())
                        NavigationTab(settings, selected, labelStyle, Modifier.fillMaxWidth(), settingsLabel)
                    }
                }
            }
        }
    }
}

@Composable
fun FieldNavigation(selected: Screen, onHome: () -> Unit, onRecords: () -> Unit, onMore: () -> Unit) {
    val labelStyle = MaterialTheme.typography.labelSmall.copy(fontFamily = Condensed, fontSize = 14.sp, lineHeight = 16.sp, letterSpacing = 0.sp)
    Row(
        Modifier.fillMaxWidth().background(Ink).navigationBarsPadding().padding(horizontal = 4.dp, vertical = 5.dp)
            .height(IntrinsicSize.Min).selectableGroup(),
    ) {
        listOf(
            NavigationDestination(Screen.Home, "Inicio", Icons.Outlined.Home, onHome),
            NavigationDestination(Screen.Inspections, "Mis registros", Icons.AutoMirrored.Outlined.Assignment, onRecords),
            NavigationDestination(Screen.More, "Más", Icons.Outlined.MoreHoriz, onMore),
        ).forEach { NavigationTab(it, selected, labelStyle, Modifier.weight(1f).fillMaxHeight()) }
    }
}

private data class NavigationDestination(
    val screen: Screen,
    val label: String,
    val icon: ImageVector,
    val onClick: () -> Unit,
)

@Composable
private fun NavigationTab(
    destination: NavigationDestination,
    currentScreen: Screen,
    labelStyle: TextStyle,
    modifier: Modifier,
    visibleLabel: String = destination.label,
) {
    val selected = destination.screen == currentScreen
    val colors = MaterialTheme.colorScheme
    val foreground = if (selected) Ink else Color.White
    val shortened = visibleLabel != destination.label
    val readableLabel = if (shortened) Modifier.semantics { contentDescription = destination.label } else Modifier
    Column(
        modifier.heightIn(min = 56.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(if (selected) Signal else Color.Transparent)
            .selectable(selected = selected, role = Role.Tab, onClick = destination.onClick).then(readableLabel)
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
    ) {
        Icon(destination.icon, null, Modifier.size(24.dp), tint = foreground)
        Text(
            visibleLabel, modifier = if (shortened) Modifier.clearAndSetSemantics {} else Modifier,
            color = foreground, textAlign = TextAlign.Center, style = labelStyle,
            fontWeight = FontWeight.Bold,
        )
    }
}
