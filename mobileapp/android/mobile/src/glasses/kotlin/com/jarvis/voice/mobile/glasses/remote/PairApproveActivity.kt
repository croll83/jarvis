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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.jarvis.voice.mobile.glasses.GlassesLink
import com.jarvis.voice.mobile.glasses.GlassesTheme
import com.jarvis.voice.mobile.ui.AuroraBackground
import com.jarvis.voice.mobile.ui.JarvisColors
import kotlinx.coroutines.launch

/**
 * Approvazione di un abbinamento del telecomando: Marco scrive il codice che vede sulla lente (il
 * telefono non lo mostra, [PairCode]), "Approva" solo con il codice giusto e dopo BiometricPrompt
 * (impronta forte o credenziale del dispositivo), "Nega". Due codici sbagliati negano la
 * richiesta: vuol dire che non viene dai suoi occhiali. IP e browser della richiesta in evidenza.
 * La richiesta si scarica dal servizio (GET /phone/pair/pending, in Tailscale) all'apertura: il
 * messaggio FCM che apre la notifica non contiene né codice né IP, e gli extra non contano.
 *
 * BiometricPrompt di piattaforma (API 28+, il flavor glasses parte da 29): androidx.biometric
 * 1.4.0 vuole compileSdk 36.1 e la 1.1.0 una FragmentActivity e AppCompat.
 */
class PairApproveActivity : ComponentActivity() {

    private val message = mutableStateOf<String?>(null)
    private val typed = mutableStateOf("")
    /** Richiesta in caricamento dal servizio. */
    private val loading = mutableStateOf(true)
    private var wrong = 0
    private var wrongFor: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        GlassesLink.init(this)
        RemoteControl.init(this)
        lifecycleScope.launch {
            RemoteControl.fetchPairRequest()
            loading.value = false
        }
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
                            val contact by RemoteControl.contact.collectAsState()
                            Text(
                                when {
                                    msg != null -> msg!!
                                    loading.value -> "Chiedo la richiesta al servizio..."
                                    contact?.ok == false -> "Servizio non raggiungibile (${contact?.why}): Tailscale acceso?"
                                    else -> "Nessuna richiesta di abbinamento in sospeso."
                                },
                                color = JarvisColors.textMuted, fontSize = 15.sp, textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(20.dp))
                            OutlinedButton(onClick = { finish() }) { Text("Chiudi") }
                            return@Column
                        }
                        Text(
                            "Richiesta da",
                            color = JarvisColors.textMuted, fontSize = 14.sp, textAlign = TextAlign.Center,
                        )
                        Text(
                            r.ip.ifEmpty { "indirizzo sconosciuto" },
                            color = JarvisColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 22.sp,
                            fontFamily = FontFamily.Monospace, textAlign = TextAlign.Center,
                        )
                        Text(
                            r.ua.ifEmpty { "browser sconosciuto" },
                            color = JarvisColors.textPrimary, fontSize = 15.sp, textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(20.dp))
                        Text(
                            "Scrivi il codice che vedi sulla lente. Se la lente non mostra un codice, nega: la richiesta non è tua.",
                            color = JarvisColors.textMuted, fontSize = 15.sp, textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(12.dp))
                        val code by typed
                        OutlinedTextField(
                            value = code,
                            onValueChange = { typed.value = PairCode.normalize(it) },
                            singleLine = true,
                            placeholder = { Text("000000") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                            textStyle = TextStyle(
                                color = JarvisColors.cyan, fontSize = 32.sp, fontFamily = FontFamily.Monospace,
                                textAlign = TextAlign.Center,
                            ),
                            modifier = Modifier.width(220.dp),
                        )
                        msg?.let {
                            Spacer(Modifier.height(12.dp))
                            Text(it, color = JarvisColors.red, fontSize = 14.sp, textAlign = TextAlign.Center)
                        }
                        Spacer(Modifier.height(24.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedButton(onClick = {
                                lifecycleScope.launch {
                                    RemoteControl.deny(r)
                                    finish()
                                }
                            }) { Text("Nega") }
                            Button(
                                onClick = { checkCode(r) },
                                enabled = PairCode.normalize(typed.value).length == 6,
                                colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.cyan),
                            ) { Text("Approva") }
                        }
                    }
                }
            }
        }
    }

    /** Notifica toccata con l'activity già aperta (singleTop): può essere una richiesta nuova. */
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        message.value = null
        loading.value = true
        lifecycleScope.launch {
            RemoteControl.fetchPairRequest()
            loading.value = false
        }
    }

    /** Codice scritto contro quello della richiesta, prima dell'impronta. */
    private fun checkCode(req: PairRequest) {
        if (wrongFor != req.pairId) {
            wrongFor = req.pairId
            wrong = 0
        }
        if (PairCode.matches(typed.value, req.code)) {
            authenticate(req)
            return
        }
        typed.value = ""
        wrong++
        if (wrong >= PairCode.MAX_WRONG) {
            lifecycleScope.launch { RemoteControl.deny(req) }
            message.value = "Codice diverso da quello della richiesta per $wrong volte: richiesta negata. " +
                "Se non eri tu, qualcuno conosce l'indirizzo del telecomando: guarda gli avvisi e i dispositivi abbinati."
        } else {
            message.value = "Il codice non corrisponde a questa richiesta. Ricontrolla la lente."
        }
    }

    private fun authenticate(req: PairRequest) {
        if (expired(req)) {
            message.value = "Richiesta scaduta: rifai l'abbinamento dagli occhiali."
            return
        }
        val b = BiometricPrompt.Builder(this)
            .setTitle("Abbina occhiali")
            .setSubtitle("Richiesta da ${req.ip.ifEmpty { "?" }}")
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
                    else -> lifecycleScope.launch {
                        if (RemoteControl.approve(req, DEVICE_NAME)) {
                            finish()
                        } else {
                            message.value = "Approvazione non accettata dal servizio (richiesta scaduta o servizio " +
                                "non raggiungibile): rifai l'abbinamento dagli occhiali."
                        }
                    }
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
