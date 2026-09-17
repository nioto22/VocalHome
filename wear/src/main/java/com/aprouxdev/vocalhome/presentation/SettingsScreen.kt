package com.aprouxdev.vocalhome.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.ConfirmationDialogDefaults
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SuccessConfirmationDialog
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.confirmationDialogCurvedText
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import com.aprouxdev.vocalhome.R
import com.aprouxdev.vocalhome.settings.BackendSettings
import com.aprouxdev.vocalhome.settings.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Backend URL / token / language editor. Wear Material3 has no TextField, hence [BasicTextField];
 * the BuildConfig defaults remain the primary way to configure the app.
 *
 * Every SharedPreferences access runs on [Dispatchers.IO]: the first read in a process blocks on
 * disk, and [SettingsRepository.deviceId] may write a freshly generated id.
 */
@Composable
fun SettingsScreen(onDone: () -> Unit) {
    val context = LocalContext.current
    val repo = remember { SettingsRepository.get(context) }
    val scope = rememberCoroutineScope()

    val loaded by produceState<BackendSettings?>(initialValue = null, key1 = repo) {
        value = withContext(Dispatchers.IO) { repo.load() }
    }
    val deviceId by produceState<String?>(initialValue = null, key1 = repo) {
        value = withContext(Dispatchers.IO) { repo.deviceId() }
    }

    var url by rememberSaveable { mutableStateOf("") }
    var token by rememberSaveable { mutableStateOf("") }
    var language by rememberSaveable { mutableStateOf("") }
    // Seed the draft from storage exactly once: after a recreation the restored draft wins.
    var seeded by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(loaded) {
        val stored = loaded
        if (stored != null && !seeded) {
            url = stored.url
            token = stored.token
            language = stored.language
            seeded = true
        }
    }

    var saving by remember { mutableStateOf(false) }
    var showSaved by remember { mutableStateOf(false) }

    val draft = BackendSettings(url = url, token = token, language = language)
    val problem = SettingsRepository.validate(draft, repo.allowCleartext)

    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()

    ScreenScaffold(
        scrollState = listState,
        edgeButton = {
            EdgeButton(
                onClick = {
                    saving = true
                    scope.launch {
                        withContext(Dispatchers.IO) { repo.save(draft) }
                        saving = false
                        showSaved = true
                    }
                },
                enabled = seeded && problem == null && !saving,
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
    ) { contentPadding ->
        TransformingLazyColumn(state = listState, contentPadding = contentPadding) {
            item {
                ListHeader(
                    modifier = Modifier.fillMaxWidth().transformedHeight(this, transformationSpec),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text(stringResource(R.string.settings_title))
                }
            }

            if (!seeded) {
                item {
                    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(modifier = Modifier.size(36.dp))
                    }
                }
            } else {
                item {
                    SettingsTextField(
                        label = stringResource(R.string.settings_url_label),
                        value = url,
                        onValueChange = { url = it },
                        keyboardOptions = KeyboardOptions(
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Done,
                        ),
                    )
                }
                item {
                    SettingsTextField(
                        label = stringResource(R.string.settings_token_label),
                        value = token,
                        onValueChange = { token = it },
                        // Password: keeps the secret out of the IME's suggestions and learning.
                        keyboardOptions = KeyboardOptions(
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Password,
                            imeAction = ImeAction.Done,
                        ),
                        visualTransformation = PasswordVisualTransformation(),
                    )
                }
                item {
                    SettingsTextField(
                        label = stringResource(R.string.settings_language_label),
                        value = language,
                        onValueChange = { language = it },
                        keyboardOptions = KeyboardOptions(
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Ascii,
                            imeAction = ImeAction.Done,
                        ),
                    )
                }

                if (problem != null) {
                    item {
                        Text(
                            text = stringResource(problem.messageRes()),
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }

                item {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                        Text(
                            text = stringResource(R.string.settings_device_id_label),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall,
                        )
                        Text(
                            text = deviceId.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }

                item {
                    FilledTonalButton(
                        onClick = {
                            scope.launch {
                                val defaults = withContext(Dispatchers.IO) {
                                    repo.resetToDefaults()
                                    repo.load()
                                }
                                url = defaults.url
                                token = defaults.token
                                language = defaults.language
                            }
                        },
                        modifier = Modifier.fillMaxWidth().transformedHeight(this, transformationSpec),
                        enabled = !saving,
                        transformation = SurfaceTransformation(transformationSpec),
                        label = { Text(stringResource(R.string.action_reset_defaults)) },
                    )
                }
            }
        }
    }

    // Both are read here because the curvedText lambda below is not @Composable.
    val savedText = stringResource(R.string.settings_saved)
    val curvedStyle = ConfirmationDialogDefaults.curvedTextStyle
    SuccessConfirmationDialog(
        visible = showSaved,
        onDismissRequest = {
            showSaved = false
            onDone()
        },
        curvedText = { confirmationDialogCurvedText(savedText, curvedStyle) },
    )
}

@Composable
private fun SettingsTextField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    keyboardOptions: KeyboardOptions,
    visualTransformation: VisualTransformation = VisualTransformation.None,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 2.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall,
        )
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = label },
            // BasicTextField defaults to black text and cursor, invisible on the dark Wear theme.
            textStyle = MaterialTheme.typography.bodyMedium.copy(
                color = MaterialTheme.colorScheme.onSurface
            ),
            keyboardOptions = keyboardOptions,
            singleLine = true,
            visualTransformation = visualTransformation,
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            decorationBox = { innerTextField ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            shape = MaterialTheme.shapes.medium,
                        )
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    innerTextField()
                }
            },
        )
    }
}
