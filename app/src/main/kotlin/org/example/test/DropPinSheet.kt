package org.example.test

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val MaterialRed = Color(0xFFE53935)   // same red as the dropped 3D pin on the map
private val Teal = Color(0xFF00897B)          // Material Teal 600
private val TealTint = Color(0xFFE0F2F1)      // Teal 50: the toned-down "Pin only" pill
private val TealDeep = Color(0xFF00695C)      // Teal 800

private val IconLocationOn = fpIcon(
    "location_on",
    "M12,2C8.13,2 5,5.13 5,9c0,5.25 7,13 7,13s7,-7.75 7,-13c0,-3.87 -3.13,-7 -7,-7zM12,11.5c-1.38,0 -2.5,-1.12 -2.5,-2.5s1.12,-2.5 2.5,-2.5 2.5,1.12 2.5,2.5 -1.12,2.5 -2.5,2.5z",
)

/**
 * Bottom sheet shown right after the map-pin button drops a pin at the map centre.
 * The pin is already saved when this opens (pins auto-save), so the X, "Pin only" and "Create building footprints"
 * all keep it; they only differ in what happens next.
 */
@Composable
fun DropPinSheet(
    onClose: () -> Unit,
    onFootprints: () -> Unit,
    onPinOnly: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = Color(0xFFF8FAFD),
        tonalElevation = 2.dp,
        shadowElevation = 8.dp,
    ) {
        Column(
            Modifier.padding(horizontal = 16.dp).padding(top = 10.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.align(Alignment.CenterHorizontally).size(width = 40.dp, height = 4.dp)
                .clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.outlineVariant))

            // header: red location icon, title, X at the far right
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(IconLocationOn, contentDescription = null, tint = MaterialRed, modifier = Modifier.size(28.dp))
                Spacer(Modifier.width(8.dp))
                Text("Dropped pin", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1)
                IconButton(onClose) { Icon(Icons.Default.Close, contentDescription = "Close (pin is saved)") }
            }

            // two compact pills, side by side, equal width
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onFootprints,
                    Modifier.weight(1f).height(40.dp),
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = Teal, contentColor = Color.White),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                ) {
                    Icon(FpIconBuilding, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Create building footprints", fontSize = 12.sp, lineHeight = 14.sp, maxLines = 2)
                }
                Button(
                    onPinOnly,
                    Modifier.weight(1f).height(40.dp),
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = TealTint, contentColor = TealDeep),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                ) {
                    Icon(IconLocationOn, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Pin only", fontSize = 12.sp, lineHeight = 14.sp, maxLines = 1)
                }
            }
        }
    }
}
