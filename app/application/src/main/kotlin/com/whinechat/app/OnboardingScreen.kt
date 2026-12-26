package com.whinechat.app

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.whinechat.designsystem.ConstellationCard
import com.whinechat.designsystem.ConstellationIcons
import com.whinechat.designsystem.ConstellationShapes
import com.whinechat.designsystem.ConstellationSpacing
import com.whinechat.designsystem.TagPill

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OnboardingScreen(
    onFinish: (name: String, password: String, initialTags: List<String>) -> Unit,
    onDedicatedNode: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var step by remember { mutableIntStateOf(0) }
    var name by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var selectedTags by remember { mutableStateOf(setOf<String>()) }
    val starterTags = listOf("Coffee", "Cycling", "Indie rock", "Sci-fi", "Chess", "Photography", "Open source", "Jazz")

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
            LinearProgressIndicator(
                progress = { (step + 1) / 4f },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = "Step ${step + 1} of 4",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            when (step) {
                0 -> {
                    Text(stringResource(R.string.onboarding_step1_title), style = MaterialTheme.typography.displaySmall)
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
                        visualTransformation = PasswordVisualTransformation(),
                        shape = ConstellationShapes.Field,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(
                        onClick = onDedicatedNode,
                        modifier = Modifier.heightIn(min = ConstellationSpacing.MinTouchTarget),
                    ) {
                        Text(stringResource(R.string.onboarding_dedicated_node))
                    }
                }

                1 -> {
                    Text(stringResource(R.string.onboarding_step2_title), style = MaterialTheme.typography.displaySmall)
                    Text(
                        stringResource(R.string.onboarding_step2_body),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ConstellationCard {
                        Text("Backup & recovery", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Your identity is stored locally. Keeping an encrypted backup or recovery phrase protects you if this phone is lost.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                2 -> {
                    Text(stringResource(R.string.onboarding_step3_title), style = MaterialTheme.typography.displaySmall)
                    Text(
                        stringResource(R.string.onboarding_step3_body),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                        verticalArrangement = Arrangement.spacedBy(ConstellationSpacing.Sm),
                    ) {
                        starterTags.forEach { tag ->
                            val picked = tag in selectedTags
                            TagPill(
                                label = tag,
                                highlighted = picked,
                                leadingIcon = if (picked) ConstellationIcons.Check else ConstellationIcons.Add,
                                onClick = {
                                    selectedTags = if (picked) selectedTags - tag else selectedTags + tag
                                },
                            )
                        }
                    }
                }

                else -> {
                    Text(stringResource(R.string.onboarding_step4_title), style = MaterialTheme.typography.displaySmall)
                    Text(
                        stringResource(R.string.onboarding_step4_body),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ConstellationCard {
                        Text("Always safe and optional", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "You stay in Helper mode with strict daily battery and data limits. Becoming a full node is always opt-in from Network.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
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
                if (step in 1..2) {
                    OutlinedButton(
                        onClick = { step += 1 },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = ConstellationSpacing.MinTouchTarget),
                    ) {
                        Text(stringResource(R.string.action_skip))
                    }
                }
                val canAdvance = step != 0 || (name.isNotBlank() && password.length >= 6)
                Button(
                    onClick = {
                        if (step < 3) {
                            step += 1
                        } else {
                            onFinish(name.trim(), password, selectedTags.toList())
                        }
                    },
                    enabled = canAdvance,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = ConstellationSpacing.MinTouchTarget),
                ) {
                    Text(
                        if (step < 3) {
                            stringResource(R.string.action_continue)
                        } else {
                            stringResource(R.string.action_finish)
                        },
                    )
                }
            }
        }
    }
}
