package cl.smfi.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cl.smfi.R

@Composable
fun LoadingScreen() {
    val sea = Color(0xFF032840)
    BoxWithConstraints(Modifier.fillMaxSize().background(sea)) {
        Box(Modifier.fillMaxWidth().fillMaxHeight(0.73f)) {
            Image(
                painter = painterResource(R.drawable.smfi_mar_carga),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 0.20f),
                        0.30f to Color.Transparent,
                        0.78f to Color.Transparent,
                        1f to sea,
                    )
                )
            )
        }
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight)
                .padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.Bottom,
        ) {
            Column {
                Spacer(Modifier.height(24.dp))
                Text(
                    "SMFI",
                    fontFamily = Condensed,
                    fontWeight = FontWeight.Bold,
                    fontSize = 74.sp,
                    lineHeight = 78.sp,
                    color = Color.White,
                )
                Spacer(Modifier.height(4.dp))
                Text("Sistema Móvil de\nFiscalización Integral", color = Color.White, fontSize = 22.sp, lineHeight = 27.sp)
                Spacer(Modifier.height(40.dp))
                Text("Cargando…", color = Color.White, fontSize = 17.sp)
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                    color = Color(0xFF69C6FF),
                    trackColor = Color(0xFF90AFBF),
                )
            }
        }
    }
}
