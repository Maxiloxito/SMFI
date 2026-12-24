package cl.smfi.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val AccessNavy = Color(0xFF0B2F50)

@Composable
internal fun BrandStripe() {
    Row(Modifier.width(60.dp).height(3.dp)) {
        Box(Modifier.weight(1f).fillMaxHeight().background(Chart))
        Box(Modifier.weight(1f).fillMaxHeight().background(Signal))
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
fun SmfiBrandHeader(online: Boolean) {
    Column(Modifier.fillMaxWidth().background(Sheet).padding(horizontal = 16.dp, vertical = 8.dp)) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("SMFI", color = AccessNavy, fontFamily = Condensed, fontSize = 30.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold)
            Row(Modifier.heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically) {
                ToneChip(if (online) "Con conexión" else "Sin conexión", if (online) SmfiStatus.success else SmfiStatus.warning,
                    if (online) Icons.Rounded.Wifi else Icons.Rounded.WifiOff)
            }
        }
        Spacer(Modifier.height(4.dp))
        BrandStripe()
    }
}
