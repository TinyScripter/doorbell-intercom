package de.kleinabersmart.doorbellintercom.ui.settings

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import de.kleinabersmart.doorbellintercom.R
import de.kleinabersmart.doorbellintercom.ui.theme.DoorbellTheme
import de.kleinabersmart.doorbellintercom.ui.theme.viewTextColorSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Ein Eintrag des Klingel-Protokolls: Text (Zeitpunkt, Weg, Ergebnis, siehe CallController) und
 * das gespeicherte Kamerabild, falls es zu diesem Eintrag eines gibt und die Datei existiert.
 */
@Immutable
data class RingLogItem(
    val text: String,
    val image: File? = null,
)

/** Klingel-Protokoll, neuester Eintrag zuerst (AppConfig.ringLogEntries, höchstens 20). */
@Immutable
data class RingLogUiState(
    val entries: List<RingLogItem> = emptyList(),
)

/** Abstand zwischen zwei Einträgen (vorher android:lineSpacingExtra des Textblocks). */
private val RingLogEntrySpacing = 4.dp

/** Breite des Vorschaubilds unter einem Eintrag. */
private val ThumbnailWidth = 160.dp

/** Seitenverhältnis, solange das Bild noch lädt (Reolink-Klingeln liefern 4:3). */
private const val DefaultImageAspectRatio = 4f / 3f

/** Stärkste Vergrößerung im Vollbild. */
private const val MaxZoom = 5f

/**
 * Klingel-Protokoll (vorher settings_ring_log.xml): Hinweis, die Einträge in Festbreitenschrift
 * (markierbar, Duplikate möglich), unter Einträgen mit Kamerabild ein Vorschaubild, das auf Tippen
 * im Vollbild (mit Zoom) aufgeht. Darunter "Leeren" (mit Rückfrage) und "Kopieren", beide nur mit
 * Einträgen aktiv. Ohne Einträge steht dort ring_log_empty. Kopieren und Leeren übernimmt die
 * Activity ([onCopyClick], [onClearClick]).
 */
@Composable
fun RingLogScreen(
    state: RingLogUiState,
    onCopyClick: () -> Unit,
    onClearClick: () -> Unit,
    onNavigateUp: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    // Pfad des groß angezeigten Bilds (als String, damit er eine Drehung überlebt).
    var openImagePath by rememberSaveable { mutableStateOf<String?>(null) }

    SettingsScaffold(
        title = stringResource(R.string.section_ring_log),
        onNavigateUp = onNavigateUp,
        modifier = modifier,
    ) {
        SettingsCard {
            SettingsSummary(
                text = stringResource(R.string.ring_log_hint),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
            )
            val textStyle = ringLogTextStyle()
            if (state.entries.isEmpty()) {
                Text(
                    text = stringResource(R.string.ring_log_empty),
                    color = viewTextColorSecondary(),
                    style = textStyle.style,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(SettingsTestTags.RING_LOG_TEXT)
                        .padding(textStyle.fontPadding),
                )
            } else {
                SelectionContainer {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(RingLogEntrySpacing),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        state.entries.forEachIndexed { index, item ->
                            Text(
                                text = item.text,
                                color = viewTextColorSecondary(),
                                style = textStyle.style,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag(SettingsTestTags.ringLogEntry(index))
                                    .padding(textStyle.fontPadding),
                            )
                            if (item.image != null) {
                                RingLogThumbnail(
                                    file = item.image,
                                    onClick = { openImagePath = item.image.path },
                                    modifier = Modifier
                                        .padding(bottom = RingLogEntrySpacing)
                                        .testTag(SettingsTestTags.ringLogImage(index)),
                                )
                            }
                        }
                    }
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .align(Alignment.End)
                    .padding(top = 8.dp),
            ) {
                SettingsOutlinedButton(
                    text = stringResource(R.string.btn_clear_ring_log),
                    onClick = { confirmClear = true },
                    enabled = state.entries.isNotEmpty(),
                    modifier = Modifier.testTag(SettingsTestTags.BTN_CLEAR_RING_LOG),
                )
                SettingsOutlinedButton(
                    text = stringResource(R.string.btn_copy),
                    onClick = onCopyClick,
                    enabled = state.entries.isNotEmpty(),
                    modifier = Modifier.testTag(SettingsTestTags.BTN_COPY_RING_LOG),
                )
            }
        }
    }

    if (confirmClear) {
        ClearRingLogDialog(
            onConfirm = {
                confirmClear = false
                onClearClick()
            },
            onDismiss = { confirmClear = false },
        )
    }
    // Ist der Eintrag inzwischen herausgefallen oder geleert, bleibt der Dialog zu.
    val openItem = openImagePath?.let { path -> state.entries.firstOrNull { it.image?.path == path } }
    val openFile = openItem?.image
    if (openFile != null) {
        RingLogImageDialog(text = openItem.text, file = openFile, onDismiss = { openImagePath = null })
    }
}

/** Vorschaubild eines Eintrags; das Seitenverhältnis folgt dem Bild, sobald es geladen ist. */
@Composable
private fun RingLogThumbnail(file: File, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val maxWidthPx = with(LocalDensity.current) { ThumbnailWidth.roundToPx() }
    val bitmap by rememberDecodedImage(file, maxWidthPx)
    val aspectRatio = bitmap?.let { it.width.toFloat() / it.height } ?: DefaultImageAspectRatio
    val description = stringResource(R.string.ring_log_image_description)
    Box(
        modifier = modifier
            .width(ThumbnailWidth)
            .aspectRatio(aspectRatio)
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(
                onClickLabel = stringResource(R.string.ring_log_image_open),
                role = Role.Image,
                onClick = onClick,
            ),
    ) {
        bitmap?.let {
            Image(
                bitmap = it,
                contentDescription = description,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/**
 * Kamerabild im Vollbild auf Schwarz: Pinch-Zoom (1- bis [MaxZoom]-fach) und Verschieben, unten
 * der Text des Eintrags und "Schließen". Zurück schließt ebenfalls.
 */
@Composable
private fun RingLogImageDialog(text: String, file: File, onDismiss: () -> Unit) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val bitmap by rememberDecodedImage(file, maxWidthPx = Int.MAX_VALUE)
        var scale by remember { mutableFloatStateOf(1f) }
        var offset by remember { mutableStateOf(Offset.Zero) }
        var size by remember { mutableStateOf(IntSize.Zero) }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .testTag(SettingsTestTags.RING_LOG_IMAGE_DIALOG),
        ) {
            bitmap?.let {
                Image(
                    bitmap = it,
                    contentDescription = stringResource(R.string.ring_log_image_description),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .onSizeChanged { size = it }
                        .pointerInput(Unit) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                scale = (scale * zoom).coerceIn(1f, MaxZoom)
                                // Nicht weiter verschieben, als das vergrößerte Bild übersteht.
                                val maxX = size.width * (scale - 1f) / 2f
                                val maxY = size.height * (scale - 1f) / 2f
                                offset = Offset(
                                    (offset.x + pan.x).coerceIn(-maxX, maxX),
                                    (offset.y + pan.y).coerceIn(-maxY, maxY),
                                )
                            }
                        }
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        },
                )
            }
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.6f))
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(
                    text = text,
                    color = Color.White,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                )
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .align(Alignment.End)
                        .testTag(SettingsTestTags.BTN_RING_LOG_IMAGE_CLOSE),
                ) {
                    Text(text = stringResource(R.string.btn_close), color = Color.White)
                }
            }
        }
    }
}

/** Rückfrage vor dem Leeren; löscht auch alle gespeicherten Kamerabilder. */
@Composable
private fun ClearRingLogDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.title_clear_ring_log)) },
        text = { Text(text = stringResource(R.string.message_clear_ring_log)) },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.testTag(SettingsTestTags.BTN_CLEAR_RING_LOG_CONFIRM)) {
                Text(text = stringResource(R.string.btn_clear_ring_log))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag(SettingsTestTags.BTN_CLEAR_RING_LOG_CANCEL)) {
                Text(text = stringResource(R.string.btn_cancel))
            }
        },
        modifier = Modifier.testTag(SettingsTestTags.CLEAR_RING_LOG_DIALOG),
    )
}

/** Lädt [file] im Hintergrund, verkleinert auf höchstens etwa [maxWidthPx]; null solange es lädt oder fehlt. */
@Composable
private fun rememberDecodedImage(file: File, maxWidthPx: Int): State<ImageBitmap?> =
    produceState<ImageBitmap?>(initialValue = null, file, maxWidthPx) {
        value = withContext(Dispatchers.IO) { decodeScaled(file, maxWidthPx)?.asImageBitmap() }
    }

private fun decodeScaled(file: File, maxWidthPx: Int): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    if (bounds.outWidth <= 0) return null
    var sampleSize = 1
    while (bounds.outWidth / (sampleSize * 2) >= maxWidthPx) sampleSize *= 2
    BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sampleSize })
}.getOrNull()

/**
 * Festbreitenschrift 13sp wie die frühere TextView, mit deren Font-Padding als Innenabstand (siehe
 * [textViewTextStyle]). Der Abstand zwischen den Einträgen kommt von [RingLogEntrySpacing].
 */
@Composable
private fun ringLogTextStyle(): TextViewTextStyle = textViewTextStyle(
    fontSize = 13.sp,
    fontFamily = FontFamily.Monospace,
)

/** In der Vorschau gibt es keine Bilddatei; das Vorschaubild zeigt dann nur seine Fläche. */
private val PreviewEntries = listOf(
    RingLogItem("16.11. 18:42:15.104  Klingelbildschirm  angenommen"),
    RingLogItem("16.11. 18:42:07.512  Push  Anruf angezeigt", image = File("preview.jpg")),
    RingLogItem("16.11. 12:03:51.020  MQTT  nur leise Benachrichtigung (Kamera nicht erreichbar)"),
    RingLogItem("15.11. 09:30:42.733  Push  verpasst"),
    RingLogItem("15.11. 09:30:12.733  Push  Anruf angezeigt", image = File("preview2.jpg")),
)

@Preview(showBackground = true, widthDp = 411, heightDp = 923)
@Composable
private fun RingLogScreenPreview() {
    DoorbellTheme {
        RingLogScreen(
            state = RingLogUiState(PreviewEntries),
            onCopyClick = {},
            onClearClick = {},
            onNavigateUp = {},
        )
    }
}

@Preview(showBackground = true, widthDp = 411, heightDp = 923)
@Composable
private fun RingLogScreenEmptyPreview() {
    DoorbellTheme {
        RingLogScreen(state = RingLogUiState(), onCopyClick = {}, onClearClick = {}, onNavigateUp = {})
    }
}

@Preview(showBackground = true, widthDp = 411, heightDp = 923, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun RingLogScreenDarkPreview() {
    DoorbellTheme {
        RingLogScreen(
            state = RingLogUiState(PreviewEntries.take(2)),
            onCopyClick = {},
            onClearClick = {},
            onNavigateUp = {},
        )
    }
}
