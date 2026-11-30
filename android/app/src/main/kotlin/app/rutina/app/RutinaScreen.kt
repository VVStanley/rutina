package app.rutina.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import app.rutina.BuildConfig

private val LightColors =
    lightColorScheme(
        primary = Color(0xFF154F3B),
        surface = Color(0xFFF6F8F3),
        onSurface = Color(0xFF202D24),
        error = Color(0xFF8F3524),
    )

private val DarkColors =
    darkColorScheme(
        primary = Color(0xFFB6EDCE),
        onPrimary = Color(0xFF13291E),
        surface = Color(0xFF171D19),
        onSurface = Color(0xFFECF4ED),
        error = Color(0xFFFFBEAA),
    )

@Composable
internal fun RutinaScreen(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.safeDrawingPadding().imePadding()) {
                Box(modifier = Modifier.weight(1f)) {
                    content()
                }
                if (BuildConfig.SHOW_TEST_VERSION) {
                    Text(
                        text = BuildConfig.VERSION_NAME,
                        modifier = Modifier.align(Alignment.End).padding(horizontal = 16.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
}
