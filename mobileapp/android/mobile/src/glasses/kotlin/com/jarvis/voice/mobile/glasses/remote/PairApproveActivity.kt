package com.jarvis.voice.mobile.glasses.remote

import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.voice.mobile.glasses.GlassesLink
import com.jarvis.voice.mobile.glasses.GlassesTheme
import com.jarvis.voice.mobile.ui.AuroraBackground
import com.jarvis.voice.mobile.ui.JarvisColors

/**
 * Approvazione di un abbinamento del telecomando: codice grande da confrontare con quello sulla
 * lente, "Approva" solo dopo BiometricPrompt (impronta forte o credenziale del dispositivo),
 * "Nega". La richiesta si legge da [RemoteControl.pairRequest], mai dagli extra dell'intent.
 *
 * BiometricPrompt di piattaforma (API 28+, il flavor glasses parte da 29): androidx.biometric
 * 1.4.0 vuole compileSdk 36.1 e la 1.1.0 una FragmentActivity e AppCompat.
 */
class PairApproveActivity : ComponentActivity() {

    private val message = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        GlassesLink.init(this)
        RemoteControl.init(this)
        setContent {
            GlassesTheme {
                AuroraBackground {
                    val req by RemoteControl.pairRequest.collectAsState()
                    val msg by message
                    Column(
                        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text("Abbina occhiali", color = JarvisColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 26.sp)
                        Spacer(Modifier.height(16.dp))
                        val r = req
                        if (r == null) {
                            Text(
                                msg ?: "Nessuna richiesta di abbinamento in sospeso.",
                                color = JarvisColors.textMuted, fontSize = 15.sp, textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(20.dp))
                            OutlinedButton(onClick = { finish() }) { Text("Chiudi") }
                            return@Column
                        }
                        Text(
                            "Approva solo se sulla lente vedi lo stesso codice.",
                            color = JarvisColors.textMuted, fontSize = 15.sp, textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(16.dp))
                        Text(
                            r.code.chunked(3).joinToString(" "),
                            color = JarvisColors.cyan, fontWeight = FontWeight.Bold, fontSize = 48.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                        Spacer(Modifier.height(12.dp))
                        Text(
                            "Da ${r.ip.ifEmpty { "?" }}\n${r.ua.ifEmpty { "browser sconosciuto" }}",
                            color = JarvisColors.textMuted, fontSize = 12.sp, textAlign = TextAlign.Center,
                        )
                        msg?.let {
                            Spacer(Modifier.height(12.dp))
                            Text(it, color = JarvisColors.red, fontSize = 14.sp, textAlign = TextAlign.Center)
                        }
                        Spacer(Modifier.height(24.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedButton(onClick = {
                                RemoteControl.deny(r)
                                finish()
                            }) { Text("Nega") }
                            Button(
                                onClick = { authenticate(r) },
                                colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.cyan),
                            ) { Text("Approva") }
                        }
                    }
                }
            }
        }
    }

    private fun authenticate(req: PairRequest) {
        if (expired(req)) {
            message.value = "Richiesta scaduta: rifai l'abbinamento dagli occhiali."
            return
        }
        val b = BiometricPrompt.Builder(this)
            .setTitle("Abbina occhiali")
            .setSubtitle("Codice ${req.code}")
            .setDescription("Gli occhiali potranno avviare turni e live di Jarvis.")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            b.setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
        } else {
            @Suppress("DEPRECATION")
            b.setDeviceCredentialAllowed(true)
        }
        val prompt = try {
            b.build()
        } catch (e: IllegalArgumentException) {
            message.value = "Autenticazione non disponibile: ${e.message}"
            return
        }
        prompt.authenticate(CancellationSignal(), mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                // Ricontrollo: nel frattempo la richiesta può essere scaduta o sostituita
                val current = RemoteControl.pairRequest.value
                when {
                    current?.pairId != req.pairId -> message.value = "La richiesta non è più valida."
                    expired(req) -> message.value = "Richiesta scaduta: rifai l'abbinamento dagli occhiali."
                    !RemoteControl.approve(req, DEVICE_NAME) -> message.value = "Telecomando non collegato: approvazione non inviata."
                    else -> finish()
                }
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                message.value = "Autenticazione non riuscita: $errString"
            }
        })
    }

    private fun expired(req: PairRequest): Boolean = req.exp in 1..System.currentTimeMillis()

    private companion object {
        const val DEVICE_NAME = "Ray-Ban Display"
    }
}
