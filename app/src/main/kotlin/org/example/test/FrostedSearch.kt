package org.example.test

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.glass.GlassStyle
import dev.chrisbanes.haze.glass.hazeGlass

// The map is light (see MapPalette), so the glass uses a white tint with dark content.
private val GlassInk = Color(0xFF1B2A3A)
private val GlassInkSoft = GlassInk.copy(alpha = 0.60f)

/** Soft, milky glass with no outline or rim band. Shared by the bar and the results card. */
@Composable
private fun rememberGlassStyle() = remember {
    GlassStyle.regular.then {
        edgeOutline(Color.Transparent, 0.dp)
        rimHighlight(0f, 0.dp, 0f)
        tint(Color.White.copy(alpha = 0.30f))
        specularIntensity(0.30f)
        ambientResponse(0.18f)
    }
}

private fun Modifier.frostedGlass(state: HazeState, shape: androidx.compose.ui.graphics.Shape, style: GlassStyle, elevation: Dp) =
    this
        .shadow(elevation, shape, clip = false, ambientColor = GlassInk, spotColor = GlassInk)
        .clip(shape)
        .hazeGlass(input = HazeInput.Sources(state = state), style = style)

@Composable
fun FrostedSearchBar(
    hazeState: HazeState,
    query: String,
    onQueryChange: (String) -> Unit,
    searching: Boolean,
    onSearch: () -> Unit,
    onClear: () -> Unit,
    onMic: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val style = rememberGlassStyle()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(56.dp)
            .frostedGlass(hazeState, CircleShape, style, elevation = 6.dp)
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Default.Search, contentDescription = "Search", tint = GlassInk.copy(alpha = 0.85f))

        BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier.weight(1f),
            singleLine = true,
            textStyle = TextStyle(color = GlassInk, fontSize = 16.sp),
            cursorBrush = SolidColor(GlassInk),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSearch() }),
            decorationBox = { inner ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) Text("Search places…", color = GlassInkSoft, fontSize = 16.sp)
                    inner()
                }
            },
        )

        when {
            searching -> CircularProgressIndicator(
                modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = GlassInk,
            )
            query.isNotEmpty() -> Icon(
                Icons.Default.Close, contentDescription = "Clear",
                tint = GlassInk.copy(alpha = 0.85f),
                modifier = Modifier.size(22.dp).clip(CircleShape).clickable(onClick = onClear),
            )
        }

        Icon(
            MicIcon, contentDescription = "Voice search",
            tint = GlassInk.copy(alpha = 0.85f),
            modifier = Modifier.size(24.dp).clip(CircleShape).clickable(onClick = onMic),
        )
    }
}

@Composable
fun FrostedResultsCard(
    hazeState: HazeState,
    error: String?,
    hits: List<SearchHit>,
    onPick: (SearchHit) -> Unit,
    modifier: Modifier = Modifier,
) {
    val style = rememberGlassStyle()
    Column(
        modifier = modifier
            .fillMaxWidth()
            .frostedGlass(hazeState, RoundedCornerShape(28.dp), style, elevation = 6.dp)
            .padding(vertical = 8.dp),
    ) {
        error?.let { Text(it, color = GlassInk, modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) }
        hits.forEachIndexed { i, h ->
            if (i > 0) Box(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp).height(1.dp)
                    .background(GlassInk.copy(alpha = 0.10f))
            )
            Text(
                h.name, maxLines = 2, color = GlassInk, fontSize = 15.sp,
                modifier = Modifier.fillMaxWidth()
                    .clickable { onPick(h) }
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            )
        }
    }
}

// Material "mic" glyph; the project has no material-icons-extended dependency.
private val MicIcon: ImageVector = ImageVector.Builder(
    name = "Mic", defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f,
).addPath(
    pathData = addPathNodes(
        "M12,14c1.66,0 2.99,-1.34 2.99,-3L15,5c0,-1.66 -1.34,-3 -3,-3S9,3.34 9,5v6c0,1.66 1.34,3 3,3z" +
        "M17.3,11c0,3 -2.54,5.1 -5.3,5.1S6.7,14 6.7,11L5,11c0,3.41 2.72,6.23 6,6.72L11,21h2v-3.28c3.28,-0.48 6,-3.3 6,-6.72h-1.7z"
    ),
    fill = SolidColor(Color.Black),
).build()
