package com.dlegion.callbridge

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val Green = Color(0xFF1DB954)
val Red = Color(0xFFE5484D)

@Composable
fun CallBridgeTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(primary = Color(0xFF3DDC97), secondary = Color(0xFF8AB4F8)),
        content = content,
    )
}

private val KEYS = listOf(
    listOf("1", "2", "3"),
    listOf("4", "5", "6"),
    listOf("7", "8", "9"),
    listOf("*", "0", "#"),
)

@Composable
fun Keypad(onKey: (String) -> Unit, onLongZero: (() -> Unit)? = null) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        for (row in KEYS) {
            Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                for (k in row) {
                    FilledTonalButton(
                        onClick = { onKey(k) },
                        shape = CircleShape,
                        modifier = Modifier.size(72.dp),
                    ) { Text(k, fontSize = 26.sp) }
                }
            }
        }
        if (onLongZero != null) {
            FilledTonalButton(onClick = onLongZero, modifier = Modifier.height(36.dp)) { Text("+") }
        }
    }
}

@Composable
fun RoundAction(label: String, color: Color, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Button(
            onClick = onClick,
            shape = CircleShape,
            colors = ButtonDefaults.buttonColors(containerColor = color, contentColor = Color.White),
            modifier = Modifier.size(76.dp),
        ) { Text(label.take(1), fontSize = 26.sp, fontWeight = FontWeight.Bold) }
        Text(label, modifier = Modifier.padding(top = 6.dp), fontSize = 13.sp)
    }
}

@Composable
fun ToggleAction(label: String, on: Boolean, onClick: () -> Unit) {
    val colors = if (on) ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black)
    else ButtonDefaults.filledTonalButtonColors()
    Button(onClick = onClick, colors = colors, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text(label) }
}
