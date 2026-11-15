package com.example.imagetranslator

import android.graphics.Rect
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect as DrawRect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

@Composable
internal fun CaptureOverlayContent(state: CaptureState, onIntent: (CaptureIntent) -> Unit) {
    MaterialTheme {
        when (state) {
            CaptureState.Ready -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton(R.string.select_region) { onIntent(CaptureIntent.SelectRegion) }
                ActionButton(R.string.language_packs) { onIntent(CaptureIntent.OpenLanguagePacks) }
                ActionButton(R.string.stop_capture) { onIntent(CaptureIntent.Stop) }
            }
            is CaptureState.LanguagePacks -> LanguagePackPanel(state, onIntent)
            is CaptureState.Selecting -> RegionSelection(onIntent)
            is CaptureState.Live -> LiveControls(state.status, onIntent)
        }
    }
}

@Composable
private fun LanguagePackPanel(
    state: CaptureState.LanguagePacks,
    onIntent: (CaptureIntent) -> Unit
) {
    Surface(shape = MaterialTheme.shapes.medium) {
        Column(Modifier.fillMaxSize().padding(12.dp)) {
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(stringResource(R.string.language_packs), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.base_languages))
                Text(stringResource(R.string.pack_download_hint))
                for ((pack, status) in state.statuses) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(stringResource(pack.label), Modifier.weight(1f))
                        when (status) {
                            PackStatus.AVAILABLE -> ActionButton(R.string.pack_download) {
                                onIntent(CaptureIntent.DownloadLanguagePack(pack))
                            }
                            PackStatus.DOWNLOADING -> Text(stringResource(R.string.pack_downloading))
                            PackStatus.INSTALLED -> Text(stringResource(R.string.pack_installed))
                            PackStatus.FAILED -> ActionButton(R.string.pack_retry) {
                                onIntent(CaptureIntent.DownloadLanguagePack(pack))
                            }
                        }
                    }
                }
            }
            Button(
                onClick = { onIntent(CaptureIntent.CloseLanguagePacks) },
                modifier = Modifier.fillMaxWidth()
            ) { Text(stringResource(android.R.string.ok)) }
        }
    }
}

@Composable
private fun RegionSelection(onIntent: (CaptureIntent) -> Unit) {
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var selection by remember { mutableStateOf<DrawRect?>(null) }
    Box(Modifier.fillMaxSize()) {
        Canvas(
            Modifier.fillMaxSize()
                .onGloballyPositioned { coordinates = it }
                .pointerInput(onIntent) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        down.consume()
                        val start = down.position
                        val completed = drag(down.id) { change ->
                            val end = Offset(
                                change.position.x.coerceIn(0f, size.width.toFloat()),
                                change.position.y.coerceIn(0f, size.height.toFloat())
                            )
                            selection = DrawRect(
                                min(start.x, end.x), min(start.y, end.y),
                                max(start.x, end.x), max(start.y, end.y)
                            )
                            change.consume()
                        }
                        val region = selection
                        selection = null
                        val minimum = 12.dp.toPx()
                        if (completed && region != null &&
                            region.width >= minimum && region.height >= minimum
                        ) {
                            val origin = coordinates?.localToScreen(Offset.Zero)
                            if (origin != null && origin.x.isFinite() && origin.y.isFinite()) {
                                onIntent(CaptureIntent.SubmitRegion(Rect(
                                    (origin.x + region.left).roundToInt(),
                                    (origin.y + region.top).roundToInt(),
                                    (origin.x + region.right).roundToInt(),
                                    (origin.y + region.bottom).roundToInt()
                                )))
                            }
                        }
                    }
                }
        ) {
            val region = selection
            val shade = Color.Black.copy(alpha = 0.4f)
            if (region == null) {
                drawRect(shade)
            } else {
                clipRect(region.left, region.top, region.right, region.bottom, ClipOp.Difference) {
                    drawRect(shade)
                }
                drawRect(Color.White, region.topLeft, region.size, style = Stroke(2.dp.toPx()))
            }
        }
        Surface(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            shape = MaterialTheme.shapes.medium
        ) {
            Row(
                Modifier.padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(stringResource(R.string.drag_hint), Modifier.weight(1f))
                ActionButton(android.R.string.cancel) { onIntent(CaptureIntent.CancelSelection) }
            }
        }
    }
}

@Composable
private fun LiveControls(status: LiveStatus, onIntent: (CaptureIntent) -> Unit) {
    Surface(shape = MaterialTheme.shapes.medium) {
        Row(
            Modifier.padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val label = when (status) {
                LiveStatus.ACTIVE -> R.string.live_translation
                LiveStatus.TRANSLATING -> R.string.live_translating
                LiveStatus.INCOMPLETE -> R.string.live_incomplete
            }
            Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
            ActionButton(R.string.reselect_region) { onIntent(CaptureIntent.SelectRegion) }
            ActionButton(R.string.stop_live_translation) { onIntent(CaptureIntent.StopLiveTranslation) }
        }
    }
}

@Composable
private fun ActionButton(label: Int, onClick: () -> Unit) {
    Button(onClick) { Text(stringResource(label)) }
}
