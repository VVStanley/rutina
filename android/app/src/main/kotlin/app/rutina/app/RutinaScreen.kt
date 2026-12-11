package app.rutina.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.rutina.BuildConfig

private val LightColors =
    lightColorScheme(
        primary = Color(0xFF154F3B),
        primaryContainer = Color(0xFFDCEEE2),
        onPrimaryContainer = Color(0xFF154F3B),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        onSurfaceVariant = Color(0xFF4A5B50),
        outlineVariant = Color(0xFFDAE3D9),
        surface = Color(0xFFF6F8F3),
        onSurface = Color(0xFF202D24),
        error = Color(0xFF8F3524),
    )

private val DarkColors =
    darkColorScheme(
        primary = Color(0xFFB6EDCE),
        onPrimary = Color(0xFF13291E),
        primaryContainer = Color(0xFF2B4838),
        onPrimaryContainer = Color(0xFFB6EDCE),
        surfaceContainerLowest = Color(0xFF222A24),
        onSurfaceVariant = Color(0xFFB7C6BB),
        outlineVariant = Color(0xFF3D4A40),
        surface = Color(0xFF171D19),
        onSurface = Color(0xFFECF4ED),
        error = Color(0xFFFFBEAA),
    )

@Composable
internal fun RutinaScreen(
    bottom: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.safeDrawingPadding().imePadding()) {
                Box(modifier = Modifier.weight(1f)) {
                    content()
                }
                bottom()
                TestVersionLabel()
            }
        }
    }
}

@Composable
internal fun TestVersionLabel() {
    if (BuildConfig.SHOW_TEST_VERSION) {
        Text(
            text = BuildConfig.VERSION_NAME,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            textAlign = TextAlign.End,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}
