package com.whinechat.app

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.whinechat.designsystem.ConstellationIcons
import com.whinechat.designsystem.ConstellationLogo
import com.whinechat.designsystem.ConstellationShapes
import com.whinechat.designsystem.ConstellationSpacing

/**
 * Local app-lock gate supporting Argon2id password verification, optional
 * 6-digit TOTP authenticator check, and AndroidX [BiometricPrompt].
 */
@Composable
fun AppLockScreen(
    handle: String,
    totpEnabled: Boolean,
    onVerifyPassword: (String, (Boolean) -> Unit) -> Unit,
    onVerifyTotp: (String) -> Boolean,
    onUnlocked: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var totpCode by remember { mutableStateOf("") }
    var errorText by remember { mutableStateOf("") }
    var passwordOk by remember { mutableStateOf(false) }

    val canUseBiometric = remember(context) {
        val mgr = BiometricManager.from(context)
        mgr.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) == BiometricManager.BIOMETRIC_SUCCESS
    }

    fun launchBiometric() {
        val activity = context as? FragmentActivity ?: return
        val executor = ContextCompat.getMainExecutor(activity)
        val prompt = BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (totpEnabled) {
                        passwordOk = true
                        errorText = ""
                    } else {
                        onUnlocked()
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    errorText = errString.toString()
                }
            },
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock WhineChat")
            .setSubtitle(handle)
            .setNegativeButtonText("Use password")
            .build()
        runCatching { prompt.authenticate(info) }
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
                .padding(horizontal = ConstellationSpacing.ScreenMargin, vertical = ConstellationSpacing.Lg),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            ConstellationLogo(size = 64.dp)
            Spacer(modifier = Modifier.height(ConstellationSpacing.Md))
            Text("WhineChat is locked", style = MaterialTheme.typography.headlineSmall)
            Text(
                text = handle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(ConstellationSpacing.Lg))

            if (!passwordOk) {
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it; errorText = "" },
                    label = { Text("Password") },
                    singleLine = true,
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
                Spacer(modifier = Modifier.height(ConstellationSpacing.Md))
                Button(
                    onClick = {
                        onVerifyPassword(password) { ok ->
                            if (ok) {
                                if (totpEnabled) {
                                    passwordOk = true
                                    errorText = ""
                                } else {
                                    onUnlocked()
                                }
                            } else {
                                errorText = "Incorrect password."
                            }
                        }
                    },
                    enabled = password.isNotBlank(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = ConstellationSpacing.MinTouchTarget),
                ) {
                    Icon(ConstellationIcons.Lock, contentDescription = null)
                    Spacer(modifier = Modifier.width(ConstellationSpacing.Sm))
                    Text("Unlock")
                }
                if (canUseBiometric) {
                    Spacer(modifier = Modifier.height(ConstellationSpacing.Sm))
                    OutlinedButton(
                        onClick = { launchBiometric() },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = ConstellationSpacing.MinTouchTarget),
                    ) {
                        Text("Use fingerprint / biometrics")
                    }
                }
            } else {
                Text(
                    text = "Enter the 6-digit code from your authenticator app.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(ConstellationSpacing.Md))
                OutlinedTextField(
                    value = totpCode,
                    onValueChange = { totpCode = it.filter { c -> c.isDigit() }.take(6); errorText = "" },
                    label = { Text("6-digit code") },
                    singleLine = true,
                    shape = ConstellationShapes.Field,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(ConstellationSpacing.Md))
                Button(
                    onClick = {
                        if (onVerifyTotp(totpCode)) {
                            onUnlocked()
                        } else {
                            errorText = "Code didn't match. Try again."
                        }
                    },
                    enabled = totpCode.length == 6,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = ConstellationSpacing.MinTouchTarget),
                ) {
                    Text("Verify & unlock")
                }
            }

            if (errorText.isNotBlank()) {
                Spacer(modifier = Modifier.height(ConstellationSpacing.Sm))
                Text(
                    text = errorText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}
