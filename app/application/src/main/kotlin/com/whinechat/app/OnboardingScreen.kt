package com.whinechat.app

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.whinechat.designsystem.ConstellationCard
import com.whinechat.designsystem.ConstellationIcons
import com.whinechat.designsystem.ConstellationLogo
import com.whinechat.designsystem.ConstellationShapes
import com.whinechat.designsystem.ConstellationSpacing
import com.whinechat.designsystem.TagPill

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OnboardingScreen(
    onFinish: (name: String, password: String, initialTags: List<String>) -> Unit,
    onDedicatedNode: () -> Unit,
    modifier: Modifier = Modifier,
    onLinkExistingDevice: (rawLink: String, pin: String, localPassword: String) -> Unit = { _, _, _ -> },
) {
    val context = LocalContext.current
    var step by remember { mutableIntStateOf(0) }
    var name by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var tagDraft by remember { mutableStateOf("") }
    var addedTags by remember { mutableStateOf(listOf<String>()) }
    var permTick by remember { mutableIntStateOf(0) }
    var showLinkExisting by remember { mutableStateOf(false) }
    var linkRaw by remember { mutableStateOf("") }
    var linkPin by remember { mutableStateOf("") }
    var showLinkScanner by remember { mutableStateOf(false) }

    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        permTick += 1
    }

    val permissionEntries = remember(permTick) {
        runCatching { PermissionHelper.statusEntries(context) }.getOrDefault(emptyList())
    }
    val allGranted = permissionEntries.isNotEmpty() && permissionEntries.all { it.granted }

    BackHandler(enabled = step > 0) {
        step -= 1
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = ConstellationSpacing.ScreenMargin, vertical = ConstellationSpacing.Lg)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Lg),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Md),
            ) {
                ConstellationLogo(size = 52.dp)
                Column {
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Text(
                        text = "Step ${step + 1} of 3",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            LinearProgressIndicator(
                progress = { (step + 1) / 3f },
                modifier = Modifier.fillMaxWidth(),
            )

            when (step) {
                0 -> {
                    Text(
                        stringResource(R.string.onboarding_step1_title),
                        style = MaterialTheme.typography.displaySmall,
                    )
                    Text(
                        stringResource(R.string.onboarding_step1_body),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text(stringResource(R.string.onboarding_name_label)) },
                        singleLine = true,
                        shape = ConstellationShapes.Field,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text(stringResource(R.string.onboarding_password_label)) },
                        singleLine = true,
                        supportingText = { Text("At least 6 characters to protect local keys.") },
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showPassword = !showPassword }) {
                                Icon(
                                    imageVector = if (showPassword) ConstellationIcons.VisibilityOff else ConstellationIcons.Visibility,
                                    contentDescription = if (showPassword) "Hide password" else "Show password",
                                )
                            }
                        },
                        shape = ConstellationShapes.Field,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(
                        onClick = onDedicatedNode,
                        modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
                    ) {
                        Text(stringResource(R.string.onboarding_dedicated_node))
                    }
                    TextButton(
                        onClick = { showLinkExisting = !showLinkExisting },
                        modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
                    ) {
                        Text(if (showLinkExisting) "Hide device linking" else "Link an existing device")
                    }
                    if (showLinkExisting) {
                        ConstellationCard {
                            Text("Link with another phone", style = MaterialTheme.typography.titleMedium)
                            OutlinedTextField(
                                value = linkRaw,
                                onValueChange = { linkRaw = it },
                                placeholder = { Text("whinechat://link/...") },
                                singleLine = true,
                                shape = ConstellationShapes.Field,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = linkPin,
                                onValueChange = { linkPin = it.filter { c -> c.isDigit() }.take(6) },
                                placeholder = { Text("4–6 digit PIN") },
                                singleLine = true,
                                shape = ConstellationShapes.Field,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm)) {
                                OutlinedButton(
                                    onClick = { showLinkScanner = true },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("Scan QR")
                                }
                                Button(
                                    onClick = { onLinkExistingDevice(linkRaw, linkPin, password) },
                                    enabled = linkRaw.isNotBlank() && linkPin.length >= 4 && password.length >= 6,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("Link device")
                                }
                            }
                        }
                    }
                }

                1 -> {
                    Text(
                        "Allow nearby permissions",
                        style = MaterialTheme.typography.displaySmall,
                    )
                    Text(
                        "Grant Bluetooth, Wi-Fi, notifications, and camera upfront so discovery, mesh relay, and QR scanning work right away.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ConstellationCard {
                        permissionEntries.forEach { entry ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(end = ConstellationSpacing.Sm),
                                ) {
                                    Text(entry.label, style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        entry.description,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                TagPill(
                                    label = if (entry.granted) "Granted" else "Needed",
                                    highlighted = entry.granted,
                                )
                            }
                        }
                    }
                    if (!allGranted) {
                        Button(
                            onClick = { permLauncher.launch(PermissionHelper.requiredRuntimePermissions()) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = ConstellationSpacing.MinTouchTarget),
                        ) {
                            Icon(ConstellationIcons.Shield, contentDescription = null)
                            Spacer(modifier = Modifier.width(ConstellationSpacing.Sm))
                            Text("Allow all permissions")
                        }
                    }
                }

                else -> {
                    Text(
                        "Add your interests",
                        style = MaterialTheme.typography.displaySmall,
                    )
                    Text(
                        "Optional. Type any topics you care about in any language so nearby people can match with you.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val addAction = {
                        val clean = tagDraft.trim()
                        if (clean.isNotEmpty() && addedTags.none { it.equals(clean, ignoreCase = true) }) {
                            addedTags = addedTags + clean
                            tagDraft = ""
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = tagDraft,
                            onValueChange = { tagDraft = it },
                            placeholder = { Text("e.g. Cycling, Jazz, Open source") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { addAction() }),
                            shape = ConstellationShapes.Field,
                            modifier = Modifier.weight(1f),
                        )
                        Button(
                            onClick = addAction,
                            enabled = tagDraft.isNotBlank(),
                            modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
                        ) {
                            Text("Add")
                        }
                    }
                    if (addedTags.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                            verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                        ) {
                            addedTags.forEach { tag ->
                                TagPill(
                                    label = tag,
                                    highlighted = true,
                                    leadingIcon = ConstellationIcons.Close,
                                    onClick = { addedTags = addedTags.filterNot { it == tag } },
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(ConstellationSpacing.Sm))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
            ) {
                if (step > 0) {
                    OutlinedButton(
                        onClick = { step -= 1 },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = ConstellationSpacing.MinTouchTarget),
                    ) {
                        Text(stringResource(R.string.action_back))
                    }
                }
                val canAdvance = step != 0 || (name.isNotBlank() && password.length >= 6)
                Button(
                    onClick = {
                        if (step < 2) {
                            step += 1
                        } else {
                            onFinish(name.trim(), password, addedTags)
                        }
                    },
                    enabled = canAdvance,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = ConstellationSpacing.MinTouchTarget),
                ) {
                    Text(
                        if (step < 2) stringResource(R.string.action_continue) else stringResource(R.string.action_finish),
                    )
                }
            }
        }
    }

    if (showLinkScanner) {
        QrScannerDialog(
            title = "Scan device link QR",
            onDecoded = { scanned -> linkRaw = scanned },
            onDismiss = { showLinkScanner = false },
        )
    }
}
