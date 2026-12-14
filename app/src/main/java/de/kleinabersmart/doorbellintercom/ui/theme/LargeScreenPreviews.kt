package de.kleinabersmart.doorbellintercom.ui.theme

import androidx.compose.ui.tooling.preview.Devices
import androidx.compose.ui.tooling.preview.Preview

/**
 * Große Bildschirme, auf denen Android 16 die feste Hochformat-Ausrichtung ignoriert
 * (ab 600 dp kürzeste Seite): aufgeklapptes Foldable und Tablet quer.
 */
@Preview(name = "Foldable", device = Devices.FOLDABLE, showBackground = true)
@Preview(name = "Tablet quer", device = Devices.TABLET, showBackground = true)
annotation class LargeScreenPreviews
