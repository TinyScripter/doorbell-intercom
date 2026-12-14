package de.kleinabersmart.doorbellintercom.ui.settings

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import de.kleinabersmart.doorbellintercom.R
import de.kleinabersmart.doorbellintercom.ui.theme.DoorbellTheme

/**
 * Rahmen einer Seite des Einrichtungsassistenten: oben die Einstellungsseite selbst (mit eigener
 * Leiste und Scrollbereich, siehe SettingsScaffold), darunter [SetupWizardBar].
 *
 * Insets: die Tastatur verkleinert den ganzen Rahmen, die Leiste bleibt also über der Tastatur
 * sichtbar. Navigationsleiste und Tastatur gelten für die Seite darüber als verbraucht, ihr
 * Scrollbereich reicht damit genau bis an die Leiste; den Abstand zur Navigationsleiste trägt
 * die Leiste.
 */
@Composable
fun SetupWizardFrame(
    step: Int,
    stepCount: Int,
    onBack: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .imePadding(),
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .consumeWindowInsets(WindowInsets.systemBars.only(WindowInsetsSides.Bottom)),
        ) {
            content()
        }
        SetupWizardBar(step = step, stepCount = stepCount, onBack = onBack, onNext = onNext)
    }
}

/**
 * Leiste unten im Assistenten: Fortschrittsbalken, "Zurück" (auf der ersten Seite
 * "Überspringen"), "Schritt x von n" und "Weiter" (auf der letzten Seite "Fertig").
 */
@Composable
fun SetupWizardBar(
    step: Int,
    stepCount: Int,
    onBack: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isFirst = step == 0
    val isLast = step == stepCount - 1
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier
            .fillMaxWidth()
            .testTag(SettingsTestTags.WIZARD_BAR),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.windowInsetsPadding(
                WindowInsets.systemBars.union(WindowInsets.displayCutout)
                    .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
            ),
        ) {
            LinearProgressIndicator(
                progress = { (step + 1f) / stepCount },
                modifier = Modifier.fillMaxWidth(),
            )
            // So breit wie der Inhalt darüber (SettingsScaffold), auf Tablets also in der Mitte.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .widthIn(max = SettingsMaxContentWidth)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
            ) {
                TextButton(onClick = onBack, modifier = Modifier.testTag(SettingsTestTags.WIZARD_BACK)) {
                    Text(text = stringResource(if (isFirst) R.string.btn_setup_skip else R.string.btn_setup_back))
                }
                Text(
                    text = stringResource(R.string.setup_step, step + 1, stepCount),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .weight(1f)
                        .testTag(SettingsTestTags.WIZARD_STEP),
                )
                Button(onClick = onNext, modifier = Modifier.testTag(SettingsTestTags.WIZARD_NEXT)) {
                    Text(text = stringResource(if (isLast) R.string.btn_setup_finish else R.string.btn_setup_next))
                }
            }
        }
    }
}

/** Erste Seite des Assistenten: was kommt, und der schnellere Weg per QR-Code von einem anderen Handy. */
@Composable
fun SetupWelcomeScreen(
    onNavigateUp: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SettingsScaffold(
        title = stringResource(R.string.setup_wizard_title),
        onNavigateUp = onNavigateUp,
        modifier = modifier,
    ) {
        SettingsCard {
            SettingsSectionTitle(
                text = stringResource(R.string.setup_welcome_title),
                modifier = Modifier.padding(bottom = 8.dp),
            )
            SettingsText(text = stringResource(R.string.setup_welcome_text))
        }
        SettingsCard {
            SettingsSectionTitle(text = stringResource(R.string.setup_welcome_import_title))
            SettingsSummary(text = stringResource(R.string.setup_welcome_import))
        }
    }
}

/**
 * Letzte Seite des Assistenten: fehlende Voraussetzungen fürs Klingeln (SystemCheck), jeweils mit
 * Weg in die passende Systemeinstellung, und der Hinweis, wo sich der Assistent wiederfindet.
 */
@Composable
fun SetupCheckScreen(
    issues: List<SystemCheckIssueUi>,
    onIssueClick: (SystemCheckIssueUi) -> Unit,
    onNavigateUp: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SettingsScaffold(
        title = stringResource(R.string.setup_check_title),
        onNavigateUp = onNavigateUp,
        modifier = modifier,
    ) {
        if (issues.isNotEmpty()) {
            SettingsSectionTitle(
                text = stringResource(R.string.check_title),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag(SettingsTestTags.CHECK_TITLE),
            )
            SettingsSummary(
                text = stringResource(R.string.setup_check_hint),
                modifier = Modifier.padding(bottom = 8.dp),
            )
            issues.forEachIndexed { index, issue ->
                key(issue.title) {
                    SettingsEntryRow(
                        title = stringResource(issue.title),
                        summary = stringResource(issue.summary),
                        onClick = { onIssueClick(issue) },
                        titleColor = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag(SettingsTestTags.checkIssue(index)),
                    )
                }
            }
        }
        SettingsCard {
            SettingsSectionTitle(
                text = stringResource(
                    if (issues.isEmpty()) R.string.setup_done_title else R.string.setup_almost_done_title
                ),
                modifier = Modifier.padding(bottom = 8.dp),
            )
            SettingsText(text = stringResource(R.string.setup_done_text))
        }
    }
}

@Preview(showBackground = true, widthDp = 411, heightDp = 923)
@Composable
private fun SetupWelcomePreview() {
    DoorbellTheme {
        SetupWizardFrame(step = 0, stepCount = 6, onBack = {}, onNext = {}) {
            SetupWelcomeScreen(onNavigateUp = {})
        }
    }
}

@Preview(showBackground = true, widthDp = 411, heightDp = 923)
@Composable
private fun SetupCheckIssuesPreview() {
    DoorbellTheme {
        SetupWizardFrame(step = 5, stepCount = 6, onBack = {}, onNext = {}) {
            SetupCheckScreen(
                issues = listOf(
                    SystemCheckIssueUi(R.string.check_notifications_off, R.string.check_notifications_off_summary),
                    SystemCheckIssueUi(R.string.check_battery_optimized, R.string.check_battery_optimized_summary),
                ),
                onIssueClick = {},
                onNavigateUp = {},
            )
        }
    }
}

@Preview(showBackground = true, widthDp = 411, heightDp = 923, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun SetupCheckDonePreview() {
    DoorbellTheme {
        SetupWizardFrame(step = 5, stepCount = 6, onBack = {}, onNext = {}) {
            SetupCheckScreen(issues = emptyList(), onIssueClick = {}, onNavigateUp = {})
        }
    }
}
